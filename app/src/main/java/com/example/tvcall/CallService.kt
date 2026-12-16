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
import android.media.AudioAttributes
import android.media.AudioFocusRequest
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
 * সবসময় চালু থাকা সার্ভিস। ল্যাপটপ থেকে রিং এলে ভিডিও থামিয়ে ওভারলে দেখায়, ধরলে CallActivity খোলে,
 * কল চলাকালীন রিমোটের মাইক থেকে অডিও নিয়ে ল্যাপটপে পাঠায়।
 * state: idle → ringing → answering → connected → idle
 */
class CallService : Service(), BridgeCallbacks {
    companion object {
        const val PORT = 8080
        const val ZERO_RUN_LIMIT = 75
        const val RING_TIMEOUT_MS = 45_000L
        const val DUCK_GAIN = 0.2            // ল্যাপটপের কথা চলার সময় টিভির মাইক এত আস্তে পাঠানো হয়
        const val DUCK_PASS_RMS = 3500.0     // টিভির দিকের কথা এর চেয়ে জোরে হলে পুরো ভলিউমে ঢুকতে দেওয়া হয়
        @Volatile var instance: CallService? = null
        @Volatile var running = false
        @Volatile var state = "idle"
        @Volatile var muted = false
        @Volatile var restarts = 0
        @Volatile var level = 0
        @Volatile var error = ""
        @Volatile var callerName = "ল্যাপটপ"
        @Volatile var micDead = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var server: BridgeServer? = null
    private var overlay: View? = null
    private var tone: ToneGenerator? = null
    private var sel = 0
    private var btnA: Button? = null
    private var btnD: Button? = null
    private var pausedMedia = false
    private var focusReq: AudioFocusRequest? = null
    @Volatile private var micOn = false
    @Volatile private var restartReq = false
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
        main.post { dismissOverlay(); resumeMedia() }
        micOn = false; running = false; state = "idle"
        try { server?.stop() } catch (_: Throwable) { }
        server = null; instance = null
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }

