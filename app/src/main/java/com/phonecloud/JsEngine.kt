package com.phonecloud

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Runs JavaScript with Android's built-in WebView engine. The page has no network and no file access,
 * and a task that runs too long is killed by destroying the WebView.
 */
class JsEngine(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var wv: WebView? = null
    private var ready: CountDownLatch? = null

    // main thread only
    private fun ensure() {
        if (wv != null) return
        val latch = CountDownLatch(1)
        val v = WebView(ctx)
        val s = v.settings
        s.javaScriptEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.blockNetworkLoads = true
        s.domStorageEnabled = false
        v.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                latch.countDown()
            }
        }
        v.loadDataWithBaseURL(null, "<html><body></body></html>", "text/html", "utf-8", null)
        wv = v
        ready = latch
    }

    private fun reset() {
        main.post {
            try {
                wv?.destroy()
            } catch (e: Exception) {
            }
            wv = null
            ready = null
        }
    }

    /** Runs the script and returns what evaluateJavascript returns (a JSON string literal). */
    @Synchronized
    fun eval(script: String, timeoutMs: Long, ctl: Ctl): String {
        val out = arrayOfNulls<String>(1)
        val err = arrayOfNulls<String>(1)
        val done = CountDownLatch(1)
        val job = object : Runnable {
            var tries = 0
            override fun run() {
                try {
                    ensure()
                    val r = ready
                    if (r != null && r.count > 0L && tries < 100) {
                        tries++
                        main.postDelayed(this, 50)
                        return
                    }
                    wv!!.evaluateJavascript(script) { res ->
                        out[0] = res ?: "null"
                        done.countDown()
                    }
                } catch (e: Exception) {
                    err[0] = e.message ?: "WebView error"
                    done.countDown()
                }
            }
        }
        main.post(job)
        val end = System.currentTimeMillis() + timeoutMs
        while (!done.await(200, TimeUnit.MILLISECONDS)) {
            if (ctl.cancel) {
                reset()
                throw TaskFail("cancelled")
            }
            if (System.currentTimeMillis() > end) {
                reset()
                throw TaskFail("JavaScript ran longer than the time limit")
            }
        }
        val e = err[0]
        if (e != null) {
            reset()
            throw TaskFail("JavaScript engine problem: $e", fatal = false)
        }
        return out[0] ?: "null"
    }
}
