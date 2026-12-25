package com.gptgateway.mobile

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import fi.iki.elonen.NanoHTTPD
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.RSAPublicKeySpec
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

data class ChatGptAccount(
    val email: String,
    val subject: String,
    val clientId: String,
    val scopes: Set<String>,
    val connected: Boolean
) {
    val canUsePlan: Boolean get() = "chatgpt.tokens.use.direct" in scopes
}

data class ChatGptModel(val slug: String, val displayName: String)

object ChatGptSessionProvider {
    private const val PREFS = "chatgpt_session"
    private const val CREDENTIALS = "credentials"
    private const val HOST_ID = "host_id"
    private const val ISSUED_CLIENT_ID = "issued_client_id"
    private const val ISSUER = "https://auth.openai.com"
    private const val RESOURCE = "https://api.openai.com/v1"
    private const val AUTHORIZE = "$ISSUER/api/accounts/authorize"
    private const val TOKEN = "$ISSUER/api/accounts/oauth/token"
    private const val REQUIRED_SCOPE = "chatgpt.tokens.use.direct"

    @Volatile private var lastError: String? = null
    @Volatile private var callbackServer: NanoHTTPD? = null
    @Volatile private var jwksCache: JSONObject? = null
    @Volatile private var jwksFetchedAt: Long = 0

    fun status(context: Context): ChatGptAccount? {
        return try {
            val raw = SecretStore.getSecret(context, CREDENTIALS) ?: return null
            val json = JSONObject(raw)
            ChatGptAccount(
                email = json.optString("email"),
                subject = json.optString("subject"),
                clientId = json.optString("client_id"),
                scopes = json.optString("scope").split(" ").filter { it.isNotBlank() }.toSet(),
                connected = json.optString("access_token").isNotBlank()
            )
        } catch (_: Exception) { null }
    }

    fun error(): String? = lastError

