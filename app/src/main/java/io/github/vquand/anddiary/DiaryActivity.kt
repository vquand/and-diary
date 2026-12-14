package io.github.vquand.anddiary

import android.Manifest
import android.app.Activity
import android.app.NativeActivity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Toast
import dev.gpui.mobile.GpuiPlatformView
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

class DiaryActivity : NativeActivity() {
    private var pendingMediaCallback: ((Uri?) -> Unit)? = null
    private var pendingStoragePermissionCallback: ((Boolean) -> Unit)? = null
    private var loading: LoadingOverlay? = null
    private val loadingFailsafe = Runnable { finishLoading() }

    override fun onCreate(savedInstanceState: Bundle?) {
        // NativeActivity dlopens the library without registering it with this class loader, so
        // every `external fun` here would fail with "No implementation found". Same .so, same handle.
        // The name must match the manifest's android.app.lib_name.
        runCatching { System.loadLibrary("and_diary") }
        super.onCreate(savedInstanceState)
        applySystemBars()
        loading = LoadingOverlay(this) { loading = null }.also { it.show() }
        // Failsafe in case the shell never reports its first frame.
        window.decorView.postDelayed(loadingFailsafe, 8_000L)
        CloudflareSyncManager.scheduleDebouncedSync(this, delayMs = 400L)
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(loadingFailsafe)
        // Still set while the moon finishes and the scene fades, so a back press then cannot leak it.
        loading?.dismiss()
        loading = null
        super.onDestroy()
    }

    private fun finishLoading() {
        window.decorView.removeCallbacks(loadingFailsafe)
        loading?.finish()
    }

    override fun onResume() {
        super.onResume()
        CloudflareSyncManager.scheduleDebouncedSync(this, delayMs = 400L)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBars()
        GpuiPlatformView.refreshAppearance()
    }

    private fun applySystemBars() {
        val palette = DiarySettings.palette(this)
        @Suppress("DEPRECATION")
        window.statusBarColor = palette.paper
        @Suppress("DEPRECATION")
        window.navigationBarColor = palette.paper
        if (Build.VERSION.SDK_INT >= 30) {
            val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(
                if (palette.isDark) 0 else lightBars,
                lightBars,
            )
        } else {
            // The theme may have set light navigation icons from system night mode; follow the app's theme.
            @Suppress("DEPRECATION")
            val lightBars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            val flags = window.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (palette.isDark) {
                flags and lightBars.inv()
            } else {
                flags or lightBars
            }
        }
    }

