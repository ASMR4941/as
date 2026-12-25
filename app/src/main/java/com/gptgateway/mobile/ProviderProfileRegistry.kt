package com.gptgateway.mobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Encrypted registry for multiple independent API-key Provider profiles.
 * SIWC credentials are intentionally not represented by this registry.
 */
data class SavedProviderProfile(
    val id: String,
    val config: OpenAIProviderConfig
)

object ProviderProfileRegistry {
    private const val PROFILES_SECRET = "provider_profiles_v1"
    private const val PREFS = "gateway_provider_selection"
    private const val ACTIVE_ID = "active_provider_id"

    fun profiles(context: Context): List<SavedProviderProfile> {
        val raw = try { SecretStore.getSecret(context, PROFILES_SECRET) } catch (_: Exception) { null }
        if (!raw.isNullOrBlank()) {
            return try {
                val array = JSONArray(raw)
                (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val config = item.optJSONObject("config") ?: return@mapNotNull null
                    SavedProviderProfile(id, config.toConfig())
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        // One-time, non-destructive migration from the 0.2.x single-provider record.
        val legacy = try {
            SecretStore.getSecret(context, "openai_provider_config")?.let { JSONObject(it) }
        } catch (_: Exception) { null }
        val migrated = legacy?.let {
            OpenAIProviderConfig(
                name = it.optString("name", "自定义 Provider"),
                baseUrl = it.optString("base_url", "https://api.openai.com/v1"),
                apiKey = it.optString("api_key"),
                modelId = it.optString("model_id")
            )
        }?.takeIf { it.apiKey.isNotBlank() }
        if (migrated != null) {
            val profile = SavedProviderProfile("legacy-default", migrated)
            persist(context, listOf(profile))
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(ACTIVE_ID, profile.id).apply()
            SecretStore.removeSecret(context, "openai_provider_config")
            SecretStore.removeSecret(context, "provider_model_cache")
            return listOf(profile)
        }
        return emptyList()
    }

    fun activeId(context: Context): String? {
        val list = profiles(context)
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(ACTIVE_ID, null)
        return list.firstOrNull { it.id == saved }?.id ?: list.firstOrNull()?.id
    }

    fun active(context: Context): SavedProviderProfile? {
        val list = profiles(context)
        val id = activeId(context)
        return list.firstOrNull { it.id == id }
    }

    fun select(context: Context, id: String) {
        require(profiles(context).any { it.id == id }) { "Provider 配置不存在。" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(ACTIVE_ID, id).apply()
    }

    fun add(context: Context, name: String = "新 Provider"): SavedProviderProfile {
        val list = profiles(context)
        val profile = SavedProviderProfile(
            id = UUID.randomUUID().toString(),
            config = OpenAIProviderConfig(name = name)
        )
        persist(context, list + profile)
        select(context, profile.id)
        return profile
    }

    fun saveActive(context: Context, config: OpenAIProviderConfig) {
        val list = profiles(context).toMutableList()
        val id = activeId(context) ?: UUID.randomUUID().toString()
        val profile = SavedProviderProfile(id, config)
        val index = list.indexOfFirst { it.id == id }
        if (index >= 0) list[index] = profile else list.add(profile)
        persist(context, list)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(ACTIVE_ID, id).apply()
    }

    fun removeActive(context: Context) {
        val id = activeId(context) ?: return
        val remaining = profiles(context).filterNot { it.id == id }
        persist(context, remaining)
        val next = remaining.firstOrNull()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(ACTIVE_ID, next?.id).apply()
        SecretStore.removeSecret(context, cacheKey(id))
    }

    fun saveModels(context: Context, models: List<ProviderModel>) {
        val id = activeId(context) ?: return
        val array = JSONArray()
        models.forEach { array.put(it.id) }
        SecretStore.putSecret(context, cacheKey(id), array.toString())
    }

    fun cachedModels(context: Context): List<String> {
        val id = activeId(context) ?: return emptyList()
        return try {
            val raw = SecretStore.getSecret(context, cacheKey(id)) ?: return emptyList()
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
        } catch (_: Exception) { emptyList() }
    }

    private fun cacheKey(id: String) = "provider_model_cache_$id"

    private fun persist(context: Context, profiles: List<SavedProviderProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            val config = profile.config
            array.put(JSONObject()
                .put("id", profile.id)
                .put("config", JSONObject()
                    .put("name", config.name)
                    .put("base_url", config.baseUrl)
                    .put("api_key", config.apiKey)
                    .put("model_id", config.modelId)))
        }
        SecretStore.putSecret(context, PROFILES_SECRET, array.toString())
    }

    private fun JSONObject.toConfig() = OpenAIProviderConfig(
        name = optString("name", "自定义 Provider"),
        baseUrl = optString("base_url", "https://api.openai.com/v1"),
        apiKey = optString("api_key"),
        modelId = optString("model_id")
    )
}
