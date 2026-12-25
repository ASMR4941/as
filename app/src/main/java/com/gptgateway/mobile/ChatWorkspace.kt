package com.gptgateway.mobile

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ChatMessage(val id: String, val role: String, val content: String)
data class DraftTextAttachment(val name: String, val content: String)

data class StoredChatDraft(val text: String, val attachments: List<DraftTextAttachment>)

object ChatHistoryStore {
    private const val HISTORY = "mobile_chat_history_v1"
    private const val DRAFT = "mobile_chat_draft_v1"

    fun load(context: Context): List<ChatMessage> = try {
        val raw = SecretStore.getSecret(context, HISTORY) ?: return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id")
            val role = item.optString("role")
            val content = item.optString("content")
            if (id.isBlank() || role !in setOf("user", "assistant") || content.isBlank()) null
            else ChatMessage(id, role, content)
        }.takeLast(80)
    } catch (_: Exception) { emptyList() }

    fun save(context: Context, messages: List<ChatMessage>) {
        val array = JSONArray()
        messages.takeLast(80).forEach { message ->
            array.put(JSONObject().put("id", message.id).put("role", message.role).put("content", message.content))
        }
        SecretStore.putSecret(context, HISTORY, array.toString())
    }

    fun loadDraft(context: Context): StoredChatDraft = try {
        val raw=SecretStore.getSecret(context,DRAFT) ?: return StoredChatDraft("",emptyList())
        val json=JSONObject(raw)
        val array=json.optJSONArray("attachments") ?: JSONArray()
        val files=(0 until array.length()).mapNotNull { i ->
            val item=array.optJSONObject(i) ?: return@mapNotNull null
            DraftTextAttachment(item.optString("name"),item.optString("content"))
        }
        StoredChatDraft(json.optString("text"),files)
    } catch (_:Exception) { StoredChatDraft("",emptyList()) }

    fun saveDraft(context: Context, draft: StoredChatDraft) {
        val files=JSONArray()
        draft.attachments.forEach { files.put(JSONObject().put("name",it.name).put("content",it.content)) }
        SecretStore.putSecret(context,DRAFT,JSONObject().put("text",draft.text).put("attachments",files).toString())
    }

    fun clearDraft(context: Context) = SecretStore.removeSecret(context,DRAFT)
    fun clear(context: Context) {
        SecretStore.removeSecret(context,HISTORY)
        clearDraft(context)
    }
}

object MobileChatClient {
    @Volatile private var activeConnection: HttpURLConnection? = null

    fun cancelActive() { activeConnection?.disconnect() }

