package org.jellyfin.mobile.app

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException

private const val WEB_UI_CACHE_BYTES = 100L * 1024 * 1024
private const val HASHED_ASSET_MAX_AGE = 60L * 60 * 24 * 30
private const val OTHER_ASSET_MAX_AGE = 60L * 5

/**
 * Serves the WebView's requests to a protected server through OkHttp (the WebView can't add headers itself).
 * Static web UI files are kept in a disk cache so the app opens quickly on a bad connection and can show
 * its interface when the server is temporarily unreachable.
 */
class WebViewProxy(
    context: Context,
    private val customHeaders: CustomHeaders,
    baseClient: OkHttpClient,
) {
    private val startUrls = context.getSharedPreferences("tunnelfin_web_ui", Context.MODE_PRIVATE)

    private val client: OkHttpClient = baseClient.newBuilder()
        .cache(Cache(File(context.cacheDir, "web_ui"), WEB_UI_CACHE_BYTES))
        .followRedirects(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.isSuccessful && isCacheableAsset(chain.request().url)) {
                response.newBuilder()
                    .removeHeader("Pragma")
                    .header("Cache-Control", "public, max-age=${maxAgeFor(chain.request().url)}")
                    .build()
            } else {
                response
            }
        }
        .build()

    private val resolveClient: OkHttpClient = baseClient.newBuilder().build()

    /** True when [host] has a profile, so requests to it need to go through the proxy. */
    fun handles(host: String?): Boolean = customHeaders.appliesTo(host)

    /**
     * Performs one authenticated request to find the final URL of [serverUrl] (the WebView can't follow redirects
     * for requests we proxy). Falls back to the last known address when the server can't be reached.
     */
    suspend fun resolveStartUrl(serverUrl: String): String {
        val url = serverUrl.toHttpUrlOrNull() ?: return serverUrl
        if (!handles(url.host)) return serverUrl

        return withContext(Dispatchers.IO) {
            val cookieManager = CookieManager.getInstance()
            val cookieClient = resolveClient.newBuilder()
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    response.headers("Set-Cookie").forEach { cookie ->
                        cookieManager.setCookie(chain.request().url.toString(), cookie)
                    }
                    response
                }
                .build()

            try {
                cookieClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    cookieManager.flush()
                    response.request.url.toString().also { resolved ->
                        startUrls.edit { putString(url.host, resolved) }
                    }
                }
            } catch (e: IOException) {
                Timber.w(e, "Could not reach %s, using last known start address", url.host)
                startUrls.getString(url.host, null) ?: serverUrl
            }
        }
    }

    /** Forwards a WebView GET request through OkHttp, adding the profile's headers. Null if it can't be proxied. */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val url = request.url.toString()
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        if (!handles(httpUrl.host)) return null

        val cookieManager = CookieManager.getInstance()
        val builder = Request.Builder().url(httpUrl).apply {
            request.requestHeaders.forEach { (name, value) ->
                // Let OkHttp negotiate (and transparently decode) compression itself
                if (!name.equals("Accept-Encoding", true) && !name.equals("Cookie", true)) header(name, value)
            }
            cookieManager.getCookie(url)?.let { header("Cookie", it) }
        }

        val isRange = request.requestHeaders.keys.any { it.equals("Range", true) }
        val response = try {
            client.newCall(builder.build()).execute()
        } catch (e: IOException) {
            // Offline: show the cached web UI if we have it
            if (!isCacheableAsset(httpUrl) || isRange) {
                Timber.w(e, "Failed to proxy %s", httpUrl.encodedPath)
                return null
            }
            try {
                client.newCall(builder.cacheControl(CacheControl.FORCE_CACHE).build()).execute()
            } catch (cacheMiss: IOException) {
                Timber.w(cacheMiss, "No cached copy of %s", httpUrl.encodedPath)
                return null
            }
        }
        return toWebResponse(response, url, cookieManager)
    }

    private fun toWebResponse(response: Response, url: String, cookieManager: CookieManager): WebResourceResponse? {
        response.headers("Set-Cookie").forEach { cookieManager.setCookie(url, it) }

        // WebResourceResponse can't represent redirects (3xx) or empty cache misses (504); let the WebView handle those
        val body = response.body
        if (response.code in 300..399 || response.code !in 100..599 || response.code == GATEWAY_TIMEOUT || body == null) {
            response.close()
            return null
        }

        val contentType = response.header("Content-Type")
        val mimeType = contentType?.substringBefore(';')?.trim().orEmpty().ifEmpty { "application/octet-stream" }
        val encoding = contentType?.substringAfter("charset=", "")?.trim()?.ifEmpty { null }

        // OkHttp already decoded compressed bodies, so the original length no longer applies in that case
        val wasEncoded = response.networkResponse?.header("Content-Encoding") != null
        val skipped = mutableSetOf("content-encoding", "transfer-encoding", "content-type", "set-cookie")
        if (wasEncoded) skipped += "content-length"
        val headers = response.headers.toMultimap()
            .filterKeys { it.lowercase() !in skipped }
            .mapValues { it.value.joinToString(", ") }
            .toMutableMap()
        if (response.code == PARTIAL_CONTENT && headers.keys.none { it.equals("Accept-Ranges", true) }) {
            headers["Accept-Ranges"] = "bytes"
        }

        return WebResourceResponse(
            mimeType,
            encoding,
            response.code,
            response.message.ifEmpty { "OK" },
            headers,
            body.byteStream(),
        )
    }

    private fun isCacheableAsset(url: HttpUrl): Boolean {
        val path = url.encodedPath.lowercase()
        if (!path.startsWith("/web/")) return false
        return CACHEABLE_EXTENSIONS.any { path.endsWith(it) } || path.endsWith("/")
    }

    private fun maxAgeFor(url: HttpUrl): Long =
        if (HASHED_NAME.containsMatchIn(url.encodedPath)) HASHED_ASSET_MAX_AGE else OTHER_ASSET_MAX_AGE

    private companion object {
        const val PARTIAL_CONTENT = 206
        const val GATEWAY_TIMEOUT = 504
        val HASHED_NAME = Regex("\\.[0-9a-f]{8,}\\.")
        val CACHEABLE_EXTENSIONS = listOf(
            ".js", ".css", ".html", ".json", ".woff", ".woff2", ".ttf", ".svg", ".png", ".jpg", ".ico", ".webp", ".webmanifest",
        )
    }
}

