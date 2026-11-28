package org.jellyfin.mobile.app

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Provides user-configured HTTP headers (e.g. Cloudflare Access service token headers) that are
 * attached to every request sent to the Jellyfin server.
 *
 * Headers are only ever sent to hosts registered through [allowUrl] (the configured server and the
 * candidates being probed while adding a server), so the secrets never leak to third parties such
 * as external image hosts.
 */
class CustomHeaders(private val appPreferences: AppPreferences) {
    private val allowedHosts = CopyOnWriteArraySet<String>()

    fun allowUrl(url: String?) {
        val host = url?.let { it.toHttpUrlOrNull() ?: "https://$it".toHttpUrlOrNull() }?.host ?: return
        allowedHosts += host.lowercase()
    }

    fun appliesTo(host: String?): Boolean = host != null && host.lowercase() in allowedHosts

    /** All configured headers, in order. Invalid or empty entries are skipped. */
    fun headers(): Map<String, String> {
        val result = LinkedHashMap<String, String>()

        val clientId = appPreferences.cloudflareClientId.trim()
        val clientSecret = appPreferences.cloudflareClientSecret.trim()
        if (clientId.isNotEmpty() && clientSecret.isNotEmpty()) {
            result[HEADER_CF_CLIENT_ID] = clientId
            result[HEADER_CF_CLIENT_SECRET] = clientSecret
        }

        parse(appPreferences.customHeaders, result)
        return result
    }

    fun headersFor(host: String?): Map<String, String> = if (appliesTo(host)) headers() else emptyMap()

    companion object {
        const val HEADER_CF_CLIENT_ID = "CF-Access-Client-Id"
        const val HEADER_CF_CLIENT_SECRET = "CF-Access-Client-Secret"
        private const val ENTRY_SEPARATOR = "||"

        /** Parses `Name: value` entries separated by new lines or `||`. */
        fun parse(raw: String, into: MutableMap<String, String> = LinkedHashMap()): MutableMap<String, String> {
            raw.replace(ENTRY_SEPARATOR, "\n").lineSequence().forEach { line ->
                val separator = line.indexOf(':')
                if (separator <= 0) return@forEach
                val name = line.substring(0, separator).trim()
                val value = line.substring(separator + 1).trim()
                if (name.isNotEmpty() && value.isNotEmpty() && isValidHeader(name, value)) {
                    into[name] = value
                }
            }
            return into
        }

        private fun isValidHeader(name: String, value: String): Boolean =
            name.all { it.code in 0x21..0x7e && it != ':' } && value.all { it == '\t' || it.code in 0x20..0x7e }
    }
}

/** OkHttp interceptor adding [CustomHeaders] to requests that target an allowed host. */
class CustomHeadersInterceptor(private val customHeaders: CustomHeaders) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val headers = customHeaders.headersFor(request.url.host)
        if (headers.isEmpty()) return chain.proceed(request)

        val builder = request.newBuilder()
        headers.forEach { (name, value) -> builder.header(name, value) }
        val outgoing = builder.build()
        val response = chain.proceed(outgoing)
        if (!response.isSuccessful) {
            Timber.w(
                "CustomHeaders: %s %s -> %d, sent headers=%s, body=%s",
                outgoing.method,
                outgoing.url,
                response.code,
                outgoing.headers.names(),
                runCatching { response.peekBody(300).string() }.getOrNull(),
            )
        }
        return response
    }
}

/**
 * Performs one authenticated request to find the final URL of [serverUrl] (WebView can't follow redirects
 * for requests we proxy) and stores any cookies set along the way in the WebView's [CookieManager].
 */
suspend fun resolveStartUrl(customHeaders: CustomHeaders, okHttpClient: OkHttpClient, serverUrl: String): String {
    customHeaders.allowUrl(serverUrl)
    val url = serverUrl.toHttpUrlOrNull() ?: return serverUrl
    if (customHeaders.headersFor(url.host).isEmpty()) return serverUrl

    return withContext(Dispatchers.IO) {
        val cookieManager = CookieManager.getInstance()
        val client = okHttpClient.newBuilder()
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                response.headers("Set-Cookie").forEach { cookie ->
                    cookieManager.setCookie(chain.request().url.toString(), cookie)
                }
                response
            }
            .build()

        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                cookieManager.flush()
                Timber.i("Resolved start URL %s -> %s (%d)", serverUrl, response.request.url, response.code)
                response.request.url.toString()
            }
        } catch (e: IOException) {
            Timber.e(e, "Failed to resolve start URL")
            serverUrl
        }
    }
}

