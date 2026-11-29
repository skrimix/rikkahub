package me.rerere.rikkahub.data.ai.tools.codemode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import java.net.URLDecoder

internal const val DEFAULT_INPUT_SCHEMA_MAX_CHARS = 16_000
internal const val DEFAULT_CODEMODE_INLINE_BUDGET = 2_000
private const val CHARS_PER_TOKEN = 4
private const val MAX_REF_EXPANSIONS = 32
private const val MAX_DEPTH = 20
private const val MAX_TAG_CHARS = 80
private const val INDENT = "  "

private val JS_IDENTIFIER_REGEX = Regex("^[A-Za-z_$][A-Za-z0-9_$]*$")
private val LINE_TERMINATORS_REGEX = Regex("[\\r\\n\\u2028\\u2029]")

private val TAG_KEYWORDS = listOf(
    "minimum",
    "exclusiveMinimum",
    "maximum",
    "exclusiveMaximum",
    "multipleOf",
    "minLength",
    "maxLength",
    "pattern",
    "format",
    "minItems",
    "maxItems",
)
private val LOWER_BOUNDS = setOf("minimum", "exclusiveMinimum", "minLength", "minItems")
private val UPPER_BOUNDS = setOf("maximum", "exclusiveMaximum", "maxLength", "maxItems")

/**
 * Converts a tool name into a valid JavaScript identifier (`mcp__srv__my-tool` -> `mcp__srv__my_tool`).
 */
internal fun toCodeModeIdentifier(name: String): String {
    if (name.isEmpty()) return "_"
    val sb = StringBuilder(name.length)
    name.forEachIndexed { index, ch ->
        val valid = if (index == 0) {
            ch in 'A'..'Z' || ch in 'a'..'z' || ch == '_' || ch == '$'
        } else {
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '$'
        }
        sb.append(if (valid) ch else '_')
    }
    return sb.toString()
}

internal fun InputSchema?.toJsonSchemaObject(): JsonObject? = when (this) {
    null -> null
    is InputSchema.Obj -> buildJsonObject {
        put("type", "object")
        put("properties", properties)
        val req = required
        if (!req.isNullOrEmpty()) {
            put("required", buildJsonArray {
                req.forEach { add(JsonPrimitive(it)) }
            })
        }
    }
}

