package com.gptgateway.mobile

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object GatewayState {
    @Volatile var running = false
    @Volatile var requests = 0
    @Volatile var apiKey = ""
    @Volatile var providerConfigured = false
    @Volatile var requireApiKey = true
    const val PORT = 8020
    const val MODEL = "gpt-gateway-demo"
}

/**
 * A loopback-only OpenAI-compatible gateway.
 *
 * Configured OpenAI-compatible providers are forwarded independently.
 * ChatGPT Plan credentials are never exposed through this generic endpoint.
 */
class GatewayHttpServer(private val context: Context) : NanoHTTPD("127.0.0.1", GatewayState.PORT) {
    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/health" && session.method == Method.GET)
            return json(Response.Status.OK, JSONObject().put("status", "ok").put("port", GatewayState.PORT))
        if (!session.uri.startsWith("/v1/")) return error(Response.Status.NOT_FOUND, "not_found", "Route not found")
        if (GatewayState.requireApiKey && (session.headers["authorization"] ?: "") != "Bearer ${GatewayState.apiKey}")
            return error(Response.Status.UNAUTHORIZED, "invalid_api_key", "Missing or invalid API key")
        if (session.uri == "/v1/models" && session.method == Method.GET) return models()
        if (session.uri == "/v1/chat/completions" && session.method == Method.POST) return chat(session)
        return error(Response.Status.NOT_FOUND, "not_found", "Unsupported endpoint")
    }

    private fun models(): Response {
        val config = ProviderStore.active(context)
        val ids = if (config == null) listOf(GatewayState.MODEL) else
            ProviderStore.cachedModels(context).ifEmpty { listOf(config.modelId) }
        val data = JSONArray()
        ids.forEach { id ->
            data.put(JSONObject().put("id", id).put("object", "model")
                .put("created", 0).put("owned_by", config?.name ?: "gpt-gateway-demo"))
        }
        return json(Response.Status.OK, JSONObject().put("object", "list").put("data", data))
    }

    private fun chat(session: IHTTPSession): Response {
        return try {
            val declaredLength = session.headers["content-length"]?.toLongOrNull()
            if (declaredLength != null && declaredLength > MAX_REQUEST_BYTES) {
                return error(Response.Status.PAYLOAD_TOO_LARGE, "request_too_large", "请求正文超过 1 MiB 限制。")
            }
            val body = HashMap<String, String>()
            session.parseBody(body)
            val rawBody = body["postData"] ?: "{}"
            if (rawBody.toByteArray(Charsets.UTF_8).size > MAX_REQUEST_BYTES) {
                return error(Response.Status.PAYLOAD_TOO_LARGE, "request_too_large", "请求正文超过 1 MiB 限制。")
            }
            val input = JSONObject(rawBody)
            val config = ProviderStore.active(context)
            if (config == null) {
                val model = input.optString("model", GatewayState.MODEL)
                if (model != GatewayState.MODEL) return error(Response.Status.BAD_REQUEST, "provider_not_configured", "请先在「模型」页面配置一个真实的 OpenAI Compatible Provider。")
                return demoChat(input, model)
            }
            val requestedModel = input.optString("model", config.modelId)
            val allowedModels = ProviderStore.cachedModels(context).toSet() + config.modelId
            if (requestedModel !in allowedModels) return error(Response.Status.BAD_REQUEST, "model_not_configured", "请求的模型不在上游真实模型目录中。请刷新模型列表。")
            forwardChat(input, config, requestedModel)
        } catch (e: Exception) {
            error(Response.Status.INTERNAL_ERROR, "gateway_error", safeMessage(e))
        }
    }

    private fun forwardChat(input: JSONObject, config: OpenAIProviderConfig, modelId: String): Response {
        val endpoint = config.baseUrl.trimEnd('/') + "/chat/completions"
        val connection = java.net.URL(endpoint).openConnection() as java.net.HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.requestMethod = "POST"
        connection.connectTimeout = 15000
        connection.readTimeout = 120000
        connection.doOutput = true
        connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", if (input.optBoolean("stream", false)) "text/event-stream" else "application/json")
        input.put("model", modelId)
        val payload = input.toString().toByteArray(Charsets.UTF_8)
        connection.setFixedLengthStreamingMode(payload.size)
        try {
            connection.outputStream.use { it.write(payload) }
            val status = connection.responseCode
            GatewayState.requests++
            val stream = input.optBoolean("stream", false) && status in 200..299
            val source = if (status in 200..299) connection.inputStream else connection.errorStream
            if (source == null) {
                connection.disconnect()
                return error(Response.Status.INTERNAL_ERROR, "upstream_empty", "Provider 返回了空响应。")
            }
            return if (stream) {
                val wrapped = object : java.io.FilterInputStream(source) {
                    override fun close() { try { super.close() } finally { connection.disconnect() } }
                }
                newChunkedResponse(Response.Status.OK, "text/event-stream; charset=utf-8", wrapped)
                    .also { it.addHeader("Cache-Control", "no-cache"); it.addHeader("X-Accel-Buffering", "no") }
            } else {
                try {
                    val responseBody = source.use { readBounded(it, MAX_RESPONSE_BYTES) }
                    val responseStatus = Response.Status.lookup(status) ?: Response.Status.INTERNAL_ERROR
                    newFixedLengthResponse(responseStatus, "application/json; charset=utf-8", responseBody)
                } finally {
                    connection.disconnect()
                }
            }
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }
    private fun demoChat(input: JSONObject, model: String): Response {
        val messages = input.optJSONArray("messages") ?: JSONArray()
        var prompt = "Hello"
        for (i in messages.length() - 1 downTo 0) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") == "user") {
                prompt = m.optString("content", "Hello")
                break
            }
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

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): String {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) throw IllegalStateException("Provider 响应超过 8 MiB 限制。")
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun safeMessage(e: Exception): String = (e.message ?: "Request failed").take(500)

    companion object {
        private const val MAX_REQUEST_BYTES = 1024 * 1024
        private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
    }

    private fun json(status: Response.IStatus, value: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", value.toString())

    private fun error(status: Response.IStatus, code: String, message: String): Response =
        json(status, JSONObject().put("error", JSONObject().put("message", message).put("type", "gateway_error").put("code", code)))
}
