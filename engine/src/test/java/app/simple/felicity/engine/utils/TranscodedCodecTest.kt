package app.simple.felicity.engine.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscodedCodecTest {
    @Test
    fun namesOnlyFormatsThatDifferFromTheOriginal() {
        assertEquals("Opus", PcmInfoFormatter.transcodedCodec("audio/opus", "flac"))
        assertEquals("MP3", PcmInfoFormatter.transcodedCodec("audio/mpeg", "m4a"))
        assertNull(PcmInfoFormatter.transcodedCodec("audio/opus", "opus"))
        assertNull(PcmInfoFormatter.transcodedCodec("audio/mpeg", "MP3"))
        assertNull(PcmInfoFormatter.transcodedCodec("audio/flac", "flac"))
        assertNull(PcmInfoFormatter.transcodedCodec(null, "flac"))
    }
}
