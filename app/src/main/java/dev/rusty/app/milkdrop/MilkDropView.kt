package dev.rusty.app.milkdrop

import android.content.Context
import android.opengl.GLSurfaceView
import android.os.Environment
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.Choreographer
import android.view.View
import com.milkdrop.visualizer.render.ProjectMBridge
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * projectM rendering on a GLSurfaceView, fed by [MilkDropAudioTap].
 *
 * The Echo Show's Mali-T720 cannot sustain 60 fps at native resolution, and a preset change
 * blocks the GL thread while the preset is parsed and its shaders compile. The mitigations here
 * are deliberately blunt: render at 60% of the view size, cap the loop at 30 fps, use a coarser
 * warp mesh, and leave 45 s between automatic switches. Presets cut instead of blending, so a
 * switch never doubles frame cost for the length of a crossfade.
 */
class MilkDropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : GLSurfaceView(context, attrs), GLSurfaceView.Renderer, MilkDropPcmSink {

    private val pcmLock = Any()

    @Volatile
    private var handle = 0L

    @Volatile
    private var presetPaths: Array<String>? = null

    private var addOffset = 0
    private var playlistLoaded = false
    private var pcmLogged = false
    private var pcmFrames = 0L
    private var pcmPeak = 0f
    private var pcmLogAt = 0L
    private val shortBuffer = ShortArray(FEED_FLOATS)

