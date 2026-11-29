package app.n4hid.voicewriter

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.widget.Toast
import kotlin.math.abs

/**
 * Shows a draggable round mic bubble over every app. Tapping it opens a small panel
 * (the website's float.html inside a WebView) with language switch, mic, Translate and Copy.
 */
class FloatingService : Service() {

    companion object {
        @Volatile
        var running = false
        const val CHANNEL = "n4hid_float"
        const val ACTION_STOP = "app.n4hid.voicewriter.STOP"

        /** Remembers whether the user wants the floating mic on, so it can come back after a phone restart. */
        fun setWanted(ctx: Context, on: Boolean) {
            ctx.getSharedPreferences("n4hid", Context.MODE_PRIVATE).edit().putBoolean("float_on", on).apply()
        }

        fun isWanted(ctx: Context): Boolean =
            ctx.getSharedPreferences("n4hid", Context.MODE_PRIVATE).getBoolean("float_on", false)
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var root: FrameLayout
    private lateinit var bubble: ImageView
    private lateinit var dragBar: View
    private var pulse: ObjectAnimator? = null
    private lateinit var panel: FrameLayout
    private lateinit var web: WebView
    private lateinit var params: WindowManager.LayoutParams
    private val bubbleBg = GradientDrawable()
    private val bubbleRing = GradientDrawable()
    private var attached = false
    private lateinit var closeTarget: TextView
    private lateinit var closeParams: WindowManager.LayoutParams
    private var closeShown = false
    private var expanded = false
    private var savedX = 0
    private var savedY = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setWanted(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startAsForeground()
        } catch (e: Exception) {
            // Android refused a background start (for example right after boot on Android 14+): fall back to a tap-to-start notice.
            BootReceiver.notifyTapToStart(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_STICKY
        buildOverlay()
        running = true
        setWanted(this, true)
        return START_STICKY
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "ভাসমান মাইক", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, FloatingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        @Suppress("DEPRECATION")
        val notification = builder
            .setContentTitle("N4HID ভাসমান মাইক চালু")
            .setContentText("যেকোনো অ্যাপের ওপর মাইক দেখা যাচ্ছে")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "বন্ধ করুন", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notification)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility", "AddJavascriptInterface")
    private fun buildOverlay() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        root = FrameLayout(this)

        // the panel: website page inside a rounded container
        panel = FrameLayout(this)
        val panelBg = GradientDrawable()
        panelBg.setColor(Color.parseColor("#0B1030"))
        panelBg.cornerRadius = dp(22).toFloat()
        panelBg.setStroke(dp(1), Color.parseColor("#4B3FD1"))
        panel.background = panelBg
        panel.visibility = View.GONE
        panel.elevation = dp(10).toFloat()
        panel.clipToOutline = true

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0B1030"))
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.textZoom = 100
        s.userAgentString = s.userAgentString + " N4HIDApp/1.0"
        web.addJavascriptInterface(FloatBridge(), "N4HIDApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (isSiteHost(request.url.host)) return false
                openUrl(request.url.toString())
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                ui.post { request.grant(request.resources) }
            }
        }
        panel.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        web.loadUrl("$SITE/float.html")

        // native drag handle over the page header (everything except the right-hand close button)
        dragBar = View(this)
        panel.addView(dragBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(46)).also { it.rightMargin = dp(52) })
        dragBar.setOnTouchListener(object : View.OnTouchListener {
            private var sx = 0f; private var sy = 0f; private var ox = 0; private var oy = 0
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = params.x; oy = params.y; return true }
                    MotionEvent.ACTION_MOVE -> {
                        val dm = resources.displayMetrics
                        params.x = (ox + (e.rawX - sx).toInt()).coerceIn(0, maxOf(0, dm.widthPixels - params.width))
                        params.y = (oy + (e.rawY - sy).toInt()).coerceIn(0, maxOf(0, dm.heightPixels - dp(120)))
                        wm.updateViewLayout(root, params)
                        return true
                    }
                }
                return true
            }
        })

        // the bubble
        bubbleBg.shape = GradientDrawable.OVAL
        bubbleBg.setColor(Color.parseColor("#0B1030"))
        bubbleRing.shape = GradientDrawable.OVAL
        bubbleRing.setColor(Color.TRANSPARENT)
        bubbleRing.setStroke(dp(2), Color.parseColor("#22D3EE"))
        bubble = ImageView(this)
        bubble.setImageResource(R.mipmap.ic_launcher)
        bubble.scaleType = ImageView.ScaleType.CENTER_CROP
        bubble.background = bubbleBg
        bubble.foreground = bubbleRing
        bubble.clipToOutline = true
        bubble.elevation = dp(8).toFloat()

        root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(bubble, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 2002 = TYPE_PHONE (old Android); TYPE_APPLICATION_OVERLAY on Android 8+
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else 2002
        params = WindowManager.LayoutParams(dp(56), dp(56), type, collapsedFlags(), PixelFormat.TRANSLUCENT)
        params.gravity = Gravity.TOP or Gravity.START
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        val screenW = resources.displayMetrics.widthPixels
        params.x = screenW - dp(56)
        params.y = dp(220)
        savedX = params.x
        savedY = params.y

        bubble.setOnTouchListener(object : View.OnTouchListener {
            private var startX = 0f
            private var startY = 0f
            private var originX = 0
            private var originY = 0
            private var moved = false

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = e.rawX
                        startY = e.rawY
                        originX = params.x
                        originY = params.y
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - startX).toInt()
                        val dy = (e.rawY - startY).toInt()
                        if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                        if (moved) {
                            params.x = originX + dx
                            params.y = originY + dy
                            wm.updateViewLayout(root, params)
                            showCloseTarget(true)
                            closeTarget.scaleX = if (overCloseTarget()) 1.3f else 1f
                            closeTarget.scaleY = closeTarget.scaleX
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        val closing = moved && overCloseTarget()
                        showCloseTarget(false)
                        if (closing) { setWanted(this@FloatingService, false); stopSelf() } else if (moved) snapToEdge() else expand()
                        return true
                    }
                }
                return false
            }
        })

        // the "drag here to close" target, shown only while dragging
        closeTarget = TextView(this)
        closeTarget.text = "✕"
        closeTarget.textSize = 26f
        closeTarget.setTextColor(Color.WHITE)
        closeTarget.gravity = Gravity.CENTER
        val closeBg = GradientDrawable()
        closeBg.shape = GradientDrawable.OVAL
        closeBg.setColor(Color.parseColor("#EF4444"))
        closeBg.setStroke(dp(2), Color.WHITE)
        closeTarget.background = closeBg
        closeParams = WindowManager.LayoutParams(
            dp(64), dp(64), type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        closeParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        closeParams.y = dp(56)

        wm.addView(root, params)
        attached = true
    }

    private fun collapsedFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

    private fun expandedFlags(): Int = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

    private fun showCloseTarget(show: Boolean) {
        if (show == closeShown) return
        closeShown = show
        try {
            if (show) wm.addView(closeTarget, closeParams) else wm.removeView(closeTarget)
        } catch (e: Exception) {
            // ignore
        }
    }

    // true when the bubble is dragged onto the bottom-centre close target
    private fun overCloseTarget(): Boolean {
        val dm = resources.displayMetrics
        val bx = params.x + dp(28)
        val by = params.y + dp(28)
        val tx = dm.widthPixels / 2
        val ty = dm.heightPixels - dp(56) - dp(32) - dp(24)
        val dx = bx - tx
        val dy = by - ty
        return dx * dx + dy * dy < dp(90) * dp(90)
    }

    private fun snapToEdge() {
        val screenW = resources.displayMetrics.widthPixels
        params.x = if (params.x + dp(28) < screenW / 2) 0 else screenW - dp(56)
        val maxY = resources.displayMetrics.heightPixels - dp(120)
        if (params.y < 0) params.y = 0
        if (params.y > maxY) params.y = maxY
        savedX = params.x
        savedY = params.y
        wm.updateViewLayout(root, params)
    }

    private fun expand() {
        if (expanded) return
        expanded = true
        savedX = params.x
        savedY = params.y
        val dm = resources.displayMetrics
        val width = minOf(dm.widthPixels - dp(24), dp(296))
        val height = minOf((dm.heightPixels * 0.72f).toInt(), dp(470))
        bubble.visibility = View.GONE
        panel.visibility = View.VISIBLE
        params.width = width
        params.height = height
        params.flags = expandedFlags()
        params.x = (dm.widthPixels - width) / 2
        params.y = dp(60)
        wm.updateViewLayout(root, params)
        web.evaluateJavascript("window.n4Wake && window.n4Wake()", null)
    }

    private fun minimize() {
        if (!expanded) return
        expanded = false
        panel.visibility = View.GONE
        bubble.visibility = View.VISIBLE
        params.width = dp(56)
        params.height = dp(56)
        params.flags = collapsedFlags()
        params.x = savedX
        params.y = savedY
        wm.updateViewLayout(root, params)
    }

    private fun setRecording(flag: Boolean) {
        bubbleRing.setStroke(dp(if (flag) 3 else 2), Color.parseColor(if (flag) "#EF4444" else "#22D3EE"))
        pulse?.cancel()
        bubble.scaleX = 1f
        bubble.scaleY = 1f
        if (flag) {
            pulse = ObjectAnimator.ofPropertyValuesHolder(
                bubble,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.08f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.08f)
            ).apply {
                duration = 600
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        }
        bubble.invalidate()
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            // ignore
        }
    }

    /** The user swiped the app away: if the phone kills the process, ask it to bring the floating mic back shortly. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!isWanted(this)) return
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val pi = PendingIntent.getService(
                this, 3, Intent(this, FloatingService::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            am.set(android.app.AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + 1500, pi)
        } catch (e: Exception) {
            // not possible on this phone
        }
    }

    override fun onDestroy() {
        running = false
        showCloseTarget(false)
        try {
            if (attached) wm.removeView(root)
        } catch (e: Exception) {
            // already removed
        }
        attached = false
        try {
            web.destroy()
        } catch (e: Exception) {
            // ignore
        }
        super.onDestroy()
    }

    inner class FloatBridge {
        @android.webkit.JavascriptInterface
        fun copy(text: String) {
            ui.post {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("N4HID", text))
            }
        }

        @android.webkit.JavascriptInterface
        fun minimize() {
            ui.post { this@FloatingService.minimize() }
        }

        @android.webkit.JavascriptInterface
        fun close() {
            ui.post { setWanted(this@FloatingService, false); stopSelf() }
        }

        @android.webkit.JavascriptInterface
        fun recording(flag: Boolean) {
            ui.post { setRecording(flag) }
        }

        @android.webkit.JavascriptInterface
        fun openApp() {
            ui.post {
                val intent = Intent(this@FloatingService, MainActivity::class.java)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                startActivity(intent)
                this@FloatingService.minimize()
            }
        }

        @android.webkit.JavascriptInterface
        fun openExternal(url: String) {
            ui.post { openUrl(url) }
        }

        @android.webkit.JavascriptInterface
        fun toast(message: String) {
            ui.post { Toast.makeText(this@FloatingService, message, Toast.LENGTH_SHORT).show() }
        }
    }
}
