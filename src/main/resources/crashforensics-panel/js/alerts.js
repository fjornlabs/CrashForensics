// ---------------------------------------------------------------- Alerts

function alertTable(box, list) {
  var rows = list.slice(0, 40).map(function (a) {
    var p = a.p, repeat = a.repeat;
    var tr = el('tr');
    var sv = el('td'); sv.appendChild(sevChip(a.sev)); tr.appendChild(sv);
    var where = el('td');
    where.appendChild(document.createTextNode(dimName(p.dim) + '  chunk ' + p.cx + ', ' + p.cz));
    where.appendChild(el('div', 'around block ' + p.blockX + ', ' + p.blockZ, 'mut'));
    if (p.crashReports) {
      var ty = (p.crashReportTypes || []).map(function (t) { return t.type + ' (' + t.kind + (t.count > 1 ? ', ' + t.count + '\u00d7' : '') + ')'; }).join(', ');
      where.appendChild(el('div', (p.fromCrashReports ? 'Only from crash reports: ' : 'Crash reports confirm it: ') + p.crashReports + ' report(s) name ' + ty + ' at ' + p.crashBlockX + ' ' + p.crashBlockY + ' ' + p.crashBlockZ, 'warn'));
    }
    tr.appendChild(where);
    var pl = el('td', repeat ? (p.incidents + ' crashes of one player') : (p.players + ' different players'));
    pl.appendChild(el('div', (p.playerNames || []).slice(0, 8).join(', '), 'mut'));
    tr.appendChild(pl);
    var be = el('td');
    (p.blockEntitiesHere || []).slice(0, 6).forEach(function (b2) { be.appendChild(el('div', b2.type + ' \u00d7' + b2.count)); });
    tr.appendChild(be);
    var notes = el('td');
    if (p.popularArea) notes.appendChild(el('div', 'Busy area: many players pass here anyway, so it may be a coincidence.', 'warn'));
    if (p.plotLike) notes.appendChild(el('div', 'The coordinates look like a Sable plot, not a real place in the world.', 'warn'));
    if (!repeat && p.excessPlayers !== undefined && p.excessPlayers > 0) notes.appendChild(el('div', 'About ' + p.excessPlayers + ' more player(s) than chance would explain.', 'mut'));
    tr.appendChild(notes);
    var act = el('td', null, 'actions');
    var cmd = '/execute in ' + p.dim + ' run tp @s ' + p.blockX + ' ~ ' + p.blockZ;
    var copy = el('button', 'Copy tp command');
    copy.addEventListener('click', function () { copyText(cmd); });
    act.appendChild(copy);
    if (canTeleport) act.appendChild(tpButton(p.dim, p.cx, p.cz));
    if (canAct) {
      alertActions(act, { kind: repeat ? 'repeat' : 'suspect', dim: p.dim, cx: p.cx, cz: p.cz }, 'more ' + (repeat ? 'incidents' : 'players') + ' are affected');
    }
    tr.appendChild(act);
    return tr;
  });
  box.appendChild(table(['Severity', 'Where', 'Who', 'Block entities there', 'Notes', ''], rows));
}

