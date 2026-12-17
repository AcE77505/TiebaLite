package com.huanchengfly.tieba.post.utils.forumbackup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.huanchengfly.tieba.post.utils.AccountUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString

/**
 * 失败帖的「第 N 次尝试」网络请求录制。
 *
 * ## 为什么只录最后一次尝试
 *
 * 单帖抓取失败时会重试 [ForumBackupEngine.THREAD_RETRY_TIMES] 次。前几次的
 * 失败多半是超时抖动，没有任何分析价值；真正需要用户看的是**最后一次**
 * 的完整请求与响应——服务端到底回了什么。
 *
 * ## 为什么录到内存再落盘
 *
 * 拦截器是同步的，不能挂起写 SAF。更关键的是：如果这一帖最后抓**成功**了，
 * 这段录制毫无意义，不该在用户的备份目录里留下垃圾。所以先在内存里攒，
 * 只有真的「重试耗尽」才写盘。
 *
 * ## 脱敏
 *
 * 请求里带 BDUSS / STOKEN / tbs / Cookie 等凭证，导出给他人排查问题时
 * 必须脱敏。这里**保留键名与值的长度**，只把内容替换成 `<redacted len=N>`，
 * 这样既能确认「这个参数确实传了」，又不会泄露账号。
 */
object FailureCapture {

    /** 一次录制会话（对应某帖的第 N 次尝试）。 */
    private class Session(
        val threadId: Long,
        val threadTitle: String,
        val attempt: Int,
        val startedAt: Long = System.currentTimeMillis(),
    ) {
        val exchanges = mutableListOf<CapturedExchange>()
        var bytes = 0L
        var truncated = false
        var error: String? = null

        fun add(exchange: CapturedExchange) {
            if (truncated) return
            val size = (exchange.requestBody?.size ?: 0) + (exchange.responseBody?.size ?: 0)
            if (bytes + size > MAX_SESSION_BYTES) {
                truncated = true
                return
            }
            bytes += size
            exchanges += exchange
        }
    }

    private val lock = Any()

    @Volatile
    private var session: Session? = null

    /**
     * 开始一次尝试的录制。
     *
     * @param capture 只有**最后一次**尝试才为 true。前几次设成 false
     *                会把上一轮的 session 一并清掉。
     */
    fun begin(threadId: Long, threadTitle: String, attempt: Int, capture: Boolean) {
        synchronized(lock) {
            session = if (capture) {
                Session(threadId, threadTitle, attempt)
            } else {
                null
            }
        }
    }

    /** 抓取成功（或用户主动跳过/规则过滤）时丢弃录制。 */
    fun discard() {
        synchronized(lock) { session = null }
    }

    /** 拦截器用来判断是否需要记录。非录制期只有一次 volatile 读。 */
    fun isActive(): Boolean = session != null

    /** 记录一次请求/响应（由 [FailureCaptureInterceptor] 调用）。 */
    fun record(exchange: CapturedExchange) {
        synchronized(lock) { session?.add(exchange) }
    }

    /** 记录本次尝试的顶层异常（重试耗尽时它是失败原因的权威来源）。 */
    fun recordError(message: String?) {
        synchronized(lock) { session?.let { it.error = message } }
    }

    /**
     * 把当前录制写入备份目录 `<备份根>/failure-capture/<threadId>/`。
     *
     * @return 写出的文件数；没有录制内容时返回 0
     */
    suspend fun persist(context: Context, backupDir: DocumentFile): Int {
        val s = synchronized(lock) {
            session.also { session = null }
        } ?: return 0
        return withContext(Dispatchers.IO) {
            runCatching { writeSession(context, backupDir, s) }.getOrDefault(0)
        }
    }