    // ---------------- ল্যাপটপ ↔ সার্ভিস বার্তা ----------------
    private fun tvName(): String {
        val n = try { Settings.Global.getString(contentResolver, "device_name") } catch (_: Throwable) { null }
        return if (n.isNullOrBlank()) Build.MODEL else n
    }
    private fun stateJson(v: String, m: String = ""): String =
        JSONObject().put("t", "state").put("v", v).put("m", m).put("name", tvName()).toString()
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
            if (t != "status" && t != "ping" && t != "ui") Diag.log("বার্তা: $t (${ws.role})")
            when (t) {
                "hello" -> if (ws.role != "tv") tell(ws, if (state == "connected") "connected" else "idle")
                "ring" -> if (ws.role == "laptop") main.post { ring(ws, j.optString("name", "ল্যাপটপ")) }
                "status" -> if (ws.role == "laptop") tell(ws, when (state) { "connected" -> "connected"; "ringing", "answering" -> "ringing"; else -> "idle" })
                "ping" -> try { ws.send("{\"t\":\"pong\"}") } catch (_: Throwable) { }
                "ui" -> if (ws.role == "laptop") server?.let { it.sendText(it.tvPages, j.toString()) }
                "bye" -> if (ws.role == "laptop") main.post { endFromLaptop() }
                "ready" -> if (ws.role == "tv") main.post { tvReady() }
            }
        } catch (e: Throwable) { Diag.log("onText সমস্যা: " + e.javaClass.simpleName + " " + e.message) }
    }

    override fun onBinary(ws: BridgeServer.Ws, data: ByteArray) {
        try {
            if (ws.role != "laptop" || state != "connected" || data.size < 2) return
            val srv = server ?: return
            srv.sendBin(srv.tvPages, data)
            if (data[0] == 2.toByte()) lastFar = System.currentTimeMillis()   // ২ = ল্যাপটপে কথা চলছে, ৩ = চলমান শব্দ (ডাকিং নয়)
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

    /** টিভির রিমোটে OK চাপলে: রিমোটের মাইক নতুন করে চালু */
    fun restartMic() {
        Diag.log("মাইক রিস্টার্ট (হাতে)")
        if (micOn) restartReq = true else if (state == "connected") startMic()
    }

    fun setMuted(b: Boolean) {
        muted = b
        try { server?.let { it.sendText(it.laptops, JSONObject().put("t", "tvmute").put("v", b).toString()) } } catch (_: Throwable) { }
    }

    private fun ring(ws: BridgeServer.Ws?, name: String) {
        try {
            Diag.log("ring শুরু (state=$state)")
            if (state != "idle") { ws?.let { tell(it, "busy") }; return }
            if (!Settings.canDrawOverlays(this)) { Diag.log("ওভারলে অনুমতি নেই"); ws?.let { tell(it, "noOverlay") }; return }
            state = "ringing"; callerName = name
            tellLaptops("ringing")
            wake()
            pauseMedia()
            showOverlay(name)
            startTone()
            main.postDelayed(missedRun, RING_TIMEOUT_MS)
            Diag.log("ring শেষ: ওভারলে দেখানো হয়েছে")
        } catch (e: Throwable) {
            Diag.log("ring সমস্যা: " + e.javaClass.simpleName + " " + e.message)
            error = "ring: " + e.javaClass.simpleName + " " + e.message
            try { dismissOverlay() } catch (_: Throwable) { }
            resumeMedia()
            state = "idle"
            tellLaptops("failed", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
    }

    private fun missed() { if (state == "ringing") { dismissOverlay(); resumeMedia(); state = "idle"; tellLaptops("missed") } }

    private fun declineCall() { if (state == "ringing") { Diag.log("কল কাটা হলো"); dismissOverlay(); resumeMedia(); state = "idle"; tellLaptops("declined") } }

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

    /** টিভিতে কল কাটলে (CallActivity থেকে) */
    fun tvHangup() {
        if (state == "idle") return
        Diag.log("টিভি থেকে কল শেষ")
        micOn = false; state = "idle"; muted = false
        main.removeCallbacks(failRun)
        resumeMedia()
        tellLaptops("ended")
    }

    private fun endFromLaptop() {
        Diag.log("ল্যাপটপ থেকে কল শেষ (state=$state)")
        when (state) {
            "ringing" -> { dismissOverlay(); resumeMedia(); state = "idle" }
            "answering", "connected" -> { micOn = false; state = "idle"; muted = false; main.removeCallbacks(failRun); resumeMedia(); CallActivity.instance?.closeFromService() }
        }
    }

    private fun callFailed(msg: String) {
        Diag.log("কল ব্যর্থ: $msg")
        error = msg; micOn = false; state = "idle"
        main.removeCallbacks(failRun)
        resumeMedia()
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

    // ---------------- ভিডিও থামানো ----------------
    private fun mediaKey(code: Int) {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun pauseMedia() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            pausedMedia = am.isMusicActive
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs).setOnAudioFocusChangeListener { }.build()
            focusReq = req
            am.requestAudioFocus(req)
            if (pausedMedia) mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            Diag.log("মিডিয়া থামানো (চলছিল: $pausedMedia)")
        } catch (e: Throwable) { Diag.log("pauseMedia সমস্যা: " + e.message) }
    }

    private fun resumeMedia() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            focusReq?.let { am.abandonAudioFocusRequest(it) }
            focusReq = null
            if (pausedMedia) { pausedMedia = false; mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY); Diag.log("মিডিয়া আবার চালু") }
        } catch (e: Throwable) { Diag.log("resumeMedia সমস্যা: " + e.message) }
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
        overlay = null; btnA = null; btnD = null
    }

    private fun paint(b: Button, color: Int, on: Boolean) {
        val d = GradientDrawable()
        d.setColor(color); d.cornerRadius = 40f; d.setStroke(if (on) 10 else 0, Color.WHITE)
        b.background = d
        b.scaleX = if (on) 1.1f else 1f; b.scaleY = if (on) 1.1f else 1f
    }

    private fun paintSel() {
        btnA?.let { paint(it, 0xFF168A4B.toInt(), sel == 0) }
        btnD?.let { paint(it, 0xFFEA3B3B.toInt(), sel == 1) }
    }

    private fun makeButton(ctx: ContextThemeWrapper, label: String): Button {
        val b = Button(ctx)
        b.text = label; b.textSize = 26f; b.setTextColor(Color.WHITE); b.setPadding(24, 26, 24, 26); b.isFocusable = false
        b.isSingleLine = true; b.gravity = Gravity.CENTER; b.isAllCaps = false
        return b
    }

    private fun showOverlay(name: String) {
        val ctx = ContextThemeWrapper(applicationContext, android.R.style.Theme_DeviceDefault)
        sel = 0
        val box = object : LinearLayout(ctx) {
            override fun dispatchKeyEvent(e: KeyEvent): Boolean {
                val k = e.keyCode
                if (e.action == KeyEvent.ACTION_DOWN) {
                    when (k) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> { sel = 0; paintSel(); return true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { sel = 1; paintSel(); return true }
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> return true
                    }
                }
                if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (e.action == KeyEvent.ACTION_UP) {
                        if (k == KeyEvent.KEYCODE_BACK) declineCall() else if (sel == 0) answerCall() else declineCall()
                    }
                    return true
                }
                return super.dispatchKeyEvent(e)
            }
        }
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(60, 44, 60, 40)
        val bgd = GradientDrawable(); bgd.setColor(0xFF1F2C34.toInt()); bgd.cornerRadius = 36f; box.background = bgd
        box.isFocusable = true; box.isFocusableInTouchMode = true
        val title = TextView(ctx); title.text = "কল আসছে"; title.textSize = 22f; title.setTextColor(0xFFB8C4CB.toInt())
        val who = TextView(ctx); who.text = name; who.textSize = 38f; who.setTextColor(Color.WHITE); who.setPadding(0, 6, 0, 26)
        val hint = TextView(ctx); hint.text = "◀ ▶ দিয়ে বাছুন, OK চাপুন"; hint.textSize = 18f; hint.setTextColor(0xFF8696A0.toInt()); hint.setPadding(0, 24, 0, 0)
        box.addView(title); box.addView(who)
        val row = LinearLayout(ctx); row.orientation = LinearLayout.HORIZONTAL
        val a = makeButton(ctx, "ধরুন"); val d = makeButton(ctx, "কাটুন")
        a.setOnClickListener { answerCall() }
        d.setOnClickListener { declineCall() }
        btnA = a; btnD = d
        row.addView(a, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(View(ctx), LinearLayout.LayoutParams(40, 1))
        row.addView(d, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(row); box.addView(hint)
        paintSel()
        val w = (resources.displayMetrics.widthPixels * 0.42).toInt()
        val lp = WindowManager.LayoutParams(
            w, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.END; lp.x = 48; lp.y = 48
        (getSystemService(WINDOW_SERVICE) as WindowManager).addView(box, lp)
        overlay = box
        box.post { try { box.requestFocus() } catch (_: Throwable) { } }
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
        micOn = true; restarts = 0; micDead = false; restartReq = false
        Diag.log("মাইক চালু")
        Thread {
            try {
                var rec: AudioRecord = first
                val buf = ShortArray(320); val bytes = ByteArray(640)
                var zeroRun = 0; var autoTried = false
                // আগে পুরোনোটা বন্ধ, একটু থেমে নতুনটা চালু (দুটো একসাথে খোলা থাকলে রিমোটের মাইক বন্ধ হয়ে যেতে পারে)
                fun reopen(): Boolean {
                    try { rec.stop() } catch (_: Throwable) { }
                    rec.release()
                    try { Thread.sleep(400) } catch (_: Throwable) { }
                    val nx = openRecord(6) ?: openRecord(1) ?: return false
                    rec = nx; restarts++; zeroRun = 0
                    return true
                }
                while (micOn) {
                    if (restartReq) { restartReq = false; autoTried = false; if (!reopen()) break; continue }
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) { if (!reopen()) break; continue }
                    var sum = 0.0; var nonZero = false
                    for (i in 0 until n) { val v = buf[i].toInt(); sum += (v * v).toDouble(); if (v != 0) nonZero = true }
                    val rms = sqrt(sum / n)
                    level = minOf(100, (rms / 30).toInt())
                    if (nonZero) { zeroRun = 0; micDead = false; autoTried = false }
                    else {
                        zeroRun++
                        if (zeroRun >= ZERO_RUN_LIMIT) {
                            micDead = true
                            if (!autoTried) { autoTried = true; Diag.log("মাইক মরে গেছে, একবার নিজে চেষ্টা"); if (!reopen()) break; continue }
                        }
                    }
                    val now = System.currentTimeMillis()
                    val far = now - lastFar < 450
                    val gain = if (far && rms < DUCK_PASS_RMS) DUCK_GAIN else 1.0
                    for (i in 0 until n) {
                        val v = (buf[i] * gain).toInt()
                        bytes[2 * i] = (v and 0xFF).toByte(); bytes[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                    val srv = server
                    if (srv != null && !muted && srv.laptops.isNotEmpty()) srv.sendBin(srv.laptops, bytes.copyOf(2 * n))
                }
                try { rec.stop() } catch (_: Throwable) { }
                rec.release()
            } catch (e: Throwable) { Diag.log("মাইক থ্রেড সমস্যা: " + e.javaClass.simpleName + " " + e.message) }
            level = 0; micDead = false
        }.start()
    }
}
