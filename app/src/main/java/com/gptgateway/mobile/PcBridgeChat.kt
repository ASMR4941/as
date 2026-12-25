package com.gptgateway.mobile

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class PcBridgeApproval(
    val requestId:String,
    val method:String,
    val summary:String
)

object PcBridgeChatClient {
    @Volatile private var eventConnection:HttpURLConnection?=null

    suspend fun streamTurn(
        context:Context,
        text:String,
        onDelta:suspend (String)->Unit,
        onApproval:suspend (PcBridgeApproval)->String
    ):String=coroutineScope {
        val base=PcBridgeStore.baseUrl(context).trimEnd('/')
        val token=PcBridgeStore.token(context)
        require(base.isNotBlank() && token.isNotBlank()) { "请先在「连接」页面配对电脑。" }
        val prefs=context.getSharedPreferences("pc_bridge",Context.MODE_PRIVATE)
        var threadId=prefs.getString("thread_id",null)
        if(threadId.isNullOrBlank()) {
            threadId=createThread(base,token)
            prefs.edit().putString("thread_id",threadId).apply()
        } else {
            try { resumeThread(base,token,threadId) }
            catch (_:Exception) {
                threadId=createThread(base,token)
                prefs.edit().putString("thread_id",threadId).apply()
            }
        }

        val ready=CompletableDeferred<Unit>()
        val completed=CompletableDeferred<String>()
        val eventJob=launch {
            readEvents(base,token,ready,completed,onDelta,onApproval)
        }
        try {
            withTimeout(15000) { ready.await() }
            postJson(base,"/v1/threads/$threadId/turn",token,JSONObject().put("text",text))
            withTimeout(5*60*1000L) { completed.await() }
        } finally {
            eventConnection?.disconnect()
            eventJob.cancel()
        }
    }

    fun interrupt(context:Context) {
        val threadId=context.getSharedPreferences("pc_bridge",Context.MODE_PRIVATE).getString("thread_id",null) ?: return
        val base=PcBridgeStore.baseUrl(context).trimEnd('/')
        val token=PcBridgeStore.token(context)
        if(base.isBlank() || token.isBlank()) return
        Thread {
            try {
                val connection=URL("$base/v1/threads/$threadId/interrupt").openConnection() as HttpURLConnection
                connection.requestMethod="POST"
                connection.connectTimeout=5000
                connection.readTimeout=5000
                connection.setRequestProperty("Authorization","Bearer $token")
                connection.doOutput=true
                connection.setFixedLengthStreamingMode(2)
                connection.outputStream.use { it.write("{}".toByteArray()) }
                connection.responseCode
                connection.disconnect()
            } catch (_:Exception) { }
        }.start()
    }

    private suspend fun createThread(base:String,token:String):String=withContext(Dispatchers.IO) {
        val result=postJson(base,"/v1/threads",token,JSONObject())
        result.optJSONObject("thread")?.optString("id")?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("PC Bridge 未返回线程 ID。")
    }

    private suspend fun resumeThread(base:String,token:String,threadId:String)=withContext(Dispatchers.IO) {
        postJson(base,"/v1/threads/$threadId/resume",token,JSONObject())
    }

    private suspend fun readEvents(
        base:String,
        token:String,
        ready:CompletableDeferred<Unit>,
        completed:CompletableDeferred<String>,
        onDelta:suspend (String)->Unit,
        onApproval:suspend (PcBridgeApproval)->String
    )=withContext(Dispatchers.IO) {
        val connection=URL("$base/v1/events").openConnection() as HttpURLConnection
        eventConnection=connection
        try {
            connection.requestMethod="GET"
            connection.connectTimeout=10000
            connection.readTimeout=5*60*1000
            connection.setRequestProperty("Authorization","Bearer $token")
            connection.setRequestProperty("Accept","text/event-stream")
            val status=connection.responseCode
            if(status !in 200..299) throw IllegalStateException("PC Bridge 事件连接失败（HTTP $status）。")
            ready.complete(Unit)
            var eventName="message"
            val data=StringBuilder()
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while(true) {
                    currentCoroutineContext().ensureActive()
                    val line=reader.readLine() ?: break
                    if(line.startsWith("event:")) eventName=line.removePrefix("event:").trim()
                    else if(line.startsWith("data:")) {
                        if(data.isNotEmpty()) data.append('\n')
                        data.append(line.removePrefix("data:").trim())
                    } else if(line.isBlank() && data.isNotEmpty()) {
                        val payload=try { JSONObject(data.toString()) } catch (_:Exception) { JSONObject() }
                        when(eventName) {
                            "message.delta" -> {
                                val delta=payload.optString("delta")
                                if(delta.isNotEmpty()) withContext(Dispatchers.Main) { onDelta(delta) }
                            }
                            "approval.required" -> {
                                val id=payload.optString("requestId")
                                val method=payload.optString("method")
                                val params=payload.optJSONObject("params") ?: JSONObject()
                                val summary=buildString {
                                    append(params.optString("reason").ifBlank { "Codex 请求执行一项需要确认的操作。" })
                                    val command=params.optString("command")
                                    val cwd=params.optString("cwd")
                                    if(command.isNotBlank()) append("\n命令：").append(command)
                                    if(cwd.isNotBlank()) append("\n目录：").append(cwd)
                                    val grant=params.optString("grantRoot")
                                    if(grant.isNotBlank()) append("\n文件范围：").append(grant)
                                }
                                val decision=withContext(Dispatchers.Main) { onApproval(PcBridgeApproval(id,method,summary)) }
                                postJson(base,"/v1/approvals/$id",token,JSONObject().put("decision",decision))
                            }
                            "turn.completed" -> {
                                val turn=payload.optJSONObject("turn") ?: payload
                                val status=turn.optString("status")
                                if(status.isNotBlank() && status!="completed") {
                                    completed.completeExceptionally(IllegalStateException("Codex 任务结束状态：$status"))
                                } else {
                                    completed.complete("电脑端任务已完成。")
                                }
                                return@withContext
                            }
                        }
                        eventName="message"
                        data.setLength(0)
                    }
                }
            }
            if(!completed.isCompleted) completed.completeExceptionally(IllegalStateException("PC Bridge 事件流提前结束。"))
        } catch(e:Exception) {
            if(!ready.isCompleted) ready.completeExceptionally(e)
            if(!completed.isCompleted) completed.completeExceptionally(e)
        } finally {
            if(eventConnection===connection) eventConnection=null
            connection.disconnect()
        }
    }

    private fun postJson(base:String,path:String,token:String,body:JSONObject):JSONObject {
        val connection=URL(base+path).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.requestMethod="POST"
            connection.connectTimeout=12000
            connection.readTimeout=20000
            connection.doOutput=true
            connection.setRequestProperty("Authorization","Bearer $token")
            connection.setRequestProperty("Content-Type","application/json")
            val payload=body.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val status=connection.responseCode
            val response=(if(status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if(status !in 200..299) throw IllegalStateException("PC Bridge 请求失败（HTTP $status）：$response".take(500))
            return if(response.isBlank()) JSONObject() else JSONObject(response)
        } finally { connection.disconnect() }
    }
}
