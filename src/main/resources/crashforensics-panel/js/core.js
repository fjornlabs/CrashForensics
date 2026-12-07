var $ = function (id) { return document.getElementById(id); };
var token = '';
var timer = null;
var actionsEnabled = false;
var canAct = false, canHelp = false, isAdmin = false;   // canHelp: helpers too (notes, logs, asking for logs); canAct: staff
// what the open page is called: a player's bug report is not an incident
var curNoun = 'incident';
var canTeleport = false;
var TABS = ['overview', 'alerts', 'events', 'bugs', 'mods', 'rules', 'fixes', 'reports', 'settings'];
var currentTab = 'overview';
var openId = '';

function store(k, v) { try { if (v === null) sessionStorage.removeItem(k); else sessionStorage.setItem(k, v); } catch (e) {} }
function load(k) { try { return sessionStorage.getItem(k) || ''; } catch (e) { return ''; } }
function keep(k, v) { try { localStorage.setItem(k, v); } catch (e) {} }
function recall(k) { try { return localStorage.getItem(k) || ''; } catch (e) { return ''; } }

function el(tag, text, cls) {
  var e = document.createElement(tag);
  if (text !== undefined && text !== null) e.textContent = String(text);
  if (cls) e.className = cls;
  return e;
}
// Folded sections remember whether they were opened, so the 10 s refresh (which redraws the lists) does not close them.
var openFolds = {};
function fold(key, cls, openByDefault) {
  var d = el('details', null, cls);
  d.open = Object.prototype.hasOwnProperty.call(openFolds, key) ? openFolds[key] : !!openByDefault;
  d.addEventListener('toggle', function () { openFolds[key] = d.open; });
  return d;
}
function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); }

function api(path, opts) {
  opts = opts || {};
  var headers = {};
  if (token) headers['X-Panel-Token'] = token;   // without one, the remembered login (cookie) is used
  if (opts.body) headers['Content-Type'] = 'application/json';
  return fetch(path, { method: opts.method || 'GET', headers: headers, body: opts.body, cache: 'no-store', credentials: 'same-origin' }).then(function (r) {
    if (r.status === 401) { signOut(opts.quiet ? '' : 'Wrong or missing token.'); throw new Error('auth'); }
    if (r.status === 429) { throw new Error('Too many wrong tokens. Wait a minute.'); }
    return r.json().catch(function () { return {}; }).then(function (j) {
      if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
      return j;
    });
  });
}

// Short notice under the header; it clears itself (errors stay a little longer so they can be read).
var toastTimer = null;
function toast(msg, bad) {
  var t = $('toast');
  t.textContent = msg;
  t.className = bad ? 'toast err' : 'toast';
  if (toastTimer) clearTimeout(toastTimer);
  toastTimer = setTimeout(function () { t.textContent = ''; toastTimer = null; }, bad ? 8000 : 4000);
}

function signOut(why) {
  token = '';
  store('cf-token', null);
  if (timer) { clearInterval(timer); timer = null; }
  $('shell').classList.remove('nav-on');
  $('chips').hidden = true;
  $('app').hidden = true; $('tabs').hidden = true; $('who').hidden = true; $('login').hidden = false; $('signout').hidden = true; $('settingsBtn').hidden = true;
  $('loginerr').textContent = why || '';
}

function fmtTime(ms) { try { return new Date(ms).toLocaleString(); } catch (e) { return String(ms); } }
function fmtAge(ms) { var s = Math.round(ms / 1000); return s < 90 ? s + ' s ago' : Math.round(s / 60) + ' min ago'; }

function table(headers, rows) {
  var t = el('table'), h = el('tr');
  headers.forEach(function (x) { h.appendChild(el('th', x)); });
  t.appendChild(h);
  rows.forEach(function (r) { t.appendChild(r); });
  return t;
}

function copyText(text) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(function () { toast('Copied: ' + text); }, function () { toast('Could not copy. Select and copy: ' + text, true); });
  } else toast('Copy this: ' + text);
}

function tpButton(dim, cx, cz) {
  var b = el('button', 'Teleport', 'primary');
  b.addEventListener('click', function (ev) {
    ev.stopPropagation();
    api('/api/tp', { method: 'POST', body: JSON.stringify({ dim: dim, cx: cx, cz: cz }) })
      .then(function (j) { toast(j.message); }, function (e) { toast(e.message, true); });
  });
  return b;
}

function renderChips(s) {
  var c = $('chips'); clear(c);
  var live = s.live || {};
  if (live.players) c.appendChild(el('span', live.players.length + ' online', 'chip'));
  if (live.ageMs > 60000) c.appendChild(el('span', 'live data ' + fmtAge(live.ageMs), 'chip bad'));
  var mt = s.maintenance || {};
  if (mt.active) {
    var m = el('button', 'maintenance until ' + fmtShort(mt.untilMs), 'chip warnchip');
    m.title = 'Maintenance mode (started by ' + mt.by + '): restarts and disconnects are not recorded. Click to change.';
    m.addEventListener('click', function () { showTab('reports'); });
    c.appendChild(m);
  }
  maintState = mt;
  renderMaintenance();
}


