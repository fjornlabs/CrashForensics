// ---------------------------------------------------------------- Insights (Overview): probably fixed, top causes per week
var insights = null, insightsAt = 0;

function loadInsights() {
  if (Date.now() - insightsAt < 60000) { renderInsights(); return; }
  insightsAt = Date.now();
  api('/api/insights').then(function (d) { insights = d; renderInsights(); }, function () {});
}

function renderInsights() {
  var pf = $('probablyFixed'), tr = $('causeTrends'); if (!pf || !tr) return;
  clear(pf); clear(tr);
  var d = insights || {};
  var list = d.probablyFixed || [];
  if (!list.length) pf.appendChild(el('p', insights ? 'Nothing to close: every cause with open incidents happened lately.' : 'Loading...', 'mut'));
  list.slice(0, 6).forEach(function (s) {
    var row = el('div', null, 'pfrow');
    row.appendChild(el('div', s.title));
    row.appendChild(el('div', s.open.length + ' open · last seen ' + sinceText(s.lastSeenMs) + ' · ' + s.why, 'mut'));
    if (canAct) {
      var b = el('button', 'Resolve these ' + s.open.length);
      b.title = 'Sets the ' + s.open.length + ' open incidents with this cause to Resolved';
      confirmClick(b, 'Click again to resolve ' + s.open.length, function () {
        post('/api/incidents/bulk', { ids: s.open, action: 'status', status: 'resolved' }).then(function (r) { toast(r.message); insightsAt = 0; refresh(); }, function (e) { toast(e.message, true); });
      });
      row.appendChild(b);
    }
    pf.appendChild(row);
  });
  var t = d.trends || {}, causes = t.causes || [], weeks = t.weeks || [];
  if (!causes.length) { tr.appendChild(el('p', insights ? 'No causes found in the last 8 weeks.' : 'Loading...', 'mut')); return; }
  var max = 1; causes.forEach(function (c) { c.counts.forEach(function (n) { if (n > max) max = n; }); });
  var tbl = el('table', null, 'trend');
  var head = el('tr'); head.appendChild(el('th', 'Cause'));
  weeks.forEach(function (w, i) { head.appendChild(el('th', i === weeks.length - 1 ? 'this wk' : fmtShort(w).replace(/,.*$/, ''), 'mut')); });
  tbl.appendChild(head);
  causes.forEach(function (c) {
    var row = el('tr');
    var name = el('td', c.title); name.title = c.key; row.appendChild(name);
    c.counts.forEach(function (n) {
      var cell = el('td'), bar = el('div', null, 'tbar');
      bar.style.height = Math.max(n ? 4 : 1, Math.round(28 * n / max)) + 'px';
      if (!n) bar.className = 'tbar zero';
      cell.title = n + ' incident' + (n === 1 ? '' : 's');
      cell.appendChild(bar); cell.appendChild(el('div', n ? String(n) : '', 'tnum'));
      row.appendChild(cell);
    });
    tbl.appendChild(row);
  });
  tr.appendChild(tbl);
}
