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

/**
 * কল ধরার পর টিভির পুরো স্ক্রিনে ল্যাপটপের ছবি ও কলের বোতাম।
 * তীর বোতামে বোতাম বাছুন, OK চাপুন। বোতাম লুকানো থাকলে OK = রিমোটের মাইক নতুন করে চালু। Back = কল শেষ।
 * বোতাম: ০ মাইক বন্ধ/চালু, ১ মাইক নতুন করে চালু, ২ ছবি বন্ধ/চালু, ৩ কল কাটা
 */
class CallActivity : Activity() {
    companion object { @Volatile var instance: CallActivity? = null }

    private lateinit var web: WebView
    private var closed = false
    private var sel = 1
    private var barOn = false
    private val ui = Handler(Looper.getMainLooper())
    private val hideBar = Runnable { barOn = false; push() }
    private val poll = object : Runnable {
        override fun run() {
            try { web.evaluateJavascript("micDead(" + CallService.micDead + ")", null) } catch (_: Throwable) { }
            ui.postDelayed(this, 700)
        }
    }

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
            override fun onPageFinished(view: WebView?, url: String?) { poke(8000) }
        }
        setContentView(web)
        web.loadUrl("http://127.0.0.1:${CallService.PORT}/tv?n=" + Uri.encode(CallService.callerName))
        ui.postDelayed(poll, 1500)
    }

    private fun push() {
        try { web.evaluateJavascript("bar(" + barOn + "," + sel + "," + CallService.muted + ")", null) } catch (_: Throwable) { }
    }

    private fun poke(ms: Long = 5000) { barOn = true; push(); ui.removeCallbacks(hideBar); ui.postDelayed(hideBar, ms) }

    private fun js(code: String) { try { web.evaluateJavascript(code, null) } catch (_: Throwable) { } }

    private fun restartMic() {
        CallService.instance?.restartMic()
        js("toast('মাইক আবার চালু করা হচ্ছে...')")
    }

    private fun act() {
        when (sel) {
            0 -> CallService.instance?.setMuted(!CallService.muted)
            1 -> restartMic()
            2 -> js("toggleVid()")
            3 -> { hangup(); return }
        }
        poke()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> { hangup(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (barOn) sel = maxOf(0, sel - 1); poke(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (barOn) sel = minOf(3, sel + 1); poke(); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { poke(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!barOn) { sel = 1; restartMic(); poke() } else act()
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
        ui.removeCallbacks(hideBar); ui.removeCallbacks(poll)
        if (instance === this) instance = null
        try { web.destroy() } catch (_: Throwable) { }
        super.onDestroy()
    }
}