/**
 * Script injected at document start. It does two jobs for a server behind an access gateway:
 *  1. adds the profile's headers to same-origin `fetch` and `XMLHttpRequest` calls made by the web client
 *     (the WebView can't add headers to those itself);
 *  2. plays music from fetched blobs, because the WebView can't serve byte-range (seek) requests for media
 *     through the request proxy. Finished downloads are kept in a small cache and the next track in the queue
 *     is fetched in the background once the current one is about half played, so track changes start instantly.
 */
fun buildHeaderInjectionScript(headers: Map<String, String>): String {
    val json = JSONObject(headers).toString()
    return """
        (function () {
            var H = $json;
            function sameOrigin(u) {
                try { return new URL(u, location.href).origin === location.origin; } catch (e) { return false; }
            }

            // ---- Playback queue tracking (used for prefetching the next track) ----
            function normId(id) { return String(id || '').replace(/-/g, '').toLowerCase(); }
            function inspectPlaybackReport(url, body) {
                try {
                    if (!/\/Sessions\/Playing/i.test(url) || typeof body !== 'string') return;
                    var d = JSON.parse(body);
                    var queue = d.NowPlayingQueue, current = normId(d.ItemId);
                    if (!queue || !current) return;
                    for (var i = 0; i < queue.length; i++) {
                        if (normId(queue[i].Id) === current) {
                            if (queue[i + 1] && queue[i + 1].Id) prefetchNext(queue[i + 1].Id);
                            return;
                        }
                    }
                } catch (e) {}
            }

            // ---- fetch / XHR header injection ----
            var origFetch = window.fetch;
            if (origFetch) {
                window.fetch = function (input, init) {
                    try {
                        var url = typeof input === 'string' ? input : (input && input.url) || String(input);
                        if (sameOrigin(url)) {
                            init = init || {};
                            var h = new Headers(init.headers || (input instanceof Request ? input.headers : undefined));
                            for (var k in H) h.set(k, H[k]);
                            init.headers = h;
                            inspectPlaybackReport(url, init.body);
                        }
                    } catch (e) {}
                    return origFetch.call(this, input, init);
                };
            }
            var origOpen = XMLHttpRequest.prototype.open;
            var origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function (method, url) {
                this.__cfUrl = String(url);
                this.__cfSame = sameOrigin(url);
                return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function (body) {
                if (this.__cfSame) {
                    try { for (var k in H) this.setRequestHeader(k, H[k]); } catch (e) {}
                    inspectPlaybackReport(this.__cfUrl, body);
                }
                return origSend.apply(this, arguments);
            };

            // ---- Audio: blob playback with cache and prefetch ----
            var MAX_ENTRIES = 3;
            var MAX_BYTES = 150 * 1024 * 1024;
            var audioCache = new Map();
            var inflight = new Map();
            var lastAudioUrl = null;
            var lastAudioEl = null;

            function cacheKey(url) {
                try {
                    var u = new URL(url, location.href);
                    u.searchParams.delete('PlaySessionId');
                    if (u.searchParams.get('StartTimeTicks') === '0') u.searchParams.delete('StartTimeTicks');
                    return u.toString();
                } catch (e) { return url; }
            }
            function trimCache() {
                var total = 0;
                audioCache.forEach(function (v) { total += v.size; });
                var keys = Array.from(audioCache.keys());
                while ((audioCache.size > MAX_ENTRIES || total > MAX_BYTES) && keys.length > 1) {
                    var oldest = keys.shift();
                    total -= audioCache.get(oldest).size;
                    audioCache.delete(oldest);
                }
            }
            function fetchBlob(url) {
                var key = cacheKey(url);
                var hit = audioCache.get(key);
                if (hit) { audioCache.delete(key); audioCache.set(key, hit); return Promise.resolve(hit.blob); }
                if (inflight.has(key)) return inflight.get(key);
                var p = window.fetch(url, { credentials: 'same-origin' })
                    .then(function (r) { if (!r.ok) throw new Error('HTTP ' + r.status); return r.blob(); })
                    .then(function (blob) {
                        inflight.delete(key);
                        audioCache.set(key, { blob: blob, size: blob.size });
                        trimCache();
                        return blob;
                    }, function (err) { inflight.delete(key); throw err; });
                inflight.set(key, p);
                return p;
            }
            function prefetchNext(nextId) {
                try {
                    if (!lastAudioUrl || (navigator.connection && navigator.connection.saveData)) return;
                    var el = lastAudioEl;
                    if (el && el.duration && el.currentTime / el.duration < 0.5) return;
                    var next = new URL(lastAudioUrl, location.href);
                    if (!/\/Audio\/[^\/]+\//.test(next.pathname)) return;
                    next.pathname = next.pathname.replace(/\/Audio\/[^\/]+\//, '/Audio/' + nextId + '/');
                    next.searchParams.delete('PlaySessionId');
                    next.searchParams.delete('StartTimeTicks');
                    fetchBlob(next.toString()).catch(function () {});
                } catch (e) {}
            }

            var proto = HTMLMediaElement.prototype;
            var srcDesc = Object.getOwnPropertyDescriptor(proto, 'src');
            var origPlay = proto.play;
            var origRemoveAttribute = Element.prototype.removeAttribute;
            var origSetAttribute = Element.prototype.setAttribute;
            function isAudio(el) { return typeof HTMLAudioElement !== 'undefined' && el instanceof HTMLAudioElement; }
            function reset(el) {
                el.__cfToken = (el.__cfToken || 0) + 1;
                el.__cfOrig = undefined;
                el.__cfPending = null;
                if (el.__cfBlob) { URL.revokeObjectURL(el.__cfBlob); el.__cfBlob = null; }
            }
            function loadAudio(el, url) {
                reset(el);
                var token = el.__cfToken;
                el.__cfOrig = url;
                lastAudioUrl = url;
                lastAudioEl = el;
                var p = fetchBlob(url)
                    .then(function (blob) {
                        if (el.__cfToken !== token) return;
                        el.__cfBlob = URL.createObjectURL(blob);
                        srcDesc.set.call(el, el.__cfBlob);
                    })
                    .catch(function () {
                        if (el.__cfToken === token) { el.__cfOrig = undefined; srcDesc.set.call(el, url); }
                    })
                    .then(function () { if (el.__cfToken === token) el.__cfPending = null; });
                el.__cfPending = p;
            }
            if (srcDesc && srcDesc.set) {
                Object.defineProperty(proto, 'src', {
                    configurable: true,
                    enumerable: srcDesc.enumerable,
                    get: function () { return this.__cfOrig !== undefined ? this.__cfOrig : srcDesc.get.call(this); },
                    set: function (v) {
                        var url = String(v);
                        if (isAudio(this) && v && url.indexOf('blob:') !== 0 && sameOrigin(url)) {
                            loadAudio(this, url);
                        } else {
                            reset(this);
                            srcDesc.set.call(this, v);
                        }
                    }
                });
                Element.prototype.setAttribute = function (name, value) {
                    if (isAudio(this) && String(name).toLowerCase() === 'src') { this.src = value; return; }
                    return origSetAttribute.apply(this, arguments);
                };
                Element.prototype.removeAttribute = function (name) {
                    if (isAudio(this) && String(name).toLowerCase() === 'src') reset(this);
                    return origRemoveAttribute.apply(this, arguments);
                };
                proto.play = function () {
                    var self = this, args = arguments;
                    if (this.__cfPending) {
                        return this.__cfPending.then(function () { return origPlay.apply(self, args); });
                    }
                    return origPlay.apply(this, arguments);
                };
            }
        })();
    """.trimIndent()
}