    private fun writeSession(context: Context, backupDir: DocumentFile, s: Session): Int {
        // 整段会话统一用一份凭证快照：边写边取可能在切换账号后前后不一致
        val secrets = currentSecrets()
        val root = backupDir.findFile(CAPTURE_DIR)?.takeIf { it.isDirectory }
            ?: backupDir.createDirectory(CAPTURE_DIR)
            ?: return 0
        val dirName = sanitizeFileName("${s.threadId}")
        val threadDir = root.findFile(dirName)?.takeIf { it.isDirectory }
            ?: root.createDirectory(dirName)
            ?: return 0

        var written = 0
        val meta = buildString {
            appendLine("threadId: ${s.threadId}")
            appendLine("title: ${s.threadTitle}")
            appendLine("attempt: ${s.attempt} / ${ForumBackupEngine.THREAD_RETRY_TIMES}")
            appendLine("startedAt: ${formatTime(s.startedAt)}")
            appendLine("finishedAt: ${formatTime(System.currentTimeMillis())}")
            appendLine("error: ${s.error.orEmpty()}")
            appendLine("exchanges: ${s.exchanges.size}")
            if (s.truncated) {
                appendLine("note: 录制超过 ${MAX_SESSION_BYTES / 1024 / 1024}MB，后续请求已省略")
            }
        }
        if (writeText(context, threadDir, "meta.txt", meta)) written++

        s.exchanges.forEachIndexed { index, ex ->
            val no = (index + 1).toString().padStart(2, '0')
            if (writeText(context, threadDir, "exchange-$no.txt", formatExchange(ex, secrets))) written++
            ex.responseBody?.let { body ->
                // 响应体同样要脱敏后再落盘：服务端回显 Cookie / token 的情况
                // 真实存在（登录态失效的提示里就常见），直接写原始字节等于泄露。
                val safe = redactBytes(body, secrets)
                if (writeBytes(context, threadDir, "exchange-$no.response.bin", safe)) written++
            }
        }
        return written
    }

    // ──────────────────────────── 格式化（含脱敏） ──────────────────────────

    /** 把一次交换渲染成人类可读的文本，所有凭证均已脱敏。 */
    fun formatExchange(
        ex: CapturedExchange,
        secrets: List<String> = currentSecrets(),
    ): String = buildString {
        appendLine("── ${ex.method} ${sanitizeUrl(ex.url)}")
        appendLine("request headers:")
        ex.requestHeaders.forEach { (name, value) ->
            appendLine("  $name: ${sanitizeHeaderValue(name, value)}")
        }
        appendLine()
        appendLine("request body (${ex.requestBody?.size ?: 0} bytes):")
        ex.requestBody?.let { body ->
            parseMultipart(ex.requestContentType, body, secrets)?.forEach { part ->
                appendLine("  [part ${part.name.orEmpty()}] ${part.value}")
            } ?: appendLine("  [raw] ${base64Prefix(body, secrets)}")
        }
        appendLine()
        appendLine(
            if (ex.error != null) {
                "response: <no response> ${ex.error}"
            } else {
                "response: ${ex.statusCode} ${sanitizeHeaderValue("Content-Type", ex.responseContentType.orEmpty())}"
            }
        )
        appendLine("response headers:")
        ex.responseHeaders.forEach { (name, value) ->
            appendLine("  $name: ${sanitizeHeaderValue(name, value)}")
        }
        appendLine()
        ex.responseBody?.let { body ->
            appendLine("response body (${body.size} bytes):")
            appendLine(base64Prefix(body, secrets))
            if (body.size > MAX_TEXT_BODY) {
                appendLine("…（已截断，完整内容见 exchange-*.response.bin）")
            }
        }
        appendLine()
        appendLine("duration: ${ex.durationMs}ms")
    }

    /** multipart 解析出的一个 part。 */
    internal data class MultipartPart(val name: String?, val value: String)