    suspend fun streamProvider(
        context: Context,
        messages: List<ChatMessage>,
        systemPrompt: String = "",
        onDelta: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val config = ProviderStore.active(context)
            ?: throw IllegalStateException("请先在「模型」页面配置并测试一个 API Provider。")
        val endpoint = URL(config.baseUrl.trimEnd('/') + "/chat/completions")
        val connection = endpoint.openConnection() as HttpURLConnection
        activeConnection=connection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 120000
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "text/event-stream")
            val input = JSONArray()
            if(systemPrompt.isNotBlank()) input.put(JSONObject().put("role","system").put("content",systemPrompt))
            messages.forEach { input.put(JSONObject().put("role", it.role).put("content", it.content)) }
            val payload = JSONObject().put("model", config.modelId).put("messages", input).put("stream", true)
                .toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("Provider 请求失败（HTTP $status）：${safeError(detail)}")
            }
            val output = StringBuilder()
            var completed = false
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isBlank()) continue
                    if (data == "[DONE]") { completed = true; continue }
                    val event = JSONObject(data)
                    val choices = event.optJSONArray("choices") ?: continue
                    val choice = choices.optJSONObject(0)
                    if (choice?.opt("finish_reason") != null && choice.opt("finish_reason") != JSONObject.NULL) completed = true
                    val delta = choice?.optJSONObject("delta")?.optString("content").orEmpty()
                    if (delta.isNotEmpty()) {
                        output.append(delta)
                        withContext(kotlinx.coroutines.Dispatchers.Main) { onDelta(delta) }
                    }
                    val error = event.optJSONObject("error")
                    if (error != null) throw IllegalStateException(error.optString("message", "Provider 流式请求失败。"))
                }
            }
            if (!completed) throw IllegalStateException("Provider 响应流未正常结束，不能视为成功。")
            output.toString().ifBlank { throw IllegalStateException("Provider 未返回任何文本内容。") }
        } finally {
            if(activeConnection===connection) activeConnection=null
            connection.disconnect()
        }
    }

    suspend fun streamPlan(
        context: Context,
        model: String,
        messages: List<ChatMessage>,
        systemPrompt: String = "",
        onDelta: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val token = ChatGptSessionProvider.accessTokenForRequest(context)
        val input = JSONArray()
        messages.forEach { input.put(JSONObject().put("role", it.role).put("content", it.content)) }
        val request = JSONObject().put("model", model).put("input", input).put("store", false).put("stream", true)
        if(systemPrompt.isNotBlank()) request.put("instructions",systemPrompt)
        val connection = URL("https://api.openai.com/v1/responses").openConnection() as HttpURLConnection
        activeConnection=connection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 20000
            connection.readTimeout = 120000
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "text/event-stream")
            val payload = request.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("ChatGPT Plan 请求失败（HTTP $status）：${safeError(detail)}")
            }
            val output = StringBuilder()
            var completed = false
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isBlank() || data == "[DONE]") continue
                    val event = JSONObject(data)
                    when (event.optString("type")) {
                        "response.output_text.delta" -> {
                            val delta = event.optString("delta")
                            if (delta.isNotEmpty()) {
                                output.append(delta)
                                withContext(kotlinx.coroutines.Dispatchers.Main) { onDelta(delta) }
                            }
                        }
                        "response.completed" -> completed = true
                        "response.failed", "response.incomplete", "error" -> {
                            val error = event.optJSONObject("response")?.optJSONObject("error")
                                ?: event.optJSONObject("error")
                            throw IllegalStateException(error?.optString("message") ?: "Responses 请求未能完成。")
                        }
                    }
                }
            }
            if (!completed) throw IllegalStateException("响应流未收到 response.completed，不能视为成功。")
            output.toString().ifBlank { "(模型完成了请求，但没有返回文本内容。)" }
        } finally {
            if(activeConnection===connection) activeConnection=null
            connection.disconnect()
        }
    }

    private fun safeError(body: String): String = try {
        JSONObject(body).optJSONObject("error")?.optString("message")?.take(240) ?: body.take(240)
    } catch (_: Exception) { body.take(240) }
}

