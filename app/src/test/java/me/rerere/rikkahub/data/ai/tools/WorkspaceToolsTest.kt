package me.rerere.rikkahub.data.ai.tools

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.codemode.createCodeModeTool
import me.rerere.rikkahub.data.ai.tools.codemode.renderToolSignature
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionPool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceToolsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val sshPool = SshConnectionPool()

    @After
    fun tearDown() {
        sshPool.close()
        scope.cancel()
    }

    private fun createEnv(): Triple<WorkspaceManager, File, WorkspaceRepository> {
        val uploadDir = temp.newFolder("upload")
        val manager = WorkspaceManager(
            baseDir = temp.newFolder("workspaces"),
            bindMounts = listOf(
                WorkspaceBindMount(source = uploadDir, target = "/upload"),
            ),
        )
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            temp.newFile("settings-${System.nanoTime()}.preferences_pb")
        }
        val repo = WorkspaceRepository(
            dao = InMemoryWorkspaceDAO(),
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = SettingsStore(dataStore, scope),
            sshPool = sshPool,
        )
        return Triple(manager, uploadDir, repo)
    }

    @Test
    fun `workspace_host_path resolves workspace root, new files, and bind mounts`() = runBlocking {
        val (manager, uploadDir, repo) = createEnv()
        val workspace = repo.create("Local WS")
        val tools = createWorkspaceTools(workspace.id, repo)
        val hostPathTool = tools.first { it.name == "workspace_host_path" }

        assertFalse(hostPathTool.needsApproval(buildJsonObject {}))
        assertEquals(
            "workspace_host_path(args?: { path?: string; }): Promise<{ path: string; hostPath: string; exists: boolean; isDirectory: boolean }>;",
            renderToolSignature(hostPathTool, includeComments = false),
        )

        // Default (empty object) resolves /workspace directory
        val defaultJson = Json.parseToJsonElement(
            (hostPathTool.execute(buildJsonObject {}).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals("/workspace", defaultJson["path"]!!.jsonPrimitive.content)
        assertEquals(manager.filesDir(workspace.root).canonicalPath, defaultJson["hostPath"]!!.jsonPrimitive.content)
        assertTrue(defaultJson["exists"]!!.jsonPrimitive.boolean)
        assertTrue(defaultJson["isDirectory"]!!.jsonPrimitive.boolean)

        // Non-existent destination file inside /workspace (for copying into workspace via shizuku_shell)
        val targetJson = Json.parseToJsonElement(
            (
                hostPathTool.execute(buildJsonObject { put("path", "/workspace/pulled/app.apk") })
                    .single() as UIMessagePart.Text
                ).text
        ).jsonObject
        assertEquals("/workspace/pulled/app.apk", targetJson["path"]!!.jsonPrimitive.content)
        assertEquals(
            File(manager.filesDir(workspace.root).canonicalFile, "pulled/app.apk").absolutePath,
            targetJson["hostPath"]!!.jsonPrimitive.content,
        )
        assertFalse(targetJson["exists"]!!.jsonPrimitive.boolean)
        assertFalse(targetJson["isDirectory"]!!.jsonPrimitive.boolean)

        // Bind-mounted /upload file resolves to the real host upload directory
        val uploaded = File(uploadDir, "sample.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val uploadJson = Json.parseToJsonElement(
            (
                hostPathTool.execute(buildJsonObject { put("path", "/upload/sample.bin") })
                    .single() as UIMessagePart.Text
                ).text
        ).jsonObject
        assertEquals("/upload/sample.bin", uploadJson["path"]!!.jsonPrimitive.content)
        assertEquals(uploaded.canonicalPath, uploadJson["hostPath"]!!.jsonPrimitive.content)
        assertTrue(uploadJson["exists"]!!.jsonPrimitive.boolean)
        assertFalse(uploadJson["isDirectory"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `workspace_host_path rejects relative and escaping paths`(): Unit = runBlocking {
        val (_, _, repo) = createEnv()
        val workspace = repo.create("Local WS")
        val hostPathTool = createWorkspaceTools(workspace.id, repo).first { it.name == "workspace_host_path" }

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { hostPathTool.execute(buildJsonObject { put("path", "notes.md") }) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { hostPathTool.execute(buildJsonObject { put("path", "/upload/../outside.txt") }) }
        }
    }

    @Test
    fun `ssh workspace omits workspace_host_path and resolveHostPath returns null`() = runBlocking {
        val dao = InMemoryWorkspaceDAO()
        val manager = WorkspaceManager(baseDir = temp.newFolder("workspaces-ssh"))
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            temp.newFile("ssh-settings.preferences_pb")
        }
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = SettingsStore(dataStore, scope),
            sshPool = sshPool,
        )
        val sshSettings = SshWorkspaceSettings(
            host = "example.com",
            port = 22,
            username = "dev",
            authType = SshAuthType.PASSWORD,
            remoteDir = "/home/dev/work",
        )
        dao.upsert(
            WorkspaceEntity(
                id = "ssh-1",
                name = "Remote",
                root = "ssh-1",
                shellStatus = WorkspaceShellStatus.READY.name,
                createdAt = 0L,
                updatedAt = 0L,
                type = WorkspaceType.SSH.name,
                sshConfig = Json.encodeToString(sshSettings),
            )
        )

        val tools = createWorkspaceTools("ssh-1", repo)
        assertFalse(tools.any { it.name == "workspace_host_path" })
        assertNull(repo.resolveHostPath("ssh-1"))
    }

    @Test
    fun `codemode inline workspace_host_path outside writable root does not flag write approval`() = runBlocking {
        val (_, _, repo) = createEnv()
        val workspace = repo.create("CodeMode WS")
        val wsTools = createWorkspaceTools(workspace.id, repo)
        val codemode = createCodeModeTool(availableTools = wsTools, safeWorkspaceDir = "/workspace")

        val script = """
            const { hostPath } = await tools.workspace_host_path({ path: "/upload/report.txt" });
            const outName = "path.txt";
            await tools.workspace_write_file({ path: "/workspace/" + outName, text: hostPath });
            return hostPath;
        """.trimIndent()
        assertFalse(codemode.needsApproval(buildJsonObject { put("code", script) }))
    }
}

private class InMemoryWorkspaceDAO : WorkspaceDAO {
    private val map = linkedMapOf<String, WorkspaceEntity>()
    private val flow = MutableStateFlow<List<WorkspaceEntity>>(emptyList())

    override fun listFlow(): Flow<List<WorkspaceEntity>> = flow

    override suspend fun getById(id: String): WorkspaceEntity? = map[id]

    override suspend fun upsert(workspace: WorkspaceEntity) {
        map[workspace.id] = workspace
        flow.value = map.values.toList()
    }

    override suspend fun getAll(): List<WorkspaceEntity> = map.values.toList()

    override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int {
        val cur = map[id] ?: return 0
        map[id] = cur.copy(shellStatus = shellStatus, updatedAt = updatedAt)
        flow.value = map.values.toList()
        return 1
    }

    override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int {
        val cur = map[id] ?: return 0
        map[id] = cur.copy(shellCompatibilityMode = enabled, updatedAt = updatedAt)
        flow.value = map.values.toList()
        return 1
    }

    override suspend fun deleteById(id: String): Int {
        val removed = map.remove(id) != null
        flow.value = map.values.toList()
        return if (removed) 1 else 0
    }
}
