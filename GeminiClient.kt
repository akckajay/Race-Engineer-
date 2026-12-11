package com.raceengineer

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class RateLimitException(message: String) : IOException(message)

class GeminiClient(private val apiKey: String) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    fun send(model: String, systemPrompt: String, contents: JSONArray, maxOutputTokens: Int = 1024): String {
        val cleanModel = URLEncoder.encode(model.trim().removePrefix("models/"), "UTF-8")
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject()
                    .put("maxOutputTokens", maxOutputTokens)
                    .put("temperature", 0.3)
            )

        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey.trim())
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        http.newCall(req).execute().use { r ->
            val raw = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val msg = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("").ifBlank { raw.take(220) }
                if (r.code == 429) throw RateLimitException("HTTP 429: $msg")
                throw IOException("HTTP ${r.code}: $msg")
            }

            val parts = JSONObject(raw).optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return ""

            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (!p.optBoolean("thought", false)) {
                    sb.append(p.optString("text", ""))
                }
            }
            return sb.toString()
        }
    }

    fun testKey(model: String): String {
        val contents = JSONArray().put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", "Reply with exactly OK.")))
        )
        return send(model, "Connectivity test. Reply with OK.", contents, maxOutputTokens = 32).trim()
    }
}
