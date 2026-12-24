package com.local.ktv

internal class MissingSongAddress : java.io.IOException("歌源暂未返回下载地址，请稍后重试")

/** 已登录但地址为空时先同步队列，仍为空才恢复会话。其他异常直接返回调用方。 */
internal fun <T> resolveDownloadAddress(
    notifyOrder: () -> Unit,
    relogin: () -> Unit,
    request: () -> T,
): T {
    try {
        return request()
    } catch (_: MissingSongAddress) {
        notifyOrder()
    }
    try {
        return request()
    } catch (_: MissingSongAddress) {
        relogin()
        notifyOrder()
    }
    return request()
}

internal fun downloadOrders(queue: List<String>, active: List<String>, number: String): List<String> {
    val orders = queue.filter { it.matches(Regex("\\d{1,16}")) }.toMutableList()
    for (item in active + number) {
        if (item !in orders && item.matches(Regex("\\d{1,16}"))) orders.add(item)
    }
    return orders
}

/** 媒体错误响应只用于判断是否为明确的临时链接过期，不保留、不输出原文。 */
internal object MediaErrorSignal {
    const val BODY_LIMIT = 4096
    private val expired = Regex(
        """\b(?:url|link|request)\s*(?:(?:has|is)\s+)?expired\b(?!["']?\s*[:=])""",
        RegexOption.IGNORE_CASE,
    )

    fun isExpired(text: String?): Boolean =
        !text.isNullOrEmpty() && expired.containsMatchIn(text)

    /** 分段读取有界错误体（网络可能把正文拆成多次到达），读失败时按已读部分判断。 */
    fun readExpired(input: java.io.InputStream?, limit: Int = BODY_LIMIT): Boolean {
        if (input == null) return false
        val data = ByteArray(limit)
        var size = 0
        try {
            input.use {
                while (size < limit) {
                    val count = it.read(data, size, limit - size)
                    if (count <= 0) break
                    size += count
                }
            }
        } catch (_: java.io.IOException) {
        }
        return size > 0 && isExpired(String(data, 0, size, Charsets.UTF_8))
    }
}

/** 媒体地址被拒绝或恢复次数用尽：已下载的分段和断点保留，不自动继续。 */
internal class MediaAccessRejected(message: String) : java.io.IOException(message)

internal fun mediaRejectionReason(code: Int, expired: Boolean): String = when {
    code == 403 && expired -> "下载链接多次过期，自动刷新已达上限，请稍后手动重试"
    code == 403 -> "媒体服务器拒绝访问（HTTP 403），请确认账号权限后手动重试"
    code == 401 -> "媒体服务器要求重新授权（HTTP 401），请重新登录后手动重试"
    else -> "媒体服务器返回异常状态（HTTP $code），请稍后手动重试"
}

/**
 * 每首歌的有界恢复，仅处理明确的临时链接过期（HTTP 403 + expired 信号）。
 * 并发分片用 [generation] 去重：同一代地址上多个分片同时过期只刷新一次。
 */
internal class IgebaDownloadRecovery(
    private val notifyOrder: () -> Unit,
    private val refreshAddress: () -> Unit,
    private val relogin: () -> Unit,
    private val cancelled: () -> Boolean = { false },
) {
    private val lock = Any()
    private var attempts = 0
    @Volatile var generation = 0
        private set

    private fun checkCancelled() {
        if (cancelled()) throw java.io.IOException("下载已暂停")
    }

    /**
     * 返回 true 表示本次调用已刷新地址；false 表示 [seen] 代地址已被其他分片刷新，直接用新地址重试。
     * 普通 403/授权拒绝/其他状态或次数用尽时抛出 [MediaAccessRejected]。
     */
    fun recover(code: Int, expired: Boolean, seen: Int = generation): Boolean = synchronized(lock) {
        checkCancelled()
        if (code != 403 || !expired) throw MediaAccessRejected(mediaRejectionReason(code, expired))
        if (seen != generation) return false
        if (attempts >= MAX_ATTEMPTS) {
            throw MediaAccessRejected(mediaRejectionReason(code, expired))
        }
        attempts++
        if (attempts == MAX_ATTEMPTS) relogin()
        checkCancelled()
        if (attempts == 1 || attempts == MAX_ATTEMPTS) notifyOrder()
        checkCancelled()
        refreshAddress()
        generation++
        checkCancelled()
        true
    }

    companion object { const val MAX_ATTEMPTS = 3 }
}
