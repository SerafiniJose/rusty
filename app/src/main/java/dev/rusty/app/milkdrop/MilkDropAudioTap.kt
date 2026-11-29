package dev.rusty.app.milkdrop

/** Receives interleaved stereo floats straight from the Spotify audio sink. */
interface MilkDropPcmSink {
    fun onPcm(samples: FloatArray, count: Int)
}

/**
 * The single visualizer attached to the audio sink, or null when no MilkDrop surface is mounted.
 * [dev.rusty.app.audio.PcmOutput.write] calls [feed] on the audio thread; the sink does no
 * allocation beyond its own reused buffer.
 */
object MilkDropAudioTap {
    @Volatile
    private var sink: MilkDropPcmSink? = null

    fun attach(sink: MilkDropPcmSink) {
        this.sink = sink
    }

    /** Only clears the tap if [sink] is still the attached one. */
    fun detach(sink: MilkDropPcmSink) {
        if (this.sink === sink) this.sink = null
    }

    /**
     * Best-effort: a visualizer failure must never propagate into the audio sink and stop
     * playback, so a throwing sink is dropped instead.
     */
    fun feed(samples: FloatArray, count: Int) {
        val current = sink ?: return
        try {
            current.onPcm(samples, count)
        } catch (e: RuntimeException) {
            if (sink === current) sink = null
        } catch (e: LinkageError) {
            if (sink === current) sink = null
        }
    }
}