@Composable
fun ChatWorkspaceScreen(
    account: ChatGptAccount?,
    accountModels: List<ChatGptModel>,
    selectedAccountModel: String?,
    onSelectAccountModel: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ttsReady by remember { mutableStateOf(false) }
    var ttsEngine by remember { mutableStateOf<TextToSpeech?>(null) }
    androidx.compose.runtime.DisposableEffect(context) {
        val engine=TextToSpeech(context) { result -> ttsReady=result==TextToSpeech.SUCCESS }
        ttsEngine=engine
        onDispose { engine.stop(); engine.shutdown(); ttsEngine=null; ttsReady=false }
    }
    var messages by remember { mutableStateOf(ChatHistoryStore.load(context)) }
    val initialDraft=remember { ChatHistoryStore.loadDraft(context) }
    var draft by remember { mutableStateOf(initialDraft.text) }
    var attachments by remember { mutableStateOf(initialDraft.attachments) }
    var rolePrompt by remember { mutableStateOf(SecretStore.getSecret(context,"chat_role_prompt").orEmpty()) }
    var showRoleCard by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var route by remember { mutableStateOf(if (account?.canUsePlan == true) "plan" else "provider") }
    var error by remember { mutableStateOf<String?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var pendingPcApproval by remember { mutableStateOf<PcBridgeApproval?>(null) }
    var approvalWaiter by remember { mutableStateOf<CompletableDeferred<String>?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { uris.mapNotNull { readTextAttachment(context, it) } }
                if (attachments.size + loaded.size > 6) throw IllegalArgumentException("一次最多添加 6 个文本附件。")
                attachments = attachments + loaded
                if (loaded.isEmpty() && uris.isNotEmpty()) error = "目前仅支持文本类附件（TXT、Markdown、CSV、JSON 等）。图片、音频和视频会在能力适配后开放。"
            } catch(e:Exception) { error=e.message ?: "读取附件失败。" }
        }
    }
    val voicePicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) draft = listOf(draft, text).filter { it.isNotBlank() }.joinToString("\n")
    }

    LaunchedEffect(Unit) {
        if (messages.isEmpty()) messages = ChatHistoryStore.load(context)
    }
    LaunchedEffect(draft,attachments) {
        kotlinx.coroutines.delay(350)
        ChatHistoryStore.saveDraft(context,StoredChatDraft(draft,attachments))
    }
    LaunchedEffect(rolePrompt) { SecretStore.putSecret(context,"chat_role_prompt",rolePrompt) }

    val messageScroll = rememberScrollState()
    LaunchedEffect(messages.size,messages.lastOrNull()?.content?.length) { messageScroll.animateScrollTo(messageScroll.maxValue) }

    Column(
        Modifier.fillMaxSize().padding(horizontal=16.dp, vertical=12.dp),
        verticalArrangement=Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("聊天",style=MaterialTheme.typography.headlineSmall,fontWeight=FontWeight.Bold)
                Text("选择通道后开始对话",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick={ messages=emptyList(); ChatHistoryStore.clear(context); error=null },enabled=messages.isNotEmpty()) {
                Text("清空对话")
            }
        }

        Row(
            modifier=Modifier.fillMaxWidth(),
            horizontalArrangement=Arrangement.spacedBy(6.dp),
            verticalAlignment=Alignment.CenterVertically
        ) {
            FilterChip(selected=route=="plan",onClick={route="plan"},enabled=account?.canUsePlan==true,label={Text("ChatGPT")})
            FilterChip(selected=route=="provider",onClick={route="provider"},label={Text("API")})
            FilterChip(selected=route=="pc",onClick={route="pc"},enabled=PcBridgeStore.token(context).isNotBlank(),label={Text("电脑 Codex")})
            Spacer(Modifier.weight(1f))
            TextButton(onClick={showRoleCard=!showRoleCard},contentPadding=PaddingValues(horizontal=6.dp)) {
                Text(if(showRoleCard)"收起角色卡" else "角色卡")
            }
        }

        if(showRoleCard) {
            OutlinedTextField(
                value=rolePrompt,onValueChange={rolePrompt=it},modifier=Modifier.fillMaxWidth(),
                label={Text("系统角色设定")},placeholder={Text("身份、语气、行为边界与工作方式…")},
                minLines=2,maxLines=4,enabled=!sending
            )
            Text("仅作用于应用内 ChatGPT / API 对话；电脑 Codex 使用其自身指令。",
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Card(
            modifier=Modifier.fillMaxWidth(),
            shape=RoundedCornerShape(14.dp),
            colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        when(route) { "plan"->"ChatGPT 账号"; "pc"->"电脑 Codex"; else->"API Provider" },
                        style=MaterialTheme.typography.labelLarge,fontWeight=FontWeight.SemiBold
                    )
                    Text(
                        when(route) {
                            "plan"->selectedAccountModel ?: accountModels.firstOrNull()?.slug ?: "请先连接账号并刷新模型"
                            "pc"->"通过已配对电脑执行任务"
                            else->ProviderStore.active(context)?.modelId ?: "请先配置 API Provider"
                        },
                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if(route=="pc") Icon(Icons.Default.Computer,contentDescription="电脑通道")
                else if(route=="plan") Icon(Icons.Default.VerifiedUser,contentDescription="账号通道")
                else Icon(Icons.Default.Cloud,contentDescription="API 通道")
            }
        }

        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(messageScroll),
            verticalArrangement=Arrangement.spacedBy(6.dp)
        ) {
            if(messages.isEmpty()) {
                Card(
                    Modifier.fillMaxWidth().padding(top=20.dp),
                    colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surface)
                ) {
                    Column(Modifier.fillMaxWidth().padding(22.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Forum,contentDescription=null,tint=MaterialTheme.colorScheme.primary,modifier=Modifier.size(34.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("准备好开始了",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
                        Text(
                            "选择 ChatGPT、API Provider 或电脑 Codex。输入文字、添加文件或使用语音转写。",
                            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            messages.forEach { message ->
                val mine = message.role=="user"
                Row(Modifier.fillMaxWidth(),horizontalArrangement=if(mine) Arrangement.End else Arrangement.Start) {
                    Card(
                        Modifier.fillMaxWidth(if(mine) 0.88f else 0.96f),
                        shape=RoundedCornerShape(if(mine) 18.dp else 14.dp),
                        colors=CardDefaults.cardColors(
                            containerColor=if(mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Column(Modifier.padding(horizontal=13.dp,vertical=10.dp)) {
                            Text(if(mine) "你" else "助手",style=MaterialTheme.typography.labelSmall,
                                color=MaterialTheme.colorScheme.onSurfaceVariant,fontWeight=FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                            Text(message.content.ifBlank { if(sending) "正在生成…" else "（空回复）" })
                            if(!mine && message.content.isNotBlank()) {
                                TextButton(
                                    onClick={ttsEngine?.speak(message.content,TextToSpeech.QUEUE_FLUSH,null,message.id)},
                                    enabled=ttsReady,
                                    contentPadding=PaddingValues(horizontal=4.dp,vertical=0.dp)
                                ) { Icon(Icons.Default.VolumeUp,contentDescription=null,modifier=Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("朗读") }
                            }
                        }
                    }
                }
            }
        }

        if(attachments.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                attachments.forEachIndexed { index,item ->
                    AssistChip(
                        onClick={attachments=attachments.filterIndexed { i,_->i!=index }},
                        label={Text("${item.name}  ×")},
                        leadingIcon={Icon(Icons.Default.AttachFile,contentDescription=null)}
                    )
                }
            }
        }

        pendingPcApproval?.let { approval ->
            AlertDialog(
                onDismissRequest={approvalWaiter?.complete("decline")},
                title={Text("电脑操作需要你的批准")},
                text={Text(approval.summary)},
                confirmButton={Button(onClick={approvalWaiter?.complete("accept")}){Text("允许本次操作")}},
                dismissButton={TextButton(onClick={approvalWaiter?.complete("decline")}){Text("拒绝")}}
            )
        }
        if(error!=null) {
            Text(error!!,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
        }

        OutlinedTextField(
            value=draft,onValueChange={draft=it},modifier=Modifier.fillMaxWidth(),
            placeholder={Text("发送消息…")},minLines=1,maxLines=4,enabled=!sending,
            shape=RoundedCornerShape(18.dp)
        )
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick={filePicker.launch(arrayOf("text/*","application/json","application/xml","text/csv"))},enabled=!sending) {
                Icon(Icons.Default.AttachFile,contentDescription="添加文本文件")
            }
            IconButton(onClick={
                val intent=Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE,"zh-CN")
                    putExtra(RecognizerIntent.EXTRA_PROMPT,"请开始说话")
                }
                try { voicePicker.launch(intent) } catch (_:Exception) { error="当前设备没有可用的语音识别服务。" }
            },enabled=!sending) { Icon(Icons.Default.Mic,contentDescription="语音输入") }
            Spacer(Modifier.weight(1f))
            if(sending) {
                OutlinedButton(onClick={MobileChatClient.cancelActive();PcBridgeChatClient.interrupt(context);activeJob?.cancel()}) {
                    Icon(Icons.Default.Stop,contentDescription=null); Spacer(Modifier.width(5.dp)); Text("停止")
                }
            } else {
                Button(
                    onClick={
                        val text=buildString {
                            append(draft.trim())
                            attachments.forEach { append("\\n\\n[附件：${it.name}]\\n"); append(it.content) }
                        }.trim()
                        if(text.isBlank()) { error="请输入消息或添加文本附件。"; return@Button }
                        val user=ChatMessage(java.util.UUID.randomUUID().toString(),"user",text)
                        val assistant=ChatMessage(java.util.UUID.randomUUID().toString(),"assistant","")
                        val prior=messages+user
                        messages=prior+assistant
                        ChatHistoryStore.save(context,messages)
                        draft="";attachments=emptyList();ChatHistoryStore.clearDraft(context);error=null;sending=true
                        activeJob=scope.launch {
                            try {
                                var accumulated=""
                                val onDelta:suspend (String)->Unit={delta->
                                    accumulated+=delta
                                    messages=messages.map { if(it.id==assistant.id) it.copy(content=accumulated) else it }
                                }
                                if(route=="pc") {
                                    PcBridgeChatClient.streamTurn(context,text,onDelta) { approval->
                                        val waiter=CompletableDeferred<String>()
                                        pendingPcApproval=approval;approvalWaiter=waiter
                                        val decision=waiter.await()
                                        pendingPcApproval=null;approvalWaiter=null
                                        decision
                                    }
                                } else if(route=="plan") {
                                    val model=selectedAccountModel ?: accountModels.firstOrNull()?.slug
                                        ?: ChatGptSessionProvider.refreshModels(context).firstOrNull()?.slug
                                        ?: throw IllegalStateException("账号模型目录为空，请先在「连接」页面刷新模型。")
                                    onSelectAccountModel(model)
                                    MobileChatClient.streamPlan(context,model,prior,rolePrompt,onDelta)
                                } else {
                                    MobileChatClient.streamProvider(context,prior,rolePrompt,onDelta)
                                }
                                ChatHistoryStore.save(context,messages)
                            } catch(e:Exception) {
                                if(e !is kotlinx.coroutines.CancellationException) {
                                    error=e.message ?: "请求失败"
                                    messages=messages.filterNot { it.id==assistant.id }
                                    ChatHistoryStore.save(context,messages)
                                }
                            } finally {sending=false;activeJob=null}
                        }
                    },
                    enabled=draft.isNotBlank() || attachments.isNotEmpty(),
                    shape=RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.Send,contentDescription=null);Spacer(Modifier.width(6.dp));Text("发送")
                }
            }
        }
    }
}

private fun readTextAttachment(context: Context, uri: Uri): DraftTextAttachment? {
    val mime=context.contentResolver.getType(uri).orEmpty()
    if(!mime.startsWith("text/") && mime !in setOf("application/json","application/xml")) return null
    val name=context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { cursor ->
        if(cursor.moveToFirst()) cursor.getString(0) else null
    } ?: "attachment.txt"
    val content=context.contentResolver.openInputStream(uri)?.use { input ->
        val output=java.io.ByteArrayOutputStream()
        val buffer=ByteArray(8192)
        var total=0
        while(true) {
            val count=input.read(buffer)
            if(count<0) break
            total+=count
            if(total>64*1024) throw IllegalArgumentException("附件 $name 超过 64 KiB，请拆分后再添加。")
            output.write(buffer,0,count)
        }
        output.toString(Charsets.UTF_8.name())
    } ?: return null
    return DraftTextAttachment(name,content)
}


@Composable
private fun ChatInfoCard(title:String,value:String,subtitle:String) {
    Card(Modifier.fillMaxWidth().padding(vertical=6.dp),shape=RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text(title,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            Text(subtitle,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