    fun beginSignIn(activity: Activity) {
        if (callbackServer != null) {
            lastError = "已有登录流程正在等待浏览器返回。"
            return
        }
        lastError = null
        val state = randomUrlSafe(32)
        val nonce = randomUrlSafe(32)
        val verifier = randomUrlSafe(64)
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        )
        val existing = status(activity)
        val savedClientId = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(ISSUED_CLIENT_ID, null)
        val clientId = existing?.clientId ?: savedClientId ?: "dynamic_agent_client"
        val hostId = hostId(activity)
        var callbackRedirectUri: String? = null
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri != "/auth/callback") return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
                val params = session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
                val returnedState = params["state"]
                if (returnedState != state) {
                    lastError = "授权回调校验失败，请重新尝试。"
                    callbackServer = null
                    stop()
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "State validation failed. Return to GPT Gateway.")
                }
                val oauthError = params["error"]
                val code = params["code"]
                val issuedClientId = params["client_id"] ?: if (clientId != "dynamic_agent_client") clientId else null
                callbackServer = null
                stop()
                if (oauthError != null || code.isNullOrBlank() || issuedClientId.isNullOrBlank()) {
                    lastError = when {
                        oauthError == "access_denied" -> "你没有授予 ChatGPT Plan 使用权限。可以重新授权或选择其他 Provider。"
                        oauthError != null -> "OpenAI 授权未完成：$oauthError"
                        else -> "授权回调缺少必要参数，未保存账号。"
                    }
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain; charset=utf-8", "Authorization was not completed. Return to GPT Gateway.")
                }
                if (clientId != "dynamic_agent_client" && issuedClientId != clientId) {
                    lastError = "授权返回的客户端 ID 与原账号不一致，已拒绝保存。"
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain; charset=utf-8", "Client mismatch. Return to GPT Gateway.")
                }
                // Persist registration before exchanging the one-time code.
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(ISSUED_CLIENT_ID, issuedClientId).apply()
                Thread {
                    try {
                        exchangeAndSave(activity.applicationContext, code, issuedClientId, verifier, nonce, requireNotNull(callbackRedirectUri))
                    } catch (e: Exception) {
                        lastError = e.message?.take(240) ?: "ChatGPT 授权失败。"
                    }
                }.start()
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8",
                    "<html><meta name='viewport' content='width=device-width'><body style='font-family:sans-serif;padding:24px'><h2>授权信息已收到</h2><p>请返回 GPT Gateway。应用正在安全验证账号。</p></body></html>")
            }
        }
        try {
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            val redirectUri = "http://127.0.0.1:${server.listeningPort}/auth/callback"
            // Store exact callback URI with this server instance for the token exchange.
            callbackRedirectUri = redirectUri
            callbackServer = server
            val builder = Uri.parse(AUTHORIZE).buildUpon()
                .appendQueryParameter("client_id", clientId)
                .appendQueryParameter("ext_agent_host_id", hostId)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("scope", "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct")
                .appendQueryParameter("resource", RESOURCE)
                .appendQueryParameter("state", state)
                .appendQueryParameter("nonce", nonce)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("code_challenge", challenge)
            if (clientId == "dynamic_agent_client") builder.appendQueryParameter("agent_name_hint", "GPT Gateway")
            else {
                val old = credentialJson(activity)
                if (existing?.canUsePlan == false) builder.appendQueryParameter("prompt", "consent")
                if (old?.optString("id_token").isNullOrBlank().not()) {
                    builder.appendQueryParameter("id_token_hint", old!!.optString("id_token"))
                    builder.appendQueryParameter("login_hint", old.optString("email"))
                }
            }
            activity.startActivity(Intent(Intent.ACTION_VIEW, builder.build()))
        } catch (e: Exception) {
            callbackServer?.stop()
            callbackServer = null
            lastError = "无法启动系统浏览器授权：${e.message ?: "未知错误"}"
        }
    }


    private fun exchangeAndSave(context: Context, code: String, clientId: String, verifier: String, nonce: String, redirectUri: String) {
        val form = linkedMapOf(
            "grant_type" to "authorization_code",
            "client_id" to clientId,
            "code" to code,
            "code_verifier" to verifier,
            "redirect_uri" to redirectUri,
            "resource" to RESOURCE
        )
        val response = postForm(TOKEN, form)
        if (response.first !in 200..299) throw IllegalStateException("Token 交换失败（HTTP ${response.first}）。")
        val tokens = JSONObject(response.second)
        val idToken = tokens.optString("id_token")
        val accessToken = tokens.optString("access_token")
        if (idToken.isBlank() || accessToken.isBlank()) throw IllegalStateException("授权结果缺少 ID Token 或 Access Token。")
        val scopes = tokens.optString("scope").split(" ").filter { it.isNotBlank() }.toSet()
        val claims = verifyIdToken(idToken, clientId, nonce)
        val previous = credentialJson(context)
        if (previous != null && previous.optString("client_id") == clientId &&
            previous.optString("subject").isNotBlank() && previous.optString("subject") != claims.subject) {
            throw IllegalStateException("登录账号与已保存账号不一致，已拒绝覆盖原凭证。")
        }
        val record = JSONObject()
            .put("email", claims.email)
            .put("subject", claims.subject)
            .put("client_id", clientId)
            .put("id_token", idToken)
            .put("access_token", accessToken)
            .put("refresh_token", tokens.optString("refresh_token"))
            .put("token_type", tokens.optString("token_type", "Bearer"))
            .put("scope", scopes.joinToString(" "))
            .put("expires_at", System.currentTimeMillis() / 1000 + tokens.optLong("expires_in", 3600))
        SecretStore.putSecret(context, CREDENTIALS, record.toString())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(ISSUED_CLIENT_ID, clientId).apply()
        if (REQUIRED_SCOPE !in scopes) {
            lastError = "账号身份已验证，但没有授予 ChatGPT Plan 使用权限。请重新授权并允许该权限。"
        } else {
            lastError = null
        }
    }

    private data class VerifiedClaims(val subject: String, val email: String)

    private fun verifyIdToken(token: String, clientId: String, nonce: String): VerifiedClaims {
        val decoded = JWT.decode(token)
        val kid = decoded.keyId ?: throw IllegalStateException("ID Token 缺少签名密钥标识。")
        val jwks = loadJwks()
        val keys = jwks.optJSONArray("keys") ?: throw IllegalStateException("OpenAI JWKS 格式无效。")
        val key = (0 until keys.length()).mapNotNull { keys.optJSONObject(it) }.firstOrNull { it.optString("kid") == kid }
            ?: throw IllegalStateException("找不到用于验证 ID Token 的签名密钥。")
        if (key.optString("kty") != "RSA") throw IllegalStateException("不支持的 ID Token 签名密钥类型。")
        val modulus = BigInteger(1, Base64.getUrlDecoder().decode(key.getString("n")))
        val exponent = BigInteger(1, Base64.getUrlDecoder().decode(key.getString("e")))
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent)) as java.security.interfaces.RSAPublicKey
        val verifier = JWT.require(Algorithm.RSA256(publicKey, null))
            .withIssuer(ISSUER)
            .withAudience(clientId)
            .withClaim("nonce", nonce)
            .acceptLeeway(60)
            .build()
        val claims = verifier.verify(token)
        val subject = claims.subject ?: throw IllegalStateException("ID Token 缺少账号标识。")
        return VerifiedClaims(subject, claims.getClaim("email").asString().orEmpty())
    }

    private fun loadJwks(): JSONObject {
        val now = System.currentTimeMillis()
        val cached = jwksCache
        if (cached != null && now - jwksFetchedAt < 10 * 60 * 1000L) return cached
        val connection = URL("$ISSUER/.well-known/jwks.json").openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 15000
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        connection.disconnect()
        return JSONObject(body).also { jwksCache = it; jwksFetchedAt = now }
    }

    suspend fun refreshModels(context: Context): List<ChatGptModel> = withContext(Dispatchers.IO) {
        listModelsBlocking(context)
    }

    fun listModelsBlocking(context: Context): List<ChatGptModel> {
        val account = status(context) ?: throw IllegalStateException("尚未连接 ChatGPT 账号。")
        if (!account.canUsePlan) throw IllegalStateException("当前授权没有 ChatGPT Plan 使用权限。")
        val token = validAccessToken(context)
        val connection = URL("$RESOURCE/models").openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 15000
        connection.readTimeout = 20000
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Accept", "application/json")
        val status = connection.responseCode
        val body = (if (status in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (status !in 200..299) throw IllegalStateException("模型目录获取失败（HTTP $status）。")
        val array = JSONObject(body).optJSONArray("models") ?: JSONArray()
        return (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            if (item.optString("visibility") != "list") return@mapNotNull null
            val slug = item.optString("slug")
            if (slug.isBlank()) null else ChatGptModel(slug, item.optString("display_name", slug))
        }
    }


    suspend fun testInference(context: Context, model: String, prompt: String): String = withContext(Dispatchers.IO) {
        require(prompt.isNotBlank()) { "测试消息不能为空。" }
        val token = accessTokenForRequest(context)
        val connection = URL("$RESOURCE/responses").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 20000
        connection.readTimeout = 120000
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "text/event-stream")
        val request = JSONObject()
            .put("model", model)
            .put("input", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("content", prompt)))
            .put("store", false)
            .put("stream", true)
        connection.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        if (status !in 200..299) {
            val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val requestId = connection.getHeaderField("x-request-id").orEmpty()
            val parsed = try { JSONObject(detail) } catch (_: Exception) { JSONObject() }
            val error = parsed.optJSONObject("error")
            val code = error?.optString("code").orEmpty()
            val rawMessage = error?.optString("message")?.takeIf { it.isNotBlank() }
                ?: parsed.optString("detail").takeIf { it.isNotBlank() }
                ?: detail.take(300)
            connection.disconnect()
            val message = when (code) {
                "subscription_sharing_user_not_eligible" -> "当前账号、工作区或服务策略不允许使用 ChatGPT Plan 接入。"
                "subscription_sharing_usage_limit_exceeded" -> "ChatGPT 订阅共享用量已达到限制，请到 ChatGPT Usage 查看。"
                "subscription_sharing_usage_unavailable" -> "ChatGPT Plan 用量暂时无法确认，请稍后重试。"
                "subscription_sharing_unsupported_capability" -> "当前请求包含 ChatGPT Plan 暂不支持的能力。"
                "subscription_sharing_route_not_supported" -> "当前请求路由不受 ChatGPT Plan 接入支持。"
                "subscription_sharing_invalid_user" -> "ChatGPT 账号授权上下文无效，请重新登录。"
                "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" -> "ChatGPT Plan 授权范围不足，请检查账号授权。"
                "subscription_sharing_user_unavailable" -> "ChatGPT 账号或工作区暂时不可用，请稍后重试。"
                else -> "Responses API 请求失败（HTTP $status）：$rawMessage"
            } + if (requestId.isNotBlank()) "（Request ID: $requestId）" else ""
            throw IllegalStateException(message)
        }
        val output = StringBuilder()
        var completed = false
        try {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isBlank() || data == "[DONE]") continue
                    val event = JSONObject(data)
                    when (event.optString("type")) {
                        "response.output_text.delta" -> output.append(event.optString("delta"))
                        "response.completed" -> completed = true
                        "response.failed", "response.incomplete", "error" -> {
                            val error = event.optJSONObject("response")?.optJSONObject("error")
                                ?: event.optJSONObject("error")
                            val code = error?.optString("code").orEmpty()
                            val message = when (code) {
                                "subscription_sharing_user_not_eligible" -> "当前账号、工作区或服务策略不允许使用 ChatGPT Plan 接入。"
                                "subscription_sharing_usage_limit_exceeded" -> "ChatGPT 订阅共享用量已达到限制，请到 ChatGPT Usage 查看。"
                                "subscription_sharing_usage_unavailable" -> "ChatGPT Plan 用量暂时无法确认，请稍后重试。"
                                "subscription_sharing_unsupported_capability" -> "当前请求包含 ChatGPT Plan 暂不支持的能力。"
                                "subscription_sharing_route_not_supported" -> "当前请求路由不受 ChatGPT Plan 接入支持。"
                                "subscription_sharing_invalid_user" -> "ChatGPT 账号授权上下文无效，请重新登录。"
                                "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" -> "ChatGPT Plan 授权范围不足，请检查账号授权。"
                                "subscription_sharing_user_unavailable" -> "ChatGPT 账号或工作区暂时不可用，请稍后重试。"
                                else -> error?.optString("message")?.takeIf { it.isNotBlank() }
                                    ?: "Responses API 未能完成本次请求。"
                            }
                            throw IllegalStateException(message)
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        if (!completed) throw IllegalStateException("响应流未收到 response.completed，不能视为成功。")
        output.toString().ifBlank { "(模型完成了请求，但没有返回文本内容。)" }
    }

    fun accessTokenForRequest(context: Context): String {
        val account = status(context) ?: throw IllegalStateException("尚未连接 ChatGPT 账号。")
        if (!account.canUsePlan) throw IllegalStateException("当前账号未授权 ChatGPT Plan 使用权限。")
        return validAccessToken(context)
    }

    @Synchronized private fun validAccessToken(context: Context): String {
        val record = credentialJson(context) ?: throw IllegalStateException("尚未连接 ChatGPT 账号。")
        if (record.optLong("expires_at") > System.currentTimeMillis() / 1000 + 60)
            return record.optString("access_token")
        val refresh = record.optString("refresh_token")
        if (refresh.isBlank()) {
            SecretStore.removeSecret(context, CREDENTIALS)
            lastError = "ChatGPT 会话已过期且没有可用的续期凭证，请重新连接账号。原有应用注册已保留。"
            throw IllegalStateException("会话已过期，需要重新登录。")
        }
        val result = postForm(TOKEN, linkedMapOf(
            "grant_type" to "refresh_token",
            "client_id" to record.optString("client_id"),
            "refresh_token" to refresh,
            "resource" to RESOURCE
        ))
        if (result.first !in 200..299) {
            val errorCode = try { JSONObject(result.second).optString("error") } catch (_: Exception) { "" }
            val terminalErrors = setOf("invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused")
            if (errorCode in terminalErrors) {
                SecretStore.removeSecret(context, CREDENTIALS)
                lastError = "ChatGPT 会话已失效，请重新连接账号。原有应用注册已保留。"
                throw IllegalStateException("ChatGPT 会话已失效，请重新登录。")
            }
            throw IllegalStateException("ChatGPT 会话续期失败（HTTP ${result.first}），凭证已保留，请稍后重试。")
        }
        val updated = JSONObject(result.second)
        val newAccessToken = updated.optString("access_token")
        if (newAccessToken.isBlank()) throw IllegalStateException("会话续期响应缺少 Access Token，已保留原凭证。")
        record.put("access_token", newAccessToken)
        val rotatedRefreshToken = updated.optString("refresh_token")
        if (rotatedRefreshToken.isNotBlank()) record.put("refresh_token", rotatedRefreshToken)
        record.put("expires_at", System.currentTimeMillis() / 1000 + updated.optLong("expires_in", 3600))
        if (updated.has("scope")) record.put("scope", updated.optString("scope"))
        SecretStore.putSecret(context, CREDENTIALS, record.toString())
        lastError = null
        return newAccessToken
    }

    private fun postForm(url: String, fields: Map<String, String>): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 20000
        connection.readTimeout = 30000
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = fields.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        return code to text
    }

    private fun credentialJson(context: Context): JSONObject? = try {
        SecretStore.getSecret(context, CREDENTIALS)?.let { JSONObject(it) }
    } catch (_: Exception) { null }

    fun exportSessionForBackup(context: Context): String {
        val raw = SecretStore.getSecret(context, CREDENTIALS)
            ?: throw IllegalStateException("当前没有可备份的 ChatGPT 会话。")
        val record = JSONObject(raw)
        if (record.optString("refresh_token").isBlank()) {
            throw IllegalStateException("当前会话没有可续期凭据，暂不支持便携备份。")
        }
        return JSONObject()
            .put("format", "gpt-gateway-cook")
            .put("version", 1)
            .put("created_at", System.currentTimeMillis())
            .put("session", record)
            .toString()
    }

    fun importSessionFromBackup(context: Context, raw: String) {
        val bundle = JSONObject(raw)
        require(bundle.optString("format") == "gpt-gateway-cook" && bundle.optInt("version") == 1) {
            "这不是受支持的 COOK 会话备份文件。"
        }
        val record = bundle.optJSONObject("session")
            ?: throw IllegalArgumentException("备份文件缺少会话数据。")
        require(record.optString("access_token").isNotBlank() &&
            record.optString("refresh_token").isNotBlank() &&
            record.optString("client_id").isNotBlank() &&
            record.optString("subject").isNotBlank() &&
            record.optString("id_token").isNotBlank()) {
            "备份文件不完整，缺少必要的授权凭据。"
        }
        val existing = credentialJson(context)
        if (existing != null && existing.optString("subject").isNotBlank() &&
            existing.optString("subject") != record.optString("subject")) {
            throw IllegalStateException("备份账号与当前已连接账号不同。请先断开当前账号，再导入。")
        }
        SecretStore.putSecret(context, CREDENTIALS, record.toString())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(ISSUED_CLIENT_ID, record.optString("client_id")).apply()
        lastError = null
    }

    fun disconnect(context: Context) {
        val record = credentialJson(context)
        val refreshToken = record?.optString("refresh_token").orEmpty()
        val clientId = record?.optString("client_id").orEmpty()
        if (clientId.isNotBlank()) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(ISSUED_CLIENT_ID, clientId).apply()
        }
        SecretStore.removeSecret(context, CREDENTIALS)
        lastError = null
        if (refreshToken.isBlank() || clientId.isBlank()) return
        Thread {
            try {
                val discovery = URL("$ISSUER/.well-known/openid-configuration")
                    .openConnection() as HttpURLConnection
                discovery.connectTimeout = 10000
                discovery.readTimeout = 10000
                val body = discovery.inputStream.bufferedReader().use { it.readText() }
                discovery.disconnect()
                val endpoint = JSONObject(body).optString("revocation_endpoint")
                if (endpoint.isBlank()) throw IllegalStateException("OpenID discovery did not publish a revocation endpoint.")
                val result = postForm(endpoint, linkedMapOf(
                    "token" to refreshToken,
                    "token_type_hint" to "refresh_token",
                    "client_id" to clientId
                ))
                if (result.first !in 200..299) throw IllegalStateException("Token revocation returned HTTP ${result.first}.")
            } catch (_: Exception) {
                lastError = "本机账号凭证已清除，但未能确认 OpenAI 远程撤销。你也可以在 ChatGPT 设置中断开 GPT Gateway。"
            }
        }.start()
    }

    private fun hostId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(HOST_ID, null)
        if (existing != null) return existing
        val value = "urn:uuid:${UUID.randomUUID()}"
        prefs.edit().putString(HOST_ID, value).apply()
        return value
    }

    private fun randomUrlSafe(bytes: Int): String {
        val data = ByteArray(bytes)
        SecureRandom().nextBytes(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
