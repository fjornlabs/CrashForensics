// ---------------------------------------------------------------- Staff actions (Settings, admins only)
var AUDIT_NAMES = {
  'status': 'Status', 'severity': 'Severity', 'fix': 'Fix recorded', 'fix-worked': 'Fix worked', 'fix-edit': 'Fix edited', 'fix-delete': 'Fix deleted',
  'note': 'Note added', 'note-edit': 'Note edited', 'note-delete': 'Note deleted', 'log': 'Log added', 'log-link': 'Log fetched', 'log-remove': 'Log removed',
  'ticket': 'Link added', 'ticket-remove': 'Link removed', 'ticket-unlink': 'Ticket unlinked', 'ticket-link': 'Ticket linked',
  'incident-delete': 'Incident deleted', 'report-delete': 'Bug report deleted', 'settings-save': 'Settings saved', 'discord-settings-save': 'Discord settings saved',
  'ignored-messages': 'Ignored messages', 'link-revoke': 'Panel link ended', 'history-delete': 'History entry deleted', 'digest-send': 'Summary sent',
  'curseforge-key': 'CurseForge key', 'pack-mark': 'Pack mod marked', 'pack-compare': 'Pack compared', 'connection-dismiss': 'Connection hidden',
  'spark': 'spark run', 'report-button-post': 'Report button posted', 'share-import': 'Share file imported', 'watch-word-add': 'Watch word added',
  'watch-word-remove': 'Watch word removed', 'maintenance': 'Maintenance mode', 'ask-log': 'Asked for a log', 'role': 'Role changed', 'player-delete': 'Player data deleted', 'watch-hit-delete': 'Watch word match deleted', 'mod-rule-save': 'Mod rule saved', 'mod-rule-delete': 'Mod rule deleted'
};
var auditTimer = null;
// The pane: a search box, a count and the table. Built by renderSettings; filled here.
function auditPane(box) {
  box.appendChild(el('p', 'Who changed what, in the panel, on Discord and in game. Only admins see this.', 'mut'));
  var f = el('div', null, 'filters');
  var q = el('input', null, 'namebox'); q.id = 'au-q'; q.placeholder = 'Search: name, incident ID, action'; q.maxLength = 60;
  q.addEventListener('input', function () { clearTimeout(auditTimer); auditTimer = setTimeout(loadAudit, 300); });
  var n = el('span', null, 'mut'); n.id = 'au-count';
  f.appendChild(q); f.appendChild(n); box.appendChild(f);
  var t = el('div'); t.id = 'audit'; box.appendChild(t);
}
function loadAudit() {
  if (!isAdmin || !$('au-q')) return Promise.resolve();
  var q = ($('au-q').value || '').trim();
  return api('/api/audit?limit=300' + (q ? '&q=' + encodeURIComponent(q) : '')).then(renderAudit, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
function renderAudit(d) {
  var box = $('audit'); if (!box) return; clear(box);
  var list = (d && d.entries) || [];
  $('au-count').textContent = list.length + ' of ' + ((d && d.total) || 0);
  if (!list.length) { box.appendChild(el('p', (d && d.total) ? 'Nothing matches.' : 'No staff actions recorded yet.', 'mut')); return; }
  box.appendChild(table(['When', 'Who', 'Where', 'What', 'Incident or item', 'Details'], list.map(function (e) {
    var tr = el('tr');
    var w = el('td', fmtShort(e.t), 'nowrap'); w.title = fmtTime(e.t); tr.appendChild(w);
    tr.appendChild(el('td', e.by || '-'));
    tr.appendChild(el('td', e.via || '-', 'mut'));
    var a = e.action || '';
    tr.appendChild(el('td', AUDIT_NAMES[a] || AUDIT_NAMES[a.replace(/^rule-.*/, 'rule')] || (a.indexOf('rule-') === 0 ? 'Rule ' + a.slice(5) : a.indexOf('logwatch-') === 0 ? 'Server log: ' + a.slice(9) : a)));
    var t = el('td', null, 'code');
    var target = e.target || '';
    if (/^CF-[0-9A-Z]{6}$/.test(target)) {
      var id = Object.keys(codeMap).filter(function (k) { return codeMap[k] === target; })[0];
      if (id) { var b = el('button', target, 'linkish'); b.addEventListener('click', function () { openIncident(id); }); t.appendChild(b); }
      else t.textContent = target;
    } else t.textContent = target;
    tr.appendChild(t);
    tr.appendChild(el('td', e.detail || '', 'mut'));
    return tr;
  })));
}

// ---------------------------------------------------------------- Maintenance mode (Tools tab, and the chip in the top bar)
var maintState = {};
function renderMaintenance() {
  var box = $('maintBox'); if (!box) return; clear(box);
  var mt = maintState || {};
  box.appendChild(el('p', mt.active ? 'On until ' + fmtShort(mt.untilMs) + ' (started by ' + mt.by + ').' : 'Off.', mt.active ? 'warn' : 'mut'));
  if (!canAct) return;
  var bar = el('div', null, 'actions');
  [[15, '15 min'], [30, '30 min'], [60, '1 hour'], [120, '2 hours']].forEach(function (o) {
    var b = el('button', (mt.active ? 'Until ' : 'Start, ') + o[1] + (mt.active ? ' from now' : ''));
    b.addEventListener('click', function () { setMaintenance(o[0]); });
    bar.appendChild(b);
  });
  if (mt.active) { var end = el('button', 'End now', 'primary'); end.addEventListener('click', function () { setMaintenance(0); }); bar.appendChild(end); }
  box.appendChild(bar);
}
function setMaintenance(minutes) {
  post('/api/maintenance', { minutes: minutes }).then(function (r) { toast(r.message); refresh(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
