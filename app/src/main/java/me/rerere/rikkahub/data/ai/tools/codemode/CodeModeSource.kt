package me.rerere.rikkahub.data.ai.tools.codemode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.WorkspaceFileWriteToolNames

internal const val CODEMODE_OPTIONS_PREFIX = "// @options:"
internal const val DEFAULT_SCRIPT_TIMEOUT_MS = 120_000L
internal const val MAX_SCRIPT_TIMEOUT_MS = 600_000L
internal const val DEFAULT_MAX_OUTPUT_TOKENS = 8_000

private val CODE_FENCE_REGEX =
    Regex("^```(?:js|javascript|typescript|ts|mjs|cjs)?\\s*\\r?\\n([\\s\\S]*?)```\\s*$")
private val OPTIONS_ANYWHERE_REGEX = Regex("^[ \\t]*// @options:(.*)$")

private val optionsJson = Json { ignoreUnknownKeys = false }

internal class CodeModeSourceException(message: String) : IllegalArgumentException(message)

internal data class CodeModeSourceOptions(
    val timeoutMs: Long = DEFAULT_SCRIPT_TIMEOUT_MS,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
)

internal data class ParsedCodeModeSource(
    val code: String,
    val options: CodeModeSourceOptions,
)

internal fun stripCodeFences(raw: String): String {
    val trimmed = raw.trim()
    val match = CODE_FENCE_REGEX.matchEntire(trimmed)
    return match?.groupValues?.get(1) ?: raw
}

internal fun parseCodeModeSource(rawSource: String): ParsedCodeModeSource {
    val unfenced = stripCodeFences(rawSource)
    val lines = unfenced.split('\n')
    var options = CodeModeSourceOptions()
    val firstLineTrimmed = lines.firstOrNull()?.trimEnd('\r')?.trimStart(' ', '\t').orEmpty()

    val startLineIndex = if (firstLineTrimmed.startsWith(CODEMODE_OPTIONS_PREFIX)) {
        val directive = firstLineTrimmed.removePrefix(CODEMODE_OPTIONS_PREFIX).trim()
        options = parseOptionsDirective(directive)
        1
    } else {
        0
    }

    for (i in startLineIndex until lines.size) {
        val line = lines[i].trimEnd('\r')
        if (OPTIONS_ANYWHERE_REGEX.matches(line)) {
            throw CodeModeSourceException(
                "`// @options:` must appear on the first line of the script (found on line ${i + 1})"
            )
        }
    }

    val normalizedLines = if (startLineIndex == 1) {
        // Keep line numbers aligned with the original script by replacing line 1 with an empty line.
        listOf("") + lines.drop(1)
    } else {
        lines
    }
    return ParsedCodeModeSource(code = normalizedLines.joinToString("\n"), options = options)
}

