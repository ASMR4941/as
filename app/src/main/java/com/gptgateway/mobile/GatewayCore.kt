package com.gptgateway.mobile

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object GatewayState {
    @Volatile var running = false
    @Volatile var requests = 0
    @Volatile var apiKey = ""
    const val PORT = 8020
    const val MODEL = "gpt-gateway-demo"
}

class GatewayHttpServer(private val context: Context) : NanoHTTPD("127.0.0.1", GatewayState.PORT) {
    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/health" && session.method == Method.GET)
            return json(Response.Status.OK, JSONObject().put("status", "ok").put("port", GatewayState.PORT))
        if (!session.uri.startsWith("/v1/")) return error(Response.Status.NOT_FOUND, "not_found", "Route not found")
        if ((session.headers["authorization"] ?: "") != "Bearer ${GatewayState.apiKey}")
            return error(Response.Status.UNAUTHORIZED, "invalid_api_key", "Missing or invalid API key")
        if (session.uri == "/v1/models" && session.method == Method.GET) return models()
        if (session.uri == "/v1/chat/completions" && session.method == Method.POST) return chat(session)
        return error(Response.Status.NOT_FOUND, "not_found", "Unsupported endpoint")
    }

    private fun models(): Response {
        return try {
            val account = ChatGptSessionProvider.status(context)
            if (account?.canUsePlan == true) {
                val models = ChatGptSessionProvider.listModelsBlocking(context)
                val data = JSONArray()
                models.forEach { item ->
                    data.put(JSONObject().put("id", item.slug).put("object", "model")
                        .put("created", 0).put("owned_by", "chatgpt"))
                }
                json(Response.Status.OK, JSONObject().put("object", "list").put("data", data))
            } else {
                val model = JSONObject().put("id", GatewayState.MODEL).put("object", "model")
                    .put("created", 0).put("owned_by", "gpt-gateway-demo")
                json(Response.Status.OK, JSONObject().put("object", "list").put("data", JSONArray().put(model)))
            }
        } catch (e: Exception) {
            error(Response.Status.INTERNAL_ERROR, "model_list_failed", safeMessage(e))
        }
    }

    private fun chat(session: IHTTPSession): Response {
        return try {
            val body = HashMap<String, String>()
            session.parseBody(body)
            val input = JSONObject(body["postData"] ?: "{}")
            val model = input.optString("model", GatewayState.MODEL)
            if (model == GatewayState.MODEL) return demoChat(input, model)
            val account = ChatGptSessionProvider.status(context)
                ?: return error(Response.Status.UNAUTHORIZED, "chatgpt_not_connected", "Connect a ChatGPT account first.")
            if (!account.canUsePlan)
                return error(Response.Status.FORBIDDEN, "plan_usage_not_authorized", "ChatGPT Plan usage permission was not granted.")
            val allowed = ChatGptSessionProvider.listModelsBlocking(context).any { it.slug == model }
            if (!allowed) return error(Response.Status.BAD_REQUEST, "model_not_found", "Model is not available to the connected account.")
            GatewayState.requests++
            val responsesInput = messagesToResponsesInput(input.optJSONArray("messages") ?: JSONArray())
            if (input.optBoolean("stream", false)) streamChatCompletion(model, responsesInput)
            else completeChatCompletion(model, responsesInput)
        } catch (e: Exception) {
            error(Response.Status.INTERNAL_ERROR, "upstream_error", safeMessage(e))
        }
    }

    private fun messagesToResponsesInput(messages: JSONArray): JSONArray {
        val result = JSONArray()
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            val role = message.optString("role")
            if (role !in setOf("system", "developer", "user", "assistant")) continue
            val content = message.opt("content") ?: continue
            result.put(JSONObject().put("role", role).put("content", content))
        }
        if (result.length() == 0) throw IllegalArgumentException("No supported messages were provided.")
        return result
    }

    private fun upstream(model: String, input: JSONArray): HttpURLConnection {
        val token = ChatGptSessionProvider.accessTokenForRequest(context)
        val connection = URL("https://api.openai.com/v1/responses").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 20000
        connection.readTimeout = 120000
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "text/event-stream")
        val request = JSONObject().put("model", model).put("input", input).put("store", false).put("stream", true)
        connection.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        if (status !in 200..299) {
            val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            connection.disconnect()
            throw IllegalStateException("Responses API HTTP $status: ${detail.take(500)}")
        }
        return connection
    }

    private fun streamChatCompletion(model: String, input: JSONArray): Response {
        val connection = upstream(model, input)
        val pipeIn = PipedInputStream(64 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        val id = "chatcmpl-${UUID.randomUUID()}"
        val created = System.currentTimeMillis() / 1000
        Thread {
            var completed = false
            try {
                BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val value = line ?: continue
                        if (!value.startsWith("data:")) continue
                        val data = value.removePrefix("data:").trim()
                        if (data.isBlank() || data == "[DONE]") continue
                        val event = JSONObject(data)
                        when (event.optString("type")) {
                            "response.output_text.delta" -> {
                                val delta = event.optString("delta")
                                if (delta.isNotEmpty()) writeSse(pipeOut, chatChunk(id, created, model,
                                    JSONObject().put("content", delta), JSONObject.NULL))
                            }
                            "response.completed" -> {
                                completed = true
                                writeSse(pipeOut, chatChunk(id, created, model, JSONObject(), "stop"))
                                pipeOut.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                                pipeOut.flush()
                                break
                            }
                            "response.failed", "response.incomplete", "error" -> {
                                val detail = event.optJSONObject("response")?.optJSONObject("error")?.optString("message")
                                    ?: event.optJSONObject("error")?.optString("message")
                                    ?: "Upstream response did not complete."
                                val err = JSONObject().put("error", JSONObject().put("message", detail).put("type", "upstream_error"))
                                writeSse(pipeOut, err)
                                pipeOut.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                                pipeOut.flush()
                                break
                            }
                        }
                    }
                }
                if (!completed) {
                    val err = JSONObject().put("error", JSONObject().put("message", "Upstream stream ended before response.completed."))
                    writeSse(pipeOut, err)
                    pipeOut.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                }
            } catch (e: Exception) {
                try {
                    writeSse(pipeOut, JSONObject().put("error", JSONObject().put("message", safeMessage(e))))
                    pipeOut.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                } catch (_: Exception) { }
            } finally {
                try { pipeOut.close() } catch (_: Exception) { }
                connection.disconnect()
            }
        }.start()
        return newChunkedResponse(Response.Status.OK, "text/event-stream; charset=utf-8", pipeIn)
    }

    private fun completeChatCompletion(model: String, input: JSONArray): Response {
        val connection = upstream(model, input)
        val id = "chatcmpl-${UUID.randomUUID()}"
        val created = System.currentTimeMillis() / 1000
        val output = StringBuilder()
        var completed = false
        try {
            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val value = line ?: continue
                    if (!value.startsWith("data:")) continue
                    val data = value.removePrefix("data:").trim()
                    if (data.isBlank() || data == "[DONE]") continue
                    val event = JSONObject(data)
                    when (event.optString("type")) {
                        "response.output_text.delta" -> output.append(event.optString("delta"))
                        "response.completed" -> completed = true
                        "response.failed", "response.incomplete", "error" ->
                            throw IllegalStateException(event.optJSONObject("response")?.optJSONObject("error")?.optString("message")
                                ?: "Upstream response did not complete.")
                    }
                }
            }
        } finally { connection.disconnect() }
        if (!completed) throw IllegalStateException("Upstream stream ended before response.completed.")
        val result = JSONObject().put("id", id).put("object", "chat.completion")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().put("index", 0)
                .put("message", JSONObject().put("role", "assistant").put("content", output.toString()))
                .put("finish_reason", "stop")))
        return json(Response.Status.OK, result)
    }

    private fun demoChat(input: JSONObject, model: String): Response {
        val messages = input.optJSONArray("messages") ?: JSONArray()
        var prompt = "Hello"
        for (i in messages.length() - 1 downTo 0) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") == "user") { prompt = m.optString("content", "Hello"); break }
        }
        GatewayState.requests++
        val answer = "[GPT Gateway demo] Received: $prompt"
        val id = "chatcmpl-${UUID.randomUUID()}"
        val created = System.currentTimeMillis() / 1000
        if (input.optBoolean("stream", false)) {
            val chunk = chatChunk(id, created, model, JSONObject().put("content", answer), JSONObject.NULL)
            val end = chatChunk(id, created, model, JSONObject(), "stop")
            val sse = "data: $chunk\n\ndata: $end\n\ndata: [DONE]\n\n"
            return newFixedLengthResponse(Response.Status.OK, "text/event-stream; charset=utf-8", sse)
        }
        val result = JSONObject().put("id", id).put("object", "chat.completion")
            .put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().put("index", 0)
                .put("message", JSONObject().put("role", "assistant").put("content", answer))
                .put("finish_reason", "stop")))
        return json(Response.Status.OK, result)
    }

    private fun chatChunk(id: String, created: Long, model: String, delta: JSONObject, finish: Any): JSONObject =
        JSONObject().put("id", id).put("object", "chat.completion.chunk").put("created", created)
            .put("model", model).put("choices", JSONArray().put(JSONObject().put("index", 0)
                .put("delta", delta).put("finish_reason", finish)))

    private fun writeSse(output: PipedOutputStream, value: JSONObject) {
        output.write(("data: ${value}\n\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun safeMessage(e: Exception): String = (e.message ?: "Request failed").take(500)

    private fun json(status: Response.IStatus, value: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", value.toString())

    private fun error(status: Response.IStatus, code: String, message: String): Response =
        json(status, JSONObject().put("error", JSONObject().put("message", message).put("type", "gateway_error").put("code", code)))
}
