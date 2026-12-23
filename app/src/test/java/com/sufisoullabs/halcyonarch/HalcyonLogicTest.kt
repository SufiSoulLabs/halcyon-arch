package com.sufisoullabs.halcyonarch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HalcyonLogicTest {

    @Test
    fun autoWorldCyclesAcross24Hours() {
        assertEquals(HalcyonLogic.WORLD_FUJI, HalcyonLogic.resolveWorld(-1, 6.0f))
        assertEquals(HalcyonLogic.WORLD_FUJI, HalcyonLogic.resolveWorld(-1, 11.4f))
        assertEquals(HalcyonLogic.WORLD_MOMIJI, HalcyonLogic.resolveWorld(-1, 12.0f))
        assertEquals(HalcyonLogic.WORLD_MOMIJI, HalcyonLogic.resolveWorld(-1, 19.5f))
        assertEquals(HalcyonLogic.WORLD_EMBER, HalcyonLogic.resolveWorld(-1, 20.5f))
        assertEquals(HalcyonLogic.WORLD_EMBER, HalcyonLogic.resolveWorld(-1, 2.0f))
    }

    @Test
    fun pinnedWorldOverridesClock() {
        assertEquals(HalcyonLogic.WORLD_MOMIJI, HalcyonLogic.resolveWorld(0, 3.0f))
        assertEquals(HalcyonLogic.WORLD_EMBER, HalcyonLogic.resolveWorld(1, 13.0f))
        assertEquals(HalcyonLogic.WORLD_FUJI, HalcyonLogic.resolveWorld(2, 23.0f))
    }

    @Test
    fun solarTintPeaksAtMiddayAndDipsAtMidnight() {
        val noon = HalcyonLogic.computeDayTint(13.0f)
        val midnight = HalcyonLogic.computeDayTint(1.0f)
        assertTrue("Noon should be warm positive, got $noon", noon > 0.9f)
        assertTrue("Midnight should be cool negative, got $midnight", midnight < -0.9f)
    }

    @Test
    fun wmoWeatherCodesClassifyCleanly() {
        assertEquals(WeatherKind.CLEAR, HalcyonLogic.classifyWmoCode(0).first)
        assertEquals(WeatherKind.CLEAR, HalcyonLogic.classifyWmoCode(2).first)
        assertEquals(WeatherKind.RAIN, HalcyonLogic.classifyWmoCode(53).first)
        assertEquals(WeatherKind.RAIN, HalcyonLogic.classifyWmoCode(65).first)
        assertEquals(WeatherKind.RAIN, HalcyonLogic.classifyWmoCode(95).first)
        assertEquals(WeatherKind.SNOW, HalcyonLogic.classifyWmoCode(73).first)
    }

    @Test
    fun musicGlowMatchesEachWorldPalette() {
        val momiji = HalcyonLogic.musicGlowRgb(HalcyonLogic.WORLD_MOMIJI)
        val ember = HalcyonLogic.musicGlowRgb(HalcyonLogic.WORLD_EMBER)
        val fuji = HalcyonLogic.musicGlowRgb(HalcyonLogic.WORLD_FUJI)
        assertTrue("Momiji glow should be warm gold", momiji[0] > momiji[2])
        assertTrue("Ember glow should be cyan", ember[2] > ember[0])
        assertTrue("Fuji glow should be rose-pink", fuji[0] > fuji[1])
        assertTrue("All channels normalized", (momiji + ember + fuji).all { it in 0f..1f })
    }

    @Test
    fun widgetFrameSignatureDeduplicatesAndDetectsChanges() {
        val s1 = ArchWidgetRenderer.buildSignature(0, ArchFinish.OBSIDIAN, WeatherKind.CLEAR, false, 0.5f, WidgetBurst.NONE)
        val s2 = ArchWidgetRenderer.buildSignature(0, ArchFinish.OBSIDIAN, WeatherKind.CLEAR, false, 0.52f, WidgetBurst.NONE)
        val s3 = ArchWidgetRenderer.buildSignature(1, ArchFinish.OBSIDIAN, WeatherKind.CLEAR, false, 0.5f, WidgetBurst.NONE)
        val s4 = ArchWidgetRenderer.buildSignature(0, ArchFinish.TRAVERTINE, WeatherKind.CLEAR, false, 0.5f, WidgetBurst.NONE)
        val s5 = ArchWidgetRenderer.buildSignature(0, ArchFinish.OBSIDIAN, WeatherKind.RAIN, false, 0.5f, WidgetBurst.NONE)
        val s6 = ArchWidgetRenderer.buildSignature(0, ArchFinish.OBSIDIAN, WeatherKind.CLEAR, false, 0.5f, WidgetBurst.METEOR)
        assertEquals("Tiny solar drift should reuse cached loop (prevents ColorOS 16 redraw loop)", s1, s2)
        assertTrue("World change must invalidate signature", s1 != s3)
        assertTrue("Finish change must invalidate signature", s1 != s4)
        assertTrue("Weather change must invalidate signature", s1 != s5)
        assertTrue("Burst change must invalidate signature", s1 != s6)
    }

    @Test
    fun widgetCanvasSizeAdaptsAndSnapsToPreventRedrawLoops() {
        val broad4x3 = ArchWidgetRenderer.computeCanvasSize(340, 280)
        val jitter4x3 = ArchWidgetRenderer.computeCanvasSize(342, 279)
        val tall4x4 = ArchWidgetRenderer.computeCanvasSize(340, 410)
        assertTrue("4x3 should be broader than tall: $broad4x3", broad4x3.first > broad4x3.second)
        assertTrue("4x4 should be taller than wide: $tall4x4", tall4x4.second > tall4x4.first)
        assertEquals("Sub-dp ColorOS jitter must snap to same canvas size", broad4x3, jitter4x3)
        assertTrue("Pixel area stays bounded for launcher RAM", broad4x3.first * broad4x3.second <= 210_000)
    }
}
