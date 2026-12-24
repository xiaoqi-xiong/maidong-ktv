package com.local.ktv

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库索引下载的可靠性辅助：有限重试、完整校验、可安全展示的失败信息。
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * YC 曲库索引加载失败。message 即 [userMessage]，可直接展示，不含任何 URL、账号或服务端原文。
 * 不挂接原始 cause（HttpURLConnection 的 FileNotFoundException 消息就是完整直链），
 * 只保留其类名 [causeType] 供日志定位。
 */
class YcIndexLoadException(
    /** 失败阶段。 */
    val stage: Stage,
    /** 索引下载的 HTTP 状态码；0 表示没有拿到 HTTP 响应（网络错误或非下载阶段）。 */
    val httpStatus: Int = 0,
    /** 稍后重试是否可能恢复（拒绝访问、存储失败等为 false）。 */
    val retryable: Boolean = false,
    /** 本次实际发起的下载尝试次数（含重新获取地址后的重试）。 */
    val attempts: Int = 0,
    /** 原始异常类名（不含消息），仅用于日志。 */
    val causeType: String = "",
) : RuntimeException() {

    enum class Stage {
        /** 获取曲库版本号 */
        VERSION,
        /** 通过官方接口获取索引地址 */
        ADDRESS,
        /** 下载索引内容 */
        DOWNLOAD,
        /** 解析 / 完整性校验 */
        VERIFY,
        /** 写入本机缓存 */
        SAVE,
    }

    /** 访问被服务端拒绝（未登录、会话失效或无权限），不应自动重试。 */
    val accessDenied: Boolean get() = httpStatus == 401 || httpStatus == 403

    val userMessage: String
        get() = when (stage) {
            Stage.VERSION -> "无法获取 YC 曲库版本，请检查网络后稍后重试"
            Stage.ADDRESS -> "未能获取 YC 曲库索引地址，请稍后重试"
            Stage.DOWNLOAD -> when {
                accessDenied -> "YC 曲库索引访问被拒绝（HTTP $httpStatus），请重新登录或确认账号权限"
                httpStatus == 404 || httpStatus == 410 -> "YC 曲库索引暂不可用（HTTP $httpStatus），服务端可能正在更新，请稍后重试"
                httpStatus > 0 -> "YC 曲库索引下载失败（HTTP $httpStatus），请稍后重试"
                else -> "YC 曲库索引下载中断，请检查网络后稍后重试"
            }
            Stage.VERIFY -> "YC 曲库索引校验失败，请稍后重试"
            Stage.SAVE -> "无法保存 YC 曲库索引，请检查存储空间后重试"
        }

    override val message: String get() = userMessage

    /** 日志用摘要：只含阶段、状态码、次数与异常类名。 */
    fun logSummary(): String =
        "stage=$stage http=$httpStatus retryable=$retryable attempts=$attempts cause=${causeType.ifEmpty { "-" }}"
}

/** 一次索引请求的响应；[body] 仅在 2xx 时非空。关闭时必须释放连接。 */
internal class YcIndexResponse(
    val code: Int,
    val contentLength: Long,
    val body: InputStream?,
    private val onClose: () -> Unit = {},
) : Closeable {
    override fun close() {
        try {
            body?.close()
        } finally {
            onClose()
        }
    }
}

internal fun interface YcIndexTransport {
    @Throws(IOException::class)
    fun open(url: String): YcIndexResponse
}

/** 正常 HTTP 下载，不附加任何鉴权以外的处理；非 2xx 直接返回状态码。 */
internal class HttpYcIndexTransport(private val userAgent: String) : YcIndexTransport {
    override fun open(url: String): YcIndexResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", userAgent)
            val code = conn.responseCode
            if (code !in 200..299) {
                runCatching { conn.errorStream?.close() }
                conn.disconnect()
                return YcIndexResponse(code, -1, null)
            }
            return YcIndexResponse(code, conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L, conn.inputStream) { conn.disconnect() }
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }
}

/**
 * 索引下载器：每次尝试都通过官方接口重新获取最新地址，
 * 遇到 HTTP 404/410、5xx 或临时网络错误时最多额外重试 [maxExtraAttempts] 次；
 * 401/403、地址为空、校验失败、写盘失败均不重试。
 * 只有完整下载、长度一致且 [verify] 解析成功后才原子替换 [target]，失败不触碰已有缓存。
 */
