package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.util.fastForEachIndexed
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isCommentary
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.ai.tools.codemode.CODEMODE_TOOL_NAME
import me.rerere.rikkahub.utils.JsonInstant

internal const val CHART_DISPLAY_TOOL_NAME = "chart_display"

/** A reasoning, commentary, tool, or runtime notice step displayed before the answer. */
sealed interface ThinkingStep {
    data class CommentaryStep(val text: UIMessagePart.Text) : ThinkingStep

    data class ReasoningStep(
        val reasoning: UIMessagePart.Reasoning,
    ) : ThinkingStep

    data class ToolStep(
        val tool: UIMessagePart.Tool,
    ) : ThinkingStep

    data class ServerToolStep(
        val tool: UIMessagePart.ServerTool,
    ) : ThinkingStep

    data class NoticeStep(
        val notice: UIMessagePart.Notice,
    ) : ThinkingStep
}

/**
 * 消息部分块类型，用于保持渲染顺序
 */
sealed interface MessagePartBlock {
    data class ThinkingBlock(val steps: List<ThinkingStep>) : MessagePartBlock
    data class ContentBlock(val part: UIMessagePart, val index: Int) : MessagePartBlock

    /** 成功执行的 chart_display 或 codemode 内生成的图表, 在正文中以图表卡片展示 */
    data class ChartBlock(val specJson: JsonElement, val key: String) : MessagePartBlock
}

/**
 * Groups consecutive reasoning, commentary, tools, and notices while preserving content order.
 * Successful chart displays become chart blocks; pending or failed calls remain tool steps.
 */
fun List<UIMessagePart>.groupMessageParts(): List<MessagePartBlock> {
    val result = mutableListOf<MessagePartBlock>()
    var currentThinkingSteps = mutableListOf<ThinkingStep>()

    fun flushThinkingSteps() {
        if (currentThinkingSteps.isNotEmpty()) {
            result.add(MessagePartBlock.ThinkingBlock(currentThinkingSteps.toList()))
            currentThinkingSteps = mutableListOf()
        }
    }

    this.fastForEachIndexed { index, part ->
        when (part) {
            is UIMessagePart.Text -> when {
                // 只承载 thoughtSignature 等元数据的空文本不显示，也不打断思考块
                part.text.isEmpty() -> Unit
                part.isCommentary -> currentThinkingSteps.add(ThinkingStep.CommentaryStep(part))
                else -> {
                    flushThinkingSteps()
                    result.add(MessagePartBlock.ContentBlock(part, index))
                }
            }

            is UIMessagePart.Reasoning -> {
                currentThinkingSteps.add(ThinkingStep.ReasoningStep(part))
            }

            is UIMessagePart.Tool -> {
                if (part.isSuccessfulChartDisplay()) {
                    flushThinkingSteps()
                    result.add(MessagePartBlock.ChartBlock(specJson = part.inputAsJson(), key = "$index"))
                } else {
                    currentThinkingSteps.add(ThinkingStep.ToolStep(part))
                    val codeModeCharts = part.codeModeCharts()
                    if (codeModeCharts.isNotEmpty()) {
                        flushThinkingSteps()
                        codeModeCharts.forEachIndexed { chartIdx, chartSpec ->
                            result.add(
                                MessagePartBlock.ChartBlock(
                                    specJson = chartSpec,
                                    key = "${index}_chart_$chartIdx",
                                )
                            )
                        }
                    }
                }
            }

            is UIMessagePart.ServerTool -> {
                currentThinkingSteps.add(ThinkingStep.ServerToolStep(part))
            }

            is UIMessagePart.Notice -> {
                currentThinkingSteps.add(ThinkingStep.NoticeStep(part))
            }

            else -> {
                flushThinkingSteps()
                result.add(MessagePartBlock.ContentBlock(part, index))
            }
        }
    }
    flushThinkingSteps()
    return result
}

private fun UIMessagePart.Tool.isSuccessfulChartDisplay(): Boolean {
    if (toolName != CHART_DISPLAY_TOOL_NAME || !isExecuted) return false
    val outputText = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val result = runCatching { JsonInstant.parseToJsonElement(outputText) }.getOrNull() as? JsonObject
    return (result?.get("success") as? JsonPrimitive)?.booleanOrNull == true
}

private fun UIMessagePart.Tool.codeModeCharts(): List<JsonObject> {
    if (toolName != CODEMODE_TOOL_NAME || !isExecuted) return emptyList()
    return output.firstOrNull()?.metadataAs<CodeModeMetadata>()?.charts.orEmpty()
}
