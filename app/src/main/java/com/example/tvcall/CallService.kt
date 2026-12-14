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
        const val RESTART_MS = 25_000L       // রিমোটের মাইক ~৩০ সেকেন্ডে বন্ধ হয়, তার আগেই নতুন করে খোলা
        const val ZERO_RUN_LIMIT = 75        // টানা ১.৫ সেকেন্ড শূন্য শব্দ = মাইক মরেছে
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
        if (intent?.action == "STOP") { stopAll(); stopSelf(); return START_NOT_STICKY }
        if (!running) {
            startFg(false)
            val srv = BridgeServer(PORT, this)
            try { srv.start(0, false); server = srv; running = true; state = "idle"; error = "" }
            catch (e: Exception) { error = "সার্ভার চালু হয়নি: ${e.message}" }
        }
        return START_STICKY
    }

    private fun startFg(mic: Boolean) {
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
        } catch (e: Exception) {
            error = "ফোরগ্রাউন্ড সার্ভিস: ${e.message}"
            try { startForeground(1, n) } catch (_: Exception) { }
        }
    }

    private fun stopAll() {
        main.post { dismissOverlay() }
        micOn = false; running = false; state = "idle"
        try { server?.stop() } catch (_: Exception) { }
        server = null; instance = null
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }

    // ---------------- ল্যাপটপ ↔ সার্ভিস বার্তা ----------------
    private fun tell(ws: BridgeServer.Ws, v: String) { try { ws.send("{\"t\":\"state\",\"v\":\"$v\"}") } catch (_: Exception) { } }
    private fun tellLaptops(v: String) { server?.let { it.sendText(it.laptops, "{\"t\":\"state\",\"v\":\"$v\"}") } }

    override fun onText(ws: BridgeServer.Ws, j: JSONObject) {
        when (j.optString("t")) {
            "hello" -> if (ws.role == "laptop") tell(ws, if (state == "connected") "connected" else "idle")
            "ring" -> if (ws.role == "laptop") main.post { ring(ws, j.optString("name", "ল্যাপটপ")) }
            "bye" -> if (ws.role == "laptop") main.post { endFromLaptop() }
            "ready" -> if (ws.role == "tv") main.post { tvReady() }
        }
    }

    override fun onBinary(ws: BridgeServer.Ws, data: ByteArray) {
        if (ws.role != "laptop" || state != "connected" || data.size < 3) return
        val srv = server ?: return
        srv.sendBin(srv.tvPages, data)
        if (data[0] == 2.toByte()) {                       // ল্যাপটপের কথা চলছে কিনা: টিভির মাইক তখন চুপ রাখব (ইকো ঠেকাতে)
            var sum = 0.0; var n = 0; var i = 1
            while (i + 1 < data.size) {
                val v = ((data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)).toShort().toInt()
                sum += (v * v).toDouble(); n++; i += 2
            }
            if (n > 0 && sqrt(sum / n) > 350) lastFar = System.currentTimeMillis()
        }
    }

    override fun onClosed(ws: BridgeServer.Ws) {
        val srv = server ?: return
        if (ws.role == "laptop" && srv.laptops.isEmpty() && state != "idle") main.post { endFromLaptop() }
        if (ws.role == "tv" && srv.tvPages.isEmpty() && state == "connected") main.post { tvHangup() }
    }

    // ---------------- কলের ধাপ ----------------
    fun testRing() { main.post { ring(null, "টেস্ট কল") } }

    private fun ring(ws: BridgeServer.Ws?, name: String) {
        if (state != "idle") { ws?.let { tell(it, "busy") }; return }
        if (!Settings.canDrawOverlays(this)) { ws?.let { tell(it, "noOverlay") }; return }
        state = "ringing"
        tellLaptops("ringing")
        wake(); showOverlay(name); startTone()
        main.postDelayed(missedRun, RING_TIMEOUT_MS)
    }

    private fun missed() { if (state == "ringing") { dismissOverlay(); state = "idle"; tellLaptops("missed") } }

    private fun declineCall() { if (state == "ringing") { dismissOverlay(); state = "idle"; tellLaptops("declined") } }

    private fun answerCall() {
        if (state != "ringing") return
        dismissOverlay()
        state = "answering"; muted = false
        startFg(true)
        try {
            startActivity(Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            main.postDelayed(failRun, 10_000)
        } catch (e: Exception) { callFailed("কল-স্ক্রিন খোলা যায়নি: ${e.message}") }
    }

    private fun tvReady() {
        if (state == "answering" || state == "connected") {
            main.removeCallbacks(failRun)
            state = "connected"
            startMic()
            tellLaptops("connected")
        }
    }

    /** টিভিতে Back চাপলে (CallActivity থেকে) */
    fun tvHangup() {
        if (state == "idle") return
        micOn = false; state = "idle"; muted = false
        main.removeCallbacks(failRun)
        tellLaptops("ended")
    }

    private fun endFromLaptop() {
        when (state) {
            "ringing" -> { dismissOverlay(); state = "idle" }
            "answering", "connected" -> { micOn = false; state = "idle"; main.removeCallbacks(failRun); CallActivity.instance?.closeFromService() }
        }
    }

    private fun callFailed(msg: String) {
        error = msg; micOn = false; state = "idle"
        main.removeCallbacks(failRun)
        CallActivity.instance?.closeFromService()
        tellLaptops("failed")
    }

    private fun wake() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            pm.newWakeLock(PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "tvcall:ring").acquire(10_000)
        } catch (_: Exception) { }
    }

    // ---------------- ওভারলে ও রিংটোন ----------------
    private fun startTone() {
        try { tone = ToneGenerator(AudioManager.STREAM_MUSIC, 90); tone?.startTone(ToneGenerator.TONE_SUP_RINGTONE) } catch (_: Exception) { }
    }

    private fun dismissOverlay() {
        main.removeCallbacks(missedRun)
        try { tone?.stopTone(); tone?.release() } catch (_: Exception) { }
        tone = null
        overlay?.let { v -> try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) { } }
        overlay = null
    }

    private fun styledButton(ctx: ContextThemeWrapper, label: String, color: Int): Button {
        val bg = GradientDrawable().apply { setColor(color); cornerRadius = 40f }
        return Button(ctx).apply {
            text = label; textSize = 24f; setTextColor(Color.WHITE); background = bg
            setPadding(60, 24, 60, 24); isAllCaps = false
            setOnFocusChangeListener { v, f -> bg.setStroke(if (f) 8 else 0, Color.WHITE); v.scaleX = if (f) 1.1f else 1f; v.scaleY = if (f) 1.1f else 1f }
        }
    }

    private fun showOverlay(name: String) {
        val ctx = ContextThemeWrapper(this, android.R.style.Theme_Material)
        val box = object : LinearLayout(ctx) {
            override fun dispatchKeyEvent(e: KeyEvent): Boolean {
                if (e.keyCode == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_UP) declineCall(); return true }
                return super.dispatchKeyEvent(e)
            }
        }
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(60, 44, 60, 44)
        box.background = GradientDrawable().apply { setColor(0xF01F2C34.toInt()); cornerRadius = 36f }
        box.addView(TextView(ctx).apply { text = "কল আসছে"; textSize = 22f; setTextColor(0xFFB8C4CB.toInt()) })
        box.addView(TextView(ctx).apply { text = name; textSize = 38f; setTextColor(Color.WHITE); setPadding(0, 6, 0, 26) })
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val answer = styledButton(ctx, "ধরুন", 0xFF1FA855.toInt())
        val decline = styledButton(ctx, "কাটুন", 0xFFEA3B3B.toInt())
        answer.setOnClickListener { answerCall() }
        decline.setOnClickListener { declineCall() }
        row.addView(answer); row.addView(View(ctx), LinearLayout.LayoutParams(40, 1)); row.addView(decline)
        box.addView(row)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = 48; y = 48 }
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(box, lp)
            overlay = box
            box.post { answer.requestFocus() }
        } catch (e: Exception) { error = "ওভারলে: ${e.message}"; state = "idle"; tellLaptops("noOverlay") }
    }

    // ---------------- রিমোটের মাইক → ল্যাপটপ ----------------
    private fun openRecord(src: Int): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return try {
            val r = AudioRecord(src, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 4096) * 2)
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); null } else { r.startRecording(); r }
        } catch (e: Exception) { null }
    }

    private fun startMic() {
        if (micOn) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { callFailed("টিভিতে মাইকের অনুমতি নেই"); return }
        val first = openRecord(6) ?: openRecord(1)
        if (first == null) { callFailed("মাইক খোলা যায়নি"); return }
        micOn = true; restarts = 0
        Thread {
            var rec: AudioRecord = first
            val buf = ShortArray(320); val bytes = ByteArray(640)
            var started = System.currentTimeMillis(); var zeroRun = 0
            while (micOn) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    val nx = openRecord(6)
                    try { rec.stop() } catch (_: Exception) { }
                    rec.release()
                    if (nx == null) break
                    rec = nx; started = System.currentTimeMillis(); zeroRun = 0; restarts++
                    try { Thread.sleep(100) } catch (_: Exception) { }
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
                    if (nx != null) { try { rec.stop() } catch (_: Exception) { }; rec.release(); rec = nx; restarts++ }
                    started = now; zeroRun = 0
                }
            }
            try { rec.stop() } catch (_: Exception) { }
            rec.release(); level = 0
        }.start()
    }
}
