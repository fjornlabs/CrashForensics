// ---------------------------------------------------------------- Summary (digest) on the Overview

var digestDays = 7, digestAt = 0, digestData = null;
function loadDigest(force) {
  if (!force && digestData && Date.now() - digestAt < 60000) { renderDigest(); return; }
  digestAt = Date.now();
  api('/api/digest?days=' + digestDays).then(function (d) { digestData = d; renderDigest(); }, function () {});
}
function renderDigest() {
  var box = $('digest'); if (!box || !digestData) return; clear(box);
  $('dg-send').hidden = !canAct;
  $('dg-send').textContent = 'Send ' + (digestDays === 1 ? '24 hours' : '7 days') + ' to Discord';
  var d = digestData, g = el('div', null, 'dg');
  function sec(title) { var s = el('div'); s.appendChild(el('h4', title)); g.appendChild(s); return s; }
  function list(s, rows, empty) { if (!rows.length) s.appendChild(el('div', empty, 'mut')); rows.forEach(function (r) { s.appendChild(typeof r === 'string' ? el('div', r) : r); }); }
  var s1 = sec('Incidents'), big = el('div', String(d.incidents), 'big');
  var diff = d.incidents - d.previousIncidents;
  if (diff) big.appendChild(el('span', ' ' + (diff > 0 ? '\u2191 ' : '\u2193 ') + Math.abs(diff), 'trend ' + (diff > 0 ? 'up' : 'down')));
  s1.appendChild(big);
  s1.appendChild(el('div', (d.days === 1 ? 'day' : 'week') + ' before: ' + d.previousIncidents, 'mut'));
  Object.keys(d.byKind || {}).forEach(function (k) { s1.appendChild(el('div', kindName(k) + ': ' + d.byKind[k])); });
  var s2 = sec('Status');
  s2.appendChild(el('div', d.serverCrashes + ' server crash' + (d.serverCrashes === 1 ? '' : 'es') + (d.previousServerCrashes !== d.serverCrashes ? ' (before: ' + d.previousServerCrashes + ')' : '')));
  s2.appendChild(el('div', d.openFromPeriod + ' of these still open, ' + d.resolvedFromPeriod + ' resolved'));
  s2.appendChild(el('div', d.openNow + ' open in total', d.openNow ? 'warn' : 'mut'));
  s2.appendChild(el('div', 'Fixes used: ' + d.fixesUsed, 'mut'));
  list(sec('Top causes'), (d.topCauses || []).map(function (c) { return c.title + ' (' + c.count + ')'; }), 'No probable causes found.');
  list(sec('Mods blamed'), (d.topMods || []).map(function (c) { return c.mod + ' (' + c.count + ')'; }), 'None.');
  list(sec('Most affected players'), (d.topPlayers || []).map(function (c) { return c.name + ' (' + c.count + ')'; }), 'None.');
  list(sec('Health events'), (d.health || []).map(function (h) {
    var b = el('div', null, 'click'); b.appendChild(el('span', h.title + ' ')); b.appendChild(el('span', fmtShort(h.timeMs), 'mut'));
    b.addEventListener('click', function () { openIncident(h.id); }); return b;
  }), 'None.');
  var ch = (d.modChanges || []).map(function (m) { return fmtShort(m.atMs) + ': ' + m.count + ' mod change' + (m.count === 1 ? '' : 's') + ' (' + m.changes.slice(0, 3).join(', ') + (m.count > 3 ? ', ...' : '') + ')'; })
    .concat((d.configChanges || []).map(function (c) { return fmtShort(c.atMs) + ': ' + c.count + ' config file' + (c.count === 1 ? '' : 's') + ' (' + c.files.slice(0, 3).join(', ') + (c.count > 3 ? ', ...' : '') + ')'; }));
  list(sec('Mod and config changes'), ch, 'None.');
  list(sec('Active alerts'), d.alerts || [], 'None.');
  box.appendChild(g);
}
$('dg-send').addEventListener('click', function () {
  var b = $('dg-send'); b.disabled = true;
  post('/api/digest/send', { days: digestDays }).then(function (r) { toast(r.message); }, function (e) { if (e.message !== 'auth') toast(e.message, true); }).then(function () { b.disabled = false; });
});
['7', '1'].forEach(function (n) {
  var b = $('dg-' + n); if (!b) return;
  b.addEventListener('click', function () { digestDays = +n; $('dg-7').className = n === '7' ? 'on' : ''; $('dg-1').className = n === '1' ? 'on' : ''; loadDigest(true); });
});
