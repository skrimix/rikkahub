package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleThinkingConfigTest {
    private val provider = GoogleProvider(OkHttpClient())

    @Test
    fun `thinking off uses low for Gemini models without minimal support`() {
        listOf(
            "gemini-3.7-flash",
            "gemini-3.8-flash",
            "models/gemini-3.8-flash-preview",
            "GEMINI-3.8-FLASH",
            "gemini-3-pro-preview",
            "gemini-3.1-pro-preview",
        ).forEach { modelId ->
            assertEquals(modelId, levelConfig("low"), thinkingConfig(modelId))
        }
    }

    @Test
    fun `thinking off preserves minimal for older Flash models`() {
        listOf(
            "gemini-3-flash-preview",
            "gemini-3.1-flash-lite-preview",
            "gemini-3.1-flash-lite-image",
            "gemini-3.5-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.6-flash",
        ).forEach { modelId ->
            assertEquals(modelId, levelConfig("minimal"), thinkingConfig(modelId))
        }
    }

    @Test
    fun `thinking off uses upstream minimal level for Gemini 4`() {
        assertEquals(levelConfig("minimal"), thinkingConfig("gemini-4-flash"))
    }

    @Test
    fun `thinking level models map all reasoning levels including xhigh and max`() {
        assertNull(thinkingConfig("gemini-4-neon", ReasoningLevel.AUTO)["thinkingLevel"])
        assertEquals(
            "minimal",
            thinkingConfig("gemini-3-flash-preview", ReasoningLevel.OFF)["thinkingLevel"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "low",
            thinkingConfig("gemini-4-neon", ReasoningLevel.LOW)["thinkingLevel"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "medium",
            thinkingConfig("gemini-4-neon", ReasoningLevel.MEDIUM)["thinkingLevel"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "high",
            thinkingConfig("gemini-4-neon", ReasoningLevel.HIGH)["thinkingLevel"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "xhigh",
            thinkingConfig("gemini-4-neon", ReasoningLevel.XHIGH)["thinkingLevel"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "xhigh",
            thinkingConfig("gemini-4-neon", ReasoningLevel.MAX)["thinkingLevel"]?.jsonPrimitive?.content,
        )
        assertTrue(thinkingConfig("gemini-4-neon", ReasoningLevel.MAX)["includeThoughts"]!!.jsonPrimitive.boolean)

        listOf(
            ReasoningLevel.LOW to "low",
            ReasoningLevel.MEDIUM to "medium",
            ReasoningLevel.HIGH to "high",
            ReasoningLevel.XHIGH to "xhigh",
            ReasoningLevel.MAX to "xhigh",
        ).forEach { (reasoningLevel, expected) ->
            assertEquals(levelConfig(expected), thinkingConfig("gemini-3.8-flash", reasoningLevel))
        }
        assertEquals(
            buildJsonObject { put("includeThoughts", true) },
            thinkingConfig("gemini-3.8-flash", ReasoningLevel.AUTO),
        )
    }

    @Test
    fun `legacy reasoning models continue using thinkingBudget`() {
        val flashOff = thinkingConfig("gemini-2.5-flash", ReasoningLevel.OFF)
        assertEquals(0, flashOff["thinkingBudget"]?.jsonPrimitive?.int)
        assertFalse(flashOff["includeThoughts"]!!.jsonPrimitive.boolean)

        val proOff = thinkingConfig("gemini-2.5-pro", ReasoningLevel.OFF)
        assertNull(proOff["thinkingBudget"])
        assertTrue(proOff["includeThoughts"]!!.jsonPrimitive.boolean)

        assertEquals(
            16_000,
            thinkingConfig("gemini-2.5-pro", ReasoningLevel.XHIGH)["thinkingBudget"]?.jsonPrimitive?.int,
        )
        assertEquals(
            32_000,
            thinkingConfig("gemini-2.5-pro", ReasoningLevel.MAX)["thinkingBudget"]?.jsonPrimitive?.int,
        )
    }

    private fun levelConfig(level: String) = buildJsonObject {
        put("includeThoughts", true)
        put("thinkingLevel", level)
    }

    private fun thinkingConfig(
        modelId: String,
        reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    ): JsonObject {
        val method = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody",
            List::class.java,
            TextGenerationParams::class.java,
        )
        method.isAccessible = true
        val body = method.invoke(
            provider,
            listOf(UIMessage.user("Translate hello into French")),
            TextGenerationParams(
                model = Model(modelId = modelId, abilities = listOf(ModelAbility.REASONING)),
                reasoningLevel = reasoningLevel,
            ),
        ) as JsonObject
        return body["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
    }
}