    /**
     * 解析 multipart body，并**在字节层**抹掉嵌入的凭证。
     *
     * 为什么不能只按 part 名判断：贴吧的 protobuf 请求是
     * `part name="data"` 里装的 `CommonRequest`，BDUSS / STOKEN / tbs 都在
     * protobuf 字段里。整块 base64 出去等于把凭证原样导出——只要有人
     * base64 解码就能拿到。
     *
     * 所以这里按「当前账号的真实凭证值」做字节替换，全部换成 `*`：
     * protobuf 结构仍然完好（长度不变，能正常解码），但拿不到凭证。
     *
     * 解析失败返回 null，调用方退回「整块 base64」（那里同样会再做一次替换）。
     */
    internal fun parseMultipart(
        contentType: String?,
        body: ByteArray,
        secrets: List<String> = currentSecrets(),
    ): List<MultipartPart>? {
        val boundary = contentType
            ?.substringAfter("boundary=", "")
            ?.trim('"', ' ')
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val delimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val parts = mutableListOf<MultipartPart>()
        var cursor = 0
        while (true) {
            val start = indexOf(body, delimiter, cursor)
            if (start < 0) break
            var partStart = start + delimiter.size
            // 结束标记 "--boundary--"
            if (partStart + 1 < body.size &&
                body[partStart] == '-'.code.toByte() &&
                body[partStart + 1] == '-'.code.toByte()
            ) {
                break
            }
            // 跳过 CRLF
            while (partStart < body.size &&
                (body[partStart] == CR || body[partStart] == LF)
            ) {
                partStart++
            }
            val nextDelimiter = indexOf(body, delimiter, partStart)
            if (nextDelimiter < 0) break
            val partBytes = body.copyOfRange(partStart, nextDelimiter)
            cursor = nextDelimiter

            // 分离 headers 与 body（空行分隔）
            val headerEnd = indexOf(partBytes, HEADER_BODY_SEPARATOR, 0)
            val name: String?
            val payload: ByteArray
            if (headerEnd >= 0) {
                val headerText = String(partBytes, 0, headerEnd, Charsets.ISO_8859_1)
                name = Regex("""name="([^"]*)"""").find(headerText)?.groupValues?.getOrNull(1)
                payload = partBytes.copyOfRange(headerEnd + 4, partBytes.size)
            } else {
                name = null
                payload = partBytes
            }
            val value = if (isSensitiveKey(name)) {
                "<redacted len=${payload.size}>"
            } else {
                // base64Prefix 内部会再做一次脱敏，这里无需重复替换
                base64Prefix(payload, secrets, MAX_TEXT_BODY)
            }
            parts += MultipartPart(name, value)
        }
        return parts.ifEmpty { null }
    }

    /**
     * 把字节数组里出现的凭证值替换成等长 `*`。
     *
     * 保持长度不变是刻意的：protobuf/表单的长度前缀仍然正确，
     * 拿到文件的人依然能正常解析结构，只是字段值是空的。
     */
    internal fun redactBytes(bytes: ByteArray, secrets: List<String>): ByteArray {
        if (secrets.isEmpty()) return bytes
        var result = bytes
        secrets.forEach { secret ->
            if (secret.length < MIN_SECRET_LEN) return@forEach
            val needle = secret.toByteArray(Charsets.UTF_8)
            val star = "*".toByteArray(Charsets.UTF_8)
            var from = 0
            while (true) {
                val idx = indexOf(result, needle, from)
                if (idx < 0) break
                // 等长覆盖，绝不改变数组长度（protobuf 的长度前缀仍然正确）
                for (i in needle.indices) {
                    result[idx + i] = star[0]
                }
                from = idx + needle.size
            }
        }
        return result
    }

    /**
     * 当前登录账号的凭证值（用于字节级脱敏）。
     *
     * 只取长度 >= [MIN_SECRET_LEN] 的，避免「短字符串到处误伤」
     * （比如一个 1 字符的 tbs 会把整个请求打成星号）。
     */
    fun currentSecrets(): List<String> = runCatching {
        val account = AccountUtil.getLoginInfoForCapture() ?: return emptyList()
        listOf(account.bduss, account.sToken, account.tbs, account.cookie)
            .filter { it.length >= MIN_SECRET_LEN }
    }.getOrDefault(emptyList())

    /** 值里可能含凭证的 header 名（比较时忽略大小写与连字符）。 */
    private val SENSITIVE_HEADERS = setOf(
        "cookie", "setcookie", "authorization", "proxyauthorization",
        "token", "xauthtoken", "bdtoken",
    )

    /** 值里可能含凭证的 query / form 参数名。 */
    private val SENSITIVE_KEYS = setOf(
        "bduss", "stoken", "tbs", "token", "accesstoken", "refreshtoken",
        "sign", "password", "passwd", "session", "sessionid", "cookie",
        "clientusertoken", "auth", "secret",
    )

    private fun normalizeKey(key: String): String =
        key.lowercase().replace("_", "").replace("-", "")

    /**
     * 敏感名判定。
     *
     * 同时接受带 `X-` 前缀的写法：`client_user_token` 与
     * `X-Client-User-Token` 是同一个 header，归一化后一个多出前导 `x`。
     * 真实常量见 `HttpConstant.Header.CLIENT_USER_TOKEN`。
     */
    private fun isSensitiveName(normalized: String): Boolean =
        normalized in SENSITIVE_HEADERS ||
            normalized in SENSITIVE_KEYS ||
            normalized.removePrefix("x") in SENSITIVE_HEADERS ||
            normalized.removePrefix("x") in SENSITIVE_KEYS

    internal fun isSensitiveKey(key: String?): Boolean =
        key != null && isSensitiveName(normalizeKey(key))

    /** header 脱敏：敏感名只留长度，其余原样（但也要处理嵌套的 Cookie 字符串）。 */
    internal fun sanitizeHeaderValue(name: String, value: String): String {
        // header 名与参数名共用一份名单：X-Client-User-Token 这类只有把它
        // 归一化后按参数名匹配才认得出，分成两套容易漏掉一边。
        if (isSensitiveName(normalizeKey(name))) {
            return "<redacted len=${value.length}>"
        }
        // 有些实现会把 Cookie 塞进别的 header 的值里，做一次保守兜底
        if (value.contains("BDUSS=", ignoreCase = true) || value.contains("STOKEN=", ignoreCase = true)) {
            return "<redacted len=${value.length}>"
        }
        return value
    }

    /** URL 脱敏：敏感 query 参数的值替换掉，路径保持不变。 */
    internal fun sanitizeUrl(url: String): String {
        val qIndex = url.indexOf('?')
        if (qIndex < 0) return url
        val base = url.substring(0, qIndex)
        val query = url.substring(qIndex + 1)
        val sanitized = query.split('&').joinToString("&") { pair ->
            val eq = pair.indexOf('=')
            if (eq < 0) return@joinToString pair
            val key = pair.substring(0, eq)
            val value = pair.substring(eq + 1)
            if (isSensitiveKey(key)) "$key=<redacted len=${value.length}>" else pair
        }
        return "$base?$sanitized"
    }

    // ──────────────────────────── 导出 ──────────────────────────────────────

    /**
     * 把某份备份的录制目录导出到用户选的 SAF 目录。
     *
     * @return 复制的文件数；源目录不存在时返回 0
     */
    suspend fun exportTo(
        context: Context,
        backupDir: DocumentFile,
        targetTreeUri: Uri,
    ): Int = withContext(Dispatchers.IO) {
        val source = backupDir.findFile(CAPTURE_DIR)?.takeIf { it.isDirectory } ?: return@withContext 0
        val root = DocumentFile.fromTreeUri(context, targetTreeUri) ?: return@withContext 0
        val name = "failure-capture-${timestampForName()}"
        val target = root.findFile(name)?.takeIf { it.isDirectory }
            ?: root.createDirectory(name)
            ?: return@withContext 0
        copyTree(context, source, target)
    }

    /** 是否录制过任何内容（用于决定导出按钮是否可点）。 */
    suspend fun hasCapture(context: Context, backupDir: DocumentFile): Boolean =
        withContext(Dispatchers.IO) {
            backupDir.findFile(CAPTURE_DIR)
                ?.takeIf { it.isDirectory }
                ?.listFiles()
                ?.any { it.isDirectory && it.listFiles().isNotEmpty() }
                ?: false
        }

    private fun copyTree(context: Context, source: DocumentFile, target: DocumentFile): Int {
        var count = 0
        source.listFiles().forEach { child ->
            val childName = child.name ?: return@forEach
            if (child.isDirectory) {
                val sub = target.findFile(childName) ?: target.createDirectory(childName)
                if (sub != null) count += copyTree(context, child, sub)
            } else if (child.isFile) {
                val dst = target.findFile(childName)
                    ?: target.createFile(child.type ?: "application/octet-stream", childName)
                    ?: return@forEach
                runCatching {
                    context.contentResolver.openInputStream(child.uri)?.use { input ->
                        context.contentResolver.openOutputStream(dst.uri, "wt")?.use { output ->
                            input.copyTo(output)
                        }
                    }
                }.onSuccess { count++ }
            }
        }
        return count
    }

    // ──────────────────────────── 底层工具 ──────────────────────────────────

    private fun writeText(
        context: Context,
        dir: DocumentFile,
        name: String,
        text: String,
    ): Boolean = writeBytes(context, dir, name, text.toByteArray(Charsets.UTF_8))

    private fun writeBytes(
        context: Context,
        dir: DocumentFile,
        name: String,
        bytes: ByteArray,
    ): Boolean = runCatching {
        val file = dir.findFile(name) ?: dir.createFile("application/octet-stream", name)
        if (file == null) return false
        context.contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(bytes) }
            ?: return false
        true
    }.getOrDefault(false)

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), "_").take(60)

    private fun timestampForName(): String =
        java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())

    private fun formatTime(millis: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(millis))

    /**
     * 输出 body 的 base64 前缀；输出前**必然**已脱敏。
     *
     * multipart 解析失败时走的就是这里，所以脱敏放在这一层是最后一道闸。
     */
    internal fun base64Prefix(
        bytes: ByteArray,
        secrets: List<String> = currentSecrets(),
        limit: Int = MAX_TEXT_BODY,
    ): String = base64PrefixRaw(redactBytes(bytes, secrets), limit)

    private fun base64PrefixRaw(bytes: ByteArray, limit: Int): String {
        val slice = if (bytes.size <= limit) bytes else bytes.copyOfRange(0, limit)
        // 用 okio 而不是 android.util.Base64：后者在 JVM 单元测试里是
        // 未实现的 stub，会让脱敏逻辑无法被测试覆盖——而脱敏恰恰最需要测试。
        return slice.toByteString().base64()
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty()) return from
        outer@ for (i in from..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    /** 录制目录名（在备份目录下）。 */
    const val CAPTURE_DIR = "failure-capture"

    /** 短于此长度的凭证不参与字节替换（避免误伤正常文本）。 */
    private const val MIN_SECRET_LEN = 6

    private const val CR = '\r'.code.toByte()
    private const val LF = '\n'.code.toByte()

    /** multipart 各 part 的 header 与 body 分隔符。 */
    private val HEADER_BODY_SEPARATOR = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

    /** 单次会话最多录多少字节（超过后只保留已有的）。 */
    private const val MAX_SESSION_BYTES = 16L * 1024 * 1024

    /** 文本文件里 body 的 base64 上限（完整内容另存 .bin）。 */
    private const val MAX_TEXT_BODY = 32 * 1024

    /** 拦截器读取响应体的上限。 */
    const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
}

/** 一次被记录的请求/响应。 */
data class CapturedExchange(
    val method: String,
    val url: String,
    val requestHeaders: List<Pair<String, String>>,
    val requestBody: ByteArray?,
    val requestContentType: String?,
    val statusCode: Int,
    val responseHeaders: List<Pair<String, String>>,
    val responseContentType: String?,
    val responseBody: ByteArray?,
    val durationMs: Long,
    val error: String? = null,
)

