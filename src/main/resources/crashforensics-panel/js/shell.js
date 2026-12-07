// ---------------------------------------------------------------- shell

function render(s) {
  var me = s.me || {};
  canAct = !!me.canAct;
  canHelp = !!me.canHelp;
  canTeleport = !!me.canTeleport;
  var who = $('who');
  who.hidden = false;
  var wasAdmin = isAdmin;
  isAdmin = me.role === 'admin';
  // Settings are for admins only: no gear for helpers and staff. A stored "settings" tab waits for the role to be known.
  $('settingsBtn').hidden = !isAdmin;
  if (!isAdmin && currentTab === 'settings') showTab('overview');
  else if (isAdmin && settingsWanted) showTab('settings');
  settingsWanted = false; stateSeen = true;
  if (me.adminToken) who.textContent = 'admin token';
  else if (me.role === 'helper' || me.role === 'staff' || me.role === 'admin') {
    var left = me.expiresInMs ? Math.max(1, Math.round(me.expiresInMs / 86400000)) + ' days left' : 'no expiry';
    who.textContent = me.name + ' (' + me.role + ', link ' + left + ')';
  } else who.textContent = 'shared token';
  $('noactions').hidden = canAct;
  if (me.role === 'helper' && canHelp) {
    $('noactions').textContent = 'You are a helper: you can look at everything, add notes and logs, and ask players for their logs. Status, fixes and deleting are for staff; settings are for admins.';
  }
  var allInc = s.incidents || [];
  notifyNew(allInc);
  last = { incidents: allInc.filter(function (i) { return i.category !== 'report'; }), reports: allInc.filter(function (i) { return i.category === 'report'; }), suspects: s.suspects || {}, dismissed: s.dismissed || [], live: s.live || {}, modChange: s.lastModChange || null, serverInfo: s.serverInfo || null };
  codeMap = {}; allInc.forEach(function (i) { if (i.code) codeMap[i.id] = i.code; });
  var openBugs = last.reports.filter(function (i) { return i.status === 'new' || i.status === 'investigating'; }).length;
  $('bugCount').textContent = openBugs || '';
  $('bugCount').title = 'Open bug reports';
  if (currentTab === 'bugs') renderBugs();
  $('susCount').textContent = (activeAlerts().length + modAlerts().length + systemAlerts().length) || '';
  $('susCount').title = 'Active alerts';
  var open = last.incidents.filter(function (i) { return i.status === 'new' || i.status === 'investigating'; }).length;
  $('incCount').textContent = open || '';
  $('incCount').title = 'Open incidents (new or investigating)';
  renderChips(s); renderOverview(); renderAlerts(); renderTypes(); renderEvents();
  loadStats();
  if (currentTab === 'mods') loadMods();
}

