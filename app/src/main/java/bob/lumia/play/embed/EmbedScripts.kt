package bob.lumia.play.embed

/**
 * Scripts injected into embed pages (1.0-alpha5). Both are ours.
 *
 * CONTROL: runs in the top frame and same-origin iframes only (the bridge object `lumiaBridge` exists only in frames
 * whose origin matches the embed's, see EmbedActivity). It finds the page's HTML5 <video>, reports its state and
 * applies play/pause/seek/rate/fullscreen commands from the native overlay. It never reads or sends the video's
 * source URL.
 *
 * PRIVACY: runs in every frame at document start. WebRTC off (optional) and "reduce fingerprinting" (optional):
 * a little per-site noise on 2D canvas readback, generic hardwareConcurrency / deviceMemory, screen size = the
 * viewport. The User-Agent and all request headers are left alone.
 */
object EmbedScripts {
    const val BRIDGE = "lumiaBridge"

    /**
     * Pause every <video>/<audio> reachable from the top frame, recursing into same-origin
     * iframes. Cross-origin iframes (the usual embed player) cannot be scripted from here —
     * EmbedActivity.stopSniff() follows this with about:blank, which tears those frames down.
     */
    const val PAUSE_ALL_MEDIA = """
(function(){
  function p(d){
    try {
      d.querySelectorAll('video,audio').forEach(function(m){ try { m.pause(); } catch (e) {} });
      d.querySelectorAll('iframe').forEach(function(f){
        try { if (f.contentDocument) p(f.contentDocument); } catch (e) {}
      });
    } catch (e) {}
  }
  p(document);
})();
"""

    val CONTROL = """
(function(){
  if (window.__lumiaCtl) return;
  var B = window.$BRIDGE; if (!B) return;
  try { Object.defineProperty(window, '__lumiaCtl', {value: 1}); } catch (e) { window.__lumiaCtl = 1; }
  var isTop = (window === window.top);
  var cur = null, last = '';
  function pick(){
    var vs = document.getElementsByTagName('video'), best = null, bs = -1;
    for (var i = 0; i < vs.length; i++) {
      var v = vs[i], r = v.getBoundingClientRect();
      var s = Math.max(0, r.width) * Math.max(0, r.height);
      if (!v.paused && !v.ended && v.readyState > 2) s += 1e9;
      if (v.currentSrc) s += 1e6;
      if (s > bs) { bs = s; best = v; }
    }
    return best;
  }
  function xo(){
    if (!isTop) return 0;
    var n = 0, fs = document.getElementsByTagName('iframe');
    for (var i = 0; i < fs.length; i++) { try { if (!fs[i].contentDocument) n++; } catch (e) { n++; } }
    return n;
  }
  function send(force){
    cur = pick();
    var m = cur ? {t:'s', v:1, p:(!cur.paused && !cur.ended) ? 1 : 0, c:(+cur.currentTime || 0),
                   d:(isFinite(cur.duration) ? cur.duration : -1), r:(+cur.playbackRate || 1), x:xo(), m:isTop ? 1 : 0}
                : {t:'s', v:0, x:xo(), m:isTop ? 1 : 0};
    var s = JSON.stringify(m);
    if (force || s !== last) { last = s; try { B.postMessage(s); } catch (e) {} }
  }
  B.onmessage = function(ev){
    var c; try { c = JSON.parse(ev.data); } catch (e) { return; }
    var v = cur || pick(); if (!v || !c) return;
    try {
      if (c.k === 'play') { var p = v.play(); if (p && p.catch) p.catch(function(){}); }
      else if (c.k === 'pause') v.pause();
      else if (c.k === 'toggle') { if (v.paused || v.ended) { var q = v.play(); if (q && q.catch) q.catch(function(){}); } else v.pause(); }
      else if (c.k === 'seekBy') {
        var t = v.currentTime + (+c.s || 0);
        if (isFinite(v.duration) && v.duration > 0) t = Math.min(t, v.duration - 0.5);
        v.currentTime = Math.max(0, t);
      }
      else if (c.k === 'rate') { var r = +c.r; if (r >= 0.25 && r <= 4) v.playbackRate = r; }
      else if (c.k === 'fs') {
        var f = v.requestFullscreen || v.webkitRequestFullscreen || v.webkitEnterFullscreen;
        if (f) { var z = f.call(v); if (z && z.catch) z.catch(function(){}); }
      }
    } catch (e) {}
    setTimeout(function(){ send(true); }, 200);
  };
  ['play','pause','ratechange','durationchange','loadedmetadata','seeked','ended','emptied'].forEach(function(e){
    document.addEventListener(e, function(){ send(false); }, true);
  });
  setInterval(function(){ send(false); }, 1000);
  setInterval(function(){ send(true); }, 3000);
  document.addEventListener('DOMContentLoaded', function(){ send(true); });
  send(true);
})();
""".trimIndent()

