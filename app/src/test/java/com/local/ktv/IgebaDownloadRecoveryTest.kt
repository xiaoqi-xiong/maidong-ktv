package com.local.ktv

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class IgebaDownloadRecoveryTest {
    @Test fun emptyAddressRequiresOneOrderBeforeRetry() {
        var notified = false
        val address = resolveDownloadAddress({ notified = true }, { fail() }) {
            if (!notified) throw MissingSongAddress()
            "ok"
        }
        assertEquals("ok", address)
    }

    @Test fun staleSessionResyncsAfterLogin() {
        val events = mutableListOf<String>()
        val result = resolveDownloadAddress({ events.add("order") }, { events.add("login") }) {
            events.add("address")
            if (events.size < 6) throw MissingSongAddress()
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf("address", "order", "address", "login", "order", "address"), events)
    }

    @Test fun emptyAddressStopsAfterOneLogin() {
        var attempts = 0
        try {
            resolveDownloadAddress<String>({}, {}) {
                attempts++
                throw MissingSongAddress()
            }
        } catch (_: MissingSongAddress) {
            assertEquals(3, attempts)
            return
        }
        fail()
    }

    @Test fun ordinaryErrorsDoNotSyncQueue() {
        try {
            resolveDownloadAddress({ fail() }, { fail() }) { throw IOException("拒绝") }
        } catch (error: IOException) {
            assertEquals("拒绝", error.message)
        }
    }

    @Test fun preserveQueueAndConcurrentDownloads() {
        assertEquals(listOf("01", "01", "2", "3", "4"),
            downloadOrders(listOf("01", "01", "bad"), listOf("2", "01", "3"), "4"))
    }
    @Test fun expiredUrlsRefreshTwiceThenReloginOnceAndStop() {
        val events = mutableListOf<String>()
        val recovery = IgebaDownloadRecovery({ events.add("order") },
            { events.add("address") }, { events.add("login") })
        repeat(3) { assertTrue(recovery.recover(403, true)) }
        repeat(10) {
            val error = assertThrows(MediaAccessRejected::class.java) { recovery.recover(403, true) }
            assertTrue(error.message!!.contains("手动重试"))
            assertTrue(error.message!!.contains("上限"))
        }
        assertEquals(listOf("order", "address", "address", "login", "order", "address"), events)
        assertEquals(3, recovery.generation)
    }

    @Test fun unrelatedErrorsNeverTriggerLoginOrConsumeRecovery() {
        var logins = 0
        var addresses = 0
        val recovery = IgebaDownloadRecovery({}, { addresses++ }, { logins++ })
        for (error in listOf(403 to false, 401 to true, 429 to true, 500 to true)) {
            val rejected = assertThrows(MediaAccessRejected::class.java) { recovery.recover(error.first, error.second) }
            assertTrue(rejected.message!!.contains("HTTP " + error.first))
            assertTrue(rejected.message!!.contains("手动重试"))
        }
        assertEquals(0, logins)
        assertEquals(0, addresses)
        assertEquals(0, recovery.generation)
        assertTrue(recovery.recover(403, true))
        assertEquals(1, addresses)
        assertEquals(0, logins)
    }

    @Test fun ordinaryForbiddenIsReportedInChineseAndNeverTreatedAsExpired() {
        val recovery = IgebaDownloadRecovery({ fail() }, { fail() }, { fail() })
        val error = assertThrows(MediaAccessRejected::class.java) { recovery.recover(403, false) }
        assertTrue(error.message!!.contains("HTTP 403"))
        assertTrue(error.message!!.contains("拒绝访问"))
        for (text in listOf("Forbidden", "AccessDenied", "授权已拒绝", "URL not expired", "unexpired", "expiredate",
            "Account expired", "subscription expired", "Token expired", "expired=false", "urlExpired=false",
            "{\"URLExpired\":false}", "access forbidden", "", null)) {
            assertFalse(text.toString(), MediaErrorSignal.isExpired(text))
        }
        for (text in listOf("URL Expired", "Request has expired", "<Message>URLExpired</Message>")) {
            assertTrue(text, MediaErrorSignal.isExpired(text))
        }
    }

    @Test fun failedReloginNeverFetchesAnotherAddressOrLoops() {
        var logins = 0
        var addresses = 0
        val recovery = IgebaDownloadRecovery({}, { addresses++ }, {
            logins++
            throw IOException("登录失败")
        })
        repeat(2) { assertTrue(recovery.recover(403, true)) }
        assertThrows(IOException::class.java) { recovery.recover(403, true) }
        assertThrows(MediaAccessRejected::class.java) { recovery.recover(403, true) }
        assertEquals(1, logins)
        assertEquals(2, addresses)
    }

    /** 模拟网络把错误体拆成很小的分段到达，过期标记位于 512 字节之后且跨分段。 */
    private class Trickle(private val data: ByteArray, private val step: Int, private val failAt: Int = Int.MAX_VALUE) :
        java.io.InputStream() {
        var at = 0
        var closed = false
        override fun read(): Int = if (at >= data.size) -1 else data[at++].toInt() and 0xff
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at >= failAt) throw IOException("连接中断")
            if (at >= data.size) return -1
            val n = minOf(step, len, data.size - at)
            System.arraycopy(data, at, b, off, n)
            at += n
            return n
        }
        override fun close() { closed = true }
    }

    @Test fun segmentedErrorBodyKeepsExplicitExpiredSignal() {
        val body = ("x".repeat(700) + "<Message>URL Expired</Message>").toByteArray()
        val stream = Trickle(body, 7)
        assertTrue(MediaErrorSignal.readExpired(stream))
        assertTrue(stream.closed)
        assertTrue(MediaErrorSignal.readExpired(Trickle("Request has expired".toByteArray(), 1)))
        assertFalse(MediaErrorSignal.readExpired(Trickle("x".repeat(700).toByteArray() + "Forbidden".toByteArray(), 3)))
        assertFalse(MediaErrorSignal.readExpired(null))
        // 读取上限之外的内容不参与判断，正文不会无界读取。
        val beyond = Trickle(("y".repeat(MediaErrorSignal.BODY_LIMIT) + " expired").toByteArray(), 512)
        assertFalse(MediaErrorSignal.readExpired(beyond))
        assertEquals(MediaErrorSignal.BODY_LIMIT, beyond.at)
        // 中途断开时按已读部分判断，不抛出。
        assertTrue(MediaErrorSignal.readExpired(Trickle("URL expired; more".toByteArray(), 4, failAt = 12)))
        assertFalse(MediaErrorSignal.readExpired(Trickle("URL expired".toByteArray(), 4, failAt = 4)))
    }

    @Test fun concurrentExpiredRangesRefreshOnlyOnce() {
        val refreshes = java.util.concurrent.atomic.AtomicInteger()
        val logins = java.util.concurrent.atomic.AtomicInteger()
        val recovery = IgebaDownloadRecovery({}, {
            refreshes.incrementAndGet()
        }, { logins.incrementAndGet() })
        val seen = recovery.generation
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val results = (1..8).map { pool.submit<Boolean> { start.await(); recovery.recover(403, true, seen) } }
            start.countDown()
            val refreshed = results.map { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(1, refreshed.count { it })
            assertEquals(1, refreshes.get())
            assertEquals(0, logins.get())
            assertEquals(1, recovery.generation)
        } finally { pool.shutdownNow() }
        // 只消耗了一次恢复，后续仍可按新一代地址继续恢复两次。
        assertTrue(recovery.recover(403, true))
        assertTrue(recovery.recover(403, true))
        assertThrows(MediaAccessRejected::class.java) { recovery.recover(403, true) }
        assertEquals(3, refreshes.get())
        assertEquals(1, logins.get())
    }

    @Test fun ordinaryForbiddenStopsEvenIfAnotherWorkerHasRefreshed() {
        var addresses = 0
        val recovery = IgebaDownloadRecovery({}, { addresses++ }, { fail() })
        assertTrue(recovery.recover(403, true, 0))
        assertThrows(MediaAccessRejected::class.java) { recovery.recover(403, false, 0) }
        assertEquals(1, addresses)
        assertThrows(MediaAccessRejected::class.java) { recovery.recover(403, false, 1) }
    }

    @Test fun rejectionAfterTwoMiBLeavesOnlyTheCommittedPrefix() {
        val chunk = 2 * 1024 * 1024
        val prefix = 64 + chunk
        val ranges = java.util.concurrent.Executors.newFixedThreadPool(2)
        val partial = java.io.ByteArrayOutputStream().apply { write(ByteArray(64)) }
        val recovery = IgebaDownloadRecovery({ fail() }, { fail() }, { fail() })
        try {
            val error = assertThrows(MediaAccessRejected::class.java) {
                OrderedRangePrefetch.transfer(64L, prefix + 8192L, chunk, ranges, { false },
                    { start, stop ->
                        if (start == prefix.toLong()) {
                            val expired = MediaErrorSignal.readExpired("Forbidden".byteInputStream())
                            recovery.recover(403, expired)
                        }
                        ByteArray((stop - start).toInt()) { 42 }
                    },
                    { start, _, data ->
                        assertEquals(start, partial.size().toLong())
                        partial.write(data)
                    })
            }
            assertTrue(error.message!!.contains("拒绝访问"))
            assertEquals(2_097_216, partial.size())
            assertEquals(0, recovery.generation)
        } finally {
            ranges.shutdownNow()
        }
    }

    @Test fun cancellationStopsRecoveryWithoutRefreshing() {
        var cancelled = false
        var addresses = 0
        val recovery = IgebaDownloadRecovery({ cancelled = true }, { addresses++ }, { fail() }, { cancelled })
        val paused = assertThrows(IOException::class.java) { recovery.recover(403, true) }
        assertEquals("下载已暂停", paused.message)
        assertEquals(0, addresses)
        assertEquals(0, recovery.generation)
        assertThrows(IOException::class.java) { recovery.recover(403, true) }
        assertEquals(0, addresses)
    }
}
