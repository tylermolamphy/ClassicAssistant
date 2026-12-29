package net.molamphy.tyler.classicassistant.network

import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/** Speech-to-text and structured text generation through OpenRouter. */
class OpenRouterClient(
    private val http: OkHttpClient,
    private val apiKey: String,
    private val baseUrl: String = "https://openrouter.ai/api/v1"
) {
    /**
     * Returns the transcript of [wav], which is blank if no words were recognised.
     * [onSent] gets the share of the request sent so far, from 0 to 1, on a network thread.
     */
    suspend fun transcribe(wav: ByteArray, model: String, onSent: (Float) -> Unit = {}): String {
        val reply = post("audio/transcriptions", model, buildJsonObject {
            put("model", model)
            putJsonObject("input_audio") {
                put("data", Base64.getEncoder().encodeToString(wav))
                put("format", "wav")
            }
            putPrivacy()
        }, onSent, extraMs = extraTimeMs(wav.size.toLong()))
        return (reply["text"] as? JsonPrimitive)?.contentOrNull?.trim() ?: throw unexpectedReply()
    }

    /** Asks [model] for a JSON object matching [schema] and returns its text. */
    suspend fun completeJson(
        model: String,
        system: String,
        user: String,
        schemaName: String,
        schema: JsonObject
    ): String {
        val reply = post("chat/completions", model, buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                addJsonObject { put("role", "system"); put("content", system) }
                addJsonObject { put("role", "user"); put("content", user) }
            }
            put("max_tokens", MAX_REPLY_TOKENS)
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", schemaName)
                    put("strict", true)
                    put("schema", schema)
                }
            }
            putPrivacy()
        })
        return runCatching {
            reply.getValue("choices").jsonArray.first().jsonObject
                .getValue("message").jsonObject
                .getValue("content").jsonPrimitive.content
        }.getOrElse { throw unexpectedReply(it) }
    }

    /** Throws [ServiceException] if the key doesn't work. */
    suspend fun checkKey() {
        http.send(SERVICE, request("key").get().build())
    }

    private suspend fun post(
        path: String,
        model: String,
        json: JsonObject,
        onSent: (Float) -> Unit = {},
        extraMs: Long = 0
    ): JsonObject {
        val body = ProgressRequestBody(json.toString().encodeToByteArray(), JSON_MEDIA_TYPE, onSent)
        val client = if (extraMs == 0L) http else http.newBuilder()
            .callTimeout(http.callTimeoutMillis + extraMs, TimeUnit.MILLISECONDS)
            .readTimeout(http.readTimeoutMillis + extraMs, TimeUnit.MILLISECONDS)
            .build()
        val text = client.send(SERVICE, request(path).post(body).build()) { code, reply -> error(code, reply, model) }
        val reply = try {
            ServiceJson.parseToJsonElement(text).jsonObject
        } catch (e: SerializationException) {
            throw unexpectedReply(e)
        } catch (e: IllegalArgumentException) {
            throw unexpectedReply(e)
        }
        // Provider failures can arrive as an error object with HTTP status 200
        (reply["error"] as? JsonObject)?.let { error ->
            throw error((error["code"] as? JsonPrimitive)?.intOrNull ?: 500, error.toString(), model)
        }
        return reply
    }

    /** Models get retired: that is error 404, or 400 for a name that OpenRouter doesn't know. */
    private fun error(code: Int, reply: String, model: String): ServiceException =
        if (code == 404 || code == 400 && "valid model" in reply) {
            ServiceException("$SERVICE can't use the model $model. Change it under Models in Settings.", retryable = false)
        } else {
            httpError(SERVICE, code)
        }

    private fun request(path: String) = Request.Builder()
        .url("$baseUrl/$path")
        .header("Authorization", "Bearer $apiKey")
        .header("X-Title", "ClassicAssistant")

    /** Only use providers that don't keep or train on the user's data. */
    private fun kotlinx.serialization.json.JsonObjectBuilder.putPrivacy() {
        putJsonObject("provider") { put("data_collection", "deny") }
    }

    private fun unexpectedReply(cause: Throwable? = null) =
        ServiceException("$SERVICE sent an unexpected reply.", retryable = true, cause = cause)

    companion object {
        /** How much longer than usual to wait for the transcript of a WAV recording of [bytes], in milliseconds. */
        fun extraTimeMs(bytes: Long): Long = ((bytes / WAV_BYTES_PER_MS - USUAL_RECORDING_MS) / 2).coerceAtLeast(0)

        /** 16-bit mono at 16 kHz. */
        private const val WAV_BYTES_PER_MS = 32
        private const val USUAL_RECORDING_MS = 30_000
        private const val SERVICE = "OpenRouter"
        /** Room for far more items than fit in one recording, so a list is never cut off. */
        private const val MAX_REPLY_TOKENS = 4000
    }
}
