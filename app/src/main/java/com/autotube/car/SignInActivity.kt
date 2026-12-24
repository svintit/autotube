package com.autotube.car

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Sign in to YouTube (or Prime Video) here on the phone, with the phone's own keyboard.
 * The car screen runs in the same app, so it shares these cookies (and so the login).
 *
 * Safety of the Google sign-in:
 *  - it loads Google's real HTTPS sign-in page in a plain WebView; the app never sees, reads or
 *    stores the password — only the resulting session cookies stay in the app's private WebView
 *    cookie store, exactly like a browser;
 *  - no JavaScript interface is exposed to the page, and nothing is injected into or intercepted
 *    from Google's pages (the car screen's scripts are only injected on youtube.com pages);
 *  - navigation is locked to HTTPS pages on Google/YouTube domains (Prime Video domains for Prime);
 *    links to any other site are refused;
 *  - file/content access, mixed content, pop-up windows and form-data saving are off; Safe Browsing
 *    is on; remote WebView debugging is off in release builds;
 *  - nothing about the sign-in (URLs, page text, cookies) is logged.
 *
 * Google sometimes refuses embedded WebViews ("This browser or app may not be secure"). Then this
 * screen retries once with a desktop Chrome user agent, and the button in the top bar lets you
 * switch between the mobile and desktop sign-in page. Both still load Google's own HTTPS pages.
 */
class SignInActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var service: Service
    private lateinit var baseUa: String
    private lateinit var modeBtn: Button
    private var desktop = false
    private var autoTried = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        service = Service.values().firstOrNull { it.id == intent.getStringExtra(EXTRA_SERVICE) } ?: Service.YOUTUBE
        desktop = service.desktop

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF181A1B.toInt())
            setPadding(dp(14), dp(6), dp(10), dp(6))
        }
        bar.addView(TextView(this).apply {
            text = "Sign in on Google's page. AutoTube never sees your password."
            setTextColor(0xFFE0E4E6.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        modeBtn = Button(this).apply {
            isAllCaps = false
            text = if (desktop) "Mobile page" else "Desktop page"
            setOnClickListener { setDesktop(!desktop) }
        }
        bar.addView(modeBtn)

        web = WebView(this)
        baseUa = web.settings.userAgentString ?: ""
        web.settings.apply {
            javaScriptEnabled = true            // Google's sign-in page requires it
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            saveFormData = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            userAgentString = uaFor(service)
        }
        // Only needed in debug builds; never expose the sign-in WebView to remote debugging.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) {
            WebView.setWebContentsDebuggingEnabled(false)
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }
        web.webViewClient = object : WebViewClient() {
            // Stay on Google's HTTPS sign-in pages; refuse every other scheme and site.
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean = !allowed(r.url)

            override fun onPageFinished(view: WebView, url: String?) {
                if (desktop || autoTried || url == null) return
                val title = view.title.orEmpty()
                val rejected = isGoogleUrl(url) && (
                    url.contains("rejected", true) || url.contains("disallowed_useragent", true) ||
                        title.contains("Couldn't sign", true) || title.contains("not secure", true)
                    )
                if (rejected) {
                    autoTried = true
                    setDesktop(true)
                }
            }
        }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        web.loadUrl(service.signIn)
        Toast.makeText(this, "Sign in, then press Back. The car screen uses this login.", Toast.LENGTH_LONG).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun uaFor(s: Service): String {
        val base = if (baseUa.isEmpty()) web.settings.userAgentString else baseUa
        return if (desktop || s.desktop) Service.desktopUserAgent(base) else Service.mobileUserAgent(base)
    }

    /** Switch between Google's mobile and desktop sign-in page (compatibility only; still Google). */
    private fun setDesktop(on: Boolean) {
        desktop = on
        modeBtn.text = if (on) "Mobile page" else "Desktop page"
        web.settings.userAgentString = uaFor(service)
        val cur = web.url
        val curUri = if (cur != null) Uri.parse(cur) else null
        val target = if (cur != null && curUri != null && allowed(curUri) && !cur.contains("rejected", true)) cur else service.signIn
        web.loadUrl(target)
        Toast.makeText(this, if (on) "Trying the desktop sign-in page" else "Trying the mobile sign-in page",
            Toast.LENGTH_SHORT).show()
    }

    private fun isGoogleUrl(url: String): Boolean {
        val h = Uri.parse(url).host?.lowercase() ?: return false
        return h == "google.com" || h.endsWith(".google.com") || h == "youtube.com" || h.endsWith(".youtube.com")
    }

    /** Only HTTPS pages belonging to the service being signed into may load in this WebView. */
    private fun allowed(u: Uri): Boolean {
        if (u.scheme?.lowercase() != "https") return false
        val h = u.host?.lowercase() ?: return false
        return when (service) {
            Service.YOUTUBE -> h == "google.com" || h.endsWith(".google.com") ||
                h == "youtube.com" || h.endsWith(".youtube.com") || h == "youtu.be" ||
                h.endsWith(".googleusercontent.com") || h.endsWith(".gstatic.com") ||
                h.endsWith(".ggpht.com") || h.endsWith(".ytimg.com")
            Service.PRIME -> h == "primevideo.com" || h.endsWith(".primevideo.com") ||
                h == "amazon.com" || h.endsWith(".amazon.com") ||
                Regex("(^|\\.)amazon\\.[a-z.]+$").containsMatchIn(h) || h.endsWith(".amazonaws.com")
            else -> false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        web.destroy()
        super.onDestroy()
    }

    companion object { const val EXTRA_SERVICE = "service" }
}
