package com.nearcall.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject

/**
 * Same shell format as the other apps: a native Kotlin host that serves assets/www
 * inside a WebView (https://appassets.androidplatform.net) and talks to it through
 * the `AndroidNative` JavaScript bridge. All Bluetooth/mesh work lives in MeshService.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private var insets = intArrayOf(0, 0, 0, 0)
    private var pageReady = false
    private var pendingOpen: String? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            js("window.onPerms&&onPerms(${Perms.hasNearby(this)})")
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        root = FrameLayout(this)
        root.setBackgroundColor(0xFF0B3B36.toInt())
        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars = false

        // Pass system-bar insets to the page (CSS px) and shrink for the keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val bars = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = ins.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val d = resources.displayMetrics.density
            v.setPadding(0, 0, 0, ime)
            val bottom = if (ime > 0) 0 else bars.bottom
            insets = intArrayOf((bars.top / d).toInt(), (bars.right / d).toInt(), (bottom / d).toInt(), (bars.left / d).toInt())
            pushInsets()
            ins
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != "appassets.androidplatform.net"

            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                pushInsets()
                flushOpen()
            }
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
        }
        web.addJavascriptInterface(Bridge(), "AndroidNative")
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.onBack&&onBack())?1:0") { r ->
                    // not handled by the page: hide the app but keep the mesh running
                    if (r != "1") moveTaskToBack(true)
                }
            }
        })
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val n = i?.getStringExtra("num") ?: return
        pendingOpen = n
        i?.removeExtra("num")
        flushOpen()
    }

    private fun flushOpen() {
        val n = pendingOpen ?: return
        if (!pageReady) return
        pendingOpen = null
        js("window.onOpenPeer&&onOpenPeer(${JSONObject.quote(n)})")
    }

    override fun onResume() {
        super.onResume()
        MeshService.sink = { s -> runOnUiThread { js("window.onMesh&&onMesh($s)") } }
        if (pageReady) js("window.onNativeResume&&onNativeResume()")
        flushOpen()
    }

    override fun onPause() {
        MeshService.sink = null
        super.onPause()
    }

    override fun onDestroy() {
        MeshService.sink = null
        web.destroy()
        super.onDestroy()
    }

    private fun js(code: String) {
        web.evaluateJavascript(code, null)
    }

    private fun pushInsets() {
        if (!::web.isInitialized) return
        js("window.CH_setInsets&&CH_setInsets(${insets[0]},${insets[1]},${insets[2]},${insets[3]})")
    }

    private fun prefs() = MeshService.prefs(this)

    /** Everything the page can call. Only our own bundled pages are ever loaded, so this is not exposed to the web. */
    inner class Bridge {
        @JavascriptInterface fun getInsets(): String = insets.joinToString(",")

        @JavascriptInterface fun hasPerms(): Boolean = Perms.hasNearby(this@MainActivity)
        @JavascriptInterface fun hasMic(): Boolean = Perms.hasMic(this@MainActivity)

        @JavascriptInterface fun requestPerms() {
            runOnUiThread {
                val need = Perms.all().filter { !Perms.has(this@MainActivity, it) }
                if (need.isEmpty()) js("window.onPerms&&onPerms(true)")
                else permLauncher.launch(need.toTypedArray())
            }
        }

        @JavascriptInterface fun start(num: String, name: String): Boolean {
            if (!Perms.hasNearby(this@MainActivity)) return false
            prefs().edit().putString("num", num).putString("name", name).putBoolean("auto", true).apply()
            val s = MeshService.instance
            if (s == null) MeshService.start(this@MainActivity) else s.reload()
            return true
        }

        @JavascriptInterface fun stop() {
            prefs().edit().putBoolean("auto", false).apply()
            MeshService.stop(this@MainActivity)
            js("window.onMesh&&onMesh({k:'status',running:false})")
        }

        @JavascriptInterface fun isRunning(): Boolean = MeshService.instance != null
        @JavascriptInterface fun snapshot() { MeshService.instance?.emitPeers() }
        @JavascriptInterface fun drain(): String = MeshService.drain(this@MainActivity)
        @JavascriptInterface fun callState(): String = MeshService.instance?.callJson() ?: "{\"k\":\"call\",\"state\":\"idle\"}"

        @JavascriptInterface fun send(num: String, mid: String, text: String) { MeshService.instance?.sendText(num, mid, text) }
        @JavascriptInterface fun call(num: String) { MeshService.instance?.startCall(num) }
        @JavascriptInterface fun accept() { MeshService.instance?.acceptCall() }
        @JavascriptInterface fun reject() { MeshService.instance?.rejectCall() }
        @JavascriptInterface fun end() { MeshService.instance?.endCall() }
        @JavascriptInterface fun mute(on: Boolean) { MeshService.instance?.setMute(on) }
        @JavascriptInterface fun speaker(on: Boolean) { MeshService.instance?.setSpeaker(on) }

        @JavascriptInterface fun setRelay(on: Boolean) {
            prefs().edit().putBoolean("relay", on).apply()
            MeshService.instance?.setRelay(on)
        }

        @JavascriptInterface fun batteryOk(): Boolean {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            return pm.isIgnoringBatteryOptimizations(packageName)
        }

        @JavascriptInterface fun batterySettings() {
            runOnUiThread {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
        }
    }
}