private fun parseOptionsDirective(directive: String): CodeModeSourceOptions {
    if (directive.isEmpty()) {
        throw CodeModeSourceException(
            "@options must be a JSON object supporting `timeout_ms` and `max_output_tokens`"
        )
    }
    val element = try {
        optionsJson.parseToJsonElement(directive)
    } catch (e: Exception) {
        throw CodeModeSourceException(
            "@options must be valid JSON supporting `timeout_ms` and `max_output_tokens`: ${e.message}"
        )
    }
    val obj = element as? JsonObject ?: throw CodeModeSourceException(
        "@options must be a JSON object supporting `timeout_ms` and `max_output_tokens`"
    )

    val supported = setOf("timeout_ms", "max_output_tokens")
    for (key in obj.keys) {
        if (key !in supported) {
            throw CodeModeSourceException(
                "@options only supports `timeout_ms` and `max_output_tokens`; got `$key`"
            )
        }
    }

    val timeoutMs = obj["timeout_ms"]?.let { value ->
        val num = (value as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?: throw CodeModeSourceException("@options `timeout_ms` must be a positive integer")
        if (num !in 1..MAX_SCRIPT_TIMEOUT_MS) {
            throw CodeModeSourceException(
                "@options `timeout_ms` must be between 1 and $MAX_SCRIPT_TIMEOUT_MS"
            )
        }
        num
    } ?: DEFAULT_SCRIPT_TIMEOUT_MS

    val maxOutputTokens = obj["max_output_tokens"]?.let { value ->
        val num = (value as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?: throw CodeModeSourceException("@options `max_output_tokens` must be a positive integer")
        if (num !in 1..64_000) {
            throw CodeModeSourceException("@options `max_output_tokens` must be between 1 and 64000")
        }
        num.toInt()
    } ?: DEFAULT_MAX_OUTPUT_TOKENS

    return CodeModeSourceOptions(timeoutMs = timeoutMs, maxOutputTokens = maxOutputTokens)
}

internal sealed interface JsLexToken {
    data class Ident(val text: String) : JsLexToken
    data class Str(val text: String) : JsLexToken
    data object DynamicTemplate : JsLexToken
    data class Punct(val ch: Char) : JsLexToken
}

internal data class ScannedScriptTokens(
    val identifiers: Set<String>,
    val stringLiterals: Set<String>,
    val hasDynamicToolAccess: Boolean,
    val tokens: List<JsLexToken> = emptyList(),
)

/**
 * Scans JS source (ignoring `//` and `/* ... */` comments) to collect identifiers, decoded string
 * literals, lexical tokens, and whether dynamic tool dispatch (`tools[expr]`, `globalThis[expr]`,
 * `Reflect`, `eval`, `Function`, `Object.values(tools)`) is used.
 */
internal fun scanScriptTokens(source: String): ScannedScriptTokens {
    val identifiers = linkedSetOf<String>()
    val strings = linkedSetOf<String>()
    val tokens = mutableListOf<JsLexToken>()
    var hasDynamicToolAccess = false

    val n = source.length
    var i = 0
    var lastIdent: String? = null

    fun skipWhitespace(from: Int): Int {
        var p = from
        while (p < n && source[p].isWhitespace()) p++
        return p
    }

    while (i < n) {
        val ch = source[i]
        when {
            // Line comment
            ch == '/' && i + 1 < n && source[i + 1] == '/' -> {
                i += 2
                while (i < n && source[i] != '\n' && source[i] != '\r') i++
            }
            // Block comment
            ch == '/' && i + 1 < n && source[i + 1] == '*' -> {
                i += 2
                while (i + 1 < n && !(source[i] == '*' && source[i + 1] == '/')) i++
                i = (i + 2).coerceAtMost(n)
            }
            // Single or double quoted string literal
            ch == '\'' || ch == '"' -> {
                val (decoded, nextIdx) = decodeJsQuotedLiteral(source, i, ch)
                i = nextIdx
                strings.add(decoded)
                tokens.add(JsLexToken.Str(decoded))
                lastIdent = null
            }
            // Template literal: scan static chunks and `${...}` expressions conservatively
            ch == '`' -> {
                i++
                val sb = StringBuilder()
                var hasInterpolation = false
                while (i < n && source[i] != '`') {
                    if (source[i] == '\\' && i + 1 < n) {
                        val (escaped, nextIdx) = decodeJsEscape(source, i + 1)
                        sb.append(escaped)
                        i = nextIdx
                    } else if (source[i] == '$' && i + 1 < n && source[i + 1] == '{') {
                        hasInterpolation = true
                        if (lastIdent == "tools" || lastIdent == "globalThis") {
                            hasDynamicToolAccess = true
                        }
                        i += 2
                        var braceDepth = 1
                        val exprStart = i
                        while (i < n && braceDepth > 0) {
                            when (source[i]) {
                                '\\' -> i++
                                '{' -> braceDepth++
                                '}' -> braceDepth--
                            }
                            i++
                        }
                        val inner = source.substring(exprStart, (i - 1).coerceAtLeast(exprStart))
                        val innerScan = scanScriptTokens(inner)
                        identifiers.addAll(innerScan.identifiers)
                        strings.addAll(innerScan.stringLiterals)
                        tokens.addAll(innerScan.tokens)
                        if (innerScan.hasDynamicToolAccess) hasDynamicToolAccess = true
                    } else {
                        sb.append(source[i])
                        i++
                    }
                }
                if (i < n) i++ // closing backtick
                if (!hasInterpolation) {
                    val lit = sb.toString()
                    strings.add(lit)
                    tokens.add(JsLexToken.Str(lit))
                } else {
                    tokens.add(JsLexToken.DynamicTemplate)
                }
                lastIdent = null
            }
            // Bracket access right after `tools` or `globalThis`: check `["literal"]` vs `[dynamic]`
            ch == '[' -> {
                val afterBracket = skipWhitespace(i + 1)
                if (lastIdent == "tools" || lastIdent == "globalThis") {
                    val nextCh = source.getOrNull(afterBracket)
                    if (nextCh != '\'' && nextCh != '"') {
                        hasDynamicToolAccess = true
                    }
                }
                tokens.add(JsLexToken.Punct('['))
                lastIdent = null
                i++
            }
            // Identifier
            ch.isJsIdentStart() -> {
                val start = i
                i++
                while (i < n && source[i].isJsIdentPart()) i++
                val ident = source.substring(start, i)
                identifiers.add(ident)
                tokens.add(JsLexToken.Ident(ident))
                if (ident == "eval" || ident == "Function" || ident == "Reflect") {
                    hasDynamicToolAccess = true
                }
                lastIdent = ident
            }
            ch.isWhitespace() -> i++
            else -> {
                tokens.add(JsLexToken.Punct(ch))
                if (ch != '.') lastIdent = null
                i++
            }
        }
    }

    if ("tools" in identifiers && "Object" in identifiers) {
        if (Regex(
                "\\bObject\\s*\\.\\s*(?:values|entries|getOwnPropertyDescriptor|getOwnPropertyDescriptors|assign)\\s*\\(\\s*tools\\b"
            )
                .containsMatchIn(source)
        ) {
            hasDynamicToolAccess = true
        }
    }

    return ScannedScriptTokens(
        identifiers = identifiers,
        stringLiterals = strings,
        hasDynamicToolAccess = hasDynamicToolAccess,
        tokens = tokens,
    )
}

