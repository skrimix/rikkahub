package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.CodeModeCallRecord
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.codemode.CODEMODE_TOOL_NAME
import me.rerere.rikkahub.ui.components.richtext.CodeHighlightText
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.ui.components.FormItem

private const val CODE_SUMMARY_MAX_LINES = 10
private const val CALL_SUMMARY_MAX_ITEMS = 6
private const val OUTPUT_SUMMARY_MAX_LINES = 6
private const val COLLAPSED_MAX_ARG_ENTRIES = 3
private const val COLLAPSED_ARG_MAX_LINES = 2
private const val COLLAPSED_ERROR_MAX_LINES = 2
private const val PRETTY_PRINT_THRESHOLD_CHARS = 60

private val NestedCallOuterCorner = 12.dp
private val NestedCallInnerCorner = 4.dp
private val SummaryStatusWidth = 12.dp
private val SummaryRowSpacing = 6.dp
private val SummaryBodyIndent = SummaryStatusWidth + SummaryRowSpacing
private val DetailStatusWidth = 14.dp
private val DetailRowSpacing = 8.dp
private val DetailBodyIndent = DetailStatusWidth + DetailRowSpacing

private val HEADER_STRIP_REGEX =
    Regex("^Script (?:completed|failed)\\nWall time [\\d.]+ seconds\\nOutput:\\n+")
private val WHITESPACE_REGEX = Regex("\\s+")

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
        var showAllCalls by remember(calls.size) { mutableStateOf(false) }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (calls.isNotEmpty()) {
                val visibleCalls = if (showAllCalls) calls else calls.take(CALL_SUMMARY_MAX_ITEMS)
                Column(
                    modifier = Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    visibleCalls.fastForEach { call ->
                        NestedCallSummaryRow(call = call)
                    }
                    if (calls.size > CALL_SUMMARY_MAX_ITEMS) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .padding(start = SummaryBodyIndent)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .clickable { showAllCalls = !showAllCalls }
                                .padding(vertical = 2.dp, horizontal = 2.dp),
                        ) {
                            if (!showAllCalls) {
                                Text(
                                    text = "+${calls.size - CALL_SUMMARY_MAX_ITEMS}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                imageVector = if (showAllCalls) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        calls.fastForEachIndexed { index, call ->
                            val topCorner = if (index == 0) NestedCallOuterCorner else NestedCallInnerCorner
                            val bottomCorner = if (index == calls.lastIndex) NestedCallOuterCorner else NestedCallInnerCorner
                            NestedCallCard(
                                call = call,
                                shape = RoundedCornerShape(
                                    topStart = topCorner,
                                    topEnd = topCorner,
                                    bottomStart = bottomCorner,
                                    bottomEnd = bottomCorner,
                                ),
                            )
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
private fun NestedCallSummaryRow(call: CodeModeCallRecord) {
    val statusSymbol = statusSymbolOf(call.status)
    val statusColor = statusColorOf(call.status)
    val durationText = remember(call.durationMs) { formatCallDuration(call.durationMs) }
    val argEntries = remember(call.argsPreview) { parseCodeModeArgsPreview(call.argsPreview) }
    val compactArgs = remember(argEntries) {
        if (argEntries.isEmpty()) {
            null
        } else {
            argEntries.joinToString(", ") { entry ->
                if (entry.key != null) "${entry.key}: ${entry.value}" else entry.value
            }
        }
    }
    var expanded by remember(call) { mutableStateOf(false) }
    var summaryOverflowed by remember(call.name, compactArgs) { mutableStateOf(false) }
    val hasMultiLineDetails = remember(argEntries, call.error) {
        argEntries.any { it.expandedValue != it.value } || !call.error.isNullOrBlank()
    }
    val canExpand = summaryOverflowed || hasMultiLineDetails

    val onSurface = MaterialTheme.colorScheme.onSurface
    val argsColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    val keyColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f)
    val valueColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    val collapsedText = remember(call.name, compactArgs, onSurface, argsColor) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = onSurface)) {
                append(call.name.orEmpty())
            }
            if (!compactArgs.isNullOrBlank()) {
                withStyle(SpanStyle(color = argsColor)) {
                    append("  ")
                    append(compactArgs)
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.extraSmall)
            .then(
                if (canExpand || expanded) {
                    Modifier.clickable { expanded = !expanded }
                } else {
                    Modifier
                }
            )
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SummaryRowSpacing),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier.width(SummaryStatusWidth),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = statusSymbol,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = statusColor,
                )
            }
            if (expanded) {
                Text(
                    text = call.name.orEmpty(),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = onSurface,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = collapsedText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (it.hasVisualOverflow) summaryOverflowed = true },
                    modifier = Modifier.weight(1f),
                )
            }
            durationText?.let { dur ->
                Text(
                    text = dur,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
        }

        if (expanded) {
            if (argEntries.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = SummaryBodyIndent),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    argEntries.fastForEach { entry ->
                        val line = remember(entry, keyColor, valueColor) {
                            formatArgAnnotatedString(
                                entry = entry,
                                expanded = true,
                                keyColor = keyColor,
                                valueColor = valueColor,
                            )
                        }
                        Text(
                            text = line,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            ),
                        )
                    }
                }
            }
            if (!call.error.isNullOrBlank()) {
                Text(
                    text = call.error.orEmpty(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    ),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = SummaryBodyIndent),
                )
            }
        }
    }
}

