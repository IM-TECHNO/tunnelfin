package org.jellyfin.mobile.app

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Credentials sent to one specific server host, for example a Cloudflare Access service token.
 * Headers are never sent to any other host.
 */
data class HeaderProfile(
    val host: String,
    val clientId: String = "",
    val clientSecret: String = "",
    val extraHeaders: String = "",
) {
    /** All headers of this profile, in order. Invalid or empty entries are skipped. */
    fun headers(): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val id = clientId.trim()
        val secret = clientSecret.trim()
        if (id.isNotEmpty() && secret.isNotEmpty()) {
            result[HEADER_CF_CLIENT_ID] = id
            result[HEADER_CF_CLIENT_SECRET] = secret
        }
        parseHeaderLines(extraHeaders, result)
        return result
    }

    fun toJson(): JSONObject = JSONObject()
        .put("host", host)
        .put("clientId", clientId)
        .put("clientSecret", clientSecret)
        .put("extraHeaders", extraHeaders)

    companion object {
        const val HEADER_CF_CLIENT_ID = "CF-Access-Client-Id"
        const val HEADER_CF_CLIENT_SECRET = "CF-Access-Client-Secret"

        fun fromJson(json: JSONObject) = HeaderProfile(
            host = json.optString("host"),
            clientId = json.optString("clientId"),
            clientSecret = json.optString("clientSecret"),
            extraHeaders = json.optString("extraHeaders"),
        )
    }
}

private const val ENTRY_SEPARATOR = "||"

/** Parses `Name: value` entries separated by new lines or `||`. */
fun parseHeaderLines(raw: String, into: MutableMap<String, String> = LinkedHashMap()): MutableMap<String, String> {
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

/** Turns a URL or host name as typed by the user into a bare, lower-case host name. */
fun normalizeHost(input: String): String {
    val text = input.trim()
    if (text.isEmpty()) return ""
    val url = text.toHttpUrlOrNull() ?: "https://$text".toHttpUrlOrNull()
    return (url?.host ?: text).lowercase()
}

/** Encrypts small secrets with a non-exportable AES key from the Android Keystore. */
object SecretCipher {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "tunnelfin_header_profiles"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    /** Returns null if the data can't be decrypted (for example after a restore onto another device). */
    fun decrypt(encoded: String): String? = try {
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, data.copyOfRange(0, IV_LENGTH)))
        String(cipher.doFinal(data, IV_LENGTH, data.size - IV_LENGTH), Charsets.UTF_8)
    } catch (e: Exception) {
        Timber.e(e, "Unable to decrypt header profiles")
        null
    }
}

/** Keeps the header profiles encrypted at rest and available in memory for fast lookups. */
class CustomHeaders(context: Context) {
    private val preferences: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var profiles: List<HeaderProfile> = load()

    init {
        removeLegacyPlainTextPreferences(context)
    }

    fun all(): List<HeaderProfile> = profiles

    fun find(host: String): HeaderProfile? {
        val normalized = normalizeHost(host)
        return profiles.firstOrNull { it.host == normalized }
    }

    /** Headers for [host], or an empty map if no profile exists for it. */
    fun headersFor(host: String?): Map<String, String> {
        if (host == null) return emptyMap()
        val lower = host.lowercase()
        return profiles.firstOrNull { it.host == lower }?.headers().orEmpty()
    }

    fun appliesTo(host: String?): Boolean = headersFor(host).isNotEmpty()

    @Synchronized
    fun save(profile: HeaderProfile, replacing: String? = null) {
        val normalized = profile.copy(host = normalizeHost(profile.host))
        require(normalized.host.isNotEmpty()) { "Host is required" }
        val keep = profiles.filter { it.host != normalized.host && it.host != replacing }
        persist(keep + normalized)
    }

    @Synchronized
    fun delete(host: String) {
        persist(profiles.filter { it.host != host })
    }

    private fun persist(newProfiles: List<HeaderProfile>) {
        profiles = newProfiles.sortedBy { it.host }
        val json = JSONArray().apply { profiles.forEach { put(it.toJson()) } }.toString()
        preferences.edit { putString(KEY_PROFILES, SecretCipher.encrypt(json)) }
    }

