package app.hermes.webapps

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** The pointer you steer with the arrow keys. It fades out when idle. */
class CursorView(ctx: android.content.Context) : View(ctx) {
    var px = 0f; var py = 0f
    private var shownAt = 0L
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 10, 10, 20); style = Paint.Style.STROKE }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 77, 208, 225); style = Paint.Style.STROKE }
    private val d = ctx.resources.displayMetrics.density
    private val hide = Runnable { invalidate() }
    var on = true

    fun poke() { shownAt = SystemClock.uptimeMillis(); invalidate(); removeCallbacks(hide); postDelayed(hide, 4200) }

    override fun onDraw(c: Canvas) {
        if (!on) return
        val age = SystemClock.uptimeMillis() - shownAt
        if (age > 4000) return
        val a = if (age < 3000) 1f else 1f - (age - 3000) / 1000f
        fill.alpha = (255 * a).toInt(); edge.alpha = (230 * a).toInt(); ring.alpha = (90 * a).toInt()
        edge.strokeWidth = 2f * d; ring.strokeWidth = 5f * d
        c.drawCircle(px, py, 13f * d, ring)
        c.drawCircle(px, py, 8f * d, fill)
        c.drawCircle(px, py, 8f * d, edge)
        if (a < 1f) postInvalidateDelayed(40)
    }
}