@Composable
private fun NestedCallCard(
    call: CodeModeCallRecord,
    shape: Shape,
) {
    val statusSymbol = statusSymbolOf(call.status)
    val statusColor = statusColorOf(call.status)
    val durationText = remember(call.durationMs) { formatCallDuration(call.durationMs) }
    val argEntries = remember(call.argsPreview) { parseCodeModeArgsPreview(call.argsPreview) }
    val keyColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f)
    val valueColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)

    var expanded by remember(call) { mutableStateOf(false) }
    var nameOverflowed by remember(call.name) { mutableStateOf(false) }
    var argsOverflowed by remember(call.argsPreview) { mutableStateOf(false) }
    var errorOverflowed by remember(call.error) { mutableStateOf(false) }

    val hasHiddenDetails = remember(argEntries, call.error) {
        argEntries.size > COLLAPSED_MAX_ARG_ENTRIES ||
            argEntries.any { it.expandedValue != it.value } ||
            call.error?.contains('\n') == true
    }
    val canExpand = hasHiddenDetails || nameOverflowed || argsOverflowed || errorOverflowed

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(
                if (canExpand || expanded) {
                    Modifier.clickable { expanded = !expanded }
                } else {
                    Modifier
                }
            )
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(DetailRowSpacing),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier.width(DetailStatusWidth),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = statusSymbol,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = statusColor,
                )
            }
            Text(
                text = call.name.orEmpty(),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded && it.hasVisualOverflow) nameOverflowed = true },
                modifier = Modifier.weight(1f),
            )
            durationText?.let { dur ->
                Text(
                    text = dur,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                )
            }
            if (canExpand || expanded) {
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                )
            }
        }

        if (argEntries.isNotEmpty()) {
            val visibleEntries = if (expanded) argEntries else argEntries.take(COLLAPSED_MAX_ARG_ENTRIES)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = DetailBodyIndent),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                visibleEntries.fastForEach { entry ->
                    val line = remember(entry, expanded, keyColor, valueColor) {
                        formatArgAnnotatedString(
                            entry = entry,
                            expanded = expanded,
                            keyColor = keyColor,
                            valueColor = valueColor,
                        )
                    }
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        ),
                        maxLines = if (expanded) Int.MAX_VALUE else COLLAPSED_ARG_MAX_LINES,
                        overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                        onTextLayout = { if (!expanded && it.hasVisualOverflow) argsOverflowed = true },
                    )
                }
                if (!expanded && argEntries.size > COLLAPSED_MAX_ARG_ENTRIES) {
                    Text(
                        text = "+${argEntries.size - COLLAPSED_MAX_ARG_ENTRIES} more",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                    )
                }
            }
        }

        if (!call.error.isNullOrBlank()) {
            Text(
                text = call.error.orEmpty(),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                ),
                color = MaterialTheme.colorScheme.error,
                maxLines = if (expanded) Int.MAX_VALUE else COLLAPSED_ERROR_MAX_LINES,
                overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded && it.hasVisualOverflow) errorOverflowed = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = DetailBodyIndent),
            )
        }
    }
}

