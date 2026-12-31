package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.data.ModelOption
import io.github.rinceyuan.pilot.network.buildCreateSessionConfig
import io.github.rinceyuan.pilot.ui.filterSelectableCreateModels
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CreateSessionConfigTest {

    @Test
    fun buildCreateSessionConfig_setsManualApprovalForPlanMode() {
        val planCfg = buildCreateSessionConfig("plan")
        assertEquals("on", planCfg["remoteSession"]?.jsonPrimitive?.content)
        assertEquals("plan", planCfg["mode"]?.jsonPrimitive?.content)
        assertEquals("manual", planCfg["approvalMode"]?.jsonPrimitive?.content)

        val interactiveCfg = buildCreateSessionConfig("interactive")
        assertEquals("interactive", interactiveCfg["mode"]?.jsonPrimitive?.content)
        assertNull(interactiveCfg["approvalMode"])

        val autopilotCfg = buildCreateSessionConfig("autopilot")
        assertEquals("autopilot", autopilotCfg["mode"]?.jsonPrimitive?.content)
        assertEquals("allow-all", autopilotCfg["approvalMode"]?.jsonPrimitive?.content)
    }

    @Test
    fun filterSelectableCreateModels_excludesAutoMode() {
        val models = listOf(
            ModelOption(id = "auto", name = "Auto"),
            ModelOption(id = "Auto", name = "Copilot Fusion"),
            ModelOption(id = "gemini-4-neon", name = "Gemini 4 Neon", contextTiers = listOf("default", "long_context")),
            ModelOption(id = "gpt-6.2-sol", name = "GPT-6.2 Sol", reasoningEfforts = listOf("low", "medium", "high"))
        )
        val selectable = filterSelectableCreateModels(models)
        assertEquals(listOf("gemini-4-neon", "gpt-6.2-sol"), selectable.map { it.id })
    }

    @Test
    fun formatContextTierShortLabel_formatsKnownTiers() {
        assertEquals("1M", io.github.rinceyuan.pilot.ui.chat.formatContextTierShortLabel("long_context"))
        assertEquals("200K", io.github.rinceyuan.pilot.ui.chat.formatContextTierShortLabel("default"))
        assertEquals("custom_tier", io.github.rinceyuan.pilot.ui.chat.formatContextTierShortLabel("custom_tier"))
        assertNull(io.github.rinceyuan.pilot.ui.chat.formatContextTierShortLabel(null))
        assertNull(io.github.rinceyuan.pilot.ui.chat.formatContextTierShortLabel("  "))
    }
}
