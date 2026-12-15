package com.example.tvcall

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

interface BridgeCallbacks {
    fun onText(ws: BridgeServer.Ws, j: JSONObject)
    fun onBinary(ws: BridgeServer.Ws, data: ByteArray)
    fun onClosed(ws: BridgeServer.Ws)
}

/**
 * টিভির ভেতরের ছোট সার্ভার। ল্যাপটপের পেজ আর টিভির WebView-পেজ দুটোই এখানে WebSocket-এ যুক্ত হয়।
 * ল্যাপটপ → টিভি বাইনারি: প্রথম বাইট ১ = JPEG ছবি, ২ = অডিও (PCM16, 16kHz, মনো)।
 * টিভি → ল্যাপটপ বাইনারি: সরাসরি PCM16 16kHz মনো।
 */
class BridgeServer(port: Int, private val cb: BridgeCallbacks) : NanoWSD(port) {
    val laptops = CopyOnWriteArrayList<Ws>()
    val tvPages = CopyOnWriteArrayList<Ws>()

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket = Ws(handshake, this)

    override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val html = if (session.uri == "/tv") TV_HTML else INFO_HTML
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
    }

    fun sendText(list: List<Ws>, s: String): Int {
        var ok = 0
        for (w in list) {
            try { w.send(s); ok++ } catch (t: Throwable) { Diag.log("send ব্যর্থ: " + t.javaClass.simpleName + " " + t.message) }
        }
        return ok
    }
    fun sendBin(list: List<Ws>, b: ByteArray) { for (w in list) try { w.send(b) } catch (_: Throwable) { } }

    class Ws(h: NanoHTTPD.IHTTPSession, private val owner: BridgeServer) : NanoWSD.WebSocket(h) {
        @Volatile var role = ""
        override fun onOpen() {}
        override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            owner.laptops.remove(this); owner.tvPages.remove(this); owner.cb.onClosed(this)
        }
        override fun onMessage(message: NanoWSD.WebSocketFrame?) {
            val m = message ?: return
            try {
                if (m.opCode == NanoWSD.WebSocketFrame.OpCode.Text) {
                    val j = JSONObject(m.textPayload)
                    if (j.optString("t") == "hello") {
                        role = j.optString("role")
                        if (role == "laptop") owner.laptops.add(this) else if (role == "tv") owner.tvPages.add(this)
                    }
                    owner.cb.onText(this, j)
                } else if (m.opCode == NanoWSD.WebSocketFrame.OpCode.Binary) {
                    owner.cb.onBinary(this, m.binaryPayload)
                }
            } catch (t: Throwable) { Diag.log("ws বার্তা সমস্যা: " + t.javaClass.simpleName + " " + t.message) }
        }
        override fun onPong(pong: NanoWSD.WebSocketFrame?) {}
        override fun onException(exception: IOException?) {}
    }
}

const val INFO_HTML = """<!DOCTYPE html><html lang="bn"><head><meta charset="utf-8"><title>TV Call</title></head>
<body style="font-family:sans-serif;background:#0b141a;color:#e9edef;text-align:center;padding-top:20vh">
<h1>TV Call চালু আছে</h1><p>ল্যাপটপে tv-call.html খুলে এই টিভির আইপি দিন।</p></body></html>"""

/** টিভির WebView-তে যে পেজ চলে: ল্যাপটপের ছবি দেখায় ও কথা বাজায়। */
const val TV_HTML = """<!DOCTYPE html><html lang="bn"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
html,body{margin:0;height:100%;background:#000;overflow:hidden;font-family:sans-serif;color:#fff}
canvas{position:fixed;left:0;top:0;width:100%;height:100%}
#st{position:fixed;top:5%;left:0;right:0;text-align:center;font-size:34px;text-shadow:0 2px 8px #000}
#hint{position:fixed;bottom:4%;left:0;right:0;text-align:center;font-size:22px;color:#cfd8dc;text-shadow:0 2px 6px #000;transition:opacity 1s}
#mute{display:none;position:fixed;top:4%;right:4%;background:#ea3b3b;padding:10px 22px;border-radius:30px;font-size:24px}
</style></head><body>
<canvas id="v"></canvas>
<div id="st">কল সংযোগ হচ্ছে...</div>
<div id="mute">মাইক বন্ধ</div>
<div id="hint">Back = কল শেষ &nbsp;|&nbsp; OK = মাইক বন্ধ/চালু</div>
<script>
var cv = document.getElementById('v'), g = cv.getContext('2d'), ws = null, ac = null;
var nextT = 0, busy = false, pend = null, got = false, RATE = 16000;
function fit(){ cv.width = window.innerWidth; cv.height = window.innerHeight; }
window.onresize = fit; fit();
function setMuted(m){ document.getElementById('mute').style.display = m ? 'block' : 'none'; }
function st(t){ var e = document.getElementById('st'); e.textContent = t; e.style.display = t ? 'block' : 'none'; }
setTimeout(function(){ document.getElementById('hint').style.opacity = 0; }, 8000);
try { ac = new (window.AudioContext || window.webkitAudioContext)(); } catch (e) {}
function connect(){
  ws = new WebSocket('ws://' + location.host + '/');
  ws.binaryType = 'arraybuffer';
  ws.onopen = function(){
    ws.send(JSON.stringify({t: 'hello', role: 'tv'}));
    ws.send(JSON.stringify({t: 'ready'}));
  };
  ws.onmessage = function(e){
    if (typeof e.data === 'string') return;
    var u = new Uint8Array(e.data);
    if (u.length < 2) return;
    if (u[0] === 1) frame(e.data.slice(1)); else if (u[0] === 2) audio(e.data.slice(1));
  };
  ws.onclose = function(){ st('সংযোগ ছিঁড়েছে...'); got = false; setTimeout(connect, 1000); };
}
function frame(buf){
  if (busy) { pend = buf; return; }
  busy = true;
  createImageBitmap(new Blob([buf], {type: 'image/jpeg'})).then(function(b){
    var s = Math.min(cv.width / b.width, cv.height / b.height), w = b.width * s, h = b.height * s;
    g.fillStyle = '#000'; g.fillRect(0, 0, cv.width, cv.height);
    g.drawImage(b, (cv.width - w) / 2, (cv.height - h) / 2, w, h);
    if (b.close) b.close();
    if (!got) { got = true; st(''); }
  }).catch(function(){}).then(function(){
    busy = false;
    if (pend) { var p = pend; pend = null; frame(p); }
  });
}
function audio(buf){
  if (!ac) return;
  if (ac.state !== 'running') ac.resume();
  var s = new Int16Array(buf), n = s.length, f = new Float32Array(n);
  for (var i = 0; i < n; i++) f[i] = s[i] / 32768;
  var ab = ac.createBuffer(1, n, RATE); ab.copyToChannel(f, 0);
  var src = ac.createBufferSource(); src.buffer = ab; src.connect(ac.destination);
  var now = ac.currentTime;
  if (nextT < now + 0.03 || nextT > now + 0.5) nextT = now + 0.08;
  src.start(nextT); nextT += n / RATE;
}
connect();
</script></body></html>"""
