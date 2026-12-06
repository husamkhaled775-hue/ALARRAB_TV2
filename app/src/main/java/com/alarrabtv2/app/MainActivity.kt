package com.alarrabtv2.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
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
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * ALARRAB TV 2 — مشروع جديد بالكامل، لا علاقة له بكود أو تصميم أي مشروع سابق.
 * يغطي: تحميل واجهة التطبيق (index.html) ضمن WebView، مع تمرير طلبات الشبكة
 * (Xtream/M3U) عبر التطبيق نفسه لتفادي قيود CORS، حفظ حتى 3 حسابات اشتراك
 * (Xtream أو M3U) بشكل مشفّر على الجهاز، ومشغّل فيديو أصلي (android.media.MediaPlayer
 * + TextureView — بعد أن تبيّن عبر سجلّ تشخيص داخل التطبيق أن مكتبة ExoPlayer/media3
 * كانت تُسبّب كراشًا أصليًا (native) فوريًا وصامتًا عند إنشائها على هذا الجهاز تحديدًا،
 * قبل حتى معرفة أي صيغة فيديو — MediaPlayer هو أقدم وأوسع واجهات أندرويد توافقًا مع
 * عتاد أجهزة Android TV الرخيصة/القديمة)
 * يغطي الشاشة فوق WebView للبث المباشر والأفلام. شاشة الحلقات (مسلسلات) لسا بانتظار
 * فيديو مرجعي خاص فيها.
 */
class MainActivity : Activity() {

    // User-Agent نستخدمه فقط لاتصالات تشغيل الفيديو الفعلية (التحقق من التحويل
    // + setDataSource نفسها) — تأكّد المستخدم إنه نفس الاشتراك اشتغل قبل
    // بمشغّلات تانية على نفس الجهاز، فالاحتمال الأقوى إنه سيرفرات IPTV كثيرة
    // بترفض User-Agent "غريب"/مولّد تلقائيًا كحماية من السرقة، وبتسمح بس لِـ
    // User-Agent مشغّلات معروفة ومقبولة عالميًا — VLC أشهرهم وأكثرهم تساهلًا
    private val STREAM_USER_AGENT = "VLC/3.0.18 LibVLC/3.0.18"

    private lateinit var web: WebView
    private lateinit var root: FrameLayout

    // ---------------- مشغّل الفيديو الأصلي (android.media.MediaPlayer) ----------------
    // مشغّل حقيقي يغطي الشاشة بالكامل فوق صفحة الويب (وليس عنصر <video> داخل
    // الصفحة)، لأن WebView بأندرويد ما بيدعم HLS (m3u8) ولا TS ولا MKV أصلًا
    // بعنصر <video> عادي — وهاي الصيغ هي الأشيع بسيرفرات Xtream الحقيقية.
    //
    // TextureView بدل SurfaceView: طلب المستخدم (بفيديو مرجعي) لوحة تحكم HTML
    // (اسم القناة/البرنامج/الدقة/أزرار) تظهر *فوق* الفيديو وهو شغّال — وهذا غير
    // مدعوم بشكل موثوق مع SurfaceView (بيعمل "ثقب" بالشاشة بمعزل عن ترتيب الطبقات
    // العادي لأندرويد)، بعكس TextureView يلي يترسم كنسيج GPU عادي ويندمج طبيعيًا
    // مع أي عنصر View فوقه. ملاحظة أمانة فنية: هذا التبديل قد يزيد الحمل بالعرض
    // شوي على أجهزة ضعيفة جدًا (TextureView أبطأ نظريًا من SurfaceView)، بس ما
    // بيغيّر شي بخصوص سبب الكراش الأصلي يلي حلّيناه (كان بسبب ExoPlayer.Builder()
    // نفسها، مش نوع الـ Surface) — لازم نتابع سجلّ التشخيص بعد هالتحديث للتأكد.
    private lateinit var videoView: TextureView
    private var videoSurface: Surface? = null
    private lateinit var playerTitleText: TextView
    private lateinit var playerErrorText: TextView
    private var mp: MediaPlayer? = null
    // الرابط/العنوان المطلوب تشغيله، يُستخدم فقط إذا استُدعي playVideo() قبل ما توصل
    // الواجهة (Surface) لحالة "جاهزة" (onSurfaceTextureAvailable) — نأجّل التشغيل
    // الفعلي لتلك اللحظة
    private var pendingUrl: String? = null
    private var pendingTitle: String = ""
    private var surfaceReady = false
    // يتزايد مع كل طلب تشغيل جديد (تبديل قناة سريع مثلًا) — يمنع أن نجلس أصلًا
    // على مشغّل "قديم" انتهى تحضيره بخيط خلفي بعد ما المستخدم كان خلص وانتقل لغيره
    private var playReqId = 0L
    // playerActive: هل في جلسة تشغيل فعلية شغّالة (الفيديو ظاهر تحت صفحة الويب)؟
    // صفحة الويب (WebView) بقت ظاهرة ومركّزة طول الوقت الآن (حتى أثناء التشغيل)،
    // فكل التنقّل بالريموت بيوصل لها مباشرة متل أي شاشة ثانية بالتطبيق — هي يلي
    // قررت تفتح لوحة تبديل القنوات أو تطفي المشغّل عبر Native.stopVideo().
    private var playerActive = false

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
            playerActive = false
            videoView.visibility = View.GONE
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

