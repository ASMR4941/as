package com.gptgateway.mobile

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class OpenAIProviderConfig(
    val name: String = "自定义 Provider",
    val baseUrl: String = "https://api.openai.com/v1",
    val apiKey: String = "",
    val modelId: String = ""
)

data class ProviderModel(val id: String)

object ProviderStore {
    private const val CONFIG = "openai_provider_config"

    fun load(context: Context): OpenAIProviderConfig {
        return try {
            val raw = SecretStore.getSecret(context, CONFIG) ?: return OpenAIProviderConfig()
            val json = JSONObject(raw)
            OpenAIProviderConfig(
                name = json.optString("name", "自定义 Provider"),
                baseUrl = json.optString("base_url", "https://api.openai.com/v1"),
                apiKey = json.optString("api_key"),
                modelId = json.optString("model_id")
            )
        } catch (_: Exception) { OpenAIProviderConfig() }
    }

    fun save(context: Context, config: OpenAIProviderConfig) {
        val normalized = normalizeBaseUrl(config.baseUrl)
        val uri = try { java.net.URI(normalized) } catch (_: Exception) {
            throw IllegalArgumentException("Base URL 格式不正确。")
        }
        val host = uri.host?.lowercase().orEmpty()
        val secure = uri.scheme.equals("https", true)
        val loopbackHttp = uri.scheme.equals("http", true) &&
            (host == "localhost" || host == "127.0.0.1" || host == "::1")
        require(host.isNotBlank()) { "Base URL 必须包含有效主机名。" }
        require(secure || loopbackHttp) {
            "为保护上游 API Key，请使用 HTTPS；仅允许 localhost / 127.0.0.1 使用 HTTP。"
        }
        require(uri.userInfo == null && uri.query == null && uri.fragment == null) {
            "Base URL 不应包含用户名、密码、查询参数或片段。"
        }
        require(config.apiKey.isNotBlank()) { "请填写上游 API Key。" }
        require(config.modelId.isNotBlank()) { "请填写模型 ID。" }
        val previous = load(context)
        if (!previous.baseUrl.trimEnd('/').equals(normalized, true) || previous.apiKey.trim() != config.apiKey.trim()) {
            SecretStore.removeSecret(context, "provider_model_cache")
        }
        val json = JSONObject()
            .put("name", config.name.trim().ifBlank { "自定义 Provider" })
            .put("base_url", normalized)
            .put("api_key", config.apiKey.trim())
            .put("model_id", config.modelId.trim())
        SecretStore.putSecret(context, CONFIG, json.toString())
        GatewayState.providerConfigured = true
    }

    fun clear(context: Context) {
        SecretStore.removeSecret(context, CONFIG)
        SecretStore.removeSecret(context, "provider_model_cache")
        GatewayState.providerConfigured = false
    }

    fun saveModels(context: Context, models: List<ProviderModel>) {
        val array = JSONArray()
        models.forEach { array.put(it.id) }
        SecretStore.putSecret(context, "provider_model_cache", array.toString())
    }

    fun cachedModels(context: Context): List<String> {
        return try {
            val raw = SecretStore.getSecret(context, "provider_model_cache") ?: return emptyList()
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { array.optString(it).takeIf { id -> id.isNotBlank() } }
        } catch (_: Exception) { emptyList() }
    }

    fun active(context: Context): OpenAIProviderConfig? {
        val config = load(context)
        return config.takeIf { it.apiKey.isNotBlank() && it.modelId.isNotBlank() }
    }

    suspend fun testChat(context: Context): String = withContext(Dispatchers.IO) {
        val config = active(context) ?: throw IllegalStateException("请先保存 Provider 配置。")
        val endpoint = URL("${normalizeBaseUrl(config.baseUrl)}/chat/completions")
        val connection = endpoint.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = 10000
            connection.readTimeout = 30000
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            val payload = JSONObject()
                .put("model", config.modelId)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "请只回复：连接成功。")))
                .put("stream", false)
                .toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val status = connection.responseCode
            val body = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw IllegalStateException("聊天接口测试失败（HTTP $status）：${safeError(body)}")
            val choices = JSONObject(body).optJSONArray("choices") ?: JSONArray()
            val content = choices.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
            if (content.isBlank()) throw IllegalStateException("Provider 已响应，但没有返回可读取的文本内容。")
            content.take(1200)
        } finally { connection.disconnect() }
    }
    suspend fun refreshModels(context: Context): List<ProviderModel> = withContext(Dispatchers.IO) {
        val config = active(context) ?: throw IllegalStateException("请先保存 Provider 配置。")
        val connection = URL("${normalizeBaseUrl(config.baseUrl)}/models").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            val body = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw IllegalStateException("Provider 连接失败（HTTP $status）：${safeError(body)}")
            val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
            (0 until data.length()).mapNotNull { i ->
                data.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }?.let(::ProviderModel)
            }.distinctBy { it.id }.sortedBy { it.id }.also { saveModels(context, it) }
        } finally { connection.disconnect() }
    }

    private fun normalizeBaseUrl(value: String): String = value.trim().trimEnd('/')

    private fun safeError(body: String): String = try {
        JSONObject(body).optJSONObject("error")?.optString("message")?.take(240)
            ?: body.take(240)
    } catch (_: Exception) { body.take(240) }
}