private fun decodeJsQuotedLiteral(source: String, quoteIdx: Int, quote: Char): Pair<String, Int> {
    val n = source.length
    var i = quoteIdx + 1
    val sb = StringBuilder()
    while (i < n && source[i] != quote) {
        if (source[i] == '\\' && i + 1 < n) {
            val (escaped, nextIdx) = decodeJsEscape(source, i + 1)
            sb.append(escaped)
            i = nextIdx
        } else {
            sb.append(source[i])
            i++
        }
    }
    if (i < n) i++
    return sb.toString() to i
}

private fun decodeJsEscape(source: String, escIdx: Int): Pair<String, Int> {
    val n = source.length
    if (escIdx >= n) return "" to n
    return when (val esc = source[escIdx]) {
        'n' -> "\n" to (escIdx + 1)
        'r' -> "\r" to (escIdx + 1)
        't' -> "\t" to (escIdx + 1)
        'b' -> "\b" to (escIdx + 1)
        'f' -> "\u000c" to (escIdx + 1)
        'v' -> "\u000b" to (escIdx + 1)
        '0' -> "\u0000" to (escIdx + 1)
        '\n' -> "" to (escIdx + 1)
        '\r' -> "" to (if (escIdx + 1 < n && source[escIdx + 1] == '\n') escIdx + 2 else escIdx + 1)
        'x' -> {
            if (escIdx + 2 < n) {
                val hex = source.substring(escIdx + 1, escIdx + 3).toIntOrNull(16)
                if (hex != null) return hex.toChar().toString() to (escIdx + 3)
            }
            "x" to (escIdx + 1)
        }
        'u' -> {
            if (escIdx + 1 < n && source[escIdx + 1] == '{') {
                val close = source.indexOf('}', escIdx + 2)
                if (close > escIdx + 2 && close - (escIdx + 2) <= 6) {
                    val cp = source.substring(escIdx + 2, close).toIntOrNull(16)
                    if (cp != null && cp in 0..0x10FFFF) {
                        return String(Character.toChars(cp)) to (close + 1)
                    }
                }
            } else if (escIdx + 4 < n) {
                val hex = source.substring(escIdx + 1, escIdx + 5).toIntOrNull(16)
                if (hex != null) return hex.toChar().toString() to (escIdx + 5)
            }
            "u" to (escIdx + 1)
        }
        else -> esc.toString() to (escIdx + 1)
    }
}