private fun formatArgAnnotatedString(
    entry: CodeModeArgEntry,
    expanded: Boolean,
    keyColor: androidx.compose.ui.graphics.Color,
    valueColor: androidx.compose.ui.graphics.Color,
): AnnotatedString = buildAnnotatedString {
    val displayValue = if (expanded) entry.expandedValue else entry.value
    if (entry.key != null) {
        val multiline = expanded && displayValue.contains('\n')
        withStyle(SpanStyle(color = keyColor, fontWeight = FontWeight.Medium)) {
            append(entry.key)
            append(if (multiline) ":\n" else ": ")
        }
        withStyle(SpanStyle(color = valueColor)) {
            append(if (multiline) displayValue.prependIndent("  ") else displayValue)
        }
    } else {
        withStyle(SpanStyle(color = valueColor)) {
            append(displayValue)
        }
    }
}

private fun statusSymbolOf(status: String?): String = when (status) {
    "ok" -> "✓"
    "error" -> "✗"
    "cancelled" -> "⊘"
    else -> "…"
}

@Composable
private fun statusColorOf(status: String?) = when (status) {
    "ok" -> MaterialTheme.colorScheme.primary
    "error" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun formatCallDuration(durationMs: Long?): String? = durationMs?.let { ms ->
    if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.1fs", ms / 1000.0)
}

internal data class CodeModeArgEntry(
    val key: String?,
    val value: String,
    val expandedValue: String = value,
)

internal fun parseCodeModeArgsPreview(raw: String?): List<CodeModeArgEntry> {
    if (raw.isNullOrBlank()) return emptyList()
    val parsedObj = runCatching { JsonInstant.parseToJsonElement(raw) }.getOrNull()?.jsonObjectOrNull
    if (parsedObj != null) {
        if (parsedObj.isEmpty()) return emptyList()
        return parsedObj.entries.map { (key, element) ->
            CodeModeArgEntry(
                key = key,
                value = formatJsonArgValue(element),
                expandedValue = formatExpandedJsonArgValue(element),
            )
        }
    }

    val scanned = scanTruncatedJsonObject(raw)
    if (scanned.isNotEmpty()) {
        return scanned
    }

    val collapsed = raw.collapseWhitespace()
    return if (collapsed.isEmpty() || collapsed == "{}") {
        emptyList()
    } else {
        val expanded = raw.normalizeNewlines().trim()
        listOf(CodeModeArgEntry(key = null, value = collapsed, expandedValue = expanded))
    }
}

private fun formatJsonArgValue(element: JsonElement): String = when (element) {
    JsonNull -> "null"
    is JsonPrimitive -> if (element.isString) {
        val collapsed = element.content.collapseWhitespace()
        collapsed.ifEmpty { "\"\"" }
    } else {
        element.content
    }

    is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ", ") { item ->
        formatNestedJsonElement(item)
    }

    is JsonObject -> element.entries.joinToString(prefix = "{", postfix = "}", separator = ", ") { (k, v) ->
        "$k: ${formatNestedJsonElement(v)}"
    }
}

private fun formatExpandedJsonArgValue(element: JsonElement): String = when (element) {
    JsonNull -> "null"
    is JsonPrimitive -> if (element.isString) {
        val normalized = element.content.normalizeNewlines().trimEnd()
        normalized.ifEmpty { "\"\"" }
    } else {
        element.content
    }

    is JsonArray, is JsonObject -> {
        val compact = formatJsonArgValue(element)
        if (compact.length > PRETTY_PRINT_THRESHOLD_CHARS) {
            JsonInstantPretty.encodeToString(element)
        } else {
            compact
        }
    }
}

private fun formatNestedJsonElement(element: JsonElement): String = when (element) {
    JsonNull -> "null"
    is JsonPrimitive -> if (element.isString) {
        "\"${element.content.collapseWhitespace()}\""
    } else {
        element.content
    }

    is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ", ") {
        formatNestedJsonElement(it)
    }

    is JsonObject -> element.entries.joinToString(prefix = "{", postfix = "}", separator = ", ") { (k, v) ->
        "$k: ${formatNestedJsonElement(v)}"
    }
}