    private var pacing = false
    private var lastFrameNanos = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!pacing) return
            if (lastFrameNanos == 0L || frameTimeNanos - lastFrameNanos >= FRAME_INTERVAL_NANOS) {
                lastFrameNanos = frameTimeNanos
                requestRender()
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        setEGLContextClientVersion(3)
        // projectM draws 2D into its own targets; no depth buffer is needed and asking for one
        // narrows the config choice on this GPU.
        setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
        Thread(::scanPresets, "MilkDropPresetScan").apply { isDaemon = true }.start()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        releaseNative()

        handle = try {
            ProjectMBridge.nativeCreate()
        } catch (e: LinkageError) {
            Log.e(TAG, "Unable to load projectM native libraries", e)
            0L
        }
        if (handle == 0L) {
            Log.e(TAG, "Unable to initialize projectM")
            return
        }

        val textures = File(Environment.getExternalStorageDirectory(), "MilkDropApp/textures")
        ProjectMBridge.nativeSetTextureSearchPaths(handle, arrayOf(textures.absolutePath))
        ProjectMBridge.nativeSetShaderAudioSettings(handle, FFT_SCALING, FFT_NOISE_FLOOR)
        ProjectMBridge.nativeSetMeshSize(handle, MESH_COLUMNS, MESH_ROWS)
        ProjectMBridge.nativeSetFps(handle, TARGET_FPS)
        ProjectMBridge.nativeSetSoftCutDuration(handle, SOFT_CUT_SECONDS)
        ProjectMBridge.nativeSetPresetDuration(handle, PRESET_SECONDS)
        ProjectMBridge.nativeSetAdditionalRandomTime(handle, RANDOM_SECONDS)
        ProjectMBridge.nativeSetHardCutEnabled(handle, false)
        ProjectMBridge.nativeSetScreenDependentRendering(handle, false)
        ProjectMBridge.nativeSetShuffle(handle, true)
        ProjectMBridge.nativeSetPresetLocked(handle, false)
        addOffset = 0
        playlistLoaded = false
        MilkDropAudioTap.attach(this)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        if (handle != 0L) ProjectMBridge.nativeSetWindowSize(handle, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        val current = handle
        if (current == 0L) return

        val paths = presetPaths
        if (paths != null && !playlistLoaded) {
            // Add in chunks so a 14k-entry playlist does not block the GL thread for seconds on
            // first mount; projectM keeps showing its idle preset between chunks.
            if (addOffset < paths.size) {
                val end = minOf(addOffset + ADD_CHUNK, paths.size)
                ProjectMBridge.nativeAddPresets(current, paths.copyOfRange(addOffset, end), true)
                addOffset = end
            } else {
                if (paths.isNotEmpty()) ProjectMBridge.nativePlayNext(current, true)
                playlistLoaded = true
            }
        }
        ProjectMBridge.nativeRenderFrame(current)
    }

    /** Called on the audio thread by [MilkDropAudioTap]; never allocates per packet. */
    override fun onPcm(samples: FloatArray, count: Int) {
        if (!pcmLogged) {
            pcmLogged = true
            Log.i(TAG, "PCM feed active: $count floats")
        }
        pcmFrames += count / CHANNELS
        val now = SystemClock.elapsedRealtime()
        if (pcmLogAt == 0L) pcmLogAt = now
        for (i in 0 until count) {
            val value = kotlin.math.abs(samples[i])
            if (value > pcmPeak) pcmPeak = value
        }
        if (now - pcmLogAt >= 2_000L) {
            Log.i(TAG, "PCM: $pcmFrames frames/2s, peak=$pcmPeak")
            pcmFrames = 0
            pcmPeak = 0f
            pcmLogAt = now
        }
        var offset = 0
        while (offset < count) {
            val n = minOf(count - offset, shortBuffer.size)
            for (i in 0 until n) {
                shortBuffer[i] = (samples[offset + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            }
            synchronized(pcmLock) {
                val current = handle
                if (current != 0L) {
                    ProjectMBridge.nativeFeedPcmInt16(
                        current,
                        shortBuffer,
                        n / CHANNELS,
                        CHANNELS,
                        SAMPLE_RATE,
                        false,
                        SENSITIVITY,
                    )
                }
            }
            offset += n
        }
    }

    override fun onResume() {
        super.onResume()
        startPacing()
    }

    override fun onPause() {
        stopPacing()
        super.onPause()
    }

    /**
     * Stop requesting frames when the window is hidden, but keep the GL thread alive: the teardown
     * release is queued there, and a paused GL thread would leak the projectM instance.
     */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startPacing() else stopPacing()
    }

    private fun startPacing() {
        if (pacing) return
        pacing = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopPacing() {
        pacing = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    /** Render below native resolution; the compositor upscales, and fill rate is the bottleneck. */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            holder.setFixedSize(
                (w * RENDER_SCALE).toInt().coerceAtLeast(1),
                (h * RENDER_SCALE).toInt().coerceAtLeast(1),
            )
        }
    }

    /**
     * projectM may only be freed on the GL thread. GLSurfaceView stops that thread in
     * [onDetachedFromWindow], so queue the release and wait briefly, or the native instance
     * leaks on every screensaver exit.
     */
    override fun onDetachedFromWindow() {
        pacing = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        MilkDropAudioTap.detach(this)
        val releasedLatch = CountDownLatch(1)
        queueEvent {
            releaseNative()
            releasedLatch.countDown()
        }
        releasedLatch.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        super.onDetachedFromWindow()
    }

    private fun releaseNative() {
        val current = synchronized(pcmLock) {
            val old = handle
            handle = 0L
            old
        }
        if (current != 0L) ProjectMBridge.nativeDestroy(current)
    }

    private fun scanPresets() {
        val cached = companionPresets
        if (cached != null) {
            presetPaths = cached
            return
        }
        val root = File(Environment.getExternalStorageDirectory(), "MilkDropApp/presets")
        val found = ArrayList<String>(16_384)
        walk(root, found)
        val paths = found.toTypedArray()
        // An empty result usually means storage permission was not granted yet; do not cache it,
        // so the next mount can retry after the grant.
        if (paths.isNotEmpty()) companionPresets = paths
        presetPaths = paths
        Log.i(TAG, "scanned ${paths.size} presets under ${root.absolutePath}")
    }

    /** Mirrors the upstream scanner: only non-.milk entries are probed as directories (FUSE stat). */
    private fun walk(dir: File, out: MutableList<String>) {
        val entries = try {
            dir.listFiles()
        } catch (e: SecurityException) {
            Log.w(TAG, "preset directory unreadable: ${dir.absolutePath}", e)
            null
        } ?: return
        for (entry in entries) {
            if (entry.name.endsWith(".milk", ignoreCase = true)) {
                out.add(entry.absolutePath)
            } else if (entry.isDirectory) {
                walk(entry, out)
            }
        }
    }

    companion object {
        private const val TAG = "MilkDropView"
        private const val CHANNELS = 2
        private const val SAMPLE_RATE = 44_100
        /** 2048 floats = 1024 stereo frames; projectM's analysis window is only ~2048 samples. */
        private const val FEED_FLOATS = 2_048
        private const val TARGET_FPS = 30
        private const val FRAME_INTERVAL_NANOS = 1_000_000_000L / TARGET_FPS
        private const val RENDER_SCALE = 0.6f
        private const val MESH_COLUMNS = 24
        private const val MESH_ROWS = 18
        private const val PRESET_SECONDS = 45.0
        private const val RANDOM_SECONDS = 10.0
        /** 0 = cut, not blend: the weak GPU cannot afford two presets during a transition. */
        private const val SOFT_CUT_SECONDS = 0.0
        private const val SENSITIVITY = 1.0f
        private const val FFT_SCALING = 0.45f
        private const val FFT_NOISE_FLOOR = 0.10f
        private const val RELEASE_TIMEOUT_MS = 1_000L
        private const val ADD_CHUNK = 512

        @Volatile
        private var companionPresets: Array<String>? = null
    }
}
