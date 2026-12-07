// ---------------------------------------------------------------- SIEM helpers

var STATUS = { 'new': 'New', investigating: 'Investigating', resolved: 'Resolved', false_positive: 'False positive' };
var STATUS_ORDER = ['new', 'investigating', 'resolved', 'false_positive'];
var DAY = 86400000;
var last = { incidents: [], suspects: {}, dismissed: [], live: {} };

function sevOfIncident(i) { if (i.severity) return i.severity; if (i.autoSeverity) return i.autoSeverity; return i.category === 'client' || i.category === 'abrupt' || i.category === 'exception' ? 'high' : (i.category === 'timeout' ? 'medium' : 'low'); }
var SEVN = { critical: 0, high: 1, medium: 2, low: 3 };
function lower(sev, n) { var o = ['critical', 'high', 'medium', 'low']; return o[Math.min(3, o.indexOf(sev) + n)]; }
function sevOfSuspect(p, repeat) {
  if (p.sev) return p.sev;
  var sev;
  if (repeat) sev = (p.incidents || 0) >= 5 ? 'high' : 'medium';
  else sev = (p.players || 0) >= 4 ? 'critical' : ((p.players || 0) === 3 ? 'high' : 'medium');
  if (p.popularArea) sev = lower(sev, 1);
  return sev;
}
// A severity chip; one set by staff (not computed) has a dashed border and says so on hover.
function sevChip(sev, manual) {
  var c = el('span', sev, 'sev sev-' + sev + (manual ? ' manual' : ''));
  if (manual !== undefined) c.title = manual ? 'Set by staff' : 'Automatic';   // incidents only; rules and alerts have no override
  return c;
}
function stChip(st) { return el('span', STATUS[st] || st, 'st st-' + st); }

function svgEl(tag, attrs) {
  var e = document.createElementNS('http://www.w3.org/2000/svg', tag);
  Object.keys(attrs || {}).forEach(function (k) { e.setAttribute(k, String(attrs[k])); });
  return e;
}
function svgText(x, y, t, attrs) { var e = svgEl('text', attrs); e.setAttribute('x', x); e.setAttribute('y', y); e.textContent = String(t); return e; }

// Vertical bars: items = [{label, value, cls, tip}]
function barChart(box, items) {
  clear(box);
  var W = 460, H = 150, pad = 18, bw = (W - 20) / Math.max(1, items.length);
  var max = 1; items.forEach(function (x) { max = Math.max(max, x.value); });
  var svg = svgEl('svg', { 'class': 'chart', viewBox: '0 0 ' + W + ' ' + (H + 22), role: 'img' });
  svg.appendChild(svgEl('line', { 'class': 'axis', x1: 10, y1: H, x2: W - 10, y2: H }));
  items.forEach(function (x, i) {
    var h = Math.round((H - pad) * x.value / max), bx = 10 + i * bw + 2;
    var r = svgEl('rect', { 'class': 'bar ' + (x.cls || ''), x: bx, y: H - h, width: Math.max(2, bw - 4), height: h });
    var t = svgEl('title'); t.textContent = x.tip || (x.label + ': ' + x.value); r.appendChild(t);
    svg.appendChild(r);
    if (x.value) svg.appendChild(svgText(bx + (bw - 4) / 2, H - h - 3, x.value, { 'class': 'val', 'text-anchor': 'middle' }));
    if (items.length <= 16 || i % 2 === 0) svg.appendChild(svgText(bx + (bw - 4) / 2, H + 12, x.label, { 'text-anchor': 'middle' }));
  });
  box.appendChild(svg);
}
// Horizontal bars: items = [{label, value, cls}]
function hbarChart(box, items) {
  clear(box);
  if (!items.length) { box.appendChild(el('p', 'Nothing yet.', 'mut')); return; }
  var W = 460, row = 24, lab = 130, H = items.length * row + 6;
  var max = 1; items.forEach(function (x) { max = Math.max(max, x.value); });
  var svg = svgEl('svg', { 'class': 'chart', viewBox: '0 0 ' + W + ' ' + H, role: 'img' });
  items.forEach(function (x, i) {
    var y = i * row + 3, w = Math.round((W - lab - 40) * x.value / max);
    svg.appendChild(svgText(0, y + 14, x.label.length > 20 ? x.label.slice(0, 19) + '…' : x.label, {}));
    var r = svgEl('rect', { 'class': 'bar ' + (x.cls || ''), x: lab, y: y + 3, width: Math.max(2, w), height: 14 });
    var t = svgEl('title'); t.textContent = x.label + ': ' + x.value; r.appendChild(t);
    svg.appendChild(r);
    svg.appendChild(svgText(lab + Math.max(2, w) + 5, y + 14, x.value, { 'class': 'val' }));
  });
  box.appendChild(svg);
}

