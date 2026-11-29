package dev.rusty.app.milkdrop

import org.junit.Assert.assertEquals
import org.junit.Test

class MilkDropAudioTapTest {

    @Test
    fun `forwards pcm to the attached sink`() {
        val sink = RecordingSink()
        MilkDropAudioTap.attach(sink)
        try {
            MilkDropAudioTap.feed(floatArrayOf(0.5f, -0.5f), 2)
            assertEquals(2, sink.lastCount)
        } finally {
            MilkDropAudioTap.detach(sink)
        }
    }

    @Test
    fun `a throwing sink is dropped instead of breaking playback`() {
        val broken = object : MilkDropPcmSink {
            override fun onPcm(samples: FloatArray, count: Int) = error("boom")
        }
        MilkDropAudioTap.attach(broken)
        MilkDropAudioTap.feed(floatArrayOf(1f), 1)

        val replacement = RecordingSink()
        MilkDropAudioTap.attach(replacement)
        try {
            MilkDropAudioTap.feed(floatArrayOf(1f), 1)
            assertEquals(1, replacement.lastCount)
        } finally {
            MilkDropAudioTap.detach(replacement)
        }
    }

    private class RecordingSink : MilkDropPcmSink {
        var lastCount = -1
        override fun onPcm(samples: FloatArray, count: Int) {
            lastCount = count
        }
    }
}
