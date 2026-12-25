package com.gptgateway.mobile

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Adapts the app's separately authorized ChatGPT Plan Responses session
 * to the OpenAI Chat Completions wire format used by local clients.
 *
 * This is an account-backed compatibility adapter, not a public OpenAI API key.
 */
object ChatGptGatewayAdapter {
    private const val RESPONSES_URL = "https://api.openai.com/v1/responses"

    fun handle(context: Context, request: JSONObject): NanoHTTPD.Response {
        val account = ChatGptSessionProvider.status(context)
            ?: return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "chatgpt_account_not_connected",
                "尚未连接 ChatGPT 账号。请先在「连接」页面授权。")
        if (!account.canUsePlan) {
            return error(NanoHTTPD.Response.Status.FORBIDDEN, "chatgpt_plan_scope_missing",
                "当前账号没有授予 ChatGPT Plan 使用权限，请重新检查授权范围。")
        }

        return try {
            val model = request.optString("model").ifBlank {
                GatewayBackend.selectedChatGptModel(context)
            }
            if (model.isBlank()) {
                return error(NanoHTTPD.Response.Status.BAD_REQUEST, "model_required",
                    "请在「模型」页面选择 ChatGPT 账号模型，或在请求中提供 model。")
            }
            val input = toResponsesInput(request.optJSONArray("messages")
                ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "messages_required",
                    "请求缺少 messages 数组。"))
            val upstreamRequest = JSONObject()
                .put("model", model)
                .put("input", input)
                .put("store", false)
                .put("stream", request.optBoolean("stream", false))
            if (request.has("max_tokens")) upstreamRequest.put("max_output_tokens", request.optInt("max_tokens"))
            else if (request.has("max_completion_tokens")) upstreamRequest.put("max_output_tokens", request.optInt("max_completion_tokens"))
            if (request.has("temperature")) upstreamRequest.put("temperature", request.get("temperature"))
            if (request.has("top_p")) upstreamRequest.put("top_p", request.get("top_p"))
            addFunctionTools(request, upstreamRequest)

