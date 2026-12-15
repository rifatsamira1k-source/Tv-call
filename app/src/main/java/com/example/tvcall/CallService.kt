package com.example.tvcall

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.sqrt

/**
 * সবসময় চালু থাকা সার্ভিস। ল্যাপটপ থেকে রিং এলে ওভারলে দেখায়, ধরলে CallActivity খোলে,
 * কল চলাকালীন রিমোটের মাইক থেকে অডিও নিয়ে ল্যাপটপে পাঠায়।
 * state: idle → ringing → answering → connected → idle
 */
class CallService : Service(), BridgeCallbacks {
    companion object {
        const val PORT = 8080
        const val RESTART_MS = 25_000L
        const val ZERO_RUN_LIMIT = 75
        const val RING_TIMEOUT_MS = 45_000L
        @Volatile var instance: CallService? = null
        @Volatile var running = false
        @Volatile var state = "idle"
        @Volatile var muted = false
        @Volatile var restarts = 0
        @Volatile var level = 0
        @Volatile var error = ""
    }

    private val main = Handler(Looper.getMainLooper())
    private var server: BridgeServer? = null
    private var overlay: View? = null
    private var tone: ToneGenerator? = null
    @Volatile private var micOn = false
    @Volatile private var lastFar = 0L
    private val missedRun = Runnable { missed() }
    private val failRun = Runnable { callFailed("টিভির কল-স্ক্রিন চালু হয়নি") }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------- জীবনচক্র ----------------
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        if (intent?.action == "STOP") { Diag.log("সার্ভিস বন্ধ"); stopAll(); stopSelf(); return START_NOT_STICKY }
        if (!running) {
            startFg(false)
            val srv = BridgeServer(PORT, this)
            try { srv.start(0, false); server = srv; running = true; state = "idle"; error = ""; Diag.log("সার্ভার চালু :$PORT") }
            catch (e: Exception) { error = "সার্ভার চালু হয়নি: ${e.message}"; Diag.log(error) }
        }
        return START_STICKY
    }

    private fun startFg(mic: Boolean) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("call", "TV Call", NotificationManager.IMPORTANCE_LOW))
            val n = Notification.Builder(this, "call").setContentTitle("TV Call")
                .setContentText("কলের জন্য প্রস্তুত").setSmallIcon(android.R.drawable.ic_menu_call).build()
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    if (mic) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    startForeground(1, n, t)
                } else if (Build.VERSION.SDK_INT >= 30 && mic) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                else startForeground(1, n)
            } catch (e: Throwable) {
                Diag.log("startForeground সমস্যা: " + e.javaClass.simpleName + " " + e.message)
                try { startForeground(1, n) } catch (e2: Throwable) { Diag.log("startForeground আবার সমস্যা: " + e2.message) }
            }
        } catch (e: Throwable) { Diag.log("নোটিফিকেশন সমস্যা: " + e.message) }
    }

    private fun stopAll() {
        main.post { dismissOverlay() }
        micOn = false; running = false; state = "idle"
        try { server?.stop() } catch (_: Throwable) { }
        server = null; instance = null
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }

    // ---------------- ল্যাপটপ ↔ সার্ভিস বার্তা ----------------
    private fun stateJson(v: String, m: String = ""): String = JSONObject().put("t", "state").put("v", v).put("m", m).toString()
    private fun tell(ws: BridgeServer.Ws, v: String, m: String = "") { try { ws.send(stateJson(v, m)) } catch (_: Throwable) { } }
    private fun tellLaptops(v: String, m: String = "") {
        try {
            val srv = server
            if (srv == null) { Diag.log("→ ল্যাপটপ: $v (সার্ভার নেই)"); return }
            val ok = srv.sendText(srv.laptops, stateJson(v, m))
            Diag.log("→ ল্যাপটপ: $v (পাঠানো $ok/${srv.laptops.size})")
        } catch (e: Throwable) { Diag.log("tellLaptops সমস্যা: " + e.javaClass.simpleName + " " + e.message) }
    }

    override fun onText(ws: BridgeServer.Ws, j: JSONObject) {
        try {
            val t = j.optString("t")
            if (t != "status") Diag.log("বার্তা: $t (${ws.role})")
            when (t) {
                "hello" -> if (ws.role == "laptop") tell(ws, if (state == "connected") "connected" else "idle")
                "ring" -> if (ws.role == "laptop") main.post { ring(ws, j.optString("name", "ল্যাপটপ")) }
                "status" -> if (ws.role == "laptop") tell(ws, when (state) { "connected" -> "connected"; "ringing", "answering" -> "ringing"; else -> "idle" })
                "bye" -> if (ws.role == "laptop") main.post { endFromLaptop() }
                "ready" -> if (ws.role == "tv") main.post { tvReady() }
            }
        } catch (e: Throwable) { Diag.log("onText সমস্যা: " + e.javaClass.simpleName + " " + e.message) }
    }

    override fun onBinary(ws: BridgeServer.Ws, data: ByteArray) {
        try {
            if (ws.role != "laptop" || state != "connected" || data.size < 3) return
            val srv = server ?: return
            srv.sendBin(srv.tvPages, data)
            if (data[0] == 2.toByte()) {                       // ল্যাপটপের কথা চলছে কিনা: তখন টিভির মাইক চুপ (ইকো ঠেকাতে)
                var sum = 0.0; var n = 0; var i = 1
                while (i + 1 < data.size) {
                    val v = ((data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)).toShort().toInt()
                    sum += (v * v).toDouble(); n++; i += 2
                }
                if (n > 0 && sqrt(sum / n) > 350) lastFar = System.currentTimeMillis()
            }
        } catch (_: Throwable) { }
    }

    override fun onClosed(ws: BridgeServer.Ws) {
        try {
            val srv = server ?: return
            if (ws.role == "laptop" && srv.laptops.isEmpty() && state != "idle") main.post { endFromLaptop() }
            if (ws.role == "tv" && srv.tvPages.isEmpty() && state == "connected") main.post { tvHangup() }
        } catch (_: Throwable) { }
    }

    // ---------------- কলের ধাপ ----------------
    fun testRing() { main.post { ring(null, "টেস্ট কল") } }

    private fun ring(ws: BridgeServer.Ws?, name: String) {
        try {
            Diag.log("ring শুরু (state=$state)")
            if (state != "idle") { ws?.let { tell(it, "busy") }; return }
            if (!Settings.canDrawOverlays(this)) { Diag.log("ওভারলে অনুমতি নেই"); ws?.let { tell(it, "noOverlay") }; return }
            state = "ringing"
            tellLaptops("ringing")
            wake()
            showOverlay(name)
            startTone()
            main.postDelayed(missedRun, RING_TIMEOUT_MS)
            Diag.log("ring শেষ: ওভারলে দেখানো হয়েছে")
        } catch (e: Throwable) {
            Diag.log("ring সমস্যা: " + e.javaClass.simpleName + " " + e.message)
            error = "ring: " + e.javaClass.simpleName + " " + e.message
            try { dismissOverlay() } catch (_: Throwable) { }
            state = "idle"
            tellLaptops("failed", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
    }

    private fun missed() { if (state == "ringing") { dismissOverlay(); state = "idle"; tellLaptops("missed") } }

    private fun declineCall() { if (state == "ringing") { Diag.log("কল কাটা হলো"); dismissOverlay(); state = "idle"; tellLaptops("declined") } }

    private fun answerCall() {
        if (state != "ringing") return
        try {
            Diag.log("কল ধরা হলো")
            dismissOverlay()
            state = "answering"; muted = false
            startFg(true)
            startActivity(Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            Diag.log("কল-স্ক্রিন খোলার অনুরোধ গেছে")
            main.postDelayed(failRun, 10_000)
        } catch (e: Throwable) { callFailed("কল-স্ক্রিন খোলা যায়নি: " + e.javaClass.simpleName + " " + e.message) }
    }

    private fun tvReady() {
        try {
            if (state == "answering" || state == "connected") {
                Diag.log("টিভির স্ক্রিন প্রস্তুত, মাইক চালু হচ্ছে")
                main.removeCallbacks(failRun)
                state = "connected"
                startMic()
                if (state == "connected") tellLaptops("connected")
            }
        } catch (e: Throwable) { callFailed("tvReady: " + e.javaClass.simpleName + " " + e.message) }
    }

    /** টিভিতে Back চাপলে (CallActivity থেকে) */
    fun tvHangup() {
        if (state == "idle") return
        Diag.log("টিভি থেকে কল শেষ")
        micOn = false; state = "idle"; muted = false
        main.removeCallbacks(failRun)
        tellLaptops("ended")
    }

    private fun endFromLaptop() {
        Diag.log("ল্যাপটপ থেকে কল শেষ (state=$state)")
        when (state) {
            "ringing" -> { dismissOverlay(); state = "idle" }
            "answering", "connected" -> { micOn = false; state = "idle"; main.removeCallbacks(failRun); CallActivity.instance?.closeFromService() }
        }
    }

    private fun callFailed(msg: String) {
        Diag.log("কল ব্যর্থ: $msg")
        error = msg; micOn = false; state = "idle"
        main.removeCallbacks(failRun)
        try { CallActivity.instance?.closeFromService() } catch (_: Throwable) { }
        tellLaptops("failed", msg)
    }

    private fun wake() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            pm.newWakeLock(PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "tvcall:ring").acquire(10_000)
        } catch (e: Throwable) { Diag.log("wake সমস্যা: " + e.message) }
    }

    // ---------------- ওভারলে ও রিংটোন ----------------
    private fun startTone() {
        try { tone = ToneGenerator(AudioManager.STREAM_MUSIC, 90); tone?.startTone(ToneGenerator.TONE_SUP_RINGTONE) }
        catch (e: Throwable) { Diag.log("রিংটোন সমস্যা: " + e.message) }
    }

    private fun dismissOverlay() {
        main.removeCallbacks(missedRun)
        try { tone?.stopTone(); tone?.release() } catch (_: Throwable) { }
        tone = null
        overlay?.let { v -> try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Throwable) { } }
        overlay = null
    }

    private fun styledButton(ctx: ContextThemeWrapper, label: String, color: Int): Button {
        return Button(ctx).apply {
            text = label; textSize = 24f; setTextColor(Color.WHITE); setBackgroundColor(color)
            setPadding(60, 24, 60, 24)
            setOnFocusChangeListener { v, f ->
                (v as Button).setBackgroundColor(if (f) Color.WHITE else color)
                v.setTextColor(if (f) Color.BLACK else Color.WHITE)
            }
        }
    }

    private fun showOverlay(name: String) {
        val ctx = ContextThemeWrapper(applicationContext, android.R.style.Theme_DeviceDefault)
        val box = object : LinearLayout(ctx) {
            override fun dispatchKeyEvent(e: KeyEvent): Boolean {
                if (e.keyCode == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_UP) declineCall(); return true }
                return super.dispatchKeyEvent(e)
            }
        }
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(60, 44, 60, 44)
        box.setBackgroundColor(0xF01F2C34.toInt())
        val title = TextView(ctx); title.text = "কল আসছে"; title.textSize = 22f; title.setTextColor(0xFFB8C4CB.toInt())
        val who = TextView(ctx); who.text = name; who.textSize = 38f; who.setTextColor(Color.WHITE); who.setPadding(0, 6, 0, 26)
        box.addView(title); box.addView(who)
        val row = LinearLayout(ctx); row.orientation = LinearLayout.HORIZONTAL
        val answer = styledButton(ctx, "ধরুন", 0xFF1FA855.toInt())
        val decline = styledButton(ctx, "কাটুন", 0xFFEA3B3B.toInt())
        answer.setOnClickListener { answerCall() }
        decline.setOnClickListener { declineCall() }
        row.addView(answer)
        row.addView(View(ctx), LinearLayout.LayoutParams(40, 1))
        row.addView(decline)
        box.addView(row)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.END; lp.x = 48; lp.y = 48
        (getSystemService(WINDOW_SERVICE) as WindowManager).addView(box, lp)
        overlay = box
        box.post { try { answer.requestFocus() } catch (_: Throwable) { } }
        Diag.log("ওভারলে addView ঠিক আছে")
    }

    // ---------------- রিমোটের মাইক → ল্যাপটপ ----------------
    private fun openRecord(src: Int): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return try {
            val r = AudioRecord(src, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 4096) * 2)
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); null } else { r.startRecording(); r }
        } catch (e: Throwable) { null }
    }

    private fun startMic() {
        if (micOn) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { callFailed("টিভিতে মাইকের অনুমতি নেই"); return }
        val first = openRecord(6) ?: openRecord(1)
        if (first == null) { callFailed("মাইক খোলা যায়নি"); return }
        micOn = true; restarts = 0
        Diag.log("মাইক চালু")
        Thread {
            try {
                var rec: AudioRecord = first
                val buf = ShortArray(320); val bytes = ByteArray(640)
                var started = System.currentTimeMillis(); var zeroRun = 0
                while (micOn) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) {
                        val nx = openRecord(6)
                        try { rec.stop() } catch (_: Throwable) { }
                        rec.release()
                        if (nx == null) break
                        rec = nx; started = System.currentTimeMillis(); zeroRun = 0; restarts++
                        try { Thread.sleep(100) } catch (_: Throwable) { }
                        continue
                    }
                    var sum = 0.0; var nonZero = false
                    for (i in 0 until n) {
                        val v = buf[i].toInt(); sum += (v * v).toDouble(); if (v != 0) nonZero = true
                        bytes[2 * i] = (v and 0xFF).toByte(); bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                    zeroRun = if (nonZero) 0 else zeroRun + 1
                    level = minOf(100, (sqrt(sum / n) / 30).toInt())
                    val now = System.currentTimeMillis()
                    val farTalking = now - lastFar < 500
                    val srv = server
                    if (srv != null && !muted && !farTalking && srv.laptops.isNotEmpty()) srv.sendBin(srv.laptops, bytes.copyOf(2 * n))
                    if (now - started > RESTART_MS || (zeroRun >= ZERO_RUN_LIMIT && now - started > 3000)) {
                        val nx = openRecord(6)
                        if (nx != null) { try { rec.stop() } catch (_: Throwable) { }; rec.release(); rec = nx; restarts++ }
                        started = now; zeroRun = 0
                    }
                }
                try { rec.stop() } catch (_: Throwable) { }
                rec.release()
            } catch (e: Throwable) { Diag.log("মাইক থ্রেড সমস্যা: " + e.javaClass.simpleName + " " + e.message) }
            level = 0
        }.start()
    }
}
