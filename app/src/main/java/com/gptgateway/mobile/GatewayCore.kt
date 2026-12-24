package com.gptgateway.mobile

import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

object GatewayState {
    @Volatile var running = false
    @Volatile var requests = 0
    @Volatile var apiKey = ""
    const val PORT = 8020
    const val MODEL = "gpt-gateway-demo"
}

class GatewayHttpServer : NanoHTTPD("127.0.0.1", GatewayState.PORT) {
    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/health" && session.method == Method.GET)
            return json(Response.Status.OK, JSONObject().put("status", "ok").put("port", GatewayState.PORT))
        if (!session.uri.startsWith("/v1/")) return error(Response.Status.NOT_FOUND, "not_found", "Route not found")
        if ((session.headers["authorization"] ?: "") != "Bearer ${GatewayState.apiKey}")
            return error(Response.Status.UNAUTHORIZED, "invalid_api_key", "Missing or invalid API key")
        if (session.uri == "/v1/models" && session.method == Method.GET) {
            val model = JSONObject().put("id", GatewayState.MODEL).put("object", "model").put("created", 0).put("owned_by", "gpt-gateway")
            return json(Response.Status.OK, JSONObject().put("object", "list").put("data", JSONArray().put(model)))
        }
        if (session.uri == "/v1/chat/completions" && session.method == Method.POST) return chat(session)
        return error(Response.Status.NOT_FOUND, "not_found", "Unsupported endpoint")
    }

    private fun chat(session: IHTTPSession): Response {
        return try {
            val body = HashMap<String, String>()
            session.parseBody(body)
            val input = JSONObject(body["postData"] ?: "{}")
            val model = input.optString("model", GatewayState.MODEL)
            if (model != GatewayState.MODEL) {
                error(Response.Status.BAD_REQUEST, "model_not_found", "Unknown model: $model")
            } else {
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
                    val chunk = JSONObject().put("id", id).put("object", "chat.completion.chunk")
                        .put("created", created).put("model", model)
                        .put("choices", JSONArray().put(JSONObject().put("index", 0)
                            .put("delta", JSONObject().put("content", answer)).put("finish_reason", JSONObject.NULL)))
                    val end = JSONObject().put("id", id).put("object", "chat.completion.chunk")
                        .put("created", created).put("model", model)
                        .put("choices", JSONArray().put(JSONObject().put("index", 0)
                            .put("delta", JSONObject()).put("finish_reason", "stop")))
                    val sse = "data: $chunk\n\ndata: $end\n\ndata: [DONE]\n\n"
                    newFixedLengthResponse(Response.Status.OK, "text/event-stream; charset=utf-8", sse)
                } else {
                    val result = JSONObject().put("id", id).put("object", "chat.completion")
                        .put("created", created).put("model", model)
                        .put("choices", JSONArray().put(JSONObject().put("index", 0)
                            .put("message", JSONObject().put("role", "assistant").put("content", answer))
                            .put("finish_reason", "stop")))
                        .put("usage", JSONObject().put("prompt_tokens", 0).put("completion_tokens", 0).put("total_tokens", 0))
                    json(Response.Status.OK, result)
                }
            }
        } catch (e: Exception) {
            error(Response.Status.BAD_REQUEST, "invalid_request", e.message ?: "Invalid request")
        }
    }

    private fun json(status: Response.IStatus, value: JSONObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", value.toString())

    private fun error(status: Response.IStatus, code: String, message: String): Response =
        json(status, JSONObject().put("error", JSONObject().put("message", message).put("type", "gateway_error").put("code", code)))
}