        // طبقة الفيديو الأصلي تُضاف أولًا (أسفل)، وصفحة الويب تُضاف بعدها (فوق)
        // بخلفية شفّافة — حتى تقدر لوحة تحكم المشغّل (HTML) تترسم فوق الفيديو
        // وهو شغّال، بدل ما تغطّيه بالكامل متل قبل (انظر تعليق videoView بالأعلى)
        videoView = TextureView(this).apply {
            isFocusable = false
            visibility = View.GONE
        }
        videoView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                diagLog("onSurfaceTextureAvailable")
                videoSurface = Surface(st)
                surfaceReady = true
                val url = pendingUrl
                if (url != null) {
                    pendingUrl = null
                    startPlaybackNow(url, pendingTitle)
                }
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                diagLog("onSurfaceTextureDestroyed")
                surfaceReady = false
                videoSurface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        root.addView(videoView, FrameLayout.LayoutParams(-1, -1))

        web = WebView(this)
        // بدون هذا، أجهزة الأندرويد TV كثير منها بتعتبر الريموت مجرد "تنقّل تركيز" بين
        // عناصر View (focus navigation) بدل ما توصل كأحداث ضغط مفاتيح حقيقية لصفحة الويب —
        // وهذا بالضبط سبب مشكلة "الريموت ما يشتغل والماوس بس يشتغل"
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        root.addView(web, FrameLayout.LayoutParams(-1, -1))

