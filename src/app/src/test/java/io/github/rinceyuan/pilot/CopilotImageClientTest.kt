package io.github.rinceyuan.pilot

import io.github.rinceyuan.pilot.network.CopilotImageClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CopilotImageClientTest {

    @Test
    fun parseImageResponseBytes_decodesValidB64Json() {
        val sample = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)
        val b64 = Base64.getEncoder().encodeToString(sample)
        val json = """{"created":1700000000,"data":[{"b64_json":"$b64"}]}"""
        assertArrayEquals(sample, CopilotImageClient.parseImageResponseBytes(json))
    }

    @Test
    fun buildEffectivePrompt_combinesPresetForBothGenerateAndEdit() {
        val beautify = CopilotImageClient.STYLE_PRESETS.first { it.id == "beautify" }
        val editOnlyPreset = CopilotImageClient.buildEffectivePrompt("", beautify, isEdit = true)
        assertTrue(editOnlyPreset.contains("美化"))

        val editWithUser = CopilotImageClient.buildEffectivePrompt("背景换亮一点", beautify, isEdit = true)
        assertTrue(editWithUser.contains("美化"))
        assertTrue(editWithUser.contains("背景换亮一点"))

        val genWithPreset = CopilotImageClient.buildEffectivePrompt("一只戴墨镜的橘猫", beautify, isEdit = false)
        assertTrue(genWithPreset.startsWith("一只戴墨镜的橘猫"))
        assertTrue(genWithPreset.contains("光影"))

        assertEquals("plain prompt", CopilotImageClient.buildEffectivePrompt(" plain prompt ", null, isEdit = false))
    }

    @Test
    fun extractErrorMessage_parsesOpenAiErrorEnvelope() {
        val raw = """{"error":{"message":"content_policy_violation","type":"invalid_request_error"}}"""
        assertEquals("content_policy_violation", CopilotImageClient.extractErrorMessage(raw))
    }

    @Test
    fun isTransientImageNetworkError_detectsConnectionAbortAndEof() {
        assertTrue(CopilotImageClient.isTransientImageNetworkError(java.net.SocketException("Software caused connection abort")))
        assertTrue(CopilotImageClient.isTransientImageNetworkError(java.io.EOFException()))
        assertTrue(CopilotImageClient.isTransientImageNetworkError(java.net.SocketTimeoutException("timeout")))
    }

    @Test
    fun parseImageResponseBytesList_decodesMultipleCandidates() {
        val img1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01)
        val img2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x02)
        val b1 = Base64.getEncoder().encodeToString(img1)
        val b2 = Base64.getEncoder().encodeToString(img2)
        val json = """{"created":1700000000,"data":[{"b64_json":"$b1"},{"b64_json":"$b2"}]}"""
        val decoded = CopilotImageClient.parseImageResponseBytesList(json)
        assertEquals(2, decoded.size)
        assertArrayEquals(img1, decoded[0])
        assertArrayEquals(img2, decoded[1])
    }

    @Test
    fun buildEffectivePrompt_addsEyeFidelityConstraintForHighQualityEdits() {
        val editHigh = CopilotImageClient.buildEffectivePrompt(
            userPrompt = "换个背景",
            preset = null,
            isEdit = true,
            quality = io.github.rinceyuan.pilot.network.ImageQualityOption.HIGH
        )
        assertTrue(editHigh.contains("五官比例"))
        assertTrue(editHigh.contains("双眼"))
    }
}
