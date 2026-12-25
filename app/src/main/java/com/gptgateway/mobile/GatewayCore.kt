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

object GatewayBackend {
    const val PROVIDER = "provider"
    const val CHATGPT = "chatgpt"
    private const val PREFS = "gateway_settings"
    private const val BACKEND_KEY = "gateway_backend"
    private const val CHATGPT_MODEL_KEY = "gateway_chatgpt_model"

    fun active(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(BACKEND_KEY, PROVIDER) ?: PROVIDER

    fun select(context: Context, backend: String) {
        require(backend == PROVIDER || backend == CHATGPT)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(BACKEND_KEY, backend).apply()
    }

    fun selectedChatGptModel(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(CHATGPT_MODEL_KEY, "").orEmpty()

    fun selectChatGptModel(context: Context, model: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(CHATGPT_MODEL_KEY, model).apply()
    }
}

/**
 * A loopback-only OpenAI-compatible gateway.
 *
 * Configured OpenAI-compatible providers are forwarded independently.
 * ChatGPT Plan credentials are never exposed through this generic endpoint.
 */
class GatewayHttpServer(private val context: Context) : NanoHTTPD("127.0.0.1", GatewayState.PORT) {
    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/health" && session.method == Method.GET) {
            val provider = ProviderStore.active(context)
            return json(Response.Status.OK, JSONObject()
                .put("status", "ok")
                .put("service", "gpt-gateway")
                .put("port", GatewayState.PORT)
                .put("provider_configured", provider != null)
                .put("chatgpt_account_configured", ChatGptSessionProvider.status(context)?.canUsePlan == true)
                .put("backend", GatewayBackend.active(context))
                .put("model", if (GatewayBackend.active(context) == GatewayBackend.CHATGPT)
                    GatewayBackend.selectedChatGptModel(context).let { if (it.isBlank()) JSONObject.NULL else it }
                    else provider?.modelId ?: JSONObject.NULL)
                .put("api_key_required", GatewayState.requireApiKey))
        }
        if (!session.uri.startsWith("/v1/")) return error(Response.Status.NOT_FOUND, "not_found", "Route not found")
        if (GatewayState.requireApiKey && (session.headers["authorization"] ?: "") != "Bearer ${GatewayState.apiKey}")
            return error(Response.Status.UNAUTHORIZED, "invalid_api_key", "Missing or invalid API key")
        if (session.uri == "/v1/models" && session.method == Method.GET) return models()
        if (session.uri == "/v1/chat/completions" && session.method == Method.POST) return chat(session)
        return error(Response.Status.NOT_FOUND, "not_found", "Unsupported endpoint")
    }

    private fun models(): Response {
        if (GatewayBackend.active(context) == GatewayBackend.CHATGPT) {
            val account = ChatGptSessionProvider.status(context)
                ?: return error(Response.Status.SERVICE_UNAVAILABLE, "chatgpt_account_not_connected",
                    "尚未连接 ChatGPT 账号。")
            if (!account.canUsePlan) return error(Response.Status.FORBIDDEN, "chatgpt_plan_scope_missing",
                "当前账号没有授予 ChatGPT Plan 使用权限。")
            return try {
                val data = JSONArray()
                ChatGptSessionProvider.listModelsBlocking(context).forEach { model ->
                    data.put(JSONObject().put("id", model.slug).put("object", "model")
                        .put("created", 0).put("owned_by", "chatgpt-account"))
                }
                json(Response.Status.OK, JSONObject().put("object", "list").put("data", data))
            } catch (e: Exception) {
                error(Response.Status.INTERNAL_ERROR, "chatgpt_models_unavailable",
                    (e.message ?: "ChatGPT 模型目录暂不可用。").take(300))
            }
        }
        val config = ProviderStore.active(context)
            ?: return error(Response.Status.SERVICE_UNAVAILABLE, "provider_not_configured",
                "尚未配置真实的 API Provider。请先在 GPT Gateway 的「模型」页面配置上游服务商。")
        val ids = ProviderStore.cachedModels(context).ifEmpty { listOf(config.modelId) }
        val data = JSONArray()
        ids.forEach { id ->
            data.put(JSONObject().put("id", id).put("object", "model")
                .put("created", 0).put("owned_by", config.name))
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
            if (GatewayBackend.active(context) == GatewayBackend.CHATGPT) {
                GatewayState.requests++
                return ChatGptGatewayAdapter.handle(context, input)
            }
            val config = ProviderStore.active(context)
                ?: return error(Response.Status.SERVICE_UNAVAILABLE, "provider_not_configured",
                    "尚未配置真实的 API Provider。当前网关不会返回模拟回复，请先在「模型」页面配置上游服务商。")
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
