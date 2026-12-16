package com.example.tvcall

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import fi.iki.elonen.NanoHTTPD

/** ছোট স্থানীয় সার্ভার: কলার পেজটা http://127.0.0.1:8081 ঠিকানায় দেয় (ক্যামেরা-মাইকের জন্য নিরাপদ ঠিকানা দরকার)। */
class PageServer(port: Int, private val html: String) : NanoHTTPD(port) {
    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
}

/**
 * ল্যাপটপ (FydeOS) ও ফোনের জন্য কলার অ্যাপ: ভেতরে কলের পেজ চলে, ক্যামেরা-মাইকের অনুমতি একবার দিলেই হয়।
 */
class CallerActivity : Activity() {
    private lateinit var web: WebView
    private var server: PageServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.CAMERA)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 7)

        try {
            val html = assets.open("caller.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val s = PageServer(8081, html); s.start(0, false); server = s
        } catch (e: Throwable) { Diag.log("পেজ সার্ভার সমস্যা: " + e.message) }

        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) { runOnUiThread { request.grant(request.resources) } }
        }
        setContentView(web)
        web.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        web.loadUrl("http://127.0.0.1:8081/")
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { try { web.reload() } catch (_: Throwable) { } }

    override fun onDestroy() {
        try { server?.stop() } catch (_: Throwable) { }
        try { web.destroy() } catch (_: Throwable) { }
        super.onDestroy()
    }
}
