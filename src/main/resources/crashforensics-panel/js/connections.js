// ---- Connections: relations between incidents, reports, health events, the server log, mod and config changes and alerts
function connections() { return (last.suspects && last.suspects.connections) || []; }
var STRENGTH = { high: 'Strong', medium: 'Likely', low: 'Possible' };
function connItem(it) {
  var b = el('button', it.label, 'connitem connitem-' + it.type);
  b.title = { incident: 'Open the incident', report: 'Open the bug report', log: 'Show it in Server log', modchange: 'Open the Mods tab', configchange: 'Open the Mods tab', alert: 'Show the alerts' }[it.type] || '';
  b.addEventListener('click', function () {
    if (it.type === 'incident' || it.type === 'report') openIncident(it.ref);
    else if (it.type === 'log') { showTab('alerts'); var p = (logWatchData && logWatchData.problems || []).filter(function (x) { return x.key === it.ref; })[0]; $('lw-q').value = p ? p.message.slice(0, 40) : ''; $('lw-lv').value = ''; setTimeout(function () { renderLogWatch(); var s = $('logWatch'); if (s && s.scrollIntoView) s.scrollIntoView(); }, 300); }
    else if (it.type === 'modchange' || it.type === 'configchange') showTab('mods');
    else showTab('alerts');
  });
  return b;
}
function connCard(r, here) {
  var c = el('div', null, 'conn conn-' + r.strength);
  var head = el('div', null, 'conn-head');
  head.appendChild(el('span', STRENGTH[r.strength] || r.strength, 'connstr'));
  head.appendChild(el('b', r.title));
  head.appendChild(el('span', sinceText(r.atMs), 'mut'));
  c.appendChild(head);
  c.appendChild(el('div', r.detail, 'mut'));
  var items = el('div', null, 'connitems');
  (r.items || []).forEach(function (it) { if (it.ref !== here) items.appendChild(connItem(it)); });
  c.appendChild(items);
  if (canAct) {
    var dm = el('button', 'Not related', 'connx'); dm.title = 'Hide this connection for good';
    dm.addEventListener('click', function () {
      dm.disabled = true;
      post('/api/connection/dismiss', { id: r.id }).then(function (x) {
        toast(x.message);
        var box = c.parentNode; c.remove();
        if (box && !box.querySelector('.conn')) Array.prototype.forEach.call(box.querySelectorAll('.connhead'), function (n) { n.remove(); });
        last.suspects.connections = connections().filter(function (y) { return y.id !== r.id; });
      }, function (e) { if (e.message !== 'auth') toast(e.message, true); dm.disabled = false; });
    });
    head.appendChild(dm);
  }
  return c;
}
// "Related": other incidents with the same cause (and what fixed them), then everything else that lines up with this
// one in time (alerts, mod and config changes, the server log, health events, bug reports).
function renderRelated(box, similar, id) {
  var mine = id ? connections().filter(function (r) { return (r.items || []).some(function (it) { return it.ref === id; }); }) : [];
  if (!similar.length && !mine.length) return;
  var sec = el('div', null, 'connsec');
  sec.appendChild(el('h3', 'Related (' + (similar.length + mine.length) + ')', 'connhead'));
  if (similar.length) {
    sec.appendChild(el('p', 'Same cause: they share a probable cause, a knock-on effect or a blamed mod.', 'mut connhead'));
    sec.appendChild(similarTable(similar));
  }
  if (mine.length) {
    sec.appendChild(el('p', 'Around the same time' + (canAct ? ' ("Not related" hides one for good):' : ':'), 'mut connhead'));
    mine.slice(0, 10).forEach(function (r) { sec.appendChild(connCard(r, id)); });
  }
  box.appendChild(sec);
}

function similarTable(list) {
  return table(['ID', 'When', 'Who', 'Status', 'In common', 'Fix used there'], list.map(function (s) {
    var tr = el('tr', null, 'click');
    tr.appendChild(idCell(s.id));
    tr.appendChild(el('td', s.time ? fmtShort(Date.parse(s.time)) : '', 'nowrap'));
    tr.appendChild(el('td', incName(s)));
    var st = el('td'); st.appendChild(stChip(s.status || 'new')); tr.appendChild(st);
    var c = el('td'); (s.shared || []).forEach(function (x) { c.appendChild(el('div', x)); }); tr.appendChild(c);
    var f = el('td'); if ((s.fixes || []).length) s.fixes.forEach(function (x) { f.appendChild(el('div', x, 'ok')); }); else f.appendChild(el('span', '-', 'mut')); tr.appendChild(f);
    tr.addEventListener('click', function () { openIncident(s.id); });
    return tr;
  }));
}

