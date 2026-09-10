/*
 * DSH T-remote: Android remote client for DeepSeek Harness
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dsh.t.remote.dsh


import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private fun defaultLoopbackBootstrapClient(): OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .followRedirects(false)
    .followSslRedirects(false)
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS)
    .build()

/**
 * One Host's browser-session exchange for the rc.1 Connection carrier.
 *
 * The server launch token is accepted only by a root GET.  The resulting cookie is retained as
 * an in-memory name/value pair and is intentionally scoped to this instance's forwarded port.
 * The signing secret never crosses this boundary.
 */
class LoopbackDshAuthSession(
    internal val localPort: Int,
    authenticatedRootUrl: String,
    private val ioDispatcher: CoroutineDispatcher,
    client: OkHttpClient = defaultLoopbackBootstrapClient(),
) {
    private val launchToken = parseLaunchToken(authenticatedRootUrl)
    private val rootUrl = "http://127.0.0.1:$localPort/?token=$launchToken"
    private val bootstrapClient = client.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val exchangeMutex = Mutex()

    @Volatile
    private var cachedCookie: String? = null

    init {
        require(localPort in 1024..65535) { "localPort must be between 1024 and 65535" }
    }

    /**
     * Exchange the process launch token once and return the cached Cookie header value.
     *
     * No caller should retry the original RPC after a 401.  A new session is required for an
     * explicit later exchange.
     */
    suspend fun authenticate(): String {
        cachedCookie?.let { return it }
        return exchangeMutex.withLock {
            cachedCookie ?: exchangeOnce().also { cachedCookie = it }
        }
    }

    private suspend fun exchangeOnce(): String {
        val request = Request.Builder()
            .url(rootUrl)
            .get()
            .header("Connection", "close")
            .build()
        val response = execute(request)
        if (response.statusCode != HTTP_SEE_OTHER || response.location != "/") {
            throw IOException("DSH authentication exchange failed with HTTP ${response.statusCode}")
        }
        if (response.setCookies.size != 1) {
            throw IOException("DSH authentication exchange did not return one cookie")
        }
        return parseCookiePair(response.setCookies.single())
    }

    private suspend fun execute(request: Request): BootstrapResponse = withContext(ioDispatcher) {
        suspendCancellableCoroutine { continuation ->
            val call = bootstrapClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException("DSH authentication exchange transport failed"))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            if (!continuation.isActive) return
                            continuation.resume(
                                BootstrapResponse(
                                    statusCode = response.code,
                                    location = response.header("Location"),
                                    setCookies = response.headers.values("Set-Cookie"),
                                ),
                            )
                        }
                    }
                },
            )
        }
    }

    private data class BootstrapResponse(
        val statusCode: Int,
        val location: String?,
        val setCookies: List<String>,
    )

    private companion object {
        private const val HTTP_SEE_OTHER = 303
        private val TOKEN_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-"
        private val COOKIE_NAME_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!#$%&'*+-.^_`|~"

        fun parseLaunchToken(authenticatedRootUrl: String): String {
            val uri = try {
                URI(authenticatedRootUrl)
            } catch (_: Throwable) {
                throw IllegalArgumentException("DSH authenticated root URL is invalid")
            }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if ((scheme != "http" && scheme != "https") || uri.host == null || uri.userInfo != null || uri.rawFragment != null) {
                throw IllegalArgumentException("DSH authenticated root URL is invalid")
            }
            if (uri.rawPath != null && uri.rawPath != "" && uri.rawPath != "/") {
                throw IllegalArgumentException("DSH authenticated root URL is invalid")
            }
            val query = uri.rawQuery ?: throw IllegalArgumentException("DSH authenticated root URL is invalid")
            val separator = query.indexOf('=')
            if (separator <= 0 || query.indexOf('&') >= 0 || query.substring(0, separator) != "token") {
                throw IllegalArgumentException("DSH authenticated root URL is invalid")
            }
            val token = query.substring(separator + 1)
            if (token.isEmpty() || token.any { it !in TOKEN_CHARS }) {
                throw IllegalArgumentException("DSH authenticated root URL is invalid")
            }
            return token
        }

        fun parseCookiePair(setCookie: String): String {
            val pair = setCookie.substringBefore(';', missingDelimiterValue = "")
            val separator = pair.indexOf('=')
            if (separator <= 0) throw IOException("DSH authentication exchange returned an invalid cookie")
            val name = pair.substring(0, separator).trim()
            val value = pair.substring(separator + 1).trim()
            if (
                name.isEmpty() ||
                value.isEmpty() ||
                name.any { it !in COOKIE_NAME_CHARS } ||
                value.any { it == '\r' || it == '\n' || it == ';' || it == ',' || it.isWhitespace() }
            ) {
                throw IOException("DSH authentication exchange returned an invalid cookie")
            }
            return "$name=$value"
        }
    }
}

/** Add a session cookie without permitting callers to supply a different host credential. */
internal suspend fun loopbackAuthHeaders(
    headers: Map<String, String>,
    allowedHeaders: Set<String>,
    authSession: LoopbackDshAuthSession?,
): Map<String, String> {
    val acceptedHeaders = if (authSession == null) allowedHeaders else allowedHeaders + "cookie"
    require(headers.keys.all { it.lowercase(Locale.ROOT) in acceptedHeaders }) {
        "DSH transport header is not allowed"
    }
    headers.forEach { (_, value) ->
        require(!value.contains('\r') && !value.contains('\n')) {
            "DSH transport header value is invalid"
        }
    }
    if (authSession == null) return headers

    val cookie = authSession.authenticate()
    val suppliedCookies = headers.filterKeys { it.equals("cookie", ignoreCase = true) }.values
    require(suppliedCookies.all { it == cookie }) {
        "DSH auth cookie is managed by the transport"
    }
    return LinkedHashMap<String, String>(headers.size + 1).apply {
        headers.forEach { (name, value) ->
            if (!name.equals("cookie", ignoreCase = true)) put(name, value)
        }
        put("Cookie", cookie)
    }
}