private val BUILTIN_TOOL_RETURN_TYPES: Map<String, String> = mapOf(
    // Workspace
    "workspace_read_file" to "{ path: string; text: string } | { path: string; description: string; images: string[] }",
    "workspace_write_file" to
        "{ path: string; name: string; isDirectory: boolean; sizeBytes: number; updatedAt: number }",
    "workspace_edit_file" to
        "{ path: string; replacements: number; matchStrategy?: string; sizeBytes: number; updatedAt: number }",
    "workspace_shell" to
        "{ exitCode: number; stdout: string; stderr: string; timedOut: boolean; truncated?: boolean } | { taskId: string; status: string; logPath: string }",
    "workspace_shell_output" to
        "{ taskId: string; status: string; exitCode?: number; logPath: string; output: string; skippedBytes?: number; note?: string }",
    "workspace_shell_kill" to "{ taskId: string; status: string; exitCode?: number; logPath: string }",
    "workspace_host_path" to "{ path: string; hostPath: string; exists: boolean; isDirectory: boolean }",
    // Shizuku
    "shizuku_status" to
        "{ available: boolean; supported: boolean; permissionGranted: boolean; permissionDeniedPermanently: boolean; uid: number | null; privilege: string | null; message: string }",
    "shizuku_shell" to
        "{ stdout: string; stderr: string; exitCode: number; timedOut: boolean; truncated: boolean; uid: number | null; error: null; message: null }",
    // Web search & scraping
    "search_web" to
        "{ answer?: string; items: Array<{ id: string; index: number; title: string; url: string; text: string; publishedDate?: string; highlights?: string[] }>; images?: string[]; retrievedAt?: string }",
    "scrape_web" to
        "{ urls: Array<{ url: string; content: string; metadata?: { title?: string; description?: string; language?: string; publishedDate?: string } }>; retrievedAt?: string }",
    // Memory
    "memory_read" to "{ files: Array<{ path: string; version: string; content: string }>; not_found?: string[] }",
    "memory_write" to "{ path: string; version: string }",
    "memory_str_replace" to "{ path: string; version: string }",
    "memory_append" to "{ path: string; version: string }",
    "memory_delete" to "{ path: string; deleted: boolean }",
    "memory_list" to "{ files: Array<{ path: string; size: number; updated_at: string }> }",
    // Conversations & skills
    "recent_chats" to "Array<{ id: string; title: string; last_chat: string }>",
    "conversation_search" to "Array<{ conversation_id: string; title: string; snippet: string; date: string }>",
    "conversation_read" to
        "{ title: string; total: number; messages: Array<{ position: number; role: string; date: string; text: string }> }",
    "use_skill" to "string",
    // Local device tools
    "chart_display" to "{ success: boolean; message: string }",
    "get_time_info" to
        "{ year: number; month: number; day: number; weekday: string; weekday_en: string; weekday_index: number; date: string; time: string; datetime: string; timezone: string; utc_offset: string; timestamp_ms: number }",
    "clipboard_tool" to "{ text: string; success?: boolean }",
    "text_to_speech" to "{ success: boolean }",
    "get_screen_time" to
        "{ range: string; start: string; end: string; total_ms: number; total_minutes: number; apps: Array<{ package: string; app_name: string; total_ms: number; total_minutes: number }> }",
    "calendar_query" to
        "{ range_start: string; range_end: string; count: number; events: Array<{ id: number; title: string; description: string; location: string; start: string; end: string; all_day: boolean; calendar: string }> }",
    "calendar_create" to "{ success: boolean; event_id: number; title: string; start: string; end: string }",
    "phone_use" to "string | { text: string; images: string[] }",
)

internal fun toolReturnType(toolName: String): String =
    BUILTIN_TOOL_RETURN_TYPES[toolName] ?: "unknown"

internal fun schemaToTypeScript(
    schema: InputSchema?,
    maxChars: Int = DEFAULT_INPUT_SCHEMA_MAX_CHARS,
    includeComments: Boolean = true,
): String {
    val jsonSchema = schema.toJsonSchemaObject() ?: return "Record<string, unknown>"
    return jsonSchemaToTypeScript(jsonSchema, maxChars, includeComments)
}

internal fun jsonSchemaToTypeScript(
    schema: JsonElement,
    maxChars: Int = DEFAULT_INPUT_SCHEMA_MAX_CHARS,
    includeComments: Boolean = true,
): String {
    fun render(comments: Boolean, tags: Boolean): String {
        val ctx = SchemaContext(root = schema, comments = comments, tags = tags)
        return toType(schema, "", ctx)
    }
    if (!includeComments) {
        val compact = render(comments = false, tags = false)
        return if (compact.length <= maxChars) compact else "unknown"
    }
    val tagged = render(comments = true, tags = true)
    if (tagged.length <= maxChars) return tagged
    val untagged = render(comments = true, tags = false)
    if (untagged.length <= maxChars) return untagged
    val compact = render(comments = false, tags = false)
    return if (compact.length <= maxChars) compact else "unknown"
}

internal fun renderToolSignature(
    tool: Tool,
    maxChars: Int = DEFAULT_INPUT_SCHEMA_MAX_CHARS,
    includeComments: Boolean = true,
): String {
    val schema = runCatching { tool.parameters() }.getOrNull()
    val returnType = toolReturnType(tool.name)
    val objSchema = schema as? InputSchema.Obj
    if (objSchema != null && objSchema.properties.isEmpty()) {
        return "${toCodeModeIdentifier(tool.name)}(): Promise<$returnType>;"
    }
    val hasRequired = objSchema?.required?.isNotEmpty() == true
    val inputType = schemaToTypeScript(schema, maxChars, includeComments)
    val optionalMark = if (hasRequired) "" else "?"
    return "${toCodeModeIdentifier(tool.name)}(args$optionalMark: $inputType): Promise<$returnType>;"
}