    private fun load(): List<HeaderProfile> {
        val encoded = preferences.getString(KEY_PROFILES, null) ?: return emptyList()
        val json = SecretCipher.decrypt(encoded) ?: return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { HeaderProfile.fromJson(array.getJSONObject(it)) }
                .filter { it.host.isNotEmpty() }
                .sortedBy { it.host }
        } catch (e: org.json.JSONException) {
            Timber.e(e, "Corrupt header profiles")
            emptyList()
        }
    }

    /** Earlier builds stored a single global token unencrypted in the main preferences; remove it. */
    private fun removeLegacyPlainTextPreferences(context: Context) {
        val legacy = context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)
        if (LEGACY_KEYS.any { legacy.contains(it) }) {
            legacy.edit { LEGACY_KEYS.forEach { remove(it) } }
        }
    }

    private companion object {
        const val PREFS_NAME = "tunnelfin_header_profiles"
        const val KEY_PROFILES = "profiles"
        val LEGACY_KEYS = listOf("pref_cf_access_client_id", "pref_cf_access_client_secret", "pref_custom_headers")
    }
}

/** OkHttp interceptor adding a host's profile headers to requests that target it. */
class CustomHeadersInterceptor(private val customHeaders: CustomHeaders) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val headers = customHeaders.headersFor(request.url.host)
        if (headers.isEmpty()) return chain.proceed(request)

        val builder = request.newBuilder()
        headers.forEach { (name, value) -> builder.header(name, value) }
        val response = chain.proceed(builder.build())
        if (response.code == HTTP_FORBIDDEN) {
            Timber.w("Server %s rejected the configured access headers (HTTP 403)", request.url.host)
        }
        return response
    }

    private companion object {
        const val HTTP_FORBIDDEN = 403
    }
}

/** What could be read from a QR code or the clipboard. */
data class ImportedProfile(
    val host: String? = null,
    val clientId: String? = null,
    val clientSecret: String? = null,
)

/**
 * Reads credentials from text. Supported formats:
 *  - `tunnelfin://profile?host=...&id=...&secret=...`
 *  - JSON with `host`, `clientId`/`id` and `clientSecret`/`secret`
 *  - `CF-Access-Client-Id: ...` / `CF-Access-Client-Secret: ...` lines (also inside a curl command)
 *  - two bare values separated by whitespace, a comma or a semicolon
 */
@Suppress("ReturnCount", "CyclomaticComplexMethod")
fun parseImportedProfile(text: String): ImportedProfile? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null

    if (trimmed.startsWith("tunnelfin://", ignoreCase = true)) {
        val uri = Uri.parse(trimmed)
        val id = uri.getQueryParameter("id") ?: uri.getQueryParameter("clientId")
        val secret = uri.getQueryParameter("secret") ?: uri.getQueryParameter("clientSecret")
        return if (id != null && secret != null) ImportedProfile(uri.getQueryParameter("host"), id, secret) else null
    }

    if (trimmed.startsWith("{")) {
        return try {
            val json = JSONObject(trimmed)
            val id = json.optString("clientId").ifEmpty { json.optString("id") }
            val secret = json.optString("clientSecret").ifEmpty { json.optString("secret") }
            val host = json.optString("host").ifEmpty { json.optString("url") }.ifEmpty { null }
            if (id.isNotEmpty() && secret.isNotEmpty()) ImportedProfile(host, id, secret) else null
        } catch (e: org.json.JSONException) {
            Timber.d(e, "Not valid JSON")
            null
        }
    }

    val headerId = Regex("CF-Access-Client-Id\\s*[:=]\\s*[\"']?([^\\s\"']+)", RegexOption.IGNORE_CASE).find(trimmed)
    val headerSecret = Regex("CF-Access-Client-Secret\\s*[:=]\\s*[\"']?([^\\s\"']+)", RegexOption.IGNORE_CASE).find(trimmed)
    if (headerId != null && headerSecret != null) {
        return ImportedProfile(null, headerId.groupValues[1], headerSecret.groupValues[1])
    }

    val tokens = trimmed.split(Regex("[\\s,;]+")).filter { it.isNotEmpty() }
    if (tokens.size == 2) {
        val (first, second) = tokens
        return if (second.endsWith(".access") && !first.endsWith(".access")) {
            ImportedProfile(null, second, first)
        } else {
            ImportedProfile(null, first, second)
        }
    }
    return null
}
