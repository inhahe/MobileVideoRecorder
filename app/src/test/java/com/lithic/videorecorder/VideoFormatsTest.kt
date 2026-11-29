package com.lithic.videorecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoFormatsTest {

    private val fourK = VideoSize(3840, 2160)
    private val fullHd = VideoSize(1920, 1080)
    private val hd = VideoSize(1280, 720)

    @Test
    fun sizesAreWhatBothCameraAndEncoderTake() {
        val camera = listOf(fourK, fullHd, hd, VideoSize(640, 480))
        assertEquals(listOf(fourK, fullHd, hd), VideoFormats.sizes(camera) { true })
        assertEquals(listOf(fullHd, hd), VideoFormats.sizes(camera) { it != fourK })
    }

    @Test
    fun sizesAreNeverEmpty() {
        // Nothing of ours qualifies: the camera's largest 16:9 size up to 1080p.
        val camera = listOf(VideoSize(1600, 900), VideoSize(640, 480))
        assertEquals(listOf(VideoSize(1600, 900)), VideoFormats.sizes(camera) { false })
        assertEquals(listOf(hd), VideoFormats.sizes(emptyList()) { true })
    }

    @Test
    fun frameRatesNeedAFixedRangeTheStreamCanKeepUpWith() {
        assertEquals(listOf(24, 30, 60), VideoFormats.fpsChoices(setOf(15, 24, 30, 60), 60.0) { true })
        // The stream at this size tops out at 30.
        assertEquals(listOf(24, 30), VideoFormats.fpsChoices(setOf(24, 30, 60), 30.0) { true })
        // The encoder refuses 60.
        assertEquals(listOf(30), VideoFormats.fpsChoices(setOf(30, 60), 120.0) { it != 60 })
        assertEquals(listOf(30), VideoFormats.fpsChoices(emptySet(), 120.0) { true })
    }

    @Test
    fun defaultBitrateIsAboutWhatPhonesUse() {
        assertEquals(16, VideoFormats.defaultBitrateMbps(fullHd, 30))
        assertEquals(30, VideoFormats.defaultBitrateMbps(fullHd, 60))
        assertEquals(60, VideoFormats.defaultBitrateMbps(fourK, 30))
    }

    @Test
    fun previewIsTheSameShapeAndNoWiderThan1920() {
        val previews = listOf(VideoSize(3840, 2160), fullHd, VideoSize(1440, 1080), hd)
        assertEquals(fullHd, VideoFormats.previewSize(previews, fourK))
        assertEquals(fullHd, VideoFormats.previewSize(previews, hd))
        // Nothing of the shape: the video's own size.
        assertEquals(VideoSize(1000, 1000), VideoFormats.previewSize(previews, VideoSize(1000, 1000)))
    }

    @Test
    fun sizesParseAndLabel() {
        assertEquals(fullHd, VideoSize.parse("1920x1080"))
        assertNull(VideoSize.parse("1920"))
        assertNull(VideoSize.parse("0x1080"))
        assertNull(VideoSize.parse(null))
        assertEquals("1080p (1920×1080)", fullHd.label)
        assertEquals("4K (3840×2160)", fourK.label)
        assertEquals("1600×900", VideoSize(1600, 900).label)
    }

    @Test
    fun recentNamesPutTheLatestFirstWithoutRepeats() {
        assertEquals(listOf("b", "a"), Settings.mergeRecent(listOf("a", "B"), "b"))
        assertEquals(listOf("a"), Settings.mergeRecent(listOf("a"), "  "))
    }
}