class WebActivity : Activity() {
    private lateinit var app: WebApp
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private lateinit var cursor: CursorView
    private lateinit var splash: FrameLayout
    private lateinit var bar: View
    private var custom: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private val h = Handler(Looper.getMainLooper())
    private var cx = 0f; private var cy = 0f
    private var downAt = 0L
    private var pressing = false
    private var failedUrl: String? = null
    private var menu: AlertDialog? = null
    /** fullscreen video: false = OK plays/pauses and Left/Right seek, true = the arrow keys steer the pointer */
    private var fsPointer = false
    private var okLong = false
    private var moved = false
    private val okLongRun = Runnable { onOkHeld() }
    /** while a video is fullscreen the page is shown in a separate view; touches must go there, not to the hidden WebView */
    private fun target(): View = custom ?: web
    private var defaultUa = ""
    private var blocked = 0
    private val pageHost: String? get() = try { Uri.parse(web.url ?: app.url).host } catch (_: Exception) { null }
    private fun appHost(): String? = try { Uri.parse(app.url).host } catch (_: Exception) { null }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val a = resolveApp(intent)
        if (a == null) { Toast.makeText(this, "That web app no longer exists", Toast.LENGTH_LONG).show(); finish(); return }
        app = a
        build()
        load(app.url)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        val a = resolveApp(i) ?: return
        if (a.id != app.id || a.url != app.url) {
            app = a; applySettings(); decorate(); showSplash(); load(app.url)
            cx = root.width / 2f; cy = root.height / 2f; cursor.px = cx; cursor.py = cy
        }
    }

    private fun resolveApp(i: Intent): WebApp? {
        Apps.get(this, i.getStringExtra("id"))?.let { return it }
        val d = i.dataString ?: i.getStringExtra("url") ?: return null
        val u = Fetcher.webUrl(d) ?: return null
        return Apps.all(this).firstOrNull { it.url == u } ?: WebApp("tmp", Uri.parse(u).host ?: "Web", u, "", 0xFF203050.toInt())
    }

    // ------------------------------------------------------------------ building the screen

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun build() {
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        root.addView(web, ViewGroup.LayoutParams(-1, -1))
        defaultUa = web.settings.userAgentString

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        Shield.load(this)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(true)
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.allowFileAccess = false
        s.setSupportZoom(false)
        s.cacheMode = WebSettings.LOAD_DEFAULT
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, !app.shield)

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): android.webkit.WebResourceResponse? {
                if (!app.shield) return null
                Shield.await()
                val host = r.url.host
                if (!Shield.isBlocked(host, appHost()) || (r.isForMainFrame && Shield.sameSite(host, pageHost))) return null
                blocked++; Shield.blockedTotal.incrementAndGet()
                android.util.Log.d("Shield", "blocked " + host)
                val body = if (r.isForMainFrame) "<html><body style='background:#0b1020;color:#fff;font-family:sans-serif;text-align:center;padding-top:22vh'><h1 style='font-weight:300'>Blocked by the privacy shield</h1><p style='color:#9fb4c4;font-size:22px'>$host is an advertising or tracking address.</p><p style='color:#6f8294;font-size:18px'>Press Back to return.</p></body></html>" else ""
                return android.webkit.WebResourceResponse(if (r.isForMainFrame) "text/html" else "text/plain", "utf-8", 403, "Blocked", emptyMap(), java.io.ByteArrayInputStream(body.toByteArray()))
            }
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url.toString()
                if (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("about:") || u.startsWith("data:") || u.startsWith("blob:")) return false
                return true     // intent:, mailto:, market: ... are ignored on a TV
            }
            override fun onPageStarted(v: WebView, url: String, f: Bitmap?) { setBar(0.05f) }
            override fun onPageFinished(v: WebView, url: String) { setBar(1f); applyZoom(); hideSplash() }
            override fun onPageCommitVisible(v: WebView, url: String) { hideSplash() }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                if (r.isForMainFrame) showError(r.url.toString(), e.description.toString())
            }
        }
        // what a site's service worker asks for does not pass by the page's own client
        android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(object : android.webkit.ServiceWorkerClient() {
            override fun shouldInterceptRequest(r: WebResourceRequest): android.webkit.WebResourceResponse? {
                if (!app.shield) return null
                Shield.await()
                if (!Shield.isBlocked(r.url.host, appHost())) return null
                blocked++; Shield.blockedTotal.incrementAndGet()
                return android.webkit.WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
            }
        })
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, p: Int) { setBar(p / 100f); if (p >= 70) hideSplash() }
            override fun onShowCustomView(v: View, cb: CustomViewCallback) {
                if (custom != null) { cb.onCustomViewHidden(); return }
                custom = v; customCb = cb
                fsPointer = false
                if (app.cursor) flash("OK  play / pause     \u25C0 \u25B6  seek 10 s     hold OK  pointer", 3600)
                v.setBackgroundColor(Color.BLACK)
                root.addView(v, root.indexOfChild(cursor).coerceAtLeast(0), FrameLayout.LayoutParams(-1, -1))
                web.visibility = View.INVISIBLE
            }
            override fun onHideCustomView() { leaveCustom() }
            override fun onPermissionRequest(r: PermissionRequest) {
                // DRM video is fine; camera and microphone are not offered on a TV
                val ok = r.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
                if (ok.isNotEmpty()) r.grant(ok.toTypedArray()) else r.deny()
            }
            override fun onCreateWindow(v: WebView, dialog: Boolean, gesture: Boolean, msg: android.os.Message): Boolean {
                // pop-ups open in the same app window, but with the shield on only when the user caused them and they stay on the same site
                val t = WebView(this@WebActivity)
                fun route(u: String?) {
                    if (u.isNullOrBlank() || u == "about:blank") return
                    val host = try { Uri.parse(u).host } catch (_: Exception) { null }
                    if (app.shield && (!gesture || !Shield.sameSite(host, pageHost) || Shield.isBlocked(host, appHost()))) { blocked++; Shield.blockedTotal.incrementAndGet(); flash("Pop-up blocked"); return }
                    web.loadUrl(u)
                }
                t.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(w: WebView, r: WebResourceRequest): Boolean { route(r.url.toString()); return true }
                    override fun onPageStarted(w: WebView, url: String, f: Bitmap?) { route(url); w.stopLoading() }
                }
                (msg.obj as WebView.WebViewTransport).webView = t
                msg.sendToTarget()
                return true
            }
            override fun onConsoleMessage(m: ConsoleMessage?) = true
        }

        cursor = CursorView(this)
        root.addView(cursor, ViewGroup.LayoutParams(-1, -1))

        bar = View(this)
        root.addView(bar, FrameLayout.LayoutParams(0, (3 * resources.displayMetrics.density).toInt(), Gravity.TOP or Gravity.START))

        splash = FrameLayout(this)
        root.addView(splash, ViewGroup.LayoutParams(-1, -1))
        setContentView(root)
        applySettings()
        decorate()
        showSplash()
        immersive()
        root.post { cx = root.width / 2f; cy = root.height / 2f; cursor.px = cx; cursor.py = cy }
    }

    private fun decorate() {
        val ic = Apps.icon(this, app.id)
        try {
            if (Build_OK) setTaskDescription(ActivityManager.TaskDescription(app.name, ic, app.color or 0xFF000000.toInt()))
        } catch (_: Exception) {}
    }
    private val Build_OK get() = android.os.Build.VERSION.SDK_INT >= 21

    private fun showSplash() {
        splash.removeAllViews()
        splash.visibility = View.VISIBLE
        splash.alpha = 1f
        splash.setBackgroundColor(app.color or 0xFF000000.toInt())
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        Apps.icon(this, app.id)?.let { bm ->
            val iv = ImageView(this); iv.setImageBitmap(bm)
            val sz = (110 * resources.displayMetrics.density).toInt()
            col.addView(iv, LinearLayout.LayoutParams(sz, sz))
        }
        val lum = Color.red(app.color) * 0.3 + Color.green(app.color) * 0.59 + Color.blue(app.color) * 0.11
        col.addView(TextView(this).apply {
            text = app.name; setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTextColor(if (lum > 150) Color.BLACK else Color.WHITE); setPadding(0, (14 * resources.displayMetrics.density).toInt(), 0, 0)
        })
        splash.addView(col, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        h.removeCallbacks(splashTimeout); h.postDelayed(splashTimeout, 12000)
        bar.setBackgroundColor(Color.WHITE)
    }
    private val splashTimeout = Runnable { hideSplash() }
    private fun hideSplash() {
        if (splash.visibility != View.VISIBLE) return
        h.removeCallbacks(splashTimeout)
        splash.animate().alpha(0f).setDuration(260).withEndAction { splash.visibility = View.GONE }.start()
    }

    private fun setBar(f: Float) {
        val lp = bar.layoutParams as FrameLayout.LayoutParams
        lp.width = (root.width * f).toInt()
        bar.layoutParams = lp
        bar.visibility = if (f >= 1f) View.GONE else View.VISIBLE
        bar.setBackgroundColor(Color.argb(210, 255, 255, 255))
    }

    /** the settings that can change per app: layout (user agent), pointer */
    private fun applySettings() {
        val ua = defaultUa
        val chrome = Regex("Chrome/([0-9.]+)").find(ua)?.groupValues?.get(1) ?: "124.0.0.0"
        web.settings.userAgentString = if (app.desktop)
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chrome Safari/537.36"
        else ua.replace("; wv", "").replace("Version/4.0 ", "")
        cursor.on = app.cursor
        web.settings.javaScriptCanOpenWindowsAutomatically = !app.shield
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, !app.shield)
        cursor.invalidate()
    }

    private fun applyZoom() {
        if (app.zoom == 100) return
        web.evaluateJavascript("document.documentElement.style.zoom='${app.zoom / 100f}'", null)
    }

    private fun load(u: String) { failedUrl = null; web.loadUrl(u) }

    private fun showError(url: String, why: String) {
        failedUrl = url
        hideSplash()
        val html = "<html><body style='background:#0b1020;color:#fff;font-family:sans-serif;text-align:center;padding-top:22vh'>" +
            "<h1 style='font-weight:300'>Can't open this page</h1><p style='color:#9fb4c4;font-size:22px'>${Uri.parse(url).host}<br>$why</p>" +
            "<p style='color:#6f8294;font-size:18px'>Press Back, or hold Back for the menu and choose Reload</p></body></html>"
        web.loadDataWithBaseURL(url, html, "text/html", "utf-8", url)
    }

    private fun immersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onWindowFocusChanged(f: Boolean) { super.onWindowFocusChanged(f); if (f) immersive() }
    override fun onResume() { super.onResume(); web.onResume(); web.resumeTimers() }
    override fun onPause() { super.onPause(); CookieManager.getInstance().flush() }
    override fun onDestroy() { try { web.destroy() } catch (_: Exception) {}; super.onDestroy() }

    private fun leaveCustom() {
        val v = custom ?: return
        root.removeView(v); custom = null
        customCb?.onCustomViewHidden(); customCb = null
        web.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------ the remote

    private fun isMenuKey(k: Int) = k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_INFO || k == KeyEvent.KEYCODE_SETTINGS ||
        k == KeyEvent.KEYCODE_GUIDE || k == KeyEvent.KEYCODE_PROG_YELLOW || k == KeyEvent.KEYCODE_TV_CONTENTS_MENU

    override fun dispatchKeyEvent(ev: KeyEvent): Boolean {
        val k = ev.keyCode
        if (menu?.isShowing == true) return super.dispatchKeyEvent(ev)
        if (isMenuKey(k)) { if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) showMenu(); return true }
        when (k) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> { if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) videoControl("toggle"); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) videoControl("play"); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> { if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) videoControl("pause"); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> { if (ev.action == KeyEvent.ACTION_DOWN) videoControl("+15"); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> { if (ev.action == KeyEvent.ACTION_DOWN) videoControl("-15"); return true }
        }
        if (k == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(ev)       // handled in onKeyDown / onKeyUp below
        val isOk = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER
        val isArrow = k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT
        if (app.cursor && custom != null && !fsPointer) {
            // fullscreen video, remote mode: what every TV player does
            if (isOk) {
                if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) { okLong = false; h.removeCallbacks(okLongRun); h.postDelayed(okLongRun, 650) }
                else if (ev.action == KeyEvent.ACTION_DOWN && !okLong) { h.removeCallbacks(okLongRun); onOkHeld() }     // key auto-repeat = held
                else if (ev.action == KeyEvent.ACTION_UP) { h.removeCallbacks(okLongRun); if (!okLong) videoControl("toggle") }
                return true
            }
            if (isArrow) {
                if (ev.action == KeyEvent.ACTION_DOWN) when (k) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (ev.repeatCount == 0 || ev.repeatCount % 6 == 0) videoControl("-10")
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (ev.repeatCount == 0 || ev.repeatCount % 6 == 0) videoControl("+10")
                    else -> if (ev.repeatCount == 0) flash("OK  play / pause     \u25C0 \u25B6  seek 10 s     hold OK  pointer", 3000)
                }
                return true
            }
        } else if (app.cursor) {
            if (isArrow) {
                if (ev.action == KeyEvent.ACTION_DOWN) moveCursor(k, ev.repeatCount)
                return true
            }
            if (isOk) {
                // a press is a mouse click; holding it keeps the button down (drag, long press)
                if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) {
                    press(true); moved = false; okLong = false
                    if (custom != null) { h.removeCallbacks(okLongRun); h.postDelayed(okLongRun, 700) }     // fullscreen: holding without moving goes back to remote mode
                } else if (ev.action == KeyEvent.ACTION_DOWN && custom != null && !okLong) { h.removeCallbacks(okLongRun); onOkHeld() }
                else if (ev.action == KeyEvent.ACTION_UP) { h.removeCallbacks(okLongRun); if (!okLong) press(false) }
                return true
            }
        }
        return super.dispatchKeyEvent(ev)
    }

    override fun onKeyDown(k: Int, ev: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_BACK) { ev.startTracking(); return true }
        return super.onKeyDown(k, ev)
    }

    override fun onKeyLongPress(k: Int, ev: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_BACK) { showMenu(); return true }
        return super.onKeyLongPress(k, ev)
    }

    override fun onKeyUp(k: Int, ev: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_BACK && ev.isTracking && !ev.isCanceled) {
            when {
                custom != null -> leaveCustom()
                web.canGoBack() -> web.goBack()
                else -> finish()
            }
            return true
        }
        return super.onKeyUp(k, ev)
    }

    private fun moveCursor(k: Int, rep: Int) {
        val d = resources.displayMetrics.density
        val step = (5f + minOf(rep, 24) * 1.3f) * d
        val w = root.width.toFloat(); val hgt = root.height.toFloat()
        val edge = 22f * d
        var dx = 0f; var dy = 0f
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT -> dx = -step; KeyEvent.KEYCODE_DPAD_RIGHT -> dx = step
            KeyEvent.KEYCODE_DPAD_UP -> dy = -step; else -> dy = step
        }
        // pushing against a screen edge scrolls the page under the pointer
        val canScroll = custom == null
        if (canScroll && dy > 0 && cy >= hgt - edge) { scroll(0f, -1f); return }
        if (canScroll && dy < 0 && cy <= edge) { scroll(0f, 1f); return }
        if (canScroll && dx > 0 && cx >= w - edge) { scroll(-1f, 0f); return }
        if (canScroll && dx < 0 && cx <= edge) { scroll(1f, 0f); return }
        cx = (cx + dx).coerceIn(0f, w - 1); cy = (cy + dy).coerceIn(0f, hgt - 1)
        cursor.px = cx; cursor.py = cy; cursor.poke()
        val now = SystemClock.uptimeMillis()
        if (pressing) {
            moved = true
            val e = MotionEvent.obtain(downAt, now, MotionEvent.ACTION_MOVE, cx, cy, 0); e.source = InputDevice.SOURCE_TOUCHSCREEN
            target().dispatchTouchEvent(e); e.recycle()
        } else {
            val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, cx, cy, 0); e.source = InputDevice.SOURCE_MOUSE
            target().dispatchGenericMotionEvent(e); e.recycle()
        }
    }

    private fun scroll(h: Float, v: Float) {
        cursor.poke()
        val now = SystemClock.uptimeMillis()
        val pp = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        // scroll at the pointer's column (rows for sideways scrolling) but across the middle of the screen, so dialogs and
        // panels that don't reach the screen edge still scroll
        val sx = if (v != 0f) cx else root.width / 2f
        val sy = if (v != 0f) root.height / 2f else cy
        val pc = MotionEvent.PointerCoords().apply { x = sx; y = sy; setAxisValue(MotionEvent.AXIS_VSCROLL, v * 2f); setAxisValue(MotionEvent.AXIS_HSCROLL, h * 2f) }
        val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(pp), arrayOf(pc), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        target().dispatchGenericMotionEvent(e); e.recycle()
    }

    private fun onOkHeld() {
        if (custom == null) return
        if (!fsPointer) { okLong = true; fsPointer = true; flash("Pointer on     hold OK  back to play / pause", 2600); cursor.poke() }
        else if (!moved && pressing) {
            okLong = true; fsPointer = false
            val now = SystemClock.uptimeMillis()
            val e = MotionEvent.obtain(downAt, now, MotionEvent.ACTION_CANCEL, cx, cy, 0); e.source = InputDevice.SOURCE_TOUCHSCREEN
            target().dispatchTouchEvent(e); e.recycle(); pressing = false
            flash("OK  play / pause     \u25C0 \u25B6  seek 10 s", 2600)
        }
    }

    private fun press(down: Boolean) {
        cursor.poke()
        val now = SystemClock.uptimeMillis()
        if (down) { downAt = now; pressing = true } else if (!pressing) return else pressing = false
        val e = MotionEvent.obtain(downAt, now, if (down) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_UP, cx, cy, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        target().dispatchTouchEvent(e); e.recycle()
    }

    // ------------------------------------------------------------------ video

    private val badge by lazy {
        TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); setTextColor(Color.WHITE); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            val d = resources.displayMetrics.density
            setPadding((22 * d).toInt(), (10 * d).toInt(), (22 * d).toInt(), (10 * d).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 40 * d; setColor(Color.argb(200, 12, 16, 28)) }
            alpha = 0f
        }
    }
    private var badgeAdded = false

    private fun flash(text: String, hold: Long = 1400) {
        if (!badgeAdded) { root.addView(badge, root.indexOfChild(cursor).coerceAtLeast(0) + 1, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (36 * resources.displayMetrics.density).toInt() }); badgeAdded = true }
        badge.text = text; badge.animate().cancel(); badge.alpha = 1f
        badge.animate().alpha(0f).setStartDelay(hold).setDuration(400).start()
    }

    /**
     * Play / pause / seek the video on the page. Works when the player is a normal <video> on the page or in a same-site frame.
     * Players embedded from another site are out of reach for page scripts, so there a click in the middle of the screen is
     * sent instead, which toggles playback in nearly every player.
     */
    private fun videoControl(cmd: String) {
        val js = "(function(cmd){function all(d,o){try{d.querySelectorAll('video').forEach(function(v){o.push(v)});d.querySelectorAll('iframe').forEach(function(f){try{if(f.contentDocument)all(f.contentDocument,o)}catch(e){}})}catch(e){}return o}" +
            "var v=all(document,[]);if(!v.length)return 'none';" +
            "var b=v.filter(function(x){return !x.paused&&!x.ended})[0]||v.sort(function(a,c){return c.videoWidth*c.videoHeight-a.videoWidth*a.videoHeight})[0];" +
            "if(cmd=='toggle'){b.paused?b.play():b.pause()}else if(cmd=='play'){b.play()}else if(cmd=='pause'){b.pause()}else{b.currentTime=Math.max(0,b.currentTime+parseFloat(cmd))}" +
            "return (cmd.charAt(0)=='+'||cmd.charAt(0)=='-')?cmd:(b.paused?'paused':'playing')})('" + cmd + "')"
        web.evaluateJavascript(js) { r ->
            val res = r?.trim('"') ?: "none"
            when {
                res == "paused" -> flash("\u275A\u275A  Paused")
                res == "playing" -> flash("\u25B6  Playing")
                res.startsWith("+") || res.startsWith("-") -> flash(if (res.startsWith("+")) "\u23E9  +" + res.substring(1) + " s" else "\u23EA  \u2212" + res.substring(1) + " s")
                cmd == "toggle" || cmd == "play" || cmd == "pause" -> { tapCentre(); flash("\u25B6 / \u275A\u275A") }
            }
        }
    }

    private fun tapCentre() {
        val x = root.width / 2f; val y = root.height / 2f
        val t = SystemClock.uptimeMillis()
        val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0); d.source = InputDevice.SOURCE_TOUCHSCREEN
        target().dispatchTouchEvent(d); d.recycle()
        h.postDelayed({
            val t2 = SystemClock.uptimeMillis()
            val u = MotionEvent.obtain(t, t2, MotionEvent.ACTION_UP, x, y, 0); u.source = InputDevice.SOURCE_TOUCHSCREEN
            target().dispatchTouchEvent(u); u.recycle()
        }, 60)
    }

    // ------------------------------------------------------------------ menu

    private fun dlg() = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)

    private fun showMenu() {
        class Item(val label: String, val act: () -> Unit)
        val items = ArrayList<Item>()
        items += Item("\u25B6 / \u275A\u275A  Play or pause the video") { videoControl("toggle") }
        if (custom != null) {
            items += Item("Fullscreen keys: " + (if (fsPointer) "pointer" else "remote (OK = play / pause)") + "  (switch)") { fsPointer = !fsPointer; flash(if (fsPointer) "Pointer on" else "OK  play / pause     \u25C0 \u25B6  seek 10 s", 2200) }
            items += Item("Leave fullscreen") { leaveCustom() }
        }
        items += Item("Privacy shield (ads, trackers, pop-ups): " + (if (app.shield) Shield.state() + "  ·  $blocked blocked" else "Off")) { app.shield = !app.shield; save(); applySettings(); Toast.makeText(this, if (app.shield) "Privacy shield on" else "Privacy shield off", Toast.LENGTH_SHORT).show(); web.reload() }
        items += Item("Reload") { if (failedUrl != null) load(failedUrl!!) else web.reload() }
        items += Item("Go to the start page") { load(app.url) }
        items += Item("Open another address…") { askAddress() }
        items += Item("Pointer (arrow keys move a mouse): " + (if (app.cursor) "On" else "Off")) { app.cursor = !app.cursor; save(); applySettings(); Toast.makeText(this, if (app.cursor) "Pointer on" else "Pointer off: arrow keys move focus", Toast.LENGTH_SHORT).show() }
        items += Item("Layout: " + (if (app.desktop) "Desktop" else "Mobile")) { app.desktop = !app.desktop; save(); applySettings(); web.reload() }
        items += Item("Zoom in  (now ${app.zoom}%)") { app.zoom = minOf(200, app.zoom + 10); save(); applyZoom(); Toast.makeText(this, "Zoom ${app.zoom}%", Toast.LENGTH_SHORT).show() }
        items += Item("Zoom out  (now ${app.zoom}%)") { app.zoom = maxOf(50, app.zoom - 10); save(); if (app.zoom == 100) web.reload() else applyZoom(); Toast.makeText(this, "Zoom ${app.zoom}%", Toast.LENGTH_SHORT).show() }
        items += Item("Close this app") { finish() }
        menu = dlg().setTitle(app.name).setItems(items.map { it.label }.toTypedArray()) { _, i -> items[i].act() }.show()
    }

    private fun save() { if (app.id != "tmp") Apps.update(this, app) }

    private fun askAddress() {
        val et = EditText(this).apply { setSingleLine(true); setText(web.url ?: app.url); setSelectAllOnFocus(true); inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI }
        menu = dlg().setTitle("Open address").setView(et)
            .setPositiveButton("Go") { _, _ -> Fetcher.webUrl(et.text.toString())?.let { load(it) } ?: Toast.makeText(this, "That doesn't look like a web address", Toast.LENGTH_LONG).show() }
            .setNegativeButton("Cancel", null).show()
    }
}