var KINDS = {
  abrupt: ['Connection broke', 'The server logged a normal-looking disconnect, but a connection error came just before it. The game most likely crashed, was killed, or lost its network.'],
  timeout: ['Timed out', 'The server stopped hearing from the player. This can be a client crash, a network drop, or the server stalling.'],
  exception: ['Network error', 'The connection failed with an internal error.'],
  client: ['Client crash report', 'The player\'s game sent crash data. The server did not log a matching disconnect, or this is the report that belongs to one. The sender\'s claims (name, time) are not verified.'],
  other: ['Other disconnect', 'A disconnect reason that is not on the ignore list.'],
  report: ['Bug report', 'A player reported a problem that is not a crash.'],
  health: ['Server health', 'Something about the server was clearly out of the ordinary: TPS or memory compared with what is normal for this server, entities piling up, many players dropping at once, disk space, or a slow start.'],
  lag: ['Server lag', 'The tick time stayed high for several seconds. What was around the players and how many entities each dimension had were recorded at that moment.'],
  server: ['Server crash', 'The server itself crashed or stopped without a clean shutdown, so everyone online was disconnected. It was recorded when the server started again.']
};
function incName(i) { return i.name || (i.category === 'server' ? 'Server' : i.category === 'lag' ? 'Server (lag)' : i.category === 'health' ? 'Server (health)' : '?'); }
function kindName(k) { return KINDS[k] ? KINDS[k][0] : String(k || 'unknown'); }
function dur(ms) {
  var s = Math.round((ms || 0) / 1000);
  if (s < 90) return s + ' seconds';
  var m = Math.round(s / 60);
  if (m < 120) return m + ' minutes';
  return (Math.round(m / 6) / 10) + ' hours';
}
function ago(ms) { return dur(ms) + ' before'; }
function dimName(d) {
  var names = { 'minecraft:overworld': 'Overworld', 'minecraft:the_nether': 'Nether', 'minecraft:the_end': 'End' };
  return names[d] || String(d);
}
function h3(box, t) { box.appendChild(el('h3', t)); }
// A rule's template text for reading: ${mod} becomes ‹mod› (the editor keeps the real template).
function tplText(t) { return String(t || '').replace(/\$\{([A-Za-z0-9_]+)\}/g, '\u2039$1\u203a'); }
function para(box, t, cls) { box.appendChild(el('p', t, cls)); }
function kv(box, pairs) {
  var d = el('dl', null, 'kv');
  pairs.forEach(function (p) { if (p[1] === undefined || p[1] === null || p[1] === '') return; d.appendChild(el('dt', p[0])); d.appendChild(el('dd', p[1])); });
  box.appendChild(d);
}
function simpleTable(box, heads, rows) {
  box.appendChild(table(heads, rows.map(function (r) { var tr = el('tr'); r.forEach(function (v) { tr.appendChild(el('td', v)); }); return tr; })));
}


// Two-step button instead of window.confirm(), which some browsers (embedded ones, or after "block dialogs") answer with "cancel" silently.
function confirmClick(btn, ask, fn) {
  var label = btn.textContent, armed = false, t = null;
  btn.addEventListener('click', function () {
    if (armed) { clearTimeout(t); armed = false; btn.textContent = label; fn(); return; }
    armed = true; btn.textContent = ask;
    t = setTimeout(function () { armed = false; btn.textContent = label; }, 4000);
  });
}
function post(path, obj) { return api(path, { method: 'POST', body: JSON.stringify(obj) }); }
function input(type, ph, w) { var i = el('input'); i.type = type; i.placeholder = ph; i.className = 'namebox'; if (w) i.style.width = w; fitPlaceholder(i); return i; }
// A text box is at least as wide as its placeholder (never wider than its container), so hints are never cut off.
var measureCtx = null;
function fitPlaceholder(i) {
  try {
    if (!i.placeholder || !document.createElement) return;
    if (!measureCtx) measureCtx = document.createElement('canvas').getContext('2d');
    if (!measureCtx) return;
    var cs = window.getComputedStyle ? getComputedStyle(document.body) : null;
    measureCtx.font = (cs ? cs.fontSize + ' ' + cs.fontFamily : '15px sans-serif');
    i.style.minWidth = 'min(100%, ' + Math.ceil(measureCtx.measureText(i.placeholder).width + 28) + 'px)';
  } catch (e) {}
}
function textarea(ph, rows) { var t = el('textarea'); t.placeholder = ph; t.rows = rows || 6; t.className = 'bigtext'; return t; }
function sevClass(s) { return s === 'critical' || s === 'error' || s === 'fatal' ? 'bad' : (s === 'warn' ? 'warn' : 'mut'); }
