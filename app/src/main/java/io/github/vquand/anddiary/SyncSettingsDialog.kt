package io.github.vquand.anddiary

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/** Signs a browser in to the web companion by scanning the QR code it shows. */
internal object WebSignIn {
    /** Scans, asks the user to confirm the check code, then approves. [onStatus] gets (succeeded, message). */
    fun scan(context: Context, onStatus: (Boolean, String) -> Unit) {
        if (!SyncConfigStore.isConfigured(context)) {
            onStatus(false, context.getString(R.string.sync_status_not_configured))
            return
        }
        val density = context.resources.displayMetrics.density
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        GmsBarcodeScanning.getClient(context, options).startScan()
            .addOnSuccessListener { barcode ->
                // The scanner can return after the activity went away; a dialog on it would throw BadTokenException.
                if ((context as? Activity)?.let { it.isFinishing || it.isDestroyed } == true) return@addOnSuccessListener
                val code = WebPairing.codeFrom(barcode.rawValue)
                if (code == null) {
                    onStatus(false, context.getString(R.string.web_not_a_code))
                    return@addOnSuccessListener
                }
                // The check code guards against scanning a QR someone else's browser is showing.
                AlertDialog.Builder(context)
                    .setTitle(R.string.web_confirm_title)
                    .setMessage(context.getString(R.string.web_confirm_message, WebPairing.checkCode(code)))
                    .setNegativeButton(R.string.web_confirm_cancel, null)
                    .setPositiveButton(R.string.web_confirm_allow) { _, _ ->
                        CloudflareSyncManager.webAsync(
                            context,
                            { creds -> HttpSyncTransport.approveWebPairing(creds, code, density) },
                        ) { result ->
                            result.onSuccess { onStatus(true, context.getString(R.string.web_signed_in)) }
                                .onFailure { onStatus(false, it.message ?: context.getString(R.string.sync_failed_generic)) }
                        }
                    }
                    .show()
            }
            .addOnFailureListener { err ->
                onStatus(false, context.getString(R.string.web_scan_unavailable, err.message.orEmpty()))
            }
    }
}

