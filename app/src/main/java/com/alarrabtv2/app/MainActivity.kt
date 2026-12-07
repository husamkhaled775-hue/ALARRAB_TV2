package com.alarrabtv2.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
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
 * + SurfaceView — بعد أن تبيّن عبر سجلّ تشخيص داخل التطبيق أن مكتبة ExoPlayer/media3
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
    private lateinit var surfaceView: SurfaceView
    private lateinit var playerTitleText: TextView
    private lateinit var playerErrorText: TextView
    private var mp: MediaPlayer? = null
    // الرابط/العنوان المطلوب تشغيله، يُستخدم فقط إذا استُدعي playVideo() قبل ما توصل
    // الواجهة (Surface) لحالة "جاهزة" (surfaceCreated) — نأجّل التشغيل الفعلي لتلك اللحظة
    private var pendingUrl: String? = null
    private var pendingTitle: String = ""
    private var surfaceReady = false
    // يتزايد مع كل طلب تشغيل جديد (تبديل قناة سريع مثلًا) — يمنع أن نجلس أصلًا
    // على مشغّل "قديم" انتهى تحضيره بخيط خلفي بعد ما المستخدم كان خلص وانتقل لغيره
    private var playReqId = 0L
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
            surfaceView.visibility = View.GONE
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
        surfaceView = SurfaceView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            visibility = View.GONE
        }
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                diagLog("surfaceCreated")
                surfaceReady = true
                val url = pendingUrl
                if (url != null) {
                    pendingUrl = null
                    startPlaybackNow(url, pendingTitle)
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                diagLog("surfaceDestroyed")
                surfaceReady = false
            }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))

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
        if (hasFocus) { hideBars(); if (playerVisible) surfaceView.requestFocus() else web.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        if (playerVisible) surfaceView.requestFocus() else web.requestFocus()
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
        // بالإضافة لتوجيه المفاتيح تحت، نبلّغ صفحة الويب بأي ضغطة فعلية توصل هالدالة
        // (بغض النظر هل هي بالمجموعة المُمرَّرة أصلًا أو لأ) — هاد يغذّي شاشة
        // "Settings -> Remote control -> Test your remote" (ميزة حقيقية من الفيديو
        // المرجعي)، وبنفس الوقت ظلّ أداة التشخيص يلي استخدمناها قبل لحل مشكلة
        // "فوق" (JS تتجاهل الاستدعاء إذا الشاشة هاي مش مفتوحة، فلا تأثير عادي).
        try {
            web.evaluateJavascript(
                "(function(){ if(window.onNativeKeyProbe) window.onNativeKeyProbe(" + event.keyCode + "," + event.action + "); })();",
                null
            )
        } catch (ignored: Throwable) { }
        diagLog("dispatchKeyEvent: keyCode=${event.keyCode} action=${event.action} repeat=${event.repeatCount} playerVisible=$playerVisible webHasFocus=${web.hasFocus()}")
        // تصحيح جوهري: الافتراض القديم هون كان غلط — "نسيب أندرويد يوجّه المفتاح
        // بشكل طبيعي... أزرار تحكم المشغّل القياسية play/pause/rewind/forward"
        // بيفترض وجود MediaController/MediaSession أصلي بيتعامل تلقائيًا مع
        // أزرار الريموت أثناء التشغيل — هذا غير موجود إطلاقًا بهاي الشاشة (بس
        // SurfaceView فاضي + android.media.MediaPlayer، ما فيه أي ربط لأزرار
        // الأسهم/OK بأي تحكم). النتيجة الفعلية: أي ضغطة ريموت أثناء التشغيل كانت
        // تروح لـsuper.dispatchKeyEvent() وما تلاقي أي عنصر أصلي يتعامل معها،
        // فتختفي بصمت — وهذا بالضبط سبب "الريموت يتجمد كليًا أثناء تشغيل قناة
        // مباشرة أو فيلم" يلي أبلغ عنه المستخدم (قائمة تبديل القنوات ولوحة
        // الآن/القادم ولوحة تحسين الصورة الموجودة أصلًا بصفحة الويب ما كانت توصلها
        // أي ضغطة ريموت حقيقية إطلاقًا، رغم نجاحها بكل اختبارات المحاكاة). الإصلاح:
        // نوجّه هاي المفاتيح لصفحة الويب بنفس الطريقة بالضبط المستخدمة بباقي
        // الشاشات، حتى تتعامل معها منطق JS الموجود أصلًا (تبديل قنوات/EPG/تحسين
        // الصورة)، بدل ما تروح لمكان ما فيه شي يتعامل معها أصلًا.
        //
        // تنبيه هام: رجعنا هون لـ"قائمة سماح" (allowlist) ضيقة ومحددة، بدل
        // قائمة منع عامة كانت مجرّبة سابقًا وتبيّن إنها خطرة — لو وجّهنا *كل*
        // كود زر (إلا المحجوز) لصفحة الويب، كان هذا رح يكسر الكتابة الفعلية
        // بحقول النص (مضيف اشتراك: host/user/pass) لأنه كل حرف/رقم مكتوب
        // بلوحة مفاتيح فعلية إله كود أندرويد مش بالقائمة أصلًا، وما كان
        // ليوصل أبدًا لصفحة الويب لو اعتمدنا هيك منطق — فيعطّل الكتابة كليًا.
        // لذلك رجعنا لقائمة سماح ضيقة بس لأزرار التنقل المعروفة، وركّزنا
        // الإصلاح الحقيقي (تصحيح ثالث تحت) على *طريقة* التوجيه نفسها.
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP,
            android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT,
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER,
            android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
            android.view.KeyEvent.KEYCODE_MENU,
            android.view.KeyEvent.KEYCODE_INFO,
            android.view.KeyEvent.KEYCODE_GUIDE,
            80 /* 'p'/'P' تُستخدم أيضًا كبديل لفتح لوحة تحسين الصورة */ -> {
                // تصحيح ثالث (جوهري، هذا هو الإصلاح الفعلي لمشكلة "فوق"):
                // قبل هذا التصحيح كنا نستخدم `web.dispatchKeyEvent(event)` —
                // يعني نسلّم كائن KeyEvent أندرويد لـWebView نفسها لتترجمه
                // داخليًا لحدث DOM. فيديو حقيقي من المستخدم أثبت إنه حتى بعد
                // إصلاحَي القائمة/منع السلوك الافتراضي بصفحة الويب، زر "فوق"
                // تحديدًا ضل عالق — رغم إنه "تحت"/"رجوع" شغالين منيح، ونفس
                // الريموت شغال ١٠٠٪ بتطبيقات تانية بنفس الجهاز (يعني مش عطل
                // بالريموت ولا نظام التشغيل، والمشكلة خاصة بتطبيقنا تحديدًا).
                // هذا يرجّح إنه ترجمة WebView الداخلية لـKeyEvent->DOM هي
                // الحلقة الفاشلة هون تحديدًا (مشكلة معروفة تاريخيًا بمتصفحات
                // WebView، خصوصًا لسهم الأعلى فوق حاويات قابلة للتمرير) —
                // الحدث يختفي *قبل* ما يوصل أصلًا لمستمع keydown بالصفحة، فلا
                // فائدة من أي منع افتراضي JS لأنه ما في حدث أصلًا ليُمنع.
                // الحل: نتجاوز ترجمة WebView كليًا، ونستخدم نفس الأسلوب
                // المُثبت نجاحه فعليًا (زر الرجوع عبر onBackPressed +
                // onNativeKeyProbe): نص جافاسكريبت صريح (window.onNativeNavKey)
                // يبني حدث KeyboardEvent بنفسه من رقم الكود الخام مباشرة
                // ويرسله هو لصفحة document — فيوصل لنفس مستمع keydown
                // الموجود أصلًا بدون المرور إطلاقًا من مسار WebView الداخلي.
                if (!web.hasFocus()) web.requestFocus()
                try {
                    web.evaluateJavascript(
                        "(function(){ if(window.onNativeNavKey) window.onNativeNavKey(" + event.keyCode + "," + event.action + "); })();",
                        null
                    )
                } catch (ignored: Throwable) { }
                return true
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
        val target: View = if (playerVisible) (currentFocus ?: surfaceView) else web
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
            try { old.setDisplay(null) } catch (ignored: Throwable) { }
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
    // ذاكرة مؤقتة قصيرة لرابط كل قناة بعد حلّ التحويل (redirect) — تحسين سرعة فتح
    // القناة المطلوب: فتح نفس القناة مرتين قريبتين (رجوع بالتبديل، أو فتح نفس
    // القناة من جديد خلال نفس الجلسة) كان رح يعيد نفس طلب HEAD من الصفر في كل
    // مرة (جولة شبكة كاملة إضافية قبل حتى ما يبلش الاتصال الفعلي بالفيديو).
    // صلاحية قصيرة جدًا (20 ثانية) عمدًا، لأنه رابط الـCDN المُحوَّل إليه ممكن
    // يتغيّر/ينتهي بسرعة بسيرفرات Xtream، فما بدنا نستخدم رابط قديم فاسد.
    private val resolvedUrlCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    private fun resolveFinalUrl(urlStr: String): String {
        resolvedUrlCache[urlStr]?.let { (cached, ts) ->
            if (android.os.SystemClock.elapsedRealtime() - ts < 20_000) {
                diagLog("resolveFinalUrl: cache hit (resolved within last 20s), skipping HEAD round-trip")
                return cached
            }
        }
        var target = urlStr
        var redirects = 0
        try {
            while (redirects < 6) {
                val c = URL(target).openConnection() as HttpURLConnection
                // كانت 8000/8000 — قلّلناها حتى لا نطوّل انتظار فتح القناة لما يكون
                // في تأخير أو خلل بسيرفر وسيط؛ ما زالت كافية لأي سيرفر طبيعي
                c.connectTimeout = 4000
                c.readTimeout = 4000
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
        resolvedUrlCache[urlStr] = target to android.os.SystemClock.elapsedRealtime()
        return target
    }

    // تُستدعى فقط لما تكون الـ Surface جاهزة فعليًا (بعد surfaceCreated)، لأن
    // MediaPlayer.setDisplay() يحتاج Surface حقيقية موجودة مسبقًا.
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
                diagLog("startPlaybackNow(bg): setDisplay")
                p.setDisplay(surfaceView.holder)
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
            notifyBackToJs = notifyJs
            playerErrorText.visibility = View.GONE
            playerTitleText.text = title
            playerTitleText.visibility = View.VISIBLE
            surfaceView.visibility = View.VISIBLE
            web.visibility = View.GONE
            playerVisible = true
            playerActive = true
            diagLog("openPlayer: requesting focus, surfaceReady=$surfaceReady")
            surfaceView.requestFocus()
            if (surfaceReady) {
                startPlaybackNow(url, title)
            } else {
                diagLog("openPlayer: surface not ready yet, deferring to surfaceCreated()")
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

    // يُستخدم لإخفاء/إظهار المشغّل مؤقتًا (مثلًا عند فتح لوحة تبديل القنوات فوقه)
    // بدون إيقاف التشغيل فعليًا — البث يستمر بالخلفية، فقط العرض يتبدّل
    private fun setPlayerOverlay(show: Boolean) {
        try {
            if (!playerActive) return
            if (show) {
                surfaceView.visibility = View.VISIBLE
                playerTitleText.visibility = View.VISIBLE
                web.visibility = View.GONE
                playerVisible = true
                surfaceView.requestFocus()
            } else {
                surfaceView.visibility = View.GONE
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
            pendingUrl = null
            releasePlayerQuiet()
            surfaceView.visibility = View.GONE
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

        // لوحة المفاتيح الافتراضية (الشاشة البرمجية): فيديو حقيقي من المستخدم
        // أظهر إنه بعد ما صار زر "فوق" يوصل منيح لصفحة الويب (إصلاح dispatchKeyEvent
        // أعلاه)، التنقل بين حقول "إضافة اشتراك" (سيرفر/يوزر/باسورد) صار يشتغل
        // فعلاً، لكن الحقل يوصله التركيز (`element.focus()` من الجافاسكربت) من
        // غير ما تطلع لوحة المفاتيح على الشاشة إطلاقًا — فيبقى المستخدم شايف
        // مؤشر الكتابة بس ما قادر يكتب فعليًا. هذا تصرّف معروف ومُوثّق بمتصفح
        // WebView: استدعاء focus() من جافاسكربت (بعكس لمسة مستخدم حقيقية على
        // الشاشة) غالبًا ما يفعّل InputMethodManager تلقائيًا. الحل: صفحة الويب
        // تنادي هالدالة بشكل صريح كل ما ينتقل التركيز فعليًا لحقل نص (عبر
        // مستمع 'focusin' بالجافاسكربت)، ونحنا نجبر ظهور اللوحة يدويًا.
        @JavascriptInterface
        fun showKeyboard() {
            runOnUiThread {
                try {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    web.requestFocus()
                    imm.showSoftInput(web, android.view.inputmethod.InputMethodManager.SHOW_FORCED)
                } catch (ignored: Throwable) { }
            }
        }
        @JavascriptInterface
        fun hideKeyboard() {
            runOnUiThread {
                try {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm.hideSoftInputFromWindow(web.windowToken, 0)
                } catch (ignored: Throwable) { }
            }
        }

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

        // ---------------- تقديم/ترجيع/إيقاف مؤقت لتشغيل فيلم/حلقة (VOD) ----------------
        // android.media.MediaPlayer يدعم seekTo()/pause()/start() أصلًا كـ API رسمي
        // وآمن — ما إلها علاقة إطلاقًا بمعالجة الفيديو الحيّة (العكس تمامًا عن
        // Picture Enhancer)، فهاي دوال حقيقية فعلية، مش مجرّد واجهة محفوظة بدون
        // تأثير. نتعامل مع MediaPlayer هون مباشرة بدون runOnUiThread لأنها مش
        // View (نفس نمط releasePlayerQuiet() الموجود أصلًا بالمشروع).
        @JavascriptInterface
        fun seekBy(deltaMs: Int) {
            try {
                val p = mp ?: return
                val dur = p.duration
                // المدة <= 0 يعني بث مباشر عادي (مدة غير معروفة/غير منتهية) — ما
                // في تقديم/ترجيع له أصلًا بدون ميزة "تأخير البث" غير المبنية بعد
                if (dur <= 0) return
                var target = p.currentPosition + deltaMs
                if (target < 0) target = 0
                if (target > dur) target = dur
                p.seekTo(target)
            } catch (ignored: Throwable) { }
        }
        @JavascriptInterface
        fun togglePause(): Boolean {
            return try {
                val p = mp ?: return false
                if (p.isPlaying) { p.pause(); true } else { p.start(); false }
            } catch (ignored: Throwable) { false }
        }
        @JavascriptInterface
        fun getPosDur(): String {
            return try {
                val p = mp ?: return "{}"
                "{\"pos\":${p.currentPosition},\"dur\":${p.duration}}"
            } catch (ignored: Throwable) { "{}" }
        }
    }
}