// ---- Server log watch (Alerts tab)
var logWatchData = null;
function loadLogWatch() {
  api('/api/logwatch').then(function (d) { logWatchData = d; renderLogWatch(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
function renderLogWatch() {
  var box = $('logWatch'); if (!box) return; clear(box);
  var d = logWatchData || {};
  if (!d.enabled) { box.appendChild(el('p', 'The server log watch is off (Settings, Watching the running server, serverLog).', 'mut')); if (!(d.problems || []).length) return; }
  var q = ($('lw-q').value || '').trim().toLowerCase(), lv = $('lw-lv').value;
  var list = (d.problems || []).filter(function (p) {
    if (lv === 'muted' ? !p.mutedAtMs : (lv !== '' && p.mutedAtMs)) return false;
    if (lv === 'ERROR' && p.level === 'WARN') return false;
    if (lv === 'rule' && !p.ruleTitle) return false;
    return !q || (p.message + ' ' + p.logger + ' ' + (p.ruleTitle || '')).toLowerCase().indexOf(q) >= 0;
  });
  if (!list.length) { box.appendChild(el('p', (d.problems || []).length ? 'Nothing matches.' : 'No errors or warnings since the watch started. Problems show up here within a minute.', 'mut')); return; }
  list.slice(0, 100).forEach(function (p) {
    var card = el('div', null, 'logprob' + (p.mutedAtMs ? ' muted' : ''));
    var head = el('div', null, 'logprob-head');
    head.appendChild(el('span', p.level, 'lvl lvl-' + p.level.toLowerCase()));
    if (p.ruleTitle) { head.appendChild(sevChip(p.severity === 'error' ? 'high' : p.severity === 'warn' ? 'medium' : p.severity === 'info' ? 'low' : p.severity)); head.appendChild(el('b', p.ruleTitle)); }
    else head.appendChild(el('b', p.logger));
    head.appendChild(el('span', p.count + '× · ' + p.lastHour + ' in the last hour · last ' + sinceText(p.lastMs) + ' · first ' + fmtShort(p.firstMs) + (p.mutedAtMs ? ' · muted' : ''), 'mut'));
    card.appendChild(head);
    card.appendChild(el('div', p.message, 'code logmsg'));
    if (p.ruleTitle && p.logger) card.appendChild(el('div', 'From ' + p.logger + (p.thread ? ' (' + p.thread + ')' : ''), 'mut'));
    if (p.action) card.appendChild(el('div', 'What to do: ' + p.action));
    if (p.stack) { var st = fold('logstack:' + p.key, 'note', false); st.appendChild(el('summary', 'Exception', 'mut')); st.appendChild(el('pre', p.stack, 'code')); card.appendChild(st); }
    if (canAct) {
      var a = el('div', null, 'actions');
      var mu = el('button', p.mutedAtMs ? 'Unmute' : 'Mute');
      mu.addEventListener('click', function () { logWatchAct(p.key, p.mutedAtMs ? 'unmute' : 'mute'); });
      var dl = el('button', 'Delete');
      confirmClick(dl, 'Click again to delete', function () { logWatchAct(p.key, 'delete'); });
      a.appendChild(mu); a.appendChild(dl); card.appendChild(a);
    }
    box.appendChild(card);
  });
  if (list.length > 100) box.appendChild(el('p', 'Showing 100 of ' + list.length + '. Search to narrow it down.', 'mut'));
  if (d.dropped) box.appendChild(el('p', d.dropped + ' log lines were skipped because too many came at once.', 'mut'));
}
function logWatchAct(key, action) {
  post('/api/logwatch/change', { key: key, action: action }).then(function (r) { logWatchData = r; renderLogWatch(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}

function renderAlerts() {
  var box = $('suspects'); clear(box);
  spikeBanner(box);
  var sevF = $('al-sev').value;
  var all = activeAlerts();
  var list = sevF ? all.filter(function (a) { return a.sev === sevF; }) : all;
  h3(box, 'Places');
  if (!list.length) box.appendChild(el('p', all.length ? 'No alert has that severity.' : 'No place alerts. A place is flagged when several players crash near it, or one player crashes there 3 times.', 'mut'));
  else alertTable(box, list);
  if (canTeleport && list.length) box.appendChild(el('p', 'Teleport runs as you, with your own permissions.', 'mut'));
  var sm = last.suspects.summary || {};
  if (sm.incidentsInWindow !== undefined) para(box, 'From ' + sm.incidentsInWindow + ' incidents in the last ' + sm.windowDays + ' days' + (sm.incidentsWithoutTrail ? ' (' + sm.incidentsWithoutTrail + ' without a position).' : '.'), 'mut');
  var mAll = modAlerts(), mList = sevF ? mAll.filter(function (m) { return m.sev === sevF; }) : mAll;
  h3(box, 'Mods');
  if (!mList.length) box.appendChild(el('p', mAll.length ? 'No mod alert has that severity.' : 'No mod alerts. A mod is flagged when logs blame it in several incidents, or several players crash with a different version.', 'mut'));
  else modAlertTable(box, mList);
  renderSystemAlerts(box, sevF);
  // Dismissed alerts: at the very bottom of the tab, folded.
  var dbox = $('dismissedBox'); clear(dbox);
  var dm = last.dismissed || [];
  if (dm.length) {
    var det = fold('dismissed-alerts', 'note');
    det.appendChild(el('summary', 'Dismissed alerts (' + dm.length + ')'));
    para(det, 'Hidden from the lists above and from Discord. A dismissed alert comes back by itself if it gets worse (more players, or more incidents) than when it was dismissed.', 'mut');
    det.appendChild(table(['Alert', 'Kind', 'When dismissed', 'Dismissed by', ''], dm.map(function (d) {
      var tr = el('tr');
      var isMod = d.kind === 'mod', isSys = d.kind === 'system', isSpike = d.kind === 'spike';
      tr.appendChild(el('td', isSys || isSpike ? d.label : isMod ? 'mod ' + d.mod : dimName(d.dim) + '  chunk ' + d.cx + ', ' + d.cz));
      var kind = el('td', isSpike ? 'crash spike' : isSys ? 'player systems' : isMod ? (d.modKind === 'blamed' ? 'mod named as cause' : 'mod difference') : (d.kind === 'repeat' ? 'repeat spot' : 'shared chunk'));
      tr.appendChild(kind);
      var unit = isSys || isSpike ? ' incidents' : isMod ? (d.modKind === 'blamed' ? ' incidents' : ' players') : (d.kind === 'repeat' ? ' incidents' : ' players');
      tr.appendChild(el('td', d.count + unit + (d.now !== undefined ? ' (now ' + d.now + ')' : '')));
      tr.appendChild(el('td', d.by + ', ' + fmtTime(d.atMs)));
      var act = el('td', null, 'actions');
      if (canAct) {
        var rb = el('button', 'Restore');
        rb.addEventListener('click', function () {
          post('/api/suspect/restore', { kind: d.kind, dim: d.dim, cx: d.cx, cz: d.cz })
            .then(function (r) { toast(r.message); refresh(); }, function (e) { toast(e.message, true); });
        });
        var db = el('button', 'Delete');
        db.title = 'Remove this alert completely. It does not come back, even if it gets worse.';
        confirmClick(db, 'Click again to delete', function () {
          post('/api/suspect/dismiss', { kind: d.kind, dim: d.dim, cx: d.cx, cz: d.cz, 'delete': true })
            .then(function (r) { toast(r.message); refresh(); }, function (e) { toast(e.message, true); });
        });
        act.appendChild(rb); act.appendChild(db);
      }
      tr.appendChild(act);
      return tr;
    })));
    dbox.appendChild(det);
  }
}

function renderTypes() {
  var box = $('types'); clear(box);
  var types = (last.suspects && last.suspects.blockEntityTypes) || [];
  if (!types.length) { box.appendChild(el('p', 'Nothing yet: this needs incidents with a recorded position.', 'mut')); return; }
  var rows = types.slice(0, 15).map(function (r) {
    var tr = el('tr');
    [r.type, r.players, r.incidents, r.avgCountNearby, r.lift !== undefined ? r.lift + '\u00d7' : 'not enough normal-play samples yet'].forEach(function (v) { tr.appendChild(el('td', v)); });
    return tr;
  });
  box.appendChild(table(['Block entity', 'Players', 'Incidents', 'Usually nearby', 'More common than in normal play'], rows));
}
