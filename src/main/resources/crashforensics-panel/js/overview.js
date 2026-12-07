var overviewModsAsked = false;
// ---------------------------------------------------------------- Overview

function tile(box, n, label, cls, sub) {
  var t = el('div', null, 'tile ' + (cls || ''));
  t.appendChild(el('div', n, 'n')); t.appendChild(el('div', label, 'l'));
  if (sub) t.appendChild(typeof sub === 'string' ? el('div', sub, 's') : sub);
  box.appendChild(t);
}
// Short date and time for lists: "10:16" today, "Nov 21, 22:19" otherwise.
function fmtShort(ms) {
  var d = new Date(ms), now = new Date();
  try {
    if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    return d.toLocaleString([], { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
  } catch (e) { return fmtTime(ms); }
}
// Compact length of time: "40 s", "12 min", "5 h", "3 d 4 h".
function span(ms) {
  var m = Math.floor(Math.max(0, ms) / 60000);
  if (m < 1) return Math.round(Math.max(0, ms) / 1000) + ' s';
  if (m < 60) return m + ' min';
  var h = Math.floor(m / 60);
  if (h < 48) return h + ' h' + (h < 10 && m % 60 ? ' ' + (m % 60) + ' min' : '');
  return Math.floor(h / 24) + ' d' + (h % 24 ? ' ' + (h % 24) + ' h' : '');
}
// Incident IDs (CF-XXXXXX) by folder name, from the incident list; the folder name if it is not in the list any more.
var codeMap = {};
function codeOf(id) { return codeMap[id] || id; }
function idCell(id) { var td = el('td', codeOf(id), 'code nowrap'); td.title = id; return td; }
function mb(n) { return n >= 1024 ? (Math.round(n / 102.4) / 10) + ' GB' : n + ' MB'; }
function sinceText(ms) { return span(Date.now() - ms) + ' ago'; }

// Dismiss (comes back when it gets worse) and Delete (hidden until restored) for one alert.
function alertActions(act, key, comesBack) {
  if (!canAct) return;
  var dis = el('button', 'Dismiss');
  dis.title = 'Hide this alert. It comes back if ' + comesBack + '.';
  dis.addEventListener('click', function () {
    post('/api/suspect/dismiss', key).then(function (r) { toast(r.message); refresh(); }, function (e) { toast(e.message, true); });
  });
  var del = el('button', 'Delete');
  del.title = 'Remove this alert completely. It does not come back, even if it gets worse.';
  confirmClick(del, 'Click again to delete', function () {
    var k = {}; Object.keys(key).forEach(function (x) { k[x] = key[x]; }); k['delete'] = true;
    post('/api/suspect/dismiss', k).then(function (r) { toast(r.message); refresh(); }, function (e) { toast(e.message, true); });
  });
  act.appendChild(dis); act.appendChild(del);
}

function spikeBanner(box) {
  var s = last.suspects && last.suspects.spike;
  if (!s) return;
  var wrap = el('div', null, 'spike');
  wrap.appendChild(el('span', 'Crash spike: ' + s.lastHour + ' incidents in the last hour, normally about ' + s.normalPerHour + ' per hour' + (s.factor > 0 ? ' (' + s.factor + '\u00d7)' : '') + '. ' + s.players + ' player(s)' + (s.serverCrashes ? ', ' + s.serverCrashes + ' server crash(es)' : '') + '.  '));
  var act = el('span', null, 'actions');
  alertActions(act, { kind: 'spike', dim: 'spike:current', cx: 0, cz: 0 }, 'the hour gets worse (Delete hides it until this spike is over)');
  wrap.appendChild(act);
  box.appendChild(wrap);
}
function renderOverview() {
  var now = Date.now(), inc = last.incidents;
  var sb = $('spikeOverview'); if (sb) { clear(sb); spikeBanner(sb); }
  var open = inc.filter(function (i) { return i.status === 'new' || i.status === 'investigating'; });
  var n24 = inc.filter(function (i) { return now - i.timeMs <= DAY; }).length;
  var w7 = inc.filter(function (i) { return now - i.timeMs <= 7 * DAY; });
  var pl7 = {}; w7.forEach(function (i) { if (i.name) pl7[i.name] = 1; });
  var alerts = activeAlerts().concat(modAlerts().map(function (m) { return { mod: m, sev: m.sev || 'medium' }; }), systemAlerts().map(function (s) { return { sys: s, sev: s.sev }; }));
  alerts.sort(function (a, b) { return SEVN[a.sev] - SEVN[b.sev]; });
  var crit = alerts.filter(function (a) { return a.sev === 'critical' || a.sev === 'high'; }).length;
  var k = $('kpis'); clear(k);
  var openRank = open.map(function (i) { return { i: i, sev: sevOfIncident(i) }; });
  var urgent = openRank.filter(function (x) { return x.sev === 'critical' || x.sev === 'high'; }).length;
  var prev7 = inc.filter(function (i) { return now - i.timeMs > 7 * DAY && now - i.timeMs <= 14 * DAY; }).length;
  var trend = el('div', null, 's');
  if (prev7 || w7.length) {
    var diff = w7.length - prev7;
    trend.appendChild(document.createTextNode('week before: ' + prev7));
    if (diff) trend.appendChild(el('span', (diff > 0 ? '\u2191 ' : '\u2193 ') + Math.abs(diff), 'trend ' + (diff > 0 ? 'up' : 'down')));
  }
  tile(k, open.length, 'Open incidents', open.length ? 't-acc' : 't-ok', urgent ? urgent + ' high or critical' : 'none high or critical');
  tile(k, alerts.length, 'Active alerts', crit ? 't-crit' : alerts.length ? 't-med' : 't-ok', crit ? crit + ' high or critical' : '');
  tile(k, n24, 'Incidents, 24 h', n24 ? 't-high' : 't-ok');
  tile(k, w7.length, 'Incidents, 7 days', '', trend);
  tile(k, Object.keys(pl7).length, 'Players affected, 7 days', '');
  var ob = (last.reports || []).filter(function (i) { return i.status === 'new' || i.status === 'investigating'; });
  if ((last.reports || []).length) tile(k, ob.length, 'Open bug reports', ob.length ? 't-acc' : 't-ok', ob.length ? 'newest ' + sinceText(ob[0].timeMs) : 'all answered');
  var lastCrash = inc.filter(function (i) { return i.category === 'server'; })[0];
  tile(k, lastCrash ? span(now - lastCrash.timeMs) : 'none', 'Since server crash', lastCrash && now - lastCrash.timeMs < DAY ? 't-high' : 't-ok', lastCrash ? fmtShort(lastCrash.timeMs) : 'in the kept incidents');

  // Server now: live values from the last second, and what happened to the server lately
  var lv = last.live || {}, sn = $('serverNow'); clear(sn);
  function nowRow(label, value, cls) { var r = el('div', null, 'nowrow'); r.appendChild(el('span', label, 'mut')); r.appendChild(el('span', value, 'v ' + (cls || ''))); sn.appendChild(r); }
  if (lv.msptAvg !== undefined) {
    var tpsNow = lv.msptAvg <= 50 ? 20 : Math.round(1000 / lv.msptAvg * 10) / 10;
    nowRow('TPS', tpsNow + '  (' + lv.msptAvg + ' ms per tick)', tpsNow < 15 ? 'err' : tpsNow < 19 ? 'warn' : 'ok');
    nowRow('Players online', String((lv.players || []).length) + ((lv.players || []).length ? ': ' + lv.players.slice(0, 6).join(', ') + (lv.players.length > 6 ? ', ...' : '') : ''));
    if (lv.memMaxMb) { var mp = Math.round(100 * lv.memUsedMb / lv.memMaxMb); nowRow('Memory', lv.memUsedMb + ' / ' + lv.memMaxMb + ' MB (' + mp + '%)', mp >= 90 ? 'err' : mp >= 75 ? 'warn' : ''); }
    if (lv.startedMs) nowRow('Running for', span(now - lv.startedMs) + ' (since ' + fmtShort(lv.startedMs) + ')');
  } else nowRow('Server', 'no live data yet');
  var si = last.serverInfo || {};
  if (si.disk) { var fp = si.disk.totalMb ? Math.round(100 * si.disk.freeMb / si.disk.totalMb) : 100; nowRow('Disk', mb(si.disk.freeMb) + ' free of ' + mb(si.disk.totalMb) + (si.disk.worldMb !== undefined ? ', world ' + mb(si.disk.worldMb) : ''), fp < 5 ? 'err' : fp < 10 ? 'warn' : ''); }
  var st = (si.startups && si.startups.starts) || [];
  if (st.length) { var ls = st[st.length - 1], tot = ls.loadMs + ls.worldMs; nowRow('Last start took', span(tot) + (si.startups.usualMs ? ' (usually ' + span(si.startups.usualMs) + ')' : ''), si.startups.usualMs && tot > si.startups.usualMs * 1.5 ? 'warn' : ''); }
  var lastBad = inc.filter(function (i) { return i.category === 'lag' || i.category === 'health'; })[0];
  nowRow('Last lag or health problem', lastBad ? sinceText(lastBad.timeMs) : 'none recorded');
  var rt = si.runtime, sk = si.spark || {}, spl = sk.live || {};
  if (spl.tps1m !== undefined) nowRow('TPS (spark)', [['1 min', spl.tps1m], ['5 min', spl.tps5m], ['15 min', spl.tps15m]].filter(function (x) { return x[1] !== undefined; }).map(function (x) { return x[0] + ' ' + (Math.round(x[1] * 10) / 10); }).join(' · '), spl.tps1m < 15 ? 'err' : spl.tps1m < 19 ? 'warn' : 'ok');
  if (rt) {
    if (rt.cpuProcess !== undefined) nowRow('CPU', rt.cpuProcess + '% server' + (rt.cpuSystem !== undefined ? ', ' + rt.cpuSystem + '% whole machine' : ''), rt.cpuProcess >= 90 ? 'err' : rt.cpuProcess >= 70 ? 'warn' : '');
    if (rt.msptP95 !== undefined) nowRow('Slowest ticks', 'slowest 5% took ' + rt.msptP95 + ' ms' + (rt.msptMax !== undefined ? ', worst ' + rt.msptMax + ' ms' : ''), rt.msptP95 >= 100 ? 'err' : rt.msptP95 >= 50 ? 'warn' : '');
    var gcShare = Math.round(rt.gcMs2min / 1200);
    nowRow('Memory clean-up (GC)', rt.gcCount2min + ' in the last 2 min, ' + (rt.gcMs2min >= 1000 ? (Math.round(rt.gcMs2min / 100) / 10) + ' s' : rt.gcMs2min + ' ms') + ' in total', gcShare >= 15 ? 'err' : gcShare >= 5 ? 'warn' : '');
  }
  sparkRow(sn, sk);

  // Needs attention: open incidents, most severe first
  var at = $('attention'); clear(at);
  openRank.sort(function (x, y) { return SEVN[x.sev] - SEVN[y.sev] || y.i.timeMs - x.i.timeMs; });
  if (!openRank.length) at.appendChild(el('p', 'Nothing open. Every incident is resolved or marked as a false positive.', 'mut'));
  else {
    at.appendChild(table(['ID', 'Severity', 'Who', 'Type', 'When', 'Status'], openRank.slice(0, 6).map(function (x) {
      var i = x.i, tr = el('tr', null, 'click');
      tr.appendChild(idCell(i.id));
      var s1 = el('td'); s1.appendChild(sevChip(x.sev, !!x.i.severity)); tr.appendChild(s1);
      tr.appendChild(el('td', incName(i))); tr.appendChild(el('td', kindName(i.category))); tr.appendChild(el('td', sinceText(i.timeMs), 'mut'));
      var s2 = el('td'); s2.appendChild(stChip(i.status)); tr.appendChild(s2);
      tr.addEventListener('click', function () { openIncident(i.id); });
      return tr;
    })));
    if (openRank.length > 6) { var more = el('p', null, 'mut'); var lk = el('button', 'Show all ' + openRank.length + ' open incidents'); lk.addEventListener('click', function () { $('ev-status').value = 'open'; showTab('events'); renderEvents(); }); more.appendChild(lk); at.appendChild(more); }
  }

  loadDigest(false);

  // Last mod change and what it did to the incident rate
  loadInsights();
  var mcBox = $('lastModChange'); clear(mcBox);
  var mc = last.modChange;
  if (!mc) mcBox.appendChild(el('p', 'No mod changes recorded yet.', 'mut'));
  else {
    mcBox.appendChild(el('div', fmtShort(mc.atMs) + ' (' + sinceText(mc.atMs) + ')', 'mut'));
    (mc.changes || []).slice(0, 4).forEach(function (x) {
      mcBox.appendChild(modChangeLine(x));
      var s = x.to ? stabilityOf(x.mod) : null;   // the streak of the new version, when crashes ever blamed this mod
      if (s && s.version === x.to) mcBox.appendChild(el('div', streakText(s), s.blamedOnThisVersion ? 'warn' : 'ok'));
    });
    if (!modsData && !overviewModsAsked) { overviewModsAsked = true; api('/api/mods').then(function (d) { modsData = d; renderOverview(); }, function () {}); }
    if ((mc.changes || []).length > 4) mcBox.appendChild(el('div', '+' + (mc.changes.length - 4) + ' more (Mods tab)', 'mut'));
    mcBox.appendChild(el('div', 'Incidents per day: before ' + rateText(mc.before) + ', after ' + rateText(mc.after), 'mut'));
  }

  var days = [];
  var startDay = new Date(); startDay.setHours(0, 0, 0, 0);
  for (var d = 13; d >= 0; d--) {
    var from = startDay.getTime() - d * DAY, to = from + DAY;
    var c = inc.filter(function (i) { return i.timeMs >= from && i.timeMs < to; }).length;
    var dt = new Date(from);
    days.push({ label: (dt.getMonth() + 1) + '/' + dt.getDate(), value: c, tip: dt.toLocaleDateString() + ': ' + c + ' incident(s)' });
  }
  barChart($('chartDays'), days);

  var kinds = {};
  inc.filter(function (i) { return now - i.timeMs <= 30 * DAY; }).forEach(function (i) { kinds[i.category] = (kinds[i.category] || 0) + 1; });
  hbarChart($('chartKinds'), Object.keys(kinds).map(function (c2) { return { label: kindName(c2), value: kinds[c2], cls: c2 === 'timeout' ? 'b-med' : (c2 === 'other' ? 'b-low' : 'b-high') }; }).sort(function (a, b) { return b.value - a.value; }));

  var ta = $('topAlerts'); clear(ta);
  if (!alerts.length) ta.appendChild(el('p', 'No active alerts.', 'mut'));
  else ta.appendChild(table(['Severity', 'Where', 'Who'], alerts.slice(0, 5).map(function (a) {
    var tr = el('tr', null, 'click'), s = el('td'); s.appendChild(sevChip(a.sev)); tr.appendChild(s);
    if (a.sys) {
      tr.appendChild(el('td', (SYS_NAMES[a.sys.dimension] || a.sys.dimension) + ': ' + a.sys.group));
      tr.appendChild(el('td', a.sys.players + ' players'));
    } else if (a.mod) {
      tr.appendChild(el('td', 'Mod ' + a.mod.mod + (a.mod.kind === 'blamed' ? ' (named as cause)' : ' (mod difference)')));
      tr.appendChild(el('td', a.mod.kind === 'blamed' ? (a.mod.count + ' incidents') : (a.mod.count + ' players')));
    } else {
      tr.appendChild(el('td', dimName(a.p.dim) + ' chunk ' + a.p.cx + ', ' + a.p.cz));
      tr.appendChild(el('td', a.repeat ? (a.p.incidents + ' incidents') : (a.p.players + ' players')));
    }
    tr.addEventListener('click', function () { showTab('alerts'); });
    return tr;
  })));

  var pc = {};
  inc.filter(function (i) { return now - i.timeMs <= 30 * DAY; }).forEach(function (i) { if (i.name) pc[i.name] = (pc[i.name] || 0) + 1; });
  var tp = $('topPlayers'); clear(tp);
  var pn = Object.keys(pc).sort(function (a, b) { return pc[b] - pc[a]; }).slice(0, 5);
  if (!pn.length) tp.appendChild(el('p', 'Nothing yet.', 'mut'));
  else tp.appendChild(table(['Player', 'Incidents'], pn.map(function (n) {
    var tr = el('tr'), td = el('td'); td.appendChild(playerLink(n)); tr.appendChild(td); tr.appendChild(el('td', String(pc[n]))); return tr;
  })));

}
