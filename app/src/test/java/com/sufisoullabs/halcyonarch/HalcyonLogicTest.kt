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
}