        playerTitleText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setPadding(36, 28, 36, 0)
            visibility = View.GONE
        }
        root.addView(playerTitleText, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.START))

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
        // شفّاف حتى يظهر فيديو المشغّل الأصلي (videoView، تحتها بترتيب الطبقات)
        // من خلال منطقة #liveplayer بصفحة index.html (شفّافة الآن بالـCSS)، بينما
        // كل شاشة ثانية بالتطبيق محفوظة بخلفية معتمة حقيقية (html,body{background:var(--bg)})
        web.setBackgroundColor(android.graphics.Color.TRANSPARENT)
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
        if (hasFocus) { hideBars(); web.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        web.requestFocus()
    }

    override fun onPause() {
        super.onPause()
        try { mp?.pause() } catch (ignored: Throwable) { }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { mp?.release() } catch (ignored: Throwable) { }
        mp = null
    }

    // ملاحظة: كان هذا الاستدعاء بالنسخة السابقة يستدعي دالة onBackKey() غير موجودة أصلًا
    // بصفحة index.html (كانت بلا أي تأثير فعليًا) — هذا كان أحد أسباب "زر الرجوع بالريموت
    // ما يشتغل". الإصلاح: نولّد ضغطة مفتاح "رجوع" حقيقية داخل صفحة الويب نفسها، فتتعامل
    // معها نفس آلية keydown/isBackKey() الموجودة أصلًا بكل شاشات index.html.
    private val backKeyJs =
        "(function(){var ev=new KeyboardEvent('keydown',{key:'Backspace',keyCode:4,which:4,bubbles:true,cancelable:true});" +
        "Object.defineProperty(ev,'keyCode',{get:function(){return 4}});document.dispatchEvent(ev);})();"

    override fun onBackPressed() {
        // صفحة الويب ظاهرة ومركّزة طول الوقت الآن (حتى أثناء تشغيل الفيديو، يلي
        // بيترسم تحتها)، فزر "رجوع" دايمًا بس بيولّد ضغطة Backspace حقيقية جوا
        // الصفحة، وآلية keydown/isBackKey() الموجودة أصلًا بـindex.html هي يلي
        // بتقرر شو تسوي فيها (تغلق لوحة تبديل القنوات، أو تطفي المشغّل عبر
        // Native.stopVideo()، أو ترجع لشاشة سابقة... إلخ).
        web.evaluateJavascript(backKeyJs, null)
    }

    // نوجّه مفاتيح الأسهم/OK بالريموت مباشرة لصفحة الويب بدل ما نسيب أندرويد "ينقّل تركيز"
    // (focus navigation) بين عناصر الواجهة الأصلية ويبلعها قبل ما توصل أصلًا لصفحة الويب —
    // هذا هو السبب الشائع لمشكلة "الريموت ما يستجيب وبس الماوس يشتغل" بأجهزة Android TV.
    // زر "رجوع" ما ضمّيناه هون عمدًا، لأنه إله مسار خاص بأندرويد (onBackPressed) تركناه كما هو.
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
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
        web.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0))
        web.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0))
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
    // (native) ما بتقدر شبكة أمان جافا تمسكه أصلًا.
    //
    // مهم جدًا: الكتابة الفعلية على القرص تصير على خيط مخصّص منفصل تمامًا (ليس
    // الخيط الرئيسي ولا خيط تشغيل الفيديو)، لأن تبيّن من سجلّ سابق أن تخزين هذا
    // الجهاز بالذات بطيء جدًا أحيانًا بعمليات الكتابة — وبما إنه استدعاء diagLog()
    // نفسه كان متزامنًا (synchronous)، أي بطء بالقرص كان ينعكس كتجميد كامل على أي
    // كود استدعاه (بما فيه تحديث رسالة الخطأ بعد 15 ثانية!) — فيخفي المشكلة الحقيقية
    // بدل ما يشخّصها. هلأ diagLog() بترجع فورًا دايمًا (بس تحط السطر بالطابور)،
    // بغض النظر عن سرعة القرص.
    private val logExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun diagLog(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        try {
            logExecutor.execute {
                try {
                    val f = java.io.File(filesDir, "playback_debug.log")
                    java.io.FileWriter(f, true).use { w ->
                        w.appendLine("[$ts] $msg")
                    }
                } catch (ignored: Throwable) { }
            }
        } catch (ignored: Throwable) { }
    }

    private fun readDiagLog(): String {
        return try {
            val f = java.io.File(filesDir, "playback_debug.log")
            if (f.exists()) f.readText().takeLast(4000) else "(لا يوجد سجلّ بعد — جرّب تشغيل قناة أولًا)"
        } catch (t: Throwable) { "تعذّر قراءة السجلّ: ${t.message}" }
    }

    // ---------------- دوال التحكم بمشغّل الفيديو الأصلي (MediaPlayer) ----------------
    // إيقاف/تحرير مشغّل شغّال فعليًا على بث مباشر (reset/release) ممكن ياخد
    // وقت ملموس (قطع اتصال الشبكة، تحرير الـ codec...) — وتبيّن إنه كان بيصير
    // على الخيط الرئيسي، فيجمّد زر "رجوع"/تبديل القناة لثوانٍ قبل ما يستجيب.
    // ننقل التحرير الفعلي لخيط خلفي منفصل (fire-and-forget) بدل ما ننتظره.
    private fun releasePlayerQuiet() {
        val old = mp
        mp = null
        if (old == null) return
        Thread {
            try { old.setSurface(null) } catch (ignored: Throwable) { }
            try { old.reset() } catch (ignored: Throwable) { }
            try { old.release() } catch (ignored: Throwable) { }
        }.start()
    }

    // نفس مشكلة التحويل (redirect) http<->https اللي صلّحناها يدويًا لبروكسي
    // WebView (شائعة جدًا بسيرفرات Xtream وراها Cloudflare/بروكسي عكسي) —
    // مكدّس الشبكة الداخلي لـ MediaPlayer ما بيتابعها بشكل موثوق أحيانًا، فبيضل
    // "يحمّل" بصمت بدون أي خطأ وبدون أي صورة أبدًا. نحلّ الرابط النهائي يدويًا
    // قبل ما نعطيه لـ MediaPlayer، بنفس أسلوب shouldInterceptRequest بالضبط.
    // سجلّ التشخيص كشف إنه رابط البث النهائي (بعد التحويل) يحتوي رمز طويل يشبه
    // "توكن" دخول لمرة/جلسة واحدة (live/play/<token>/...) — وإنه MediaPlayer
    // بيفشل بخطأ اتصال عام (MEDIA_ERROR_SYSTEM) مباشرة بعد ما إحنا تحققنا من هذا
    // الرابط بأنفسنا بطلب GET كامل. الاحتمال الأرجح: اتصالنا نحن (للتحقق من
    // التحويل) كان أصلًا "يستهلك" الجلسة/التوكن ذو الاستخدام الواحد قبل ما يوصل
    // MediaPlayer يعمل اتصاله الخاص على نفس الرابط بالضبط — فيترفض كمحاولة ثانية.
    // الحل: نستخدم HEAD (بدون تنزيل أي محتوى فعلي) بدل GET، لأن أغلب خوادم البث
    // بترد عليه بدون ما تعتبره "بدء مشاهدة" فعلي يستهلك الجلسة.
    private fun resolveFinalUrl(urlStr: String): String {
        var target = urlStr
        var redirects = 0
        try {
            while (redirects < 6) {
                val c = URL(target).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.instanceFollowRedirects = false
                c.requestMethod = "HEAD"
                c.setRequestProperty("User-Agent", STREAM_USER_AGENT)
                val code = try { c.responseCode } catch (t: Throwable) {
                    // بعض الخوادم ما بتدعم HEAD أصلًا (ترجع خطأ بدل كود تحويل) —
                    // بهالحالة نوقف المتابعة ونستخدم آخر رابط وصلنا له كما هو
                    diagLog("resolveFinalUrl: HEAD failed on $target (${t.message}), stopping here")
                    c.disconnect()
                    break
                }
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrEmpty()) break
                    target = if (loc.startsWith("http://") || loc.startsWith("https://")) loc
                              else URL(URL(target), loc).toString()
                    redirects++
                    diagLog("resolveFinalUrl: redirect ($code) -> $target")
                    continue
                }
                c.disconnect()
                diagLog("resolveFinalUrl: final response code=$code (not a redirect), using this url as-is")
                break
            }
        } catch (t: Throwable) {
            diagLog("resolveFinalUrl: failed (${t.message}), using original url as-is")
            return urlStr
        }
        return target
    }

    // تُستدعى فقط لما تكون الـ Surface جاهزة فعليًا (بعد onSurfaceTextureAvailable)، لأن
    // MediaPlayer.setSurface() يحتاج Surface حقيقية موجودة مسبقًا.
    //
    // مهم جدًا: setDataSource(url) لرابط شبكة ممكن يعمل اتصال (DNS + فتح اتصال
    // HTTP أولي) بشكل متزامن (blocking) — وإذا صار هذا على الخيط الرئيسي (UI
    // thread) وطوّل السيرفر بالرد، أندرويد يعتبرها "التطبيق ما بيستجيب" (ANR)
    // ويقفل التطبيق (أحيانًا بصمت على أجهزة TV بدون أي Dialog) — بالضبط عرض
    // "يعلّق ثواني ثم يطلع". لذلك ننقل كل هذا لخيط خلفي منفصل. ملاحظة: MediaPlayer
    // تلقائيًا بيبعت كل الأحداث (onPrepared/onError) على خيط الواجهة الرئيسي حتى
    // لو أنشأناه من خيط خلفي بلا Looper خاص فيه (هذا سلوك موثّق بمكتبة أندرويد).
    private fun startPlaybackNow(url: String, title: String) {
        diagLog("startPlaybackNow: start, url=$url")
        releasePlayerQuiet()
        playReqId++
        val myReqId = playReqId
        // "prepared" هون معناها الفعلي "انحسم أمر هذا الطلب" (نجح أو فشل بخطأ واضح)،
        // مش حرفيًا "جهز للتشغيل" فقط — حتى حارس الـ15 ثانية ما يطلع رسالة "ما في
        // ردّ" مربكة فوق رسالة خطأ حقيقية ظهرت أصلًا قبلها
        var prepared = false
        Thread {
            try {
                diagLog("startPlaybackNow(bg): creating MediaPlayer()")
                val p = MediaPlayer()
                diagLog("startPlaybackNow(bg): MediaPlayer() created ok")
                p.setOnErrorListener { _, what, extra ->
                    // خطأ حقيقي بالتشغيل (رابط خاطئ، صيغة غير مدعومة، فشل اتصال بالسيرفر...)
                    // — نوريه حرفيًا للمستخدم بدل ما نخفيه، هاد تشخيص مهم جدًا لمشاكل السيرفر
                    diagLog("MediaPlayer.onError: what=$what extra=$extra")
                    prepared = true
                    runOnUiThread {
                        playerErrorText.text = "Playback error (what=$what, extra=$extra)"
                        playerErrorText.visibility = View.VISIBLE
                    }
                    true
                }
                p.setOnPreparedListener {
                    diagLog("MediaPlayer.onPrepared")
                    prepared = true
                    runOnUiThread { playerErrorText.visibility = View.GONE }
                    try { it.start() } catch (t: Throwable) { diagLog("MediaPlayer.start() threw: ${t.message}") }
                }
                // دقة الفيديو الفعلية (لِشارة "WxH" بلوحة التحكم بصفحة الويب، حرفيًا متل
                // الفيديو المرجعي) — القيمة الوحيدة الموثوقة اللي MediaPlayer فعلًا
                // بيوفّرها بشكل قياسي؛ معدّل الإطارات (FPS) ما إله واجهة برمجية مباشرة
                // بـMediaPlayer، فما منعرضه إلا لو قدرنا نقرأه من meta-data الملف نفسه
                // (انظر resolveTrackFps) — تجنّبًا لعرض رقم مخمّن وغير حقيقي.
                p.setOnVideoSizeChangedListener { _, w, h ->
                    if (w > 0 && h > 0) {
                        runOnUiThread {
                            web.evaluateJavascript(
                                "(function(){ if(typeof onNativeVideoInfo==='function') onNativeVideoInfo(" + w + "," + h + "); })();",
                                null
                            )
                        }
                    }
                }
                // حارس زمني: لو خلال 15 ثانية ما وصل أي حدث (لا onPrepared ولا onError) —
                // يعني السيرفر ما عم يرد نهائيًا (مثلًا تحويل http/https ما انحل، أو
                // الرابط معلّق) — نوري رسالة بدل ما يضل المستخدم يحدّق بشاشة سودة بدون تفسير
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (!prepared && myReqId == playReqId) {
                        // نحدّث الواجهة أولًا قبل أي استدعاء تاني (حتى لو صار بطيء) — حتى
                        // لا يبقى المستخدم بدون أي رسالة إذا تأخر أي شي آخر
                        playerErrorText.text = "لا يوجد ردّ من السيرفر خلال 15 ثانية — تأكد من الاشتراك/الاتصال"
                        playerErrorText.visibility = View.VISIBLE
                        diagLog("startPlaybackNow: TIMEOUT after 15s with no onPrepared/onError — server not responding")
                    }
                }, 15000)
                diagLog("startPlaybackNow(bg): setSurface")
                val sf = videoSurface
                if (sf != null) p.setSurface(sf) else diagLog("startPlaybackNow(bg): WARNING videoSurface is null")
                diagLog("startPlaybackNow(bg): resolving final URL (يتابع أي تحويل http->https يدويًا)")
                val finalUrl = resolveFinalUrl(url)
                // تأكد المستخدم إنه نفس هالاشتراك اشتغل تمام بمشغّلات تانية قبل — فالمشكلة
                // مش بالجهاز ولا بالاشتراك. الفرق الوحيد الملموس بكودنا: setDataSource(String)
                // بيستخدم الـ User-Agent الافتراضي لأندرويد ("stagefright/...")، وكثير سيرفرات
                // IPTV بترفض أي اتصال بـ User-Agent "غريب" كحماية من السرقة، وبتسمح بس
                // لـ User-Agent مشغّلات معروفة (VLC أشهرهم وأكثرهم قبولًا عالميًا). نمرّره هون
                // صراحة بنفس طريقة setDataSource(Context, Uri, headers) بدل الطريقة الافتراضية.
                diagLog("startPlaybackNow(bg): resolved final url=$finalUrl, calling setDataSource with explicit User-Agent")
                p.setDataSource(this@MainActivity, android.net.Uri.parse(finalUrl), mapOf("User-Agent" to STREAM_USER_AGENT))
                diagLog("startPlaybackNow(bg): setDataSource ok, prepareAsync")
                p.prepareAsync()
                diagLog("startPlaybackNow(bg): prepareAsync() returned ok (preparing in background)")
                if (myReqId == playReqId) {
                    mp = p
                } else {
                    // المستخدم بدّل لقناة/فيديو ثاني وهذا الطلب صار قديم — نتخلص منه بهدوء
                    diagLog("startPlaybackNow(bg): superseded by a newer request, releasing")
                    try { p.release() } catch (ignored: Throwable) { }
                }
            } catch (t: Throwable) {
                diagLog("startPlaybackNow(bg): EXCEPTION CAUGHT: ${t.javaClass.simpleName}: ${t.message}")
                android.util.Log.e("ALARRABTV2_PLAYER", "startPlaybackNow failed", t)
                runOnUiThread { showCrashMessage(t) }
            }
        }.start()
    }

    private fun openPlayer(url: String, title: String, notifyJs: Boolean) {
        diagLog("openPlayer: called, url=$url")
        if (url.isBlank()) { diagLog("openPlayer: blank url, aborting"); return }
        try {
            playerErrorText.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            playerActive = true
            diagLog("openPlayer: requesting focus, surfaceReady=$surfaceReady")
            web.requestFocus()
            if (surfaceReady) {
                startPlaybackNow(url, title)
            } else {
                diagLog("openPlayer: surface not ready yet, deferring to onSurfaceTextureAvailable()")
                pendingUrl = url
                pendingTitle = title
            }
            diagLog("openPlayer: fully done, no exception")
        } catch (t: Throwable) {
            // أي خطأ هون ما عاد يسكّر التطبيق بصمت — نوريه عالشاشة فورًا
            diagLog("openPlayer: EXCEPTION CAUGHT: ${t.javaClass.simpleName}: ${t.message}")
            android.util.Log.e("ALARRABTV2_PLAYER", "openPlayer failed", t)
            showCrashMessage(t)
        }
    }

    private fun closePlayer() {
        try {
            pendingUrl = null
            releasePlayerQuiet()
            videoView.visibility = View.GONE
            playerErrorText.visibility = View.GONE
            playerActive = false
        } catch (t: Throwable) {
            android.util.Log.e("ALARRABTV2_PLAYER", "closePlayer failed", t)
            playerActive = false
        }
    }

    private fun pausePlayer() { try { mp?.pause() } catch (ignored: Throwable) { } }
    private fun resumePlayer() { try { mp?.start() } catch (ignored: Throwable) { } }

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
        // لم تعد مستخدمة فعليًا — صفحة الويب (ولوحة تبديل القنوات) صارت تترسم فوق
        // الفيديو مباشرة بدل ما تحتاج تخفيه وتظهره (انظر تعليق videoView بالأعلى).
        // أبقيناها بلا أي تأثير (no-op) فقط حتى ما تكسر استدعاء JS قديم محتمل.
        @JavascriptInterface
        fun setPlayerOverlayVisible(visible: Boolean) { }
        @JavascriptInterface
        fun stopVideo() {
            runOnUiThread { closePlayer() }
        }
        // تحكّم تشغيل/إيقاف مؤقت — لزر Play/Pause بلوحة التحكم الجديدة فوق الفيديو
        @JavascriptInterface
        fun pauseVideo() { runOnUiThread { pausePlayer() } }
        @JavascriptInterface
        fun resumeVideo() { runOnUiThread { resumePlayer() } }

        // يُستخدم من Settings -> "سجلّ تشخيص التشغيل" لعرض آخر خطوات محاولة
        // تشغيل الفيديو — حتى نعرف أين توقف التطبيق بالضبط عند أي كراش
        @JavascriptInterface
        fun getPlaybackDebugLog(): String = readDiagLog()
    }
}
