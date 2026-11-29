package com.milkdrop.visualizer.render

/**
 * JNI surface over the libprojectM + projectm-playlist binaries shipped in jniLibs.
 *
 * The package/class name is part of the contract: the prebuilt libmilkdropjni.so exports
 * `Java_com_milkdrop_visualizer_render_ProjectMBridge_*`, so this file must keep that name.
 * Every call after [nativeCreate] takes the handle it returned; calls that touch the GL context
 * or the preset playlist must run on the GLSurfaceView's GL thread.
 */
object ProjectMBridge {

    init {
        System.loadLibrary("c++_shared")
        System.loadLibrary("projectM-4")
        System.loadLibrary("projectM_playlist")
        System.loadLibrary("milkdropjni")
    }

    const val CHANNELS_MONO = 1
    const val CHANNELS_STEREO = 2

    external fun nativeCreate(): Long
    external fun nativeDestroy(handle: Long)
    external fun nativeSetWindowSize(handle: Long, width: Int, height: Int)
    external fun nativeSetScreenDependentRendering(handle: Long, enabled: Boolean)
    external fun nativeSetShaderAudioSettings(handle: Long, scaling: Float, noiseFloor: Float)
    external fun nativeSetPointer(handle: Long, x: Float, y: Float, down: Boolean, pressed: Boolean)
    external fun nativeRenderFrame(handle: Long)
    external fun nativeSetTextureSearchPaths(handle: Long, paths: Array<String>)
    external fun nativeSetPresetDuration(handle: Long, seconds: Double)
    external fun nativeSetAdditionalRandomTime(handle: Long, seconds: Double)
    external fun nativeSetHardCutEnabled(handle: Long, enabled: Boolean)
    external fun nativeSetHardCutDuration(handle: Long, seconds: Double)
    external fun nativeSetFps(handle: Long, fps: Int)
    external fun nativeSetSoftCutDuration(handle: Long, seconds: Double)
    external fun nativeClearPresets(handle: Long)
    external fun nativeAddPresets(handle: Long, paths: Array<String>, allowDuplicates: Boolean): Int
    external fun nativeSetShuffle(handle: Long, shuffle: Boolean)
    external fun nativePlayNext(handle: Long, hardCut: Boolean): Int
    external fun nativePlayLast(handle: Long, hardCut: Boolean): Int
    external fun nativeSetPresetLocked(handle: Long, locked: Boolean)
    external fun nativeSetMeshSize(handle: Long, width: Int, height: Int)
    external fun nativeFeedPcmInt16(
        handle: Long,
        samples: ShortArray,
        frameCount: Int,
        channels: Int,
        sampleRateHz: Int,
        snapshot: Boolean,
        sensitivity: Float,
    )
    external fun nativeSetThreadAffinity(tids: IntArray, cpus: IntArray): Int
    external fun nativeGetPlaylistPosition(handle: Long): Int
    external fun nativeGetCurrentPresetPath(handle: Long): String?
    external fun nativePlayPresetPath(handle: Long, path: String, hardCut: Boolean): Int
    external fun nativeSetPlaylistPosition(handle: Long, position: Int, hardCut: Boolean): Int
}
