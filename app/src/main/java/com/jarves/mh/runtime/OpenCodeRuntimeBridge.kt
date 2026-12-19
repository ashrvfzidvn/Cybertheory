package com.jarves.mh.runtime

import android.content.Context
import com.jarves.mh.model.ChangeItem
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.ProjectKind
import com.jarves.mh.model.ProviderKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.RuntimeEvent
import com.jarves.mh.model.ToolRequest
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext

/**
 * [RuntimeBridge] driving the OpenCode CLI (`opencode run "<prompt>"`) inside the proot runtime.
 */
class OpenCodeRuntimeBridge(
    private val context: Context,
    private val runtimeInstaller: RuntimeInstaller,
) : RuntimeBridge {
    private val _events = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 256)
    override val events: Flow<RuntimeEvent> = _events

    private val activeProcesses = ConcurrentHashMap<String, Process>()

    override suspend fun startSession(
        projectId: String,
        projectSlug: String,
        projectKind: ProjectKind,
        prompt: String,
        conversationHistory: List<ChatMessage>,
        provider: ProviderProfile,
        selectedSkill: String?,
    ): String {
        val sessionId = UUID.randomUUID().toString()
        _events.tryEmit(RuntimeEvent.SessionStarted(sessionId))
        withContext(Dispatchers.IO) {
            val runtime = runtimeInstaller.installedRuntime()
            val projectDir = File(runtime.rootfs, "workspace/$projectSlug").apply { mkdirs() }

            val env = linkedMapOf<String, String>(
                "HOME" to "/root",
                "TERM" to "xterm-256color",
                "NO_COLOR" to "1",
            )
            val apiKey = provider.authToken.ifBlank { localServerPlaceholderKey(provider) }
            if (apiKey.isNotBlank()) {
                when (provider.kind) {
                    ProviderKind.ANTHROPIC -> env["ANTHROPIC_API_KEY"] = apiKey
                    ProviderKind.LLM_ROUTER -> env["OPENROUTER_API_KEY"] = apiKey
                    ProviderKind.DEEPSEEK -> env["DEEPSEEK_API_KEY"] = apiKey
                    ProviderKind.OPENCODE_ZEN, ProviderKind.OPENCODE_GO -> env["OPENCODE_API_KEY"] = apiKey
                    ProviderKind.NVIDIA_NIM -> env["NVIDIA_API_KEY"] = apiKey
                    ProviderKind.KIMI -> env["MOONSHOT_API_KEY"] = apiKey
                    ProviderKind.CUSTOM, ProviderKind.CLAUDE -> {
                        env["OPENAI_API_KEY"] = apiKey
                        if (provider.baseUrl.isNotBlank()) {
                            env["OPENAI_BASE_URL"] = provider.baseUrl
                        }
                    }
                }
            }

            val modelFlag = provider.model.trim().takeIf { it.isNotEmpty() && it != "default" }
            val cmdArgs = buildList {
                add("opencode")
                add("run")
                if (modelFlag != null) {
                    add("--model")
                    add(modelFlag)
                }
                add(prompt)
            }
            val quotedCmd = cmdArgs.joinToString(" ") { arg ->
                "'${arg.replace("'", "'\"'\"'")}'"
            }
            val envPrefix = env.entries.joinToString(" ") { (k, v) ->
                "$k='${v.replace("'", "'\"'\"'")}'"
            }
            val guestCommand = "cd '/workspace/$projectSlug' && $envPrefix $quotedCmd"

            val prootArgs = listOf(
                runtime.proot.absolutePath,
                "-0",
                "-r", runtime.rootfs.absolutePath,
                "-w", "/workspace/$projectSlug",
                "/bin/sh", "-lc", guestCommand,
            )
            val process = ProcessBuilder(prootArgs)
                .directory(projectDir)
                .redirectErrorStream(true)
                .start()
            activeProcesses[sessionId] = process

            try {
                process.inputStream.bufferedReader().use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val text = line.orEmpty()
                        _events.tryEmit(RuntimeEvent.AssistantDelta(sessionId, text + "\n"))
                    }
                }
                val exitCode = process.waitFor()
                if (exitCode == 0) {
                    _events.tryEmit(RuntimeEvent.SessionCompleted(sessionId))
                } else {
                    _events.tryEmit(RuntimeEvent.SessionFailed(sessionId, "OpenCode exited with code $exitCode"))
                }
            } finally {
                activeProcesses.remove(sessionId)
            }
        }
        return sessionId
    }

    override suspend fun respondToApproval(request: ToolRequest, approved: Boolean) = Unit

    override suspend fun stopSession(sessionId: String) {
        activeProcesses.remove(sessionId)?.destroyForcibly()
    }

    override suspend fun stopActiveSession() {
        activeProcesses.values.forEach { it.destroyForcibly() }
        activeProcesses.clear()
    }

    override suspend fun undoLastChanges(projectId: String): Boolean = false

    override suspend fun acceptLastChanges(projectId: String) = Unit

    override suspend fun loadPendingChanges(projectId: String): List<ChangeItem> = emptyList()

    override suspend fun undoFileChange(projectId: String, path: String): Boolean = false

    override suspend fun acceptFileChange(projectId: String, path: String): Boolean = false
}