// What the health watch saw (category "health"): the value, what is normal, and the last 30 minutes as charts.
function renderHealth(box, hl) {
  h3(box, 'What was unusual');
  para(box, hl.explanation || '');
  kv(box, [['Value', hl.value || ''], ['Normal for this server', hl.normal || '']]);
  if (hl.entitySeries && hl.entitySeries.length >= 2) {
    var ep = el('div', null, 'panel'); ep.appendChild(el('h3', 'How many, every 5 minutes')); var ec = el('div'); ep.appendChild(ec); box.appendChild(ep);
    lineChart(ec, hl.entitySeries, { min: 0, cls: 'l-low', fmt: function (v) { return Math.round(v); } });
  }
  if ((hl.places || []).length) {
    h3(box, 'Where they are');
    box.appendChild(table(['Where', 'How many', 'Nearest player'], hl.places.map(function (p) {
      var tr = el('tr');
      var w = el('td', dimName(hl.dim) + ' ' + p.x + ' ' + p.y + ' ' + p.z); w.appendChild(el('div', 'chunk ' + p.cx + ', ' + p.cz, 'mut')); tr.appendChild(w);
      tr.appendChild(el('td', String(p.count)));
      tr.appendChild(el('td', p.nearestPlayer ? p.nearestPlayer + ' (' + p.distance + ' blocks away)' : 'nobody in this dimension', p.nearestPlayer ? '' : 'mut'));
      return tr;
    })));
    para(box, 'Positions are the average of the entities in that chunk. In game: /tp to it, or /kill @e[type=' + (hl.type || '...') + ',distance=..32] when standing there.', 'mut');
  }
  if (hl.disk) kv(box, [['Free', mb(hl.disk.freeMb) + ' of ' + mb(hl.disk.totalMb)], ['World folder', hl.disk.worldMb !== undefined ? mb(hl.disk.worldMb) : 'not measured']]);
  if ((hl.disconnects || []).length) {
    h3(box, 'Who left');
    box.appendChild(table(['Player', 'Kind of disconnect', ''], hl.disconnects.map(function (d) {
      var tr = el('tr'); tr.appendChild(el('td', d.name)); tr.appendChild(el('td', d.category ? kindName(d.category) : 'no incident recorded', d.category ? '' : 'mut'));
      var td = el('td'); if (d.incident) { var b = el('button', 'Open'); b.addEventListener('click', function () { openIncident(d.incident); }); td.appendChild(b); } tr.appendChild(td);
      return tr;
    })));
  }
  var s = hl.series || [];
  if (s.length >= 2) {
    var grid = el('div', null, 'grid');
    var a = el('div', null, 'panel'); a.appendChild(el('h3', 'TPS, last 30 minutes')); var ca = el('div'); a.appendChild(ca); grid.appendChild(a);
    var b = el('div', null, 'panel'); b.appendChild(el('h3', 'Memory used (MB), last 30 minutes')); var cb = el('div'); b.appendChild(cb); grid.appendChild(b);
    box.appendChild(grid);
    lineChart(ca, s.map(function (r) { return [r[0], r[1]]; }), { min: 0, max: 20, cls: 'l-ok' });
    lineChart(cb, s.map(function (r) { return [r[0], r[2]]; }), { min: 0, max: s[s.length - 1][3] || undefined, cls: 'l-low', fmt: function (v) { return Math.round(v); } });
  }
}

