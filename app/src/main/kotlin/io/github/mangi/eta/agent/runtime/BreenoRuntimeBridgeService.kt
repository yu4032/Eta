package io.github.mangi.eta.agent.runtime

import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeImageTransfer
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentWireText
import io.github.mangi.eta.core.ModuleConfig
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Model-only endpoint. No binding to the general Runtime or access to its runs or results. */
class BreenoRuntimeBridgeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var active: Call? = null
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::receive))

    private class Call(val id: String, val uid: Int, val target: Messenger) {
        val controller = AgentRunController()
        val death = IBinder.DeathRecipient { controller.cancel() }
    }

    override fun onBind(intent: Intent?): IBinder? =
        messenger.binder.takeIf { intent?.action == AgentRuntimeWire.ACTION_BIND }

    private fun receive(msg: Message): Boolean {
        if (!trusted(msg.sendingUid)) {
            if (msg.what == AgentRuntimeWire.MSG_START_RUN) runCatching { AgentRuntimeWire.closeImageDescriptors(msg.data) }
            return true
        }
        val id = runCatching { AgentRuntimeWire.runIdFromBundle(msg.data) }.getOrDefault("")
        when (msg.what) {
            AgentRuntimeWire.MSG_CANCEL -> active?.takeIf { it.uid == msg.sendingUid && it.id == id }?.controller?.cancel()
            AgentRuntimeWire.MSG_START_RUN -> {
                val reply = msg.replyTo
                if (reply == null || !id.matches(RUN_ID) || active != null) {
                    runCatching { AgentRuntimeWire.closeImageDescriptors(msg.data) }
                    if (reply != null) sendResult(reply, failure(id.take(32), "小布接管忙碌或请求无效"))
                    return true
                }
                val incoming = runCatching { AgentRuntimeWire.incomingRunRequestFromBundle(msg.data) }.getOrNull()
                if (incoming == null) {
                    sendResult(reply, failure(id, "小布接管请求格式无效"))
                    return true
                }
                val call = Call(id, msg.sendingUid, reply)
                if (runCatching { reply.binder.linkToDeath(call.death, 0) }.isFailure) {
                    incoming.close()
                    return true
                }
                active = call
                worker.execute { execute(call, incoming) }
            }
        }
        return true
    }

    private fun execute(call: Call, incoming: AgentRuntimeWire.IncomingRunRequest) {
        val result = incoming.use {
            runCatching {
                call.controller.throwIfCancelled()
                require(incoming.images.all { it.fileDescriptor != null }) { "Only local image attachments are supported" }
                val request = AgentRuntimeImageTransfer.materialize(incoming)
                send(call.target, AgentRuntimeWire.MSG_REQUEST_INGESTED, AgentRuntimeWire.ackBundle(call.id))
                require(request.prompt.length <= 32_000 && (request.prompt.isNotBlank() || request.images.isNotEmpty()))
                // Use only Eta's model selection. Do not trust the request's provider, credentials, settings or handoff.
                val config = runBlocking { RuntimeConfigRepository.assistantOverlayRuntimeConfig() }
                    ?: return@runCatching failure(call.id, "请先在 Eta 配置可用模型")
                val response = AgentModelClient.complete(
                    config = config.copy(systemPrompt = "", hostedWebSearchEnabled = false, terminalTools = false,
                        browserTools = false, deviceDirectTools = false, deviceSensitiveReadTools = false,
                        deviceSensitiveActionTools = false, subagentTools = false, autoCompactionEnabled = false),
                    prompt = request.prompt,
                    images = request.images,
                    history = request.history.asSequence().filter { it.role == "user" || it.role == "assistant" }
                        .toList().takeLast(24).map { AgentModelClient.ConversationMessage(it.role, it.content.take(8_000)) },
                    toolExecutor = AgentModelClient.ToolExecutor { error("Breeno cannot execute tools") },
                    toolFilter = { JSONArray() },
                    runController = call.controller,
                    onEvent = { event ->
                        if (event is AgentEvent.AssistantBlockDelta && event.kind != AgentEvent.AssistantBlockKind.TOOL_CALL) {
                            send(call.target, AgentRuntimeWire.MSG_EVENT, AgentRuntimeWire.eventToBundle(event))
                        }
                    },
                )
                AgentRuntimeWire.RunResult(call.id, true, response.content, reasoningContent = response.reasoningContent)
            }.getOrElse { failure(call.id, if (call.controller.isCancelled) "小布接管已取消" else "小布接管的模型请求失败") }
        }
        main.post {
            runCatching { call.target.binder.unlinkToDeath(call.death, 0) }
            if (active === call) {
                active = null
                sendResult(call.target, result)
            }
        }
    }

    override fun onDestroy() {
        active?.let {
            it.controller.cancel()
            runCatching { it.target.binder.unlinkToDeath(it.death, 0) }
        }
        active = null
        worker.shutdown()
        super.onDestroy()
    }

    private fun trusted(uid: Int): Boolean = runCatching {
        val pkg = ModuleConfig.BREENO_PACKAGE
        if (packageManager.getPackagesForUid(uid)?.singleOrNull() != pkg) return@runCatching false
        val info = packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        val app = info.applicationInfo ?: return@runCatching false
        if (app.uid != uid || app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) return@runCatching false
        val cert = info.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray() ?: return@runCatching false
        MessageDigest.getInstance("SHA-256").digest(cert).joinToString("") { "%02x".format(it) } in SIGNERS
    }.getOrDefault(false)

    private fun sendResult(target: Messenger, result: AgentRuntimeWire.RunResult) {
        if (!send(target, AgentRuntimeWire.MSG_RESULT, AgentRuntimeWire.toBundle(result, cacheDir))) {
            send(target, AgentRuntimeWire.MSG_RESULT, AgentRuntimeWire.toBundle(failure(result.runId, "小布接管结果传输失败")))
        }
    }

    private fun send(target: Messenger, what: Int, data: android.os.Bundle): Boolean = runCatching {
        AgentWireText.send(target, Message.obtain(null, what).apply { this.data = data })
    }.isSuccess

    private fun failure(id: String, reason: String) = AgentRuntimeWire.RunResult(id, false, "", reason)

    private companion object {
        val RUN_ID = Regex("[0-9a-f]{32}")
        // v3/v3.1 signers of the verified, system-installed HeyTap SpeechAssist APK.
        val SIGNERS = setOf(
            "a7e23cceb52c3bcdba1da839b8a46d04baa267606cede15c2fbeadac32a3bed5",
            "4b9095b0b71b655a83d52d80ab9f6ab75ae92d981ff18d41377bcba324d486ee",
        )
    }
}