internal class YcIndexDownloader<T : Any>(
    private val resolveUrl: () -> String,
    private val transport: YcIndexTransport,
    private val verify: (File) -> T?,
    private val onProgress: (Int) -> Unit = {},
    private val maxExtraAttempts: Int = 1,
    private val retryDelayMs: Long = 1_500,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {

    fun download(target: File): T {
        var attempt = 0
        while (true) {
            attempt++
            try {
                return attemptOnce(target, attempt)
            } catch (e: YcIndexLoadException) {
                if (!e.retryable || attempt > maxExtraAttempts) throw e
            }
            try {
                sleeper(retryDelayMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw YcIndexLoadException(YcIndexLoadException.Stage.DOWNLOAD, 0, true, attempt, "InterruptedException")
            }
        }
    }

    private fun attemptOnce(target: File, attempt: Int): T {
        val url = try {
            resolveUrl().trim()
        } catch (e: IOException) {
            throw fail(YcIndexLoadException.Stage.ADDRESS, 0, true, attempt, e)
        }
        // 空地址：服务端未返回成功（可能是无权限），不重试
        if (url.isEmpty()) throw fail(YcIndexLoadException.Stage.ADDRESS, 0, false, attempt)
        val lower = url.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            throw fail(YcIndexLoadException.Stage.ADDRESS, 0, false, attempt)
        }

        val dir = target.absoluteFile.parentFile
        val tmp = try {
            dir?.mkdirs()
            File.createTempFile("yc-index-", ".tmp", dir)
        } catch (e: IOException) {
            throw fail(YcIndexLoadException.Stage.SAVE, 0, false, attempt, e)
        }
        try {
            fetch(url, tmp, attempt)
            val parsed: T? = try {
                verify(tmp)
            } catch (e: Exception) {
                throw fail(YcIndexLoadException.Stage.VERIFY, 0, false, attempt, e)
            }
            val loaded = parsed ?: throw fail(YcIndexLoadException.Stage.VERIFY, 0, false, attempt)
            if (!tmp.renameTo(target)) throw fail(YcIndexLoadException.Stage.SAVE, 0, false, attempt)
            return loaded
        } finally {
            tmp.delete()
        }
    }

    private fun fetch(url: String, tmp: File, attempt: Int) {
        try {
            transport.open(url).use { resp ->
                val code = resp.code
                if (code !in 200..299) throw fail(YcIndexLoadException.Stage.DOWNLOAD, code, isRetryableStatus(code), attempt)
                val input = resp.body ?: throw fail(YcIndexLoadException.Stage.DOWNLOAD, code, true, attempt)
                val total = resp.contentLength
                var downloaded = 0L
                var reported = -1
                try {
                    FileOutputStream(tmp).use { out ->
                        val buffer = ByteArray(1 shl 18)
                        while (true) {
                            val count = try {
                                input.read(buffer)
                            } catch (e: IOException) {
                                throw fail(YcIndexLoadException.Stage.DOWNLOAD, 0, true, attempt, e)
                            }
                            if (count == -1) break
                            out.write(buffer, 0, count)
                            downloaded += count
                            if (total > 0) {
                                val progress = ((downloaded * 100) / total).toInt().coerceIn(0, 99)
                                if (progress != reported) {
                                    reported = progress
                                    onProgress(progress)
                                }
                            }
                        }
                        out.fd.sync()
                    }
                } catch (e: IOException) {
                    throw fail(YcIndexLoadException.Stage.SAVE, 0, false, attempt, e)
                }
                // 长度不符视为传输中断（临时网络错误），可重新获取地址重试
                if ((total >= 0 && total != downloaded) || downloaded == 0L) {
                    throw fail(YcIndexLoadException.Stage.DOWNLOAD, code, true, attempt, causeType = "IncompleteBody")
                }
            }
        } catch (e: YcIndexLoadException) {
            throw e
        } catch (e: IOException) {
            throw fail(YcIndexLoadException.Stage.DOWNLOAD, 0, true, attempt, e)
        }
    }

    private fun fail(
        stage: YcIndexLoadException.Stage,
        status: Int,
        retryable: Boolean,
        attempt: Int,
        cause: Throwable? = null,
        causeType: String = cause?.javaClass?.simpleName.orEmpty(),
    ) = YcIndexLoadException(stage, status, retryable, attempt, causeType)

    companion object {
        /** 404/410：直链过期或索引已轮换；408/5xx：服务端临时故障。401/403/429 等不自动重试。 */
        fun isRetryableStatus(code: Int): Boolean =
            code == 404 || code == 410 || code == 408 || code == 500 || code == 502 || code == 503 || code == 504
    }
}
