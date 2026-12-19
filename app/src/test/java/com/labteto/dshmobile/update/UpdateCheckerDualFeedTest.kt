package com.labteto.dshmobile.update

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies parallel domestic-mirror + GitHub racing, short grace-window cancellation on blocked
 * networks, and symmetric download fallback attachment without real network I/O.
 */
class UpdateCheckerDualFeedTest {

    private fun releaseJson(version: String, apkUrl: String, sumsUrl: String? = null): String {
        val assets = buildList {
            add("""{"name":"app-release.apk","browser_download_url":"$apkUrl","size":56704230}""")
            if (sumsUrl != null) {
                add("""{"name":"SHA256SUMS.txt","browser_download_url":"$sumsUrl","size":82}""")
            }
        }.joinToString(",")
        return """{"tag_name":"v$version","html_url":"https://gitee.com/catcatchcatast/dsh-t-remote-android/releases/tag/v$version","body":"Release $version","assets":[$assets]}"""
    }

    private fun stubClient(
        seenUrls: MutableList<String>,
        handler: (String) -> Pair<Int, String>?,
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val url = chain.request().url.toString()
            seenUrls.add(url)
            val result = handler(url) ?: throw IOException("simulated unreachable: $url")
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(result.first)
                .message("OK")
                .body(result.second.toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    private fun dualSource(): UpdateFeedSource = object : UpdateFeedSource {
        override fun current(): UpdateFeed = UpdateFeed.Mirror
        override fun candidates(): List<UpdateFeed> = UpdateFeed.DefaultCandidates
        override fun downloadPolicy(): DownloadHostPolicy = DownloadHostPolicy.Default
    }

    @Test
    fun `domestic mirror wins immediately even when GitHub hangs on a blocked network`() = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val client = stubClient(seen) { url ->
            when {
                url.startsWith("https://catcatchcatast.cn/") -> 200 to releaseJson(
                    "0.25.5",
                    "https://catcatchcatast.cn/dsh-mobile/v0.25.5/app-release.apk",
                    "https://catcatchcatast.cn/dsh-mobile/v0.25.5/SHA256SUMS.txt",
                )
                else -> {
                    Thread.sleep(4_000)
                    null
                }
            }
        }
        val checker = UpdateChecker(client, hostsStore = stubHostsStore(), feeds = dualSource()).apply {
            secondaryGraceMs = 200L
            upToDateGraceMs = 250L
        }
        val start = System.currentTimeMillis()
        val outcome = checker.checkNow("0.25.4")
        val elapsed = System.currentTimeMillis() - start

        assertTrue("Expected fast return without waiting on blocked GitHub, took ${elapsed}ms", elapsed < 1_000L)
        assertTrue(outcome is UpdateChecker.CheckOutcome.Available)
        val avail = (outcome as UpdateChecker.CheckOutcome.Available).update
        assertEquals("0.25.5", avail.version)
        assertEquals("0.25.5", checker.latest.value?.version)
        assertEquals("Popup must stay silent until APK finishes downloading and verifying", null, checker.available.value)
        checker.offer(avail)
        assertEquals("0.25.5", checker.available.value?.version)
        assertEquals("https://catcatchcatast.cn/dsh-mobile/v0.25.5/app-release.apk", avail.apk?.url)
        assertEquals(
            "https://github.com/catcatchcatast/dsh-t-remote-android/releases/download/v0.25.5/app-release.apk",
            avail.fallbackApk?.url,
        )
    }

    @Test
    fun `UpToDate returns after short grace window instead of waiting on blocked GitHub`() = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val client = stubClient(seen) { url ->
            when {
                url.startsWith("https://catcatchcatast.cn/") -> 200 to releaseJson(
                    "0.25.4",
                    "https://catcatchcatast.cn/dsh-mobile/v0.25.4/app-release.apk",
                )
                else -> {
                    Thread.sleep(4_000)
                    null
                }
            }
        }
        val checker = UpdateChecker(client, hostsStore = stubHostsStore(), feeds = dualSource()).apply {
            secondaryGraceMs = 200L
            upToDateGraceMs = 250L
        }
        val start = System.currentTimeMillis()
        val outcome = checker.checkNow("0.25.4")
        val elapsed = System.currentTimeMillis() - start

        assertTrue("Expected UpToDate within grace window, took ${elapsed}ms", elapsed < 1_200L)
        assertEquals(UpdateChecker.CheckOutcome.UpToDate("0.25.4"), outcome)
    }

    @Test
    fun `falls back quickly to GitHub when domestic mirror hangs or is unreachable`() = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val client = stubClient(seen) { url ->
            when {
                url.startsWith("https://catcatchcatast.cn/") -> {
                    Thread.sleep(4_000)
                    null
                }
                url.startsWith("https://api.github.com/") -> 200 to releaseJson(
                    "0.25.5",
                    "https://github.com/catcatchcatast/dsh-t-remote-android/releases/download/v0.25.5/app-release.apk",
                )
                else -> null
            }
        }
        val checker = UpdateChecker(client, hostsStore = stubHostsStore(), feeds = dualSource()).apply {
            secondaryGraceMs = 200L
            upToDateGraceMs = 250L
        }
        val start = System.currentTimeMillis()
        val outcome = checker.checkNow("0.25.4")
        val elapsed = System.currentTimeMillis() - start

        assertTrue("Expected fast failover to GitHub, took ${elapsed}ms", elapsed < 1_200L)
        assertTrue(outcome is UpdateChecker.CheckOutcome.Available)
        val avail = (outcome as UpdateChecker.CheckOutcome.Available).update
        assertEquals("0.25.5", avail.version)
        assertTrue(avail.apk?.url.orEmpty().startsWith("https://github.com/"))
        assertEquals("https://catcatchcatast.cn/dsh-mobile/v0.25.5/app-release.apk", avail.fallbackApk?.url)
    }

    @Test
    fun `GitHub wins if it is ahead of mirror within the grace window`() = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val client = stubClient(seen) { url ->
            when {
                url.startsWith("https://catcatchcatast.cn/") -> 200 to releaseJson(
                    "0.25.4",
                    "https://catcatchcatast.cn/dsh-mobile/v0.25.4/app-release.apk",
                )
                url.startsWith("https://api.github.com/") -> 200 to releaseJson(
                    "0.25.5",
                    "https://github.com/catcatchcatast/dsh-t-remote-android/releases/download/v0.25.5/app-release.apk",
                )
                else -> null
            }
        }
        val checker = UpdateChecker(client, hostsStore = stubHostsStore(), feeds = dualSource()).apply {
            secondaryGraceMs = 200L
            upToDateGraceMs = 500L
        }
        val outcome = checker.checkNow("0.25.4")
        assertTrue(outcome is UpdateChecker.CheckOutcome.Available)
        assertEquals("0.25.5", (outcome as UpdateChecker.CheckOutcome.Available).update.version)
    }

    @Test
    fun `reports Unreachable only when every feed fails`() = runBlocking {
        val seen = CopyOnWriteArrayList<String>()
        val client = stubClient(seen) { null }
        val checker = UpdateChecker(client, hostsStore = stubHostsStore(), feeds = dualSource())
        assertEquals(UpdateChecker.CheckOutcome.Unreachable, checker.checkNow("0.25.4"))
        assertEquals(2, seen.size)
    }

    private fun stubHostsStore(): com.labteto.dshmobile.connection.HostsStore {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val f = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, com.labteto.dshmobile.connection.HostsStore::class.java)
            as com.labteto.dshmobile.connection.HostsStore
    }
}
