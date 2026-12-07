// ---------------------------------------------------------------- Bug reports (players' own reports; stored like incidents)

function filteredBugs() {
  var q = ($('bg-q').value || '').trim().toLowerCase(), st = $('bg-st').value, range = parseInt($('bg-range').value, 10) || 0, now = Date.now();
  return (last.reports || []).filter(function (i) {
    var s = i.status || 'new', open = s === 'new' || s === 'investigating';
    if (st === 'open' && !open) return false;
    if (st && st !== 'open' && s !== st) return false;
    if (range && now - i.timeMs > range) return false;
    if (q && (String(i.name).toLowerCase().indexOf(q) < 0 && String(i.reason || '').toLowerCase().indexOf(q) < 0 && String(i.code || '').toLowerCase().replace('-', '').indexOf(q.replace(/^cf[-_ ]?/, '')) < 0)) return false;
    return true;
  });
}

function renderBugs() {
  var box = $('bugList'); if (!box) return; clear(box);
  var list = filteredBugs();
  if (!list.length) { box.appendChild(el('p', (last.reports || []).length ? 'No bug report matches the filters.' : 'No bug reports yet. Players send them with /bugreport.', 'mut')); return; }
  if (canAct) box.appendChild(bulkBar(list, bugSel, renderBugs, 'bug reports'));
  var rows = list.slice(0, 300).map(function (i) {
    var tr = el('tr', null, 'click' + (bugSel[i.id] ? ' ticked' : ''));
    if (canAct) {
      var ct = el('td'), cb = el('input'); cb.type = 'checkbox'; cb.checked = !!bugSel[i.id]; cb.title = 'Tick to change several at once';
      ct.addEventListener('click', function (e) { e.stopPropagation(); });
      cb.addEventListener('change', function () { if (cb.checked) bugSel[i.id] = 1; else delete bugSel[i.id]; renderBugs(); });
      ct.appendChild(cb); tr.appendChild(ct);
    }
    tr.appendChild(idCell(i.id));
    var tm = el('td', fmtShort(i.timeMs), 'nowrap'); tm.title = fmtTime(i.timeMs); tr.appendChild(tm);
    var sv = el('td'); sv.appendChild(sevChip(sevOfIncident(i), !!i.severity)); tr.appendChild(sv);
    var pc = el('td'); pc.appendChild(playerLink(i.name)); tr.appendChild(pc);
    var txt = String(i.reason || '');
    tr.appendChild(el('td', txt.length > 120 ? txt.slice(0, 119) + '…' : txt));
    var s = el('td'); s.appendChild(stChip(i.status || 'new')); tr.appendChild(s);
    function n(c, w) { return c ? c + ' ' + w + (c === 1 ? '' : 's') : ''; }
    tr.appendChild(el('td', [n(i.logs, 'log'), n(i.notes, 'note'), n(i.tickets, 'ticket')].filter(Boolean).join(', '), 'mut'));
    tr.addEventListener('click', function () { openIncident(i.id); });
    return tr;
  });
  box.appendChild(table((canAct ? [''] : []).concat(['ID', 'When', 'Severity', 'Player', 'What they wrote', 'Status', 'Attached']), rows));
  box.appendChild(el('p', list.length + (list.length === 1 ? ' bug report' : ' bug reports') + (list.length > 300 ? ', the newest 300 shown (Export CSV has all)' : '') + '.', 'mut'));
}
['bg-q', 'bg-st', 'bg-range'].forEach(function (i) { $(i).addEventListener(i === 'bg-q' ? 'input' : 'change', renderBugs); });
$('bg-csv').addEventListener('click', function () {
  function q(s) { s = String(s == null ? '' : s); return /[",\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s; }
  var rows = [['ID', 'Time', 'Player', 'Status', 'Severity', 'What they wrote'].join(',')];
  filteredBugs().forEach(function (i) { rows.push([i.code || i.id, new Date(i.timeMs).toISOString(), i.name, i.status || 'new', sevOfIncident(i), i.reason].map(q).join(',')); });
  download('bug-reports.csv', 'text/csv', rows.join('\n') + '\n');
});

// A bug report's own section on its page: the text, where it happened (with teleport) and the pictures the player added.
function renderBugReport(box, resp, j) {
  var sec = el('div', null, 'note bugreport');
  sec.appendChild(el('div', 'What ' + ((j.player && j.player.name) || 'the player') + ' wrote', 'mut'));
  sec.appendChild(el('div', j.reason || '', 'bugtext'));
  var w = j.reportedAt;
  if (w && w.dim) {
    var where = el('div', null, 'actions');
    where.appendChild(el('span', 'Where: ' + dimName(w.dim) + ' ' + Math.round(w.x) + ' ' + Math.round(w.y) + ' ' + Math.round(w.z), 'mut'));
    if (canTeleport) {
      var tp = el('button', 'Teleport there');
      tp.addEventListener('click', function () { post('/api/tp', { dim: w.dim, cx: w.chunkX, cz: w.chunkZ }).then(function (r) { toast(r.message); }, function (e) { toast(e.message, true); }); });
      where.appendChild(tp);
    }
    sec.appendChild(where);
  }
  (resp.images || []).forEach(function (name, n) {
    var holder = el('div', 'Loading picture ' + (n + 1) + '...', 'mut');
    sec.appendChild(holder);
    api('/api/incident/image?id=' + encodeURIComponent(resp.id) + '&name=' + encodeURIComponent(name)).then(function (d) {
      if (!/^image\/(png|jpeg)$/.test(d.type || '')) { holder.textContent = 'Picture ' + (n + 1) + ' has an unknown type.'; return; }
      clear(holder); holder.className = '';
      var img = el('img'); img.alt = 'Picture ' + (n + 1) + ' from the player'; img.className = 'bugshot'; img.src = 'data:' + d.type + ';base64,' + d.data;
      var a = el('a'); a.href = img.src; a.download = 'bug-report-' + (resp.code || resp.id) + '-' + name; a.title = 'Click to save'; a.appendChild(img);
      holder.appendChild(a);
    }, function () { holder.textContent = 'Picture ' + (n + 1) + ' could not be loaded.'; });
  });
  if ((resp.images || []).length) sec.appendChild(el('div', 'Click a picture to save it.', 'mut'));
  box.appendChild(sec);
}