    /** [seed]: random per app session; [fingerprint] / [webRtc]: the toggles. */
    fun privacy(seed: Int, fingerprint: Boolean, webRtc: Boolean): String = """
(function(){
  if (window.__lumiaPriv) return;
  try { Object.defineProperty(window, '__lumiaPriv', {value: 1}); } catch (e) { window.__lumiaPriv = 1; }
  if ($webRtc) {
    ['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel','RTCRtpSender','RTCRtpReceiver','RTCSessionDescription','RTCIceCandidate'].forEach(function(k){
      try { Object.defineProperty(window, k, {value: undefined, configurable: false, writable: false}); } catch (e) {}
    });
    try { if (navigator.mediaDevices) Object.defineProperty(navigator, 'mediaDevices', {value: undefined}); } catch (e) {}
  }
  if (!$fingerprint) return;
  var SEED = $seed;
  function hash(s){ var x = (SEED ^ 0x811c9dc5) | 0; for (var i = 0; i < s.length; i++) x = Math.imul(x ^ s.charCodeAt(i), 16777619); return x >>> 0; }
  var base = hash(String(location.origin || ''));
  function rnd(n){ var x = (base ^ Math.imul(n | 0, 0x9E3779B1)) >>> 0; x ^= x << 13; x >>>= 0; x ^= x >>> 17; x ^= x << 5; return x >>> 0; }
  function noise(d){
    var n = d.length >> 2; if (!n) return;
    var k = Math.min(64, Math.max(1, n >> 8));
    for (var i = 0; i < k; i++) { var r = rnd(i * 31 + n); var p = (r % n) * 4 + ((r >>> 8) % 3); d[p] = d[p] ^ 1; }
  }
  try {
    var C2 = CanvasRenderingContext2D.prototype, gid = C2.getImageData;
    C2.getImageData = function(){ var img = gid.apply(this, arguments); try { noise(img.data); } catch (e) {} return img; };
    var HC = HTMLCanvasElement.prototype, tdu = HC.toDataURL, tb = HC.toBlob;
    function noisy(cv){
      try {
        var w = cv.width, h = cv.height; if (!w || !h || w * h > 4194304) return null;
        var c = document.createElement('canvas'); c.width = w; c.height = h;
        var x = c.getContext('2d'); x.drawImage(cv, 0, 0);
        var img = gid.call(x, 0, 0, w, h); noise(img.data); x.putImageData(img, 0, 0);
        return c;
      } catch (e) { return null; }
    }
    HC.toDataURL = function(){ var c = noisy(this); return tdu.apply(c || this, arguments); };
    HC.toBlob = function(){ var c = noisy(this); return tb.apply(c || this, arguments); };
  } catch (e) {}
  function getter(o, k, f){ try { Object.defineProperty(o, k, {get: f, configurable: true}); } catch (e) {} }
  getter(Navigator.prototype, 'hardwareConcurrency', function(){ return 4; });
  getter(Navigator.prototype, 'deviceMemory', function(){ return 4; });
  var S = Screen.prototype;
  function vw(){ return window.innerWidth || 0; } function vh(){ return window.innerHeight || 0; }
  getter(S, 'width', vw); getter(S, 'height', vh); getter(S, 'availWidth', vw); getter(S, 'availHeight', vh);
  getter(S, 'availLeft', function(){ return 0; }); getter(S, 'availTop', function(){ return 0; });
  getter(S, 'colorDepth', function(){ return 24; }); getter(S, 'pixelDepth', function(){ return 24; });
})();
""".trimIndent()
}