            val token = ChatGptSessionProvider.accessTokenForRequest(context)
            if (request.optBoolean("stream", false)) stream(model, token, upstreamRequest)
            else complete(model, token, upstreamRequest)
        } catch (e: UnsupportedOperationException) {
            error(NanoHTTPD.Response.Status.BAD_REQUEST, "unsupported_chat_format",
                e.message ?: "当前请求包含暂不支持的 Chat Completions 能力。")
        } catch (e: IllegalArgumentException) {
            error(NanoHTTPD.Response.Status.BAD_REQUEST, "invalid_request",
                e.message ?: "请求参数无效。")
        } catch (e: Exception) {
            error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "chatgpt_gateway_error",
                (e.message ?: "ChatGPT 请求失败。").take(400))
        }
    }

    private fun toResponsesInput(messages: JSONArray): JSONArray {
        val result = JSONArray()
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index)
                ?: throw IllegalArgumentException("messages[$index] 格式无效。")
            val role = message.optString("role")
            val content = message.opt("content")
            val text = contentText(content)

            if (role == "tool") {
                val callId = message.optString("tool_call_id")
                if (callId.isBlank()) throw IllegalArgumentException("tool 消息缺少 tool_call_id。")
                result.put(JSONObject().put("type", "function_call_output")
                    .put("call_id", callId).put("output", text))
                continue
            }

            if (role == "assistant" && message.has("tool_calls")) {
                if (text.isNotBlank()) result.put(JSONObject().put("role", "assistant").put("content", text))
                val calls = message.optJSONArray("tool_calls") ?: JSONArray()
                for (callIndex in 0 until calls.length()) {
                    val call = calls.optJSONObject(callIndex) ?: continue
                    val function = call.optJSONObject("function") ?: JSONObject()
                    val callId = call.optString("id")
                    val name = function.optString("name")
                    if (callId.isBlank() || name.isBlank()) {
                        throw IllegalArgumentException("assistant tool_calls 缺少调用 ID 或函数名称。")
                    }
                    result.put(JSONObject()
                        .put("type", "function_call")
                        .put("call_id", callId)
                        .put("name", name)
                        .put("arguments", function.optString("arguments", "{}")))
                }
                continue
            }

            if (role !in setOf("system", "developer", "user", "assistant")) {
                throw UnsupportedOperationException("当前网关暂不支持 role=" + role + "。")
            }
            if (message.has("function_call")) {
                throw UnsupportedOperationException("旧版 function_call 格式暂不支持，请使用 tools/tool_calls 格式。")
            }
            if (content is JSONArray) {
                for (partIndex in 0 until content.length()) {
                    val part = content.optJSONObject(partIndex) ?: continue
                    val type = part.optString("type")
                    if (type !in setOf("text", "input_text", "output_text")) {
                        throw UnsupportedOperationException("当前版本暂不支持多模态消息内容：" + type)
                    }
                }
            }
            result.put(JSONObject().put("role", role).put("content", text))
        }
        if (result.length() == 0) throw IllegalArgumentException("messages 不能为空。")
        return result
    }

    private fun contentText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> {
            val parts = mutableListOf<String>()
            for (partIndex in 0 until content.length()) {
                val part = content.optJSONObject(partIndex) ?: continue
                parts += part.optString("text")
            }
            parts.joinToString("\n")
        }
        JSONObject.NULL, null -> ""
        else -> content.toString()
    }

    private fun addFunctionTools(request: JSONObject, target: JSONObject) {
        val tools = request.optJSONArray("tools")
        if (tools != null) {
            val converted = JSONArray()
            for (index in 0 until tools.length()) {
                val tool = tools.optJSONObject(index) ?: continue
                if (tool.optString("type") != "function") continue
                val function = tool.optJSONObject("function") ?: continue
                val name = function.optString("name")
                if (name.isBlank()) continue
                val item = JSONObject().put("type", "function").put("name", name)
                if (function.has("description")) item.put("description", function.optString("description"))
                item.put("parameters", function.optJSONObject("parameters") ?: JSONObject())
                if (function.has("strict")) item.put("strict", function.optBoolean("strict"))
                converted.put(item)
            }
            if (converted.length() > 0) target.put("tools", converted)
        }
        if (request.has("tool_choice")) {
            val choice = request.opt("tool_choice")
            if (choice is String) {
                target.put("tool_choice", choice)
            } else if (choice is JSONObject) {
                val function = choice.optJSONObject("function")
                val name = function?.optString("name").orEmpty()
                if (name.isNotBlank()) {
                    target.put("tool_choice", JSONObject().put("type", "function").put("name", name))
                } else {
                    target.put("tool_choice", "auto")
                }
            }
        }
        if (request.has("parallel_tool_calls")) {
            target.put("parallel_tool_calls", request.optBoolean("parallel_tool_calls"))
        }
    }

    private fun complete(model: String, token: String, body: JSONObject): NanoHTTPD.Response {
        val connection = openConnection(token, body)
        try {
            val status = connection.responseCode
            val responseBody = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val mapped = NanoHTTPD.Response.Status.lookup(status) ?: NanoHTTPD.Response.Status.INTERNAL_ERROR
                return NanoHTTPD.newFixedLengthResponse(mapped, "application/json; charset=utf-8",
                    normalizeUpstreamError(responseBody, status).toString())
            }
            val response = JSONObject(responseBody)
            val text = extractOutputText(response)
            val toolCalls = extractFunctionCalls(response)
            val message = JSONObject().put("role", "assistant")
                .put("content", if (text.isBlank()) JSONObject.NULL else text)
            if (toolCalls.length() > 0) message.put("tool_calls", toolCalls)
            val completion = JSONObject()
                .put("id", response.optString("id").ifBlank { "chatcmpl-" + UUID.randomUUID() })
                .put("object", "chat.completion")
                .put("created", System.currentTimeMillis() / 1000)
                .put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("message", message)
                    .put("finish_reason", if (toolCalls.length() > 0) "tool_calls" else "stop")))
            val usage = response.optJSONObject("usage")
            if (usage != null) {
                completion.put("usage", JSONObject()
                    .put("prompt_tokens", usage.optInt("input_tokens"))
                    .put("completion_tokens", usage.optInt("output_tokens"))
                    .put("total_tokens", usage.optInt("input_tokens") + usage.optInt("output_tokens")))
            }
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK,
                "application/json; charset=utf-8", completion.toString())
        } finally {
            connection.disconnect()
        }
    }

    private fun stream(model: String, token: String, body: JSONObject): NanoHTTPD.Response {
        val connection = openConnection(token, body)
        val status = connection.responseCode
        if (status !in 200..299) {
            val errorBody = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            connection.disconnect()
            val mapped = NanoHTTPD.Response.Status.lookup(status) ?: NanoHTTPD.Response.Status.INTERNAL_ERROR
            return NanoHTTPD.newFixedLengthResponse(mapped, "application/json; charset=utf-8",
                normalizeUpstreamError(errorBody, status).toString())
        }

        val pipeIn = PipedInputStream(64 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        val completionId = "chatcmpl-${UUID.randomUUID()}"
        Thread({
            try {
                val writer = pipeOut.bufferedWriter(Charsets.UTF_8)
                var completed = false
                val toolOutputIndexes = mutableMapOf<Int, Int>()
                var toolCount = 0
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isBlank() || data == "[DONE]") continue
                        val event = JSONObject(data)
                        when (event.optString("type")) {
                            "response.output_text.delta" -> {
                                val chunk = JSONObject()
                                    .put("id", completionId)
                                    .put("object", "chat.completion.chunk")
                                    .put("created", System.currentTimeMillis() / 1000)
                                    .put("model", model)
                                    .put("choices", JSONArray().put(JSONObject()
                                        .put("index", 0)
                                        .put("delta", JSONObject().put("content", event.optString("delta")))
                                        .put("finish_reason", JSONObject.NULL)))
                                writer.write("data: ${chunk}\n\n")
                                writer.flush()
                            }
                            "response.output_item.added" -> {
                                val item = event.optJSONObject("item") ?: continue
                                if (item.optString("type") == "function_call") {
                                    val outputIndex = event.optInt("output_index", toolCount)
                                    val toolIndex = toolCount++
                                    toolOutputIndexes[outputIndex] = toolIndex
                                    val delta = JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                                        .put("index", toolIndex)
                                        .put("id", item.optString("call_id"))
                                        .put("type", "function")
                                        .put("function", JSONObject()
                                            .put("name", item.optString("name"))
                                            .put("arguments", ""))))
                                    val chunk = JSONObject()
                                        .put("id", completionId)
                                        .put("object", "chat.completion.chunk")
                                        .put("created", System.currentTimeMillis() / 1000)
                                        .put("model", model)
                                        .put("choices", JSONArray().put(JSONObject()
                                            .put("index", 0).put("delta", delta).put("finish_reason", JSONObject.NULL)))
                                    writer.write("data: " + chunk + "\n\n")
                                    writer.flush()
                                }
                            }
                            "response.function_call_arguments.delta" -> {
                                val outputIndex = event.optInt("output_index", -1)
                                val toolIndex = toolOutputIndexes[outputIndex]
                                if (toolIndex != null) {
                                    val delta = JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                                        .put("index", toolIndex)
                                        .put("function", JSONObject().put("arguments", event.optString("delta")))))
                                    val chunk = JSONObject()
                                        .put("id", completionId)
                                        .put("object", "chat.completion.chunk")
                                        .put("created", System.currentTimeMillis() / 1000)
                                        .put("model", model)
                                        .put("choices", JSONArray().put(JSONObject()
                                            .put("index", 0).put("delta", delta).put("finish_reason", JSONObject.NULL)))
                                    writer.write("data: " + chunk + "\n\n")
                                    writer.flush()
                                }
                            }
                            "response.completed" -> {
                                val chunk = JSONObject()
                                    .put("id", completionId)
                                    .put("object", "chat.completion.chunk")
                                    .put("created", System.currentTimeMillis() / 1000)
                                    .put("model", model)
                                    .put("choices", JSONArray().put(JSONObject()
                                        .put("index", 0)
                                        .put("delta", JSONObject())
                                        .put("finish_reason", if (toolCount > 0) "tool_calls" else "stop")))
                                writer.write("data: ${chunk}\n\n")
                                writer.write("data: [DONE]\n\n")
                                writer.flush()
                                completed = true
                                break
                            }
                            "response.failed", "response.incomplete", "error" -> {
                                val detail = event.optJSONObject("response")?.optJSONObject("error")
                                    ?: event.optJSONObject("error")
                                val error = JSONObject().put("error", JSONObject()
                                    .put("message", detail?.optString("message") ?: "ChatGPT 响应未能完成。")
                                    .put("type", "chatgpt_gateway_error")
                                    .put("code", detail?.optString("code") ?: "upstream_error"))
                                writer.write("data: ${error}\n\n")
                                writer.write("data: [DONE]\n\n")
                                writer.flush()
                                completed = true
                                break
                            }
                        }
                    }
                }
                if (!completed) {
                    val error = JSONObject().put("error", JSONObject()
                        .put("message", "上游响应流意外结束，未收到 response.completed。")
                        .put("type", "chatgpt_gateway_error")
                        .put("code", "upstream_stream_incomplete"))
                    writer.write("data: ${error}\n\n")
                    writer.write("data: [DONE]\n\n")
                    writer.flush()
                }
            } catch (_: Exception) {
                // The local client may have disconnected; close the upstream stream below.
            } finally {
                try { connection.disconnect() } catch (_: Exception) {}
                try { pipeOut.close() } catch (_: Exception) {}
            }
        }, "chatgpt-gateway-stream").apply { isDaemon = true; start() }

        return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK,
            "text/event-stream; charset=utf-8", pipeIn).also {
            it.addHeader("Cache-Control", "no-cache")
            it.addHeader("X-Accel-Buffering", "no")
        }
    }

    private fun openConnection(token: String, body: JSONObject): HttpURLConnection {
        val connection = URL(RESPONSES_URL).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.requestMethod = "POST"
        connection.connectTimeout = 20000
        connection.readTimeout = 120000
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", if (body.optBoolean("stream", false)) "text/event-stream" else "application/json")
        val payload = body.toString().toByteArray(Charsets.UTF_8)
        connection.setFixedLengthStreamingMode(payload.size)
        connection.outputStream.use { it.write(payload) }
        return connection
    }

    private fun extractFunctionCalls(response: JSONObject): JSONArray {
        val calls = JSONArray()
        val output = response.optJSONArray("output") ?: return calls
        for (index in 0 until output.length()) {
            val item = output.optJSONObject(index) ?: continue
            if (item.optString("type") != "function_call") continue
            val callId = item.optString("call_id")
            val name = item.optString("name")
            if (callId.isBlank() || name.isBlank()) continue
            calls.put(JSONObject()
                .put("id", callId)
                .put("type", "function")
                .put("function", JSONObject()
                    .put("name", name)
                    .put("arguments", item.optString("arguments", "{}"))))
        }
        return calls
    }

    private fun extractOutputText(response: JSONObject): String {
        response.optString("output_text").takeIf { it.isNotBlank() }?.let { return it }
        val output = response.optJSONArray("output") ?: JSONArray()
        val parts = mutableListOf<String>()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            val content = item.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                if (part.optString("type") == "output_text") {
                    val value = part.optString("text")
                    if (value.isNotBlank()) parts += value
                }
            }
        }
        return parts.joinToString("")
    }

    private fun normalizeUpstreamError(body: String, status: Int): JSONObject {
        val parsed = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
        val source = parsed.optJSONObject("error")
        val message = source?.optString("message")?.takeIf { it.isNotBlank() }
            ?: parsed.optString("detail").takeIf { it.isNotBlank() }
            ?: body.take(400).ifBlank { "ChatGPT 上游请求失败（HTTP $status）。" }
        return JSONObject().put("error", JSONObject()
            .put("message", message)
            .put("type", "chatgpt_gateway_error")
            .put("code", source?.optString("code") ?: "upstream_error"))
    }

    private fun error(status: NanoHTTPD.Response.IStatus, code: String, message: String) =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8",
            JSONObject().put("error", JSONObject()
                .put("message", message).put("type", "chatgpt_gateway_error").put("code", code)).toString())
}
