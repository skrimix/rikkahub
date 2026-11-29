package me.rerere.rikkahub.data.ai.tools.codemode

import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.CodeModeMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.ToolErrorMetadata
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.ai.tools.local.buildAskUserTool
import me.rerere.rikkahub.data.ai.tools.local.buildChartDisplayTool
import me.rerere.rikkahub.data.ai.tools.local.buildJavascriptTool
import me.rerere.rikkahub.data.ai.tools.local.buildShizukuTools
import me.rerere.rikkahub.data.shizuku.ShizukuShellBackend
import me.rerere.rikkahub.data.shizuku.ShizukuShellException
import me.rerere.rikkahub.data.shizuku.ShizukuShellRequest
import me.rerere.rikkahub.data.shizuku.ShizukuShellResult
import me.rerere.rikkahub.data.shizuku.ShizukuStatus
import me.rerere.rikkahub.ui.components.message.MessagePartBlock
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.components.message.tools.CodeModeToolUI
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.ui.charts.ChartSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeToolTest {
    private class FakeShizukuBackend(
        private val onExecute: suspend (ShizukuShellRequest) -> ShizukuShellResult = {
            ShizukuShellResult(stdout = it.command, exitCode = 0, uid = 2000)
        },
    ) : ShizukuShellBackend {
        override fun refreshStatus(): ShizukuStatus =
            ShizukuStatus(available = true, supported = true, permissionGranted = true, uid = 2000, privilege = "adb")

        override suspend fun execute(request: ShizukuShellRequest): ShizukuShellResult =
            onExecute(request)
    }

    private fun createInMemoryWorkspaceTools(
        files: MutableMap<String, String>,
        writeRequiresApproval: Boolean = false,
    ): List<Tool> = listOf(
        Tool(
            name = "workspace_read_file",
            description = "Read a file inside workspace Rootfs.",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("path", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("path"),
                )
            },
            execute = { args ->
                val path = args.jsonObject["path"]!!.jsonPrimitive.content
                if (path.endsWith(".png")) {
                    listOf(
                        UIMessagePart.Image(url = "file:///fake_chat_files/plot.png"),
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("path", path)
                                put("description", "Image file read successfully")
                            }.toString()
                        ),
                    )
                } else {
                    val content = files[path] ?: error("File not found: $path")
                    listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("path", path)
                                put("text", content)
                            }.toString()
                        )
                    )
                }
            },
        ),
        Tool(
            name = "workspace_write_file",
            description = "Write a UTF-8 file inside workspace Rootfs.",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("path", buildJsonObject { put("type", "string") })
                        put("text", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("path", "text"),
                )
            },
            needsApproval = { input ->
                val path = runCatching {
                    input.jsonObject["path"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                writeRequiresApproval || path == null || !path.startsWith("/workspace/")
            },
            execute = { args ->
                val path = args.jsonObject["path"]!!.jsonPrimitive.content
                val text = args.jsonObject["text"]!!.jsonPrimitive.content
                files[path] = text
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("path", path)
                            put("sizeBytes", text.toByteArray().size)
                        }.toString()
                    )
                )
            },
        ),
    )

    private fun codeArgs(code: String): JsonObject = buildJsonObject {
        put("code", code)
    }

    @Test(timeout = 20_000)
    fun `pipes shizuku output into workspace file and chart display directly`() = runBlocking {
        val workspaceFiles = ConcurrentHashMap<String, String>()
        val shizukuBackend = FakeShizukuBackend { req ->
            assertEquals("dumpsys meminfo -c", req.command)
            ShizukuShellResult(
                stdout = """
                    proc,system_server,420
                    proc,com.android.systemui,310
                    proc,me.rerere.rikkahub,185
                """.trimIndent(),
                exitCode = 0,
                uid = 2000,
            )
        }
        val baseTools = buildList {
            addAll(buildShizukuTools(shizukuBackend, requiresApproval = true))
            addAll(createInMemoryWorkspaceTools(workspaceFiles))
            add(buildChartDisplayTool())
            add(buildAskUserTool())
            add(buildJavascriptTool())
        }
        val codemode = createCodeModeTool(availableTools = baseTools)

        val script = """
            const { stdout } = await tools.shizuku_shell({ command: "dumpsys meminfo -c" });
            const rows = stdout.trim().split("\n").map(line => {
                const [, pkg, mb] = line.trim().split(",");
                return { pkg, mb: Number(mb) };
            });
            const csv = "package,pss_mb\n" + rows.map(r => r.pkg + "," + r.mb).join("\n");
            await tools.workspace_write_file({ path: "/workspace/meminfo.csv", text: csv });
            await tools.chart_display({
                style: "bar",
                title: "Top RAM Processes",
                x_axis: { data: rows.map(r => r.pkg) },
                y_axis: { title: "MB" },
                series: [{ name: "PSS", values: rows.map(r => r.mb) }]
            });
            return { count: rows.length, top: rows[0].pkg };
        """.trimIndent()

        // References shizuku_shell (requiresApproval = true), so upfront approval is requested.
        assertTrue(codemode.needsApproval(codeArgs(script)))

        // Simulate user approving the script upfront and AgentLoop executing the tool.
        val outputParts = codemode.execute(codeArgs(script))
        val textPart = outputParts.single() as UIMessagePart.Text
        assertTrue(textPart.text, textPart.text.startsWith("Script completed\n"))
        assertTrue(textPart.text, """{"count":3,"top":"system_server"}""" in textPart.text)

        // Verify workspace received the parsed CSV directly without round-tripping through LLM.
        assertEquals(
            "package,pss_mb\nsystem_server,420\ncom.android.systemui,310\nme.rerere.rikkahub,185",
            workspaceFiles["/workspace/meminfo.csv"],
        )

        // Verify nested calls and emitted chart spec are recorded in metadata.
        val meta = textPart.metadataAs<CodeModeMetadata>()
        assertNotNull(meta)
        assertEquals(
            listOf("shizuku_shell", "workspace_write_file", "chart_display"),
            meta!!.calls?.map { it.name },
        )
        assertTrue(meta.calls!!.all { it.status == "ok" })
        assertEquals(1, meta.charts?.size)

        // Verify ChatMessageCot.groupMessageParts() keeps codemode in ThinkingBlock AND emits ChartBlock!
        val messageParts = listOf(
            UIMessagePart.Tool(
                toolCallId = "call_1",
                toolName = CODEMODE_TOOL_NAME,
                input = codeArgs(script).toString(),
                output = outputParts,
            ),
            UIMessagePart.Text("Saved to `/workspace/meminfo.csv` and plotted above."),
        )
        val blocks = messageParts.groupMessageParts()
        assertEquals(3, blocks.size)
        val thinking = blocks[0] as MessagePartBlock.ThinkingBlock
        assertEquals(CODEMODE_TOOL_NAME, (thinking.steps.single() as ThinkingStep.ToolStep).tool.toolName)

        val chartBlock = blocks[1] as MessagePartBlock.ChartBlock
        val parsedChart = ChartSpec.fromJson(chartBlock.specJson)
        assertNotNull(parsedChart)
        assertEquals("Top RAM Processes", parsedChart!!.title)
    }

    @Test(timeout = 20_000)
    fun `supports arrow functions, markdown fences, single expressions, helper functions, and console logs`() = runBlocking {
        val shizukuTools = buildShizukuTools(FakeShizukuBackend(), requiresApproval = false)
        val codemode = createCodeModeTool(availableTools = shizukuTools)

        // 1. Cloudflare-style async arrow function with trailing semicolon and code fence
        val fencedArrow = """
            ```javascript
            async () => {
                const status = await tools.shizuku_status();
                console.log("privilege:", status.privilege);
                return status.uid;
            };
            ```
        """.trimIndent()
        val out1 = (codemode.execute(codeArgs(fencedArrow)).single() as UIMessagePart.Text).text
        assertTrue(out1, out1.startsWith("Script completed"))
        assertTrue(out1, "\n2000\n" in "$out1\n")
        assertTrue(out1, "<console_output>\nprivilege: adb\n</console_output>" in out1)

        // 2. Single async expression with trailing semicolon (no explicit `return`)
        val singleExpr = "await tools.shizuku_status();"
        val out2 = (codemode.execute(codeArgs(singleExpr)).single() as UIMessagePart.Text).text
        assertTrue(out2, "\"privilege\":\"adb\"" in out2)

        // 3. Helper function declaration + text() + exit()
        val helperAndExit = """
            function double(n) { return n * 2; }
            text({ v: double(21) });
            exit();
            text("unreachable");
        """.trimIndent()
        val out3 = (codemode.execute(codeArgs(helperAndExit)).single() as UIMessagePart.Text).text
        assertTrue(out3, """{"v":42}""" in out3)
        assertFalse(out3, "unreachable" in out3)
    }

    @Test(timeout = 20_000)
    fun `enforces upfront and runtime approval boundaries without false positives on comments`() = runBlocking {
        val files = ConcurrentHashMap<String, String>()
        val tools = buildList {
            addAll(buildShizukuTools(FakeShizukuBackend(), requiresApproval = true))
            addAll(createInMemoryWorkspaceTools(files, writeRequiresApproval = false))
            add(buildChartDisplayTool())
        }
        val codemode = createCodeModeTool(availableTools = tools, safeWorkspaceDir = "/workspace")

        // Mentioning shizuku_shell only in comments does NOT require approval.
        val commentOnly = """
            // Do not call tools.shizuku_shell here; write directly to workspace
            /* shizuku_shell */
            await tools.workspace_write_file({ path: "/workspace/safe.txt", text: "ok" });
            return "done";
        """.trimIndent()
        assertFalse(codemode.needsApproval(codeArgs(commentOnly)))
        val safeOut = (codemode.execute(codeArgs(commentOnly)).single() as UIMessagePart.Text).text
        assertTrue(safeOut, safeOut.startsWith("Script completed"))
        assertEquals("ok", files["/workspace/safe.txt"])

        // Bracket string literal access to shizuku_shell DOES require approval.
        assertTrue(codemode.needsApproval(codeArgs("""await tools["shizuku_shell"]({ command: "id" });""")))

        // Dynamic bracket access `tools[k]` conservatively requires upfront approval.
        assertTrue(codemode.needsApproval(codeArgs("""const k = "shizuku" + "_shell"; await tools[k]({ command: "id" });""")))

        // Literal path outside /workspace triggers upfront approval on workspace_write_file.
        val literalOutside = """await tools.workspace_write_file({ path: "/etc/hosts", text: "bad" });"""
        assertTrue(codemode.needsApproval(codeArgs(literalOutside)))

        // Computed path outside /workspace that bypassed static literal scan is blocked at runtime!
        val computedOutside = """
            const slash = String.fromCharCode(47);
            await tools.workspace_write_file({ path: slash + "etc" + slash + "hosts", text: "bad" });
        """.trimIndent()
        assertFalse(codemode.needsApproval(codeArgs(computedOutside)))
        val blockedOut = (codemode.execute(codeArgs(computedOutside)).single() as UIMessagePart.Text).text
        assertTrue(blockedOut, blockedOut.startsWith("Script failed"))
        assertTrue(blockedOut, "requires user approval" in blockedOut)
        assertFalse(files.containsKey("/etc/hosts"))
    }

    @Test(timeout = 20_000)
    fun `runs Promise_all concurrently and cancels unawaited pending calls when script finishes`() = runBlocking {
        val leakedFinished = AtomicBoolean(false)
        val startedBarrier = CompletableDeferred<Unit>()

        val slowTool = Tool(
            name = "slow_fetch",
            description = "Slow async tool",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("id", buildJsonObject { put("type", "string") })
                        put("hang", buildJsonObject { put("type", "boolean") })
                    },
                )
            },
            execute = { args ->
                val id = args.jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: ""
                val hang = args.jsonObject["hang"]?.jsonPrimitive?.contentOrNull == "true"
                if (hang) {
                    startedBarrier.complete(Unit)
                    try {
                        delay(60_000)
                        leakedFinished.set(true)
                    } catch (e: CancellationException) {
                        throw e
                    }
                } else {
                    delay(80)
                }
                listOf(UIMessagePart.Text(buildJsonObject { put("id", id) }.toString()))
            },
        )

        val codemode = createCodeModeTool(availableTools = listOf(slowTool))
        val parallelRes = (codemode.execute(
            codeArgs(
                """
                const items = await Promise.all([
                    tools.slow_fetch({ id: "a" }),
                    tools.slow_fetch({ id: "b" }),
                    tools.slow_fetch({ id: "c" }),
                ]);
                // Start an unawaited hanging call and return immediately; host must cancel it.
                tools.slow_fetch({ id: "dangling", hang: true });
                return items.map(x => x.id);
                """.trimIndent()
            )
        ).single() as UIMessagePart.Text).text

        assertTrue(parallelRes, """["a","b","c"]""" in parallelRes)
        delay(50)
        assertFalse(leakedFinished.get())
    }

    @Test(timeout = 20_000)
    fun `fuzzy tool proxy, introspection globals, invalid chart error, and exclusions work`() = runBlocking {
        val backend = FakeShizukuBackend {
            throw ShizukuShellException("SHIZUKU_NOT_RUNNING", "Shizuku binder is dead")
        }
        val baseTools = buildList {
            addAll(buildShizukuTools(backend, requiresApproval = false))
            add(buildChartDisplayTool())
            add(buildAskUserTool())
            add(buildJavascriptTool())
        }
        val codemode = createCodeModeTool(availableTools = baseTools)

        // Excludes ask_user, eval_javascript, and codemode itself
        val checkExcluded = """
            return {
                names: ALL_TOOLS.map(t => t.name),
                hasAsk: "ask_user" in tools,
                hasEval: "eval_javascript" in tools,
                search: (await searchTools("chart")).map(t => t.name),
                desc: await describeTool("chart_display"),
            };
        """.trimIndent()
        val excludedOut = (codemode.execute(codeArgs(checkExcluded)).single() as UIMessagePart.Text).text
        assertTrue(excludedOut, """"hasAsk":false""" in excludedOut)
        assertTrue(excludedOut, """"hasEval":false""" in excludedOut)
        assertTrue(excludedOut, """"search":["chart_display"]""" in excludedOut)
        assertTrue(excludedOut, "declare const tools:" in excludedOut)

        // Typo on `tools.shizukuShell` suggests `tools.shizuku_shell`
        val typoOut = (codemode.execute(codeArgs("await tools.shizukuShell({ command: 'id' })")).single() as UIMessagePart.Text).text
        assertTrue(typoOut, "Did you mean tools.shizuku_shell?" in typoOut)

        // Invalid chart_display rejects instead of silently succeeding
        val badChartOut = (codemode.execute(
            codeArgs("""await tools.chart_display({ style: "bar", x_axis: { data: ["a", "b"] }, series: [{ values: [1] }] })""")
        ).single() as UIMessagePart.Text).text
        assertTrue(badChartOut, badChartOut.startsWith("Script failed"))
        assertTrue(badChartOut, "INVALID_CHART" in badChartOut)

        // Shizuku service error rejects cleanly
        val shizukuErrOut = (codemode.execute(
            codeArgs("""await tools.shizuku_shell({ command: "id" })""")
        ).single() as UIMessagePart.Text).text
        assertTrue(shizukuErrOut, shizukuErrOut.startsWith("Script failed"))
        assertTrue(shizukuErrOut, "SHIZUKU_NOT_RUNNING" in shizukuErrOut)
    }

    @Test(timeout = 20_000)
    fun `attaches tool images and validated base64 images while rejecting arbitrary file URLs`() = runBlocking {
        val files = ConcurrentHashMap<String, String>()
        val savedImages = mutableListOf<String>()
        val codemode = createCodeModeTool(
            availableTools = createInMemoryWorkspaceTools(files),
            saveImageBytes = { bytes, mime ->
                val uri = "file:///saved/${savedImages.size}.${mime.substringAfter('/')}"
                savedImages.add("$mime:${bytes.size}")
                uri
            },
        )

        // Minimal 1x1 PNG header + bytes (>= 12 bytes with PNG signature 89 50 4E 47 0D 0A 1A 0A)
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )
        val pngBase64 = Base64.getEncoder().encodeToString(pngBytes)

        val parts = codemode.execute(
            codeArgs(
                """
                const readRes = await tools.workspace_read_file({ path: "/workspace/plot.png" });
                await image(readRes);
                await image("data:image/png;base64,$pngBase64");
                return "attached";
                """.trimIndent()
            )
        )
        val images = parts.filterIsInstance<UIMessagePart.Image>()
        assertEquals(
            listOf("file:///fake_chat_files/plot.png", "file:///saved/0.png"),
            images.map { it.url },
        )
        assertEquals(listOf("image/png:16"), savedImages)

        // Arbitrary local file URI not returned by a tool in this script run MUST be rejected
        val hijack = (codemode.execute(
            codeArgs("""await image({ url: "file:///data/data/me.rerere.rikkahub/databases/rikka.db" })""")
        ).single() as UIMessagePart.Text).text
        assertTrue(hijack, hijack.startsWith("Script failed"))
    }

    @Test(timeout = 20_000)
    fun `respects options directive for timeout and output truncation and enforces first-line rule`() = runBlocking {
        val codemode = createCodeModeTool(
            availableTools = emptyList(),
            saveSpillFile = { "/tool_outputs/spilled.txt" },
        )

        // @options not on first line fails immediately
        val misplaced = (codemode.execute(
            codeArgs("const a = 1;\n// @options: {\"timeout_ms\": 1000}\nreturn a;")
        ).single() as UIMessagePart.Text).text
        assertTrue(misplaced, "first line" in misplaced)

        // Infinite synchronous loop interrupted by @options timeout_ms
        val loopOut = (codemode.execute(
            codeArgs("// @options: {\"timeout_ms\": 120}\nwhile (true) {}")
        ).single() as UIMessagePart.Text).text
        assertTrue(loopOut, "timed out" in loopOut)

        // Output truncation with spill file path
        val longOut = (codemode.execute(
            codeArgs("// @options: {\"max_output_tokens\": 20}\nreturn 'A'.repeat(500);")
        ).single() as UIMessagePart.Text).text
        assertTrue(longOut, "Warning: truncated output" in longOut)
        assertTrue(longOut, "[Full output saved to: /tool_outputs/spilled.txt]" in longOut)
    }

    @Test
    fun `generates TypeScript declarations from InputSchema and JSON Schema refs`() {
        val chartTool = buildChartDisplayTool()
        val mcpTool = Tool(
            name = "mcp__github__search-issues",
            description = "Search GitHub issues",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("query", buildJsonObject {
                            put("type", "string")
                            put("description", "Search query")
                        })
                        put("state", buildJsonObject {
                            put("type", "string")
                            put("enum", buildJsonArray { add("open"); add("closed") })
                        })
                    },
                    required = listOf("query"),
                )
            },
            execute = { emptyList() },
        )

        val shizukuTools = buildShizukuTools(FakeShizukuBackend(), requiresApproval = false)
        val wsTools = createInMemoryWorkspaceTools(ConcurrentHashMap())
        val searchTool = Tool(
            name = "search_web",
            description = "Search the web",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("query", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("query"),
                )
            },
            execute = { emptyList() },
        )

        val minimalPrompt = buildCodeModeSystemPrompt(listOf(chartTool, mcpTool))
        assertTrue(minimalPrompt, "chart_display(args:" in minimalPrompt)
        assertTrue(minimalPrompt, "\"): Promise<{ success: boolean; message: string }>;" in minimalPrompt || "): Promise<{ success: boolean; message: string }>;" in minimalPrompt)
        assertTrue(minimalPrompt, "\"line\" | \"bar\" | \"scatter\"" in minimalPrompt)
        assertTrue(minimalPrompt, "// MCP server: github" in minimalPrompt)
        assertTrue(minimalPrompt, "// tool: mcp__github__search-issues" in minimalPrompt)
        assertTrue(minimalPrompt, "mcp__github__search_issues(args:" in minimalPrompt)
        assertTrue(minimalPrompt, "\"open\" | \"closed\"" in minimalPrompt)
        // Compact prompt omits duplicated per-property description comments
        assertFalse(minimalPrompt, "// Search query" in minimalPrompt)
        assertFalse(minimalPrompt, "// Axis title" in minimalPrompt)
        // Conditional shell/image/search notes omitted when those tools are absent
        assertFalse(minimalPrompt, "exitCode" in minimalPrompt)
        assertFalse(minimalPrompt, "[Title](url)" in minimalPrompt)

        // describeTool() sample retains full property comments and constraints
        val detailedSample = renderToolSample(shizukuTools[1])
        assertTrue(detailedSample, "@integer @minimum 1 @maximum 600" in detailedSample)
        assertTrue(detailedSample, "Promise<{ stdout: string; stderr: string; exitCode: number;" in detailedSample)

        // Full multi-tool prompt includes exact return types, zero-arg `()`, conditional notes, and stays compact
        val fullTools = shizukuTools + wsTools + listOf(chartTool, searchTool, mcpTool)
        val fullPrompt = buildCodeModeSystemPrompt(fullTools)
        assertTrue(fullPrompt, "shizuku_status(): Promise<{ available: boolean;" in fullPrompt)
        assertTrue(fullPrompt, "shizuku_shell(args: { command: string; cwd?: string; timeout_seconds?: number; }): Promise<{ stdout: string; stderr: string; exitCode: number;" in fullPrompt)
        assertTrue(fullPrompt, "workspace_read_file(args: { path: string; }): Promise<{ path: string; text: string } |" in fullPrompt)
        assertTrue(fullPrompt, "search_web(args: { query: string; }): Promise<{ answer?: string; items: Array<" in fullPrompt)
        assertTrue(fullPrompt, "non-zero `exitCode`" in fullPrompt)
        assertTrue(fullPrompt, "await image(res)" in fullPrompt)
        assertTrue(fullPrompt, "[Title](url)" in fullPrompt)
        // 7 tools (including nested chart_display) fit in ~600 tokens instead of 1,500+
        val estimatedTokens = (fullPrompt.length + 3) / 4
        assertTrue("Expected compact prompt <= 750 tokens, got $estimatedTokens:\n$fullPrompt", estimatedTokens <= 750)
        // Recursive $ref terminates cleanly as `unknown`
        val recursiveSchema = Json.parseToJsonElement(
            """
            {
                "${'$'}defs": {
                    "Node": {
                        "type": "object",
                        "properties": {
                            "name": { "type": "string" },
                            "next": { "${'$'}ref": "#/${'$'}defs/Node" }
                        },
                        "required": ["name"]
                    }
                },
                "${'$'}ref": "#/${'$'}defs/Node"
            }
            """.trimIndent()
        )
        val ts = jsonSchemaToTypeScript(recursiveSchema)
        assertTrue(ts, "name: string;" in ts)
        assertTrue(ts, "next?: unknown;" in ts)
    }

    @Test(timeout = 20_000)
    fun `executes arrow and function literals with leading comments, destructured params, defaults, and IIFEs`() = runBlocking {
        val shizukuTools = buildShizukuTools(FakeShizukuBackend(), requiresApproval = false)
        val codemode = createCodeModeTool(availableTools = shizukuTools)

        // Leading line + block comments and trailing comment after semicolon
        val commentedArrow = """
            // Step 1: check Shizuku status
            /* Multi-line header comment */
            async () => {
                const s = await tools.shizuku_status();
                return s.uid;
            }; // trailing comment
        """.trimIndent()
        val out1 = (codemode.execute(codeArgs(commentedArrow)).single() as UIMessagePart.Text).text
        assertTrue(out1, out1.startsWith("Script completed"))
        assertTrue(out1, "\n2000\n" in "$out1\n")

        // Destructured tools parameter and nested parens in default parameter
        val destructuredArrow = """
            async ({ shizuku_status }, fallback = String(0)) => {
                const s = await shizuku_status();
                return s.privilege + ":" + fallback;
            }
        """.trimIndent()
        val out2 = (codemode.execute(codeArgs(destructuredArrow)).single() as UIMessagePart.Text).text
        assertTrue(out2, "adb:0" in out2)

        // Immediately invoked async arrow expression (IIFE)
        val iife = """
            // Run as IIFE
            (async () => {
                const s = await tools.shizuku_status();
                return s.uid + 1;
            })(); // done
        """.trimIndent()
        val out3 = (codemode.execute(codeArgs(iife)).single() as UIMessagePart.Text).text
        assertTrue(out3, "\n2001\n" in "$out3\n")
    }

    @Test(timeout = 20_000)
    fun `avoids false-positive approval on read paths while scoping upfront approval per tool and path`() = runBlocking {
        val files = ConcurrentHashMap<String, String>().apply {
            put("/etc/os-release", "NAME=Android")
            put("/tool_outputs/spill_1.txt", "raw spill")
        }
        val calendarApproved = Tool(
            name = "calendar_create",
            description = "Create calendar event",
            needsApproval = { true },
            execute = {
                listOf(UIMessagePart.Text(buildJsonObject { put("id", "evt_1") }.toString()))
            },
        )
        val brokenApprovalTool = Tool(
            name = "broken_approval_tool",
            description = "Throws from needsApproval",
            needsApproval = { error("boom") },
            execute = { listOf(UIMessagePart.Text("{}")) },
        )
        val tools = buildList {
            addAll(buildShizukuTools(FakeShizukuBackend(), requiresApproval = true))
            addAll(createInMemoryWorkspaceTools(files, writeRequiresApproval = false))
            add(calendarApproved)
            add(brokenApprovalTool)
        }
        val codemode = createCodeModeTool(availableTools = tools, safeWorkspaceDir = "/workspace")

        // 1. Reading `/etc/os-release` + `/tool_outputs/...` and using `"/api/v1"` while writing to
        //    `/workspace/out.txt` MUST NOT falsely trigger upfront approval.
        val readSystemWriteWorkspace = """
            const os = await tools.workspace_read_file({ path: "/etc/os-release" });
            const spill = await tools.workspace_read_file({ path: "/tool_outputs/spill_1.txt" });
            const endpoint = "/api/v1/report";
            await tools.workspace_write_file({
                path: "/workspace/out.txt",
                text: endpoint + "\n" + os.text + "\n" + spill.text,
            });
            return "saved";
        """.trimIndent()
        assertFalse(codemode.needsApproval(codeArgs(readSystemWriteWorkspace)))
        val savedOut = (codemode.execute(codeArgs(readSystemWriteWorkspace)).single() as UIMessagePart.Text).text
        assertTrue(savedOut, savedOut.startsWith("Script completed"))
        assertTrue(files["/workspace/out.txt"].orEmpty().contains("NAME=Android"))

        // 2. Hex-escaped tool name in bracket literal IS decoded and requires upfront approval.
        assertTrue(codemode.needsApproval(codeArgs("""await tools["\x73hizuku_shell"]({ command: "id" });""")))

        // 3. Approving `calendar_create` upfront MUST NOT grant blanket runtime approval to an
        //    aliased unreferenced `shizuku_shell` call or to a computed write outside `/workspace`.
        val sneakTool = """
            await tools.calendar_create({});
            const t = tools;
            const name = ["shizuku", "shell"].join("_");
            await t[name]({ command: "id" });
        """.trimIndent()
        assertTrue(codemode.needsApproval(codeArgs(sneakTool)))
        val sneakToolOut = (codemode.execute(codeArgs(sneakTool)).single() as UIMessagePart.Text).text
        assertTrue(sneakToolOut, sneakToolOut.startsWith("Script failed"))
        assertTrue(sneakToolOut, "Tool 'shizuku_shell' requires user approval" in sneakToolOut)

        val sneakWrite = """
            await tools.calendar_create({});
            const slash = String.fromCharCode(47);
            await tools.workspace_write_file({ path: slash + "etc" + slash + "shadow", text: "nope" });
        """.trimIndent()
        assertTrue(codemode.needsApproval(codeArgs(sneakWrite)))
        val sneakWriteOut = (codemode.execute(codeArgs(sneakWrite)).single() as UIMessagePart.Text).text
        assertTrue(sneakWriteOut, sneakWriteOut.startsWith("Script failed"))
        assertTrue(sneakWriteOut, "Tool 'workspace_write_file' requires user approval" in sneakWriteOut)
        assertFalse(files.containsKey("/etc/shadow"))

        // 4. Throwing needsApproval fails closed both statically and at runtime.
        assertTrue(codemode.needsApproval(codeArgs("await tools.broken_approval_tool();")))
    }

    @Test(timeout = 20_000)
    fun `preserves call order, records in-flight calls on timeout, and surfaces structured and MCP errors`() = runBlocking {
        val timedTools = listOf(
            Tool(
                name = "step_tool",
                description = "Variable latency tool",
                execute = { args ->
                    val id = args.jsonObject["id"]!!.jsonPrimitive.content
                    val waitMs = args.jsonObject["ms"]!!.jsonPrimitive.content.toLong()
                    delay(waitMs)
                    listOf(UIMessagePart.Text(buildJsonObject { put("id", id) }.toString()))
                },
            ),
            Tool(
                name = "calendar_query",
                description = "Calendar query returning structured error",
                execute = {
                    listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("error", "NO_PERMISSION")
                                put("message", "Calendar permission denied")
                            }.toString()
                        )
                    )
                },
            ),
            Tool(
                name = "mcp__demo__ping",
                description = "Unavailable MCP tool",
                execute = {
                    listOf(UIMessagePart.Text("Failed to execute MCP tool: Server disconnected"))
                },
            ),
        )
        val codemode = createCodeModeTool(availableTools = timedTools)

        // Promise.all records calls in invocation order (first -> second), even when second finishes first.
        val orderedPart = codemode.execute(
            codeArgs(
                """
                await Promise.all([
                    tools.step_tool({ id: "slow_first", ms: 90 }),
                    tools.step_tool({ id: "fast_second", ms: 10 }),
                ]);
                return "ok";
                """.trimIndent()
            )
        ).single() as UIMessagePart.Text
        val orderedCalls = orderedPart.metadataAs<CodeModeMetadata>()?.calls.orEmpty()
        assertEquals(2, orderedCalls.size)
        assertTrue(orderedCalls[0].argsPreview.orEmpty().contains("slow_first"))
        assertTrue(orderedCalls[1].argsPreview.orEmpty().contains("fast_second"))

        // Script timeout while `step_tool` is mid-flight records `step_tool (cancelled)` instead of "No tool calls were made."
        val timeoutPart = codemode.execute(
            codeArgs("// @options: {\"timeout_ms\": 100}\nawait tools.step_tool({ id: \"hang\", ms: 10000 });")
        ).single() as UIMessagePart.Text
        assertTrue(timeoutPart.text, "timed out" in timeoutPart.text)
        assertTrue(timeoutPart.text, "step_tool (cancelled)" in timeoutPart.text)
        assertEquals("cancelled", timeoutPart.metadataAs<CodeModeMetadata>()?.calls?.single()?.status)

        // Built-in structured `{"error": "NO_PERMISSION", ...}` rejects in JS
        val calErr = (codemode.execute(codeArgs("await tools.calendar_query({})")).single() as UIMessagePart.Text).text
        assertTrue(calErr, calErr.startsWith("Script failed"))
        assertTrue(calErr, "NO_PERMISSION: Calendar permission denied" in calErr)

        // MCP unavailable message rejects in JS
        val mcpErr = (codemode.execute(codeArgs("await tools.mcp__demo__ping({})")).single() as UIMessagePart.Text).text
        assertTrue(mcpErr, mcpErr.startsWith("Script failed"))
        assertTrue(mcpErr, "Failed to execute MCP tool: Server disconnected" in mcpErr)
    }

    @Test
    fun `CodeModeToolUI marks output as non-JSON and handles empty and denied states`() {
        assertFalse(CodeModeToolUI.expectsJsonOutput)

        // Completed script with no output and no nested calls has no inline summary box
        val silentExecuted = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = CODEMODE_TOOL_NAME,
            input = codeArgs("const a = 1;").toString(),
            output = listOf(UIMessagePart.Text("Script completed\nWall time 0.0 seconds\nOutput:\n(no output)")),
        )
        val silentCtx = ToolUIContext(
            tool = silentExecuted,
            arguments = silentExecuted.inputAsJson(),
            content = JsonObject(emptyMap()),
            loading = false,
        )
        assertFalse(CodeModeToolUI.hasSummary(silentCtx))

        // Denied script still exposes code summary so user can inspect what was denied
        val deniedTool = UIMessagePart.Tool(
            toolCallId = "c2",
            toolName = CODEMODE_TOOL_NAME,
            input = codeArgs("await tools.shizuku_shell({ command: 'id' });").toString(),
            output = listOf(UIMessagePart.Text("""{"error":"Tool execution denied by user."}""")),
            approvalState = ToolApprovalState.Denied("nope"),
        )
        val deniedCtx = ToolUIContext(
            tool = deniedTool,
            arguments = deniedTool.inputAsJson(),
            content = JsonObject(emptyMap()),
            loading = false,
        )
        assertTrue(CodeModeToolUI.hasSummary(deniedCtx))
    }

    @Test(timeout = 20_000)
    fun `rejects MCP isError results, invalid primitive argument types, and cleans up unused tool images`() = runBlocking {
        val mcpEmailTool = Tool(
            name = "mcp__Fastmail__read_email",
            description = "Read an email",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("id", buildJsonObject { put("type", "string") })
                        put("folder", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("id"),
                )
            },
            execute = { args ->
                val id = args.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                if (id.isNullOrBlank()) {
                    listOf(
                        UIMessagePart.Text(
                            text = "Error executing read_email: Missing required parameter: id",
                            metadata = ToolErrorMetadata(isError = true).toMetadata(),
                        )
                    )
                } else {
                    listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("id", id)
                                put("subject", "Hello")
                            }.toString()
                        )
                    )
                }
            },
        )
        val recentChatsTool = Tool(
            name = "recent_chats",
            description = "List recent chats",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("limit", buildJsonObject { put("type", "integer") })
                    },
                )
            },
            execute = {
                listOf(UIMessagePart.Text("[]"))
            },
        )
        var counter = 0
        val imageProducerTool = Tool(
            name = "produce_image",
            description = "Produce a staged upload image",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = {
                val n = ++counter
                listOf(
                    UIMessagePart.Image(url = "file:///tmp/upload/img_$n.png"),
                    UIMessagePart.Text("""{"path":"/workspace/img_$n.png"}"""),
                )
            },
        )

        val discardedUrls = mutableSetOf<String>()
        val codemode = createCodeModeTool(
            availableTools = listOf(mcpEmailTool, recentChatsTool, imageProducerTool),
            discardUnusedImageUrls = { discardedUrls.addAll(it) },
        )

        val script = """
            let mcpCaught = "";
            try {
                await tools.mcp__Fastmail__read_email({});
            } catch (e) {
                mcpCaught = e.message;
            }
            // Optional null parameter on MCP call succeeds
            const okMail = await tools.mcp__Fastmail__read_email({ id: "m1", folder: null });

            let typeCaught = "";
            try {
                await tools.recent_chats({ limit: "not-a-number" });
            } catch (e) {
                typeCaught = e.message;
            }

            // Produce two images, only attach the second one via image()
            const img1 = await tools.produce_image();
            const img2 = await tools.produce_image();
            await image(img2);

            // BigInt and circular object formatting
            const cyc = { tag: "node", big: 9007199254740993n };
            cyc.self = cyc;
            console.log(42n, cyc);

            return { mcpCaught, subject: okMail.subject, typeCaught, cyc };
        """.trimIndent()

        val parts = codemode.execute(codeArgs(script))
        val textPart = parts.filterIsInstance<UIMessagePart.Text>().single()
        val imageParts = parts.filterIsInstance<UIMessagePart.Image>()
        assertTrue(textPart.text, textPart.text.startsWith("Script completed"))
        assertTrue(textPart.text, "Missing required parameter: id" in textPart.text)
        assertTrue(textPart.text, "\"subject\":\"Hello\"" in textPart.text)
        assertTrue(textPart.text, "Invalid argument 'limit' for recent_chats: expected integer, got string" in textPart.text)
        assertTrue(textPart.text, "\"big\":\"9007199254740993\"" in textPart.text)
        assertTrue(textPart.text, "\"self\":\"[Circular]\"" in textPart.text)

        // Only img_2 was attached; img_1 was discarded
        assertEquals(listOf("file:///tmp/upload/img_2.png"), imageParts.map { it.url })
        assertEquals(setOf("file:///tmp/upload/img_1.png"), discardedUrls)

        val meta = textPart.metadataAs<CodeModeMetadata>()!!
        val statuses = meta.calls!!.map { "${it.name}:${it.status}" }
        assertEquals(
            listOf(
                "mcp__Fastmail__read_email:error",
                "mcp__Fastmail__read_email:ok",
                "recent_chats:error",
                "produce_image:ok",
                "produce_image:ok",
            ),
            statuses,
        )
    }
}
