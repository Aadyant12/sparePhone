/* Deskhand dock. Reads state over HTTP with the read-only dock token; every button press goes
 * through the DeskhandNative bridge by button id, so the saved layout decides what it does. */
(function () {
  'use strict';

  var Native = window.DeskhandNative || null;
  var TOKEN = Native ? Native.token() : (new URLSearchParams(location.search).get('token') || '');
  var layout = { widgets: [], deckPages: [], workDeck: { buttons: [] } };
  var state = null;
  var pending = {};
  var seq = 0;

  // ---- helpers -----------------------------------------------------------------------------
  function $(id) { return document.getElementById(id); }
  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }
  function ago(ms) {
    if (!ms) return 'never';
    var s = Math.max(0, Math.round((Date.now() - ms) / 1000));
    if (s < 60) return s + 's ago';
    if (s < 3600) return Math.round(s / 60) + ' min ago';
    if (s < 86400) return Math.round(s / 3600) + ' h ago';
    return Math.round(s / 86400) + ' d ago';
  }
  function toast(msg) {
    var t = $('toast');
    t.textContent = msg;
    t.classList.remove('hidden');
    clearTimeout(toast._t);
    toast._t = setTimeout(function () { t.classList.add('hidden'); }, 2600);
  }
  function api(path) {
    return fetch(path, { headers: { Authorization: 'Bearer ' + TOKEN } }).then(function (r) {
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.json();
    });
  }

  // Native callbacks: DeskhandNative.press(id, cb) answers via window.deskhandCallback(cb, result).
  window.deskhandCallback = function (cb, result) {
    var p = pending[cb];
    if (p) { delete pending[cb]; p(result); }
  };
  function press(buttonId) {
    return new Promise(function (resolve) {
      if (!Native) { resolve({ ok: false, message: 'Open the dock on the phone to use buttons' }); return; }
      var cb = 'cb' + (++seq);
      pending[cb] = resolve;
      Native.press(buttonId, cb);
      setTimeout(function () { if (pending[cb]) { delete pending[cb]; resolve({ ok: false, message: 'No answer' }); } }, 360000);
    });
  }

  // ---- clock -------------------------------------------------------------------------------
  function tickClock() {
    var d = new Date();
    var t = d.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
    var m = t.match(/^(.*?)\s*([AaPp]\.?\s?[Mm]\.?)$/);
    $('time').innerHTML = m ? esc(m[1]) + '<span class="ampm">' + esc(m[2]) + '</span>' : esc(t);
    $('date').textContent = d.toLocaleDateString([], { weekday: 'long', month: 'short', day: 'numeric' });
  }

  // ---- widgets -----------------------------------------------------------------------------
  function skillOf(id) { return (state && state.skills && state.skills[id]) || null; }

  function valueCard(w) {
    var s = skillOf(w.skill);
    var v = s && s.outputs ? s.outputs[w.output] : null;
    var stale = !s || s.stale;
    var shown = v == null ? '—' : (w.prefix || '') + v + (w.suffix || '');
    var small = String(shown).length > 9 ? ' small' : '';
    return '<div class="card' + (stale ? ' stale' : '') + '">' +
      (stale ? '<span class="stale-tag">stale</span>' : '') +
      '<div class="label">' + esc(w.label || w.output) + '</div>' +
      '<div class="value' + small + '">' + esc(shown) + '</div>' +
      '<div class="meta">' + (s ? 'updated ' + ago(s.updatedAt) : 'no skill ' + esc(w.skill)) + '</div></div>';
  }

  function listCard(w) {
    var rows = (w.items || []).map(function (it) {
      var s = skillOf(it.skill);
      var v = s && s.outputs ? s.outputs[it.output] : null;
      var mark = !s || s.stale ? ' <span class="dot warn"></span>' : '';
      return '<div class="row"><span class="k">' + esc(it.label || it.output) + '</span><span class="v">' + esc(v == null ? '—' : v) + mark + '</span></div>';
    }).join('');
    return '<div class="card wide"><div class="label">' + esc(w.label || 'List') + '</div><div class="rows">' + rows + '</div></div>';
  }

  function healthCard(w) {
    var skills = state ? Object.keys(state.skills) : [];
    var rows = skills.map(function (id) {
      var s = state.skills[id];
      var cls = s.health === 'ok' ? 'ok' : s.health === 'broken' ? 'bad' : s.health === 'login_required' ? 'warn' : '';
      return '<div class="row"><span class="k"><span class="dot ' + cls + '"></span> ' + esc(s.name) + '</span><span class="v">' + esc(s.health) + '</span></div>';
    }).join('') || '<div class="empty">No skills yet. Teach one with POST /teach.</div>';
    var hb = state ? state.heartbeat : 0;
    var night = state && state.nightly ? '<div class="meta">Nightly: ' + esc(state.nightly.summary) + ' (' + ago(state.nightly.at) + ')</div>' : '';
    return '<div class="card wide"><div class="label">' + esc(w.label || 'Skill health') + '</div><div class="rows">' + rows + '</div>' +
      '<div class="meta">Heartbeat ' + ago(hb) + '</div>' + night + '</div>';
  }

  function bar(label, pct) {
    if (pct == null) return '';
    var p = Math.max(0, Math.min(100, pct));
    return '<div class="row"><span class="k">' + label + '</span><span class="v">' + Math.round(p) + '%</span></div>' +
      '<div class="bar' + (p > 85 ? ' hot' : '') + '"><div style="width:' + p + '%"></div></div>';
  }

  function laptopCard(w) {
    var l = state ? state.laptop : null;
    if (!l || !l.connected) return '<div class="card wide"><div class="label">' + esc(w.label || 'Laptop') + '</div><div class="empty">Laptop agent not connected</div></div>';
    return '<div class="card wide"><div class="label">' + esc(w.label || l.host || 'Laptop') + '</div><div class="rows">' +
      bar('CPU', l.cpu) + bar('RAM', l.ram) + bar('GPU', l.gpu) +
      '<div class="row"><span class="k">Active</span><span class="v">' + esc(l.app || '—') + '</span></div></div></div>';
  }

  function buttonCard(w, i) {
    var sub = w.run ? 'runs ' + w.run : (w.deck === 'work' ? 'work laptop' : 'laptop');
    return '<button class="card" data-btn="w:' + i + '"><div class="label">' + esc(sub) + '</div><div class="value">' + esc(w.label || 'Button') + '</div></button>';
  }

  function renderWidgets() {
    var html = (layout.widgets || []).map(function (w, i) {
      switch (w.type) {
        case 'value': return valueCard(w);
        case 'list': return listCard(w);
        case 'health': return healthCard(w);
        case 'laptop': return laptopCard(w);
        case 'button': return buttonCard(w, i);
        default: return '';
      }
    }).join('');
    var el = $('widgets');
    if (el.__html !== html) { el.innerHTML = html; el.__html = html; }
  }

  // ---- decks -------------------------------------------------------------------------------
  function deckPageFor(app) {
    var pages = layout.deckPages || [];
    var a = (app || '').toLowerCase();
    for (var i = 0; i < pages.length; i++) {
      var m = (pages[i].match || '').toLowerCase();
      if (m && m !== '*' && a.indexOf(m) !== -1) return i;
    }
    for (var j = 0; j < pages.length; j++) if (pages[j].match === '*') return j;
    return -1;
  }

  function renderDecks() {
    var l = state ? state.laptop : null;
    var connected = !!(l && l.connected);
    $('laptop-dot').className = 'dot ' + (connected ? 'ok' : '');
    var pi = deckPageFor(l && l.app);
    var page = pi >= 0 ? layout.deckPages[pi] : null;
    $('deck-title').textContent = page ? (page.label || page.match) : 'Laptop';
    $('deck-app').textContent = connected ? (l.app ? '· ' + l.app : '') : '· not connected';
    var dh = page ? (page.buttons || []).map(function (b, j) {
      return '<button data-btn="d:' + pi + ':' + j + '"' + (connected ? '' : ' class="disabled"') + '>' + esc(b.label) + '</button>';
    }).join('') : '<div class="empty">No deck pages in the layout.</div>';
    var deckEl = $('deck-buttons');
    if (deckEl.__html !== dh) { deckEl.innerHTML = dh; deckEl.__html = dh; }
    $('laptop-deck').classList.toggle('hidden', !(layout.deckPages && layout.deckPages.length));

    var hid = state ? state.hid : null;
    var hs = hid ? hid.state : 'unavailable';
    $('work-dot').className = 'dot ' + (hs === 'connected' ? 'ok' : hs === 'registered' ? 'warn' : '');
    $('work-state').textContent = '· ' + hs.replace('_', ' ') + (hid && hid.device ? ' (' + hid.device + ')' : '');
    var wb = (layout.workDeck && layout.workDeck.buttons) || [];
    var wh = wb.map(function (b, j) {
      return '<button data-btn="k:' + j + '"' + (hs === 'connected' ? '' : ' class="disabled"') + '>' + esc(b.label) + '</button>';
    }).join('');
    var workEl = $('work-buttons');
    if (workEl.__html !== wh) { workEl.innerHTML = wh; workEl.__html = wh; }
    $('work-deck').classList.toggle('hidden', wb.length === 0);
  }

  function renderStatus() {
    if (!state) return;
    var parts = [];
    parts.push('<span class="pill"><span class="dot ' + (state.accessibility ? 'ok' : 'bad') + '"></span>skills</span>');
    if (state.queue && state.queue.busy) parts.push('<span class="pill"><span class="dot warn"></span>' + esc(state.queue.current || 'busy') + '</span>');
    $('status').innerHTML = parts.join('');
    var busy = state.queue && state.queue.busy;
    $('busy').classList.toggle('hidden', !busy);
    if (busy) $('busy-label').textContent = state.queue.current || 'Running…';
  }

  function render() { renderStatus(); renderWidgets(); renderDecks(); }

  // ---- input -------------------------------------------------------------------------------
  document.addEventListener('click', function (e) {
    var el = e.target.closest('[data-btn]');
    if (!el) return;
    var id = el.getAttribute('data-btn');
    el.classList.add('running');
    press(id).then(function (r) {
      el.classList.remove('running');
      el.classList.add(r.ok ? 'ok-flash' : 'bad-flash');
      setTimeout(function () { el.classList.remove('ok-flash', 'bad-flash'); }, 900);
      if (!r.ok) toast(r.message || r.status || 'Failed');
      refresh();
    });
  });
  $('settings').addEventListener('click', function () { if (Native) Native.openSettings(); });

  // ---- polling -----------------------------------------------------------------------------
  var failures = 0;
  function refresh() {
    return api('/api/dock/state').then(function (s) {
      state = s; failures = 0; render();
    }).catch(function () {
      if (++failures === 5) toast('Lost contact with the Deskhand service');
    });
  }
  function loadLayout() {
    return api('/api/dock/layout').then(function (l) { layout = l || layout; render(); }).catch(function () {});
  }

  tickClock();
  setInterval(tickClock, 1000);
  loadLayout().then(refresh);
  setInterval(refresh, 500);
  setInterval(loadLayout, 30000);
  document.addEventListener('visibilitychange', function () { if (!document.hidden) { loadLayout(); refresh(); } });
})();
