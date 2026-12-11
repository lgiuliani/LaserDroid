package com.laserdroid.communication.network

/**
 * Pages served by [LiveStreamServer]. Self-contained (no Internet needed).
 */
object LiveStreamPage {

    /** Access key entry page. */
    fun login(wrongKey: Boolean): String = LOGIN.replace(
        "{{message}}",
        if (wrongKey) "<p class=\"error\">Wrong key.</p>" else ""
    )

    private val LOGIN: String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>LaserDroid live - access key</title>
<style>
  :root { color-scheme: dark; }
  body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
         background: #101214; color: #eceff1; font-family: system-ui, sans-serif; }
  form { background: #16191d; padding: 24px; border-radius: 12px; width: min(90vw, 320px); }
  h1 { margin: 0 0 6px; font-size: 1.3em; }
  p { color: #9aa4ae; margin: 0 0 16px; }
  .error { color: #e53935; font-weight: bold; }
  input { width: 100%; box-sizing: border-box; font-size: 1.6em; letter-spacing: .3em; text-align: center;
          padding: 10px; border-radius: 8px; border: 1px solid #37474f; background: #0b0d0f; color: #fff; }
  button { margin-top: 16px; width: 100%; padding: 12px; font-size: 1.1em; font-weight: bold;
           border: 0; border-radius: 8px; background: #ff7a1a; color: #000; cursor: pointer; }
</style>
</head>
<body>
<form method="get" action="./">
  <h1>LaserDroid live</h1>
  <p>Enter the access key shown on the phone (SERVER tab, Live camera).</p>
  {{message}}
  <input name="key" inputmode="numeric" autocomplete="off" autofocus required>
  <button type="submit">Open</button>
</form>
</body>
</html>
""".trimIndent()

    /** Monitoring page: video, job preview, status, Pause / Stop. */
    val HTML: String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>LaserDroid live</title>
<style>
  :root { color-scheme: dark; }
  html, body { height: 100%; }
  body { margin: 0; display: flex; flex-direction: column; background: #101214; color: #eceff1;
         font-family: system-ui, sans-serif; }
  header { display: flex; flex-wrap: wrap; gap: 8px 16px; align-items: center; padding: 8px 12px; background: #16191d; }
  .chip { padding: 3px 10px; border-radius: 6px; font-weight: bold; color: #000; background: #546e7a; }
  .pos { font-family: monospace; font-size: 1.1em; }
  .grow { flex: 1; }
  a { color: #9aa4ae; font-size: .85em; }
  main { flex: 1; min-height: 0; display: flex; gap: 4px; }
  @media (orientation: portrait) { main { flex-direction: column; } }
  .pane { position: relative; flex: 1; min-width: 0; min-height: 0; overflow: hidden;
          display: flex; align-items: center; justify-content: center; background: #000; }
  #videoPane { flex: 3; }
  #previewPane { flex: 2; background: #0b0d0f; display: none; }
  #idle { display: none; flex: 1; align-items: center; justify-content: center; color: #9aa4ae; }
  #video { transform-origin: center; }
  #preview { position: absolute; inset: 0; width: 100%; height: 100%; }
  footer { padding: 6px 12px; background: #16191d; }
  .bar { height: 10px; background: #22262b; border-radius: 5px; overflow: hidden; }
  .bar > div { height: 100%; width: 0; background: #ff7a1a; transition: width .5s; }
  .row { display: flex; align-items: center; gap: 10px; margin-top: 6px; }
  .muted { color: #9aa4ae; }
  button { min-width: 120px; padding: 12px 18px; font-size: 1.1em; font-weight: bold; border: 0;
           border-radius: 8px; cursor: pointer; color: #000; }
  button:disabled { opacity: .3; cursor: default; }
  #pause { background: #ffb300; }
  #stop { background: #e53935; color: #fff; }
  #offline, #notice { color: #e53935; }
  #sendBtn { display: none; min-width: 0; padding: 6px 12px; font-size: .95em; background: #ff7a1a; }
  #uploadInfo { font-size: .9em; }
  #uploadInfo.ok { color: #43a047; }
  #uploadInfo.err { color: #e53935; }
  #drop { display: none; position: fixed; inset: 0; z-index: 10; align-items: center; justify-content: center;
          background: rgba(16, 18, 20, .85); border: 4px dashed #ff7a1a; font-size: 1.6em; font-weight: bold; }
  #drop.on { display: flex; }
  main { position: relative; }
  #stats { display: none; position: absolute; top: 6px; left: 6px; z-index: 5; padding: 6px 10px;
           background: rgba(16, 18, 20, .82); border-radius: 8px; font: .85em/1.45 monospace;
           white-space: pre; pointer-events: none; }
  #cnc { display: none; position: absolute; top: 6px; right: 6px; z-index: 5; padding: 6px 10px;
         background: rgba(16, 18, 20, .82); border-radius: 8px; font: .85em/1.45 monospace;
         white-space: pre; pointer-events: none; }
  #cnc .due { color: #e53935; font-weight: bold; } #cnc .soon { color: #ffb300; }
  #stats .hot { color: #ffb300; } #stats .alarm { color: #e53935; font-weight: bold; }
</style>
</head>
<body>
<header>
  <span id="state" class="chip">…</span>
  <span id="pos" class="pos">X --- Y ---</span>
  <span id="job" class="muted">No job</span>
  <span id="offline" style="display:none">connection lost</span>
  <span class="grow"></span>
  <span id="uploadInfo"></span>
  <button id="sendBtn" title="Send a G-code file to the phone (or drop it on the page)">SEND G-CODE</button>
  <input id="fileInput" type="file" accept=".nc,.gcode,.gc,.ngc,.g,.tap,.cnc,.txt" multiple style="display:none">
  <a href="logout">forget key</a>
</header>
<main>
  <div id="stats"></div>
  <div id="cnc"></div>
  <div id="videoPane" class="pane"><img id="video" alt="camera"></div>
  <div id="previewPane" class="pane"><canvas id="preview"></canvas></div>
  <div id="idle">Camera off · no job loaded</div>
</main>
<footer>
  <div class="bar"><div id="progress"></div></div>
  <div class="row">
    <button id="pause" disabled>PAUSE</button>
    <button id="stop" disabled>STOP</button>
    <span id="times" class="muted grow"></span>
    <span id="notice"></span>
  </div>
</footer>
<div id="drop">Drop the G-code file to send it to LaserDroid</div>
<script>
  // Key given in the URL: the server stored it in a cookie, hide it.
  var query = location.search;
  if (query) history.replaceState(null, '', location.pathname);
  function url(path) { return path + query; }

  var video = document.getElementById('video');
  var videoPane = document.getElementById('videoPane');
  var rotation = 0;
  function startVideo() { video.src = url('stream') + (query ? '&' : '?') + 't=' + Date.now(); }
  var cameraOn = null;
  video.onerror = function () { if (cameraOn !== false) setTimeout(startVideo, 2000); };
  video.onload = fitVideo;
  startVideo();
  function setCamera(on) {
    if (on === cameraOn) return;
    cameraOn = on;
    videoPane.style.display = on ? 'flex' : 'none';
    if (on) startVideo(); else video.removeAttribute('src');
  }

  function fitVideo() {
    var w = video.naturalWidth, h = video.naturalHeight;
    if (!w || !h) return;
    var turned = rotation === 90 || rotation === 270;
    var pw = videoPane.clientWidth, ph = videoPane.clientHeight;
    var scale = Math.min(pw / (turned ? h : w), ph / (turned ? w : h));
    video.style.width = (w * scale) + 'px';
    video.style.height = (h * scale) + 'px';
    video.style.transform = 'rotate(' + rotation + 'deg)';
  }

  // ---------- Job preview ----------
  var canvas = document.getElementById('preview');
  var previewPane = document.getElementById('previewPane');
  var preview = null, previewId = null, loadingId = null, last = null;
  var COLORS = ['#5a5a5a', '#4682dc', '#ff9628'];
  var DONE = '#50dc78', HEAD = '#ff2020';

  function loadPreview(id) {
    if (loadingId === id) return;
    loadingId = id;
    // Binary preview: every segment, as on the phone.
    fetch(url('preview.bin')).then(function (r) { return r.ok ? r.arrayBuffer() : null; }).then(function (buf) {
      loadingId = null;
      var p = null;
      if (buf && buf.byteLength >= 20) {
        var n = new DataView(buf).getInt32(0, true);
        var b = Array.prototype.slice.call(new Float32Array(buf, 4, 4));
        p = { n: n, b: isNaN(b[0]) ? null : b,
              s: new Float32Array(buf, 20, n * 4),
              l: new Int32Array(buf, 20 + n * 16, n),
              t: new Uint8Array(buf, 20 + n * 20, n) };
      }
      preview = p;
      previewId = p ? id : null;
      draw();
    }).catch(function () { loadingId = null; });
  }

  function bounds(p) {
    if (p.b) return p.b;
    var s = p.s, b = [Infinity, Infinity, -Infinity, -Infinity];
    if (!p.n) return [0, 0, 1, 1];
    for (var i = 0; i < s.length; i += 2) {
      b[0] = Math.min(b[0], s[i]); b[2] = Math.max(b[2], s[i]);
      b[1] = Math.min(b[1], s[i + 1]); b[3] = Math.max(b[3], s[i + 1]);
    }
    return b;
  }

  function draw() {
    var visible = !!(preview && preview.n > 0);
    previewPane.style.display = visible ? 'flex' : 'none';
    document.getElementById('idle').style.display = (visible || cameraOn !== false) ? 'none' : 'flex';
    fitVideo();
    if (!visible) return;
    var ratio = window.devicePixelRatio || 1;
    var cw = previewPane.clientWidth, ch = previewPane.clientHeight;
    canvas.width = Math.round(cw * ratio);
    canvas.height = Math.round(ch * ratio);
    var g = canvas.getContext('2d');
    g.setTransform(ratio, 0, 0, ratio, 0, 0);
    g.clearRect(0, 0, cw, ch);
    var b = bounds(preview);
    var margin = 14;
    var bw = Math.max(b[2] - b[0], 1e-3), bh = Math.max(b[3] - b[1], 1e-3);
    var scale = Math.min((cw - 2 * margin) / bw, (ch - 2 * margin) / bh);
    var ox = (cw - bw * scale) / 2, oy = (ch - bh * scale) / 2;
    function px(x) { return ox + (x - b[0]) * scale; }
    function py(y) { return ch - oy - (y - b[1]) * scale; }
    var line = last && last.line != null ? last.line : -1;
    var s = preview.s, t = preview.t, l = preview.l;
    g.lineWidth = 1;
    // One path per (type, executed) group, built in a single pass: six strokes.
    var paths = [], used = [];
    for (var k = 0; k < 6; k++) { paths.push(new Path2D()); used.push(false); }
    for (var i = 0; i < preview.n; i++) {
      var type = t[i];
      if (type > 2) type = 2;
      var group = type * 2 + (l[i] <= line ? 1 : 0);
      var path = paths[group];
      path.moveTo(px(s[i * 4]), py(s[i * 4 + 1]));
      path.lineTo(px(s[i * 4 + 2]), py(s[i * 4 + 3]));
      used[group] = true;
    }
    for (var k2 = 0; k2 < 6; k2++) {
      if (!used[k2]) continue;
      var tp = k2 >> 1, done = k2 & 1;
      g.strokeStyle = done && tp !== 0 ? DONE : COLORS[tp];
      g.stroke(paths[k2]);
    }
    if (last && last.x != null) {
      var hx = px(last.x), hy = py(last.y);
      g.strokeStyle = HEAD;
      g.lineWidth = 2;
      g.beginPath();
      g.moveTo(hx - 8, hy); g.lineTo(hx + 8, hy);
      g.moveTo(hx, hy - 8); g.lineTo(hx, hy + 8);
      g.stroke();
    }
  }
  window.addEventListener('resize', draw);

  // ---------- Status ----------
  var stateColors = { IDLE: '#43a047', RUN: '#1e88e5', JOG: '#1e88e5', HOLD: '#ffb300', ALARM: '#e53935', ERROR: '#e53935' };
  function time(ms) {
    if (ms == null) return '--:--';
    var s = Math.floor(ms / 1000), h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60);
    s = s % 60;
    return (h > 0 ? h + ':' : '') + (m < 10 ? '0' : '') + m + ':' + (s < 10 ? '0' : '') + s;
  }
  function refresh() {
    fetch(url('status')).then(function (r) {
      if (r.status === 401) { location.href = './'; throw new Error('key'); }
      return r.json();
    }).then(function (s) {
      last = s;
      document.getElementById('offline').style.display = 'none';
      var state = document.getElementById('state');
      state.textContent = s.machine;
      state.style.background = stateColors[s.machine] || '#546e7a';
      document.getElementById('pos').textContent =
        'X ' + s.x.toFixed(3) + '  Y ' + s.y.toFixed(3) + (s.zAxis ? '  Z ' + s.z.toFixed(3) : '');
      document.getElementById('job').textContent = s.jobName ? (s.jobName + ' · ' + s.jobState +
        (s.laserOff ? ' · laser off' : '')) : (s.framing ? 'Framing' : 'No job');
      document.getElementById('progress').style.width = (s.percent || 0) + '%';
      document.getElementById('times').textContent = s.jobName ?
        (s.percent.toFixed(1) + ' %   elapsed ' + time(s.elapsedMs) + '   remaining ' + time(s.remainingMs)) : '';
      document.getElementById('pause').disabled = !s.canPause;
      document.getElementById('stop').disabled = !s.canStop;
      if ((s.rotation || 0) !== rotation) { rotation = s.rotation || 0; fitVideo(); }
      setCamera(s.camera !== false);
      setUpload(!!s.upload);
      setStats(!!s.stats);
      showCnc(s.cnc);
      if (s.previewId == null) { preview = null; previewId = null; }
      else if (s.previewId !== previewId) loadPreview(s.previewId);
      draw();
    }).catch(function () {
      document.getElementById('offline').style.display = 'inline';
    });
  }
  refresh();
  setInterval(refresh, 1000);

  // ---------- Controls (resume / restart stay on the phone) ----------
  function command(action) {
    var notice = document.getElementById('notice');
    notice.textContent = '';
    fetch(url('control') + (query ? '&' : '?') + 'action=' + action, { method: 'POST' })
      .then(function (r) { return r.json(); })
      .then(function (res) { notice.textContent = res.ok ? '' : res.error; refresh(); })
      .catch(function () { notice.textContent = 'Command failed'; });
  }
  // ---------- Machine usage and maintenance (same counters as the phone) ----------
  var cncBox = document.getElementById('cnc');
  function hours(ms) { return (ms / 3600000).toFixed(1) + ' h'; }
  function service(ms, interval) {
    var ratio = ms / interval;
    var cls = ratio >= 1 ? 'due' : (ratio >= 0.8 ? 'soon' : '');
    return '<span class="' + cls + '">' + hours(ms) + ' / ' + hours(interval) + (ratio >= 1 ? '  DUE' : '') + '</span>';
  }
  function showCnc(c) {
    if (!c) { cncBox.style.display = 'none'; return; }
    cncBox.style.display = 'block';
    cncBox.innerHTML =
      'CNC  laser time  ' + hours(c.laserMs) + '\n' +
      '     job time    ' + hours(c.jobMs) + '   jobs ' + c.jobs + '\n' +
      'Lens cleaning    ' + service(c.lensMs, c.lensIntervalMs) + '\n' +
      'Belt tension     ' + service(c.beltsMs, c.beltsIntervalMs);
  }

  // ---------- System statistics (option in SETTINGS on the phone) ----------
  var statsBox = document.getElementById('stats'), statsTimer = null;
  function setStats(on) {
    if (on === (statsTimer !== null)) return;
    statsBox.style.display = on ? 'block' : 'none';
    if (on) { loadStats(); statsTimer = setInterval(loadStats, 2000); }
    else { clearInterval(statsTimer); statsTimer = null; }
  }
  function v(x, unit, digits) { return x == null ? 'n/a' : x.toFixed(digits == null ? 0 : digits) + unit; }
  function temp(t, hot, alarm) {
    if (t == null) return 'n/a';
    var cls = t >= alarm ? 'alarm' : (t >= hot ? 'hot' : '');
    return '<span class="' + cls + '">' + t.toFixed(1) + ' °C</span>';
  }
  function loadStats() {
    fetch(url('stats')).then(function (r) { return r.ok ? r.json() : null; }).then(function (x) {
      if (!x) return;
      var c = x.camera, cam = !c.enabled ? 'off' : (!c.running ? 'idle' :
        (c.size || '?') + ' ' + (c.mode || '') + ' · ' + v(c.fps, ' fps', 1) + ' · ' + c.viewers + ' viewer(s)');
      statsBox.innerHTML =
        'LaserDroid  RAM ' + v(x.appPssMb, ' MB') + '   CPU ' + v(x.appCpu, ' %') + ' (of 1 core)\n' +
        'Phone       RAM ' + v(x.ramAvailMb, '') + ' / ' + v(x.ramTotalMb, ' MB') + ' free' +
          (x.lowMemory ? ' <span class="alarm">LOW</span>' : '') +
          '   CPU ' + v(x.phoneCpu, ' %') + ' (' + x.cores + ' cores)\n' +
        'Temp        battery ' + temp(x.batteryTemp, 40, 45) + '   ' + (x.socFallback ? (x.socSensor || 'sensor') : 'SoC') + ' ' + temp(x.socTemp, 70, 85) + '\n' +
        'Battery     ' + v(x.batteryLevel, ' %') + (x.charging ? ' charging' : '') + '\n' +
        'Camera      ' + cam;
    }).catch(function () { });
  }

  // ---------- G-code upload (option in SETTINGS on the phone) ----------
  var uploadOn = false, sending = false, dragDepth = 0;
  var sendBtn = document.getElementById('sendBtn');
  var fileInput = document.getElementById('fileInput');
  var uploadInfo = document.getElementById('uploadInfo');
  var drop = document.getElementById('drop');
  function setUpload(on) {
    uploadOn = on;
    sendBtn.style.display = on ? 'inline-block' : 'none';
  }
  function info(text, kind) { uploadInfo.textContent = text; uploadInfo.className = kind || ''; }
  function sendFiles(files) {
    if (!uploadOn) { info('Upload disabled on the phone', 'err'); return; }
    if (sending || !files.length) return;
    sending = true;
    sendBtn.disabled = true;
    var list = Array.prototype.slice.call(files), done = 0;
    (function next() {
      if (!list.length) {
        sending = false;
        sendBtn.disabled = false;
        if (done) refresh();
        return;
      }
      var file = list.shift();
      var xhr = new XMLHttpRequest();
      xhr.open('POST', url('upload') + (query ? '&' : '?') + 'name=' + encodeURIComponent(file.name));
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.upload.onprogress = function (e) {
        if (e.lengthComputable) info(file.name + '  ' + Math.round(100 * e.loaded / e.total) + ' %');
      };
      xhr.onload = function () {
        var res = null;
        try { res = JSON.parse(xhr.responseText); } catch (e) { }
        if (xhr.status === 200 && res && res.ok) { done++; info(file.name + ' sent ✓', 'ok'); }
        else info(file.name + ': ' + (res && res.error ? res.error : 'error ' + xhr.status), 'err');
        next();
      };
      xhr.onerror = function () { info(file.name + ': send failed', 'err'); next(); };
      info(file.name + '  0 %');
      xhr.send(file);
    })();
  }
  sendBtn.onclick = function () { fileInput.click(); };
  fileInput.onchange = function () { sendFiles(fileInput.files); fileInput.value = ''; };
  function hasFiles(e) { return e.dataTransfer && Array.prototype.indexOf.call(e.dataTransfer.types, 'Files') >= 0; }
  document.addEventListener('dragenter', function (e) {
    if (!uploadOn || !hasFiles(e)) return;
    e.preventDefault(); dragDepth++; drop.className = 'on';
  });
  document.addEventListener('dragover', function (e) { if (uploadOn && hasFiles(e)) e.preventDefault(); });
  document.addEventListener('dragleave', function () {
    if (dragDepth > 0 && --dragDepth === 0) drop.className = '';
  });
  document.addEventListener('drop', function (e) {
    e.preventDefault(); dragDepth = 0; drop.className = '';
    if (e.dataTransfer && e.dataTransfer.files.length) sendFiles(e.dataTransfer.files);
  });

  document.getElementById('pause').onclick = function () { command('pause'); };
  document.getElementById('stop').onclick = function () {
    if (confirm('Stop the job? Restarting is only possible on the phone.')) command('stop');
  };
</script>
</body>
</html>
""".trimIndent()
}
