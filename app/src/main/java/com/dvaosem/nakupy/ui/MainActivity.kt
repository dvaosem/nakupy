package com.dvaosem.nakupy.ui

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.dvaosem.nakupy.R
import org.json.JSONObject

/**
 * Thin WebView shell around https://dvaosem.com/nakup28/ — the app itself ships through the web,
 * the APK only changes when this shell changes.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val START_URL = "https://dvaosem.com/nakup28/"
        private val OWN_HOSTS = setOf("dvaosem.com", "www.dvaosem.com")
        private const val OFFLINE_HTML = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>" +
            "<body style='background:#FAF6EF;color:#222;font-family:sans-serif;text-align:center;padding-top:30vh'>" +
            "<h2>Bez pripojenia</h2><p><a style='color:#1F7A4D;font-size:1.2em' href='$START_URL'>Skúsiť znova</a></p></body></html>"
    }

    private lateinit var webView: WebView
    private var triedCacheFallback = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var camUri: Uri? = null
    @Volatile private var pendingUpdateUrl: String? = null

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val cam = camUri
        val picked = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
        // camera result has no data intent: use the file we asked the camera app to write
        val out = if (picked == null && cam != null && res.resultCode == RESULT_OK) arrayOf(cam) else picked
        fileCallback?.onReceiveValue(out)
        fileCallback = null
        camUri = null
    }

    private fun js(code: String) { runOnUiThread { if (::webView.isInitialized) webView.evaluateJavascript(code, null) } }
    private fun call(fn: String, argJson: String) = js("window.$fn&&window.$fn($argJson)")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webview)
        setupWebView()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
        if (savedInstanceState != null && webView.restoreState(savedInstanceState) != null) return
        webView.loadUrl(START_URL)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) webView.saveState(outState)
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun getAppBuild(): Int = UpdateManager.currentBuild(this@MainActivity)

        @JavascriptInterface
        fun getAppVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (e: Exception) { "" }

        /** Checks GitHub Releases; answers via window.nkOnUpdate({current, latest, notes, manual, error}). */
        @JavascriptInterface
        fun checkUpdate(manual: Boolean) {
            Thread {
                val cur = UpdateManager.currentBuild(this@MainActivity)
                val rel = UpdateManager.latest()
                pendingUpdateUrl = rel?.apkUrl
                val json = JSONObject().apply {
                    put("current", cur); put("latest", rel?.build ?: 0)
                    put("notes", rel?.notes ?: ""); put("manual", manual); put("error", rel == null); put("detail", UpdateManager.lastError)
                }
                call("nkOnUpdate", json.toString())
            }.start()
        }

        /** Progress via window.nkOnUpdateProgress(p): 0..100 download, 101 installer opened,
         *  -1 failed, -2 needs "install unknown apps" permission. */
        @JavascriptInterface
        fun installUpdate() {
            val url = pendingUpdateUrl ?: return call("nkOnUpdateProgress", "-1")
            if (!UpdateManager.canInstall(this@MainActivity)) {
                runOnUiThread { UpdateManager.openInstallPermissionSettings(this@MainActivity) }
                return call("nkOnUpdateProgress", "-2")
            }
            Thread {
                val apk = UpdateManager.download(this@MainActivity, url) { p -> call("nkOnUpdateProgress", p.toString()) }
                if (apk == null) { call("nkOnUpdateProgress", "-1"); return@Thread }
                runOnUiThread { UpdateManager.installSession(this@MainActivity, apk) }
                call("nkOnUpdateProgress", "101")
            }.start()
        }

        @JavascriptInterface
        fun openUpdatePage() {
            runOnUiThread {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/dvaosem/nakupy/releases/latest")))
            }
        }

        /** Saves an exported file (shopping list JPG / text) into Downloads. */
        @JavascriptInterface
        fun saveFile(name: String, mime: String, base64: String): Boolean {
            val bytes = try { Base64.decode(base64, Base64.DEFAULT) } catch (e: Exception) { return false }
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "nakup28-export" }
            val type = mime.ifEmpty { "application/octet-stream" }
            return try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safe)
                        put(MediaStore.Downloads.MIME_TYPE, type)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
                    runOnUiThread { Toast.makeText(this@MainActivity, "Uložené do Stiahnutých: $safe", Toast.LENGTH_LONG).show() }
                } else {
                    val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
                    val f = java.io.File(dir, safe)
                    f.writeBytes(bytes)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                    runOnUiThread {
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            this.type = type
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, safe))
                    }
                }
                true
            } catch (e: Exception) {
                false
            }
        }

        /** Share plain text through the system share sheet. */
        @JavascriptInterface
        fun shareText(title: String, text: String): Boolean = try {
            runOnUiThread {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, title); putExtra(Intent.EXTRA_TEXT, text)
                }, title))
            }
            true
        } catch (e: Exception) { false }
    }

    private fun setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(false)
            userAgentString = userAgentString + " NK28App"
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                camUri = null
                return try {
                    val base = params.createIntent()
                    val wantsImage = params.acceptTypes.any { it.startsWith("image") }
                    if (wantsImage) {
                        val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
                        val f = java.io.File(dir, "cam-" + System.currentTimeMillis() + ".jpg")
                        val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                        camUri = uri
                        val cam = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                            putExtra(MediaStore.EXTRA_OUTPUT, uri)
                            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        fileChooser.launch(Intent.createChooser(base, null).putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cam)))
                    } else fileChooser.launch(base)
                    true
                } catch (e: Exception) { fileCallback = null; camUri = null; false }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val u = request.url
                if (u.scheme == "https" && u.host in OWN_HOSTS) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) { }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {}

            override fun onPageFinished(view: WebView, url: String?) {
                view.settings.cacheMode = WebSettings.LOAD_DEFAULT
                CookieManager.getInstance().flush()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    // offline: try the stored copy of the app first, then the "no connection" page
                    if (!triedCacheFallback && view.settings.cacheMode != WebSettings.LOAD_CACHE_ONLY) {
                        triedCacheFallback = true
                        view.settings.cacheMode = WebSettings.LOAD_CACHE_ONLY
                        view.loadUrl(request.url.toString())
                        return
                    }
                    view.loadDataWithBaseURL(null, OFFLINE_HTML, "text/html", "utf-8", null)
                }
            }
        }

        webView.setDownloadListener { url, _, _, _, _ ->
            if (url.startsWith("http")) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
    }

    override fun onResume() { super.onResume(); webView.onResume() }
    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        webView.onPause()
    }
    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
