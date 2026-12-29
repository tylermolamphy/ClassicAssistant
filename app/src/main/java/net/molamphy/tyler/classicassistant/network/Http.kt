package net.molamphy.tyler.classicassistant.network

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * A request to an online service failed. [message] is written for the user.
 * [retryable] is false when trying again can't help until the user changes something.
 */
class ServiceException(message: String, val retryable: Boolean, cause: Throwable? = null) :
    Exception(message, cause)

internal val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

internal val ServiceJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .socketFactory(SmallSendBufferSocketFactory())
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS)
    .build()

/** Runs [request] and returns the response body, or throws [ServiceException], made by [error] from the code and body. */
internal suspend fun OkHttpClient.send(
    service: String,
    request: Request,
    error: (code: Int, body: String) -> ServiceException = { code, _ -> httpError(service, code) }
): String =
    suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(
                    ServiceException("Couldn't reach $service.", retryable = true, cause = e)
                )
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        val body = it.body?.string().orEmpty()
                        if (!it.isSuccessful) throw error(it.code, body)
                        body
                    }
                }
                result.fold(
                    onSuccess = { continuation.resume(it) },
                    onFailure = { e ->
                        continuation.resumeWithException(
                            e as? ServiceException
                                ?: ServiceException("Couldn't reach $service.", retryable = true, cause = e)
                        )
                    }
                )
            }
        })
    }

internal fun httpError(service: String, code: Int): ServiceException = when (code) {
    401, 403 -> ServiceException("$service rejected the key. Check it in Settings.", retryable = false)
    402 -> ServiceException("$service is out of credit.", retryable = false)
    408, 425, 429 -> ServiceException("$service is busy.", retryable = true)
    in 500..599 -> ServiceException("$service is having problems.", retryable = true)
    else -> ServiceException("$service refused the request (error $code).", retryable = false)
}
