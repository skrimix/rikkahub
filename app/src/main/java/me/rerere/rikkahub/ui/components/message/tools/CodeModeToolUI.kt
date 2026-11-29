package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import java.util.Locale
import me.rerere.ai.ui.CodeModeCallRecord
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.codemode.CODEMODE_TOOL_NAME
import me.rerere.rikkahub.ui.components.richtext.CodeHighlightText
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.ui.components.FormItem

private const val CODE_SUMMARY_MAX_LINES = 10
private const val CALL_SUMMARY_MAX_ITEMS = 6
private const val OUTPUT_SUMMARY_MAX_LINES = 6

private val HEADER_STRIP_REGEX =
    Regex("^Script (?:completed|failed)\\nWall time [\\d.]+ seconds\\nOutput:\\n+")

object CodeModeToolUI : ToolUIRenderer {
    override val toolName: String = CODEMODE_TOOL_NAME
    override val expectsJsonOutput: Boolean = false

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Codesandbox

    private fun codeOf(context: ToolUIContext): String? =
        context.arguments.getStringContent("code")?.takeIf { it.isNotBlank() }

    private fun metadataOf(context: ToolUIContext): CodeModeMetadata? =
        context.tool.output.firstOrNull()?.metadataAs<CodeModeMetadata>()

    private fun rawOutputText(context: ToolUIContext): String =
        context.tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    @Composable
    override fun title(context: ToolUIContext): String {
        val callsCount = metadataOf(context)?.calls?.size ?: 0
        return if (callsCount > 0) {
            stringResource(R.string.chat_message_tool_codemode_calls, callsCount)
        } else {
            stringResource(R.string.chat_message_tool_codemode)
        }
    }

    private fun cleanedOutputOf(rawOutput: String): String? =
        rawOutput.replaceFirst(HEADER_STRIP_REGEX, "").trim()
            .takeIf { it.isNotEmpty() && it != "(no output)" }

    override fun hasSummary(context: ToolUIContext): Boolean {
        val isDenied = context.tool.approvalState is ToolApprovalState.Denied
        if (!context.tool.isExecuted || isDenied) {
            return codeOf(context) != null
        }
        return metadataOf(context)?.calls?.isNotEmpty() == true ||
            cleanedOutputOf(rawOutputText(context)) != null
    }

    @Composable
    override fun Summary(context: ToolUIContext) {
        val code = remember(context) { codeOf(context) }
        val isDenied = context.tool.approvalState is ToolApprovalState.Denied
        if (!context.tool.isExecuted || isDenied) {
            code?.let {
                CodePreviewBox(code = it, loading = context.loading && !context.tool.isExecuted)
            }
            return
        }

        val calls = remember(context.tool.output) { metadataOf(context)?.calls.orEmpty() }
        val rawOutput = remember(context.tool.output) { rawOutputText(context) }
        val isFailed = remember(rawOutput) { rawOutput.startsWith("Script failed") }
        val cleanedOutput = remember(rawOutput) { cleanedOutputOf(rawOutput) }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (calls.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    calls.take(CALL_SUMMARY_MAX_ITEMS).fastForEach { call ->
                        NestedCallRow(call = call, compact = true)
                    }
                    if (calls.size > CALL_SUMMARY_MAX_ITEMS) {
                        Text(
                            text = "+${calls.size - CALL_SUMMARY_MAX_ITEMS}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (cleanedOutput != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = cleanedOutput.lineSequence().take(OUTPUT_SUMMARY_MAX_LINES).joinToString("\n"),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = if (isFailed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = OUTPUT_SUMMARY_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val code = remember(context) { codeOf(context) }
        if (code == null) {
            DefaultToolPreview(context = context)
            return
        }
        val calls = remember(context.tool.output) { metadataOf(context)?.calls.orEmpty() }
        val rawOutput = remember(context.tool.output) { rawOutputText(context) }
        val cleanedOutput = remember(rawOutput) {
            rawOutput.replaceFirst(HEADER_STRIP_REGEX, "").trim()
        }

        Column(
            modifier = Modifier
                .fillMaxHeight(0.85f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_message_tool_codemode),
                style = MaterialTheme.typography.headlineSmall,
            )

            FormItem(
                label = { Text("JavaScript") }
            ) {
                HighlightCodeBlock(
                    code = code.trim(),
                    language = "javascript",
                    style = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
                )
            }

            if (calls.isNotEmpty()) {
                FormItem(
                    label = { Text(stringResource(R.string.chat_message_tool_codemode_nested_calls)) }
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        calls.fastForEach { call ->
                            NestedCallRow(call = call, compact = false)
                        }
                    }
                }
            }

            if (context.tool.isExecuted && context.tool.approvalState !is ToolApprovalState.Denied) {
                FormItem(
                    label = { Text(stringResource(R.string.chat_message_tool_call_result)) }
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (cleanedOutput.isNotEmpty()) {
                            HighlightCodeBlock(
                                code = cleanedOutput,
                                language = "text",
                                style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp),
                            )
                        }
                        context.tool.output.filterIsInstance<UIMessagePart.Image>().fastForEach { img ->
                            ZoomableAsyncImage(
                                model = img.url,
                                contentDescription = null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodePreviewBox(code: String, loading: Boolean) {
    val preview = remember(code) {
        code.trim().lineSequence().take(CODE_SUMMARY_MAX_LINES).joinToString("\n")
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .shimmer(isLoading = loading),
    ) {
        CodeHighlightText(
            code = preview,
            language = "javascript",
            fontSize = 11.sp,
            lineHeight = 14.sp,
            maxLines = CODE_SUMMARY_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun NestedCallRow(call: CodeModeCallRecord, compact: Boolean) {
    val statusSymbol = when (call.status) {
        "ok" -> "✓"
        "error" -> "✗"
        "cancelled" -> "⊘"
        else -> "…"
    }
    val statusColor = when (call.status) {
        "ok" -> MaterialTheme.colorScheme.primary
        "error" -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val durationText = call.durationMs?.let { ms ->
        if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.1fs", ms / 1000.0)
    }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = statusSymbol,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = statusColor,
            )
            Text(
                text = call.name.orEmpty(),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            call.argsPreview?.takeIf { it.isNotBlank() }?.let { args ->
                Text(
                    text = args,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    maxLines = if (compact) 1 else 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } ?: Box(modifier = Modifier.weight(1f))
            durationText?.let { dur ->
                Text(
                    text = dur,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
        }
        if (!compact && !call.error.isNullOrBlank()) {
            Text(
                text = call.error.orEmpty(),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 16.dp),
            )
        }
    }
}