// What a lag spike capture recorded (category "lag").
function renderLag(box, lag) {
  h3(box, 'During the lag');
  para(box, lag.msptAvg + ' ms per tick (about ' + lag.tps + ' TPS) for ' + Math.round((lag.lastedMs || 0) / 1000) + ' s.', 'mut');
  function types(list) { return (list || []).slice(0, 5).map(function (t) { return t.type + ' \u00d7' + t.count; }).join(', '); }
  if ((lag.dimensions || []).length) box.appendChild(table(['Dimension', 'Entities', 'Most common'], lag.dimensions.map(function (d) {
    var tr = el('tr'); tr.appendChild(el('td', dimName(d.dim))); tr.appendChild(el('td', String(d.entities))); tr.appendChild(el('td', types(d.types), 'mut')); return tr;
  })));
  if ((lag.players || []).length) box.appendChild(table(['Player', 'Where', 'Block entities near', 'Entities near', ''], lag.players.map(function (p) {
    var tr = el('tr');
    tr.appendChild(el('td', p.name));
    var w = el('td', dimName(p.dim) + ' ' + p.x + ' ' + p.y + ' ' + p.z); w.appendChild(el('div', 'chunk ' + p.cx + ', ' + p.cz, 'mut')); tr.appendChild(w);
    var be = p.blockEntities || {}, bt = el('td', String(be.totalBlockEntities || 0));
    bt.appendChild(el('div', types(be.types), 'mut'));
    var busiest = (be.chunks || [])[0]; if (busiest) bt.appendChild(el('div', 'busiest chunk ' + busiest.cx + ', ' + busiest.cz + ': ' + busiest.total, 'mut'));
    tr.appendChild(bt);
    var en = p.entitiesNear || {}, et = el('td', String(en.total || 0)); et.appendChild(el('div', types(en.types), 'mut')); tr.appendChild(et);
    var act = el('td', null, 'actions'); if (canTeleport) act.appendChild(tpButton(p.dim, p.cx, p.cz)); tr.appendChild(act);
    return tr;
  })));
}

// The player's game session (parsed from the client companion's session report on the server). Untrusted, so text only.
function renderSession(box, s) {
  h3(box, 'Game session');
  para(box, 'Sent by ' + (s.from || 'the player') + '\'s game. The server cannot check these details.', 'mut');
  (s.warnings || []).forEach(function (w) { para(box, w, 'warn'); });
  kv(box, (s.rows || []).map(function (r) { return [r.label, r.ms ? fmtTime(r.ms) + (r.text.indexOf(' (') > 0 ? r.text.slice(r.text.indexOf(' (')) : '') : r.text]; }));
  var args = s.jvmArgs || [];
  if (args.length) {
    var d = fold('javaargs'); d.appendChild(el('summary', 'Java arguments (' + args.length + ')', 'mut'));
    var pre = el('pre', args.join('\n'), 'note'); d.appendChild(pre); box.appendChild(d);
  }
}

// Mod comparison inside an incident
function renderModDiff(box, d, phase) {
  var failedJoin = phase === 'login' || phase === 'configuration';
  h3(box, failedJoin ? 'Mods compared with the server (this was a failed join)' : 'Mods compared with the server');
  para(box, 'From the mod list this player\'s game sent ' + ago(d.ageMs).replace(' before', ' ago') + ': ' + d.clientMods + ' mod(s) on the client, ' + d.serverMods + ' on the server. The list is what the player\'s game reported at its last start, not what the server checked.', 'mut');
  function tags(title, list, cls, note) {
    if (!list.length) return;
    box.appendChild(el('h4', title + ' (' + list.length + ')'));
    if (note) para(box, note, 'mut');
    var w = el('div'); list.slice(0, 60).forEach(function (m) { w.appendChild(el('span', m, 'modtag ' + cls)); });
    if (list.length > 60) w.appendChild(el('span', '+' + (list.length - 60) + ' more', 'mut'));
    box.appendChild(w);
  }
  if (d.same) para(box, 'The player\'s mods match the server\'s exactly.', 'mut');
  tags('Installed on the server, missing on the client', d.onlyOnServer || [], 'only-s', 'If one of these is required on the client, the server will refuse the join. Server-only mods are fine.');
  tags('Installed on the client, missing on the server', d.onlyOnClient || [], 'only-c', 'Extra client mods are usually harmless unless the server forbids them.');
  if ((d.differentVersion || []).length) {
    box.appendChild(el('h4', 'Different versions (' + d.differentVersion.length + ')'));
    simpleTable(box, ['Mod', 'Server', 'Client'], d.differentVersion.slice(0, 60).map(function (x) { return [x.id, x.server || '-', x.client || '-']; }));
  }
  if ((d.ruleHits || []).length) {
    box.appendChild(el('h4', 'Your mod rules that apply to this player'));
    simpleTable(box, ['Severity', 'Rule', 'What'], d.ruleHits.map(function (x) { return [x.severity, x.rule, x.message]; }));
  }
}
