package com.autotube.car

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Phone screen. Status first ("is everything ready, and what's the next step?"), then the few
 * things people use often (send to car, car screen settings), then apps, then help.
 */
class MainActivity : Activity() {

    private val prefs by lazy { Prefs(this) }
    private val night by lazy {
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }
    private val fg by lazy { if (night) Color.WHITE else 0xFF15191B.toInt() }
    private val muted by lazy { if (night) 0xFFA3AAAE.toInt() else 0xFF5C6469.toInt() }
    private val cardBg by lazy { if (night) 0xFF1D2124.toInt() else 0xFFF1F4F5.toInt() }
    private val neutral by lazy { if (night) 0xFF2C3236.toInt() else 0xFFDDE3E5.toInt() }
    private val neutralPressed by lazy { if (night) 0xFF3B4247.toInt() else 0xFFC9D1D4.toInt() }
    private val good = 0xFF2BB3A3.toInt()
    private val accent = 0xFF1F8F83.toInt()
    private val bad = 0xFFE5735A.toInt()

    // Status at a glance
    private lateinit var statusSetup: StatusRow
    private lateinit var statusLocation: StatusRow
    private lateinit var statusUpdate: StatusRow
    private lateinit var nextButton: Button
    private var nextAction: () -> Unit = {}

    // Setup (shown only while Android Auto would hide AutoTube)
    private lateinit var setupCard: LinearLayout
    private lateinit var installDetail: TextView
    private lateinit var phoneHint: TextView
    private lateinit var shizukuHint: TextView