internal fun renderToolSample(
    tool: Tool,
    maxChars: Int = DEFAULT_INPUT_SCHEMA_MAX_CHARS,
): String {
    val sig = renderToolSignature(tool, maxChars, includeComments = true)
    val desc = tool.description.trim()
    return buildString {
        if (desc.isNotEmpty()) {
            append(desc)
            append("\n\n")
        }
        append("```ts\ndeclare const tools: { ")
        append(sig)
        append(" };\n```")
    }
}

private data class CatalogEntry(
    val name: String,
    val section: String,
    val cost: Int,
)

private data class CatalogGroup(
    val namespace: String?,
    val entries: MutableList<CatalogEntry> = mutableListOf(),
)

/**
 * Renders the system prompt `<codemode>` section describing available tools and their TypeScript
 * input/output signatures.
 *
 * Since active tools already carry full parameter descriptions in the native API `tools` schema,
 * inline prompt declarations use compact comment-free input types paired with exact return types,
 * bounded to [inlineBudgetTokens] with fair round-robin selection across namespaces.
 */
internal fun buildCodeModeSystemPrompt(
    callableTools: List<Tool>,
    inlineBudgetTokens: Int = DEFAULT_CODEMODE_INLINE_BUDGET,
): String {
    if (callableTools.isEmpty()) return ""

    val callableNames = callableTools.mapTo(hashSetOf()) { it.name }
    val groupsByKey = linkedMapOf<String, CatalogGroup>()
    groupsByKey[""] = CatalogGroup(namespace = null)

    for (tool in callableTools) {
        val mcpNamespace = extractMcpServerNamespace(tool.name)
        val groupKey = mcpNamespace?.let { "mcp:$it" } ?: ""
        val group = groupsByKey.getOrPut(groupKey) { CatalogGroup(namespace = mcpNamespace) }
        val section = renderPromptToolEntry(tool)
        val cost = (section.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
        group.entries.add(CatalogEntry(name = tool.name, section = section, cost = cost))
    }

    val orderedGroups = groupsByKey.values.sortedWith { a, b ->
        when {
            a.namespace == null && b.namespace == null -> 0
            a.namespace == null -> -1
            b.namespace == null -> 1
            else -> a.namespace.compareTo(b.namespace)
        }
    }

    val shown = selectCatalog(orderedGroups, inlineBudgetTokens)

    val notes = buildList {
        if ("workspace_shell" in callableNames || "shizuku_shell" in callableNames) {
            add(
                "Shell tools resolve normally on non-zero `exitCode`; check `exitCode` and `stderr` in JS (permission/validation errors reject)."
            )
        }
        if ("workspace_read_file" in callableNames || "phone_use" in callableNames) {
            add(
                "To display an image returned by `workspace_read_file` or `phone_use`, pass its result to `await image(res)`."
            )
        }
        if ("search_web" in callableNames || "scrape_web" in callableNames) {
            add(
                "When citing `search_web` / `scrape_web` sources fetched inside `codemode`, use `[Title](url)` markdown links."
            )
        }
    }

    return buildString {
        appendLine("<codemode>")
        appendLine(
            "Use `codemode` when chaining multiple tools, passing data between tools without round-tripping intermediate text through chat, filtering or aggregating large outputs, or running independent calls in parallel with `Promise.all` / `Promise.allSettled`."
        )
        appendLine("For a single simple tool call with small output, prefer calling that tool directly.")
        notes.forEach { note ->
            appendLine("- $note")
        }
        appendLine()
        appendLine("Tools callable from `codemode` (`await tools.<name>(args)`):")
        if (shown.size < callableTools.size) {
            appendLine(
                "(Some tools are omitted below to save context; inspect `ALL_TOOLS`, `await searchTools(query)`, or `await describeTool(name)` inside a script.)"
            )
        }
        appendLine("```ts")
        appendLine("declare const tools: {")
        for (group in orderedGroups) {
            val visibleEntries = group.entries.filter { it.name in shown }
            if (visibleEntries.isEmpty()) continue
            if (group.namespace != null) {
                appendLine("  // MCP server: ${group.namespace}")
            }
            visibleEntries.forEach { entry ->
                appendLine(entry.section)
            }
        }
        appendLine("};")
        appendLine("```")
        append("</codemode>")
    }
}

private fun extractMcpServerNamespace(toolName: String): String? {
    if (!toolName.startsWith("mcp__")) return null
    val rest = toolName.removePrefix("mcp__")
    val sep = rest.indexOf("__")
    return if (sep > 0) rest.substring(0, sep) else null
}

private fun renderPromptToolEntry(tool: Tool): String {
    val id = toCodeModeIdentifier(tool.name)
    val rawComment = if (id != tool.name) "$INDENT// tool: ${tool.name}\n" else ""
    val signature = renderToolSignature(tool, includeComments = false)
        .lineSequence()
        .joinToString("\n") { "$INDENT$it" }
    return rawComment + signature
}

private fun selectCatalog(groups: List<CatalogGroup>, budget: Int): Set<String> {
    val queues = groups
        .map { group -> ArrayDeque(group.entries.sortedBy { it.cost }) }
        .filter { it.isNotEmpty() }
        .toMutableList()
    val shown = linkedSetOf<String>()
    var remaining = budget
    while (queues.isNotEmpty()) {
        val iterator = queues.iterator()
        while (iterator.hasNext()) {
            val queue = iterator.next()
            val next = queue.first()
            if (next.cost > remaining) {
                iterator.remove()
                continue
            }
            remaining -= next.cost
            shown.add(next.name)
            queue.removeFirst()
            if (queue.isEmpty()) {
                iterator.remove()
            }
        }
    }
    // Always show at least the cheapest tool if budget was tighter than every single entry
    if (shown.isEmpty()) {
        groups.flatMap { it.entries }.minByOrNull { it.cost }?.let { shown.add(it.name) }
    }
    return shown
}

private class SchemaContext(
    val root: JsonElement,
    val resolving: MutableSet<String> = mutableSetOf(),
    var expansions: Int = 0,
    var depth: Int = 0,
    val comments: Boolean = true,
    val tags: Boolean = true,
)

internal fun resolveSchemaRef(ref: String, root: JsonElement): JsonElement? {
    if (ref == "#") return root
    if (!ref.startsWith("#/")) return null
    var current: JsonElement = root
    val segments = ref.substring(2).split('/').filter { it.isNotEmpty() }
    for (rawSegment in segments) {
        val decoded = try {
            URLDecoder.decode(rawSegment.replace("+", "%2B"), Charsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            return null
        }
        val key = decoded.replace("~1", "/").replace("~0", "~")
        val obj = current as? JsonObject ?: return null
        current = obj[key] ?: return null
    }
    return when (current) {
        is JsonObject -> current
        is JsonPrimitive -> if (current.booleanOrNull != null) current else null
        else -> null
    }
}

private fun toType(schema: JsonElement, indent: String, ctx: SchemaContext): String {
    if (schema is JsonPrimitive) {
        schema.booleanOrNull?.let { return if (it) "unknown" else "never" }
        return "unknown"
    }
    val obj = schema as? JsonObject ?: return "unknown"
    if (ctx.depth >= MAX_DEPTH) return "unknown"

    val ref = (obj["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    if (ref != null) {
        if (ref in ctx.resolving || ctx.expansions >= MAX_REF_EXPANSIONS) return "unknown"
        val target = resolveSchemaRef(ref, ctx.root) ?: return "unknown"
        ctx.expansions++
        ctx.resolving.add(ref)
        ctx.depth++
        return try {
            applyNullable(toType(target, indent, ctx), obj)
        } finally {
            ctx.depth--
            ctx.resolving.remove(ref)
        }
    }

    ctx.depth++
    try {
        if ("const" in obj) {
            return applyNullable(literalType(obj["const"]!!), obj)
        }
        (obj["enum"] as? JsonArray)?.let { enumArr ->
            if (enumArr.isEmpty()) return "never"
            return applyNullable(unionTypes(enumArr.map(::literalType)), obj)
        }

        val variants = (obj["anyOf"] as? JsonArray) ?: (obj["oneOf"] as? JsonArray)
        if (variants != null) {
            if (variants.isEmpty()) return "never"
            return applyNullable(unionTypes(variants.map { toType(it, indent, ctx) }), obj)
        }

        (obj["allOf"] as? JsonArray)?.let { allOf ->
            val parts = allOf
                .map { toType(it, indent, ctx) }
                .filter { it != "unknown" }
            val result = if (parts.isEmpty()) {
                "unknown"
            } else {
                parts.joinToString(" & ") { part -> if (hasTopLevelUnion(part)) "($part)" else part }
            }
            return applyNullable(result, obj)
        }

        val typeElement = obj["type"]
        if (typeElement is JsonArray) {
            val types = typeElement.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (types.isEmpty()) return "unknown"
            return applyNullable(unionTypes(types.map { singleType(it, obj, indent, ctx) }), obj)
        }

        val typeName = (typeElement as? JsonPrimitive)?.contentOrNull
        return applyNullable(singleType(typeName, obj, indent, ctx), obj)
    } finally {
        ctx.depth--
    }
}

private fun singleType(
    typeName: String?,
    obj: JsonObject,
    indent: String,
    ctx: SchemaContext,
): String = when (typeName) {
    "string" -> "string"
    "number", "integer" -> "number"
    "boolean" -> "boolean"
    "null" -> "null"
    "array" -> arrayType(obj, indent, ctx)
    "object" -> objectType(obj, indent, ctx)
    null -> when {
        "properties" in obj || "additionalProperties" in obj || "required" in obj -> objectType(obj, indent, ctx)
        "items" in obj || "prefixItems" in obj -> arrayType(obj, indent, ctx)
        else -> "unknown"
    }
    else -> "unknown"
}

private fun arrayType(obj: JsonObject, indent: String, ctx: SchemaContext): String {
    (obj["prefixItems"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { tuple ->
        return "[${tuple.joinToString(", ") { toType(it, indent, ctx) }}]"
    }
    val items = obj["items"]
    if (items is JsonArray) {
        return if (items.isEmpty()) "unknown[]" else "[${items.joinToString(", ") { toType(it, indent, ctx) }}]"
    }
    if (items != null) {
        return "Array<${toType(items, indent, ctx)}>"
    }
    return "unknown[]"
}

private fun objectType(obj: JsonObject, indent: String, ctx: SchemaContext): String {
    val properties = obj["properties"] as? JsonObject ?: JsonObject(emptyMap())
    val required = (obj["required"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?.toSet()
        .orEmpty()

    val names = properties.keys.sorted()
    val childIndent = "$indent$INDENT"
    val members = names.map { name ->
        val optional = if (name in required) "" else "?"
        "${propertyKey(name)}$optional: ${toType(properties.getValue(name), childIndent, ctx)};"
    }.toMutableList()

    val additional = obj["additionalProperties"]
    if (additional != null && (additional as? JsonPrimitive)?.booleanOrNull != false) {
        val valueType = if ((additional as? JsonPrimitive)?.booleanOrNull == true) {
            "unknown"
        } else {
            toType(additional, childIndent, ctx)
        }
        members.add("[key: string]: $valueType;")
    } else if (additional == null && names.isEmpty()) {
        return "Record<string, unknown>"
    }

    if (members.isEmpty()) return "{}"

    val comments = if (!ctx.comments) {
        List(names.size) { emptyList() }
    } else {
        names.map { name ->
            val prop = properties.getValue(name)
            val descLines = ((prop as? JsonObject)?.get("description") as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.contentOrNull
                ?.split(LINE_TERMINATORS_REGEX)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            val tags = if (ctx.tags) constraintTags(prop) else ""
            if (tags.isNotEmpty()) descLines + tags else descLines
        }
    }

    if (comments.all { it.isEmpty() } && members.none { '\n' in it }) {
        return "{ ${members.joinToString(" ")} }"
    }

    return buildString {
        appendLine("{")
        names.indices.forEach { index ->
            comments[index].forEach { commentLine ->
                appendLine("$childIndent// $commentLine")
            }
            appendLine("$childIndent${members[index]}")
        }
        for (extra in members.drop(names.size)) {
            appendLine("$childIndent$extra")
        }
        append("$indent}")
    }
}

private fun constraintTags(schema: JsonElement): String {
    val prop = schema as? JsonObject ?: return ""
    val tags = mutableListOf<String>()

    val typeEl = prop["type"]
    val isInt = (typeEl as? JsonPrimitive)?.contentOrNull == "integer" ||
        (typeEl as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull == "integer" } == true
    if (isInt) tags.add("@integer")

    for (keyword in TAG_KEYWORDS) {
        val value = prop[keyword] as? JsonPrimitive ?: continue
        if (keyword in LOWER_BOUNDS || keyword in UPPER_BOUNDS) {
            val num = value.doubleOrNull ?: continue
            val formatted = if (num % 1.0 == 0.0) num.toLong().toString() else num.toString()
            tags.add("@$keyword $formatted")
        } else if (value.isString || value.doubleOrNull != null) {
            tags.add("@$keyword ${value.content}")
        }
    }
    if ((prop["uniqueItems"] as? JsonPrimitive)?.booleanOrNull == true) {
        tags.add("@uniqueItems")
    }
    prop["default"]?.takeIf { it !is JsonNull }?.let { def ->
        tags.add("@default $def")
    }
    if ((prop["deprecated"] as? JsonPrimitive)?.booleanOrNull == true) {
        tags.add("@deprecated")
    }

    return tags
        .filter { it.length <= MAX_TAG_CHARS }
        .joinToString(" ") { it.replace(LINE_TERMINATORS_REGEX, " ") }
}

private fun applyNullable(type: String, obj: JsonObject): String {
    if (type == "unknown" || type == "never") return type
    val nullable = (obj["nullable"] as? JsonPrimitive)?.booleanOrNull == true
    return if (nullable && !type.split(" | ").contains("null")) "$type | null" else type
}

private fun unionTypes(types: List<String>): String {
    val unique = types.distinct()
    if ("unknown" in unique) return "unknown"
    return if (unique.isEmpty()) "never" else unique.joinToString(" | ")
}

private fun literalType(element: JsonElement): String = when (element) {
    is JsonNull -> "null"
    is JsonPrimitive -> if (element.isString) {
        JsonPrimitive(element.content).toString()
    } else {
        element.content
    }
    else -> element.toString()
}

private fun propertyKey(name: String): String =
    if (JS_IDENTIFIER_REGEX.matches(name)) name else JsonPrimitive(name).toString()

private fun hasTopLevelUnion(type: String): Boolean {
    var depth = 0
    var i = 0
    while (i < type.length) {
        when (type[i]) {
            '"' -> {
                i++
                while (i < type.length && type[i] != '"') {
                    if (type[i] == '\\') i++
                    i++
                }
            }
            '{', '[', '(', '<' -> depth++
            '}', ']', ')', '>' -> depth--
            '|' -> if (depth == 0) return true
        }
        i++
    }
    return false
}
