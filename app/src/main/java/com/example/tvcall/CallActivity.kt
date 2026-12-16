package com.example.tvcall

import android.app.Activity
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient

/** কল ধরার পর টিভির পুরো স্ক্রিনে ল্যাপটপের ছবি। তীর বোতামে নিচের বোতাম বেছে OK, Back = কল শেষ। */
class CallActivity : Activity() {
    companion object { @Volatile var instance: CallActivity? = null }

    private lateinit var web: WebView
    private var closed = false
    private var sel = 0            // ০ = মাইক বন্ধ/চালু, ১ = কল কাটা
    private var barOn = false
    private val ui = Handler(Looper.getMainLooper())
    private val hideBar = Runnable { barOn = false; push() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) { push() }
        }
        setContentView(web)
        web.loadUrl("http://127.0.0.1:${CallService.PORT}/tv?n=" + Uri.encode(CallService.callerName))
    }

    private fun push() {
        try { web.evaluateJavascript("bar(" + barOn + "," + sel + "," + CallService.muted + ")", null) } catch (_: Throwable) { }
    }

    private fun poke() { barOn = true; push(); ui.removeCallbacks(hideBar); ui.postDelayed(hideBar, 5000) }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> { hangup(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (barOn) sel = 0; poke(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (barOn) sel = 1; poke(); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { poke(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!barOn) { poke(); return true }
                if (sel == 0) { CallService.instance?.setMuted(!CallService.muted); poke() } else hangup()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun hangup() {
        if (closed) return
        closed = true
        CallService.instance?.tvHangup()
        finish()
    }

    /** ল্যাপটপ থেকে কল কাটলে সার্ভিস এটা ডাকে */
    fun closeFromService() { runOnUiThread { closed = true; finish() } }

    override fun onStop() { if (!closed) hangup(); super.onStop() }

    override fun onDestroy() {
        ui.removeCallbacks(hideBar)
        if (instance === this) instance = null
        try { web.destroy() } catch (_: Throwable) { }
        super.onDestroy()
    }
}
