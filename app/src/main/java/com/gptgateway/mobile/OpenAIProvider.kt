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
        require(normalized.startsWith("https://") || normalized.startsWith("http://")) {
            "Base URL 必须以 http:// 或 https:// 开头。"
        }
        require(config.apiKey.isNotBlank()) { "请填写上游 API Key。" }
        require(config.modelId.isNotBlank()) { "请填写模型 ID。" }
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

    suspend fun refreshModels(context: Context): List<ProviderModel> = withContext(Dispatchers.IO) {
        val config = active(context) ?: throw IllegalStateException("请先保存 Provider 配置。")
        val connection = URL("${normalizeBaseUrl(config.baseUrl)}/models").openConnection() as HttpURLConnection
        try {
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
