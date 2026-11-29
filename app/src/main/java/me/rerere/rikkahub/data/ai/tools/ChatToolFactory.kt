package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.codemode.CODEMODE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.codemode.createCodeModeTool
import me.rerere.rikkahub.data.ai.tools.codemode.getCodeModeCallableTools
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.workspace.WorkspaceShellStatus
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "ChatToolFactory"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024

// 搜索结果的体积由用户设置的结果数决定，且结果列表 UI 与引用跳转都依赖完整的 JSON 结构，不参与截断；
// codemode 自身已按 token 预算做首尾截断并落盘完整输出，保留其结构化元数据和尾部日志
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web", CODEMODE_TOOL_NAME)

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val backgroundShellManager: BackgroundShellManager,
    private val filesManager: FilesManager,
) {
    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversationId: Uuid,
        workspaceCwd: String? = null,
    ): List<Tool> {
        val workspaceId = assistant.workspaceId?.toString()
        val workspaceTools =
            createWorkspaceToolsIfReady(workspaceId, workspaceCwd, conversationId)
        val baseTools = buildList {
            if (assistant.enableMemory) {
                addAll(buildMemoryTools(memoryRepository, assistant.memoryId))
            }
            if (shouldUseExternalWebSearch(assistant, model)) {
                addAll(createSearchTools(settings))
            }
            addAll(localTools.getTools(assistant.localTools, assistant.shizukuShellRequiresApproval))
            if (assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, assistant.id))
            }
            addAll(workspaceTools)
            if (assistant.enabledSkills.isNotEmpty()) {
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills,
                        allSkills = skillManager.listSkills(),
                    )
                )
            }

            val mcpTools = mcpManager.getAllAvailableTools(assistant)
            val invalidNames = mcpTools
                .map { it.second }
                .distinct()
                .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
            if (invalidNames.isNotEmpty()) {
                throw InvalidMcpServerNamesException(invalidNames)
            }
            mcpTools.forEach { (serverId, serverName, tool) ->
                add(
                    Tool(
                        name = "mcp__${serverName}__${tool.name}",
                        description = tool.description ?: "",
                        parameters = { tool.inputSchema },
                        needsApproval = { tool.needsApproval },
                        execute = { mcpManager.callTool(serverId, tool.name, it.jsonObject) },
                    )
                )
            }
        }
        // 过长的输出存成文件让模型用 shell 按需读取；没有 shell 时模型读不到文件，只能原样返回。
        // 文件放在本机, 只有本地 Rootfs 挂载了 /tool_outputs, 远程工作区同样读不到
        val canReadToolOutputs = workspaceTools.isNotEmpty() &&
            workspaceId?.let { workspaceRepository.getById(it) }?.capabilities()?.rootfs == true

        val allTools = if (
            LocalToolOption.CodeMode in assistant.localTools &&
            getCodeModeCallableTools(baseTools).isNotEmpty()
        ) {
            val safeWorkspaceDir = workspaceId?.let { workspaceRepository.layout(it)?.workspaceDir } ?: "/workspace"
            val codeModeTool = createCodeModeTool(
                // 脚本内调用原始工具以获取未截断的完整 JSON 数据
                availableTools = baseTools,
                safeWorkspaceDir = safeWorkspaceDir,
                saveImageBytes = { bytes, mimeType ->
                    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                        ?: mimeType.substringAfter('/', "png")
                    filesManager.createChatFilesByByteArrays(
                        byteArrays = listOf(bytes),
                        displayName = "codemode_image.$ext",
                        mimeType = mimeType,
                    ).first().toString()
                },
                saveSpillFile = if (canReadToolOutputs) ::saveToolOutputFile else null,
                discardUnusedImageUrls = { unusedUrls ->
                    filesManager.deleteChatFiles(unusedUrls.map { it.toUri() })
                },
            )
            baseTools + codeModeTool
        } else {
            baseTools
        }

        return if (canReadToolOutputs) allTools.map(::withOutputTruncation) else allTools
    }

    private fun saveToolOutputFile(fullText: String): String {
        val fileName = "${Uuid.random()}.txt"
        Log.i(TAG, "saveToolOutputFile: saving ${fullText.length} chars to $fileName")
        val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        File(outputDir, fileName).writeText(fullText)
        return "/tool_outputs/$fileName"
    }

    private fun withOutputTruncation(tool: Tool): Tool {
        if (tool.name in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return tool
        val execute = tool.execute
        return tool.copy(execute = { truncateOutput(execute(it)) })
    }

    private fun truncateOutput(output: List<UIMessagePart>): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }
        if (totalChars <= MAX_TOOL_OUTPUT_CHARS) return output

        val fullText = textParts.joinToString("\n") { it.text }
        val savedPath = saveToolOutputFile(fullText)

        return listOf(
            UIMessagePart.Text(
                text = buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    appendLine("Full output saved to: $savedPath")
                    appendLine("Use shell to read: `cat $savedPath`")
                    appendLine("Use shell to search: `grep \"pattern\" $savedPath`")
                    appendLine()
                    append(fullText.take(TOOL_OUTPUT_PREVIEW_CHARS))
                },
                metadata = textParts.firstNotNullOfOrNull { it.metadata },
            )
        ) + output.filter { it !is UIMessagePart.Text }
    }

    private suspend fun createWorkspaceToolsIfReady(
        workspaceId: String?,
        cwd: String?,
        conversationId: Uuid,
    ): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd, conversationId, backgroundShellManager)
    }
}