/**
 * Best-effort parser for `args_preview` strings that were truncated mid-JSON (e.g. `{"command":"ls -la …`).
 */
private fun scanTruncatedJsonObject(raw: String): List<CodeModeArgEntry> {
    val s = raw.trim()
    if (!s.startsWith("{")) return emptyList()
    val n = s.length
    var i = 1
    val entries = mutableListOf<CodeModeArgEntry>()

    while (i < n) {
        while (i < n && (s[i].isWhitespace() || s[i] == ',')) i++
        if (i >= n || s[i] == '}') break
        if (s[i] != '"') break

        val (rawKey, afterKey, keyClosed) = readJsonStringContent(s, i + 1)
        val key = rawKey.collapseWhitespace()
        i = afterKey
        if (!keyClosed) break

        while (i < n && s[i].isWhitespace()) i++
        if (i >= n || s[i] != ':') break
        i++
        while (i < n && s[i].isWhitespace()) i++
        if (i >= n) {
            entries.add(CodeModeArgEntry(key = key, value = "…"))
            break
        }

        when (s[i]) {
            '"' -> {
                val (strVal, afterVal, valClosed) = readJsonStringContent(s, i + 1)
                i = afterVal
                val collapsed = strVal.collapseWhitespace()
                val expanded = strVal.normalizeNewlines().trimEnd()
                val display = if (collapsed.isEmpty() && valClosed) "\"\"" else collapsed
                val displayExpanded = if (expanded.isEmpty() && valClosed) "\"\"" else expanded
                entries.add(CodeModeArgEntry(key = key, value = display, expandedValue = displayExpanded))
            }

            '[', '{' -> {
                val start = i
                var depth = 0
                var inQuotes = false
                var escaped = false
                while (i < n) {
                    val c = s[i++]
                    if (inQuotes) {
                        if (escaped) {
                            escaped = false
                        } else if (c == '\\') {
                            escaped = true
                        } else if (c == '"') {
                            inQuotes = false
                        }
                    } else {
                        when (c) {
                            '"' -> inQuotes = true
                            '[', '{' -> depth++
                            ']', '}' -> {
                                depth--
                                if (depth == 0) break
                            }
                        }
                    }
                }
                val slice = s.substring(start, i)
                entries.add(
                    CodeModeArgEntry(
                        key = key,
                        value = slice.collapseWhitespace(),
                        expandedValue = slice.normalizeNewlines().trim(),
                    )
                )
            }

            else -> {
                val start = i
                while (i < n && s[i] != ',' && s[i] != '}') i++
                val prim = s.substring(start, i).trim()
                if (prim.isNotEmpty()) {
                    entries.add(CodeModeArgEntry(key = key, value = prim))
                }
            }
        }
    }

    return entries
}

private fun readJsonStringContent(s: String, startAfterQuote: Int): Triple<String, Int, Boolean> {
    val sb = StringBuilder()
    var i = startAfterQuote
    val n = s.length
    while (i < n) {
        val c = s[i++]
        if (c == '"') return Triple(sb.toString(), i, true)
        if (c == '\\') {
            if (i >= n) break
            when (val esc = s[i++]) {
                '"', '\\', '/' -> sb.append(esc)
                'n' -> sb.append('\n')
                'r' -> Unit
                't' -> sb.append("  ")
                'b', 'f' -> Unit
                'u' -> if (i + 4 <= n) {
                    val code = s.substring(i, i + 4).toIntOrNull(16)
                    if (code != null) {
                        sb.append(code.toChar())
                        i += 4
                    } else {
                        sb.append("\\u")
                    }
                } else {
                    break
                }

                else -> sb.append(esc)
            }
        } else {
            sb.append(c)
        }
    }
    return Triple(sb.toString(), i, false)
}

private fun String.collapseWhitespace(): String = replace(WHITESPACE_REGEX, " ").trim()

private fun String.normalizeNewlines(): String = replace("\r\n", "\n").replace('\r', '\n')
