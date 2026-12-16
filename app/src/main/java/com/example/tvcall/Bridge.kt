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

/** টিভির WebView-তে যে পেজ চলে: ল্যাপটপের ছবি দেখায়, কথা বাজায়, ল্যাপটপের মতো কলের বোতাম দেখায়। */
const val TV_HTML = """<!DOCTYPE html><html lang="bn"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
html,body{margin:0;height:100%;background:#0b141a;overflow:hidden;font-family:sans-serif;color:#fff}
canvas{position:fixed;left:0;top:0;width:100%;height:100%}
#av{position:fixed;left:0;top:0;right:0;bottom:0;display:flex;flex-direction:column;align-items:center;justify-content:center;background:radial-gradient(120% 80% at 50% 0%,#12262e 0%,#0b141a 70%)}
.avc{width:210px;height:210px;border-radius:50%;background:#2a3942;display:flex;align-items:center;justify-content:center}
.avc svg{width:104px;height:104px;fill:#6b7c85}
#avn{font-size:48px;font-weight:700;margin-top:28px}
#avs{font-size:26px;color:#8696a0;margin-top:10px}
#top{position:fixed;left:0;right:0;top:0;padding:24px 44px 70px;background:linear-gradient(#000b,#0000);text-align:center}
#who{font-size:34px;font-weight:700}
#tm{font-size:24px;color:#dfe5e8;margin-top:4px}
#badges{margin-top:10px}
.bd{display:none;background:#ea3b3b;border-radius:20px;padding:5px 16px;font-size:20px;margin:0 6px}
#rec{position:fixed;top:34px;right:44px;font-size:24px;opacity:.12;transition:opacity .2s}
#rec i{display:inline-block;width:14px;height:14px;border-radius:50%;background:#ea3b3b;margin-right:10px}
#warn{position:fixed;left:50%;bottom:230px;transform:translateX(-50%);background:#f2b01e;color:#111;padding:12px 30px;border-radius:30px;font-size:26px;display:none;white-space:nowrap}
#toast{position:fixed;left:50%;top:22%;transform:translateX(-50%);background:#1f2c34;padding:12px 30px;border-radius:30px;font-size:26px;display:none}
#bar{position:fixed;left:0;right:0;bottom:0;padding:80px 0 34px;background:linear-gradient(#0000,#000d);display:flex;justify-content:center;gap:54px;opacity:0;transition:opacity .25s}
#bar.on{opacity:1}
.bw{display:flex;flex-direction:column;align-items:center;gap:12px;font-size:21px;color:#dfe5e8;min-width:150px;text-align:center}
.btn{width:88px;height:88px;border-radius:50%;background:rgba(255,255,255,.2);display:flex;align-items:center;justify-content:center;box-sizing:border-box}
.btn svg{width:40px;height:40px;fill:#fff}
.btn.off{background:#fff}.btn.off svg{fill:#111}
.btn.end{background:#ea3b3b}
.btn.sel{box-shadow:0 0 0 8px #fff;transform:scale(1.1)}
.sl{display:none}.btn.off .sl{display:block}
</style></head><body>
<canvas id="v"></canvas>
<div id="av"><div class="avc"><svg viewBox="0 0 24 24"><path d="M12 12a4.5 4.5 0 1 0 0-9 4.5 4.5 0 0 0 0 9zm0 2c-3.6 0-8 1.8-8 5v2h16v-2c0-3.2-4.4-5-8-5z"/></svg></div><div id="avn">ল্যাপটপ</div><div id="avs">কল সংযোগ হচ্ছে...</div></div>
<div id="top"><div id="who">ল্যাপটপ</div><div id="tm">00:00</div>
  <div id="badges"><span class="bd" id="bm">ওদিকের মাইক বন্ধ</span><span class="bd" id="bc">ওদিকের ক্যামেরা বন্ধ</span></div></div>
<div id="rec"><i></i>কথা চলছে</div>
<div id="warn">রিমোটের মাইক বন্ধ আছে, OK চাপুন</div>
<div id="toast"></div>
<div id="bar">
  <div class="bw"><div class="btn" id="b0"><svg viewBox="0 0 24 24"><path d="M12 14a3 3 0 0 0 3-3V5a3 3 0 0 0-6 0v6a3 3 0 0 0 3 3zm5-3a5 5 0 0 1-10 0H5a7 7 0 0 0 6 6.92V21h2v-3.08A7 7 0 0 0 19 11h-2z"/><path class="sl" d="M3.3 4.7 4.7 3.3l16 16-1.4 1.4z"/></svg></div><span id="l0">মাইক বন্ধ</span></div>
  <div class="bw"><div class="btn" id="b1"><svg viewBox="0 0 24 24"><path d="M17.65 6.35A7.96 7.96 0 0 0 12 4a8 8 0 1 0 7.73 10h-2.08A6 6 0 1 1 12 6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z"/></svg></div><span>মাইক চালু করুন</span></div>
  <div class="bw"><div class="btn" id="b2"><svg viewBox="0 0 24 24"><path d="M17 10.5V7a1 1 0 0 0-1-1H4a1 1 0 0 0-1 1v10a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-3.5l4 4v-11z"/><path class="sl" d="M3.3 4.7 4.7 3.3l16 16-1.4 1.4z"/></svg></div><span id="l2">ছবি</span></div>
  <div class="bw"><div class="btn end" id="b3"><svg viewBox="0 0 24 24"><path d="M12 9c-1.6 0-3.15.25-4.6.72v3.1c0 .39-.23.74-.56.9-.98.49-1.87 1.12-2.66 1.85-.18.18-.43.28-.7.28-.28 0-.53-.11-.71-.29L.29 13.08a.96.96 0 0 1-.29-.7c0-.28.11-.53.29-.71C3.34 8.78 7.46 7 12 7s8.66 1.78 11.71 4.67c.18.18.29.43.29.71 0 .28-.11.53-.29.71l-2.48 2.48c-.18.18-.43.29-.71.29-.27 0-.52-.11-.7-.28a11.3 11.3 0 0 0-2.67-1.85.99.99 0 0 1-.56-.9v-3.1A15.9 15.9 0 0 0 12 9z"/></svg></div><span>কল কাটুন</span></div>
</div>
<script>
var cv = document.getElementById('v'), g = cv.getContext('2d'), ws = null, ac = null;
var nextT = 0, busy = false, pend = null, got = false, RATE = 16000, t0 = 0, farAt = 0;
var vidOff = false, camOff = false, lastBar = [false, 1, false];
var P = new URLSearchParams(location.search);
var NAME = P.get('n') || 'ল্যাপটপ';
document.getElementById('who').textContent = NAME;
document.getElementById('avn').textContent = NAME;
function fit(){ cv.width = window.innerWidth; cv.height = window.innerHeight; }
window.onresize = fit; fit();
function pad(n){ return (n < 10 ? '0' : '') + n; }
function el(i){ return document.getElementById(i); }
setInterval(function(){
  if (t0) { var s = Math.floor((Date.now() - t0) / 1000); el('tm').textContent = pad(Math.floor(s / 60)) + ':' + pad(s % 60); }
  el('rec').style.opacity = (Date.now() - farAt < 500) ? 1 : 0.12;
}, 200);
function refreshAv(){
  var show = !got || camOff || vidOff;
  el('av').style.display = show ? 'flex' : 'none';
  el('avs').textContent = !got ? 'কল সংযোগ হচ্ছে...' : (vidOff ? 'ছবি বন্ধ করা আছে' : 'ক্যামেরা বন্ধ');
}
function setLaptop(m, c){
  camOff = !!c; refreshAv();
  el('bm').style.display = m ? 'inline-block' : 'none';
  el('bc').style.display = c ? 'inline-block' : 'none';
}
function bar(show, sel, muted){
  lastBar = [show, sel, muted];
  el('bar').className = show ? 'on' : '';
  el('b0').className = 'btn' + (muted ? ' off' : '') + (sel === 0 ? ' sel' : '');
  el('b1').className = 'btn' + (sel === 1 ? ' sel' : '');
  el('b2').className = 'btn' + (vidOff ? ' off' : '') + (sel === 2 ? ' sel' : '');
  el('b3').className = 'btn end' + (sel === 3 ? ' sel' : '');
  el('l0').textContent = muted ? 'মাইক চালু' : 'মাইক বন্ধ';
  el('l2').textContent = vidOff ? 'ছবি চালু' : 'ছবি বন্ধ';
}
function toggleVid(){ vidOff = !vidOff; refreshAv(); bar(lastBar[0], lastBar[1], lastBar[2]); }
function micDead(d){ el('warn').style.display = d ? 'block' : 'none'; }
function toast(t){ var e = el('toast'); e.textContent = t; e.style.display = 'block'; setTimeout(function(){ e.style.display = 'none'; }, 2500); }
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
  ws.onclose = function(){ got = false; refreshAv(); setTimeout(connect, 1000); };
}
function frame(buf){
  if (busy) { pend = buf; return; }
  busy = true;
  createImageBitmap(new Blob([buf], {type: 'image/jpeg'})).then(function(b){
    if (!vidOff) {
      var s = Math.min(cv.width / b.width, cv.height / b.height), w = b.width * s, h = b.height * s;
      g.fillStyle = '#000'; g.fillRect(0, 0, cv.width, cv.height);
      g.drawImage(b, (cv.width - w) / 2, (cv.height - h) / 2, w, h);
    }
    if (b.close) b.close();
    if (!got) { got = true; if (!t0) t0 = Date.now(); refreshAv(); }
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
refreshAv(); connect();
</script></body></html>"""
