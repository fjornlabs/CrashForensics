// ---------------------------------------------------------------- Server stats and health

// Line chart: pts = [[t, value]], opts = {min, max, cls, fmt}. Classes only, no inline styles.
function lineChart(box, pts, opts) {
  clear(box);
  if (pts.length < 2) { box.appendChild(el('p', 'Collecting data: one point per minute, so this fills in after a few minutes.', 'mut')); return; }
  var W = 460, H = 130, L = 34, R = 8, T = 8, B = 18;
  var lo = opts.min !== undefined ? opts.min : Infinity, hi = opts.max !== undefined ? opts.max : -Infinity;
  pts.forEach(function (p) { if (opts.min === undefined) lo = Math.min(lo, p[1]); if (opts.max === undefined) hi = Math.max(hi, p[1]); });
  if (hi <= lo) hi = lo + 1;
  var t0 = pts[0][0], t1 = pts[pts.length - 1][0] || t0 + 1;
  function X(t) { return L + (W - L - R) * (t - t0) / Math.max(1, t1 - t0); }
  function Y(v) { return T + (H - T - B) * (1 - (v - lo) / (hi - lo)); }
  var svg = svgEl('svg', { 'class': 'chart', viewBox: '0 0 ' + W + ' ' + H, role: 'img' });
  [0, 0.5, 1].forEach(function (f) {
    var v = lo + (hi - lo) * f, y = Y(v);
    svg.appendChild(svgEl('line', { 'class': 'gl', x1: L, y1: y, x2: W - R, y2: y }));
    svg.appendChild(svgText(L - 4, y + 3, (opts.fmt ? opts.fmt(v) : Math.round(v * 10) / 10), { 'text-anchor': 'end' }));
  });
  // gaps (server off, more than 3 normal steps and 5 minutes without a point) break the line instead of drawing a slope across them
  var steps = []; for (var si = 1; si < pts.length; si++) steps.push(pts[si][0] - pts[si - 1][0]);
  steps.sort(function (x, y) { return x - y; });
  var gap = Math.max(300000, 3 * (steps[Math.floor(steps.length / 2)] || 60000));
  var d = '', a = '', segStart = 0;
  function closeArea(from, to) { a += 'M' + X(pts[from][0]).toFixed(1) + ' ' + Y(lo).toFixed(1) + ' '; for (var q = from; q <= to; q++) a += 'L' + X(pts[q][0]).toFixed(1) + ' ' + Y(pts[q][1]).toFixed(1) + ' '; a += 'L' + X(pts[to][0]).toFixed(1) + ' ' + Y(lo).toFixed(1) + ' Z '; }
  pts.forEach(function (p, i) {
    var brk = i > 0 && p[0] - pts[i - 1][0] > gap;
    if (brk) { closeArea(segStart, i - 1); segStart = i; }
    d += (i === 0 || brk ? 'M' : 'L') + X(p[0]).toFixed(1) + ' ' + Y(p[1]).toFixed(1) + ' ';
  });
  closeArea(segStart, pts.length - 1);
  svg.appendChild(svgEl('path', { 'class': 'area', d: a }));
  var line = svgEl('path', { 'class': 'ln ' + (opts.cls || ''), d: d });
  var tt = svgEl('title'); tt.textContent = 'Latest: ' + (opts.fmt ? opts.fmt(pts[pts.length - 1][1]) : pts[pts.length - 1][1]); line.appendChild(tt);
  svg.appendChild(line);
  svg.appendChild(svgText(L, H - 4, dur(t1 - t0) + ' ago', {}));
  svg.appendChild(svgText(W - R, H - 4, 'now', { 'text-anchor': 'end' }));
  box.appendChild(svg);
}

function renderStats(s) {
  var rows = s.samples || [];
  var now = Date.now();
  var h = $('health'); clear(h);
  var g = s.health || {};
  var head = el('div', null, 'healthhead');
  head.appendChild(el('div', g.grade || '-', 'grade g-' + (g.grade || 'F')));
  var hd = el('div'); hd.appendChild(el('div', (g.label || '') + (g.score !== undefined ? '  (' + g.score + '/100)' : ''))); hd.appendChild(el('div', g.advice || '', 'mut'));
  head.appendChild(hd); h.appendChild(head);
  var ul = el('ul'); (g.reasons || []).forEach(function (r) { ul.appendChild(el('li', r)); }); h.appendChild(ul);
  h.appendChild(el('p', 'Advice only. Nothing here restarts or changes the server.', 'mut'));
  lineChart($('chartTps'), rows.map(function (r) { return [r[0], r[1]]; }), { min: 0, max: 20, cls: 'l-ok' });
  lineChart($('chartMspt'), rows.map(function (r) { return [r[0], r[2]]; }), { min: 0, cls: 'l-med' });
  lineChart($('chartPlayers'), rows.map(function (r) { return [r[0], r[3]]; }), { min: 0, cls: '' });
  lineChart($('chartMem'), rows.map(function (r) { return [r[0], r[4]]; }), { min: 0, max: rows.length ? rows[rows.length - 1][5] : undefined, cls: 'l-low', fmt: function (v) { return Math.round(v); } });
}
function loadStats() {
  return api('/api/stats').then(renderStats, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
