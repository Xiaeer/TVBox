package com.xiaeer.tvbox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppBackgroundConfigTest {

    @Test
    fun backgroundModeParsesKnownKeysAndFallsBackToTheme() {
        assertEquals(BackgroundMode.THEME, BackgroundMode.fromKey("theme"))
        assertEquals(BackgroundMode.DYNAMIC, BackgroundMode.fromKey("dynamic"))
        assertEquals(BackgroundMode.CUSTOM, BackgroundMode.fromKey("custom"))
        assertEquals(BackgroundMode.THEME, BackgroundMode.fromKey("unknown"))
        assertEquals(BackgroundMode.THEME, BackgroundMode.fromKey(null))
    }

    @Test
    fun backgroundConfigClampsOpacityScrimAndTrimsBlankSource() {
        val raw = AppBackgroundConfig(
            mode = BackgroundMode.CUSTOM,
            customSource = "   ",
            imageOpacityPercent = 5,
            scrimPercent = 120
        ).normalized()

        assertNull(raw.customSource)
        assertEquals(AppBackgroundConfig.MIN_IMAGE_OPACITY, raw.imageOpacityPercent)
        assertEquals(AppBackgroundConfig.MAX_SCRIM_PERCENT, raw.scrimPercent)
        assertEquals(0.15f, raw.imageAlpha, 0.0001f)
        assertEquals(0.90f, raw.scrimAlpha, 0.0001f)
    }

    @Test
    fun seekBarProgressAndPercentRoundTripInFivePercentSteps() {
        for (percent in AppBackgroundConfig.MIN_IMAGE_OPACITY..AppBackgroundConfig.MAX_IMAGE_OPACITY step AppBackgroundConfig.STEP_PERCENT) {
            val progress = AppBackgroundConfig.opacityToProgress(percent)
            assertEquals(percent, AppBackgroundConfig.progressToOpacity(progress))
        }
        for (percent in AppBackgroundConfig.MIN_SCRIM_PERCENT..AppBackgroundConfig.MAX_SCRIM_PERCENT step AppBackgroundConfig.STEP_PERCENT) {
            val progress = AppBackgroundConfig.scrimToProgress(percent)
            assertEquals(percent, AppBackgroundConfig.progressToScrim(progress))
        }
    }
}
