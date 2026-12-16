package com.example.tvcall

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

/** সেটআপ ও অবস্থা দেখানোর স্ক্রিন। সাধারণ ব্যবহারে এটা খুলতেই হয় না। */
class MainActivity : Activity() {
    private lateinit var info: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 700) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!packageManager.hasSystemFeature("android.software.leanback")) {
            startActivity(Intent(this, CallerActivity::class.java)); finish(); return
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(60, 30, 60, 30) }
        info = TextView(this).apply { textSize = 16f }
        val startBtn = Button(this).apply { text = "কল-সার্ভিস চালু করুন"; setOnClickListener { startSvc() } }
        val ovBtn = Button(this).apply { text = "ওভারলে অনুমতি খুলুন"; setOnClickListener { openOverlay() } }
        val testBtn = Button(this).apply { text = "রিং টেস্ট (ল্যাপটপ ছাড়া)"; setOnClickListener { CallService.instance?.testRing() } }
        val clrBtn = Button(this).apply { text = "লগ মুছুন"; setOnClickListener { Diag.clear() } }
        val stopBtn = Button(this).apply { text = "সার্ভিস বন্ধ করুন"; setOnClickListener { startService(Intent(this@MainActivity, CallService::class.java).setAction("STOP")) } }
        listOf(info, startBtn, ovBtn, testBtn, clrBtn, stopBtn).forEach { root.addView(it) }
        setContentView(ScrollView(this).apply { addView(root) })
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else startSvc()
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { startSvc() }

    private fun startSvc() { try { startForegroundService(Intent(this, CallService::class.java)) } catch (_: Exception) { } }

    private fun openOverlay() {
        try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
        catch (e: ActivityNotFoundException) { }
    }

    private fun localIp(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) for (a in ni.inetAddresses)
                if (!a.isLoopbackAddress && a is Inet4Address) return a.hostAddress ?: "?"
        } catch (e: Exception) { }
        return "?"
    }

    private fun refresh() {
        if (!::info.isInitialized) return
        val sb = StringBuilder()
        sb.append("TV Call v1.4\nটিভির আইপি (ল্যাপটপের পেজে এটা দিন):\n${localIp()}\n\n")
        sb.append("সার্ভিস: ${if (CallService.running) "চালু" else "বন্ধ"}   |   কল: ${CallService.state}\n")
        sb.append("ওভারলে অনুমতি: ${Settings.canDrawOverlays(this)}\n")
        sb.append("মাইক অনুমতি: ${checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED}\n")
        sb.append("মাইক নতুন করে খোলা: ${CallService.restarts} বার, রিমোটের মাইক মরা: ${CallService.micDead}\n")
        if (CallService.error.isNotEmpty()) sb.append("\nসমস্যা: ${CallService.error}\n")
        val cr = Diag.crash()
        if (cr.isNotEmpty()) sb.append("\n--- সর্বশেষ ক্র্যাশ ---\n$cr\n")
        val ev = Diag.events()
        if (ev.isNotEmpty()) sb.append("\n--- ঘটনার লগ ---\n$ev\n")
        info.text = sb
    }

    override fun onResume() { super.onResume(); ui.post(tick) }
    override fun onPause() { ui.removeCallbacks(tick); super.onPause() }
}