private fun Char.isJsIdentStart(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this == '_' || this == '$'

private fun Char.isJsIdentPart(): Boolean =
    isJsIdentStart() || this in '0'..'9'

internal data class CodeModeApprovalPlan(
    val requiresUpfrontApproval: Boolean,
    val allowAllToolsAtRuntime: Boolean = false,
    val unconditionallyApprovedTools: Set<String> = emptySet(),
    val approvedWritePathsByTool: Map<String, Set<String>> = emptyMap(),
) {
    /**
     * Checks whether calling [tool] with [argsObj] is permitted at runtime.
     * Fails closed if [Tool.needsApproval] throws.
     */
    fun isCallApproved(tool: Tool, argsObj: JsonObject): Boolean {
        val needsApprovalNow = runCatching { tool.needsApproval(argsObj) }.getOrDefault(true)
        if (!needsApprovalNow) return true
        if (!requiresUpfrontApproval) return false
        if (allowAllToolsAtRuntime) return true
        if (tool.name in unconditionallyApprovedTools) return true
        if (tool.name in WorkspaceFileWriteToolNames) {
            val normalizedPath = normalizeProbePath(
                argsObj["path"]?.let { (it as? JsonPrimitive)?.contentOrNull }
            ) ?: return false
            return normalizedPath in approvedWritePathsByTool[tool.name].orEmpty()
        }
        return false
    }
}

private fun normalizeProbePath(rawPath: String?): String? =
    rawPath?.replace('\\', '/')?.trim()?.takeIf { it.isNotEmpty() }

/**
 * Extracts inline `{ path: "<literal>" }` values from call sites of [tool] in [tokens], and
 * reports whether any reference to [tool] did not use an inline string literal `path`.
 */
private data class ToolPathCallScan(
    val inlineLiteralPaths: List<String>,
    val hasNonLiteralCallOrAlias: Boolean,
)

private fun scanToolPathCallSites(tokens: List<JsLexToken>, toolName: String, jsId: String): ToolPathCallScan {
    val inlinePaths = mutableListOf<String>()
    var hasNonLiteral = false
    val names = setOf(toolName, jsId)

    var i = 0
    while (i < tokens.size) {
        val callParenIdx: Int? = when {
            // `tools.tool_name(...)`
            tokens[i] == JsLexToken.Ident("tools") &&
                tokens.getOrNull(i + 1) == JsLexToken.Punct('.') &&
                (tokens.getOrNull(i + 2) as? JsLexToken.Ident)?.text in names -> {
                val after = i + 3
                if (tokens.getOrNull(after) == JsLexToken.Punct('(')) {
                    after
                } else {
                    hasNonLiteral = true
                    null
                }
            }
            // `tools["tool_name"](...)`
            tokens[i] == JsLexToken.Ident("tools") &&
                tokens.getOrNull(i + 1) == JsLexToken.Punct('[') &&
                (tokens.getOrNull(i + 2) as? JsLexToken.Str)?.text in names &&
                tokens.getOrNull(i + 3) == JsLexToken.Punct(']') -> {
                val after = i + 4
                if (tokens.getOrNull(after) == JsLexToken.Punct('(')) {
                    after
                } else {
                    hasNonLiteral = true
                    null
                }
            }
            // Direct `tool_name(...)` (e.g. after destructuring `const { tool_name } = tools`)
            (tokens[i] as? JsLexToken.Ident)?.text in names &&
                !(i >= 2 && tokens[i - 1] == JsLexToken.Punct('.') && tokens[i - 2] == JsLexToken.Ident("tools")) -> {
                if (tokens.getOrNull(i + 1) == JsLexToken.Punct('(')) {
                    i + 1
                } else if (!isSimpleToolsDestructuringKey(tokens, i)) {
                    hasNonLiteral = true
                    null
                } else {
                    null
                }
            }
            else -> null
        }

        if (callParenIdx != null) {
            val inlinePath = extractInlinePathProperty(tokens, callParenIdx)
            if (inlinePath != null) {
                inlinePaths.add(inlinePath)
            } else {
                hasNonLiteral = true
            }
        }
        i++
    }

    return ToolPathCallScan(
        inlineLiteralPaths = inlinePaths,
        hasNonLiteralCallOrAlias = hasNonLiteral,
    )
}

/**
 * Checks if `tokens[identIdx]` is an unaliased key inside `const { workspace_write_file } = tools`.
 */
private fun isSimpleToolsDestructuringKey(tokens: List<JsLexToken>, identIdx: Int): Boolean {
    val next = tokens.getOrNull(identIdx + 1)
    if (next != JsLexToken.Punct(',') && next != JsLexToken.Punct('}')) return false
    var p = identIdx + 1
    var depth = 1
    while (p < tokens.size && depth > 0) {
        when (tokens[p]) {
            JsLexToken.Punct('{') -> depth++
            JsLexToken.Punct('}') -> depth--
            else -> {}
        }
        p++
    }
    return depth == 0 &&
        tokens.getOrNull(p) == JsLexToken.Punct('=') &&
        tokens.getOrNull(p + 1) == JsLexToken.Ident("tools")
}

/**
 * Given `tokens[openParenIdx] == '('`, returns the literal string value of top-level `path: "..."`
 * if the first argument is an object literal `{ ... }` with an uncomputed string `path`.
 */
private fun extractInlinePathProperty(tokens: List<JsLexToken>, openParenIdx: Int): String? {
    if (tokens.getOrNull(openParenIdx + 1) != JsLexToken.Punct('{')) return null
    var idx = openParenIdx + 2
    var braceDepth = 1
    var bracketDepth = 0
    var parenDepth = 0

    while (idx < tokens.size && braceDepth > 0) {
        val tok = tokens[idx]
        if (braceDepth == 1 && bracketDepth == 0 && parenDepth == 0) {
            val prev = tokens[idx - 1]
            val isPropStart = prev == JsLexToken.Punct('{') || prev == JsLexToken.Punct(',')
            val isPathKey = (tok == JsLexToken.Ident("path") || tok == JsLexToken.Str("path"))
            if (isPropStart && isPathKey && tokens.getOrNull(idx + 1) == JsLexToken.Punct(':')) {
                val valTok = tokens.getOrNull(idx + 2) as? JsLexToken.Str ?: return null
                val afterVal = tokens.getOrNull(idx + 3)
                return if (afterVal == JsLexToken.Punct(',') || afterVal == JsLexToken.Punct('}')) {
                    valTok.text
                } else {
                    null
                }
            }
        }
        when (tok) {
            JsLexToken.Punct('{') -> braceDepth++
            JsLexToken.Punct('}') -> braceDepth--
            JsLexToken.Punct('[') -> bracketDepth++
            JsLexToken.Punct(']') -> bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
            JsLexToken.Punct('(') -> parenDepth++
            JsLexToken.Punct(')') -> parenDepth = (parenDepth - 1).coerceAtLeast(0)
            else -> {}
        }
        idx++
    }
    return null
}

/**
 * Analyzes [rawCode] to determine whether upfront approval is needed and the exact runtime
 * approval scope granted if the user approves the script.
 */
internal fun analyzeCodeModeApproval(
    rawCode: String,
    callableTools: List<Tool>,
    safeWorkspaceDir: String = "/workspace",
): CodeModeApprovalPlan {
    if (callableTools.isEmpty()) return CodeModeApprovalPlan(requiresUpfrontApproval = false)
    val code = stripCodeFences(rawCode)
    val scanned = scanScriptTokens(code)
    val safeProbePath = "${safeWorkspaceDir.trimEnd('/')}/__codemode_probe__"

    fun baseStaticApproval(tool: Tool): Boolean {
        if (tool.name in WorkspaceFileWriteToolNames) {
            return runCatching {
                tool.needsApproval(buildJsonObject { put("path", safeProbePath) })
            }.getOrDefault(true)
        }
        return runCatching { tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(true)
    }

    if (scanned.hasDynamicToolAccess) {
        val anyNeedsApproval = callableTools.any { tool ->
            tool.name in WorkspaceFileWriteToolNames || baseStaticApproval(tool)
        }
        return CodeModeApprovalPlan(
            requiresUpfrontApproval = anyNeedsApproval,
            allowAllToolsAtRuntime = anyNeedsApproval,
        )
    }

    val referencedTools = callableTools.filter { tool ->
        val jsId = toCodeModeIdentifier(tool.name)
        jsId in scanned.identifiers ||
            tool.name in scanned.stringLiterals ||
            jsId in scanned.stringLiterals
    }
    if (referencedTools.isEmpty()) {
        return CodeModeApprovalPlan(requiresUpfrontApproval = false)
    }

    // Count occurrences of string literals vs inline read-only workspace path calls
    // so reading/resolving `/proc/...`, `/etc/...`, or `/tool_outputs/...` does not falsely flag writes.
    val totalStrCounts = scanned.tokens.filterIsInstance<JsLexToken.Str>()
        .groupingBy { it.text }
        .eachCount()
    val readInlinePaths = scanToolPathCallSites(
        tokens = scanned.tokens,
        toolName = "workspace_read_file",
        jsId = "workspace_read_file",
    ).inlineLiteralPaths + scanToolPathCallSites(
        tokens = scanned.tokens,
        toolName = "workspace_host_path",
        jsId = "workspace_host_path",
    ).inlineLiteralPaths
    val readInlineCounts = readInlinePaths.groupingBy { it }.eachCount()

    val unconditionallyApproved = linkedSetOf<String>()
    val approvedWritePathsByTool = linkedMapOf<String, Set<String>>()
    var requiresApproval = false

    for (tool in referencedTools) {
        if (tool.name in WorkspaceFileWriteToolNames) {
            if (baseStaticApproval(tool)) {
                requiresApproval = true
                unconditionallyApproved.add(tool.name)
                continue
            }
            val callScan = scanToolPathCallSites(
                tokens = scanned.tokens,
                toolName = tool.name,
                jsId = toCodeModeIdentifier(tool.name),
            )
            val candidatePaths: Collection<String> = if (!callScan.hasNonLiteralCallOrAlias) {
                callScan.inlineLiteralPaths
            } else {
                // Non-literal write path variable/expression: inspect `/` string literals not
                // exclusively consumed as inline `workspace_read_file` paths.
                totalStrCounts.keys.filter { lit ->
                    lit.startsWith("/") && (totalStrCounts[lit] ?: 0) > (readInlineCounts[lit] ?: 0)
                }
            }
            val outsidePaths = candidatePaths
                .mapNotNull(::normalizeProbePath)
                .filter { literalPath ->
                    runCatching {
                        tool.needsApproval(buildJsonObject { put("path", literalPath) })
                    }.getOrDefault(true)
                }
                .toSet()
            if (outsidePaths.isNotEmpty()) {
                requiresApproval = true
                approvedWritePathsByTool[tool.name] = outsidePaths
            }
        } else if (baseStaticApproval(tool)) {
            requiresApproval = true
            unconditionallyApproved.add(tool.name)
        }
    }

    return CodeModeApprovalPlan(
        requiresUpfrontApproval = requiresApproval,
        allowAllToolsAtRuntime = false,
        unconditionallyApprovedTools = if (requiresApproval) unconditionallyApproved else emptySet(),
        approvedWritePathsByTool = if (requiresApproval) approvedWritePathsByTool else emptyMap(),
    )
}

internal fun requiresUpfrontApproval(
    rawCode: String,
    callableTools: List<Tool>,
    safeWorkspaceDir: String = "/workspace",
): Boolean = analyzeCodeModeApproval(rawCode, callableTools, safeWorkspaceDir).requiresUpfrontApproval
