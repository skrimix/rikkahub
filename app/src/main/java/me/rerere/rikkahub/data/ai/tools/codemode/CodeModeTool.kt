package me.rerere.rikkahub.data.ai.tools.codemode

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import java.util.Base64
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.CodeModeCallRecord
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.ToolErrorMetadata
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME

const val CODEMODE_TOOL_NAME = "codemode"

private val EXCLUDED_TOOL_NAMES = setOf(
    CODEMODE_TOOL_NAME,
    ASK_USER_TOOL_NAME,
    "eval_javascript",
)

private const val CODEMODE_MEMORY_LIMIT_BYTES = 128L * 1024 * 1024
private const val CODEMODE_MAX_STACK_BYTES = 512L * 1024
private const val MAX_OUTPUT_CHARS_HARD_LIMIT = 4 * 1024 * 1024
private const val MAX_OUTPUT_ITEMS = 10_000
private const val ARGS_PREVIEW_MAX_CHARS = 8_000
private const val ARG_VALUE_PREVIEW_MAX_CHARS = 4_000
private const val ARGS_PREVIEW_MAX_ENTRIES = 24
private const val ERROR_PREVIEW_MAX_CHARS = 2_000
private const val CHARS_PER_TOKEN = 4

private val codecJson = Json { ignoreUnknownKeys = true }

private val CODEMODE_DESCRIPTION = """
Run JavaScript that orchestrates other tools in an async QuickJS (ES2020) sandbox.
The `code` argument is raw JavaScript (top-level `await` and `return` work; async arrow functions `async () => { ... }` also work). No Node, DOM, network, or timers — reach outside state through `tools`.
- `await tools.<name>({ ...args })` calls an active tool, resolving to its parsed JSON object/value (or string for plain-text tools) and rejecting with an Error on failure. Pending calls are cancelled when the script ends.
- Globals: `text(value)` and `return value` add output; `image(toolResultOrBase64DataUri)` attaches an image; `console.log(...)` records logs; `ALL_TOOLS`, `await searchTools(query)`, `await describeTool(name)` inspect callable tools.
- Optional first line: `// @options: {"timeout_ms": 120000, "max_output_tokens": 8000}`
""".trimIndent()

fun getCodeModeCallableTools(tools: List<Tool>): List<Tool> =
    tools.filter { it.name !in EXCLUDED_TOOL_NAMES }

/**
 * Creates the `codemode` companion tool bound to [availableTools].
 *
 * @param availableTools Untruncated tools active in the current turn so scripts receive full JSON outputs.
 * @param safeWorkspaceDir Default writable root inside workspace Rootfs (e.g. `/workspace`) for static approval checks.
 * @param saveImageBytes Persists base64 images passed to `image(...)` and returns a local file URI.
 * @param saveSpillFile Saves full script text when output exceeds `max_output_tokens` and a local Rootfs can read `/tool_outputs/...`.
 */
fun createCodeModeTool(
    availableTools: List<Tool>,
    safeWorkspaceDir: String = "/workspace",
    saveImageBytes: (suspend (bytes: ByteArray, mimeType: String) -> String)? = null,
    saveSpillFile: ((fullText: String) -> String)? = null,
    discardUnusedImageUrls: ((Set<String>) -> Unit)? = null,
): Tool {
    val callableTools = getCodeModeCallableTools(availableTools)
    return Tool(
        name = CODEMODE_TOOL_NAME,
        description = CODEMODE_DESCRIPTION,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("code", buildJsonObject {
                        put("type", "string")
                        put("description", "Raw JavaScript source to execute in the async sandbox.")
                    })
                },
                required = listOf("code"),
            )
        },
        systemPrompt = { _, _ -> buildCodeModeSystemPrompt(callableTools) },
        needsApproval = { input ->
            val rawCode = runCatching {
                input.jsonObject["code"]?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            requiresUpfrontApproval(rawCode, callableTools, safeWorkspaceDir)
        },
        execute = { input ->
            val rawCode = requireNotNull(input.jsonObject["code"]?.jsonPrimitive?.contentOrNull) {
                "code is required"
            }
            val approvalPlan = analyzeCodeModeApproval(rawCode, callableTools, safeWorkspaceDir)
            executeCodeModeScript(
                rawCode = rawCode,
                callableTools = callableTools,
                approvalPlan = approvalPlan,
                saveImageBytes = saveImageBytes,
                saveSpillFile = saveSpillFile,
                discardUnusedImageUrls = discardUnusedImageUrls,
            )
        },
    )
}

private sealed interface ScriptOutputEntry {
    data class TextItem(val text: String) : ScriptOutputEntry
    data class ConsoleLine(val line: String) : ScriptOutputEntry
    data class ImageItem(val url: String) : ScriptOutputEntry
}