function activeAlerts() {
  var out = [];
  ((last.suspects.chunkPeaks) || []).forEach(function (p) { out.push({ p: p, repeat: false, sev: sevOfSuspect(p, false) }); });
  ((last.suspects.repeatSpots) || []).forEach(function (p) { out.push({ p: p, repeat: true, sev: sevOfSuspect(p, true) }); });
  out.sort(function (a, b) { return SEVN[a.sev] - SEVN[b.sev] || (b.p.score || 0) - (a.p.score || 0); });
  return out;
}

// Mod alerts (server side: incident/ModSuspects), already without dismissed ones.
function modAlerts() { return ((last.suspects && last.suspects.modSuspects) || []).slice(); }

function modAlertTable(box, list) {
  box.appendChild(table(['Severity', 'Mod', 'Why', 'Incidents', ''], list.map(function (m) {
    var tr = el('tr');
    var sv = el('td'); sv.appendChild(sevChip(m.sev || 'medium')); tr.appendChild(sv);
    tr.appendChild(el('td', m.mod, 'code nowrap'));
    var why = el('td');
    if (m.kind === 'blamed') {
      why.appendChild(el('div', 'Named as the cause in ' + m.count + ' different incidents'));
      (m.reasons || []).forEach(function (r) { why.appendChild(el('div', r.title + (r.count > 1 ? '  (x' + r.count + ')' : ''), 'mut')); });
    } else {
      var parts = [];
      if (m.missingPlayers) parts.push(m.missingPlayers + ' missing it');
      if (m.versionPlayers) parts.push(m.versionPlayers + ' with a different version');
      why.appendChild(el('div', m.count + ' affected players differ from the server: ' + parts.join(', ')));
      (m.versions || []).forEach(function (v) { why.appendChild(el('div', v, 'mut')); });
    }
    if ((m.playerNames || []).length) why.appendChild(el('div', 'Players: ' + m.playerNames.join(', '), 'mut'));
    if (m.knownFix) why.appendChild(el('div', 'Known fix' + (m.knownFix.count > 1 ? ' (' + m.knownFix.count + '\u00d7)' : '') + ': ' + m.knownFix.text, 'ok'));
    tr.appendChild(why);
    var inc = el('td', null, 'actions');
    (m.incidents || []).slice(0, 5).forEach(function (id) {
      var b = el('button', codeOf(id), 'code');
      b.title = id;
      b.addEventListener('click', function () { openIncident(id); });
      inc.appendChild(b);
    });
    if ((m.incidentCount || 0) > 5) inc.appendChild(el('span', '+' + (m.incidentCount - 5) + ' more', 'mut'));
    tr.appendChild(inc);
    var act = el('td', null, 'actions');
    if (canAct) {
      alertActions(act, { kind: 'mod', dim: m.key, cx: 0, cz: 0 }, 'more ' + (m.kind === 'blamed' ? 'incidents' : 'players') + ' are affected');
    }
    tr.appendChild(act);
    return tr;
  })));
}

function download(name, mime, text) {
  var blob = new Blob([text], { type: mime }), url = URL.createObjectURL(blob), a = document.createElement('a');
  a.href = url; a.download = name; document.body.appendChild(a); a.click(); document.body.removeChild(a);
  setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
}
function csvCell(v) {
  var t = String(v === undefined || v === null ? '' : v);
  if (/^[=+\-@\t\r]/.test(t)) t = "'" + t;   // spreadsheet formula injection
  return '"' + t.replace(/"/g, '""') + '"';
}
function eventsCsv(list) {
  var rows = [['time_utc', 'id', 'player', 'type', 'severity', 'status', 'dimension', 'chunk_x', 'chunk_z', 'session_seconds', 'tickets', 'notes', 'logs']];
  list.forEach(function (i) {
    rows.push([new Date(i.timeMs).toISOString(), i.id, i.name, i.category, sevOfIncident(i), i.status, i.lastDim || '', i.lastDim ? i.lastCx : '', i.lastDim ? i.lastCz : '', Math.round((i.sessionMs || 0) / 1000), i.tickets || 0, i.notes || 0, i.logs || 0]);
  });
  return rows.map(function (r) { return r.map(csvCell).join(','); }).join('\r\n') + '\r\n';
}
