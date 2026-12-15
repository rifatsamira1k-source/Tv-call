package com.example.tvcall

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView

/** কল ধরার পর টিভির পুরো স্ক্রিনে ল্যাপটপের ছবি। Back = কল শেষ, OK = মাইক বন্ধ/চালু। */
class CallActivity : Activity() {
    companion object { @Volatile var instance: CallActivity? = null }

    private lateinit var web: WebView
    private var closed = false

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
        setContentView(web)
        web.loadUrl("http://127.0.0.1:${CallService.PORT}/tv")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> { hangup(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                CallService.muted = !CallService.muted
                web.evaluateJavascript("setMuted(" + CallService.muted + ")", null)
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
        if (instance === this) instance = null
        try { web.destroy() } catch (_: Exception) { }
        super.onDestroy()
    }
}
