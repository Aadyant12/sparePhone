(function () {
  'use strict';
  var Native = window.DeskhandNative || null;
  var TOKEN = Native ? Native.token() : '';
  var ta = document.getElementById('json');
  var problems = document.getElementById('problems');
  var seq = 0, pending = {};

  window.deskhandCallback = function (cb, result) {
    var p = pending[cb];
    if (p) { delete pending[cb]; p(result); }
  };
  function api(path) {
    return fetch(path, { headers: { Authorization: 'Bearer ' + TOKEN } }).then(function (r) { return r.json(); });
  }
  function toast(msg) {
    var t = document.getElementById('toast');
    t.textContent = msg; t.classList.remove('hidden');
    setTimeout(function () { t.classList.add('hidden'); }, 2500);
  }
  function parse() {
    try { var o = JSON.parse(ta.value); problems.textContent = ''; return o; }
    catch (e) { problems.textContent = 'Not valid JSON: ' + e.message; return null; }
  }

  api('/api/dock/layout').then(function (l) { ta.value = JSON.stringify(l, null, 2); });
  api('/api/dock/state').then(function (s) {
    var lines = Object.keys(s.skills || {}).map(function (id) {
      var sk = s.skills[id];
      return id + '  (' + sk.name + ')  outputs: ' + Object.keys(sk.outputs || {}).join(', ');
    });
    document.getElementById('skills').textContent = lines.join('\n') || 'No skills yet.';
  }).catch(function () {});

  document.getElementById('format').addEventListener('click', function () {
    var o = parse(); if (o) ta.value = JSON.stringify(o, null, 2);
  });
  document.getElementById('reset').addEventListener('click', function () {
    fetch('default-layout.json').then(function (r) { return r.json(); }).then(function (o) {
      ta.value = JSON.stringify(o, null, 2); toast('Default loaded — tap Save to keep it');
    });
  });
  document.getElementById('save').addEventListener('click', function () {
    var o = parse(); if (!o) return;
    if (!Native) { problems.textContent = 'Saving only works in the dock on the phone.'; return; }
    var cb = 'save' + (++seq);
    pending[cb] = function (r) {
      if (r.ok) { problems.textContent = ''; toast('Saved'); }
      else problems.textContent = (r.problems || []).join('\n');
    };
    Native.saveLayout(JSON.stringify(o), cb);
  });
})();
