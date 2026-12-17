package com.harosh.saver

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {

    lateinit var web: WebView
    lateinit var engine: Engine
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var pendingShare: String? = null
    @Volatile private var pageReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = Engine(this)

        web = WebView(this)
        web.setBackgroundColor(0xFF070B14.toInt())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.allowFileAccess = true
        web.addJavascriptInterface(Bridge(), "AndroidBridge")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                if (u.startsWith("file:///android_asset/")) return false
                if (!request.isForMainFrame) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (_: Throwable) {}
                return true
            }
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        pendingShare = sharedUrl(intent)
        pool.execute { engine.initEngine() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val u = sharedUrl(intent) ?: return
        if (pageReady) deliverShare(u) else pendingShare = u
    }

    private fun sharedUrl(i: Intent?): String? {
        if (i?.action != Intent.ACTION_SEND) return null
        val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return null
        return Regex("https?://\\S+").find(text)?.value
    }

    private fun deliverShare(u: String) {
        runOnUiThread { web.evaluateJavascript("window.__share && window.__share(${JSONObject.quote(u)})", null) }
    }

    fun push(ev: JSONObject) {
        runOnUiThread { web.evaluateJavascript("window.onEngineEvent && window.onEngineEvent($ev)", null) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("(window.__back && window.__back()) ? 1 : 0") { r ->
            if (r != "1") {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    /** JS -> Kotlin. Every call answers through window.__resolve(id, value). */
    inner class Bridge {
        @JavascriptInterface
        fun call(name: String, args: String, cb: String) {
            pool.execute {
                val res: Any? = try {
                    engine.dispatch(name, JSONArray(args))
                } catch (e: Throwable) {
                    engine.log("call $name: $e")
                    JSONObject().put("__error", e.message ?: e.toString())
                }
                val js = when (res) {
                    null -> "null"
                    is String -> JSONObject.quote(res)
                    is JSONObject, is JSONArray -> res.toString()
                    is Boolean, is Number -> res.toString()
                    else -> "null"
                }
                runOnUiThread { web.evaluateJavascript("window.__resolve(${JSONObject.quote(cb)}, $js)", null) }
            }
        }

        @JavascriptInterface
        fun ready() {
            pageReady = true
            pendingShare?.let { deliverShare(it); pendingShare = null }
        }
    }
}
