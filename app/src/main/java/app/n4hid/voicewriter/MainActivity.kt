package app.n4hid.voicewriter

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

const val SITE = "https://n4hid-voice-writer.web.app"

fun isSiteHost(host: String?): Boolean {
    if (host == null) return false
    return host == "n4hid-voice-writer.web.app" || host == "n4hid-voice-writer.firebaseapp.com"
}

class MainActivity : Activity() {

    companion object {
        const val REQ_FILE = 11
        const val REQ_MIC = 12
        const val REQ_OVERLAY = 13
        const val REQ_NOTIF = 14
    }

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null
    private var wantFloating = false

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.textZoom = 100 // ignore the phone's font-size setting so the design stays the same
        s.userAgentString = s.userAgentString + " N4HIDApp/1.0"
        CookieManager.getInstance().setAcceptCookie(true)
        web.addJavascriptInterface(AppBridge(), "N4HIDApp")

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (isSiteHost(request.url.host)) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (e: Exception) {
                    // no app can open it
                }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val needsMic = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (needsMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        pendingPermission = request
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                    } else {
                        request.grant(request.resources)
                    }
                }
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    startActivityForResult(params.createIntent(), REQ_FILE)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        if (savedInstanceState == null) web.loadUrl("$SITE/#studio") else web.restoreState(savedInstanceState)
        if (intent?.getBooleanExtra("start_floating", false) == true) web.post { beginFloating() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    // ---- floating mic start-up: overlay permission -> mic permission -> notification permission -> service
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra("start_floating", false) == true) beginFloating()
    }

    private fun beginFloating() {
        wantFloating = true
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "\"অন্য অ্যাপের ওপর দেখান\" অনুমতিটি চালু করে ফিরে আসুন", Toast.LENGTH_LONG).show()
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                REQ_OVERLAY
            )
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        launchFloating()
    }

    private fun launchFloating() {
        wantFloating = false
        val intent = Intent(this, FloatingService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        // Many phones (Oppo, Realme, Xiaomi, Vivo...) kill background apps unless battery limits are lifted. Ask once.
        if (Build.VERSION.SDK_INT >= 23) {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val prefs = getSharedPreferences("n4hid", Context.MODE_PRIVATE)
            if (!pm.isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("battery_asked", false)) {
                prefs.edit().putBoolean("battery_asked", true).apply()
                try {
                    Toast.makeText(this, "ভাসমান মাইক সবসময় চালু রাখতে \"অনুমতি দিন\" চাপুন", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    return
                } catch (e: Exception) {
                    // this phone has no such screen: continue
                }
            }
        }
        moveTaskToBack(true)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE -> {
                fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
                fileCallback = null
            }
            REQ_OVERLAY -> {
                if (wantFloating) {
                    if (Settings.canDrawOverlays(this)) beginFloating() else wantFloating = false
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_MIC -> {
                val pending = pendingPermission
                if (pending != null) {
                    if (granted) pending.grant(pending.resources) else pending.deny()
                    pendingPermission = null
                }
                if (wantFloating) {
                    if (granted) {
                        beginFloating()
                    } else {
                        wantFloating = false
                        Toast.makeText(this, "মাইকের অনুমতি ছাড়া ভাসমান মাইক চলবে না", Toast.LENGTH_LONG).show()
                    }
                }
            }
            REQ_NOTIF -> if (wantFloating) launchFloating()
        }
    }

    inner class AppBridge {
        @android.webkit.JavascriptInterface
        fun startFloating() {
            runOnUiThread { beginFloating() }
        }

        @android.webkit.JavascriptInterface
        fun stopFloating() {
            runOnUiThread { FloatingService.setWanted(this@MainActivity, false); stopService(Intent(this@MainActivity, FloatingService::class.java)) }
        }

        @android.webkit.JavascriptInterface
        fun isFloating(): Boolean = FloatingService.running

        @android.webkit.JavascriptInterface
        fun copy(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("N4HID", text))
            }
        }

        @android.webkit.JavascriptInterface
        fun openExternal(url: String) {
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: Exception) {
                    // ignore
                }
            }
        }

        @android.webkit.JavascriptInterface
        fun shareText(text: String) {
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND)
                send.type = "text/plain"
                send.putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(send, "লেখা শেয়ার / সেভ করুন"))
            }
        }

        @android.webkit.JavascriptInterface
        fun version(): String = "1.0"
    }
}
