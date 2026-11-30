package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The colour keys of an encoder's format (MediaFormat's numbers) as the `colr` box's code points. */
class VideoColorTest {

    @Test
    fun theStandardsAndCurvesAndranges() {
        // BT.709, the SDR curve, limited range: HD as most cameras record it.
        assertEquals(VideoColor(1, 1, 1, false), VideoColor.of(1, 3, 2))
        // BT.601: PAL's primaries, NTSC's, and the same matrix for both.
        assertEquals(VideoColor(5, 1, 6, true), VideoColor.of(2, 3, 1))
        assertEquals(VideoColor(6, 1, 6, true), VideoColor.of(4, 3, 1))
        // BT.2020 with HLG, and with PQ (ST 2084); a linear curve.
        assertEquals(VideoColor(9, 18, 9, false), VideoColor.of(6, 7, 2))
        assertEquals(VideoColor(9, 16, 9, false), VideoColor.of(6, 6, 2))
        assertEquals(8, VideoColor.of(1, 1, 2)!!.transfer)
    }

    @Test
    fun whatTheFormatDoesntSayIsUnspecified() {
        assertEquals(VideoColor(2, 2, 2, true), VideoColor.of(null, null, 1))
        assertEquals(VideoColor(2, 1, 2, false), VideoColor.of(null, 3, null))
        // A standard Android has no code point for: unspecified too.
        assertEquals(VideoColor(2, 2, 2, false), VideoColor.of(99, null, null))
    }

    @Test
    fun aFormatThatSaysNothingGetsNoBox() {
        assertNull(VideoColor.of(null, null, null))
    }

    @Test
    fun mp4TimesCountFrom1904() {
        assertEquals(2_082_844_800L, Mp4Writer.mp4Time(0L))
        assertEquals(2_082_844_800L + 1_612_325_106L, Mp4Writer.mp4Time(1_612_325_106_999L))
    }
}
