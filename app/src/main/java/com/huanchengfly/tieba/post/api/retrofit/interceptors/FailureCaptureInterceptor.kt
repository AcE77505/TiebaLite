package com.huanchengfly.tieba.post.api.retrofit.interceptors

import com.huanchengfly.tieba.post.utils.forumbackup.CapturedExchange
import com.huanchengfly.tieba.post.utils.forumbackup.FailureCapture
import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer
import java.io.IOException

/**
 * 失败帖排查用的请求录制拦截器。
 *
 * 只在 [FailureCapture] 处于「录制中」时工作（即某帖的最后一次重试正在跑），
 * 其余时间只有一次 volatile 读，对正常浏览没有影响。
 *
 * ## 为什么放在拦截器链的最外层
 *
 * 要录到**用户真正发出去**的请求：Cookie / 签名 / 公共参数都是前面的
 * 拦截器补的。放在最外层（`addInterceptor` 的第一个）能拿到补全后的 Request，
 * 也能拿到未解压的原始响应体。
 *
 * ## 为什么用 `peekBody` 而不是 `body.string()`
 *
 * `body.string()` 会把流读完，后面 Retrofit 的转换器就拿到空 body。
 * `peekBody` 复制一份给录制用，原响应流不受影响。
 */
object FailureCaptureInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        if (!FailureCapture.isActive()) return chain.proceed(chain.request())

        val request = chain.request()
        val startedAt = System.currentTimeMillis()
        val requestBody = runCatching { request.body?.let(::bodyBytes) }.getOrNull()

        val response: Response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            // 网络层直接失败：没有响应，但请求本身仍然值得记录
            FailureCapture.record(
                CapturedExchange(
                    method = request.method,
                    url = request.url.toString(),
                    requestHeaders = request.headers.toPairs(),
                    requestBody = requestBody,
                    requestContentType = request.body?.contentType()?.toString(),
                    statusCode = -1,
                    responseHeaders = emptyList(),
                    responseContentType = null,
                    responseBody = null,
                    durationMs = System.currentTimeMillis() - startedAt,
                    error = "${e.javaClass.simpleName}: ${e.message}",
                )
            )
            throw e
        }

        val responseBody = runCatching {
            response.peekBody(FailureCapture.MAX_RESPONSE_BYTES).bytes()
        }.getOrNull()

        FailureCapture.record(
            CapturedExchange(
                method = request.method,
                url = request.url.toString(),
                requestHeaders = request.headers.toPairs(),
                requestBody = requestBody,
                requestContentType = request.body?.contentType()?.toString(),
                statusCode = response.code,
                responseHeaders = response.headers.toPairs(),
                responseContentType = response.header("Content-Type"),
                responseBody = responseBody,
                durationMs = System.currentTimeMillis() - startedAt,
            )
        )
        return response
    }

    private fun bodyBytes(body: okhttp3.RequestBody): ByteArray? = runCatching {
        if (body.isOneShot() || body.isDuplex()) return null
        Buffer().use { buffer ->
            body.writeTo(buffer)
            buffer.readByteArray()
        }
    }.getOrNull()

    private fun okhttp3.Headers.toPairs(): List<Pair<String, String>> =
        (0 until size).map { name(it) to value(it) }
}
