package com.alarrabtv2.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * ALARRAB TV 2 — مشروع جديد بالكامل، لا علاقة له بكود أو تصميم أي مشروع سابق.
 * يغطي: تحميل واجهة التطبيق (index.html) ضمن WebView، مع تمرير طلبات الشبكة
 * (Xtream/M3U) عبر التطبيق نفسه لتفادي قيود CORS، حفظ حتى 3 حسابات اشتراك
 * (Xtream أو M3U) بشكل مشفّر على الجهاز، ومشغّل فيديو أصلي (ExoPlayer/media3)
 * يغطي الشاشة فوق WebView للبث المباشر والأفلام (يدعم HLS/TS/MP4 حقيقيًا،
 * بعكس عنصر <video> العادي داخل WebView). شاشة الحلقات (مسلسلات) لسا بانتظار
 * فيديو مرجعي خاص فيها.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var root: FrameLayout

    // ---------------- مشغّل الفيديو الأصلي (ExoPlayer / media3) ----------------
    // مشغّل حقيقي يغطي الشاشة بالكامل فوق صفحة الويب (وليس عنصر <video> داخل
    // الصفحة)، لأن WebView بأندرويد ما بيدعم HLS (m3u8) ولا TS ولا MKV أصلًا
    // بعنصر <video> عادي — وهاي الصيغ هي الأشيع بسيرفرات Xtream الحقيقية.
    // ExoPlayer يدعمها كلها، وهو الخيار القياسي لتطبيقات Android TV/IPTV.
    private lateinit var playerView: PlayerView
    private lateinit var playerTitleText: TextView
    private lateinit var playerErrorText: TextView
    private var exo: ExoPlayer? = null
    // playerVisible: هل مشغّل الفيديو هو الطبقة الظاهرة/المتحكّمة حاليًا (صفحة
    // الويب مخفية خلفه)؟ هاد الفلاغ هو يلي يقرر توجيه مفاتيح الريموت وزر "رجوع".
    private var playerVisible = false
    // playerActive: هل في جلسة تشغيل فعلية شغّالة بالخلفية (حتى لو مخفية مؤقتًا
    // لإظهار لوحة تبديل القنوات مثلًا)؟
    private var playerActive = false
    // إذا كانت true، بنبعث أيضًا حدث "رجوع" لصفحة الويب بعد إغلاق المشغّل (مهم
    // لشاشة البث المباشر يلي عندها لوحة JS خاصة لازم تنغلق بنفس اللحظة). لشاشة
    // تفاصيل الفيلم ما في داعي (الصفحة أصلًا ما تغيّرت حالتها لما بدأ التشغيل).
    private var notifyBackToJs = false

    private val plain by lazy { getSharedPreferences("plain", Context.MODE_PRIVATE) }
    private val prefs: SharedPreferences by lazy {
        val mk = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            this, "secure", mk,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun putS(k: String, v: String) {
        try { prefs.edit().putString(k, v).apply(); plain.edit().remove(k).apply() }
        catch (e: Exception) { try { plain.edit().putString(k, v).apply() } catch (e2: Exception) { } }
    }
    private fun getS(k: String): String {
        try { val r = prefs.getString(k, null); if (r != null) return r } catch (e: Exception) { }
        return try { plain.getString(k, "") ?: "" } catch (e: Exception) { "" }
    }

    // شبكة أمان مؤقتة للتشخيص: أي كراش بأي خيط بالتطبيق (مو بس بالمشغّل) ما عاد
    // يسكّر التطبيق ويرجّعنا بصمت لقائمة التلفزيون (متل ما صار بفيديو المستخدم بالضبط) —
    // هلأ رح يظهر نص الخطأ الحقيقي على الشاشة، فنقدر نشوف السبب الفعلي من أول سكرين شوت
    // بدل ما نخمّن بدون أي لوج. هاي إضافة تشخيصية، مش تغيير بمنطق التطبيق نفسه.
    private fun installCrashSafetyNet() {
        Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
            try {
                diagLog("UNCAUGHT EXCEPTION on thread ${thread.name}: ${ex.javaClass.simpleName}: ${ex.message}")
                android.util.Log.e("ALARRABTV2_CRASH", "Uncaught exception on thread ${thread.name}", ex)
                runOnUiThread { showCrashMessage(ex) }
            } catch (ignored: Throwable) { }
        }
    }

    private fun showCrashMessage(t: Throwable) {
        try {
            playerVisible = false
            playerActive = false
            playerView.visibility = View.GONE
            web.visibility = View.VISIBLE
            web.requestFocus()
            val msg = (t.javaClass.simpleName + ": " + (t.message ?: "")).take(500)
            playerErrorText.text = msg
            playerErrorText.visibility = View.VISIBLE
            web.evaluateJavascript(
                "(function(){ if(typeof toast==='function') toast(" + org.json.JSONObject.quote(msg) + "); })();",
                null
            )
        } catch (ignored: Throwable) { }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashSafetyNet()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        root = FrameLayout(this)
        root.isFocusable = false
        root.isFocusableInTouchMode = false
        web = WebView(this)
        // بدون هذا، أجهزة الأندرويد TV كثير منها بتعتبر الريموت مجرد "تنقّل تركيز" بين
        // عناصر View (focus navigation) بدل ما توصل كأحداث ضغط مفاتيح حقيقية لصفحة الويب —
        // وهذا بالضبط سبب مشكلة "الريموت ما يشتغل والماوس بس يشتغل"
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        root.addView(web, FrameLayout.LayoutParams(-1, -1))

        // طبقة مشغّل الفيديو الأصلي — تُضاف فوق WebView لكن تبقى مخفية (GONE)
        // لحد ما تُستدعى Native.playVideo() من صفحة الويب (زر "مشاهدة" أو فتح قناة)
        // ننشئه من layout XML (وليس PlayerView(this) مباشرة) حتى نقدر نفعّل
        // surface_type="texture_view" — هذا يتفادى كراش فوري وصامت معروف على
        // أجهزة Android TV كثيرة لما تتراكب SurfaceView فوق WebView (انظر التعليق
        // في app/src/main/res/layout/player_view.xml).
        playerView = (android.view.LayoutInflater.from(this)
            .inflate(R.layout.player_view, root, false) as PlayerView).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            useController = true
            controllerShowTimeoutMs = 4000
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            visibility = View.GONE
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        playerTitleText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setPadding(36, 28, 36, 0)
            visibility = View.GONE
        }
        root.addView(playerTitleText, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.START))
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            playerTitleText.visibility = if (playerVisible) visibility else View.GONE
        })

        playerErrorText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            gravity = android.view.Gravity.CENTER
            setPadding(60, 60, 60, 60)
            visibility = View.GONE
        }
        root.addView(playerErrorText, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.CENTER))

        setContentView(root)
        hideBars()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowUniversalAccessFromFileURLs = true
            allowFileAccessFromFileURLs = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            textZoom = 100
        }
        web.setBackgroundColor(0xFF000000.toInt())
        web.webViewClient = object : WebViewClient() {
            // يمرّر طلبات الشبكة (Xtream API / ملفات M3U) عبر التطبيق نفسه بدون قيود CORS
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.host != "proxy.local") return null
                val cors = mapOf("Access-Control-Allow-Origin" to "*")
                return try {
                    var target = u.getQueryParameter("u") ?: return null
                    // HttpURLConnection فيها علّة معروفة: instanceFollowRedirects ما بيتابع
                    // التحويل (redirect) لو غيّر البروتوكول (http <-> https) — وهاد شائع جدًا
                    // عند سيرفرات Xtream الحقيقية اللي وراها Cloudflare أو بروكسي عكسي
                    // بيفرض https. فنتابع التحويل يدويًا هون بدل ما نخلي جافا يتكفل فيه.
                    var c: HttpURLConnection
                    var redirects = 0
                    while (true) {
                        c = URL(target).openConnection() as HttpURLConnection
                        c.connectTimeout = 15000
                        c.readTimeout = 30000
                        c.instanceFollowRedirects = false
                        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ALARRABTV2")
                        val code = c.responseCode
                        if (code in 300..399 && redirects < 6) {
                            val loc = c.getHeaderField("Location")
                            if (loc.isNullOrEmpty()) break
                            target = if (loc.startsWith("http://") || loc.startsWith("https://")) loc
                                      else URL(URL(target), loc).toString()
                            redirects++
                            continue
                        }
                        break
                    }
                    val code = c.responseCode
                    val stream = (if (code >= 400) c.errorStream else c.inputStream)
                        ?: ByteArrayInputStream(ByteArray(0))
                    WebResourceResponse(
                        "text/plain", "utf-8", code,
                        if (code in 200..299) "OK" else "Error", cors, stream
                    )
                } catch (e: Exception) {
                    WebResourceResponse(
                        "text/plain", "utf-8", 502, "Bad Gateway", cors,
                        ByteArrayInputStream((e.message ?: "error").toByteArray())
                    )
                }
            }
        }
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Native")
        web.requestFocus()
        web.loadUrl("file:///android_asset/index.html")
    }

    private fun hideBars() {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.hide(android.view.WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { hideBars(); if (playerVisible) playerView.requestFocus() else web.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        if (playerVisible) playerView.requestFocus() else web.requestFocus()
    }

    override fun onPause() {
        super.onPause()
        exo?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        exo?.release()
        exo = null
    }

    // ملاحظة: كان هذا الاستدعاء بالنسخة السابقة يستدعي دالة onBackKey() غير موجودة أصلًا
    // بصفحة index.html (كانت بلا أي تأثير فعليًا) — هذا كان أحد أسباب "زر الرجوع بالريموت
    // ما يشتغل". الإصلاح: نولّد ضغطة مفتاح "رجوع" حقيقية داخل صفحة الويب نفسها، فتتعامل
    // معها نفس آلية keydown/isBackKey() الموجودة أصلًا بكل شاشات index.html.
    private val backKeyJs =
        "(function(){var ev=new KeyboardEvent('keydown',{key:'Backspace',keyCode:4,which:4,bubbles:true,cancelable:true});" +
        "Object.defineProperty(ev,'keyCode',{get:function(){return 4}});document.dispatchEvent(ev);})();"

    override fun onBackPressed() {
        // إذا مشغّل الفيديو الأصلي هو الطبقة الظاهرة حاليًا (مو لوحة تبديل القنوات
        // مثلًا، لأنها بتخفي المشغّل مؤقتًا)، أول ضغطة "رجوع" تطفي الفيديو وترجّع
        // صفحة الويب كما كانت بالضبط — وإذا كانت شاشة بث مباشر (notifyBackToJs=true)
        // منبعث كمان حدث "رجوع" JS حتى تغلق لوحتها الخاصة (#liveplayer) بنفس اللحظة.
        if (playerVisible) {
            val shouldNotify = notifyBackToJs
            closePlayer()
            if (shouldNotify) web.evaluateJavascript(backKeyJs, null)
            return
        }
        web.evaluateJavascript(backKeyJs, null)
    }

    // نوجّه مفاتيح الأسهم/OK بالريموت مباشرة لصفحة الويب بدل ما نسيب أندرويد "ينقّل تركيز"
    // (focus navigation) بين عناصر الواجهة الأصلية ويبلعها قبل ما توصل أصلًا لصفحة الويب —
    // هذا هو السبب الشائع لمشكلة "الريموت ما يستجيب وبس الماوس يشتغل" بأجهزة Android TV.
    // زر "رجوع" ما ضمّيناه هون عمدًا، لأنه إله مسار خاص بأندرويد (onBackPressed) تركناه كما هو.
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        // إذا مشغّل الفيديو هو الطبقة الظاهرة، نسيب أندرويد يوجّه المفتاح بشكل
        // طبيعي للعنصر يلي يملك التركيز حاليًا (أزرار تحكم المشغّل القياسية
        // play/pause/rewind/forward) — تمامًا متل أي شاشة أندرويد عادية، بدون
        // أي توجيه يدوي لـ WebView متل ما نسوي بباقي شاشات التطبيق.
        if (playerVisible) {
            return super.dispatchKeyEvent(event)
        }
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP,
            android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT,
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER,
            android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!web.hasFocus()) web.requestFocus()
                return web.dispatchKeyEvent(event)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------- دعم ريموتات "الماوس الهوائي" (Air Mouse) ----------------
    // بعض الريموتات الرخيصة لا ترسل ضغطات أسهم حقيقية إطلاقًا، إنما تحرّك مؤشر
    // ماوس فقط (MotionEvent بدل KeyEvent) — وهذا سبب شكوى "الريموت ما يشتغل إلا
    // الماوس". الحل هون: نراقب حركة المؤشر نفسها، ولما تتجمّع مسافة كافية
    // بجهة معيّنة، نولّد ضغطة سهم حقيقية (KeyEvent) ونبعثها لصفحة الويب — فتتصرف
    // صفحة الويب بالضبط متل ما لو وصلها ضغط سهم حقيقي من ريموت عادي.
    private var hoverLastX = -1f
    private var hoverLastY = -1f
    private var hoverAccX = 0f
    private var hoverAccY = 0f
    private val hoverStepPx = 55f

    private fun sendSyntheticDpad(keyCode: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        // لما يكون مشغّل الفيديو ظاهر، نوجّه ضغطة السهم الاصطناعية لنفس العنصر
        // يلي يملك التركيز حاليًا (زر تحكم بالمشغّل) بدل ما نفرضها دايمًا على WebView
        val target: View = if (playerVisible) (currentFocus ?: playerView) else web
        target.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0))
        target.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0))
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        val isPointerSource = (event.source and android.view.InputDevice.SOURCE_CLASS_POINTER) != 0
        if (isPointerSource) {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_HOVER_ENTER -> {
                    hoverLastX = event.x; hoverLastY = event.y; hoverAccX = 0f; hoverAccY = 0f
                }
                android.view.MotionEvent.ACTION_HOVER_MOVE -> {
                    if (hoverLastX >= 0f) {
                        hoverAccX += event.x - hoverLastX
                        hoverAccY += event.y - hoverLastY
                        if (!web.hasFocus()) web.requestFocus()
                        if (kotlin.math.abs(hoverAccX) > kotlin.math.abs(hoverAccY)) {
                            if (hoverAccX > hoverStepPx) { sendSyntheticDpad(android.view.KeyEvent.KEYCODE_DPAD_RIGHT); hoverAccX = 0f; hoverAccY = 0f }
                            else if (hoverAccX < -hoverStepPx) { sendSyntheticDpad(android.view.KeyEvent.KEYCODE_DPAD_LEFT); hoverAccX = 0f; hoverAccY = 0f }
                        } else {
                            if (hoverAccY > hoverStepPx) { sendSyntheticDpad(android.view.KeyEvent.KEYCODE_DPAD_DOWN); hoverAccX = 0f; hoverAccY = 0f }
                            else if (hoverAccY < -hoverStepPx) { sendSyntheticDpad(android.view.KeyEvent.KEYCODE_DPAD_UP); hoverAccX = 0f; hoverAccY = 0f }
                        }
                    }
                    hoverLastX = event.x; hoverLastY = event.y
                }
                android.view.MotionEvent.ACTION_HOVER_EXIT -> { hoverLastX = -1f; hoverLastY = -1f }
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // ---------------- سجلّ تشخيصي يُكتب على ملف خطوة بخطوة ----------------
    // الهدف: نعرف بالضبط آخر خطوة نجحت قبل أي كراش — حتى لو الكراش كراش "أصلي"
    // (native) ما بتقدر شبكة أمان جافا تمسكه أصلًا. كل سطر يُكتب ويُحفظ (flush)
    // فورًا على القرص، فحتى لو العملية ماتت بعده بجزء من الثانية، السطر محفوظ.
    private fun diagLog(msg: String) {
        try {
            val f = java.io.File(filesDir, "playback_debug.log")
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            java.io.FileWriter(f, true).use { w ->
                w.appendLine("[$ts] $msg")
            }
        } catch (ignored: Throwable) { }
    }

    private fun readDiagLog(): String {
        return try {
            val f = java.io.File(filesDir, "playback_debug.log")
            if (f.exists()) f.readText().takeLast(4000) else "(لا يوجد سجلّ بعد — جرّب تشغيل قناة أولًا)"
        } catch (t: Throwable) { "تعذّر قراءة السجلّ: ${t.message}" }
    }

    // ---------------- دوال التحكم بمشغّل الفيديو الأصلي ----------------
    private fun ensurePlayer(): ExoPlayer {
        diagLog("ensurePlayer: start, exo==null=${exo==null}")
        var p = exo
        if (p == null) {
            diagLog("ensurePlayer: building ExoPlayer")
            p = ExoPlayer.Builder(this).build()
            diagLog("ensurePlayer: ExoPlayer built ok")
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    diagLog("Player.Listener: state=$state")
                    if (state == Player.STATE_READY) playerErrorText.visibility = View.GONE
                }
                override fun onPlayerError(error: PlaybackException) {
                    // خطأ حقيقي بالتشغيل (رابط خاطئ، صيغة غير مدعومة، فشل اتصال بالسيرفر...)
                    // — نوريه حرفيًا للمستخدم بدل ما نخفيه، هاد تشخيص مهم جدًا لمشاكل السيرفر
                    diagLog("Player.Listener: onPlayerError ${error.errorCodeName}: ${error.message}")
                    playerErrorText.text = (error.message ?: "Playback error")
                    playerErrorText.visibility = View.VISIBLE
                }
            })
            diagLog("ensurePlayer: assigning playerView.player")
            playerView.player = p
            diagLog("ensurePlayer: playerView.player assigned ok")
            exo = p
        }
        return p
    }

    private fun openPlayer(url: String, title: String, notifyJs: Boolean) {
        diagLog("openPlayer: called, url=$url")
        if (url.isBlank()) { diagLog("openPlayer: blank url, aborting"); return }
        try {
            notifyBackToJs = notifyJs
            playerErrorText.visibility = View.GONE
            playerTitleText.text = title
            diagLog("openPlayer: calling ensurePlayer()")
            val p = ensurePlayer()
            diagLog("openPlayer: ensurePlayer() returned ok")
            diagLog("openPlayer: setMediaItem")
            p.setMediaItem(MediaItem.fromUri(android.net.Uri.parse(url)))
            diagLog("openPlayer: setMediaItem ok, calling prepare()")
            p.prepare()
            diagLog("openPlayer: prepare() returned ok")
            p.playWhenReady = true
            diagLog("openPlayer: playWhenReady set, showing playerView")
            playerView.visibility = View.VISIBLE
            web.visibility = View.GONE
            playerVisible = true
            playerActive = true
            diagLog("openPlayer: requesting focus")
            playerView.requestFocus()
            playerView.showController()
            diagLog("openPlayer: fully done, no exception")
        } catch (t: Throwable) {
            // أي خطأ هون (مو بس أخطاء التشغيل اللي يمسكها Player.Listener.onPlayerError
            // لاحقًا) ما عاد يسكّر التطبيق بصمت — نوريه عالشاشة فورًا
            diagLog("openPlayer: EXCEPTION CAUGHT: ${t.javaClass.simpleName}: ${t.message}")
            android.util.Log.e("ALARRABTV2_PLAYER", "openPlayer failed", t)
            showCrashMessage(t)
        }
    }

    // يُستخدم لإخفاء/إظهار المشغّل مؤقتًا (مثلًا عند فتح لوحة تبديل القنوات فوقه)
    // بدون إيقاف التشغيل فعليًا — البث يستمر بالخلفية، فقط العرض يتبدّل
    private fun setPlayerOverlay(show: Boolean) {
        try {
            if (!playerActive) return
            if (show) {
                playerView.visibility = View.VISIBLE
                web.visibility = View.GONE
                playerVisible = true
                playerView.requestFocus()
            } else {
                playerView.visibility = View.GONE
                playerTitleText.visibility = View.GONE
                web.visibility = View.VISIBLE
                playerVisible = false
                web.requestFocus()
            }
        } catch (t: Throwable) {
            android.util.Log.e("ALARRABTV2_PLAYER", "setPlayerOverlay failed", t)
            showCrashMessage(t)
        }
    }

    private fun closePlayer() {
        try {
            exo?.stop()
            playerView.visibility = View.GONE
            playerTitleText.visibility = View.GONE
            playerErrorText.visibility = View.GONE
            web.visibility = View.VISIBLE
            playerVisible = false
            playerActive = false
            web.requestFocus()
        } catch (t: Throwable) {
            android.util.Log.e("ALARRABTV2_PLAYER", "closePlayer failed", t)
            playerVisible = false
            playerActive = false
            web.visibility = View.VISIBLE
        }
    }

    // ---------------- جسر الجافاسكربت ----------------
    inner class Bridge {
        @JavascriptInterface
        fun getProfiles(): String = getS("profiles").ifEmpty { "[]" }

        @JavascriptInterface
        fun saveProfiles(json: String) { putS("profiles", json) }

        // تستخدم فقط من شاشة الإعدادات -> "التواصل والدعم" (أرقام هاتف/موقع حقيقية أدخلها المستخدم)
        @JavascriptInterface
        fun dialNumber(number: String) {
            try {
                val i = android.content.Intent(android.content.Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + number))
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            } catch (e: Exception) { }
        }
        @JavascriptInterface
        fun openUrl(url: String) {
            try {
                val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            } catch (e: Exception) { }
        }
        @JavascriptInterface
        fun getSettings(): String = getS("app_settings").ifEmpty { "{}" }
        @JavascriptInterface
        fun saveSettings(json: String) { putS("app_settings", json) }

        // يُستخدم من Settings -> "التحقق من تحديث" لمقارنة رقم نسخة هاد التنصيب
        // مع رقم آخر نسخة منشورة على GitHub Releases (الوسم/tag نفسه = رقم النسخة)
        @JavascriptInterface
        fun getAppVersionCode(): Long {
            return try {
                val pi = packageManager.getPackageInfo(packageName, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong()
            } catch (e: Exception) { 0L }
        }

        // استدعاءات JS تصل على خيط خلفي (ليس خيط الواجهة الرئيسي)، فلازم
        // runOnUiThread لأي تعديل على Views
        @JavascriptInterface
        fun playVideo(url: String, title: String, notifyBack: Boolean) {
            runOnUiThread { openPlayer(url, title, notifyBack) }
        }
        @JavascriptInterface
        fun setPlayerOverlayVisible(visible: Boolean) {
            runOnUiThread { setPlayerOverlay(visible) }
        }
        @JavascriptInterface
        fun stopVideo() {
            runOnUiThread { closePlayer() }
        }

        // يُستخدم من Settings -> "سجلّ تشخيص التشغيل" لعرض آخر خطوات محاولة
        // تشغيل الفيديو — حتى نعرف أين توقف التطبيق بالضبط عند أي كراش
        @JavascriptInterface
        fun getPlaybackDebugLog(): String = readDiagLog()
    }
}
