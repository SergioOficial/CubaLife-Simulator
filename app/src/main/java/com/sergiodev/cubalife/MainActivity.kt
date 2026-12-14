package com.sergiodev.cubalife

import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var gameView: WebView
    private val gamePrefs by lazy { getSharedPreferences("cubalife_game_data", MODE_PRIVATE) }
    private var receiverRegistered = false

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            val pendingId = gamePrefs.getLong("pending_apk_download", -1L)
            if (completedId == pendingId && completedId > 0L) {
                Toast.makeText(this@MainActivity, "Descarga terminada. Preparando instalación…", Toast.LENGTH_LONG).show()
                installDownloadedUpdate(completedId)
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        registerDownloadReceiver()
        gameView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowUniversalAccessFromFileURLs = true
            settings.allowContentAccess = false
            addJavascriptInterface(AppBridge(), "Android")
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
        }
        setContentView(gameView)
        gameView.loadUrl("file:///android_asset/index.html")
    }

    private fun registerDownloadReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(downloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(downloadReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun installDownloadedUpdate(downloadId: Long) {
        val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val query = DownloadManager.Query().setFilterById(downloadId)
        manager.query(query).use { cursor ->
            if (!cursor.moveToFirst()) return
            val statusColumn = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
            if (statusColumn < 0) return
            val downloadStatus = cursor.getInt(statusColumn)
            if (downloadStatus == DownloadManager.STATUS_PENDING ||
                downloadStatus == DownloadManager.STATUS_RUNNING ||
                downloadStatus == DownloadManager.STATUS_PAUSED) return
            if (downloadStatus != DownloadManager.STATUS_SUCCESSFUL) {
                Toast.makeText(this, "La descarga no terminó correctamente. Inténtalo otra vez.", Toast.LENGTH_LONG).show()
                gamePrefs.edit().remove("pending_apk_download").apply()
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Autoriza a CubaLife a instalar actualizaciones para continuar.", Toast.LENGTH_LONG).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            startActivity(settingsIntent)
            return
        }

        val apkUri = manager.getUriForDownloadedFile(downloadId)
        if (apkUri == null) {
            Toast.makeText(this, "No se pudo abrir el APK descargado.", Toast.LENGTH_LONG).show()
            gamePrefs.edit().remove("pending_apk_download").apply()
            return
        }
        gamePrefs.edit().remove("pending_apk_download").apply()
        val installIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = apkUri
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        try {
            startActivity(installIntent)
        } catch (error: Exception) {
            Toast.makeText(this, "Android no pudo iniciar el instalador: ${error.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onPause() {
        if (::gameView.isInitialized) {
            gameView.evaluateJavascript("window.cubaLifePauseAudio && window.cubaLifePauseAudio()", null)
            gameView.onPause()
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::gameView.isInitialized) gameView.onResume()
        val pendingId = gamePrefs.getLong("pending_apk_download", -1L)
        if (pendingId > 0L && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())) {
            installDownloadedUpdate(pendingId)
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(downloadReceiver)
            receiverRegistered = false
        }
        if (::gameView.isInitialized) {
            gameView.evaluateJavascript("window.cubaLifePauseAudio && window.cubaLifePauseAudio()", null)
            gameView.stopLoading()
            gameView.loadUrl("about:blank")
            gameView.destroy()
        }
        super.onDestroy()
    }

    inner class AppBridge {
        @JavascriptInterface
        fun getAppVersionCode(): Int {
            val info = packageManager.getPackageInfo(packageName, 0)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt() else info.versionCode
        }

        @JavascriptInterface
        fun loadGameData(): String = gamePrefs.getString("lives_json", "") ?: ""

        @JavascriptInterface
        fun saveGameData(json: String): Boolean {
            if (json.length > 2_000_000) return false
            return gamePrefs.edit().putString("lives_json", json).commit()
        }

        @JavascriptInterface
        fun downloadAndInstallApk(url: String): Boolean {
            if (!url.startsWith("https://github.com/SergioOficial/CubaLife-Simulator/releases/download/")) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Enlace de actualización no válido.", Toast.LENGTH_LONG).show() }
                return false
            }
            return try {
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setTitle("Actualización de CubaLife")
                    setDescription("Descargando la nueva versión para instalarla desde la aplicación.")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setAllowedOverMetered(true)
                    setAllowedOverRoaming(false)
                    setDestinationInExternalFilesDir(this@MainActivity, Environment.DIRECTORY_DOWNLOADS, "cubalife-update.apk")
                }
                val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                val id = manager.enqueue(request)
                gamePrefs.edit().putLong("pending_apk_download", id).apply()
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Descargando actualización. Android avisará cuando esté lista.", Toast.LENGTH_LONG).show()
                }
                true
            } catch (error: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "No se pudo iniciar la descarga: ${error.message}", Toast.LENGTH_LONG).show()
                }
                false
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                if (url.startsWith("https://github.com/SergioOficial/CubaLife-Simulator/") ||
                    url.startsWith("https://opengameart.org/")) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
        }
    }
}
