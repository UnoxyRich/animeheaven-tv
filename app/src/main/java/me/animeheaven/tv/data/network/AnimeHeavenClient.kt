package me.animeheaven.tv.data.network

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import me.animeheaven.tv.data.parser.AnimeHeavenParser
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.http2.StreamResetException

/**
 * Suspends until the OkHttp [Call] completes and immediately cancels the underlying socket
 * if the calling coroutine is cancelled (e.g. rapid Search typing, D-pad focus changes, or player exit).
 */
suspend fun OkHttpClient.awaitResponse(request: Request): Response =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                cont.resume(response) { _, undelivered, _ -> undelivered.close() }
            }
        })
    }

/** Read and close the response while the Call's cancellation hook is still registered. */
internal suspend fun <T> OkHttpClient.readResponse(request: Request, read: (Response) -> T): T =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val value = response.use {
                        if (!cont.isActive) return
                        read(it)
                    }
                    cont.resume(value)
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            }
        })
    }

class AnimeHeavenClient(
    val okHttpClient: OkHttpClient = defaultOkHttpClient(),
    private val networkPolicy: NetworkPolicy? = null,
    private val retryBackoffMs: LongArray = DEFAULT_RETRY_BACKOFF_MS
) {
    private class RetryableHttpException(val code: Int, message: String) : IOException(message)

    private val noRedirectClientLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        okHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
    private val noRedirectClient: OkHttpClient by noRedirectClientLazy

    fun evictIdleConnections() {
        runCatching { okHttpClient.connectionPool.evictAll() }
        if (noRedirectClientLazy.isInitialized()) {
            runCatching { noRedirectClient.connectionPool.evictAll() }
        }
    }

    suspend fun fetchHtml(relativePath: String): String {
        val url = SITE.resolve(relativePath)?.takeIf { it.isSiteUrl() }
            ?: throw IOException("Invalid AnimeHeaven page URL")
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        return executeForBody(request, isGate = false)
    }

    suspend fun fetchFastSearch(query: String): String {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val request = Request.Builder()
            .url("$BASE_URL/fastsearch.php?xhr=1&s=$encoded")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "$BASE_URL/")
            .header("X-Requested-With", "XMLHttpRequest")
            .build()

        return executeForBody(request, isGate = false)
    }

    suspend fun fetchRandomAnimeId(): String {
        val request = Request.Builder()
            .url("$BASE_URL/random.php")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "$BASE_URL/")
            .build()

        return executeWithRetry(isGate = false) {
            noRedirectClient.awaitResponse(request).use { response ->
                val location = response.header("Location")
                val fromLocation = location?.let { AnimeHeavenParser.extractAnimeId(it) }
                if (!fromLocation.isNullOrBlank()) {
                    return@executeWithRetry fromLocation
                }
                if (response.code in RETRYABLE_HTTP_CODES) {
                    throw RetryableHttpException(response.code, "HTTP ${response.code} for ${request.url}")
                }
            }

            // Fallback in case server returned HTML or followed internally
            okHttpClient.awaitResponse(request).use { response ->
                if (!response.isSuccessful && response.code in RETRYABLE_HTTP_CODES) {
                    throw RetryableHttpException(response.code, "HTTP ${response.code} for ${request.url}")
                }
                val finalId = AnimeHeavenParser.extractAnimeId(response.request.url.toString())
                if (!finalId.isNullOrBlank()) {
                    return@executeWithRetry finalId
                }
                throw IOException("Unable to resolve random anime ID")
            }
        }
    }

    suspend fun fetchGateHtml(episodeKey: String, animeId: String?): String {
        require(EPISODE_KEY.matches(episodeKey)) { "Invalid episode key" }
        val referer = if (!animeId.isNullOrBlank()) {
            "$BASE_URL/anime.php?$animeId"
        } else {
            "$BASE_URL/"
        }
        val request = Request.Builder()
            .url("$BASE_URL/gate.php")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Cookie", "key=$episodeKey")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()

        return executeForBody(request, isGate = true)
    }

    private suspend fun executeForBody(request: Request, isGate: Boolean): String =
        executeWithRetry(isGate = isGate) {
            executeForBodyOnce(request)
        }

    private suspend fun executeForBodyOnce(request: Request): String {
        var current = request
        repeat(6) {
            val result = noRedirectClient.readResponse(current) { resp ->
                if (resp.isRedirect) {
                    val url = resp.header("Location")?.let(current.url::resolve)
                        ?.takeIf { it.isSiteUrl() }
                        ?: throw IOException("Invalid AnimeHeaven redirect")
                    return@readResponse url to null
                }
                if (!resp.isSuccessful) {
                    if (resp.code in RETRYABLE_HTTP_CODES) {
                        throw RetryableHttpException(resp.code, "HTTP ${resp.code} for ${current.url}")
                    }
                    throw IOException("HTTP ${resp.code} for ${current.url}")
                }
                null to (resp.body?.string() ?: throw IOException("Empty response body"))
            }
            result.second?.let { return it }
            current = current.newBuilder().url(checkNotNull(result.first)).build()
        }
        throw IOException("Too many AnimeHeaven redirects")
    }

    private suspend fun <T> executeWithRetry(isGate: Boolean, block: suspend () -> T): T {
        val onlineWaitMs = if (isGate) GATE_ONLINE_WAIT_MS else DEFAULT_ONLINE_WAIT_MS
        if (networkPolicy?.isInHandoffOrOffline == true) {
            if (networkPolicy.awaitOnline(onlineWaitMs)) {
                evictIdleConnections()
            }
        }
        var lastError: IOException? = null
        for (attempt in 0 until MAX_RETRY_ATTEMPTS) {
            try {
                return block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: IOException) {
                lastError = err
                if (!isTransientFailure(err) || attempt + 1 >= MAX_RETRY_ATTEMPTS) {
                    throw err
                }
                val policy = networkPolicy
                if (policy != null && policy.isInHandoffOrOffline) {
                    if (policy.awaitOnline(onlineWaitMs)) {
                        evictIdleConnections()
                        continue
                    }
                }
                val backoffMs = retryBackoffMs.getOrElse(attempt) {
                    retryBackoffMs.lastOrNull() ?: 1_500L
                }
                if (policy != null && backoffMs > 0L) {
                    val recoveredEarly = withTimeoutOrNull(backoffMs) {
                        policy.transitions.first { it.cameOnline || it.routeChanged }
                        true
                    } ?: false
                    if (recoveredEarly) {
                        evictIdleConnections()
                        continue
                    }
                } else if (backoffMs > 0L) {
                    delay(backoffMs)
                }
                if (err !is RetryableHttpException) {
                    evictIdleConnections()
                }
            }
        }
        throw lastError ?: IOException("Request failed")
    }

    companion object {
        const val BASE_URL = "https://animeheaven.me"
        private val SITE = BASE_URL.toHttpUrl()
        internal val EPISODE_KEY = Regex("[a-zA-Z0-9_-]+")
        private val RETRYABLE_HTTP_CODES = setOf(408, 429, 502, 503, 504)
        private val DEFAULT_RETRY_BACKOFF_MS = longArrayOf(250L, 700L, 1_500L)
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val DEFAULT_ONLINE_WAIT_MS = 6_000L
        private const val GATE_ONLINE_WAIT_MS = 10_000L

        internal fun isTransientFailure(err: IOException): Boolean {
            if (err is RetryableHttpException) return true
            var cur: Throwable? = err
            while (cur != null) {
                if (cur is UnknownHostException ||
                    cur is ConnectException ||
                    cur is SocketException ||
                    cur is SocketTimeoutException ||
                    cur is EOFException ||
                    cur is SSLException ||
                    cur is StreamResetException ||
                    cur is InterruptedIOException
                ) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        private fun HttpUrl.isSiteUrl(): Boolean =
            scheme == SITE.scheme && host == SITE.host && port == SITE.port &&
                username.isEmpty() && password.isEmpty()

        const val USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        fun defaultOkHttpClient(dns: CachedDns = CachedDns()): OkHttpClient {
            val dispatcher = Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 12
            }
            return OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .dns(dns)
                .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
                .pingInterval(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(12, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val original = chain.request()
                    val req = if (original.header("User-Agent") == null) {
                        original.newBuilder()
                            .header("User-Agent", USER_AGENT)
                            .build()
                    } else {
                        original
                    }
                    chain.proceed(req)
                }
                .build()
        }
    }
}
