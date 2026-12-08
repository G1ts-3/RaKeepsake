package id.rakeepsake.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import id.rakeepsake.net.Http
import id.rakeepsake.net.InstagramResolver
import id.rakeepsake.shared.net.KtorHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Activity khusus berbasis WebView full-screen (`adjustResize`) untuk login Instagram dan
 * menangkap cookie `sessionid`, `csrftoken`, serta `ds_user_id` secara aman beserta fallback browser.
 */
class InstagramLoginActivity : ComponentActivity() {

    private val scope = CoroutineScope(Dispatchers.Main)
    private var cookiePollJob: Job? = null
    private var blankWatchJob: Job? = null
    private var webView: WebView? = null
    private var sessionDelivered = false
    private var hasRenderedDom = false
    private var capturedCookie: String? = null

    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var loadingLabel: TextView
    private lateinit var errorCard: LinearLayout
    private lateinit var errorMessageText: TextView
    private lateinit var useSessionBtn: Button

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val resetCookies = intent?.getBooleanExtra(EXTRA_RESET_COOKIES, false) ?: false
        Log.d(TAG, "InstagramLoginActivity.onCreate resetCookies=$resetCookies sdk=${Build.VERSION.SDK_INT}")

        val bgDark = Color.parseColor("#18120F")
        val cardSurface = Color.parseColor("#251C17")
        val sunColor = Color.parseColor("#FFC85A")
        val onSunColor = Color.parseColor("#1B1410")
        val textMain = Color.parseColor("#F6EFE6")
        val textMuted = Color.parseColor("#B5A799")
        val dangerBg = Color.parseColor("#3B1B18")
        val dangerText = Color.parseColor("#FFB4A6")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgDark)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(cardSurface)
            setPadding(dp(14), dp(12), dp(10), dp(12))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleView = TextView(this).apply {
            text = "Login Instagram"
            setTextColor(sunColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
        }
        statusText = TextView(this).apply {
            text = "Menyiapkan halaman login Instagram…"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
        }
        titleCol.addView(titleView)
        titleCol.addView(statusText)

        val resetBtn = Button(this).apply {
            text = "Reset"
            setTextColor(textMain)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                Log.d(TAG, "Reset cookie diklik")
                resetAndLoadLogin()
            }
        }
        val closeBtn = Button(this).apply {
            text = "Tutup"
            setTextColor(textMuted)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        }
        header.addView(titleCol)
        header.addView(resetBtn)
        header.addView(closeBtn)
        root.addView(header)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 10
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4))
        }
        root.addView(progressBar)

        // Banner fallback error / timeout
        errorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(dangerBg)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }
        errorMessageText = TextView(this).apply {
            setTextColor(dangerText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val errBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val reloadBtn = Button(this).apply {
            text = "Muat Ulang"
            setTextColor(sunColor)
            setBackgroundColor(cardSurface)
            setOnClickListener {
                errorCard.visibility = View.GONE
                loadingOverlay.visibility = View.VISIBLE
                webView?.loadUrl(LOGIN_URL)
                scheduleBlankWatchdog()
            }
        }
        val extBtn = Button(this).apply {
            text = "Buka di Browser"
            setTextColor(onSunColor)
            setBackgroundColor(sunColor)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            }
            setOnClickListener { openExternalBrowser() }
        }
        errBtns.addView(reloadBtn)
        errBtns.addView(extBtn)
        errorCard.addView(errorMessageText)
        errorCard.addView(errBtns)
        root.addView(errorCard)

        // Kontainer WebView + overlay loading
        val webHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(webHost)

        loadingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#F5FFFFFF"))
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val spinner = ProgressBar(this)
        loadingLabel = TextView(this).apply {
            text = "Memuat halaman login Instagram…"
            setTextColor(Color.parseColor("#222222"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        loadingOverlay.addView(spinner)
        loadingOverlay.addView(loadingLabel)

        // Footer
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(cardSurface)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val cancelBtn = Button(this).apply {
            text = "Batal"
            setTextColor(textMuted)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        }
        val browserFooterBtn = Button(this).apply {
            text = "Browser"
            setTextColor(sunColor)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { openExternalBrowser() }
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        useSessionBtn = Button(this).apply {
            text = "Gunakan Sesi"
            setTextColor(onSunColor)
            setBackgroundColor(sunColor)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener {
                val captured = capturedCookie ?: collectInstagramCookie()
                if (captured != null) {
                    deliverCapturedSession(captured)
                } else {
                    Toast.makeText(
                        this@InstagramLoginActivity,
                        "Selesaikan login Instagram dahulu hingga beranda akun terbuka.",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        footer.addView(cancelBtn)
        footer.addView(browserFooterBtn)
        footer.addView(spacer)
        footer.addView(useSessionBtn)
        root.addView(footer)

        setContentView(root)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val wv = webView
                    if (wv != null && wv.canGoBack()) {
                        wv.goBack()
                    } else {
                        finish()
                    }
                }
            },
        )

        initWebView(webHost, resetCookies)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView(webHost: FrameLayout, resetCookies: Boolean) {
        try {
            val pkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WebView.getCurrentWebViewPackage() else null
            Log.d(TAG, "System WebView package=${pkg?.packageName} version=${pkg?.versionName}")

            val wv = WebView(this).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundColor(Color.WHITE)
            }
            webView = wv
            webHost.addView(wv)
            webHost.addView(loadingOverlay)

            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)

            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                javaScriptCanOpenWindowsAutomatically = true
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                userAgentString = buildMobileChromeUa(userAgentString)
            }
            Log.d(TAG, "WebView initialized ua=${wv.settings.userAgentString}")

            wv.webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressBar.progress = newProgress.coerceIn(0, 100)
                    progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                    Log.d(TAG, "onProgressChanged progress=$newProgress url=${view?.url?.substringBefore('?')}")
                    if (newProgress >= 65) {
                        probeDomRendered(view)
                    }
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val lvl = consoleMessage?.messageLevel()
                    if (lvl == ConsoleMessage.MessageLevel.ERROR) {
                        Log.w(TAG, "console[ERROR]: ${consoleMessage.message()?.take(180)}")
                    }
                    return false
                }
            }

            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString().orEmpty()
                    Log.d(TAG, "shouldOverrideUrlLoading url=${u.substringBefore('?')}")
                    if (u.startsWith("intent://", true) || u.startsWith("instagram://", true)) return true
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    Log.d(TAG, "onPageStarted url=${url?.substringBefore('?')}")
                    statusText.text = "Memuat halaman login…"
                    errorCard.visibility = View.GONE
                    checkAndCaptureSession(url)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    Log.d(TAG, "doUpdateVisitedHistory url=${url?.substringBefore('?')} reload=$isReload")
                    checkAndCaptureSession(url)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    Log.d(TAG, "onPageFinished url=${url?.substringBefore('?')}")
                    probeDomRendered(view)
                    scope.launch {
                        repeat(6) {
                            if (hasRenderedDom || sessionDelivered) return@launch
                            delay(500L)
                            probeDomRendered(view)
                        }
                        if (!sessionDelivered && loadingOverlay.visibility == View.VISIBLE) {
                            loadingOverlay.visibility = View.GONE
                        }
                    }
                    checkAndCaptureSession(url)
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        val desc = error?.description?.toString().orEmpty()
                        Log.w(TAG, "onReceivedError main code=${error?.errorCode} desc=$desc")
                        showFallbackError("Halaman login gagal dimuat ($desc). Coba Muat Ulang atau login via browser.")
                    }
                }

                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                        val code = errorResponse?.statusCode
                        Log.w(TAG, "onReceivedHttpError main status=$code")
                        showFallbackError("Instagram mengembalikan HTTP $code. Coba Reset cookie atau login via browser.")
                    }
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    Log.e(TAG, "onRenderProcessGone didCrash=${detail?.didCrash()}")
                    showFallbackError("Renderer WebView terhenti. Gunakan tombol Browser di bawah untuk login manual.")
                    return true
                }
            }

            if (resetCookies) {
                statusText.text = "Membersihkan cookie lama…"
                cm.removeAllCookies {
                    cm.flush()
                    Log.d(TAG, "removeAllCookies selesai -> loadUrl($LOGIN_URL)")
                    wv.loadUrl(LOGIN_URL)
                    scheduleBlankWatchdog()
                }
            } else {
                wv.loadUrl(LOGIN_URL)
                scheduleBlankWatchdog()
            }
            startCookiePolling()
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal membuat WebView: ${t.message}", t)
            webHost.addView(loadingOverlay)
            loadingOverlay.visibility = View.GONE
            progressBar.visibility = View.GONE
            showFallbackError("WebView tidak tersedia di perangkat ini (${t.message ?: t::class.simpleName}). Gunakan tombol Browser untuk login lalu tempel sessionid secara manual.")
        }
    }

    private fun buildMobileChromeUa(defaultUa: String?): String {
        val ua = defaultUa.orEmpty().trim()
        if (ua.isBlank() || ua.contains("wv", ignoreCase = true) || ua.contains("Version/4.0", ignoreCase = true)) {
            val cleaned = ua
                .replace("; wv", "", ignoreCase = true)
                .replace("Version/4.0 ", "", ignoreCase = true)
                .replace(Regex("\\s+"), " ")
                .trim()
            return if (cleaned.contains("Chrome/", ignoreCase = true) && cleaned.contains("Mobile", ignoreCase = true)) {
                cleaned
            } else {
                KtorHttp.UA_ANDROID_CHROME
            }
        }
        return ua
    }

    private fun resetAndLoadLogin() {
        val cm = CookieManager.getInstance()
        capturedCookie = null
        hasRenderedDom = false
        errorCard.visibility = View.GONE
        loadingOverlay.visibility = View.VISIBLE
        statusText.text = "Cookie dibersihkan. Memuat ulang…"
        cm.removeAllCookies {
            cm.flush()
            webView?.loadUrl(LOGIN_URL)
            scheduleBlankWatchdog()
        }
    }

    private fun probeDomRendered(view: WebView?) {
        view?.evaluateJavascript(
            "(function(){var b=document.body;return b?((b.innerText||'').trim().length+':'+b.querySelectorAll('input,button').length):'0:0';})()",
        ) { res ->
            val clean = res?.trim('"').orEmpty()
            val textLen = clean.substringBefore(':').toIntOrNull() ?: 0
            val inputs = clean.substringAfter(':', "0").toIntOrNull() ?: 0
            if (textLen > 10 || inputs > 0) {
                hasRenderedDom = true
                loadingOverlay.visibility = View.GONE
                if (capturedCookie == null) {
                    statusText.text = "Silakan masuk ke akun Instagram Anda."
                }
            }
        }
    }

    private fun scheduleBlankWatchdog() {
        blankWatchJob?.cancel()
        blankWatchJob = scope.launch {
            delay(12_000L)
            if (!hasRenderedDom && !sessionDelivered) {
                loadingOverlay.visibility = View.GONE
                showFallbackError("Halaman login membutuhkan waktu terlalu lama atau kosong. Anda dapat menekan Muat Ulang atau Buka di Browser.")
            }
        }
    }

    private fun startCookiePolling() {
        cookiePollJob?.cancel()
        cookiePollJob = scope.launch {
            while (isActive && !sessionDelivered) {
                delay(800L)
                checkAndCaptureSession(webView?.url)
            }
        }
    }

    private fun collectInstagramCookie(): String? {
        val cm = CookieManager.getInstance()
        runCatching { cm.flush() }
        val c1 = cm.getCookie("https://www.instagram.com/").orEmpty()
        val c2 = cm.getCookie("https://instagram.com/").orEmpty()
        val c3 = cm.getCookie("https://m.instagram.com/").orEmpty()
        val merged = Http.mergeCookies(c3, c2, c1)
        val parsed = InstagramResolver.parseSession(merged) ?: return null
        return if (parsed.sessionId.isNotBlank()) parsed.cookieHeader() else null
    }

    private fun checkAndCaptureSession(currentUrl: String?) {
        if (sessionDelivered) return
        val captured = collectInstagramCookie() ?: return
        capturedCookie = captured
        val u = currentUrl.orEmpty().lowercase()
        val outsideAuthFlow = u.isNotBlank() &&
            !u.contains("/accounts/login") &&
            !u.contains("/challenge") &&
            !u.contains("/two_factor") &&
            !u.contains("/accounts/onetap") &&
            !u.contains("/consent")
        if (outsideAuthFlow) {
            statusText.text = "Login berhasil! Memvalidasi sesi…"
            statusText.setTextColor(Color.parseColor("#6FD6C2"))
            deliverCapturedSession(captured)
        } else {
            statusText.text = "Sesi terdeteksi — ketuk Gunakan Sesi jika halaman belum berpindah."
            statusText.setTextColor(Color.parseColor("#6FD6C2"))
        }
    }

    private fun deliverCapturedSession(cookie: String) {
        if (sessionDelivered) return
        sessionDelivered = true
        val parsed = InstagramResolver.parseSession(cookie)
        Log.d(
            TAG,
            "deliverCapturedSession len=${cookie.length} pfx=${parsed?.sessionId?.take(4)} hasCsrf=${parsed?.csrfToken?.isNotBlank() == true}",
        )
        setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie))
        finish()
    }

    private fun showFallbackError(msg: String) {
        loadingOverlay.visibility = View.GONE
        errorMessageText.text = msg
        errorCard.visibility = View.VISIBLE
        statusText.text = "Terjadi kendala memuat halaman"
    }

    private fun openExternalBrowser() {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(LOGIN_URL)))
        }.onFailure {
            Toast.makeText(this, "Tidak ada aplikasi browser yang tersedia.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics,
    ).toInt()

    override fun onDestroy() {
        cookiePollJob?.cancel()
        blankWatchJob?.cancel()
        webView?.destroy()
        webView = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RaIgWebView"
        private const val LOGIN_URL = "https://www.instagram.com/accounts/login/"
        const val EXTRA_RESET_COOKIES = "reset_cookies"
        const val EXTRA_COOKIE = "captured_cookie"

        fun createIntent(context: Context, resetCookies: Boolean): Intent =
            Intent(context, InstagramLoginActivity::class.java)
                .putExtra(EXTRA_RESET_COOKIES, resetCookies)
    }
}
