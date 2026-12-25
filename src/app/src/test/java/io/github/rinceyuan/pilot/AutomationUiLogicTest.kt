package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.ui.chat.DefaultCronPresets
import io.github.rinceyuan.pilot.ui.chat.isValidFiveFieldCron
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationUiLogicTest {

    @Test
    fun defaultCronPresets_areAllValidFiveFieldExpressions() {
        assertTrue(DefaultCronPresets.isNotEmpty())
        DefaultCronPresets.forEach { preset ->
            assertTrue("Preset ${preset.label} has invalid cron: ${preset.cron}", isValidFiveFieldCron(preset.cron))
        }
    }

    @Test
    fun isValidFiveFieldCron_rejectsMalformedFieldCounts() {
        assertTrue(isValidFiveFieldCron("0 9 * * 1-5"))
        assertTrue(isValidFiveFieldCron("  */15   *  *  *  * "))
        assertFalse(isValidFiveFieldCron(""))
        assertFalse(isValidFiveFieldCron("0 9 * *"))
        assertFalse(isValidFiveFieldCron("0 0 9 * * 1-5"))
    }
}
