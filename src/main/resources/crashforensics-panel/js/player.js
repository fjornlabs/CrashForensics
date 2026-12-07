// ---------------------------------------------------------------- Player page
// One player: online now (and what they just did), their incidents and bug reports, mod differences and system.

function openPlayer(name) {
  if (!name) return;
  api('/api/player?name=' + encodeURIComponent(name)).then(function (p) {
    if (openId) closeIncident(true);
    var v = $('incidentView'); renderPlayer(p, v);
    $('views').hidden = true; v.hidden = false; window.scrollTo(0, 0);
  }, function (e) { toast(e.message, true); });
}

// A player's name as a link to their page (plain text for "Server" and unknown names).
function playerLink(name) {
  if (!name || !/^[A-Za-z0-9_]{1,16}$/.test(name)) return el('span', name || '-');
  var b = el('button', name, 'linkish'); b.title = 'Open the player page';
  b.addEventListener('click', function (e) { e.stopPropagation(); openPlayer(name); });
  return b;
}

function renderPlayer(p, box) {
  clear(box);
  var top = el('div', null, 'actions'), back = el('button', '← Back');
  back.addEventListener('click', function () { closeIncident(); });
  top.appendChild(back); box.appendChild(top);
  box.appendChild(el('h2', 'Player: ' + p.name));
  var line = el('div', null, 'sevline');
  line.appendChild(el('span', p.online ? 'online' : 'offline', 'chip ' + (p.online ? 'good' : '')));
  if (p.online && p.sessionMs) line.appendChild(el('span', 'playing for ' + dur(p.sessionMs), 'mut'));
  if (!p.online && p.leftMs) line.appendChild(el('span', 'left ' + sinceText(p.leftMs), 'mut'));
  if (p.uuid) line.appendChild(el('span', p.uuid, 'mut code'));
  box.appendChild(line);

  var name = p.name.toLowerCase();
  var inc = (last.incidents || []).filter(function (i) { return String(i.name || '').toLowerCase() === name; });
  var reps = (last.reports || []).filter(function (i) { return String(i.name || '').toLowerCase() === name; });
  var open = inc.filter(function (i) { return i.status === 'new' || i.status === 'investigating'; }).length;
  var k = el('div', null, 'tiles');
  tile(k, inc.length, 'Incidents', open ? 't-acc' : 't-ok', open ? open + ' open' : 'none open');
  tile(k, reps.length, 'Bug reports', '', reps.length ? 'newest ' + sinceText(reps[0].timeMs) : '');
  var d30 = inc.filter(function (i) { return Date.now() - i.timeMs <= 30 * DAY; }).length;
  tile(k, d30, 'Incidents, 30 days', d30 >= 5 ? 't-high' : '');
  box.appendChild(k);

  if ((p.actions || []).length) renderActions(box, p.actions, false, null, p.online ? 'What they did lately' : 'What they did before leaving');

  h3(box, 'Incidents and bug reports');
  var all = inc.concat(reps).sort(function (a, b) { return b.timeMs - a.timeMs; });
  if (!all.length) para(box, 'Nothing recorded for this player.', 'mut');
  else box.appendChild(table(['ID', 'When', 'Severity', 'Type', 'Status'], all.slice(0, 100).map(function (i) {
    var tr = el('tr', null, 'click');
    tr.appendChild(idCell(i.id));
    tr.appendChild(el('td', fmtShort(i.timeMs), 'nowrap'));
    var sv = el('td'); sv.appendChild(sevChip(sevOfIncident(i), !!i.severity)); tr.appendChild(sv);
    tr.appendChild(el('td', kindName(i.category)));
    var st = el('td'); st.appendChild(stChip(i.status || 'new')); tr.appendChild(st);
    tr.addEventListener('click', function () { openIncident(i.id); });
    return tr;
  })));

  if (p.modDiff) renderModDiff(box, p.modDiff, 'play');
  if (p.session) renderSession(box, p.session);
  if (p.lastKnown) {
    var lk = p.lastKnown;
    h3(box, 'Last place the server saw them');
    para(box, dimName(lk.dim) + ', around X ' + lk.x + ', Y ' + lk.y + ', Z ' + lk.z + ' (' + ago(lk.ageMs) + ' now).');
    if (canTeleport && lk.dim) { var w = el('p'); w.appendChild(tpButton(lk.dim, lk.chunkX, lk.chunkZ)); box.appendChild(w); }
  }
  // admins: delete everything about this player (privacy requests); the name must be typed to confirm
  if (isAdmin && canAct) {
    h3(box, 'Delete this player\'s data');
    para(box, 'Removes all their incidents and bug reports (logs, pictures, notes), their mod list and open log requests. Cannot be undone.', 'mut');
    var row = el('div', null, 'actions'), inp = el('input', null, 'namebox'); inp.placeholder = 'Type ' + p.name + ' to confirm';
    var del = el('button', 'Delete all data');
    del.addEventListener('click', function () {
      if (inp.value.trim() !== p.name) { toast('Type the name ' + p.name + ' exactly to confirm.', true); return; }
      del.disabled = true;
      post('/api/player/delete', { name: p.name }).then(function (r) { toast(r.message); closeIncident(); refresh(); }, function (e) { toast(e.message, true); del.disabled = false; });
    });
    row.appendChild(inp); row.appendChild(del); box.appendChild(row);
  }
  box.hidden = false;
}