internal suspend fun executeCodeModeScript(
    rawCode: String,
    callableTools: List<Tool>,
    approvalPlan: CodeModeApprovalPlan,
    saveImageBytes: (suspend (bytes: ByteArray, mimeType: String) -> String)? = null,
    saveSpillFile: ((fullText: String) -> String)? = null,
    discardUnusedImageUrls: ((Set<String>) -> Unit)? = null,
): List<UIMessagePart> = withContext(Dispatchers.Default) {
    val parsed = try {
        parseCodeModeSource(rawCode)
    } catch (e: CodeModeSourceException) {
        return@withContext listOf(
            UIMessagePart.Text("Script failed\nScript error:\n${e.message}")
        )
    }

    val toolsByName = linkedMapOf<String, Tool>()
    val descriptorJsonArray = buildJsonArray {
        for (tool in callableTools) {
            val jsName = toCodeModeIdentifier(tool.name)
            toolsByName.putIfAbsent(jsName, tool)
            toolsByName.putIfAbsent(tool.name, tool)
            add(buildJsonObject {
                put("name", tool.name)
                put("jsName", jsName)
                put("description", tool.description.trim())
            })
        }
    }

    val stateLock = Any()
    val outputEntries = mutableListOf<ScriptOutputEntry>()
    val callRecords = mutableListOf<CodeModeCallRecord>()
    val callStartMarks = mutableMapOf<Int, TimeSource.Monotonic.ValueTimeMark>()
    val emittedCharts = mutableListOf<JsonObject>()
    val allowedToolImageUrls = linkedSetOf<String>()
    var totalOutputChars = 0
    var scriptFinished = false

    fun recordOutput(entry: ScriptOutputEntry, charCost: Int) {
        synchronized(stateLock) {
            if (outputEntries.size >= MAX_OUTPUT_ITEMS || totalOutputChars + charCost > MAX_OUTPUT_CHARS_HARD_LIMIT) {
                throw IllegalStateException(
                    "Script output exceeded hard limit (${MAX_OUTPUT_CHARS_HARD_LIMIT} chars or $MAX_OUTPUT_ITEMS items). " +
                        "Summarize data in JS or write large data to a workspace file instead."
                )
            }
            totalOutputChars += charCost
            outputEntries.add(entry)
        }
    }

    val startMark = TimeSource.Monotonic.markNow()
    val parentJob = currentCoroutineContext().job
    val toolCallsJob = SupervisorJob(parentJob)

    var scriptSucceeded = false
    var scriptReturnText: String? = null
    var scriptErrorText: String? = null

    try {
        val timedResult = withTimeoutOrNull(parsed.options.timeoutMs.milliseconds) {
            quickJs(Dispatchers.IO) {
                memoryLimit = CODEMODE_MEMORY_LIMIT_BYTES
                maxStackSize = CODEMODE_MAX_STACK_BYTES
                evaluationTimeoutMillis = parsed.options.timeoutMs

                function("__cmOutput") { args ->
                    val kind = args.getOrNull(0) as? String ?: return@function Unit
                    val text = args.getOrNull(1) as? String ?: ""
                    when (kind) {
                        "text" -> recordOutput(ScriptOutputEntry.TextItem(text), text.length)
                        "console" -> recordOutput(ScriptOutputEntry.ConsoleLine(text), text.length)
                    }
                }

                function("__cmDescribeTool") { args ->
                    val queryName = (args.getOrNull(0) as? String)?.trim().orEmpty()
                    val tool = toolsByName[queryName] ?: return@function null
                    renderToolSample(tool)
                }

                function("__cmSearchTools") { args ->
                    val query = (args.getOrNull(0) as? String)?.trim().orEmpty()
                    val limit = ((args.getOrNull(1) as? Number)?.toInt() ?: 8).coerceIn(1, 50)
                    searchCallableToolsJson(callableTools, query, limit)
                }

                function("__cmScriptDone") {
                    synchronized(stateLock) { scriptFinished = true }
                    toolCallsJob.cancel()
                }

                asyncFunction("__cmImage") { args ->
                    val payloadJson = args.getOrNull(0) as? String
                        ?: error("image() expects a tool image result or a base64 data URI")
                    val resolvedUrls = resolveImageArgument(
                        payloadJson = payloadJson,
                        allowedToolImageUrls = synchronized(stateLock) { allowedToolImageUrls.toSet() },
                        saveImageBytes = saveImageBytes,
                    )
                    resolvedUrls.forEach { url ->
                        recordOutput(ScriptOutputEntry.ImageItem(url), 64)
                    }
                    resolvedUrls.size
                }

                asyncFunction("__cmCallTool") { args ->
                    val name = args.getOrNull(0) as? String ?: error("Tool name is required")
                    val rawArgsJson = args.getOrNull(1) as? String ?: "{}"
                    val target = toolsByName[name] ?: error("Tool '$name' not found")

                    val argsObj = parseToolArgumentsObject(name, rawArgsJson)
                    val argsPreview = previewArgs(argsObj)

                    if (!approvalPlan.isCallApproved(target, argsObj)) {
                        val message =
                            "Tool '${target.name}' requires user approval for these arguments"
                        synchronized(stateLock) {
                            callRecords.add(
                                CodeModeCallRecord(
                                    name = target.name,
                                    argsPreview = argsPreview,
                                    status = "error",
                                    durationMs = 0L,
                                    error = message,
                                )
                            )
                        }
                        error(message)
                    }

                    val callStart = TimeSource.Monotonic.markNow()
                    val callIndex = synchronized(stateLock) {
                        val idx = callRecords.size
                        callRecords.add(
                            CodeModeCallRecord(
                                name = target.name,
                                argsPreview = argsPreview,
                                status = "running",
                            )
                        )
                        callStartMarks[idx] = callStart
                        idx
                    }
                    try {
                        validateProvidedArgumentTypes(target, argsObj)
                        val parts = withContext(toolCallsJob + Dispatchers.IO) {
                            target.execute(argsObj)
                        }
                        val durationMs = callStart.elapsedNow().inWholeMilliseconds
                        val resultJson = marshalToolOutputForJs(
                            toolName = target.name,
                            argsObj = argsObj,
                            parts = parts,
                            onChartAccepted = { chartJson ->
                                synchronized(stateLock) { emittedCharts.add(chartJson) }
                            },
                            onImageUrlProduced = { imageUrl ->
                                synchronized(stateLock) { allowedToolImageUrls.add(imageUrl) }
                            },
                        )
                        synchronized(stateLock) {
                            callRecords[callIndex] = CodeModeCallRecord(
                                name = target.name,
                                argsPreview = argsPreview,
                                status = "ok",
                                durationMs = durationMs,
                            )
                        }
                        resultJson
                    } catch (e: CancellationException) {
                        val durationMs = callStart.elapsedNow().inWholeMilliseconds
                        val settledAfterFinish = synchronized(stateLock) {
                            callRecords[callIndex] = CodeModeCallRecord(
                                name = target.name,
                                argsPreview = argsPreview,
                                status = "cancelled",
                                durationMs = durationMs,
                            )
                            scriptFinished
                        }
                        if (settledAfterFinish) "null" else throw e
                    } catch (e: Throwable) {
                        val durationMs = callStart.elapsedNow().inWholeMilliseconds
                        val errMsg = (e.message ?: e.javaClass.simpleName).take(ERROR_PREVIEW_MAX_CHARS)
                        synchronized(stateLock) {
                            callRecords[callIndex] = CodeModeCallRecord(
                                name = target.name,
                                argsPreview = argsPreview,
                                status = "error",
                                durationMs = durationMs,
                                error = errMsg,
                            )
                        }
                        throw IllegalStateException(e.message ?: "Tool '${target.name}' failed", e)
                    }
                }

                evaluate<String?>(
                    buildQuickJsBootstrapScript(
                        toolsJson = descriptorJsonArray.toString(),
                        userSource = parsed.code,
                    )
                )
            }
        }

        if (timedResult == null) {
            scriptErrorText =
                "Script timed out: execution exceeded ${parsed.options.timeoutMs}ms"
        } else {
            val envelope = codecJson.parseToJsonElement(timedResult).jsonObject
            val ok = envelope["ok"]?.jsonPrimitive?.contentOrNull == "true"
            if (ok) {
                scriptSucceeded = true
                scriptReturnText = envelope["value"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
            } else {
                scriptErrorText = envelope["error"]?.jsonPrimitive?.contentOrNull ?: "Script execution failed"
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: QuickJsInterruptedException) {
        scriptErrorText =
            "Script timed out: execution exceeded ${parsed.options.timeoutMs}ms"
    } catch (e: QuickJsException) {
        scriptErrorText = e.message ?: "JavaScript execution failed"
    } catch (e: Throwable) {
        scriptErrorText = e.message ?: e.javaClass.simpleName
    } finally {
        toolCallsJob.cancel()
        if (parentJob.isActive) {
            withTimeoutOrNull(250.milliseconds) {
                toolCallsJob.join()
            }
        }
    }

    val wallSeconds = String.format(Locale.US, "%.1f", startMark.elapsedNow().inWholeMilliseconds / 1000.0)
    val snapshotEntries = synchronized(stateLock) { outputEntries.toList() }
    val snapshotCalls = synchronized(stateLock) {
        callRecords.mapIndexed { idx, record ->
            if (record.status == "running") {
                record.copy(
                    status = "cancelled",
                    durationMs = callStartMarks[idx]?.elapsedNow()?.inWholeMilliseconds,
                )
            } else {
                record
            }
        }
    }
    val snapshotCharts = synchronized(stateLock) { emittedCharts.toList() }
    if (discardUnusedImageUrls != null) {
        val unusedImageUrls = synchronized(stateLock) {
            val emittedUrls = outputEntries.filterIsInstance<ScriptOutputEntry.ImageItem>().mapTo(hashSetOf()) { it.url }
            allowedToolImageUrls - emittedUrls
        }
        if (unusedImageUrls.isNotEmpty()) {
            runCatching { discardUnusedImageUrls(unusedImageUrls) }
        }
    }

    formatCodeModeFinalOutput(
        succeeded = scriptSucceeded,
        wallSeconds = wallSeconds,
        entries = snapshotEntries,
        returnText = scriptReturnText,
        errorText = scriptErrorText,
        calls = snapshotCalls,
        charts = snapshotCharts,
        maxOutputTokens = parsed.options.maxOutputTokens,
        saveSpillFile = saveSpillFile,
    )
}

private fun parseToolArgumentsObject(toolName: String, rawArgsJson: String): JsonObject {
    val parsed = try {
        codecJson.parseToJsonElement(rawArgsJson.ifBlank { "{}" })
    } catch (e: Exception) {
        throw IllegalArgumentException("Invalid JSON arguments for '$toolName': ${e.message}")
    }
    return when (parsed) {
        is JsonNull -> JsonObject(emptyMap())
        is JsonObject -> parsed
        else -> throw IllegalArgumentException(
            "Tool '$toolName' expects an arguments object, got ${parsed::class.simpleName}"
        )
    }
}

private fun validateProvidedArgumentTypes(tool: Tool, args: JsonObject) {
    if (args.isEmpty()) return
    val schema = runCatching { tool.parameters() }.getOrNull() as? InputSchema.Obj ?: return
    val properties = schema.properties
    val requiredSet = schema.required?.toSet().orEmpty()
    for ((key, value) in args) {
        val propSchema = properties[key] as? JsonObject ?: continue
        if ("anyOf" in propSchema || "oneOf" in propSchema || "\$ref" in propSchema) continue
        val expectedTypes = declaredSchemaTypes(propSchema)
        if (value is JsonNull) {
            if (key in requiredSet && expectedTypes.isNotEmpty() && "null" !in expectedTypes) {
                throw IllegalArgumentException(
                    "Invalid argument '$key' for ${tool.name}: null is not allowed for required field"
                )
            }
            continue
        }
        if (expectedTypes.isEmpty()) continue
        if (expectedTypes.none { matchesJsonSchemaType(value, it) }) {
            val expectedDesc = expectedTypes.joinToString(" | ")
            val actualDesc = describeJsonValueType(value)
            throw IllegalArgumentException(
                "Invalid argument '$key' for ${tool.name}: expected $expectedDesc, got $actualDesc"
            )
        }
    }
}

private fun declaredSchemaTypes(propSchema: JsonObject): List<String> = when (val raw = propSchema["type"]) {
    is JsonPrimitive -> listOfNotNull(raw.takeIf { it.isString }?.contentOrNull)
    is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
    else -> emptyList()
}

private fun matchesJsonSchemaType(value: JsonElement, type: String): Boolean = when (type) {
    "string" -> value is JsonPrimitive && value.isString
    "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
    "number" -> value is JsonPrimitive && !value.isString && value.doubleOrNull?.isFinite() == true
    "integer" -> value is JsonPrimitive && !value.isString &&
        value.doubleOrNull?.let { it.isFinite() && it == kotlin.math.floor(it) } == true
    "array" -> value is JsonArray
    "object" -> value is JsonObject
    "null" -> value is JsonNull
    else -> true
}

private fun describeJsonValueType(value: JsonElement): String = when (value) {
    is JsonNull -> "null"
    is JsonArray -> "array"
    is JsonObject -> "object"
    is JsonPrimitive -> when {
        value.isString -> "string"
        value.booleanOrNull != null -> "boolean"
        value.doubleOrNull != null -> "number"
        else -> "primitive"
    }
}

private fun previewArgs(args: JsonObject): String? {
    if (args.isEmpty()) return null
    val compacted = buildJsonObject {
        args.entries.take(ARGS_PREVIEW_MAX_ENTRIES).forEach { (key, value) ->
            put(key, truncateArgElement(value))
        }
    }
    val raw = compacted.toString()
    return if (args.size <= ARGS_PREVIEW_MAX_ENTRIES && raw.length <= ARGS_PREVIEW_MAX_CHARS) {
        raw
    } else {
        raw.removeSuffix("}").take(ARGS_PREVIEW_MAX_CHARS - 1) + "…"
    }
}

private fun truncateArgElement(element: JsonElement): JsonElement = when (element) {
    is JsonPrimitive -> if (element.isString && element.content.length > ARG_VALUE_PREVIEW_MAX_CHARS) {
        JsonPrimitive(element.content.take(ARG_VALUE_PREVIEW_MAX_CHARS - 1) + "…")
    } else {
        element
    }

    is JsonArray -> {
        val capped = buildJsonArray {
            element.take(ARGS_PREVIEW_MAX_ENTRIES).forEach { add(truncateArgElement(it)) }
        }
        val raw = capped.toString()
        if (element.size <= ARGS_PREVIEW_MAX_ENTRIES && raw.length <= ARG_VALUE_PREVIEW_MAX_CHARS) {
            capped
        } else {
            JsonPrimitive(raw.removeSuffix("]").take(ARG_VALUE_PREVIEW_MAX_CHARS - 2) + "…]")
        }
    }

    is JsonObject -> {
        val capped = buildJsonObject {
            element.entries.take(ARGS_PREVIEW_MAX_ENTRIES).forEach { (k, v) ->
                put(k, truncateArgElement(v))
            }
        }
        val raw = capped.toString()
        if (element.size <= ARGS_PREVIEW_MAX_ENTRIES && raw.length <= ARG_VALUE_PREVIEW_MAX_CHARS) {
            capped
        } else {
            JsonPrimitive(raw.removeSuffix("}").take(ARG_VALUE_PREVIEW_MAX_CHARS - 2) + "…}")
        }
    }
}

/**
 * Converts a RikkaHub tool's [UIMessagePart] list into a JSON-encoded string that JS `JSON.parse`s.
 */
private fun marshalToolOutputForJs(
    toolName: String,
    argsObj: JsonObject,
    parts: List<UIMessagePart>,
    onChartAccepted: (JsonObject) -> Unit,
    onImageUrlProduced: (String) -> Unit,
): String {
    val textParts = parts.filterIsInstance<UIMessagePart.Text>()
    val imageParts = parts.filterIsInstance<UIMessagePart.Image>()
    imageParts.forEach { onImageUrlProduced(it.url) }

    val combinedText = textParts.joinToString("\n") { it.text }
    val parsedJson = if (combinedText.isNotBlank()) {
        runCatching { codecJson.parseToJsonElement(combinedText) }.getOrNull()
    } else {
        null
    }

    val hasExplicitToolError = parts.any { it.metadataAs<ToolErrorMetadata>()?.isError == true }
    if (hasExplicitToolError || (toolName.startsWith("mcp__") && combinedText.startsWith("Failed to execute MCP tool:"))) {
        throw IllegalStateException(combinedText.trim().ifBlank { "Tool '$toolName' returned an error" })
    }

    // Surface structured tool-level errors (e.g. invalid chart spec, Shizuku/Calendar/Memory errors) as JS rejections.
    if (parsedJson is JsonObject) {
        val errorCode = (parsedJson["error"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        if (errorCode != null && !toolName.startsWith("mcp__")) {
            val detail = (parsedJson["message"] as? JsonPrimitive)?.contentOrNull
            throw IllegalArgumentException(if (!detail.isNullOrBlank()) "$errorCode: $detail" else errorCode)
        }
        if (toolName == "chart_display" && parsedJson["success"]?.jsonPrimitive?.contentOrNull == "true") {
            onChartAccepted(argsObj)
        }
    }

    val jsElement: JsonElement = when {
        parsedJson is JsonObject && imageParts.isNotEmpty() -> {
            JsonObject(
                parsedJson.toMutableMap().apply {
                    put("images", buildJsonArray { imageParts.forEach { add(JsonPrimitive(it.url)) } })
                }
            )
        }
        parsedJson != null -> parsedJson
        imageParts.isNotEmpty() -> buildJsonObject {
            if (combinedText.isNotEmpty()) put("text", combinedText)
            put("images", buildJsonArray { imageParts.forEach { add(JsonPrimitive(it.url)) } })
        }
        else -> JsonPrimitive(combinedText)
    }

    return codecJson.encodeToString(JsonElement.serializer(), jsElement)
}

private data class DetectedImage(val mimeType: String, val bytes: ByteArray)

private suspend fun resolveImageArgument(
    payloadJson: String,
    allowedToolImageUrls: Set<String>,
    saveImageBytes: (suspend (bytes: ByteArray, mimeType: String) -> String)?,
): List<String> {
    val element = codecJson.parseToJsonElement(payloadJson)
    when (element) {
        is JsonPrimitive -> {
            val str = element.contentOrNull ?: error("Invalid image argument")
            if (str in allowedToolImageUrls) return listOf(str)
            val detected = decodeAndValidateBase64DataUri(str)
            return listOf(persistImageOrDataUri(detected, saveImageBytes))
        }
        is JsonObject -> {
            // Tool result containing `images: [...]` (e.g. from `workspace_read_file` on an image)
            (element["images"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { arr ->
                val urls = arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (urls.isEmpty() || urls.any { it !in allowedToolImageUrls }) {
                    error("image() only accepts image URLs produced by tools in this script run or base64 data URIs")
                }
                return urls
            }
            (element["url"] as? JsonPrimitive)?.contentOrNull?.let { url ->
                if (url in allowedToolImageUrls) return listOf(url)
                if (url.startsWith("data:", ignoreCase = true)) {
                    val detected = decodeAndValidateBase64DataUri(url)
                    return listOf(persistImageOrDataUri(detected, saveImageBytes))
                }
                error("image() does not accept arbitrary external or local URLs; pass a tool image result or base64 data URI")
            }
            (element["image_url"] as? JsonPrimitive)?.contentOrNull?.let { dataUri ->
                val detected = decodeAndValidateBase64DataUri(dataUri)
                return listOf(persistImageOrDataUri(detected, saveImageBytes))
            }
            if ((element["type"] as? JsonPrimitive)?.contentOrNull == "image") {
                val data = (element["data"] as? JsonPrimitive)?.contentOrNull
                    ?: error("image block requires a `data` string")
                val uri = if (data.startsWith("data:", ignoreCase = true)) data else "data:image/png;base64,$data"
                val detected = decodeAndValidateBase64DataUri(uri)
                return listOf(persistImageOrDataUri(detected, saveImageBytes))
            }
            error("image() expects a base64 data URI, `{ type: \"image\", data }`, or a tool result containing `images`")
        }
        else -> error("image() expects a base64 data URI or image object")
    }
}

private fun decodeAndValidateBase64DataUri(uri: String): DetectedImage {
    val lower = uri.lowercase(Locale.ROOT)
    require(!lower.startsWith("http:") && !lower.startsWith("https:")) {
        "Remote image URLs are not supported in image(); pass a base64 data URI instead"
    }
    val comma = uri.indexOf(',')
    require(lower.startsWith("data:") && comma > 5 && ";base64" in lower.substring(5, comma)) {
        "image() requires a base64 data URI (`data:image/png;base64,...`)"
    }
    val cleanBase64 = uri.substring(comma + 1).replace(Regex("\\s+"), "")
    val bytes = try {
        Base64.getDecoder().decode(cleanBase64)
    } catch (_: IllegalArgumentException) {
        error("Invalid base64 image data")
    }
    require(bytes.size >= 12) { "Image data is too short" }
    val mimeType = detectSupportedImageMime(bytes)
        ?: error("Unsupported image format; only PNG, JPEG, GIF, and WebP are supported")
    return DetectedImage(mimeType = mimeType, bytes = bytes)
}

private fun detectSupportedImageMime(bytes: ByteArray): String? {
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF
    val b3 = bytes[3].toInt() and 0xFF
    return when {
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47 -> "image/png"
        // JPEG: FF D8 FF
        b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF -> "image/jpeg"
        // GIF87a / GIF89a
        b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38 -> "image/gif"
        // RIFF....WEBP
        b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            (bytes[8].toInt() and 0xFF) == 0x57 &&
            (bytes[9].toInt() and 0xFF) == 0x45 &&
            (bytes[10].toInt() and 0xFF) == 0x42 &&
            (bytes[11].toInt() and 0xFF) == 0x50 -> "image/webp"
        else -> null
    }
}

private suspend fun persistImageOrDataUri(
    detected: DetectedImage,
    saveImageBytes: (suspend (bytes: ByteArray, mimeType: String) -> String)?,
): String {
    if (saveImageBytes != null) {
        return saveImageBytes(detected.bytes, detected.mimeType)
    }
    val encoded = Base64.getEncoder().encodeToString(detected.bytes)
    return "data:${detected.mimeType};base64,$encoded"
}

private fun searchCallableToolsJson(
    callableTools: List<Tool>,
    query: String,
    limit: Int,
): String {
    val terms = query.lowercase(Locale.ROOT)
        .split(Regex("[^a-z0-9_]+"))
        .filter { it.isNotEmpty() }

    val ranked = if (terms.isEmpty()) {
        callableTools.take(limit)
    } else {
        callableTools
            .map { tool ->
                val nameLower = tool.name.lowercase(Locale.ROOT)
                val descLower = tool.description.lowercase(Locale.ROOT)
                val score = terms.sumOf { term ->
                    var s = 0
                    if (nameLower == term) s += 10
                    else if (term in nameLower) s += 5
                    if (term in descLower) s += 2
                    s
                }
                tool to score
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    return buildJsonArray {
        ranked.forEach { tool ->
            add(buildJsonObject {
                put("name", toCodeModeIdentifier(tool.name))
                if (toCodeModeIdentifier(tool.name) != tool.name) {
                    put("rawName", tool.name)
                }
                put("description", tool.description.trim())
            })
        }
    }.toString()
}

private fun formatCodeModeFinalOutput(
    succeeded: Boolean,
    wallSeconds: String,
    entries: List<ScriptOutputEntry>,
    returnText: String?,
    errorText: String?,
    calls: List<CodeModeCallRecord>,
    charts: List<JsonObject>,
    maxOutputTokens: Int,
    saveSpillFile: ((fullText: String) -> String)?,
): List<UIMessagePart> {
    val textItems = mutableListOf<String>()
    val consoleLines = mutableListOf<String>()
    val imageUrls = mutableListOf<String>()

    for (entry in entries) {
        when (entry) {
            is ScriptOutputEntry.TextItem -> textItems.add(entry.text)
            is ScriptOutputEntry.ConsoleLine -> consoleLines.add(entry.line)
            is ScriptOutputEntry.ImageItem -> imageUrls.add(entry.url)
        }
    }
    if (succeeded && returnText != null) {
        textItems.add(returnText)
    }

    val bodySections = mutableListOf<String>()
    if (textItems.size == 1) {
        bodySections.add(textItems[0])
    } else if (textItems.size > 1) {
        textItems.forEachIndexed { idx, item ->
            bodySections.add("==> text ${idx + 1}/${textItems.size} <==\n$item")
        }
    }

    if (consoleLines.isNotEmpty()) {
        bodySections.add("<console_output>\n${consoleLines.joinToString("\n")}\n</console_output>")
    }

    if (!succeeded) {
        val callSummary = if (calls.isEmpty()) {
            "No tool calls were made."
        } else {
            "Tool calls made before the failure (side effects are not undone): " +
                calls.joinToString(", ") { "${it.name} (${it.status})" }
        }
        bodySections.add("Script error:\n${errorText ?: "Unknown error"}\n\n$callSummary")
    }

    val combinedBody = bodySections.joinToString("\n")
    val charBudget = maxOutputTokens * CHARS_PER_TOKEN
    val finalBody = if (combinedBody.length <= charBudget) {
        combinedBody
    } else {
        val headChars = charBudget / 2
        val tailChars = charBudget - headChars
        val head = combinedBody.take(headChars)
        val tail = if (tailChars > 0) combinedBody.takeLast(tailChars) else ""
        val omittedTokens = (combinedBody.length - head.length - tail.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
        val spillHint = saveSpillFile?.let { saver ->
            runCatching { saver(combinedBody) }.getOrNull()?.let { path ->
                "\n\n[Full output saved to: $path]"
            }
        }.orEmpty()
        "Warning: truncated output (original token count: ~${(combinedBody.length + 3) / 4})\n\n" +
            "$head\n…$omittedTokens tokens truncated…\n$tail$spillHint"
    }

    val header = "${if (succeeded) "Script completed" else "Script failed"}\nWall time $wallSeconds seconds"
    val fullText = if (finalBody.isEmpty()) {
        "$header\nOutput:\n(no output)"
    } else {
        "$header\nOutput:\n\n$finalBody"
    }

    val metadata = if (calls.isNotEmpty() || charts.isNotEmpty()) {
        CodeModeMetadata(
            calls = calls.ifEmpty { null },
            charts = charts.ifEmpty { null },
        ).toMetadata()
    } else {
        null
    }

    return buildList {
        add(UIMessagePart.Text(text = fullText, metadata = metadata))
        imageUrls.distinct().forEach { url ->
            add(UIMessagePart.Image(url = url))
        }
    }
}

/**
 * Builds the self-contained QuickJS bootstrap wrapper.
 *
 * Captures host bindings before user code runs, deletes raw `__cm*` bridges from `globalThis`,
 * installs `tools` (with a fuzzy typo-suggesting `Proxy`), `ALL_TOOLS`, `describeTool`,
 * `searchTools`, `text`, `image`, `exit`, and `console`, and supports:
 * - async arrow / function expressions (`async () => { ... }`)
 * - single async expressions (`await tools.shizuku_status()`)
 * - multi-statement async function bodies (`const x = await ...; return x;`)
 */
private fun buildQuickJsBootstrapScript(
    toolsJson: String,
    userSource: String,
): String = """
await (async () => {
    const callToolHost = globalThis.__cmCallTool;
    const outputHost = globalThis.__cmOutput;
    const imageHost = globalThis.__cmImage;
    const describeHost = globalThis.__cmDescribeTool;
    const searchHost = globalThis.__cmSearchTools;
    const scriptDoneHost = globalThis.__cmScriptDone;
    delete globalThis.__cmCallTool;
    delete globalThis.__cmOutput;
    delete globalThis.__cmImage;
    delete globalThis.__cmDescribeTool;
    delete globalThis.__cmSearchTools;
    delete globalThis.__cmScriptDone;

    const stringify = JSON.stringify;
    const parse = JSON.parse;
    const ErrorCtor = Error;
    const TypeErrorCtor = TypeError;
    const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
    const EXIT_SENTINEL = Symbol("codemode.exit");

    function formatError(err) {
        if (err instanceof ErrorCtor) {
            const head = err.message ? err.name + ": " + err.message : String(err.name);
            const stack = typeof err.stack === "string"
                ? err.stack.split("\n").map(l => l.trimEnd()).filter(Boolean).join("\n")
                : "";
            return stack ? head + "\n" + stack : head;
        }
        return formatValue(err);
    }

    function safeStringify(val) {
        try {
            return stringify(val);
        } catch (_) {
            const seen = new WeakSet();
            return stringify(val, (_k, v) => {
                if (typeof v === "bigint") return v.toString();
                if (typeof v === "object" && v !== null) {
                    if (seen.has(v)) return "[Circular]";
                    seen.add(v);
                }
                return v;
            });
        }
    }

    function formatValue(val) {
        if (typeof val === "string") return val;
        if (typeof val === "bigint") return val.toString();
        if (val instanceof ErrorCtor) return formatError(val);
        if (typeof val === "number" || typeof val === "boolean" || val == null) return String(val);
        try {
            const s = safeStringify(val);
            return s === undefined ? String(val) : s;
        } catch (_) {
            return String(val);
        }
    }

    function returnValueText(val) {
        if (val === undefined) return null;
        if (typeof val === "string") return val;
        if (typeof val === "bigint") return val.toString();
        if (typeof val === "number" || typeof val === "boolean" || val === null) return String(val);
        const s = safeStringify(val);
        return s === undefined ? null : s;
    }

    const descriptors = parse(${JsonPrimitive(toolsJson)});
    const rawTools = Object.create(null);
    const allTools = [];

    for (const desc of descriptors) {
        const invoke = async (args) => {
            if (args !== undefined && args !== null && (typeof args !== "object" || Array.isArray(args))) {
                throw new TypeErrorCtor(
                    "tools." + desc.jsName + " expects an arguments object (or no arguments), got " +
                    (Array.isArray(args) ? "an array" : typeof args)
                );
            }
            const argsJson = args == null ? "{}" : stringify(args);
            const resJson = await callToolHost(desc.name, argsJson);
            return resJson == null ? undefined : parse(resJson);
        };
        if (!(desc.jsName in rawTools)) {
            rawTools[desc.jsName] = invoke;
            allTools.push(Object.freeze({ name: desc.jsName, description: desc.description }));
        }
        if (!(desc.name in rawTools)) {
            rawTools[desc.name] = invoke;
        }
    }
    Object.freeze(rawTools);
    Object.freeze(allTools);

    const normalizeKey = (s) => s.toLowerCase().replace(/[^a-z0-9]/g, "");
    const knownNames = allTools.map(t => t.name);
    const toolsProxy = new Proxy(rawTools, {
        get(target, prop, receiver) {
            if (
                typeof prop !== "string" ||
                prop in target ||
                prop in Object.prototype ||
                prop === "then" ||
                prop === "toJSON"
            ) {
                return Reflect.get(target, prop, receiver);
            }
            const wanted = normalizeKey(prop);
            const exact = knownNames.filter(n => normalizeKey(n) === wanted);
            const close = exact.length > 0
                ? exact
                : knownNames.filter(n => wanted && (normalizeKey(n).includes(wanted) || wanted.includes(normalizeKey(n))));
            let msg = "tools." + prop + " does not exist.";
            if (close.length > 0) {
                msg += " Did you mean " + close.slice(0, 5).map(n => "tools." + n).join(", ") + "?";
            } else if (knownNames.length > 0 && knownNames.length <= 20) {
                msg += " Available: " + knownNames.join(", ") + ".";
            }
            throw new TypeErrorCtor(msg);
        }
    });

    const consoleObj = Object.freeze({
        log: (...args) => outputHost("console", args.map(formatValue).join(" ")),
        info: (...args) => outputHost("console", args.map(formatValue).join(" ")),
        warn: (...args) => outputHost("console", args.map(formatValue).join(" ")),
        error: (...args) => outputHost("console", args.map(formatValue).join(" ")),
        debug: (...args) => outputHost("console", args.map(formatValue).join(" ")),
    });

    globalThis.tools = toolsProxy;
    globalThis.ALL_TOOLS = allTools;
    globalThis.console = consoleObj;
    globalThis.text = (val) => {
        const rendered = returnValueText(val);
        outputHost("text", rendered === null ? "undefined" : rendered);
    };
    globalThis.image = async (val) => {
        if (val === undefined || val === null) {
            throw new TypeErrorCtor("image() requires a tool image result or base64 data URI");
        }
        await imageHost(stringify(val));
    };
    globalThis.exit = () => {
        throw EXIT_SENTINEL;
    };
    globalThis.describeTool = async (name) => {
        if (typeof name !== "string") throw new TypeErrorCtor("describeTool(name) expects a string");
        const res = describeHost(name);
        return res == null ? undefined : res;
    };
    globalThis.searchTools = async (query, opts) => {
        if (typeof query !== "string") throw new TypeErrorCtor("searchTools(query) expects a string");
        const limit = opts && typeof opts === "object" && typeof opts.limit === "number" ? opts.limit : 8;
        return parse(searchHost(query, limit));
    };

    const code = ${JsonPrimitive(userSource)};
    function skipTrivia(s, pos) {
        const len = s.length;
        let i = pos;
        while (i < len) {
            const c = s.charCodeAt(i);
            if (c === 32 || c === 9 || c === 10 || c === 13 || c === 0xfeff) {
                i++;
            } else if (c === 47 && i + 1 < len && s.charCodeAt(i + 1) === 47) {
                i += 2;
                while (i < len && s.charCodeAt(i) !== 10 && s.charCodeAt(i) !== 13) i++;
            } else if (c === 47 && i + 1 < len && s.charCodeAt(i + 1) === 42) {
                i += 2;
                while (i + 1 < len && !(s.charCodeAt(i) === 42 && s.charCodeAt(i + 1) === 47)) i++;
                i = Math.min(len, i + 2);
            } else {
                break;
            }
        }
        return i;
    }

    function skipStringOrTemplate(s, pos) {
        const len = s.length;
        const quote = s.charCodeAt(pos);
        let i = pos + 1;
        while (i < len) {
            const c = s.charCodeAt(i);
            if (c === 92) {
                i += 2;
                continue;
            }
            if (c === quote) return i + 1;
            if (quote === 96 && c === 36 && i + 1 < len && s.charCodeAt(i + 1) === 123) {
                i += 2;
                let depth = 1;
                while (i < len && depth > 0) {
                    const ic = s.charCodeAt(i);
                    if (ic === 39 || ic === 34 || ic === 96) {
                        i = skipStringOrTemplate(s, i);
                        continue;
                    }
                    if (ic === 47 && i + 1 < len && (s.charCodeAt(i + 1) === 47 || s.charCodeAt(i + 1) === 42)) {
                        i = skipTrivia(s, i);
                        continue;
                    }
                    if (ic === 123) depth++;
                    else if (ic === 125) depth--;
                    i++;
                }
                continue;
            }
            i++;
        }
        return len;
    }

    function trimExprSource(s) {
        const start = skipTrivia(s, 0);
        const len = s.length;
        if (start >= len) return "";
        let i = start;
        let lastCodeEnd = start;
        while (i < len) {
            const next = skipTrivia(s, i);
            if (next > i) {
                i = next;
                continue;
            }
            const c = s.charCodeAt(i);
            if (c === 59) {
                i++;
                continue;
            }
            if (c === 39 || c === 34 || c === 96) {
                i = skipStringOrTemplate(s, i);
                lastCodeEnd = i;
                continue;
            }
            i++;
            lastCodeEnd = i;
        }
        return s.slice(start, lastCodeEnd);
    }

    function findMatchingParen(s, openPos) {
        const len = s.length;
        let i = openPos + 1;
        let depth = 1;
        while (i < len && depth > 0) {
            const next = skipTrivia(s, i);
            if (next > i) {
                i = next;
                continue;
            }
            const c = s.charCodeAt(i);
            if (c === 39 || c === 34 || c === 96) {
                i = skipStringOrTemplate(s, i);
                continue;
            }
            if (c === 40) depth++;
            else if (c === 41) {
                depth--;
                if (depth === 0) return i;
            }
            i++;
        }
        return -1;
    }

    function isFunctionLiteralExpr(expr) {
        let s = expr;
        while (s.charCodeAt(0) === 40) {
            const close = findMatchingParen(s, 0);
            if (close !== s.length - 1) break;
            s = trimExprSource(s.slice(1, close));
        }
        let i = skipTrivia(s, 0);
        if (s.startsWith("async", i)) {
            const afterAsync = i + 5;
            const next = skipTrivia(s, afterAsync);
            const boundary = afterAsync >= s.length || !/[A-Za-z0-9_\x24]/.test(s[afterAsync]);
            if (boundary && next < s.length && s.slice(next, next + 2) !== "=>") {
                i = next;
            }
        }
        if (s.startsWith("function", i)) {
            const afterFn = i + 8;
            if (afterFn >= s.length || !/[A-Za-z0-9_\x24]/.test(s[afterFn])) {
                return s.charCodeAt(s.length - 1) === 125;
            }
        }
        if (s.charCodeAt(i) === 40) {
            const close = findMatchingParen(s, i);
            if (close < 0) return false;
            const afterClose = skipTrivia(s, close + 1);
            return s.slice(afterClose, afterClose + 2) === "=>";
        }
        const identMatch = /^[A-Za-z_\x24][A-Za-z0-9_\x24]*/.exec(s.slice(i));
        if (identMatch) {
            const afterIdent = skipTrivia(s, i + identMatch[0].length);
            return s.slice(afterIdent, afterIdent + 2) === "=>";
        }
        return false;
    }

    const trimmedExpr = trimExprSource(code);
    if (!trimmedExpr) {
        return stringify({ ok: true, value: null });
    }

    function compileUserCode(src, exprSrc) {
        try {
            const exprRunner = new AsyncFunction("return (\n" + exprSrc + "\n);");
            if (isFunctionLiteralExpr(exprSrc)) {
                return async (toolsArg) => {
                    const fn = await exprRunner();
                    return typeof fn === "function" ? await fn(toolsArg) : fn;
                };
            }
            return exprRunner;
        } catch (_) {
            return new AsyncFunction(src);
        }
    }

    try {
        const runner = compileUserCode(code, trimmedExpr);
        const result = await runner(toolsProxy);
        return stringify({ ok: true, value: returnValueText(result) });
    } catch (err) {
        if (err && err.name === "InternalError" && err.message === "interrupted") {
            throw err;
        }
        if (err === EXIT_SENTINEL) {
            return stringify({ ok: true, value: null });
        }
        return stringify({ ok: false, error: formatError(err) });
    } finally {
        scriptDoneHost();
    }
})()
""".trimIndent()
