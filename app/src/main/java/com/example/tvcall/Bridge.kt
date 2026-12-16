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

/** টিভির WebView-তে যে পেজ চলে: ল্যাপটপের ছবি দেখায়, কথা বাজায়, কলের বোতাম দেখায়। */
const val TV_HTML = """<!DOCTYPE html><html lang="bn"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
html,body{margin:0;height:100%;background:#000;overflow:hidden;font-family:sans-serif;color:#fff}
canvas{position:fixed;left:0;top:0;width:100%;height:100%}
#top{position:fixed;left:0;right:0;top:0;padding:28px 44px 80px;background:linear-gradient(#000c,#0000);display:flex;justify-content:space-between;align-items:flex-start}
#who{font-size:42px;font-weight:700}
#tm{font-size:26px;color:#cfd8dc;margin-top:6px}
#badges{margin-top:12px}
.bd{display:none;background:#ea3b3b;border-radius:20px;padding:6px 16px;font-size:20px;margin-right:10px}
#rec{font-size:26px;opacity:.12;transition:opacity .2s;margin-top:8px}
#rec i{display:inline-block;width:16px;height:16px;border-radius:50%;background:#ea3b3b;margin-right:10px}
#st{position:fixed;top:42%;left:0;right:0;text-align:center;font-size:34px;text-shadow:0 2px 8px #000}
#bar{position:fixed;left:0;right:0;bottom:0;padding:80px 0 40px;background:linear-gradient(#0000,#000d);display:flex;justify-content:center;gap:80px;opacity:0;transition:opacity .25s}
#bar.on{opacity:1}
.bw{display:flex;flex-direction:column;align-items:center;gap:14px;font-size:22px;color:#dfe5e8}
.btn{width:96px;height:96px;border-radius:50%;background:rgba(255,255,255,.2);display:flex;align-items:center;justify-content:center;box-sizing:border-box}
.btn svg{width:44px;height:44px;fill:#fff}
.btn.off{background:#fff}.btn.off svg{fill:#111}
.btn.end{background:#ea3b3b}
.btn.sel{box-shadow:0 0 0 8px #fff;transform:scale(1.1)}
.btn .sl{display:none}.btn.off .sl{display:block}
#hint{position:fixed;bottom:3%;left:0;right:0;text-align:center;font-size:22px;color:#cfd8dc;text-shadow:0 2px 6px #000;transition:opacity 1s}
</style></head><body>
<canvas id="v"></canvas>
<div id="top">
  <div><div id="who">ল্যাপটপ</div><div id="tm">00:00</div>
    <div id="badges"><span class="bd" id="bm">ওদিকের মাইক বন্ধ</span><span class="bd" id="bc">ওদিকের ক্যামেরা বন্ধ</span></div></div>
  <div id="rec"><i></i>কথা চলছে</div>
</div>
<div id="st">কল সংযোগ হচ্ছে...</div>
<div id="bar">
  <div class="bw"><div class="btn" id="b0"><svg viewBox="0 0 24 24"><path d="M12 14a3 3 0 0 0 3-3V5a3 3 0 0 0-6 0v6a3 3 0 0 0 3 3zm5-3a5 5 0 0 1-10 0H5a7 7 0 0 0 6 6.92V21h2v-3.08A7 7 0 0 0 19 11h-2z"/><path class="sl" d="M3.3 4.7 4.7 3.3l16 16-1.4 1.4z"/></svg></div><span id="l0">মাইক বন্ধ করুন</span></div>
  <div class="bw"><div class="btn end sel" id="b1"><svg viewBox="0 0 24 24"><path d="M12 9c-1.6 0-3.15.25-4.6.72v3.1c0 .39-.23.74-.56.9-.98.49-1.87 1.12-2.66 1.85-.18.18-.43.28-.7.28-.28 0-.53-.11-.71-.29L.29 13.08a.96.96 0 0 1-.29-.7c0-.28.11-.53.29-.71C3.34 8.78 7.46 7 12 7s8.66 1.78 11.71 4.67c.18.18.29.43.29.71 0 .28-.11.53-.29.71l-2.48 2.48c-.18.18-.43.29-.71.29-.27 0-.52-.11-.7-.28a11.3 11.3 0 0 0-2.67-1.85.99.99 0 0 1-.56-.9v-3.1A15.9 15.9 0 0 0 12 9z"/></svg></div><span>কল কাটুন</span></div>
</div>
<div id="hint">যেকোনো তীর বোতাম চাপলে নিচের বোতাম আসবে &nbsp;|&nbsp; Back = কল শেষ</div>
<script>
var cv = document.getElementById('v'), g = cv.getContext('2d'), ws = null, ac = null;
var nextT = 0, busy = false, pend = null, got = false, RATE = 16000, t0 = 0, farAt = 0;
var P = new URLSearchParams(location.search);
document.getElementById('who').textContent = P.get('n') || 'ল্যাপটপ';
function fit(){ cv.width = window.innerWidth; cv.height = window.innerHeight; }
window.onresize = fit; fit();
function pad(n){ return (n < 10 ? '0' : '') + n; }
setInterval(function(){
  if (t0) { var s = Math.floor((Date.now() - t0) / 1000); document.getElementById('tm').textContent = pad(Math.floor(s / 60)) + ':' + pad(s % 60); }
  document.getElementById('rec').style.opacity = (Date.now() - farAt < 500) ? 1 : 0.12;
}, 200);
setTimeout(function(){ document.getElementById('hint').style.opacity = 0; }, 9000);
function st(t){ var e = document.getElementById('st'); e.textContent = t; e.style.display = t ? 'block' : 'none'; }
function setLaptop(m, c){
  document.getElementById('bm').style.display = m ? 'inline-block' : 'none';
  document.getElementById('bc').style.display = c ? 'inline-block' : 'none';
}
function bar(show, sel, muted){
  if (!document.getElementById('bar')) return;
  document.getElementById('bar').className = show ? 'on' : '';
  document.getElementById('b0').className = 'btn' + (muted ? ' off' : '') + (sel === 0 ? ' sel' : '');
  document.getElementById('b1').className = 'btn end' + (sel === 1 ? ' sel' : '');
  document.getElementById('l0').textContent = muted ? 'মাইক চালু করুন' : 'মাইক বন্ধ করুন';
}
try { ac = new (window.AudioContext || window.webkitAudioContext)(); } catch (e) {}
function connect(){
  ws = new WebSocket('ws://' + location.host + '/');
  ws.binaryType = 'arraybuffer';
  ws.onopen = function(){
    ws.send(JSON.stringify({t: 'hello', role: 'tv'}));
    ws.send(JSON.stringify({t: 'ready'}));
  };
  ws.onmessage = function(e){
    if (typeof e.data === 'string') {
      try { var j = JSON.parse(e.data); if (j.t === 'ui') setLaptop(j.mic, j.cam); } catch (x) {}
      return;
    }
    var u = new Uint8Array(e.data);
    if (u.length < 2) return;
    if (u[0] === 1) frame(e.data.slice(1));
    else if (u[0] === 2 || u[0] === 3) { if (u[0] === 2) farAt = Date.now(); audio(e.data.slice(1)); }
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
    if (!got) { got = true; st(''); if (!t0) t0 = Date.now(); }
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