    private lateinit var locationStatus: TextView
    private lateinit var locationButton: Button
    private lateinit var carStatus: TextView
    private lateinit var sendBox: EditText
    private lateinit var pickButton: Button
    private lateinit var changeAppButton: Button
    private lateinit var pickTip: TextView
    private lateinit var adsSwitch: Switch
    private lateinit var lockSwitch: Switch
    private lateinit var adListStatus: TextView
    private lateinit var updateButton: Button
    private lateinit var syncValue: TextView
    private lateinit var syncBar: SeekBar
    private lateinit var autoSyncSwitch: Switch
    private lateinit var autoSyncStatus: TextView
    @Volatile private var adListUpdating = false
    private val shizukuListener = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == REQ_SHIZUKU) runOnUiThread {
            if (result == PackageManager.PERMISSION_GRANTED) runShizukuInstall() else refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = if (night) 0xFF111416.toInt() else Color.WHITE
        window.navigationBarColor = if (night) 0xFF111416.toInt() else Color.WHITE
        if (!night) {
            // Dark status / navigation bar icons on the light page.
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(22), dp(16), dp(28))
            setBackgroundColor(if (night) 0xFF111416.toInt() else Color.WHITE)
        }
        setContentView(ScrollView(this).apply {
            addView(col)
            isFillViewport = true
            setBackgroundColor(if (night) 0xFF111416.toInt() else Color.WHITE)
        })

        // ---- Header
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageResource(R.mipmap.ic_launcher)
                contentDescription = null
            }, LinearLayout.LayoutParams(dp(56), dp(56)).apply { rightMargin = dp(12) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text("AutoTube", 28f, bold = true))
                addView(text("YouTube, Prime Video and the web on your Android Auto screen", 14f, color = muted))
            })
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })

        // ---- Status at a glance
        col.addView(card("Your setup").apply {
            statusSetup = StatusRow("Android Auto setup").also { addView(it.view) }
            statusLocation = StatusRow("Driving lock").also { addView(it.view) }
            statusUpdate = StatusRow("App version").also { addView(it.view) }
            nextButton = button("") { nextAction() }
            addView(nextButton)
        })

        // ---- Setup details (only while needed)
        setupCard = card("Set up Android Auto").apply {
            addView(text("Android Auto only lists full-screen apps that its Play Store check accepts. AutoTube " +
                "reinstalls itself through the phone's own installer with Play Store recorded: tap the " +
                "button, then \"Update\". Needed again after every AutoTube update.", 14f, color = muted))
            addView(button("Set up on this phone") { directSetup() })
            phoneHint = text("", 13f, color = muted).pad()
            addView(phoneHint)
            addView(text("If this phone refuses the request from an app, use Shizuku (free app, no computer, " +
                "needs Wi-Fi for Wireless debugging) or the computer installer from the release zip.",
                13f, color = muted).pad())
            addView(button("Set up with Shizuku", primary = false) { shizukuSetup() })
            shizukuHint = text("", 13f, color = muted).pad()
            addView(shizukuHint)
            installDetail = text("", 12f, color = muted).pad()
            addView(installDetail)
        }
        col.addView(setupCard)

        // ---- Send to the car
        col.addView(card("Send to the car").apply {
            sendBox = EditText(this@MainActivity).apply {
                hint = "Paste a YouTube link or type a search"
                setTextColor(fg)
                setHintTextColor(muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(if (night) 0xFF262B2E.toInt() else Color.WHITE)
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), if (night) 0xFF3B4247.toInt() else 0xFFCED6D9.toInt())
                }
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                imeOptions = EditorInfo.IME_ACTION_SEND
                setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
            }
            addView(sendBox, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(button("Send to car") { send() })
            pickButton = button("", primary = false) { pickInApp() }
            addView(pickButton)
            changeAppButton = button("", primary = false) { chooseApp() }
            addView(changeAppButton)
            pickTip = text("", 13f, color = muted).pad()
            addView(pickTip)
            carStatus = text("", 13f, color = muted).pad()
            addView(carStatus)
        })

        // ---- Car screen
        col.addView(card("Car screen").apply {
            lockSwitch = switch("Driving lock: hide video while the car moves", prefs.driveLock) { on ->
                if (on) { prefs.driveLock = true; refresh() } else confirmLockOff()
            }
            addView(lockSwitch)
            addView(text("Uses the phone's GPS: video shows only while the car is parked. While driving the " +
                "picture is covered and the sound keeps playing. Passengers can turn this off.", 13f, color = muted).pad())
            locationStatus = text("", 14f, bold = true).pad()
            addView(locationStatus)
            locationButton = button("Allow location") { askLocation() }
            addView(locationButton)

            divider()
            adsSwitch = switch("Skip YouTube ads", prefs.skipAds) { prefs.skipAds = it }
            addView(adsSwitch)
            addView(text("Video ads are muted, fast-forwarded and skipped; ad cards are hidden.", 13f, color = muted).pad())
            addView(switch("Start videos in full screen", prefs.autoFull) { prefs.autoFull = it })
            addView(text("A YouTube video fills AutoTube's whole area as soon as it plays. Tap it for the controls.",
                13f, color = muted).pad())

            divider()
            // Lip sync: hold video frames back by this many ms to match the car's audio buffer.
            syncValue = text(syncLabel(prefs.syncDelayMs), 15f, bold = true).pad()
            addView(syncValue)
            syncBar = SeekBar(this@MainActivity).apply {
                max = 100
                progress = (prefs.syncDelayMs / 10).coerceIn(0, 100)
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
            }
            syncBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) syncValue.text = syncLabel(progress * 10)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    prefs.syncDelayMs = (seekBar?.progress ?: 0) * 10
                    syncValue.text = syncLabel(prefs.syncDelayMs)
                }
            })
            addView(syncBar)
            addView(text("Holds the picture back so lips match the car's speakers (0 = off). With auto lip sync " +
                "off, tune it while someone is talking: raise it until the voice catches up with the lips. " +
                "Over USB usually 100–300 ms; wireless usually 300–600 ms. Changes reach the car within a second.",
                13f, color = muted).pad())
            autoSyncSwitch = switch("Auto lip sync (measure with the microphone)", prefs.syncAuto) { on ->
                if (!on) {
                    prefs.syncAuto = false
                    refresh()
                } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    prefs.syncAuto = true
                    refresh()
                } else {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                }
            }
            addView(autoSyncSwitch)
            autoSyncStatus = text("", 13f, color = muted).pad()
            addView(autoSyncStatus)

            divider()
            addView(label("Button bar side"))
            addView(segmented(listOf("Left", "Right"), if (prefs.railRight) 1 else 0) { prefs.railRight = it == 1 })
            addView(text("Right puts AutoTube's buttons next to Android Auto's own icon bar.", 13f, color = muted).pad())
            addView(label("Page text size"))
            val zooms = listOf(100, 120, 140)
            addView(segmented(listOf("Normal", "Large", "Extra large"), zooms.indexOf(prefs.textZoom).coerceAtLeast(0)) {
                prefs.textZoom = zooms[it]
            })
            addView(text("Changes apply on the car screen within a few seconds.", 13f, color = muted).pad())
        })

        // ---- Apps on the car screen
        col.addView(card("Apps on the car screen").apply {
            addView(switch("Prime Video", prefs.serviceOn(Service.PRIME)) { prefs.setServiceOn(Service.PRIME, it) })
            addView(text("Sign in here first. Prime Video protects its videos (DRM): some phones or cars refuse " +
                "them or play lower quality. Netflix isn't offered (it refuses in-app browsers).", 13f, color = muted).pad())
            addView(button("Sign in to Prime Video", primary = false) { signIn(Service.PRIME) })
            divider()
            addView(switch("Web browser", prefs.serviceOn(Service.WEB)) { prefs.setServiceOn(Service.WEB, it) })
            addView(text("Apps → Browser opens any website: music, radio, videos, films.", 13f, color = muted).pad())
            addView(switch("Block ads in the browser", prefs.adBlock) { prefs.adBlock = it; refresh() })
            adListStatus = text("", 13f, color = muted).pad()
            addView(adListStatus)
            addView(button("Update the ad block list", primary = false) { updateAdList(quiet = false) })
            divider()
            addView(button("Sign in to YouTube (optional, e.g. Premium)", primary = false) { signIn(Service.YOUTUBE) })
            addView(text("YouTube works without signing in; Google may refuse sign-in inside apps.", 12f, color = muted).pad())
        })

        // ---- Help
        col.addView(card("Help").apply {
            addView(text("In the car: open Android Auto's app grid and tap AutoTube (the TV icon). " +
                "\"AutoTube Sound\" (headphones) is its music page and side card.", 14f, color = muted))
            addView(button("Try the car screen on this phone", primary = false) {
                startActivity(Intent(this@MainActivity, PreviewActivity::class.java))
            })
            addView(button("Android Auto settings", primary = false) { openAndroidAuto() })
            addView(button("Share car log (for problem reports)", primary = false) { shareLog() })
            updateButton = button("Check for updates", primary = false) {
                toast("Checking GitHub…")
                Updates.check(this@MainActivity, force = true) {
                    if (!isFinishing) {
                        refresh()
                        toast(Updates.available(this@MainActivity)?.let { "AutoTube $it is available" } ?: "You have the latest version")
                    }
                }
            }
            addView(updateButton)
        })

        col.addView(text("AutoTube ${Updates.current(this)} · unofficial; not made by or affiliated with Google, " +
            "YouTube, Amazon or Android Auto. Never watch video while driving.", 12f, color = muted).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), 0)
        })

        if (!prefs.noticeAccepted) showNotice()
        try { rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuListener) } catch (e: Throwable) {}
        setupIfAsked(intent)
    }

    override fun onDestroy() {
        try { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuListener) } catch (e: Throwable) {}
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // The car pop-up "AutoTube: tap to show the video" (from the side card's page) is a
        // notification: Android 13+ shows it only if notifications are allowed. Asked once.
        val ask = getPreferences(MODE_PRIVATE)
        if (android.os.Build.VERSION.SDK_INT >= 33 && prefs.noticeAccepted &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !ask.getBoolean("asked_notifications", false)
        ) {
            ask.edit().putBoolean("asked_notifications", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        // Keep the browser's ad block list fresh (weekly), and look for a newer AutoTube (daily).
        if (prefs.adBlock && System.currentTimeMillis() - prefs.adBlockUpdated > 7L * 24 * 3600 * 1000) updateAdList(quiet = true)
        Updates.check(this) { if (!isFinishing) refresh() }
    }

    private fun updateAdList(quiet: Boolean) {
        if (adListUpdating) return
        adListUpdating = true
        if (!quiet) toast("Downloading the ad block list…")
        refresh()
        Thread {
            AdBlock.ensureLoaded(applicationContext)
            val n = AdBlock.update(applicationContext)
            adListUpdating = false
            runOnUiThread {
                if (!quiet) toast(if (n > 0) "Ad block list updated: %,d sites".format(n) else "Couldn't download the list. Check the internet and try again")
                if (!isFinishing) refresh()
            }
        }.start()
    }

    private fun showNotice() {
        AlertDialog.Builder(this)
            .setTitle("Before you start")
            .setMessage(
                "• AutoTube is an unofficial app. It is not made by, endorsed by or affiliated with Google, " +
                    "YouTube or Android Auto.\n\n" +
                    "• By default video shows on the car screen only while the phone's GPS says the car is " +
                    "parked (driving lock; passengers can turn it off). Never watch or operate it while " +
                    "driving, and follow your local laws.\n\n" +
                    "• It shows YouTube's mobile website and, if you leave it on, skips ads. YouTube's terms " +
                    "apply to your use of YouTube.\n\n" +
                    "• Use at your own risk; it comes with no warranty."
            )
            .setCancelable(false)
            .setPositiveButton("I understand") { _, _ -> prefs.noticeAccepted = true; refresh() }
            .setNegativeButton("Quit") { _, _ -> finish() }
            .show()
    }

    /** True while refresh() sets switches, so their listeners don't take it for the user. */
    private var refreshing = false

    private fun refresh() {
        refreshing = true
        try { refreshViews() } finally { refreshing = false }
    }

    private fun refreshViews() {
        // -- Android Auto setup
        val s = Installer.source(this)
        if (s.ok) prefs.directSetupTried = false
        statusSetup.set(s.ok, if (s.ok) "Done: Android Auto lists AutoTube" else "Needed: Android Auto hides AutoTube until it's done")
        setupCard.visibility = if (s.ok) View.GONE else View.VISIBLE
        phoneHint.text = when {
            s.ok -> ""
            prefs.directSetupTried && s.initiator == Installer.SYSTEM_INSTALLER ->
                "This phone's installer ignored the request from AutoTube. Use Shizuku below (no " +
                    "computer) or the computer installer."
            !Installer.canInstall(this) -> "It first asks you to allow AutoTube to install apps (used only for this)."
            else -> ""
        }
        phoneHint.visibility = if (phoneHint.text.isEmpty()) View.GONE else View.VISIBLE
        shizukuHint.text = when (ShizukuSetup.step(this)) {
            ShizukuSetup.Step.NOT_INSTALLED -> "Next: install Shizuku (the button opens Play Store)."
            ShizukuSetup.Step.NOT_RUNNING -> "Next: start Shizuku (open it > \"Start via Wireless debugging\"; " +
                "it shows how to pair once). Then come back here and tap the button."
            ShizukuSetup.Step.NEEDS_PERMISSION -> "Next: tap the button and allow AutoTube in Shizuku's prompt."
            ShizukuSetup.Step.READY -> "Shizuku is running: tap the button, then \"Update\" on the next screen."
        }
        installDetail.text = "Installer: ${s.installer ?: "unknown"}" +
            (if (s.initiator != null) " · made by: ${s.initiator}" else "")

        // -- Driving lock / location
        val fine = DriveGuard.hasLocation(this)
        val always = DriveGuard.hasBackgroundLocation(this)
        lockSwitch.isChecked = prefs.driveLock
        val lockOk: Boolean
        when {
            !prefs.driveLock -> {
                lockOk = true
                statusLocation.set(null, "Off: video also plays while moving (passengers only)")
                locationStatus.text = "Driving lock is off: video also plays while the car moves"
                locationStatus.setTextColor(bad)
                locationButton.visibility = View.GONE
            }
            fine && always -> {
                lockOk = true
                statusLocation.set(true, "On: video only while parked")
                locationStatus.text = "✓ Location allowed all the time"
                locationStatus.setTextColor(good)
                locationButton.visibility = View.GONE
            }
            fine -> {
                lockOk = false
                statusLocation.set(false, "Needs location \"Allow all the time\"")
                locationStatus.text = "Set location to \"Allow all the time\": on the car screen the phone counts " +
                    "AutoTube as in the background, and without it the picture stays covered"
                locationStatus.setTextColor(bad)
                locationButton.text = "Set \"Allow all the time\""
                locationButton.visibility = View.VISIBLE
            }
            else -> {
                lockOk = false
                statusLocation.set(false, "Needs location: the picture stays covered without it")
                locationStatus.text = "✗ Location not allowed: the car screen keeps the picture covered"
                locationStatus.setTextColor(bad)
                locationButton.text = "Allow location"
                locationButton.visibility = View.VISIBLE
            }
        }

        // -- Version
        val newer = Updates.available(this)
        statusUpdate.set(if (newer == null) true else false,
            if (newer == null) "${Updates.current(this)}, up to date" else "AutoTube $newer is available (you have ${Updates.current(this)})")
        updateButton.text = if (newer == null) "Check for updates" else "Download AutoTube $newer"
        updateButton.setOnClickListener {
            if (Updates.available(this) != null) openUrl(Updates.APK) else Updates.check(this, force = true) {
                if (!isFinishing) { refresh(); toast(Updates.available(this)?.let { v -> "AutoTube $v is available" } ?: "You have the latest version") }
            }
        }

        // -- The one next step
        when {
            !s.ok -> { nextButton.text = "Set up Android Auto"; nextAction = { directSetup() }; nextButton.visibility = View.VISIBLE }
            !lockOk -> { nextButton.text = locationButton.text; nextAction = { askLocation() }; nextButton.visibility = View.VISIBLE }
            newer != null -> { nextButton.text = "Download AutoTube $newer"; nextAction = { openUrl(Updates.APK) }; nextButton.visibility = View.VISIBLE }
            else -> { nextButton.text = "All set: open Android Auto settings"; nextAction = { openAndroidAuto() }; nextButton.visibility = View.VISIBLE }
        }

        // -- Send to car
        val apps = YouTubeApp.all(this)
        val yt = YouTubeApp.find(this)
        if (yt != null) {
            val name = YouTubeApp.label(this, yt)
            pickButton.text = "Pick a video in $name"
            pickButton.visibility = View.VISIBLE
            pickTip.text = "In $name tap Share → \"Play in car (AutoTube)\". It plays on the car screen " +
                "(or waits there if the car screen is closed)."
        } else {
            pickButton.visibility = View.GONE
            pickTip.text = "Tip: in the YouTube app or YouTube ReVanced tap Share → \"Play in car (AutoTube)\"."
        }
        changeAppButton.text = "Use a different app (${apps.size} installed)"
        changeAppButton.visibility = if (apps.size > 1) View.VISIBLE else View.GONE
        adsSwitch.isChecked = prefs.skipAds
        autoSyncSwitch.isChecked = prefs.syncAuto
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        autoSyncStatus.text = when {
            prefs.syncAuto && micOk -> "Auto lip sync is on: while a video plays, the phone listens through its " +
                "microphone for a few seconds and adjusts the delay to match the car's speakers; it keeps " +
                "re-checking throughout the video (every ~10–30 s, and every 4 s while the sound is too quiet). " +
                "Moving the slider while auto is on teaches it your correction" +
                (if (prefs.syncBiasMs != 0) " (now ${if (prefs.syncBiasMs > 0) "+" else ""}${prefs.syncBiasMs} ms)" else "") +
                ". Only loudness levels are kept in memory — nothing is recorded, saved or sent."
            prefs.syncAuto && !micOk -> "Microphone permission is missing, so auto lip sync can't measure. " +
                "Turn the switch off and on to allow it."
            else -> "Auto lip sync is off: the slider above is used as a fixed delay. With a wireless adapter " +
                "the delay can change, so auto is recommended."
        }
        if (!syncBar.isPressed) {
            syncBar.progress = (prefs.syncDelayMs / 10).coerceIn(0, 100)
            syncValue.text = syncLabel(prefs.syncDelayMs)
        }
        carStatus.text = if (Bridge.carScreenOpen) "Car screen is open: links play right away"
        else "Car screen is closed: a sent link waits and plays when you open AutoTube in the car"

        adListStatus.text = when {
            !prefs.adBlock -> "Ad blocking is off."
            adListUpdating -> "Downloading the ad block list…"
            prefs.adBlockUpdated == 0L -> "Using the built-in list (main ad networks). The full list downloads automatically."
            else -> "Full list (StevenBlack hosts), updated " +
                java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault()).format(java.util.Date(prefs.adBlockUpdated)) +
                (if (AdBlock.size > 1000) " · %,d sites".format(AdBlock.size) else "")
        }
    }

    // ---------------------------------------------------------------- actions

    /** AutoTube asks the phone's installer itself (accepted by the newer installer and Android 13-). */
    private fun directSetup() {
        if (!Installer.canInstall(this)) {
            toast("Turn on \"Allow from this source\" for AutoTube, then come back and tap again")
            Installer.openInstallPermission(this)
            return
        }
        prefs.directSetupTried = true
        CarLog.add(this, "direct setup requested")
        toast("Tap \"Update\". AutoTube closes while it reinstalls; open it again afterwards")
        Installer.install(this, Installer.selfApk(this))
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        setIntent(i)
        setupIfAsked(i)
    }

    /** The computer installer opens AutoTube with this extra on phones whose installer wants it. */
    private fun setupIfAsked(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_SETUP, false) != true) return
        i.removeExtra(EXTRA_SETUP)
        directSetup()
    }

    private fun shizukuSetup() {
        when (ShizukuSetup.step(this)) {
            ShizukuSetup.Step.NOT_INSTALLED -> {
                toast("Install Shizuku, start it with Wireless debugging, then come back here")
                openStore(ShizukuSetup.PKG)
            }
            ShizukuSetup.Step.NOT_RUNNING -> {
                toast("In Shizuku tap \"Start\" under Wireless debugging, then come back here")
                packageManager.getLaunchIntentForPackage(ShizukuSetup.PKG)?.let { startActivity(it) }
            }
            ShizukuSetup.Step.NEEDS_PERMISSION -> ShizukuSetup.requestPermission(REQ_SHIZUKU)
            ShizukuSetup.Step.READY -> runShizukuInstall()
        }
    }

    private fun runShizukuInstall() {
        Thread {
            val result = try {
                if (ShizukuSetup.setup(this)) "self" else "shell"
            } catch (e: Throwable) { "error: " + (e.cause ?: e) }
            CarLog.add(this, "shizuku setup: $result")
            runOnUiThread {
                when {
                    result == "self" -> directSetup() // newer installer: AutoTube must ask itself
                    result == "shell" -> toast("Tap \"Update\" on the next screen. If Play Protect asks: More details > Install without scanning")
                    else -> toast("Shizuku couldn't open the installer: $result")
                }
            }
        }.start()
    }

    private fun openStore(pkg: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")))
        } catch (e: Exception) {
            openUrl("https://play.google.com/store/apps/details?id=$pkg")
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("No browser found to open $url")
        }
    }

    private fun signIn(s: Service) {
        startActivity(Intent(this, SignInActivity::class.java).putExtra(SignInActivity.EXTRA_SERVICE, s.id))
    }

    private fun shareLog() {
        val log = CarLog.read(this).ifBlank { "No car events recorded yet.\n" }
        val text = "AutoTube ${Updates.current(this)} car log (${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE})\n\n" +
            log.takeLast(60_000)
        startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share car log"))
    }

    private fun openAndroidAuto() {
        val pkg = "com.google.android.projection.gearhead"
        val candidates = listOf(
            Intent("android.intent.action.APPLICATION_PREFERENCES").setPackage(pkg),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg),
            Intent(Intent.ACTION_MAIN).setPackage(pkg),
        )
        for (c in candidates) {
            val ri = packageManager.resolveActivity(c, 0) ?: continue
            try {
                startActivity(Intent(c).setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: Exception) { /* try the next one */ }
        }
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
        } catch (e: Exception) {
            toast("Android Auto isn't installed on this phone")
        }
    }

    private fun askLocation() {
        when {
            !DriveGuard.hasLocation(this) -> requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOC)
            !DriveGuard.hasBackgroundLocation(this) -> {
                toast("Choose \"Allow all the time\"")
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BG_LOC)
            }
        }
    }

    private fun syncLabel(ms: Int): String =
        (if (ms <= 0) "Audio delay: off (0 ms)" else "Audio delay: $ms ms") + (if (prefs.syncAuto) " (auto)" else "")

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == REQ_LOC && results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED &&
            !DriveGuard.hasBackgroundLocation(this)) {
            askLocation() // second step: "all the time"
        }
        if (requestCode == REQ_MIC) {
            val granted = results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED
            prefs.syncAuto = granted
            toast(if (granted) "Auto lip sync on: it will measure each video in the car"
            else "Microphone permission denied: auto lip sync stays off")
        }
        refresh()
    }

    private fun confirmLockOff() {
        AlertDialog.Builder(this)
            .setTitle("Turn off the driving lock?")
            .setMessage("Video will also show while the car is moving. Only for passengers: the driver must " +
                "never watch video while driving, and in many places a screen visible to the driver must " +
                "not show video at all. You are responsible for following your local laws.")
            .setPositiveButton("Turn off") { _, _ -> prefs.driveLock = false; refresh() }
            .setNegativeButton("Keep on") { _, _ -> refresh() }
            .setOnCancelListener { refresh() }
            .show()
    }

    private fun pickInApp() {
        val yt = YouTubeApp.find(this)
        if (yt == null || !YouTubeApp.open(this, yt)) {
            toast("No YouTube app found (or it's disabled)")
            refresh()
            return
        }
        toast("Find the video, then Share → \"Play in car (AutoTube)\"")
    }

    private fun chooseApp() {
        val apps = YouTubeApp.all(this)
        if (apps.size < 2) return refresh()
        val names = apps.map { YouTubeApp.label(this, it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pick videos in")
            .setSingleChoiceItems(names, apps.indexOf(YouTubeApp.find(this)).coerceAtLeast(0)) { d, i ->
                prefs.youtubeApp = apps[i]
                d.dismiss()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun send() {
        val url = YouTubeLinks.fromText(sendBox.text.toString())
        if (url == null) {
            toast("Type a search or paste a link first")
            return
        }
        toast(if (Bridge.send(this, url)) "Playing on the car screen" else "Saved: it plays when you open AutoTube in the car")
        sendBox.setText("")
        refresh()
    }

    // ---------------------------------------------------------------- view helpers

    /** One line of "Your setup": a round ✓ / ! badge, a title and a short state. */
    private inner class StatusRow(title: String) {
        private val badge = TextView(this@MainActivity).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val detail = text("", 13f, color = muted)
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            addView(badge, LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(12) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(title, 15f, bold = true))
                addView(detail)
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
        }

        /** ok = true (green ✓), false (orange !), null (grey –). */
        fun set(ok: Boolean?, state: String) {
            badge.text = when (ok) { true -> "✓"; false -> "!"; null -> "–" }
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(when (ok) { true -> good; false -> bad; null -> muted })
            }
            detail.text = state
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun text(s: String, sp: Float, bold: Boolean = false, color: Int = fg) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.15f)
    }

    private fun label(s: String) = text(s, 15f, bold = true).apply { setPadding(0, dp(10), 0, 0) }

    private fun TextView.pad() = apply { setPadding(0, dp(4), 0, dp(4)) }

    private fun LinearLayout.divider() = addView(View(this@MainActivity).apply {
        setBackgroundColor(if (night) 0xFF2C3236.toInt() else 0xFFDDE3E5.toInt())
    }, LinearLayout.LayoutParams(MATCH, dp(1)).apply { setMargins(0, dp(12), 0, dp(6)) })

    private fun card(title: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply { setColor(cardBg); cornerRadius = dp(20).toFloat() }
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, dp(6), 0, dp(8)) }
        addView(text(title, 18f, bold = true).apply { setPadding(0, 0, 0, dp(6)) })
    }

    private fun switch(label: String, on: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        isChecked = on
        setOnCheckedChangeListener { _, v -> if (!refreshing) onChange(v) }
        setPadding(0, dp(8), 0, 0)
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
    }

    /** A row of equal buttons, one selected (like a segmented control). */
    private fun segmented(options: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(46)).apply { topMargin = dp(8) }
        }
        val views = options.map { o ->
            TextView(this).apply {
                text = o
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                isClickable = true
            }
        }
        fun paint(sel: Int) = views.forEachIndexed { i, v ->
            val on = i == sel
            v.background = pressable(if (on) accent else neutral, if (on) good else neutralPressed, 12)
            v.setTextColor(if (on) Color.WHITE else fg)
            v.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        views.forEachIndexed { i, v ->
            v.setOnClickListener { paint(i); onPick(i) }
            row.addView(v, LinearLayout.LayoutParams(0, MATCH, 1f).apply {
                if (i > 0) leftMargin = dp(6)
            })
        }
        paint(selected)
        return row
    }

    private fun button(label: String, primary: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(if (primary) Color.WHITE else fg)
        if (primary) typeface = Typeface.DEFAULT_BOLD
        background = pressable(if (primary) accent else neutral, if (primary) good else neutralPressed, 14)
        stateListAnimator = null
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(50)).apply { setMargins(0, dp(8), 0, 0) }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val REQ_LOC = 2
        private const val REQ_BG_LOC = 3
        private const val REQ_SHIZUKU = 4
        private const val REQ_NOTIF = 5
        private const val REQ_MIC = 6
        const val EXTRA_SETUP = "com.autotube.car.SETUP"
    }
}
