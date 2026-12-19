package glass.sabase.pluginmaker.testrun

/**
 * 試運転のときだけ、プラグインのページの先頭に差し込む JS。
 * - 時計（Date・performance.now・setTimeout・setInterval・requestAnimationFrame）を仮の時計にして、
 *   sabase から `__sabaseHeadless.advance(ms, token)` で好きなだけ進められるようにする
 * - console と例外を sabase に送る
 * - スマホ側のページを読む・押す・入力する（`phone` / `phoneClick` / `phoneFill`）
 * - OS の許可が要る API（マイク・カメラ・位置）と alert などは呼ばれたことだけ記録して断る
 * sabase への送り方は sabera.js と同じ（Android: SaberaNative、iOS: webkit.messageHandlers.sabera）。
 * 送る形: { sabera: 1, kind: "headless", type, ... }
 */
internal const val HEADLESS_SHIM_JS: String = """
(function () {
  'use strict';
  var g = window;
  function post(m) {
    m.sabera = 1; m.kind = 'headless';
    var s = JSON.stringify(m);
    try {
      if (g.SaberaNative && g.SaberaNative.postMessage) g.SaberaNative.postMessage(s);
      else if (g.webkit && g.webkit.messageHandlers && g.webkit.messageHandlers.sabera) g.webkit.messageHandlers.sabera.postMessage(s);
    } catch (e) {}
  }
  function fmt(a) {
    return Array.prototype.map.call(a, function (x) {
      if (x instanceof Error) return x.name + ': ' + x.message;
      if (typeof x === 'object') { try { return JSON.stringify(x); } catch (e) { return String(x); } }
      return String(x);
    }).join(' ').slice(0, 1000);
  }
  ['log', 'info', 'warn', 'error', 'debug'].forEach(function (lv) {
    var orig = console[lv] ? console[lv].bind(console) : function () {};
    console[lv] = function () { post({ type: 'console', level: lv, text: fmt(arguments) }); orig.apply(null, arguments); };
  });
  g.addEventListener('error', function (e) {
    var where = e.filename ? ' (' + String(e.filename).split('/').pop() + ':' + e.lineno + ')' : '';
    post({ type: 'error', text: (e.message || String(e.error)) + where });
  });
  g.addEventListener('unhandledrejection', function (e) {
    var r = e.reason;
    post({ type: 'error', text: 'unhandled rejection: ' + (r && r.message ? r.message : String(r)) });
  });

  // ---- 仮の時計 ----
  var RealDate = Date, realSetTimeout = g.setTimeout.bind(g);
  var now = RealDate.now(), origin = now;
  var timers = [], nextId = 1;
  function FakeDate() {
    if (!(this instanceof FakeDate)) return new RealDate(now).toString();
    var a = Array.prototype.slice.call(arguments);
    if (a.length === 0) return new RealDate(now);
    return new (Function.prototype.bind.apply(RealDate, [null].concat(a)))();
  }
  FakeDate.prototype = RealDate.prototype;
  FakeDate.now = function () { return now; };
  FakeDate.parse = RealDate.parse;
  FakeDate.UTC = RealDate.UTC;
  g.Date = FakeDate;
  try { Object.defineProperty(g.performance, 'now', { value: function () { return now - origin; }, configurable: true }); } catch (e) {}
  function add(fn, ms, args, repeat) {
    var id = nextId++;
    var d = Math.max(0, Number(ms) || 0);
    timers.push({ id: id, at: now + d, fn: fn, args: args, every: repeat ? Math.max(1, d) : 0 });
    return id;
  }
  function clear(id) { timers = timers.filter(function (t) { return t.id !== id; }); }
  g.setTimeout = function (fn, ms) { return add(fn, ms, Array.prototype.slice.call(arguments, 2), false); };
  g.setInterval = function (fn, ms) { return add(fn, ms, Array.prototype.slice.call(arguments, 2), true); };
  g.clearTimeout = clear;
  g.clearInterval = clear;
  g.requestAnimationFrame = function (fn) { return add(function () { fn(now - origin); }, 16, [], false); };
  g.cancelAnimationFrame = clear;

  function tick() { return new Promise(function (r) { realSetTimeout(r, 0); }); }
  async function advance(ms, token) {
    var target = now + Math.max(0, ms);
    var fired = 0;
    for (;;) {
      var due = null;
      for (var i = 0; i < timers.length; i++) {
        var t = timers[i];
        if (t.at <= target && (due === null || t.at < due.at || (t.at === due.at && t.id < due.id))) due = t;
      }
      if (!due) break;
      now = Math.max(now, due.at);
      if (due.every) due.at = now + due.every; else clear(due.id);
      try {
        if (typeof due.fn === 'function') due.fn.apply(null, due.args); else (0, eval)(String(due.fn));
      } catch (e) {
        post({ type: 'error', text: 'error in timer: ' + (e && e.message ? e.message : String(e)) });
      }
      fired++;
      if (fired % 20 === 0) await tick(); else await Promise.resolve();
      if (fired > 5000) { post({ type: 'console', level: 'warn', text: '[sabase] 5000 timers fired in one step; stopped early' }); break; }
    }
    now = target;
    await tick();
    post({ type: 'advanced', token: token, fired: fired });
  }

  // ---- スマホ側のページ ----
  function describePhone() {
    var b = document.body;
    var text = b ? (b.innerText || b.textContent || '') : '';
    text = text.replace(/\n{3,}/g, '\n\n').trim().slice(0, 1500);
    var controls = [];
    if (b) {
      b.querySelectorAll('input, textarea, select, button, a[href], [onclick]').forEach(function (el) {
        if (controls.length >= 30) return;
        var d = el.tagName.toLowerCase();
        if (el.id) d += '#' + el.id;
        if (el.type && el.tagName === 'INPUT') d += '[type=' + el.type + ']';
        var label = (el.value !== undefined && el.tagName !== 'BUTTON' ? 'value=' + JSON.stringify(String(el.value).slice(0, 40)) : JSON.stringify((el.innerText || '').trim().slice(0, 40)));
        controls.push(d + ' ' + label);
      });
    }
    return { text: text, controls: controls };
  }
  function find(sel) {
    try { return document.querySelector(sel); } catch (e) { return null; }
  }
  g.__sabaseHeadless = {
    advance: function (ms, token) { advance(ms, token); },
    phone: function (token) { var p = describePhone(); post({ type: 'phone', token: token, text: p.text, controls: p.controls }); },
    phoneClick: function (sel, token) {
      var el = find(sel);
      if (!el) { post({ type: 'ack', token: token, error: 'no element matches ' + sel }); return; }
      try { el.click(); post({ type: 'ack', token: token }); } catch (e) { post({ type: 'ack', token: token, error: String(e) }); }
    },
    phoneFill: function (sel, value, token) {
      var el = find(sel);
      if (!el) { post({ type: 'ack', token: token, error: 'no element matches ' + sel }); return; }
      el.value = value;
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      post({ type: 'ack', token: token });
    }
  };

  // ---- OS の許可が要るもの・ダイアログ ----
  function denied(kind) {
    post({ type: 'permission', kind: kind });
    var e = new Error('Permission denied in test run (' + kind + ')');
    e.name = 'NotAllowedError';
    return e;
  }
  if (navigator.mediaDevices) {
    navigator.mediaDevices.getUserMedia = function (c) {
      return Promise.reject(denied(c && c.video ? 'camera' : 'microphone'));
    };
  }
  if (navigator.geolocation) {
    navigator.geolocation.getCurrentPosition = function (ok, ng) { var e = denied('location'); if (ng) ng({ code: 1, message: e.message }); };
    navigator.geolocation.watchPosition = function (ok, ng) { var e = denied('location'); if (ng) ng({ code: 1, message: e.message }); return 0; };
  }
  g.alert = function (m) { post({ type: 'console', level: 'warn', text: '[alert] ' + String(m) }); };
  g.confirm = function (m) { post({ type: 'console', level: 'warn', text: '[confirm] ' + String(m) + ' -> true' }); return true; };
  g.prompt = function (m) { post({ type: 'console', level: 'warn', text: '[prompt] ' + String(m) + ' -> ""' }); return ''; };

  document.addEventListener('DOMContentLoaded', function () { post({ type: 'dom' }); });
  g.addEventListener('load', function () { post({ type: 'loaded' }); });
})();
"""

/** HTML の先頭（<head> の直後）に試運転用の JS を差し込む */
internal fun injectShim(html: String): String {
    val tag = "<script>$HEADLESS_SHIM_JS</script>"
    val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
    if (head != null) return html.substring(0, head.range.last + 1) + tag + html.substring(head.range.last + 1)
    val htmlTag = Regex("<html[^>]*>", RegexOption.IGNORE_CASE).find(html)
    if (htmlTag != null) return html.substring(0, htmlTag.range.last + 1) + tag + html.substring(htmlTag.range.last + 1)
    val doctype = Regex("<!doctype[^>]*>", RegexOption.IGNORE_CASE).find(html)
    if (doctype != null) return html.substring(0, doctype.range.last + 1) + tag + html.substring(doctype.range.last + 1)
    return tag + html
}
