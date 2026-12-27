package com.autotube.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.text.TextUtils
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * The car screen: YouTube's mobile site (or Prime Video, if turned on) in a WebView, a
 * rail of big buttons on the left (made for wide car displays), our own keyboard, a full-screen
 * video mode and the driving cover. Used by both the Android Auto CarActivity and the phone preview.
 */
@SuppressLint("ViewConstructor", "SetJavaScriptEnabled")
class CarScreen(
    ctx: Context,
    private val inCar: Boolean,
    /** Plays on in the background with a media session, like in the car (phone preview: test builds only). */
    private val carLike: Boolean = inCar,
) : FrameLayout(ctx) {

    private val prefs = Prefs(ctx)
    private val main = Handler(Looper.getMainLooper())
    private val rail = LinearLayout(ctx)
    private val content = FrameLayout(ctx)
    private var web: CarWebView = CarWebView(ctx)
    private var baseUa = ""
    private val fullscreenBox = FrameLayout(ctx)
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private val keyboard: CarKeyboard
    private val driveCover: LinearLayout
    private val coverTitle = TextView(ctx)
    private val coverText = TextView(ctx)
    private val toastView = TextView(ctx)
    private val playBtn: ImageButton
    private val fullBtn: ImageButton
    private val appsBtn: ImageButton
    private val appsPanel = LinearLayout(ctx)
    private val fullTouch = View(ctx)
    private val fullBar = LinearLayout(ctx)
    private lateinit var fullPlayBtn: ImageButton
    private lateinit var muteBtn: ImageButton
    private val seek = SeekBar(ctx)
    private val elapsed = TextView(ctx)
    private val total = TextView(ctx)
    private var seeking = false
    private var fullMode = false
    // Browser: address bar above the page, ad blocking.
    private val webColumn = LinearLayout(ctx)
    private val addrBar = LinearLayout(ctx)
    private val addrText = TextView(ctx)
    private val shieldText = TextView(ctx)
    private lateinit var desktopBtn: ImageButton
    private lateinit var starBtn: ImageButton
    private val blocked = AtomicInteger()
    @Volatile private var pageIsWeb = false
    @Volatile private var adBlockOn = prefs.adBlock
    private var playing = false
    private var destroyed = false
    private val guard = DriveGuard(ctx) { onDriveState(it) }
    private val bridgeListener: (String) -> Unit = { open(it) }
    private val hideToast = Runnable { toastView.visibility = GONE }
    private val hideFullBar = Runnable { if (!seeking) fullBar.visibility = GONE }
    private val fullTick: Runnable = object : Runnable {
        override fun run() {
            if (destroyed || !fullMode || fullBar.visibility != VISIBLE) return
            refreshMediaState()
            main.postDelayed(this, 500)
        }
    }

    /** Keeps the media card's time and length current while playing. */
    private val mediaTick: Runnable = object : Runnable {
        override fun run() {
            if (destroyed || !playing) return
            refreshMediaState()
            main.postDelayed(this, 5000)
        }
    }

    /** The media session's (and steering wheel's) controls act on the page's video. */
    private val mediaPlayer = object : CarMedia.Player {
        override fun play() = runVideo("if(v&&v.paused)v.play();")
        override fun pause() = runVideo("if(v&&!v.paused)v.pause();")
        override fun skip(seconds: Double) = mediaJs("skip", seconds)
        override fun seekTo(seconds: Double) = mediaJs("seek", seconds)

        private fun runVideo(js: String) {
            if (!destroyed) web.evaluateJavascript("(function(){$JS_MAIN_VIDEO $js})()") { main.postDelayed({ refreshMediaState() }, 300) }
        }

        private fun mediaJs(action: String, value: Double) {
            if (!destroyed) web.evaluateJavascript("$JS_MEDIA_CMD('$action', $value)") { main.postDelayed({ refreshMediaState() }, 300) }
        }
    }

    /**
     * The picture (and browsing) is allowed only once the phone's GPS says the car is parked,
     * unless the user turned the driving lock off on the phone.
     */
    private val locked get() =
        !prefs.noticeAccepted || (prefs.driveLock && guard.state != DriveGuard.State.PARKED)

    /** The service of the page on screen (decides home, search and user agent). */
    private val service get() = Service.forUrl(web.url ?: prefs.lastUrl)

    private val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    private var railOnRight = false
    private val loadBar = android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal)
    private lateinit var errorCover: LinearLayout
    private val errorTitle = TextView(ctx)
    private val errorText = TextView(ctx)
    private var failedUrl: String? = null
    private var appliedTextZoom = -1
    /** Audio delay (ms) last pushed into the YouTube page; -1 = not yet. */
    private var appliedSyncMs = -1

    // ---- Auto lip sync (microphone measurement) ----
    private var autoMeasuring = false
    private var autoMeasureGen = 0
    private var autoNextAt = 0L
    private var autoStable = 0
    private var autoMiss = 0
    private var autoLastOn = false
    private data class SyncVote(val ms: Int, val at: Long)
    private val autoVotes = ArrayList<SyncVote>()
    private var autoApplying = false
    /** Manual value chosen before any raw measurement was known; becomes the learned target on the next one. */
    private var autoManualTarget = -1

    /** Video page that already went to full screen by itself (so leaving full screen sticks). */
    private var autoFullUrl: String? = null

    /** AutoTube's button bar on the left or the right of the page (phone setting). */
    private fun placeRail(right: Boolean) {
        railOnRight = right
        row.removeAllViews()
        if (right) row.addView(content, LinearLayout.LayoutParams(0, MATCH, 1f))
        row.addView(rail, LinearLayout.LayoutParams(dp(76), MATCH))
        if (!right) row.addView(content, LinearLayout.LayoutParams(0, MATCH, 1f))
    }

    private val net by lazy { context.getSystemService(android.net.ConnectivityManager::class.java) }

    /** Internet came back while the "couldn't load" screen is up: try again by itself. */
    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            main.postDelayed({ if (!destroyed && errorCover.visibility == VISIBLE) retryFailed() }, 1500)
        }
    }

    private fun online(): Boolean = try {
        net?.getNetworkCapabilities(net?.activeNetwork)
            ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (e: Exception) { true }

    private fun showLoadError(url: String?, description: String) {
        if (destroyed) return
        failedUrl = url
        loadBar.visibility = GONE
        setPlaying(false)
        if (online()) {
            errorTitle.text = "Couldn't open this page"
            errorText.text = "$description\nCheck the address, or try again in a moment."
        } else {
            errorTitle.text = "No internet connection"
            errorText.text = "AutoTube reloads by itself when the phone is back online."
        }
        errorCover.visibility = VISIBLE
        errorCover.bringToFront()
        if (inCar) CarLog.add(context, "page failed: $description")
    }

    private fun retryFailed() {
        errorCover.visibility = GONE
        val u = failedUrl ?: web.url
        if (u == null || u.startsWith("chrome-error") || u.startsWith("data:")) load(prefs.lastUrl ?: YouTubeLinks.HOME) else load(u)
    }

    private fun buildErrorCover() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(BG)
        isClickable = true
        setPadding(dp(32), dp(24), dp(32), dp(24))
        addView(errorTitle.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        addView(errorText.apply {
            setTextColor(0xFFA0A6AA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(22))
        })
        addView(TextView(context).apply {
            text = "Try again"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(36), dp(16), dp(36), dp(16))
            background = context.pressable(0xFF1F8F83.toInt(), ACCENT, 30)
            setOnClickListener { retryFailed() }
        }, LinearLayout.LayoutParams(WRAP, WRAP))
    }

    init {
        setBackgroundColor(BG)
        addView(row, LayoutParams(MATCH, MATCH))

        rail.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(RAIL)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        placeRail(prefs.railRight)

        // The page, with the browser's address bar above it (shown only for web pages).
        webColumn.orientation = LinearLayout.VERTICAL
        content.addView(webColumn, LayoutParams(MATCH, MATCH))
        buildAddressBar()
        webColumn.addView(addrBar, LinearLayout.LayoutParams(MATCH, dp(56)))
        webColumn.addView(web, LinearLayout.LayoutParams(MATCH, 0, 1f))

        // Loading: a thin bar along the top of the page while it loads.
        loadBar.apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x00000000)
            visibility = GONE
        }
        content.addView(loadBar, LayoutParams(MATCH, dp(4), Gravity.TOP))

        // A page that can't load (no internet, site down): a clear message and Try again, instead
        // of the browser's error page. With no internet it also retries by itself when it's back.
        errorCover = buildErrorCover().apply { visibility = GONE }
        content.addView(errorCover, LayoutParams(MATCH, MATCH))

        // Full screen: the page shows only the video; a tap anywhere brings up the control bar.
        fullTouch.apply {
            visibility = GONE
            isClickable = true
            setOnClickListener { showFullBar() }
        }
        content.addView(fullTouch, LayoutParams(MATCH, MATCH))
        buildFullBar()
        content.addView(fullBar, LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
            setMargins(dp(14), 0, dp(14), dp(14))
        })

        appsPanel.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = GONE
            isClickable = true
            setBackgroundColor(0xF0101214.toInt())
            setOnClickListener { visibility = GONE }
        }
        content.addView(appsPanel, LayoutParams(MATCH, MATCH))

        keyboard = CarKeyboard(ctx, ::onKeyboardDone, ::closeKeyboard).apply { visibility = GONE }
        content.addView(keyboard, LayoutParams(MATCH, MATCH))

        driveCover = buildDriveCover().apply { visibility = GONE }
        content.addView(driveCover, LayoutParams(MATCH, MATCH))

        // Real fullscreen (the site's own fullscreen button) covers the rail too.
        fullscreenBox.setBackgroundColor(Color.BLACK)
        fullscreenBox.visibility = GONE
        addView(fullscreenBox, LayoutParams(MATCH, MATCH))

        toastView.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = context.pressable(0xE6303437.toInt(), 0xE6303437.toInt(), 20)
            visibility = GONE
        }
        addView(toastView, LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(24)
        })

        railButton(R.drawable.ic_back, "Back") { handleBack() }
        railButton(R.drawable.ic_home, "Home") { if (!blockedWhileLocked()) load(service.home) }
        railButton(R.drawable.ic_search, "Search") { if (!blockedWhileLocked()) openSearch() }
        playBtn = railButton(R.drawable.ic_play, "Play or pause") { togglePlay() }
        fullBtn = railButton(R.drawable.ic_fit, "Full screen video") { if (!blockedWhileLocked()) setFull(true) }
        appsBtn = railButton(R.drawable.ic_apps, "YouTube, Prime Video, Browser") { if (!blockedWhileLocked()) showApps() }
        updateAppsButton()

        setupWeb(web)
        Thread { AdBlock.ensureLoaded(context.applicationContext) }.start()
    }

    // ---------------------------------------------------------------- full-screen controls

    /** [exit] [-10 s] [play] [+10 s] 0:42 ━━━━●━━━━ 3:15 [mute] */
    private fun buildFullBar() {
        fullBar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
            isClickable = true // taps on the bar's gaps don't fall through to the video
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = context.pressable(0xE6181A1B.toInt(), 0xE6181A1B.toInt(), 22)
            addView(barButton(R.drawable.ic_fit_exit, "Exit full screen") { setFull(false) })
            addView(barButton(R.drawable.ic_rewind, "Back 10 seconds") { mediaCmd("skip", -10.0) })
            fullPlayBtn = barButton(R.drawable.ic_play, "Play or pause") { togglePlay(); showFullBar() }
            addView(fullPlayBtn)
            addView(barButton(R.drawable.ic_forward, "Forward 10 seconds") { mediaCmd("skip", 10.0) })
            for (t in listOf(elapsed, total)) t.apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                gravity = Gravity.CENTER
                text = "0:00"
            }
            addView(elapsed, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(10), 0, dp(4), 0) })
            seek.apply {
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(0xFF2BB3A3.toInt())
                thumbTintList = android.content.res.ColorStateList.valueOf(0xFF2BB3A3.toInt())
                setPadding(dp(18), dp(14), dp(18), dp(14))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                        if (fromUser) elapsed.text = clock(p / 1000.0)
                    }
                    override fun onStartTrackingTouch(s: SeekBar) {
                        seeking = true
                        main.removeCallbacks(hideFullBar)
                    }
                    override fun onStopTrackingTouch(s: SeekBar) {
                        seeking = false
                        mediaCmd("seek", s.progress / 1000.0)
                    }
                })
            }
            addView(seek, LinearLayout.LayoutParams(0, dp(56), 1f))
            addView(total, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(4), 0, dp(10), 0) })
            muteBtn = barButton(R.drawable.ic_volume_up, "Mute or unmute") { mediaCmd("mute", 0.0) }
            addView(muteBtn)
        }
    }

    /** Reads the video's time, length, play and mute state into the bar. */
    private fun refreshMediaState() {
        web.evaluateJavascript(JS_MEDIA_STATE) { r ->
            if (destroyed || r == null || r == "null") return@evaluateJavascript
            try {
                val o = JSONObject(r)
                val t = o.optDouble("t", 0.0)
                val d = o.optDouble("d", -1.0)
                setPlaying(!o.optBoolean("p", true))
                if (carLike) {
                    CarMedia.setPosition(t, d)
                    // The page's own media info (YouTube Music: song, artist, album cover).
                    val mt = o.optString("mt").trim()
                    if (mt.isNotEmpty()) {
                        pageMediaInfo = true
                        val url = web.url.orEmpty()
                        CarMedia.setInfo(
                            mt, o.optString("ma").trim().ifEmpty { service.label },
                            if (YouTubeLinks.isWatchPage(url)) YouTubeLinks.videoId(url) else null,
                            o.optString("mi").takeIf { it.startsWith("https://") },
                        )
                    }
                }
                muteBtn.setImageResource(if (o.optBoolean("m")) R.drawable.ic_volume_off else R.drawable.ic_volume_up)
                if (d > 0) {
                    seek.isEnabled = true
                    seek.max = (d * 1000).toInt().coerceAtLeast(1)
                    if (!seeking) { seek.progress = (t * 1000).toInt(); elapsed.text = clock(t) }
                    total.text = clock(d)
                } else { // live stream: no length to seek in
                    seek.isEnabled = false
                    seek.progress = 0
                    elapsed.text = clock(t)
                    total.text = "LIVE"
                }
            } catch (e: Exception) { Log.d(TAG, "media state: $e") }
        }
    }

    private fun mediaCmd(action: String, value: Double) {
        web.evaluateJavascript("$JS_MEDIA_CMD('$action', $value)") { main.postDelayed({ refreshMediaState() }, 150) }
        showFullBar()
    }

    private fun clock(sec: Double): String {
        val s = sec.toLong().coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    // ---------------------------------------------------------------- browser

    /** [shield 12] [address ........] [desktop] [bookmark] [reload] */
    private fun buildAddressBar() {
        addrBar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(RAIL)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            visibility = GONE
        }
        addrBar.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_shield)
            setColorFilter(0xFF2BB3A3.toInt())
            setPadding(dp(8), dp(10), dp(2), dp(10))
        }, LinearLayout.LayoutParams(dp(34), MATCH))
        shieldText.apply {
            setTextColor(0xFF9FD8D1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER_VERTICAL
        }
        addrBar.addView(shieldText, LinearLayout.LayoutParams(WRAP, MATCH).apply { setMargins(0, 0, dp(8), 0) })
        addrText.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            background = context.pressable(0xFF26292B.toInt(), 0xFF34393C.toInt(), 12)
            setOnClickListener { if (!blockedWhileLocked()) openAddress(web.url?.takeIf { it != Service.START_URL } ?: "") }
        }
        addrBar.addView(addrText, LinearLayout.LayoutParams(0, MATCH, 1f))
        desktopBtn = barButton(R.drawable.ic_desktop, "Desktop site") {
            prefs.webDesktop = !prefs.webDesktop
            toast(if (prefs.webDesktop) "Desktop site" else "Mobile site")
            web.url?.let { if (it != Service.START_URL) load(it) }
            updateAddressBar()
        }
        starBtn = barButton(R.drawable.ic_star_border, "Bookmark") { toggleBookmark() }
        for (b in listOf(desktopBtn, starBtn, barButton(R.drawable.ic_refresh, "Reload") { web.reload() })) {
            addrBar.addView(b, LinearLayout.LayoutParams(dp(60), MATCH).apply { setMargins(dp(4), 0, 0, 0) })
        }
    }

    private fun updateAddressBar() {
        val url = web.url
        val isWeb = Service.forUrl(url) == Service.WEB
        addrBar.visibility = if (isWeb && !fullMode) VISIBLE else GONE
        if (!isWeb) return
        addrText.text = if (url == null || url == Service.START_URL) "Search or type a web address"
        else url.removePrefix("https://").removePrefix("http://").removePrefix("www.")
        shieldText.text = if (adBlockOn) blocked.get().toString() else "off"
        desktopBtn.alpha = if (prefs.webDesktop) 1f else 0.45f
        starBtn.setImageResource(if (prefs.bookmarks.any { it.second == url }) R.drawable.ic_star else R.drawable.ic_star_border)
    }

    private fun openAddress(initial: String) {
        keyboard.open(initial, true, "the web or type an address", suggest = false)
    }

    private fun toggleBookmark() {
        val url = web.url ?: return
        if (url == Service.START_URL) return toast("Open a site first, then tap the star to keep it")
        val list = prefs.bookmarks
        prefs.bookmarks = if (list.any { it.second == url }) {
            toast("Bookmark removed")
            list.filter { it.second != url }
        } else {
            toast("Bookmarked: it's on the browser's start page")
            list + ((Uri.parse(url).host?.removePrefix("www.") ?: url) to url) // short tile name: the site
        }
        updateAddressBar()
    }

    /** The browser's start page: a search box and big tiles (bookmarks first, then suggestions). */
    private fun showStartPage() {
        fun esc(s: String) = TextUtils.htmlEncode(s)
        val tiles = StringBuilder()
        prefs.bookmarks.forEach { (title, url) ->
            tiles.append("<div class='t'><a href='${esc(url)}'><b>${esc(title.take(1).uppercase())}</b>${esc(title.take(40))}</a>" +
                "<span class='x' onclick=\"AutoTube.removeBookmark(${esc(JSONObject.quote(url))})\">×</span></div>")
        }
        DEFAULT_SITES.forEach { (title, url) ->
            tiles.append("<div class='t'><a href='${esc(url)}'><b>${esc(title.take(1))}</b>${esc(title)}</a></div>")
        }
        val html = """<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>
            <style>
            body{background:#0f0f0f;color:#fff;font-family:sans-serif;margin:0;padding:22px}
            .s{background:#26292b;border-radius:16px;padding:22px 26px;font-size:24px;color:#9aa0a4;margin-bottom:22px}
            .g{display:grid;grid-template-columns:repeat(auto-fill,minmax(170px,1fr));gap:16px}
            .t{position:relative}
            .t a{display:flex;flex-direction:column;align-items:center;gap:10px;background:#1c1f21;border-radius:16px;
              padding:20px 8px;color:#fff;text-decoration:none;font-size:18px;text-align:center}
            .t b{display:flex;width:58px;height:58px;border-radius:29px;background:#1f8f83;align-items:center;
              justify-content:center;font-size:28px}
            .x{position:absolute;top:4px;right:10px;font-size:26px;color:#9aa0a4;padding:4px 8px}
            </style></head><body>
            <div class='s' onclick='AutoTube.openAddress()'>🔍&nbsp; Search or type a web address</div>
            <div class='g'>$tiles</div></body></html>"""
        web.loadDataWithBaseURL(Service.START_URL, html, "text/html", "utf-8", Service.START_URL)
    }

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        Bridge.attach(bridgeListener)
        try { net?.registerDefaultNetworkCallback(netCallback) } catch (e: Exception) { Log.w(TAG, "network callback", e) }
        if (carLike) CarMedia.attach(context, mediaPlayer)
        guard.start()
        onDriveState(guard.state)
        main.postDelayed(recheck, RECHECK_MS)
        main.postDelayed(syncTick, SYNC_MS)
        val pending = prefs.takePending()
        val last = prefs.lastUrl
        val url = when {
            pending != null -> pending
            last != null && YouTubeLinks.isWatchPage(last) && prefs.lastTime > 10 ->
                YouTubeLinks.watch(YouTubeLinks.videoId(last)!!, "${prefs.lastTime}s")
            last != null -> last
            else -> YouTubeLinks.HOME
        }
        load(url)
    }

    /** Phone preview only: pause when the phone app goes to the background. */
    fun pause() { web.onPause() }
    fun resume() { web.onResume() }

    /**
     * Android Auto put another app in front (for example the map was tapped). The video keeps
     * playing; the car log records whether it really did, for the next problem report.
     */
    fun carHidden() {
        if (destroyed) return
        CarLog.add(context, "car hidden, playing=$playing")
        main.postDelayed({
            if (!destroyed) web.evaluateJavascript(JS_MEDIA_STATE) { r -> CarLog.add(context, "5 s after hiding: video $r") }
        }, 5000)
    }

    fun carShown() {
        if (destroyed) return
        CarLog.add(context, "car shown, playing=$playing")
        // Android Auto gives the screen a fresh drawing surface. Something still (an album cover,
        // a paused video) asks for no new frame, and the screen once stayed black: redraw it all.
        main.post(redrawAll)
        main.postDelayed(redrawAll, 400)
        main.postDelayed(redrawAll, 1500)
    }

    private val redrawAll = Runnable {
        if (destroyed) return@Runnable
        fun walk(v: View) {
            v.invalidate()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(this)
        requestLayout()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        if (carLike) CarMedia.detach(mediaPlayer)
        try { net?.unregisterNetworkCallback(netCallback) } catch (e: Exception) { /* not registered */ }
        Bridge.detach(bridgeListener)
        guard.stop()
        keyboard.shutdown()
        main.removeCallbacksAndMessages(null)
        exitFullscreen()
        web.stopLoading()
        web.loadUrl("about:blank")
        webColumn.removeView(web)
        web.destroy()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (inCar) CarLog.add(context, "car screen size ${oldw}x$oldh -> ${w}x$h")
    }

    /** @return true if Back was used up here (keyboard, apps, fullscreen, page history). */
    fun handleBack(): Boolean {
        when {
            keyboard.visibility == VISIBLE -> closeKeyboard()
            appsPanel.visibility == VISIBLE -> appsPanel.visibility = GONE
            customView != null -> exitFullscreen()
            fullMode -> setFull(false)
            web.canGoBack() -> web.goBack()
            else -> return false
        }
        return true
    }

    // ---------------------------------------------------------------- actions

    fun open(url: String) {
        if (destroyed) return
        if (keyboard.visibility == VISIBLE) closeKeyboard()
        appsPanel.visibility = GONE
        exitFullscreen()
        load(url)
    }

    /** Loads [url] with the user agent its site needs (desktop for Prime Video, browser's choice for web). */
    private fun load(url: String) {
        pageIsWeb = Service.forUrl(url) == Service.WEB
        setPlaying(false) // the new page reports its own video state
        if (url == Service.START_URL) return showStartPage()
        val ua = userAgentFor(url)
        if (web.settings.userAgentString != ua) web.settings.userAgentString = ua
        web.loadUrl(url)
    }

    private fun userAgentFor(url: String?): String {
        val s = Service.forUrl(url)
        val desktop = s.desktop || (s == Service.WEB && prefs.webDesktop)
        return if (desktop) Service.desktopUserAgent(baseUa) else Service.mobileUserAgent(baseUa)
    }

    private fun togglePlay() {
        web.evaluateJavascript(JS_TOGGLE_PLAY) { r ->
            Log.d(TAG, "toggle play -> $r")
            when (r?.trim('"')) {
                "none" -> toast("No video on this page")
                "play" -> setPlaying(true)
                "pause" -> setPlaying(false)
            }
        }
    }

    private fun setPlaying(p: Boolean) {
        if (p != playing) {
            Log.d(TAG, "playing=$p")
            val url = web.url
            if (p && prefs.autoFull && !fullMode && customView == null && !locked &&
                Service.forUrl(url) == Service.YOUTUBE && YouTubeLinks.isWatchPage(url) && url != autoFullUrl
            ) {
                autoFullUrl = url
                main.post { if (!destroyed && !fullMode) setFull(true) }
            }
            if (p) {
                // First auto lip-sync check a few seconds after playback starts.
                autoNextAt = SystemClock.elapsedRealtime() + 2500
            }
            if (carLike) {
                if (p) { updateMediaInfo(); main.removeCallbacks(mediaTick); main.postDelayed(mediaTick, 1000) }
                CarMedia.setPlaying(p)
            }
        }
        playing = p
        val icon = if (p) R.drawable.ic_pause else R.drawable.ic_play
        playBtn.setImageResource(icon)
        fullPlayBtn.setImageResource(icon)
    }

    /** The page publishes its own media info (see refreshMediaState), better than its title. */
    private var pageMediaInfo = false

    /** Title, site and picture for the media card, from the page title (until the page has its own). */
    private fun updateMediaInfo() {
        if (!carLike || destroyed) return
        if (pageMediaInfo) return refreshMediaState()
        val url = web.url ?: return
        if (url == Service.START_URL) return
        val s = service
        val t = web.title.orEmpty().removeSuffix(" - YouTube").trim()
            .takeUnless { it.isEmpty() || it.startsWith("http") || it == "YouTube" } ?: s.label
        CarMedia.setInfo(t, s.label, if (s == Service.YOUTUBE && YouTubeLinks.isWatchPage(url)) YouTubeLinks.videoId(url) else null)
    }

    /** Full screen: hides our rail and everything on the page except the video. */
    private fun setFull(on: Boolean) {
        if (on) {
            web.evaluateJavascript("document.getElementsByTagName('video').length") { n ->
                if ((n?.toIntOrNull() ?: 0) == 0) {
                    toast("Open a video first")
                } else if (!destroyed) {
                    applyFull(true)
                    showFullBar()
                    toast("Tap the screen for controls. Back leaves full screen")
                }
            }
        } else {
            applyFull(false)
        }
    }

    private fun applyFull(on: Boolean) {
        fullMode = on
        rail.visibility = if (on) GONE else VISIBLE
        fullTouch.visibility = if (on) VISIBLE else GONE
        if (!on) {
            main.removeCallbacks(hideFullBar)
            fullBar.visibility = GONE
        }
        web.evaluateJavascript("$JS_FIT($on)", null)
        updateAddressBar()
        if (inCar) CarLog.add(context, "full screen $on")
    }

    private fun showFullBar() {
        if (!fullMode) return
        val wasHidden = fullBar.visibility != VISIBLE
        fullBar.visibility = VISIBLE
        fullBar.bringToFront()
        main.removeCallbacks(hideFullBar)
        main.postDelayed(hideFullBar, 5000)
        if (wasHidden) { main.removeCallbacks(fullTick); main.post(fullTick) }
    }

    private fun openSearch() {
        val s = service
        if (s == Service.WEB) openAddress("") else keyboard.open("", true, s.label, suggest = s == Service.YOUTUBE)
    }

    // ---------------------------------------------------------------- services

    private fun updateAppsButton() {
        appsBtn.visibility = if (prefs.services.size > 1) VISIBLE else GONE
    }

    private fun showApps() {
        appsPanel.removeAllViews()
        prefs.services.forEach { s ->
            appsPanel.addView(TextView(context).apply {
                text = s.label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                typeface = Typeface.DEFAULT_BOLD
                val c = when (s) {
                    Service.YOUTUBE -> 0xFFB3261E.toInt()
                    Service.PRIME -> 0xFF1A6FB0.toInt()
                    Service.WEB -> 0xFF1F8F83.toInt()
                }
                background = context.pressable(c, 0xFF3A3E41.toInt(), 18)
                setOnClickListener {
                    appsPanel.visibility = GONE
                    if (fullMode) applyFull(false)
                    load(s.home)
                }
            }, LinearLayout.LayoutParams(dp(200), dp(130)).apply { setMargins(dp(12), 0, dp(12), 0) })
        }
        appsPanel.visibility = VISIBLE
    }

    private fun blockedWhileLocked(): Boolean {
        if (locked) toast(if (guard.state == DriveGuard.State.MOVING) "Not while the car is moving" else coverTitle.text.toString())
        return locked
    }

    // ---------------------------------------------------------------- keyboard

    private fun onKeyboardDone(text: String, search: Boolean) {
        closeKeyboard()
        if (search) {
            if (text.isBlank()) return
            val s = service
            // Browser: a web address opens directly; anything else is a Google search.
            load(if (s == Service.WEB) Service.webAddress(text) ?: s.search(text) else s.search(text))
        } else {
            web.evaluateJavascript("$JS_SET_INPUT(${JSONObject.quote(text)})", null)
        }
    }

    private fun closeKeyboard() {
        keyboard.visibility = GONE
        web.evaluateJavascript(JS_BLUR, null)
    }

    // ---------------------------------------------------------------- driving lock

    private var lastDriveState = guard.state

    /** Pushes the phone's audio-delay setting into the YouTube page (only YouTube pages get JS). */
    private fun applySyncDelay(ms: Int) {
        appliedSyncMs = ms
        if (Service.forUrl(web.url) != Service.YOUTUBE) return
        web.evaluateJavascript("window.__atSync&&window.__atSync.set($ms)", null)
        if (inCar) CarLog.add(context, "audio delay $ms ms")
    }

    /**
     * Pushes the phone's audio-delay changes into the page quickly (manual slider) and runs the
     * auto lip-sync schedule: while a YouTube video plays and auto is on, measure the real delay
     * with the phone microphone about every 12–60 s and adjust the delay when it shifts.
     */
    private val syncTick: Runnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            val autoOn = prefs.syncAuto
            if (autoOn != autoLastOn) {
                autoLastOn = autoOn
                autoVotes.clear(); autoStable = 0; autoMiss = 0
                if (!autoOn) autoManualTarget = -1
                autoNextAt = if (autoOn) SystemClock.elapsedRealtime() + 2500 else 0
            }
            val ms = prefs.syncDelayMs
            if (ms != appliedSyncMs) {
                applySyncDelay(ms)
                if (!autoApplying && prefs.syncAuto) {
                    // The user moved the slider while auto is on: learn the correction between the
                    // raw microphone measurement and what actually looks in sync by eye/ear. Future
                    // auto targets are raw + bias, so auto keeps tracking shifts without fighting
                    // the manual tuning.
                    val rawVotes = autoVotes.map { it.ms }
                    val lastRaw = prefs.syncLastRawMs
                    val newBias: Int? = when {
                        rawVotes.isNotEmpty() -> ms - medianInt(rawVotes)
                        lastRaw >= 0 -> ms - lastRaw
                        else -> null
                    }
                    if (newBias != null) {
                        prefs.syncBiasMs = newBias
                        autoManualTarget = -1
                        autoLog("auto sync: manual $ms ms → learned correction ${newBias} ms (raw ~${ms - newBias})")
                    } else {
                        // No raw measurement yet: use this manual value as the target for the next one.
                        autoManualTarget = ms
                        autoLog("auto sync: manual $ms ms → will learn correction on the next measurement")
                    }
                    autoStable = 0
                    autoNextAt = SystemClock.elapsedRealtime() + 2500
                }
            }
            maybeAutoMeasure()
            main.postDelayed(this, SYNC_MS)
        }
    }

    private fun setDelayFromAuto(ms: Int) {
        val v = ms.coerceIn(0, 1000)
        autoApplying = true
        try {
            prefs.syncDelayMs = v
            applySyncDelay(v)
        } finally { autoApplying = false }
    }

    private fun autoLog(msg: String) {
        Log.d(TAG, msg)
        if (inCar) CarLog.add(context, msg)
    }

    private fun maybeAutoMeasure() {
        if (destroyed || autoMeasuring || !prefs.syncAuto) return
        val now = SystemClock.elapsedRealtime()
        if (autoNextAt == 0L) { autoNextAt = now + 2500; return }
        if (now < autoNextAt) return
        if (!playing) return
        if (Service.forUrl(web.url) != Service.YOUTUBE) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            autoNextAt = now + 30000
            return
        }
        startAutoMeasure()
    }

    private fun startAutoMeasure() {
        autoMeasuring = true
        val gen = ++autoMeasureGen
        autoLog("auto sync: measuring")
        // Hint for the correlation search: the raw (pre-correction) delay we expect.
        val votes = autoVotes.map { it.ms }
        val lastRaw = prefs.syncLastRawMs
        val hint = (when {
            votes.isNotEmpty() -> medianInt(votes)
            lastRaw >= 0 -> lastRaw
            else -> prefs.syncDelayMs - prefs.syncBiasMs
        }).coerceIn(0, 1000)
        web.evaluateJavascript("window.__atSync&&window.__atSync.measure($AUTO_MEAS_SEC, $hint)", null)
        main.postDelayed({
            if (gen == autoMeasureGen && autoMeasuring) {
                autoMeasuring = false
                onAutoResult(org.json.JSONObject().put("err", "timeout"))
            }
        }, (AUTO_MEAS_SEC + 17) * 1000L)
    }

    /** Result of one measurement from the page: {ms, conf, ratio, ok, split} or {err}. */
    private fun onAutoResult(o: org.json.JSONObject) {
        autoMeasuring = false
        if (destroyed || !prefs.syncAuto) return
        val now = SystemClock.elapsedRealtime()
        val err = o.optString("err", "")
        if (err.isNotEmpty()) {
            if (err == "microphone silenced") {
                autoNextAt = now + 10000
                autoLog("auto sync: no result ($err), retry in 10 s")
            } else if (err == "video too quiet" || err == "recording too short") {
                // Quiet intro or short pause: the page checks the loudness first (no microphone
                // recording when silent), so look again soon — the delay is kept unchanged.
                autoNextAt = now + 4000
                autoLog("auto sync: $err, checking again in 4 s")
            } else {
                autoMiss++
                if (autoMiss >= 3) autoVotes.clear()
                autoNextAt = now + minOf(20000L, 3000L shl minOf(autoMiss - 1, 3))
                autoLog("auto sync: no result ($err), retry in ${(autoNextAt - now) / 1000} s")
            }
            return
        }
        val raw = o.optInt("ms", -1)
        val conf = o.optDouble("conf", 0.0)
        val ratio = o.optDouble("ratio", 0.0)
        val split = o.optBoolean("split", false)
        val ok = o.optBoolean("ok", false) || (conf >= 0.4 && split)
        val edge = o.optBoolean("edge", false)
        if (raw < 0 || edge || !ok) {
            autoMiss++
            if (autoMiss >= 3) autoVotes.clear()
            autoNextAt = now + minOf(20000L, 3000L shl minOf(autoMiss - 1, 3))
            autoLog("auto sync: unreliable ${raw} ms (conf=$conf ratio=$ratio split=$split), retry in ${(autoNextAt - now) / 1000} s")
            return
        }
        autoMiss = 0
        if (autoManualTarget >= 0) {
            val target = autoManualTarget
            autoManualTarget = -1
            prefs.syncBiasMs = target - raw
            prefs.syncLastRawMs = raw
            autoVotes.clear()
            autoLog("auto sync: manual $target ms → learned correction ${target - raw} ms (raw $raw)")
        }
        val bias = prefs.syncBiasMs
        // Values in the "applied" scale: corrected for what the microphone path adds.
        val ms = (raw + bias).coerceIn(0, 1000)
        val current = prefs.syncDelayMs
        // Votes are raw microphone values (expire after 2 minutes so a previous connection can't count).
        autoVotes.removeAll { now - it.at > 120_000L }
        autoVotes.add(SyncVote(raw, now))
        while (autoVotes.size > 6) autoVotes.removeAt(0)
        val rawMedian = medianInt(autoVotes.map { it.ms })
        prefs.syncLastRawMs = rawMedian
        val biasTag = if (bias != 0) " (raw $raw, correction $bias)" else ""
        var changed = false
        var pending = false
        if (Math.abs(ms - current) <= AUTO_NEAR_MS) {
            val group = autoVotes.filter { Math.abs(it.ms - raw) <= AUTO_AGREE_MS }.map { it.ms }.sorted()
            if (group.size >= 2) {
                val med = (medianInt(group) + bias).coerceIn(0, 1000)
                if (Math.abs(med - current) > AUTO_FINE_MS) {
                    setDelayFromAuto(med)
                    autoVotes.clear(); autoVotes.addAll(group.map { SyncVote(it, now) })
                    autoStable = 0; changed = true
                    autoLog("auto sync: tuned $current → $med ms (median of ${group.size})$biasTag")
                } else {
                    autoVotes.removeAll { v -> Math.abs(v.ms + bias - current) > AUTO_NEAR_MS && now - v.at > 20_000L }
                    autoStable++
                    autoLog("auto sync: confirmed $current ms (median $med)$biasTag")
                }
            } else {
                autoStable++
                autoLog("auto sync: confirmed $current ms ($ms)$biasTag")
            }
        } else {
            val cand = autoVotes.filter { Math.abs(it.ms - raw) <= AUTO_AGREE_MS }.map { it.ms }.sorted()
            if (cand.size >= 2) {
                val med = (medianInt(cand) + bias).coerceIn(0, 1000)
                autoVotes.clear(); autoVotes.addAll(cand.map { SyncVote(it, now) })
                setDelayFromAuto(med)
                autoStable = 0; changed = true
                autoLog("auto sync: changed $current → $med ms (${cand.size} measurements)$biasTag")
            } else {
                autoStable = 0
                pending = true
                autoLog("auto sync: candidate $ms ms (1/2)$biasTag, checking again")
            }
        }
        // Keep checking throughout playback, not only at the start: 10 s while settling, then
        // 20–30 s once the delay is stable, so a shift mid-video is still tracked.
        autoNextAt = now + when {
            changed || pending -> 2500L
            autoStable >= 4 -> 30000L
            autoStable >= 2 -> 20000L
            else -> 10000L
        }
    }

    private fun medianInt(a: List<Int>): Int {
        if (a.isEmpty()) return 0
        val s = a.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else Math.round((s[n / 2 - 1] + s[n / 2]) / 2.0).toInt()
    }

    /** Starts the native microphone recording; the loudness curve goes back to the page's measure(). */
    private fun startMicRecording(seconds: Double) {
        if (destroyed) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            deliverMic(org.json.JSONObject().put("err", "no microphone permission").toString()); return
        }
        val secs = seconds.coerceIn(3.0, 15.0)
        Thread({
            val json = try { recordMic(secs) } catch (e: Exception) {
                org.json.JSONObject().put("err", "microphone error").toString()
            }
            main.post { if (!destroyed) deliverMic(json) }
        }, "autotube-mic").start()
    }

    private fun deliverMic(json: String) {
        web.evaluateJavascript("window.__atSync&&window.__atSync._mic($json)", null)
    }

    /**
     * Records the phone microphone with AudioRecord (no audio focus taken, so playback keeps going;
     * getUserMedia would pause media in Android Auto). Returns only a loudness curve: RMS every
     * 10 ms and the epoch time of its first sample. Nothing is saved or sent anywhere.
     */
    private fun recordMic(seconds: Double): String {
        val sr = 16000
        val binMs = 10
        val bin = sr * binMs / 1000
        val bins = Math.round(seconds * 1000 / binMs).toInt()
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return org.json.JSONObject().put("err", "microphone unavailable").toString()
        var rec: AudioRecord? = null
        try {
            rec = AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr / 2))
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                return org.json.JSONObject().put("err", "microphone busy").toString()
            }
            rec.startRecording()
            val buf = ShortArray(bin)
            val env = DoubleArray(bins)
            var firstReadNano = 0L
            var tsFrame = -1L
            var tsNano = 0L
            val ats = AudioTimestamp()
            val deadline = System.nanoTime() + (bins.toLong() * binMs + 3000) * 1_000_000L
            for (i in 0 until bins) {
                var got = 0
                while (got < bin) {
                    if (System.nanoTime() > deadline) {
                        return org.json.JSONObject().put("err", "microphone stalled").toString()
                    }
                    val n = rec.read(buf, got, bin - got)
                    if (n <= 0) return org.json.JSONObject().put("err", "microphone read error $n").toString()
                    got += n
                }
                if (i == 0) firstReadNano = System.nanoTime()
                var sum = 0.0
                for (s in buf) { val v = s / 32768.0; sum += v * v }
                env[i] = Math.sqrt(sum / bin)
                if (tsFrame < 0 && i >= 20 && rec.getTimestamp(ats, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    tsFrame = ats.framePosition; tsNano = ats.nanoTime
                }
            }
            val readNano = firstReadNano - binMs * 1_000_000L
            var t0Nano = if (tsFrame >= 0) tsNano - Math.round(tsFrame * 1e9 / sr) else readNano
            if (Math.abs(t0Nano - readNano) > 300_000_000L) t0Nano = readNano
            val t0 = System.currentTimeMillis() - (System.nanoTime() - t0Nano) / 1e6
            val sb = StringBuilder(env.size * 8 + 64)
            sb.append("{\"t0\":").append(String.format(java.util.Locale.ROOT, "%.1f", t0))
            sb.append(",\"dev\":\"phone mic\",\"ts\":").append(tsFrame >= 0)
            sb.append(",\"env\":[")
            for (i in env.indices) {
                if (i > 0) sb.append(',')
                sb.append(String.format(java.util.Locale.ROOT, "%.4f", env[i]))
            }
            sb.append("]}")
            return sb.toString()
        } catch (e: SecurityException) {
            return org.json.JSONObject().put("err", "no microphone permission").toString()
        } catch (e: Exception) {
            return org.json.JSONObject().put("err", "microphone error").toString()
        } finally {
            try { rec?.stop() } catch (e: Exception) {}
            try { rec?.release() } catch (e: Exception) {}
        }
    }

    /** Picks up setup done on the phone while this screen is open (notice, location, services). */
    private val recheck: Runnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            if (guard.state == DriveGuard.State.NO_PERMISSION && DriveGuard.hasLocation(context)) guard.start()
            onDriveState(guard.state)
            updateAppsButton()
            adBlockOn = prefs.adBlock
            if (prefs.railRight != railOnRight) placeRail(prefs.railRight)
            applyTextZoom()
            main.postDelayed(this, RECHECK_MS)
        }
    }

    private fun onDriveState(s: DriveGuard.State) {
        if (destroyed) return
        val wasMoving = lastDriveState == DriveGuard.State.MOVING
        lastDriveState = s
        if (locked) {
            setCoverText(s)
            keyboard.visibility = GONE
            appsPanel.visibility = GONE
            exitFullscreen()
            driveCover.visibility = VISIBLE
        } else if (driveCover.visibility == VISIBLE) {
            driveCover.visibility = GONE
            if (wasMoving) toast("Parked: video is back")
        }
    }

    private fun setCoverText(s: DriveGuard.State) {
        val (title, text) = when {
            !prefs.noticeAccepted -> "Finish setup on your phone" to
                "Open AutoTube on the phone once and read the short notice."
            s == DriveGuard.State.MOVING -> "Video hidden while the car is moving" to
                "Sound keeps playing. The picture comes back when you stop."
            s == DriveGuard.State.NO_PERMISSION -> "Location permission needed" to
                "Video is shown only when the phone's GPS says the car is parked. Open AutoTube on the " +
                "phone and allow location (\"Allow all the time\"). Sound keeps playing."
            s == DriveGuard.State.NO_GPS -> "Turn on the phone's location" to
                "Video is shown only when the phone's GPS says the car is parked. Sound keeps playing."
            inCar && !DriveGuard.hasBackgroundLocation(context) -> "Checking that the car is parked…" to
                "No GPS reading yet. If this stays, open AutoTube on the phone and set location to " +
                "\"Allow all the time\". Sound keeps playing."
            else -> "Checking that the car is parked…" to
                "Waiting for the phone's GPS (a few seconds; slower indoors). Sound keeps playing."
        }
        coverTitle.text = title
        coverText.text = text
    }

    private fun buildDriveCover() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.BLACK)
        isClickable = true
        setPadding(dp(24), dp(24), dp(24), dp(24))
        addView(coverTitle.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        addView(coverText.apply {
            setTextColor(0xFFA0A6AA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(20))
        })
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_play)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = context.pressable(0xFF1F8F83.toInt(), 0xFF2BB3A3.toInt(), 40)
            contentDescription = "Play or pause"
            setOnClickListener { togglePlay() }
        }, LinearLayout.LayoutParams(dp(80), dp(80)))
    }

    // ---------------------------------------------------------------- site fullscreen

    private fun exitFullscreen() {
        val v = customView ?: return
        customView = null
        fullscreenBox.removeView(v)
        fullscreenBox.visibility = GONE
        val cb = customCallback
        customCallback = null
        try { cb?.onCustomViewHidden() } catch (e: Exception) { Log.w(TAG, "onCustomViewHidden", e) }
    }

    // ---------------------------------------------------------------- web view

    private fun setupWeb(w: CarWebView) {
        // Debug builds only: lets chrome://inspect (DevTools over adb) look inside the page.
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
        w.setBackgroundColor(BG)
        w.keepAwake = carLike
        if (inCar) w.onLifecycle = { CarLog.add(context, it) }
        w.isLongClickable = false
        w.setOnLongClickListener { true }
        w.isHapticFeedbackEnabled = false
        w.settings.apply {
            if (baseUa.isEmpty()) baseUa = userAgentString
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(false)
            // New windows: links that open a new tab (with a tap) load here; script pop-ups are dropped.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = Service.mobileUserAgent(baseUa)
            if (Build.VERSION.SDK_INT >= 33) isAlgorithmicDarkeningAllowed = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(w, true)
        }
        w.addJavascriptInterface(JsApi(), "AutoTube")
        w.webViewClient = Client()
        w.webChromeClient = Chrome()
        // The page's renderer stays "important" even while Android Auto shows another app, so
        // Android is less likely to kill it (the sound plays on, and returning is instant).
        try { w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) } catch (e: Exception) { }
        appliedTextZoom = -1
        applyTextZoom()
    }

    /** Page text size from the phone setting (100 / 120 / 140 %). */
    private fun applyTextZoom() {
        val z = prefs.textZoom.coerceIn(80, 200)
        if (z == appliedTextZoom) return
        appliedTextZoom = z
        web.settings.textZoom = z
    }

    /** The WebView renderer can be killed under memory pressure; rebuild instead of crashing. */
    private fun recreateWeb() {
        if (destroyed) return
        exitFullscreen()
        if (fullMode) applyFull(false)
        val old = web
        webColumn.removeView(old)
        try { old.destroy() } catch (e: Exception) { Log.w(TAG, "destroy", e) }
        web = CarWebView(context)
        setupWeb(web)
        webColumn.addView(web, LinearLayout.LayoutParams(MATCH, 0, 1f))
        load(prefs.lastUrl ?: YouTubeLinks.HOME)
    }

    private fun remember(url: String?) {
        if (url == null || !url.startsWith("http") || url == Service.START_URL) return
        if (url != prefs.lastUrl) {
            prefs.lastUrl = url
            prefs.lastTime = 0
        }
    }

    private inner class Client : WebViewClient() {
        /** Google's sign-in pages must never load in the car WebView (it exposes a JS bridge). */
        private fun isGoogleAccountsUrl(url: String?): Boolean {
            if (url == null) return false
            val u = try { Uri.parse(url) } catch (e: Exception) { return false }
            val h = u.host?.lowercase() ?: return false
            if (h == "accounts.google.com" || h == "accounts.youtube.com") return true
            return (h == "google.com" || h.endsWith(".google.com")) && (u.path ?: "").startsWith("/accounts")
        }

        /** Open Google sign-in in its own clean phone WebView (SignInActivity), not in the car. */
        private fun sendSignInToPhone() {
            if (locked) return
            toast("Sign in on the phone: Apps on the car screen → Sign in to YouTube")
            try {
                val i = Intent(context, SignInActivity::class.java)
                    .putExtra(SignInActivity.EXTRA_SERVICE, Service.YOUTUBE.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
            } catch (e: Exception) { Log.w(TAG, "open sign-in", e) }
        }

        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val u = req.url
            when (u.scheme?.lowercase()) {
                "http", "https" -> {
                    if (!req.isForMainFrame) return false
                    // Never load Google's sign-in pages in the car WebView: it has the AutoTube JS
                    // bridge and page scripts. Sign in on the phone in the clean SignInActivity.
                    if (isGoogleAccountsUrl(u.toString())) {
                        main.post { sendSignInToPhone() }
                        return true
                    }
                    // Browser: don't follow redirects / taps to ad and pop-up domains.
                    if (adBlockOn && pageIsWeb && AdBlock.isBlocked(u.host)) {
                        blocked.incrementAndGet()
                        main.post { toast("Blocked an ad page"); updateAddressBar() }
                        return true
                    }
                    pageIsWeb = Service.forUrl(u.toString()) == Service.WEB
                    // Crossing between YouTube / Prime Video / web needs the other user agent.
                    if (userAgentFor(u.toString()) == view.settings.userAgentString) return false
                    main.post { load(u.toString()) }
                }
                "vnd.youtube" -> {
                    val id = u.schemeSpecificPart?.substringBefore('?')?.trim('/')
                    if (id != null && id.length == 11) load(YouTubeLinks.watch(id))
                }
                "intent" -> try {
                    Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME)
                        .getStringExtra("browser_fallback_url")
                        ?.takeIf { it.startsWith("http") }
                        ?.let { load(it) }
                } catch (e: Exception) { Log.d(TAG, "intent url: $e") }
            }
            return true // never leave for other apps: nothing else can show on the car screen
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (carLike) view.evaluateJavascript(JS_KEEP_VISIBLE, null)
            if (url != null && !url.startsWith("chrome-error")) errorCover.visibility = GONE
            pageMediaInfo = false
            pageIsWeb = Service.forUrl(url) == Service.WEB
            blocked.set(0)
            updateAddressBar()
        }

        // Browser ad blocking: requests to listed ad / tracker domains get an empty answer.
        // (Off on YouTube / Prime Video pages; runs on a WebView background thread.)
        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
            if (!adBlockOn || !pageIsWeb || req.isForMainFrame) return null
            if (!AdBlock.isBlocked(req.url.host)) return null
            if (blocked.incrementAndGet() % 5 == 1) main.post { updateAddressBar() }
            return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", null, ByteArrayInputStream(ByteArray(0)))
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (isGoogleAccountsUrl(url ?: view.url)) {
                // Defense in depth: tiny page scripts or the JS bridge on Google's sign-in page.
                main.post { if (isGoogleAccountsUrl(web.url)) load(YouTubeLinks.HOME) }
                return
            }
            if (carLike) view.evaluateJavascript(JS_KEEP_VISIBLE, null)
            view.evaluateJavascript(JS_INIT, null)
            if (fullMode) view.evaluateJavascript("$JS_FIT(true)", null)
            if (adBlockOn && pageIsWeb) view.evaluateJavascript("$JS_STYLE('autotube-adcss', ${JSONObject.quote(AdBlock.CSS)})", null)
            installSync(view, url)
            remember(url)
            updateAddressBar()
            updateMediaInfo()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (isGoogleAccountsUrl(url ?: view.url)) {
                main.post { if (isGoogleAccountsUrl(web.url)) load(YouTubeLinks.HOME) }
                return
            }
            // YouTube is a single-page app: most navigation never fires onPageFinished.
            if (carLike) view.evaluateJavascript(JS_KEEP_VISIBLE, null)
            view.evaluateJavascript(JS_INIT, null)
            if (fullMode) view.evaluateJavascript("$JS_FIT(true)", null)
            installSync(view, url)
            remember(url)
            updateAddressBar()
            updateMediaInfo()
        }

        /** Lip-sync only ever runs on YouTube pages (never on sign-in or other sites). */
        private fun installSync(view: WebView, url: String?) {
            if (Service.forUrl(url ?: view.url) != Service.YOUTUBE) return
            view.evaluateJavascript(JS_SYNC_INSTALL, null)
            val ms = prefs.syncDelayMs
            view.evaluateJavascript("window.__atSync&&window.__atSync.set($ms)", null)
            appliedSyncMs = ms
            // A measurement that belonged to the previous page can never come back: let a new one
            // start soon after this page begins playing.
            if (autoMeasuring) { autoMeasuring = false; autoMeasureGen++ }
            autoNextAt = SystemClock.elapsedRealtime() + 3000
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, err: android.webkit.WebResourceError) {
            // ERROR_UNKNOWN is mostly a load that was cancelled by the next one: not a failure.
            if (!req.isForMainFrame || err.errorCode == ERROR_UNKNOWN) return
            main.post { showLoadError(req.url.toString(), err.description?.toString() ?: "Error ${err.errorCode}") }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "renderer gone, crashed=${detail.didCrash()}")
            if (inCar) CarLog.add(context, "web renderer gone, crashed=${detail.didCrash()}")
            main.post { recreateWeb() }
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null || locked) {
                callback.onCustomViewHidden()
                return
            }
            customView = view
            customCallback = callback
            fullscreenBox.addView(view, LayoutParams(MATCH, MATCH))
            fullscreenBox.visibility = VISIBLE
        }

        override fun onHideCustomView() = exitFullscreen()

        // Without this, a grey "play" placeholder flashes before every video.
        override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

        override fun onProgressChanged(view: WebView, progress: Int) {
            loadBar.progress = progress
            loadBar.visibility = if (progress in 1..99 && errorCover.visibility != VISIBLE) VISIBLE else GONE
            if (loadBar.visibility == VISIBLE) loadBar.bringToFront()
        }

        // No dialogs can be shown on the car display: answer them quietly.
        override fun onJsAlert(v: WebView, url: String?, msg: String?, r: JsResult): Boolean { r.confirm(); return true }
        override fun onJsConfirm(v: WebView, url: String?, msg: String?, r: JsResult): Boolean { r.confirm(); return true }
        override fun onJsBeforeUnload(v: WebView, url: String?, msg: String?, r: JsResult): Boolean { r.confirm(); return true }

        // Protected music / video (Widevine DRM) is allowed for the services and the browser, like a
        // desktop browser does by default; camera, microphone etc. are never granted.
        override fun onPermissionRequest(request: PermissionRequest) {
            val drm = PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
            val s = Service.forUrl(request.origin?.toString())
            if (drm in request.resources && prefs.serviceOn(s)) request.grant(arrayOf(drm)) else request.deny()
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            updateAddressBar()
            updateMediaInfo()
        }

        // A link that opens a new tab: load it here (if it was a tap and isn't an ad); else drop it.
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            if (!isUserGesture) {
                blocked.incrementAndGet()
                updateAddressBar()
                return false
            }
            val catcher = WebView(view.context)
            catcher.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    val target = r.url.toString()
                    v.destroy()
                    if (adBlockOn && AdBlock.isBlocked(r.url.host)) { blocked.incrementAndGet(); toast("Blocked a pop-up") }
                    else main.post { load(target) }
                    return true
                }
            }
            (resultMsg.obj as WebView.WebViewTransport).webView = catcher
            resultMsg.sendToTarget()
            return true
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String?, cb: GeolocationPermissions.Callback) =
            cb.invoke(origin, false, false)
    }

    /** Called by the page (on a WebView thread). */
    private inner class JsApi {
        @JavascriptInterface
        fun onInputFocus(value: String?, isSearch: Boolean, isPassword: Boolean) = main.post {
            if (destroyed || locked) return@post
            val s = service
            val label = if (s == Service.WEB) "this site" else s.label
            keyboard.open(value ?: "", isSearch, label, suggest = s == Service.YOUTUBE, secret = isPassword)
        }.let { }

        @JavascriptInterface
        fun onPlayState(isPlaying: Boolean) = main.post { if (!destroyed) setPlaying(isPlaying) }.let { }

        @JavascriptInterface
        fun skipAds(): Boolean = prefs.skipAds

        @JavascriptInterface
        fun onAd(showing: Boolean) = Log.d(TAG, if (showing) "ad: skipping" else "ad: done, video resumes").let { }

        @JavascriptInterface
        fun onTime(seconds: Int) = main.post {
            if (!destroyed && YouTubeLinks.isWatchPage(prefs.lastUrl)) prefs.lastTime = seconds
        }.let { }

        /** Auto lip sync: the page asks for a microphone recording of [seconds] seconds. */
        @JavascriptInterface
        fun startMic(seconds: Double) = main.post {
            if (!destroyed) startMicRecording(seconds)
        }.let { }

        /** Auto lip sync: measurement result from the page (JSON: {ms, conf, ratio, ok, split} or {err}). */
        @JavascriptInterface
        fun onSyncMeasured(json: String?) = main.post {
            if (destroyed || json == null) return@post
            try { onAutoResult(org.json.JSONObject(json)) } catch (e: Exception) { Log.w(TAG, "auto sync result: $e") }
        }.let { }

        /** Start page: its search box. */
        @JavascriptInterface
        fun openAddress() = main.post { if (!destroyed && !locked) openAddress("") }.let { }

        /** Start page: the × on a bookmark tile. */
        @JavascriptInterface
        fun removeBookmark(url: String) = main.post {
            if (destroyed) return@post
            prefs.bookmarks = prefs.bookmarks.filter { it.second != url }
            if (web.url == Service.START_URL) showStartPage()
        }.let { }
    }

    // ---------------------------------------------------------------- small views

    private fun railButton(icon: Int, label: String, onClick: () -> Unit): ImageButton {
        val b = ImageButton(context).apply {
            setImageResource(icon)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = label
            background = context.pressable(0x00000000, 0xFF34393C.toInt(), 14)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onClick() }
        }
        rail.addView(b, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { setMargins(0, dp(2), 0, dp(2)) })
        return b
    }

    private fun barButton(icon: Int, label: String, onClick: () -> Unit) = ImageButton(context).apply {
        setImageResource(icon)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        contentDescription = label
        background = context.pressable(0x00000000, 0xFF34393C.toInt(), 14)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(76), dp(68)).apply { setMargins(dp(4), 0, dp(4), 0) }
    }

    private fun toast(msg: String, ms: Long = 2500) {
        toastView.text = msg
        toastView.visibility = VISIBLE
        toastView.bringToFront()
        main.removeCallbacks(hideToast)
        main.postDelayed(hideToast, ms)
    }

    companion object {
        private const val TAG = "CarScreen"
        private const val RECHECK_MS = 3000L
        private const val SYNC_MS = 700L
        private const val AUTO_MEAS_SEC = 6
        private const val AUTO_AGREE_MS = 50
        private const val AUTO_NEAR_MS = 60
        private const val AUTO_FINE_MS = 20
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val BG = 0xFF0F0F0F.toInt()
        private const val RAIL = 0xFF181A1B.toInt()
        private const val ACCENT = 0xFF2BB3A3.toInt()

        // Hooks text boxes (to open our keyboard) and video play/pause; safe to run many times.
        private val JS_INIT = """
            (function(){
              if (window.__autotube) return; window.__autotube = true;
              // No ads, like YouTube ReVanced: ad cards are hidden; a video ad is muted, run at 16x and
              // its Skip button pressed, then the video's sound and speed come back. The ad is never
              // seeked to its end: when the real video takes over, the player's "ad" mark can lag
              // behind, and a seek then would jump the real video to its end (blank screen).
              // (This can run on a page that has no <head> yet: touch the DOM only inside the timers.)
              var NOADS = 'ad-slot-renderer,ytm-promoted-sparkles-web-renderer,ytm-promoted-video-renderer,' +
                'ytm-promoted-sparkles-text-search-renderer,ytm-companion-ad-renderer,ytm-companion-slot,' +
                'ytm-display-ad-renderer,ytm-in-feed-ad-layout-renderer,ytm-mealbar-promo-renderer,' +
                'ytm-rich-item-renderer:has(ad-slot-renderer),ytm-item-section-renderer:has(ytm-promoted-sparkles-web-renderer),' +
                '.ytp-ad-overlay-container,.ytp-featured-product{display:none!important}';
              function unmute(v){
                if (window.__atUserMuted) return; // muted with AutoTube's mute button: leave it
                var mp = document.getElementById('movie_player');
                if (mp && mp.unMute) { try { mp.unMute(); } catch (x) {} }
                else { var b = document.querySelector('.ytp-unmute, .ytp-unmute-button'); if (b) b.click(); }
                setTimeout(function(){ if (v.muted) v.muted = false; }, 400);
              }
              function adOver(v){
                if (v.__atAdOver) return;
                v.__atAdOver = true;
                try { v.playbackRate = 1; } catch (x) {}
                v.__atTicks = 0; // the video after the ad gets its own unmute window
                unmute(v);
              }
              setInterval(function(){
                var skip = AutoTube.skipAds(), st = document.getElementById('autotube-noads');
                if (skip && !st && document.head) {
                  st = document.createElement('style'); st.id = 'autotube-noads'; st.textContent = NOADS;
                  document.head.appendChild(st);
                } else if (!skip && st) st.remove();
                var p = document.querySelector('.html5-video-player'), v = p && p.querySelector('video');
                if (!v) return;
                if (skip && (p.classList.contains('ad-showing') || p.classList.contains('ad-interrupting'))) {
                  if (!v.__atAd) {
                    v.__atAd = true; v.__atAdOver = false;
                    v.__atAdSrc = v.currentSrc; v.__atAdDur = v.duration;
                    AutoTube.onAd(true);
                  }
                  if (!isFinite(v.__atAdDur) && isFinite(v.duration)) v.__atAdDur = v.duration;
                  // Same element, but is it still the ad? A new source or a different length means
                  // the real video has started: stop speeding it up.
                  var changed = v.currentSrc !== v.__atAdSrc ||
                    (isFinite(v.__atAdDur) && isFinite(v.duration) && Math.abs(v.duration - v.__atAdDur) > 1);
                  if (!changed && !v.__atAdOver) {
                    if (!v.muted) v.muted = true;
                    if (v.playbackRate != 16) try { v.playbackRate = 16; } catch (x) {}
                  } else adOver(v);
                  var s = document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,.ytp-ad-skip-button-container button');
                  if (s) s.click();
                } else if (v.__atAd) {
                  v.__atAd = false; AutoTube.onAd(false);
                  adOver(v);
                }
              }, 250);
              function editable(t){
                if (!t || !t.tagName) return false;
                var n = t.tagName.toLowerCase();
                if (n == 'textarea') return true;
                if (n == 'input') {
                  var ty = (t.getAttribute('type') || 'text').toLowerCase();
                  return ['text','search','email','url','tel','number','password'].indexOf(ty) >= 0;
                }
                return !!t.isContentEditable;
              }
              function opened(t){
                if (!editable(t)) return;
                window.__atEl = t;
                var ty = (t.getAttribute && t.getAttribute('type') || '').toLowerCase();
                var hint = [t.name, t.id, t.className, ty, t.getAttribute('aria-label'), t.placeholder].join(' ');
                AutoTube.onInputFocus(t.isContentEditable ? t.innerText : (t.value || ''), /search/i.test(hint), ty == 'password');
              }
              document.addEventListener('focusin', function(e){ opened(e.target); }, true);
              document.addEventListener('click', function(e){ if (e.target === document.activeElement) opened(e.target); }, true);
              var tick = 0;
              setInterval(function(){
                var es = document.querySelectorAll('input,textarea');
                for (var i = 0; i < es.length; i++) if (es[i].getAttribute('inputmode') != 'none') es[i].setAttribute('inputmode', 'none');
                var vs = document.getElementsByTagName('video');
                for (var j = 0; j < vs.length; j++) {
                  var v = vs[j];
                  if (!v.__at) {
                    v.__at = true;
                    v.addEventListener('play', function(){ AutoTube.onPlayState(true); });
                    v.addEventListener('playing', function(){ AutoTube.onPlayState(true); });
                    v.addEventListener('pause', function(){ AutoTube.onPlayState(false); });
                  }
                  // Sites start muted when a page opens without a tap (resume, sent from phone), and
                  // may mute again while they set up. Unmute during the first 10 s of playing of each
                  // video, so a deliberate mute later is left alone.
                  if (v.__atSrc !== v.currentSrc) { v.__atSrc = v.currentSrc; v.__atTicks = 0; }
                  if (!v.paused && v.__atTicks < 10) { v.__atTicks++; if (!v.__atAd && v.muted) unmute(v); }
                }
                if (++tick % 5 == 0 && vs.length && !vs[0].paused && location.pathname.indexOf('/watch') == 0)
                  AutoTube.onTime(Math.floor(vs[0].currentTime));
              }, 1000);
            })();
        """.trimIndent()

        private val JS_TOGGLE_PLAY = """
            (function(){
              var vs = document.getElementsByTagName('video'), v = null;
              for (var i = 0; i < vs.length; i++) if (vs[i].currentSrc || vs[i].src) { v = vs[i]; break; }
              if (!v) return 'none';
              if (v.paused) { v.play(); return 'play'; }
              v.pause(); return 'pause';
            })()
        """.trimIndent()

        // Shows only the <video> element, pinned over the whole page: the picture fills the car
        // screen. Everything else is made invisible (and so untappable) rather than moved.
        private val JS_FIT = """
            (function(on){
              var id = 'autotube-fit', s = document.getElementById(id);
              if (!on) { if (s) s.remove(); return; }
              if (!s) { s = document.createElement('style'); s.id = id; (document.head || document.documentElement).appendChild(s); }
              s.textContent =
                'html,body{overflow:hidden!important;background:#000!important}' +
                'body *{visibility:hidden!important}' +
                'video,#at-sync-canvas{visibility:visible!important}' +
                'video{position:fixed!important;left:0!important;top:0!important;' +
                'width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;' +
                'z-index:2147483647!important;background:#000!important;object-fit:contain!important;margin:0!important;transform:none!important}' +
                // The lip-sync canvas (when active) covers the video and fills the screen too.
                '#at-sync-canvas{position:fixed!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;' +
                'z-index:2147483647!important;pointer-events:none!important}' +
                '*:has(video){transform:none!important;filter:none!important;contain:none!important;will-change:auto!important;overflow:visible!important}';
            })
        """.trimIndent()

        /**
         * Lip sync for YouTube: the <video> keeps playing and sounding normally, while its frames
         * are copied into a queue and drawn onto a <canvas> placed over the video `delayMs` later.
         * Android Auto buffers audio on its way to the car, so the sound arrives after the picture;
         * holding the picture back lines the lips up with the sound. Only injected on YouTube
         * pages (never on Google sign-in or other sites). Idempotent: safe to evaluate again.
         * API: window.__atSync.set(ms) / .get() / .refresh().
         * Technique inspired by xFermaTube (GPL-3.0).
         */
        private val JS_SYNC_INSTALL = """
            (function(){
              if (window.__atSync) return;
              if (!/(^|\.)youtube\.com$/.test(location.hostname) && !/(^|\.)youtu\.be$/.test(location.hostname)) return;
              var D = 0, MAXW = 1280, MAXP = 3, GMS = 250, CMIN = 30, MAXQ = 200, TICK = 400;
              var video = null, canvas = null, ctx = null, queue = [], shown = null;
              var capturing = false, vfcId = 0, rafId = 0, gen = 0, pending = 0, pendingAt = 0;
              var lastT = 0, lastVfcAt = 0, capMt = -1, geom = null, geomKey = '', geomAt = 0, capW = MAXW;
              var opacity = '', redraw = false, fails = 0, noDelay = false;

              function pick() {
                var vs = document.getElementsByTagName('video'), best = null, bs = -1;
                for (var i = 0; i < vs.length; i++) {
                  var e = vs[i];
                  if (!(e.currentSrc || e.src)) continue;
                  var r = e.getBoundingClientRect();
                  var s = r.width * r.height * (e === video ? 4 : 1) * (e.paused ? 0.5 : 2);
                  if (s > bs) { bs = s; best = e; }
                }
                return best;
              }

              function close(bmp) { try { if (bmp && bmp.close) bmp.close(); } catch (e) {} }

              function flush() {
                gen++;
                for (var i = 0; i < queue.length; i++) close(queue[i].bmp);
                queue = [];
                lastT = 0; capMt = -1;
                close(shown); shown = null;
                redraw = true;
              }

              function setOpacity(v) { if (opacity !== v) { opacity = v; if (canvas) canvas.style.opacity = v; } }

              function place() {
                var parent = video && video.parentElement;
                if (!parent) return;
                if (!canvas) {
                  canvas = document.createElement('canvas');
                  canvas.id = 'at-sync-canvas';
                  ctx = canvas.getContext('2d', { alpha: false });
                  canvas.style.cssText = 'pointer-events:none!important;background:#000;display:none';
                }
                if (canvas.parentElement !== parent || canvas.previousElementSibling !== video) {
                  video.insertAdjacentElement('afterend', canvas);
                  geomKey = ''; geomAt = 0;
                }
                // Same stacking level as the video, so YouTube's own controls stay on top.
                var cs = getComputedStyle(video), zi = cs.zIndex;
                canvas.style.zIndex = (zi && zi !== 'auto') ? zi : 'auto';
              }

              function updateGeom(now) {
                if (!video || !canvas || now - geomAt < GMS) return;
                geomAt = now;
                var cs = getComputedStyle(video), g;
                if (cs.position === 'fixed') {
                  var b = video.getBoundingClientRect();
                  g = { pos: 'fixed', left: b.left, top: b.top, width: b.width, height: b.height };
                } else {
                  g = { pos: 'absolute', left: video.offsetLeft, top: video.offsetTop, width: video.offsetWidth, height: video.offsetHeight };
                }
                if (!(g.width > 1 && g.height > 1)) { geom = null; return; }
                g.cover = cs.objectFit === 'cover';
                var k = Math.min(window.devicePixelRatio || 1, MAXW / Math.max(1, g.width));
                g.cw = Math.max(1, Math.round(g.width * k));
                g.ch = Math.max(1, Math.round(g.height * k));
                var key = [g.pos, g.left, g.top, g.width, g.height, g.cw, g.ch, g.cover].join(',');
                geom = g;
                if (key === geomKey) return;
                geomKey = key;
                var s = canvas.style;
                s.setProperty('position', g.pos, 'important');
                s.setProperty('left', g.left + 'px', 'important');
                s.setProperty('top', g.top + 'px', 'important');
                s.setProperty('width', g.width + 'px', 'important');
                s.setProperty('height', g.height + 'px', 'important');
                if (canvas.width !== g.cw || canvas.height !== g.ch) { canvas.width = g.cw; canvas.height = g.ch; }
                redraw = true;
                capW = Math.max(160, Math.min(MAXW, g.cw));
              }

              function onFrame(now, meta) {
                if (!capturing || !video) return;
                lastVfcAt = performance.now();
                if (video.requestVideoFrameCallback) vfcId = video.requestVideoFrameCallback(onFrame);
                if (D <= 0 || !video.videoWidth || video.paused) return;
                var nowMs = performance.now();
                if (pending >= MAXP) {
                  if (nowMs - pendingAt > 1500) { pending = 0; gen++; } else return;
                }
                var w = Math.min(video.videoWidth, capW);
                var h = Math.round(video.videoHeight * w / video.videoWidth);
                var t = (meta && meta.expectedDisplayTime) || now || nowMs;
                if (!(t > nowMs - 1000 && t < nowMs + 1000)) t = nowMs;
                var mt = meta ? meta.mediaTime : video.currentTime;
                if (mt > capMt && (mt - capMt) * 1000 / (video.playbackRate || 1) < CMIN) return;
                if (mt < capMt) capMt = -1;
                capMt = mt;
                var g0 = gen;
                if (pending === 0) pendingAt = nowMs;
                pending++;
                var pr;
                try {
                  pr = createImageBitmap(video, { resizeWidth: w, resizeHeight: h, resizeQuality: 'low' });
                } catch (e) { pending = Math.max(0, pending - 1); copyFailed(); return; }
                pr.then(function (bmp) {
                  pending = Math.max(0, pending - 1);
                  fails = 0;
                  if (!capturing || g0 !== gen || t <= lastT) { close(bmp); return; }
                  lastT = t;
                  queue.push({ bmp: bmp, t: t });
                  while (queue.length > MAXQ) close(queue.shift().bmp);
                  wake();
                }, function () {
                  pending = Math.max(0, pending - 1);
                  copyFailed();
                });
              }

              function copyFailed() {
                if (++fails > 45 && !noDelay) { noDelay = true; flush(); if (capturing) stop(); }
              }

              function idle() {
                return !video || ((video.paused || video.ended) && !queue.length && pending === 0 && !(redraw && shown));
              }

              function wake() { if (capturing && !rafId) rafId = requestAnimationFrame(draw); }

              function draw(now) {
                rafId = requestAnimationFrame(draw);
                drawFrame(now);
                if (idle()) { cancelAnimationFrame(rafId); rafId = 0; }
              }

              function drawFrame(now) {
                if (!video || !canvas) return;
                now = now || performance.now();
                var pnow = performance.now();
                if (capturing && !video.paused && video.readyState >= 3 && pnow - lastVfcAt > 1500) {
                  try { video.cancelVideoFrameCallback(vfcId); } catch (e) {}
                  lastVfcAt = pnow;
                  if (video.requestVideoFrameCallback) vfcId = video.requestVideoFrameCallback(onFrame);
                }
                updateGeom(now);
                if (!geom) return;
                if (!shown) setOpacity('0');
                if (D <= 0) return;
                var due = performance.now() - D, pk = null;
                while (queue.length && queue[0].t <= due) {
                  if (pk) close(pk.bmp);
                  pk = queue.shift();
                }
                if (pk) { close(shown); shown = pk; }
                else if (!(redraw && shown)) return;
                redraw = false;
                setOpacity('1');
                var cw = geom.cw, ch = geom.ch, bw = shown.bmp.width, bh = shown.bmp.height;
                var sc = geom.cover ? Math.max(cw / bw, ch / bh) : Math.min(cw / bw, ch / bh);
                var dw = bw * sc, dh = bh * sc;
                if (dw < cw || dh < ch) { ctx.fillStyle = '#000'; ctx.fillRect(0, 0, cw, ch); }
                ctx.drawImage(shown.bmp, (cw - dw) / 2, (ch - dh) / 2, dw, dh);
              }

              function onSeek() { if (!capturing) return; flush(); wake(); }

              function hook(v) {
                if (!v || v.__atSyncHooked) return;
                v.__atSyncHooked = true;
                v.addEventListener('seeking', onSeek);
                v.addEventListener('emptied', onSeek);
                v.addEventListener('play', wake);
                v.addEventListener('playing', wake);
                v.addEventListener('pause', wake);
              }

              function start() {
                if (!video || D <= 0 || noDelay || capturing) return;
                if (!video.requestVideoFrameCallback || !window.createImageBitmap) return;
                place();
                if (!canvas) return;
                capturing = true;
                canvas.style.display = 'block';
                geomKey = ''; geomAt = 0; lastVfcAt = performance.now(); capMt = -1; fails = 0;
                vfcId = video.requestVideoFrameCallback(onFrame);
                wake();
              }

              function stop() {
                capturing = false;
                if (video && vfcId) { try { video.cancelVideoFrameCallback(vfcId); } catch (e) {} }
                vfcId = 0;
                if (rafId) { cancelAnimationFrame(rafId); rafId = 0; }
                flush();
                if (canvas) { canvas.style.display = 'none'; canvas.style.opacity = ''; }
                opacity = ''; geom = null; geomKey = '';
              }

              function tick() {
                var v = pick();
                if (v !== video) {
                  stop();
                  video = v;
                  if (video) { hook(video); if (D > 0) start(); }
                }
                if (capturing && video) place();
              }

              // ---- Auto lip sync: microphone measurement ----
              // Reference = the video's own sound (captureStream; playback is not changed). The phone
              // microphone records what comes out of the car's speakers through native AudioRecord
              // (getUserMedia would make Android Auto pause the video). Both become loudness curves
              // (RMS every 10 ms); cross-correlation gives how late the speakers are, i.e. how much
              // to hold the picture back. Only loudness values cross the bridge; no audio is saved.
              var BIN_MS = 10, MAX_LAG_MS = 1000, measuring = false, measGen = 0, micCb = null;

              // Loudness changes: log(RMS) minus a moving average (~0.5 s), so steady noise is ignored.
              function prep(e) {
                var L = e.length, lg = new Float64Array(L), ps = new Float64Array(L + 1), out = new Float64Array(L), W = 25, i;
                for (i = 0; i < L; i++) { lg[i] = Math.log(e[i] + 1e-4); ps[i + 1] = ps[i] + lg[i]; }
                for (i = 0; i < L; i++) {
                  var a = Math.max(0, i - W), b = Math.min(L, i + W + 1);
                  out[i] = lg[i] - (ps[b] - ps[a]) / (b - a);
                }
                return out;
              }

              // Correlation peak on bins iStart..iEnd of prepared curves a, b. hb = hint in bins.
              function peakAt(a, b, shift, iStart, iEnd, maxLag, hb) {
                var cs = [], lag, i;
                for (lag = 0; lag <= maxLag; lag++) {
                  var sab = 0, saa = 0, sbb = 0;
                  for (i = iStart; i <= iEnd; i++) {
                    var j = i + shift + lag, j0 = Math.floor(j), f = j - j0;
                    var x = a[i], y = b[j0] * (1 - f) + b[j0 + 1] * f;
                    sab += x * y; saa += x * x; sbb += y * y;
                  }
                  cs.push(saa && sbb ? sab / Math.sqrt(saa * sbb) : 0);
                }
                var top = 0;
                for (lag = 1; lag <= maxLag; lag++) if (cs[lag] > cs[top]) top = lag;
                var best = top;
                if (hb != null) {
                  var lo = Math.max(0, Math.round(hb - 8)), hi = Math.min(maxLag, Math.round(hb + 8)), loc = lo;
                  for (lag = lo + 1; lag <= hi; lag++) if (cs[lag] > cs[loc]) loc = lag;
                  var isPeak = (loc === 0 || cs[loc] >= cs[loc - 1]) && (loc === maxLag || cs[loc] >= cs[loc + 1]);
                  if (lo <= hi && isPeak && Math.abs(loc - top) > 5 && cs[loc] > 0 && cs[loc] >= 0.95 * cs[top]) best = loc;
                }
                var second = 0;
                for (lag = 0; lag <= maxLag; lag++) if (Math.abs(lag - best) > 5 && cs[lag] > second) second = cs[lag];
                var off = 0;
                if (best > 0 && best < maxLag) {
                  var y0 = cs[best - 1], y1 = cs[best], y2 = cs[best + 1], d = y0 - 2 * y1 + y2;
                  if (d < 0) off = 0.5 * (y0 - y2) / d;
                }
                var conf = cs[best], ratio = second > 0 ? conf / second : 9;
                var res = { ms: Math.round((best + off) * BIN_MS), conf: Math.round(conf * 100) / 100,
                  ratio: Math.round(ratio * 100) / 100, ok: conf >= 0.25 && ratio >= 1.25 };
                if (best !== top) res.kept = true;
                return res;
              }

              // refE starts at r0, micE at m0 (epoch ms), both every BIN_MS. parts > 1 also correlates
              // each half separately, so a rhythmic song can be checked for agreeing halves.
              function correlate(refE, r0, micE, m0, parts, hint) {
                var maxLag = Math.round(MAX_LAG_MS / BIN_MS), shift = (r0 - m0) / BIN_MS;
                var iStart = Math.max(0, Math.ceil(-shift));
                var iEnd = Math.min(refE.length - 1, Math.floor(micE.length - 2 - shift - maxLag));
                var N = iEnd - iStart + 1;
                if (N < 200) return { err: 'recording too short' };
                var loud = 0, i;
                for (i = 0; i < refE.length; i++) loud = Math.max(loud, refE[i]);
                if (loud < 0.003) return { err: 'video too quiet' };
                var a = prep(refE), b = prep(micE);
                var hb = hint != null && hint >= 0 ? hint / BIN_MS : null;
                var res = peakAt(a, b, shift, iStart, iEnd, maxLag, hb);
                if (parts > 1) {
                  var len = Math.floor(N / parts);
                  res.parts = [];
                  for (var k = 0; k < parts; k++) {
                    res.parts.push(peakAt(a, b, shift, iStart + k * len, iStart + (k + 1) * len - 1, maxLag, hb));
                  }
                }
                return res;
              }

              function reportMeasured(obj) {
                try { if (window.AutoTube && AutoTube.onSyncMeasured) AutoTube.onSyncMeasured(JSON.stringify(obj)); } catch (e) {}
              }

              function measure(secs, hintMs) {
                if (measuring) return;
                secs = Math.max(3, Math.min(15, +secs || 6));
                var hint = (typeof hintMs === 'number' && isFinite(hintMs) && hintMs >= 0) ? hintMs : D;
                if (!video || video.paused) { reportMeasured({ err: 'no video playing' }); return; }
                var pl = document.querySelector('.html5-video-player');
                if (pl && (pl.classList.contains('ad-showing') || pl.classList.contains('ad-interrupting'))) {
                  reportMeasured({ err: 'ad' }); return;
                }
                if (!window.AutoTube || !AutoTube.startMic) { reportMeasured({ err: 'no app bridge' }); return; }
                var ref = null;
                try {
                  var cs = video.captureStream ? video.captureStream() : null;
                  var at = cs && cs.getAudioTracks ? cs.getAudioTracks() : null;
                  if (at && at.length) {
                    ref = new MediaStream([at[0]]);
                  } else if (cs && cs.getTracks) cs.getTracks().forEach(function (t) { try { t.stop(); } catch (e) {} });
                } catch (e) { ref = null; }
                if (!ref) { reportMeasured({ err: 'cannot capture audio' }); return; }
                var ac;
                try { ac = new (window.AudioContext || window.webkitAudioContext)(); }
                catch (e) { ref.getTracks().forEach(function (t) { try { t.stop(); } catch (x) {} }); reportMeasured({ err: 'audio context' }); return; }
                var sr = ac.sampleRate || 48000, binN = Math.round(sr * BIN_MS / 1000);
                var epochOff = Date.now() - performance.now();
                var refE = [], acc = 0, n = 0, samples = 0, r0perf = Infinity;
                var proc = null, timer = 0, watchdog = 0, refDone = false, micRes = null, finished = false;
                var my = ++measGen;
                function cleanup() {
                  measuring = false; micCb = null;
                  clearTimeout(timer); clearTimeout(watchdog);
                  try { if (proc) proc.disconnect(); } catch (e) {}
                  try { ref.getTracks().forEach(function (t) { t.stop(); }); } catch (e) {}
                  try { ac.close(); } catch (e) {}
                }
                function report(r) {
                  if (finished || my !== measGen) return;
                  finished = true; cleanup();
                  if (r && r.err) { reportMeasured({ err: String(r.err) }); return; }
                  var out = { ms: r.ms, conf: r.conf, ratio: r.ratio, ok: !!r.ok, edge: r.ms <= 0 || r.ms >= MAX_LAG_MS };
                  if (r.parts && r.parts.length) {
                    out.split = r.parts.every(function (h) { return (h.ok || h.conf >= 0.4) && Math.abs(h.ms - r.ms) <= 35; });
                    out.parts = r.parts.map(function (h) { return h.ms; });
                  }
                  reportMeasured(out);
                }
                function finish() {
                  if (finished || !refDone || !micRes) return;
                  if (micRes.err) { report({ err: micRes.err }); return; }
                  var env = micRes.env || [], allZero = env.length > 0, i;
                  for (i = 0; i < env.length; i++) if (env[i] !== 0) { allZero = false; break; }
                  if (allZero) { report({ err: 'microphone silenced' }); return; }
                  var r = correlate(refE, epochOff + r0perf, env, micRes.t0, 2, hint);
                  if (r.err) { report({ err: r.err }); return; }
                  report(r);
                }
                measuring = true;
                micCb = function (res) { micRes = res || { err: 'empty reply' }; finish(); };
                watchdog = setTimeout(function () { report({ err: 'timeout' }); }, secs * 1000 + 15000);
                var src = ac.createMediaStreamSource(ref);
                proc = ac.createScriptProcessor(4096, 1, 1);
                proc.onaudioprocess = function (ev) {
                  var d = ev.inputBuffer.getChannelData(0);
                  samples += d.length;
                  // Start time of this block; callbacks can be late, so take the earliest estimate.
                  r0perf = Math.min(r0perf, performance.now() - samples / sr * 1000);
                  if (refDone) return;
                  for (var i = 0; i < d.length; i++) {
                    acc += d[i] * d[i];
                    if (++n === binN) { refE.push(Math.sqrt(acc / n)); acc = 0; n = 0; }
                  }
                };
                var mute = ac.createGain(); mute.gain.value = 0; // processor must be connected, but silent
                src.connect(proc); proc.connect(mute); mute.connect(ac.destination);
                ac.resume().then(function () {
                  if (finished) return;
                  // Loudness sniff first (~0.8 s): a quiet intro / pause needs no microphone
                  // recording at all, so we can retry cheaply until the video gets audible.
                  timer = setTimeout(function () {
                    if (finished) return;
                    var loud = 0, i;
                    for (i = 0; i < refE.length; i++) if (refE[i] > loud) loud = refE[i];
                    if (loud < 0.003) { report({ err: 'video too quiet' }); return; }
                    try { AutoTube.startMic(secs + 1.8); }
                    catch (e) { report({ err: 'mic start failed' }); return; }
                    timer = setTimeout(function () { refDone = true; finish(); }, secs * 1000);
                  }, 800);
                }).catch(function (e) { report({ err: 'audio start failed' }); });
              }

              var api = {
                set: function (ms) {
                  ms = Math.max(0, Math.min(2000, Math.round(+ms || 0)));
                  if (ms === D) { if (ms > 0 && video && !capturing && !noDelay) start(); return D; }
                  D = ms;
                  if (capturing) stop();
                  if (D > 0) { tick(); start(); }
                  return D;
                },
                get: function () { return D; },
                refresh: function () { geomKey = ''; geomAt = 0; if (capturing) { place(); wake(); } },
                measure: function (secs, hint) { measure(secs, hint); },
                _mic: function (res) { if (micCb) micCb(res); }
              };
              window.__atSync = api;
              setInterval(tick, TICK);
              tick();
            })()
        """.trimIndent()

        private val JS_SET_INPUT = """
            (function(v){
              var e = window.__atEl || document.activeElement;
              if (!e) return;
              try { e.focus(); } catch (x) {}
              if (e.isContentEditable) e.innerText = v;
              else {
                var proto = e.tagName == 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                Object.getOwnPropertyDescriptor(proto, 'value').set.call(e, v);
              }
              e.dispatchEvent(new InputEvent('input', {bubbles: true, data: v, inputType: 'insertText'}));
              e.dispatchEvent(new Event('change', {bubbles: true}));
              var o = {key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true};
              var go = e.dispatchEvent(new KeyboardEvent('keydown', o));
              e.dispatchEvent(new KeyboardEvent('keypress', o));
              e.dispatchEvent(new KeyboardEvent('keyup', o));
              if (go && e.form && e.tagName != 'TEXTAREA') {
                try { e.form.requestSubmit ? e.form.requestSubmit() : e.form.submit(); } catch (x) {}
              }
            })
        """.trimIndent()

        private const val JS_BLUR = "(function(){ var e = window.__atEl; if (e && e.blur) e.blur(); })()"

        // Background play: when Android Auto shows another app (the map), the page must not learn
        // it is hidden: YouTube's mobile site pauses hidden videos. Touches no DOM, so it is safe on
        // a page that is still empty; runs again on every page.
        private const val JS_KEEP_VISIBLE = "(function(){if(window.__atVisible)return;window.__atVisible=true;" +
            "try{var P=Document.prototype,f=function(n,v){Object.defineProperty(P,n,{configurable:true,get:function(){return v;}});};" +
            "f('hidden',false);f('visibilityState','visible');f('webkitHidden',false);f('webkitVisibilityState','visible');}catch(x){}" +
            "var stop=function(e){e.stopImmediatePropagation();};" +
            "window.addEventListener('visibilitychange',stop,true);window.addEventListener('webkitvisibilitychange',stop,true);})()"

        // The page's main video: the biggest <video> that has something loaded.
        // (Uses only __-prefixed names: it is pasted into functions whose parameters must not be shadowed.)
        private const val JS_MAIN_VIDEO = "var __vs=document.getElementsByTagName('video'),v=null,__best=-1;" +
            "for(var __i=0;__i<__vs.length;__i++){var __e=__vs[__i];if(!(__e.currentSrc||__e.src))continue;" +
            "var __r=__e.getBoundingClientRect(),__s=__r.width*__r.height;if(__s>__best){__best=__s;v=__e;}}"

        /**
         * {t: seconds, d: length (-1 = live), p: paused, m: muted} of the main video, plus the page's
         * own media info if it publishes one (mt: title, ma: artist, mi: biggest artwork), or null.
         */
        private const val JS_MEDIA_STATE = "(function(){$JS_MAIN_VIDEO if(!v)return null;" +
            "var mp=document.getElementById('movie_player');" +
            "var m=v.muted||!!(mp&&mp.isMuted&&mp.isMuted());" +
            "var md=navigator.mediaSession&&navigator.mediaSession.metadata,mi='';" +
            "if(md&&md.artwork&&md.artwork.length)mi=md.artwork[md.artwork.length-1].src||'';" +
            "return {t:v.currentTime,d:isFinite(v.duration)?v.duration:-1,p:v.paused,m:m," +
            "mt:md&&md.title||'',ma:md&&md.artist||'',mi:mi};})()"

        /** seek (to seconds) / skip (by seconds) / mute (toggle) on the main video; YouTube via its player. */
        private const val JS_MEDIA_CMD = "(function(a,x){$JS_MAIN_VIDEO if(!v)return;" +
            "var mp=document.getElementById('movie_player'),yt=!!(mp&&mp.seekTo);" +
            "var d=isFinite(v.duration)?v.duration:1e9;" +
            "if(a=='seek'||a=='skip'){var t=a=='seek'?x:v.currentTime+x;t=Math.max(0,Math.min(d-0.5,t));" +
            "if(yt)mp.seekTo(t,true);else v.currentTime=t;}" +
            "else if(a=='mute'){var m=v.muted||!!(mp&&mp.isMuted&&mp.isMuted());" +
            // The user decided: no automatic unmuting while their mute is on (this page, next videos too).
            "v.__atTicks=99;window.__atUserMuted=!m;" +
            "if(mp&&mp.mute){if(m)mp.unMute();else mp.mute();}v.muted=!m;}})"

        /** Adds (or replaces) a <style id=...> on the page. */
        private const val JS_STYLE = "(function(id,css){var s=document.getElementById(id);" +
            "if(!s){s=document.createElement('style');s.id=id;(document.head||document.documentElement).appendChild(s);}" +
            "s.textContent=css;})"

        /** Suggested sites on the browser's start page (after the user's bookmarks). */
        private val DEFAULT_SITES = listOf(
            "YouTube Music" to "https://music.youtube.com/",
            "JioSaavn" to "https://www.jiosaavn.com/",
            "Gaana" to "https://gaana.com/",
            "Spotify" to "https://open.spotify.com/",
            "SoundCloud" to "https://m.soundcloud.com/",
            "Internet radio" to "https://radio.garden/",
            "Wikipedia" to "https://www.wikipedia.org/",
            "Google" to "https://www.google.com/",
        )
    }
}

/**
 * WebView tuned for the car display: never asks Android for its (phone-only) keyboard, and keeps
 * rendering even though Android thinks the phone screen is what's visible.
 */
class CarWebView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : WebView(ctx, attrs) {
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = null

    override fun onCheckIsTextEditor(): Boolean = false

    /** Car: keep playing (and running the page at full speed) while Android Auto shows another app. */
    var keepAwake = false

    /** Car: window events go to the car log. */
    var onLifecycle: ((String) -> Unit)? = null

    override fun onWindowVisibilityChanged(visibility: Int) {
        // On the projected car display the window can report INVISIBLE while it is on screen,
        // which would pause the video. In the car even GONE (another app in front) is ignored, so
        // the sound plays on like a music app's; elsewhere a real GONE is passed on.
        if (visibility != View.VISIBLE) onLifecycle?.invoke("web window visibility $visibility" + if (keepAwake) " (kept playing)" else "")
        super.onWindowVisibilityChanged(if (visibility == View.GONE && !keepAwake) View.GONE else View.VISIBLE)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        onLifecycle?.invoke("web attached to the window")
    }

    override fun onDetachedFromWindow() {
        onLifecycle?.invoke("web detached from the window")
        super.onDetachedFromWindow()
    }
}