function refresh() {
  return api('/api/state').then(render, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}

function enter() {
  $('shell').classList.add('nav-on');
  $('chips').hidden = false;
  $('login').hidden = true; $('app').hidden = false; $('signout').hidden = false; $('tabs').hidden = false;
  $('gsearch').hidden = false;
  $('notifyBtn').hidden = false; updateNotifyBtn();
  buildAnalyzeForm();
  closeIncident();
  showTab(load('cf-tab') || 'overview');
  refresh().then(function () { if (pendingIncident) { var p = pendingIncident; pendingIncident = ''; openIncident(p); } });
  if (timer) clearInterval(timer);
  timer = setInterval(refresh, 10000);
}

$('loginform').addEventListener('submit', function (ev) {
  ev.preventDefault();
  token = $('token').value.trim();
  $('token').value = '';
  api('/api/state').then(function (s) { store('cf-token', token); enter(); render(s); }, function (e) { if (e.message !== 'auth') $('loginerr').textContent = e.message; });
});
$('signout').addEventListener('click', function () {
  api('/api/logout', { method: 'POST' }).then(function () {}, function () {}).then(function () { signOut(''); });
});
var settingsWanted = false, stateSeen = false;   // "settings" asked for before the first /api/state said whether this is an admin
function showTab(name) {
  if (TABS.indexOf(name) < 0) name = 'overview';
  if (name === 'settings' && !isAdmin) { if (!stateSeen) settingsWanted = true; name = 'overview'; }
  currentTab = name;
  if (openId || !$('incidentView').hidden) closeIncident(true);   // an incident or a player page
  store('cf-tab', name);
  TABS.forEach(function (t) { $('tab-' + t).hidden = t !== name; });
  Array.prototype.forEach.call(document.querySelectorAll('#tabs button'), function (b) { b.setAttribute('aria-selected', b.getAttribute('data-tab') === name ? 'true' : 'false'); });
  $('settingsBtn').setAttribute('aria-pressed', name === 'settings' ? 'true' : 'false');
  if (name === 'rules') loadRules();
  if (name === 'mods') loadMods();
  if (name === 'fixes') loadFixes();
  if (name === 'alerts') { loadWatch(); loadLogWatch(); }
  if (name === 'reports') loadArchive();
  if (name === 'bugs') renderBugs();
  if (name === 'settings') loadSettings();
}
Array.prototype.forEach.call(document.querySelectorAll('#tabs button'), function (b) {
  b.addEventListener('click', function () { showTab(b.getAttribute('data-tab')); });
});

['ev-q', 'ev-cat', 'ev-status', 'ev-range'].forEach(function (i) { $(i).addEventListener(i === 'ev-q' ? 'input' : 'change', renderEvents); });
$('al-sev').addEventListener('change', renderAlerts);
$('fx-q').addEventListener('input', renderFixList);
function loadArchive() {
  return api('/api/archive').then(function (d) {
    var box = $('archive'); clear(box);
    if (!d.enabled) { box.appendChild(el('p', 'Archiving is off (general.archiveOld in config.json).', 'mut')); return; }
    var list = d.archived || [];
    para(box, list.length + ' archived incident(s), ' + Math.round((d.totalBytes || 0) / 1048576 * 10) / 10 + ' MB of ' + Math.round((d.maxBytes || 0) / 1048576) + ' MB.', 'mut');
    if (!list.length) return;
    box.appendChild(table(['Incident', 'When', 'Size', ''], list.slice(0, 100).map(function (a) {
      var tr = el('tr');
      var ac = el('td', a.code || a.id, 'code'); ac.title = a.id; tr.appendChild(ac);
      tr.appendChild(el('td', a.atMs ? fmtTime(a.atMs) : ''));
      tr.appendChild(el('td', Math.max(1, Math.round(a.bytes / 1024)) + ' KB'));
      var act = el('td', null, 'actions'), b = el('button', 'Download');
      b.addEventListener('click', function () {
        fetch('/api/archive/download?id=' + encodeURIComponent(a.id), { headers: token ? { 'X-Panel-Token': token } : {}, cache: 'no-store', credentials: 'same-origin' }).then(function (r) {
          if (!r.ok) throw new Error('HTTP ' + r.status); return r.blob();
        }).then(function (blob) {
          var url = URL.createObjectURL(blob), x = document.createElement('a'); x.href = url; x.download = a.id + '.zip';
          document.body.appendChild(x); x.click(); document.body.removeChild(x); setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
        }).catch(function (e) { toast(e.message, true); });
      });
      act.appendChild(b); tr.appendChild(act);
      return tr;
    })));
  }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
function renderWatch(d) {
  var box = $('watchWords'); clear(box);
  var words = (d && d.words) || [], hits = (d && d.hits) || [];
  if (!words.length) box.appendChild(el('p', 'No watch words yet.', 'mut'));
  else {
    var bar = el('div', null, 'actions');
    words.forEach(function (w) {
      var tag = el('span', w.word + '  ', 'chip'); bar.appendChild(tag);
      if (canAct) {
        var rm = el('button', 'Remove');
        confirmClick(rm, 'Click again to remove', function () { post('/api/watch/remove', { word: w.word }).then(function (r) { toast(r.message); renderWatch(r); }, function (e) { toast(e.message, true); }); });
        bar.appendChild(rm);
      }
    });
    box.appendChild(bar);
  }
  function hitTable(list, dismissed) {
    return table(['Word', 'When', 'Incident', 'Line', ''], list.slice(0, 50).map(function (h) {
      var tr = el('tr', null, 'click');
      tr.appendChild(el('td', h.word, dismissed ? 'mut' : 'warn'));
      tr.appendChild(el('td', fmtTime(h.atMs)));
      tr.appendChild(el('td', codeOf(h.incident) + ' \u00b7 ' + h.log, 'mut'));
      tr.appendChild(el('td', 'line ' + h.line + ': ' + h.text, 'code'));
      var act = el('td', null, 'actions');
      function hitPost(action) { return post('/api/watch/hit', { word: h.word, incident: h.incident, action: action }).then(function (r) { toast(r.message); renderWatch(r); }, function (e) { toast(e.message, true); }); }
      if (canAct) {
        var a1 = el('button', dismissed ? 'Restore' : 'Dismiss');
        a1.addEventListener('click', function (ev) { ev.stopPropagation(); hitPost(dismissed ? 'restore' : 'dismiss'); });
        var a2 = el('button', 'Delete');
        a2.addEventListener('click', function (ev) { ev.stopPropagation(); });
        confirmClick(a2, 'Click again to delete', function () { hitPost('delete'); });
        act.appendChild(a1); act.appendChild(a2);
      }
      tr.appendChild(act);
      tr.addEventListener('click', function () { openIncident(h.incident); });
      return tr;
    }));
  }
  var open = hits.filter(function (h) { return !h.dismissed; }), gone = hits.filter(function (h) { return h.dismissed; });
  if (open.length) box.appendChild(hitTable(open, false));
  else if (words.length) box.appendChild(el('p', hits.length ? 'No open matches.' : 'No matches yet. Only logs attached from now on are checked.', 'mut'));
  if (gone.length) {
    var det = fold('watch-dismissed', 'note'); det.appendChild(el('summary', 'Dismissed matches (' + gone.length + ')'));
    det.appendChild(hitTable(gone, true)); box.appendChild(det);
  }
}
function loadWatch() { return api('/api/watch').then(renderWatch, function (e) { if (e.message !== 'auth') toast(e.message, true); }); }
$('ww-add').addEventListener('click', function () {
  var w = $('ww-in').value.trim();
  post('/api/watch/add', { word: w }).then(function (r) { toast(r.message); $('ww-in').value = ''; renderWatch(r); }, function (e) { toast(e.message, true); });
});
function runLogSearch() {
  var q = $('ls-q').value.trim(), box = $('logSearch');
  if (q.length < 3) { toast('Type at least 3 characters.', true); return; }
  clear(box); box.appendChild(el('p', 'Searching...', 'mut'));
  api('/api/search?q=' + encodeURIComponent(q)).then(function (r) {
    clear(box);
    var hits = r.hits || [];
    para(box, r.lines + ' matching line(s) in ' + r.incidents + ' incident(s); ' + r.searched + ' incident(s) searched' + (r.stopped ? ' (stopped after 3 seconds: the oldest were not searched)' : '') + '.', 'mut');
    if (!hits.length) return;
    box.appendChild(table(['Incident', 'Log', 'Line', 'Text'], hits.map(function (h) {
      var tr = el('tr', null, 'click');
      tr.appendChild(el('td', incName(h) + ' ' + fmtTime(h.timeMs)));
      tr.appendChild(el('td', h.log, 'mut'));
      tr.appendChild(el('td', String(h.line)));
      tr.appendChild(el('td', h.text, 'code'));
      tr.addEventListener('click', function () { openIncident(h.id); });
      return tr;
    })));
    if (hits.length < r.lines) para(box, 'Showing ' + hits.length + ' lines (at most 5 per incident). Open an incident and download its logs for all of them.', 'mut');
  }, function (e) { clear(box); toast(e.message, true); });
}
$('ls-go').addEventListener('click', runLogSearch);
$('ls-q').addEventListener('keydown', function (e) { if (e.key === 'Enter') runLogSearch(); });
$('ru-q').addEventListener('input', renderRules);
$('ru-add').addEventListener('click', function () { openRuleForm(null); });

// Share: export this server's rules and fixes as one file; import one from another server (preview first).
var RES = { 'new': ['will be added', 'added', 'ok'], changed: ['will replace yours', 'replaced yours', 'warn'], merged: ['will be merged into yours', 'merged', 'ok'],
  kept: ['differs from yours: yours is kept', 'differs: yours was kept', 'mut'], same: ['you already have it', 'already there', 'mut'], error: ['cannot be imported', 'not imported', 'bad'] };
$('sh-export').addEventListener('click', function () {
  api('/api/share/export').then(function (d) {
    var day = new Date().toISOString().slice(0, 10);
    download('crashforensics-share-' + day + '.json', 'application/json', JSON.stringify(d, null, 2) + '\n');
    toast('Share file downloaded: ' + (d.rules || []).length + ' rule(s), ' + (d.modRules || []).length + ' mod rule(s), ' + (d.fixes || []).length + ' fix(es).');
  }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
});
$('sh-file').addEventListener('change', function () {
  var f = this.files && this.files[0]; this.value = '';
  if (!f) return;
  if (f.size > 5 * 1024 * 1024) { toast('That file is too large for a share file.', true); return; }
  var rd = new FileReader();
  rd.onload = function () {
    var pack;
    try { pack = JSON.parse(rd.result); } catch (e) { toast('That is not a JSON file.', true); return; }
    sharePreview(pack, f.name);
  };
  rd.readAsText(f);
});
function sharePreview(pack, fileName) {
  var box = $('shareResult'); clear(box);
  post('/api/share/import', { pack: pack, apply: false, replace: false }).then(function (r) {
    renderShareResult(box, r, false, fileName);
    var kept = 0; ['rules', 'modRules'].forEach(function (k) { (r[k] || []).forEach(function (x) { if (x.result === 'kept') kept++; }); });
    var acts = el('div', null, 'actions');
    if (r.toAdd + r.toChange > 0 || kept) {
      var go = el('button', 'Import ' + (r.toAdd + r.toChange) + ' item(s)', 'primary');
      go.disabled = r.toAdd + r.toChange === 0;
      go.addEventListener('click', function () { shareApply(pack, false, fileName); });
      acts.appendChild(go);
      if (kept) { var rep = el('button', 'Import and replace ' + kept + ' of yours'); confirmClick(rep, 'Click again to replace ' + kept + ' rule(s)', function () { shareApply(pack, true, fileName); }); acts.appendChild(rep); }
    } else acts.appendChild(el('span', 'Nothing to import: you already have everything in this file.', 'mut'));
    var cancel = el('button', 'Cancel'); cancel.addEventListener('click', function () { clear(box); }); acts.appendChild(cancel);
    box.appendChild(acts);
  }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
function shareApply(pack, replace, fileName) {
  var box = $('shareResult');
  post('/api/share/import', { pack: pack, apply: true, replace: replace }).then(function (r) {
    clear(box); renderShareResult(box, r, true, fileName);
    toast('Imported: ' + r.toAdd + ' added, ' + r.toChange + ' changed' + (r.errors ? ', ' + r.errors + ' not imported' : '') + '.');
    loadRules(true); loadFixes();
  }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
function renderShareResult(box, r, applied, fileName) {
  box.appendChild(el('p', (applied ? 'Imported from ' : 'What importing ') + fileName + (applied ? ':' : ' would do:'), 'mut'));
  [['rules', 'Rules'], ['modRules', 'Mod rules'], ['fixes', 'Fixes']].forEach(function (s) {
    var rows = r[s[0]] || [];
    if (!rows.length) return;
    h3(box, s[1] + ' (' + rows.length + ')');
    box.appendChild(table(['Name', 'Result'], rows.map(function (x) {
      var tr = el('tr'); tr.appendChild(el('td', x.name, 'code'));
      var res = RES[x.result] || [x.result, x.result, 'mut'], td = el('td'); td.appendChild(el('span', applied ? res[1] : res[0], res[2]));
      if (x.message) td.appendChild(el('div', x.message, 'mut'));
      tr.appendChild(td); return tr;
    })));
  });
}
$('mr-add').addEventListener('click', function () { openModRuleForm(null); });
$('ru-sev').addEventListener('change', renderRules);
function stamp() { return new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19); }
$('lw-q').addEventListener('input', renderLogWatch);
$('lw-lv').addEventListener('change', renderLogWatch);
$('ev-csv').addEventListener('click', function () { download('crashforensics-incidents-' + stamp() + '.csv', 'text/csv', eventsCsv(filteredEvents())); });
$('rp-events').addEventListener('click', function () { download('crashforensics-incidents-' + stamp() + '.csv', 'text/csv', eventsCsv(last.incidents)); });
$('rp-alerts').addEventListener('click', function () { download('crashforensics-alerts-' + stamp() + '.json', 'application/json', JSON.stringify({ alerts: last.suspects, dismissed: last.dismissed }, null, 2)); });
// The top bar's real height (it wraps on narrow windows): the sidebar and sticky bars are placed below it.
function measureHeader() {
  var h = $('top'); if (!h || !h.getBoundingClientRect) return;
  try { document.documentElement.style.setProperty('--hdr', Math.ceil(h.getBoundingClientRect().height) + 'px'); } catch (e) {}
}
measureHeader();
window.addEventListener('resize', measureHeader);
try { new ResizeObserver(measureHeader).observe($('top')); } catch (e) {}
function applyTheme(t) { document.documentElement.setAttribute('data-theme', t); }
applyTheme(recall('cf-theme') === 'light' ? 'light' : 'dark');
Array.prototype.forEach.call(document.querySelectorAll('input[placeholder]'), fitPlaceholder);
$('settingsBtn').addEventListener('click', function () { showTab(currentTab === 'settings' ? 'overview' : 'settings'); });
$('theme').addEventListener('click', function () {
  var t = document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
  applyTheme(t); keep('cf-theme', t);
});

// Staff link from /forensics panel: https://host/#session=TOKEN. The fragment never reaches the server or its logs;
// it is moved to sessionStorage and removed from the address bar right away.
var pendingIncident = '';
var hm = /incident=([A-Za-z0-9_.-]{1,120})/.exec(location.hash || '');
if (hm) pendingIncident = hm[1];
var m = /session=([A-Za-z0-9_-]{20,100})/.exec(location.hash || '');
if (m) { store('cf-token', m[1]); }
if (m || hm) { try { history.replaceState(null, '', location.pathname + location.search); } catch (e) {} }

var saved = load('cf-token');
function startFailed(e) { $('login').hidden = false; if (e && e.message && e.message !== 'auth') $('loginerr').textContent = e.message; }
if (saved) { token = saved; api('/api/state').then(function (s) { enter(); render(s); }, startFailed); }
else api('/api/state', { quiet: true }).then(function (s) { enter(); render(s); }, startFailed);   // remembered login
