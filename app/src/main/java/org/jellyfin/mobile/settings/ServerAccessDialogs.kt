package org.jellyfin.mobile.settings

import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.getSystemService
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.CustomHeaders
import org.jellyfin.mobile.app.HeaderProfile
import org.jellyfin.mobile.app.normalizeHost
import org.jellyfin.mobile.app.parseImportedProfile
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Dialogs for managing the per-server access credentials (for example Cloudflare Access service tokens).
 * [scanQr] starts a QR scan and calls back with the decoded text.
 */
class ServerAccessDialogs(
    private val fragment: Fragment,
    private val customHeaders: CustomHeaders,
    private val scanQr: (onResult: (String) -> Unit) -> Unit,
) {
    private val context: Context get() = fragment.requireContext()
    private val themed: Context get() = ContextThemeWrapper(context, R.style.ThemeOverlay_Tunnelfin_Dialog)

    fun summary(): String {
        val count = customHeaders.all().size
        return if (count == 0) {
            context.getString(R.string.pref_server_access_none)
        } else {
            context.resources.getQuantityString(R.plurals.pref_server_access_summary, count, count)
        }
    }

    fun showList(onChanged: () -> Unit) {
        val profiles = customHeaders.all()
        val items = profiles.map { it.host } + context.getString(R.string.server_access_add)
        AlertDialog.Builder(themed)
            .setTitle(R.string.pref_server_access_title)
            .setItems(items.toTypedArray()) { _, index ->
                showEditor(profiles.getOrNull(index), onChanged)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    @Suppress("LongMethod")
    fun showEditor(existing: HeaderProfile?, onChanged: () -> Unit) {
        val hostField = field(R.string.server_access_host, existing?.host.orEmpty(), InputType.TYPE_TEXT_VARIATION_URI)
        val idField = field(R.string.server_access_client_id, existing?.clientId.orEmpty(), InputType.TYPE_CLASS_TEXT)
        val secretField = field(
            R.string.server_access_client_secret,
            existing?.clientSecret.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            passwordToggle = true,
        )
        val extraField = field(
            R.string.server_access_extra_headers,
            existing?.extraHeaders.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            multiline = true,
        )

        val status = TextView(themed).apply {
            isVisible = false
            setPadding(0, dp(12), 0, 0)
        }

        fun edited() = HeaderProfile(
            host = normalizeHost(hostField.text.toString()),
            clientId = idField.text.toString().trim(),
            clientSecret = secretField.text.toString().trim(),
            extraHeaders = extraField.text.toString(),
        )

        fun applyImport(text: String?) {
            val imported = text?.let(::parseImportedProfile)
            if (imported == null) {
                Toast.makeText(context, R.string.server_access_import_failed, Toast.LENGTH_LONG).show()
                return
            }
            imported.clientId?.let { idField.setText(it) }
            imported.clientSecret?.let { secretField.setText(it) }
            imported.host?.takeIf { hostField.text.isNullOrBlank() }?.let { hostField.setText(normalizeHost(it)) }
            Toast.makeText(context, R.string.server_access_imported, Toast.LENGTH_SHORT).show()
        }

        val pasteButton = button(R.string.server_access_paste) {
            val clip = context.getSystemService<ClipboardManager>()?.primaryClip
            applyImport(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString())
        }
        val scanButton = button(R.string.server_access_scan) { scanQr(::applyImport) }
        val testButton = button(R.string.server_access_test) {
            status.isVisible = true
            status.setText(R.string.server_access_testing)
            fragment.viewLifecycleOwner.lifecycleScope.launch {
                status.text = testConnection(edited())
            }
        }

        val container = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(hostField.parentLayout())
            addView(idField.parentLayout())
            addView(secretField.parentLayout())
            addView(extraField.parentLayout())
            addView(
                LinearLayout(themed).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(pasteButton, weighted())
                    addView(scanButton, weighted())
                    addView(testButton, weighted())
                },
            )
            addView(status)
        }

        val builder = AlertDialog.Builder(themed)
            .setTitle(R.string.server_access_edit_title)
            .setView(android.widget.ScrollView(themed).apply { addView(container) })
            .setPositiveButton(R.string.server_access_save, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (existing != null) builder.setNeutralButton(R.string.server_access_delete, null)

        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val profile = edited()
                if (profile.host.isEmpty()) {
                    hostField.error = context.getString(R.string.server_access_host_required)
                } else {
                    customHeaders.save(profile, replacing = existing?.host)
                    onChanged()
                    dialog.dismiss()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                existing?.let { customHeaders.delete(it.host) }
                onChanged()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    @Suppress("ReturnCount")
    private suspend fun testConnection(profile: HeaderProfile): String {
        if (profile.host.isEmpty()) return context.getString(R.string.server_access_host_required)
        val url = "https://${profile.host}/System/Info/Public".toHttpUrlOrNull()
            ?: return context.getString(R.string.server_access_test_error, profile.host)

        return withContext(Dispatchers.IO) {
            // A bare client so only the headers currently typed into the dialog are sent
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .connectTimeout(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url(url).apply {
                profile.headers().forEach { (name, value) -> header(name, value) }
            }.build()

            try {
                client.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful -> {
                            val info = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
                            val name = info?.optString("ServerName").orEmpty()
                            if (name.isNotEmpty()) {
                                context.getString(R.string.server_access_test_ok, name, info?.optString("Version").orEmpty())
                            } else {
                                context.getString(R.string.server_access_test_ok_unknown)
                            }
                        }
                        response.isRedirect || response.code == HTTP_UNAUTHORIZED ->
                            context.getString(R.string.server_access_test_login_page)
                        response.code == HTTP_FORBIDDEN -> context.getString(R.string.server_access_test_forbidden)
                        else -> context.getString(R.string.server_access_test_http, response.code)
                    }
                }
            } catch (e: IOException) {
                context.getString(R.string.server_access_test_error, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun field(
        hint: Int,
        value: String,
        type: Int,
        passwordToggle: Boolean = false,
        multiline: Boolean = false,
    ): TextInputEditText {
        val layout = TextInputLayout(themed).apply {
            this.hint = context.getString(hint)
            if (passwordToggle) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val edit = TextInputEditText(layout.context).apply {
            inputType = type
            if (multiline) {
                minLines = 2
                maxLines = MAX_HEADER_LINES
            } else {
                setSingleLine()
            }
            setText(value)
        }
        layout.addView(edit)
        return edit
    }

    private fun TextInputEditText.parentLayout(): View = parent.parent as View

    private fun button(text: Int, onClick: () -> Unit) = MaterialButton(
        themed,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        setText(text)
        setOnClickListener { onClick() }
    }

    private fun weighted() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val TEST_TIMEOUT_SECONDS = 10L
        const val MAX_HEADER_LINES = 5
    }
}