    fun launchMediaPicker(mimeType: String, onResult: (Uri?) -> Unit) {
        pendingMediaCallback = onResult
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_PICK_MEDIA)
    }

    @Deprecated("NativeActivity uses Activity.onActivityResult for document picker results.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK_MEDIA) {
            val callback = pendingMediaCallback
            pendingMediaCallback = null
            callback?.invoke(if (resultCode == RESULT_OK) data?.data else null)
        }
    }

    fun requestLegacyStoragePermission(onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT >= 29) {
            onResult(true)
            return
        }
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            onResult(true)
            return
        }
        pendingStoragePermissionCallback = onResult
        requestPermissions(arrayOf(permission), REQUEST_LEGACY_STORAGE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_LEGACY_STORAGE) {
            val callback = pendingStoragePermissionCallback
            pendingStoragePermissionCallback = null
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            callback?.invoke(granted)
        }
    }

    companion object {
        private const val REQUEST_PICK_MEDIA = 4102
        private const val REQUEST_LEGACY_STORAGE = 4103
        private var appliedSplashTheme: Int? = null

        /** Rust calls this after GPUI's first frame, from the GPUI thread. */
        @JvmStatic
        fun onShellDrawn(activity: Activity) {
            (activity as? DiaryActivity)?.let { diary -> diary.runOnUiThread { diary.finishLoading() } }
        }

        @JvmStatic
        fun edgeToEdgeInsets(activity: Activity): IntArray {
            if (Build.VERSION.SDK_INT < 35) return IntArray(4)
            val insets = activity.windowManager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return intArrayOf(insets.left, insets.top, insets.right, insets.bottom)
        }

        @JvmStatic
        fun isSystemDarkMode(activity: Activity): Boolean = DiarySettings.isSystemDark(activity)

        @JvmStatic
        fun formatSystemDate(year: Int, month: Int, day: Int): String =
            runCatching {
                LocalDate.of(year, month, day)
                    .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.getDefault()))
            }.getOrElse { "$year-$month-$day" }

        @JvmStatic
        fun notifyDateSelected(date: LocalDate) {
            runCatching { nativeOnDateSelected(date.year, date.monthValue, date.dayOfMonth) }
        }

        @JvmStatic
        private external fun nativeOnDateSelected(year: Int, month: Int, day: Int)

        @JvmStatic
        fun notifyDayWritten() {
            runCatching { nativeOnDayWritten() }
        }

        @JvmStatic
        private external fun nativeOnDayWritten()

        @JvmStatic
        fun notifySyncApplied(reloadSettings: Boolean) {
            runCatching { nativeOnSyncUpdated(reloadSettings) }
        }

        @JvmStatic
        fun notifySyncStatusChanged() {
            runCatching { nativeOnSyncStatusChanged() }
        }

        @JvmStatic
        private external fun nativeOnSyncUpdated(reloadSettings: Boolean)

        @JvmStatic
        private external fun nativeOnSyncStatusChanged()

        @JvmStatic
        fun openSyncSettings(activity: Activity) {
            activity.runOnUiThread {
                SyncSettingsDialog.show(activity, DiarySettings.palette(activity)) {
                    notifySyncStatusChanged()
                }
            }
        }

        @JvmStatic
        fun scanWebSignIn(activity: Activity) {
            if (!SyncConfigStore.isConfigured(activity)) {
                // A browser signs in through the Worker, so set that up first.
                openSyncSettings(activity)
                return
            }
            activity.runOnUiThread {
                WebSignIn.scan(activity) { _, message ->
                    activity.runOnUiThread { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }
                }
            }
        }

        @JvmStatic
        fun syncStatusSummary(activity: Activity): String =
            CloudflareSyncManager.statusSummary(activity)

        @JvmStatic
        fun triggerSyncNow(activity: Activity) {
            CloudflareSyncManager.syncNowAsync(activity)
        }

        @JvmStatic
        fun notifyPinWritten(activity: Activity, year: Int, month: Int, day: Int, pinCode: Int) {
            runCatching { LocalDate.of(year, month, day) }.getOrNull()?.let { date ->
                CloudflareSyncManager.markPinDirty(activity, date, pinCode.takeIf { it in 1..13 })
            }
        }

        @JvmStatic
        fun notifySettingsWritten(activity: Activity) {
            CloudflareSyncManager.markSettingsDirty(activity)
        }

        @JvmStatic
        fun applySettings(
            activity: Activity,
            themeCode: Int,
            toolbarCode: Int,
            pluginsMask: Int,
            lightPalette: IntArray,
            darkPalette: IntArray,
        ) {
            DiarySettings.updatePalettes(lightPalette, darkPalette)
            DiarySettings.save(activity, themeCode, toolbarCode, pluginsMask)
            activity.runOnUiThread {
                (activity as? DiaryActivity)?.applySystemBars()
                GpuiPlatformView.refreshAppearance()
                // The splash follows system night mode unless told otherwise; the system remembers
                // the choice for the next launch, so only send it when it changes.
                val splashTheme = when (ThemeMode.fromCode(themeCode)) {
                    ThemeMode.AUTO -> Resources.ID_NULL
                    ThemeMode.LIGHT -> R.style.DiaryTheme_SplashLight
                    ThemeMode.DARK -> R.style.DiaryTheme_SplashDark
                }
                if (Build.VERSION.SDK_INT >= 33 && splashTheme != appliedSplashTheme) {
                    activity.splashScreen.setSplashScreenTheme(splashTheme)
                    appliedSplashTheme = splashTheme
                }
            }
        }
    }
}