/**
 * Script injected at document start that adds the custom headers to same-origin `fetch` and
 * `XMLHttpRequest` calls made by the web client (the WebView can't add headers to those itself).
 */
fun buildHeaderInjectionScript(headers: Map<String, String>): String {
    val json = JSONObject(headers).toString()
    return """
        (function () {
            var H = $json;
            function sameOrigin(u) {
                try { return new URL(u, location.href).origin === location.origin; } catch (e) { return false; }
            }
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
                        }
                    } catch (e) {}
                    return origFetch.call(this, input, init);
                };
            }
            var origOpen = XMLHttpRequest.prototype.open;
            var origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function (method, url) {
                this.__cfSame = sameOrigin(url);
                return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function () {
                if (this.__cfSame) {
                    try { for (var k in H) this.setRequestHeader(k, H[k]); } catch (e) {}
                }
                return origSend.apply(this, arguments);
            };

            // The WebView can't serve byte-range (seek) requests for media through the request proxy, so
            // audio is fetched (with the headers) and played from a blob URL, which supports seeking natively.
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
                var p = window.fetch(url, { credentials: 'same-origin' })
                    .then(function (r) { if (!r.ok) throw new Error('HTTP ' + r.status); return r.blob(); })
                    .then(function (b) {
                        if (el.__cfToken !== token) return;
                        el.__cfBlob = URL.createObjectURL(b);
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

/** Forwards a WebView GET request through OkHttp, adding the custom headers. Returns null if it can't be proxied. */
fun proxyWebViewRequest(
    customHeaders: CustomHeaders,
    okHttpClient: OkHttpClient,
    request: WebResourceRequest,
): WebResourceResponse? {
    if (!request.method.equals("GET", ignoreCase = true)) return null
    val url = request.url.toString()
    val httpUrl = url.toHttpUrlOrNull() ?: return null
    if (!customHeaders.appliesTo(httpUrl.host) || customHeaders.headers().isEmpty()) return null

    return try {
        val cookieManager = CookieManager.getInstance()
        val okRequest = Request.Builder().url(httpUrl).apply {
            request.requestHeaders.forEach { (name, value) ->
                // Let OkHttp negotiate (and transparently decode) compression itself
                if (!name.equals("Accept-Encoding", true) && !name.equals("Cookie", true)) header(name, value)
            }
            cookieManager.getCookie(url)?.let { header("Cookie", it) }
        }.build()

        val client = okHttpClient.newBuilder().followRedirects(false).build()
        val response = client.newCall(okRequest).execute()
        response.headers("Set-Cookie").forEach { cookieManager.setCookie(url, it) }

        // WebResourceResponse can't represent redirects (3xx); let the WebView handle those itself
        val body = response.body
        if (response.code in 300..399 || response.code !in 100..599 || body == null) {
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
        val responseHeaders = response.headers.toMultimap()
            .filterKeys { it.lowercase() !in skipped }
            .mapValues { it.value.joinToString(", ") }
            .toMutableMap()
        if (!responseHeaders.keys.any { it.equals("Accept-Ranges", true) } && response.code == 206) {
            responseHeaders["Accept-Ranges"] = "bytes"
        }
        Timber.i("Proxy %s -> %d type=%s len=%s range=%s", httpUrl.encodedPath, response.code, mimeType, responseHeaders["content-length"], responseHeaders["content-range"])

        WebResourceResponse(
            mimeType,
            encoding,
            response.code,
            response.message.ifEmpty { "OK" },
            responseHeaders,
            body.byteStream(),
        )
    } catch (e: IOException) {
        Timber.e(e, "Failed to proxy %s", url)
        null
    }
}