internal object SyncSettingsDialog {
    fun show(context: Context, palette: DiaryPalette, onUpdated: () -> Unit): Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density).toInt()

        val dialog = Dialog(context)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
            background = GradientDrawable().apply {
                setColor(palette.paper)
                cornerRadius = 16f * density
                setStroke(dp(1f), palette.rule)
            }
        }

        val title = TextView(context).apply {
            setText(R.string.sync_dialog_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(palette.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        root.addView(title)

        val subtitle = TextView(context).apply {
            setText(R.string.sync_dialog_subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.muted)
            setPadding(0, dp(4f), 0, dp(12f))
        }
        root.addView(subtitle)

        val urlLabel = TextView(context).apply {
            setText(R.string.sync_url_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.muted)
        }
        root.addView(urlLabel)

        val urlInput = EditText(context).apply {
            setText(SyncConfigStore.endpointUrl(context))
            setHint(R.string.sync_url_hint)
            setTextColor(palette.text)
            setHintTextColor(palette.disabled)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_NEXT
            setSingleLine(true)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background = GradientDrawable().apply {
                setColor(palette.paperSoft)
                cornerRadius = 10f * density
                setStroke(dp(1f), palette.rule)
            }
        }
        root.addView(
            urlInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
                bottomMargin = dp(12f)
            },
        )

        val tokenHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tokenLabel = TextView(context).apply {
            setText(R.string.sync_token_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.muted)
        }
        tokenHeader.addView(tokenLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        var tokenVisible = false
        val toggleVisibility = TextView(context).apply {
            setText(R.string.sync_token_show)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.accent)
            setPadding(dp(8f), dp(2f), dp(4f), dp(2f))
        }
        tokenHeader.addView(toggleVisibility)
        root.addView(tokenHeader)

        val tokenInput = EditText(context).apply {
            setText(SyncConfigStore.bearerToken(context))
            setHint(R.string.sync_token_hint)
            setTextColor(palette.text)
            setHintTextColor(palette.disabled)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background = GradientDrawable().apply {
                setColor(palette.paperSoft)
                cornerRadius = 10f * density
                setStroke(dp(1f), palette.rule)
            }
        }
        toggleVisibility.setOnClickListener {
            tokenVisible = !tokenVisible
            val cursor = tokenInput.selectionEnd
            tokenInput.inputType = if (tokenVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            if (cursor >= 0) tokenInput.setSelection(cursor.coerceAtMost(tokenInput.text.length))
            toggleVisibility.setText(if (tokenVisible) R.string.sync_token_hide else R.string.sync_token_show)
        }
        root.addView(
            tokenInput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
                bottomMargin = dp(10f)
            },
        )

        // Filled by sync-worker/scripts/setup.sh via local.properties; empty in CI builds.
        val hasBuiltInWorker = BuildConfig.SYNC_URL.isNotEmpty() && BuildConfig.SYNC_TOKEN.isNotEmpty()
        val builtInBtn = TextView(context).apply {
            setText(R.string.sync_use_built_in)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.accent)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 10f * density
                setStroke(dp(1f), palette.accent)
            }
            visibility = if (hasBuiltInWorker) View.VISIBLE else View.GONE
        }
        root.addView(
            builtInBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10f)
            },
        )

        val statusView = TextView(context).apply {
            text = CloudflareSyncManager.statusSummary(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.muted)
            setPadding(0, dp(2f), 0, dp(12f))
        }
        root.addView(statusView)

        // Web companion: the Worker serves an editor for the diary; the app approves each browser.
        val webSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12f))
        }
        val webTitle = TextView(context).apply {
            setText(R.string.web_section_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.text)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val webHint = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.muted)
            setTextIsSelectable(true)
            setPadding(0, dp(2f), 0, dp(8f))
        }
        val webRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val webScanBtn = TextView(context).apply {
            setText(R.string.web_scan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.accent)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = 10f * density
                setStroke(dp(1f), palette.accent)
            }
        }
        val webSignOutBtn = TextView(context).apply {
            setText(R.string.web_sign_out_all)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.danger)
            setPadding(dp(12f), dp(8f), dp(4f), dp(8f))
        }
        webRow.addView(webScanBtn)
        webRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        webRow.addView(webSignOutBtn)
        webSection.addView(webTitle)
        webSection.addView(webHint)
        webSection.addView(webRow)
        root.addView(webSection)

        fun refreshWebSection() {
            val configured = SyncConfigStore.isConfigured(context)
            webSection.visibility = if (configured) View.VISIBLE else View.GONE
            webHint.text = context.getString(R.string.web_section_hint, SyncConfigStore.endpointUrl(context))
        }
        refreshWebSection()

        fun showWebResult(result: Result<Unit>, successText: Int) {
            statusView.post {
                result.onSuccess {
                    statusView.setTextColor(palette.accent)
                    statusView.setText(successText)
                }.onFailure { err ->
                    statusView.setTextColor(palette.danger)
                    statusView.text = err.message ?: context.getString(R.string.sync_failed_generic)
                }
            }
        }

        webSignOutBtn.setOnClickListener {
            CloudflareSyncManager.webAsync(context, HttpSyncTransport::signOutWebSessions) {
                showWebResult(it, R.string.web_signed_out)
            }
        }

        webScanBtn.setOnClickListener {
            WebSignIn.scan(context) { ok, text ->
                statusView.post {
                    statusView.setTextColor(if (ok) palette.accent else palette.danger)
                    statusView.text = text
                }
            }
        }

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        val disconnectBtn = TextView(context).apply {
            setText(R.string.sync_disconnect)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.danger)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            visibility = if (SyncConfigStore.isConfigured(context)) View.VISIBLE else View.GONE
        }
        val cancelBtn = TextView(context).apply {
            setText(R.string.sync_close)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.muted)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }
        val saveSyncBtn = TextView(context).apply {
            setText(R.string.sync_save_and_sync)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            background = GradientDrawable().apply {
                setColor(palette.accent)
                cornerRadius = 10f * density
            }
        }

        actionsRow.addView(disconnectBtn)
        actionsRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        actionsRow.addView(cancelBtn)
        actionsRow.addView(
            saveSyncBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6f)
            },
        )
        root.addView(actionsRow)

        fun setBusy(busy: Boolean) {
            saveSyncBtn.isEnabled = !busy
            builtInBtn.isEnabled = !busy
            disconnectBtn.isEnabled = !busy
            webScanBtn.isEnabled = !busy
            webSignOutBtn.isEnabled = !busy
            urlInput.isEnabled = !busy
            tokenInput.isEnabled = !busy
            saveSyncBtn.alpha = if (busy) 0.6f else 1f
        }

        cancelBtn.setOnClickListener { dialog.dismiss() }

        disconnectBtn.setOnClickListener {
            SyncConfigStore.clearCredentials(context)
            urlInput.setText("")
            tokenInput.setText("")
            disconnectBtn.visibility = View.GONE
            refreshWebSection()
            statusView.setTextColor(palette.muted)
            statusView.text = CloudflareSyncManager.statusSummary(context)
            onUpdated()
        }

        builtInBtn.setOnClickListener {
            urlInput.setText(BuildConfig.SYNC_URL)
            tokenInput.setText(BuildConfig.SYNC_TOKEN)
            saveSyncBtn.performClick()
        }

        saveSyncBtn.setOnClickListener {
            setBusy(true)
            statusView.setTextColor(palette.muted)
            statusView.setText(R.string.sync_status_syncing)
            CloudflareSyncManager.testAndSaveAsync(
                context = context,
                rawUrl = urlInput.text.toString(),
                rawToken = tokenInput.text.toString(),
            ) { result ->
                statusView.post {
                    setBusy(false)
                    result.onSuccess {
                        disconnectBtn.visibility = View.VISIBLE
                        refreshWebSection()
                        statusView.setTextColor(palette.accent)
                        statusView.text = CloudflareSyncManager.statusSummary(context)
                        onUpdated()
                    }.onFailure { err ->
                        statusView.setTextColor(palette.danger)
                        statusView.text = err.message ?: context.getString(R.string.sync_failed_generic)
                        onUpdated()
                    }
                }
            }
        }

        val scroll = ScrollView(context).apply {
            addView(root)
        }
        dialog.setContentView(scroll)
        val maxWidth = minOf((context.resources.displayMetrics.widthPixels * 0.92f).toInt(), dp(460f))
        dialog.window?.setLayout(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
        return dialog
    }
}
