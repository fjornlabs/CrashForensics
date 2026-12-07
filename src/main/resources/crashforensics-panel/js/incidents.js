// ---------------------------------------------------------------- Incidents

function filteredEvents() {
  var q = $('ev-q').value.trim().toLowerCase(), cat = $('ev-cat').value, st = $('ev-status').value, range = parseInt($('ev-range').value, 10) || 0;
  var now = Date.now();
  return last.incidents.filter(function (i) {
    if (cat && i.category !== cat) return false;
    var s = i.status || 'new';
    if (st === 'open' && s !== 'new' && s !== 'investigating') return false;
    if (st && st !== 'open' && s !== st) return false;
    if (range && now - i.timeMs > range) return false;
    if (q && (String(i.name).toLowerCase().indexOf(q) < 0 && String(i.id).toLowerCase().indexOf(q) < 0 && String(i.code || '').toLowerCase().replace('-', '').indexOf(q.replace(/^cf[-_ ]?/, '')) < 0)) return false;
    return true;
  });
}

// Ticked rows (kept across the 10 s refresh), for the bulk bar above a list. One per list: incidents, bug reports.
var bulkSel = {}, bugSel = {};
// sel: the list's ticked ids (an object, changed in place); rerender: draws the list again; what: "incidents" / "bug reports".
function bulkBar(list, sel, rerender, what) {
  var shownIds = {}; list.forEach(function (i) { shownIds[i.id] = 1; });
  Object.keys(sel).forEach(function (id) { if (!shownIds[id]) delete sel[id]; });   // filtered away: untick
  var ids = Object.keys(sel), bar = el('div', null, 'actions bulkbar');
  function clearSel() { Object.keys(sel).forEach(function (k) { delete sel[k]; }); }
  var all = el('button', ids.length && ids.length === Math.min(list.length, 200) ? 'Untick all' : 'Tick all ' + Math.min(list.length, 200) + ' shown');
  all.addEventListener('click', function () {
    if (ids.length && ids.length === Math.min(list.length, 200)) clearSel(); else list.slice(0, 200).forEach(function (i) { sel[i.id] = 1; });
    rerender();
  });
  bar.appendChild(all);
  if (!ids.length) { bar.appendChild(el('span', 'Tick ' + what + ' to change several at once.', 'mut')); return bar; }
  bar.appendChild(el('span', ids.length + ' ticked:', 'mut'));
  function run(action, status) {
    post('/api/incidents/bulk', { ids: ids, action: action, status: status }).then(function (r) { toast(r.message); clearSel(); refresh(); }, function (e) { toast(e.message, true); });
  }
  [['investigating', 'Investigating'], ['resolved', 'Resolved'], ['false_positive', 'False positive'], ['new', 'New']].forEach(function (s) {
    var b = el('button', s[1]); b.addEventListener('click', function () { run('status', s[0]); }); bar.appendChild(b);
  });
  var del = el('button', 'Delete');
  confirmClick(del, 'Click again to delete ' + ids.length + ' for good', function () { run('delete'); });
  bar.appendChild(del);
  return bar;
}

function renderEvents() {
  var cs = $('ev-cat'), have = {};
  Array.prototype.forEach.call(cs.options, function (o) { have[o.value] = 1; });
  last.incidents.forEach(function (i) { if (!have[i.category]) { have[i.category] = 1; var o = el('option', kindName(i.category)); o.value = i.category; cs.appendChild(o); } });
  var box = $('incidents'); clear(box);
  var list = filteredEvents();
  if (!list.length) { box.appendChild(el('p', last.incidents.length ? 'No incident matches the filters.' : 'None recorded.', 'mut')); return; }
  if (canAct) box.appendChild(bulkBar(list, bulkSel, renderEvents, 'incidents'));
  var rows = list.slice(0, 300).map(function (i) {
    var tr = el('tr', null, 'click' + (bulkSel[i.id] ? ' ticked' : ''));
    if (canAct) {
      var ct = el('td'), cb = el('input'); cb.type = 'checkbox'; cb.checked = !!bulkSel[i.id]; cb.title = 'Tick to change several at once';
      ct.addEventListener('click', function (e) { e.stopPropagation(); });
      cb.addEventListener('change', function () { if (cb.checked) bulkSel[i.id] = 1; else delete bulkSel[i.id]; renderEvents(); });
      ct.appendChild(cb); tr.appendChild(ct);
    }
    tr.appendChild(idCell(i.id));
    var tm = el('td', fmtShort(i.timeMs), 'nowrap'); tm.title = fmtTime(i.timeMs); tr.appendChild(tm);
    var sv = el('td'); sv.appendChild(sevChip(sevOfIncident(i), !!i.severity)); tr.appendChild(sv);
    var pc = el('td'); if (i.name) pc.appendChild(playerLink(i.name)); else pc.textContent = incName(i); tr.appendChild(pc);
    tr.appendChild(el('td', kindName(i.category)));
    var st = el('td'); st.appendChild(stChip(i.status)); tr.appendChild(st);
    tr.appendChild(el('td', i.lastDim ? dimName(i.lastDim) + ' ' + i.lastCx + ', ' + i.lastCz : '', 'nowrap'));
    tr.appendChild(el('td', i.category === 'server' || i.category === 'lag' || i.category === 'health' || !i.sessionMs ? '' : dur(i.sessionMs), 'nowrap'));
    function n(c, w) { return c ? c + ' ' + w + (c === 1 ? '' : 's') : ''; }
    tr.appendChild(el('td', [n(i.logs, 'log'), n(i.notes, 'note'), n(i.tickets, 'ticket')].filter(Boolean).join(', '), 'mut'));
    var act = el('td', null, 'actions');
    if (canTeleport && i.lastDim) act.appendChild(tpButton(i.lastDim, i.lastCx, i.lastCz));
    tr.appendChild(act);
    tr.addEventListener('click', function () { openIncident(i.id); });
    return tr;
  });
  box.appendChild(table((canAct ? [''] : []).concat(['ID', 'When', 'Severity', 'Player', 'Type', 'Status', 'Last chunk', 'In game for', 'Attached', '']), rows));
  box.appendChild(el('p', list.length + (list.length === 1 ? ' incident' : ' incidents') + (list.length > 300 ? ', the newest 300 shown (Export CSV has all)' : '') + '.', 'mut'));
}
