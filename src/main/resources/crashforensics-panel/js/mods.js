// ---------------------------------------------------------------- Mods

var modsData = null;
function rateText(r) {
  if (!r || r.perDay < 0) return 'too short to say';
  return r.perDay + ' / day (' + r.incidents + ' in ' + r.days + ' d' + (r.serverCrashes ? ', ' + r.serverCrashes + ' server crash' + (r.serverCrashes > 1 ? 'es' : '') : '') + ')';
}
// One changed mod: what changed, a link to the new version's changelog (Modrinth) or the mod's homepage, and the
// changelog text folded underneath.
// The crash-free streak of a mod's current version, as short text ("9 days, none blamed" / "2 crashes, last 3 d ago").
function streakText(s) {
  if (!s) return '';
  return s.blamedOnThisVersion ? s.blamedOnThisVersion + ' crash' + (s.blamedOnThisVersion === 1 ? '' : 'es') + ' on this version, clean for ' + span(s.cleanMs)
    : 'no crash blamed on this version (' + span(s.cleanMs) + ')';
}
function stabilityOf(mod) {
  return ((modsData && modsData.stability) || []).filter(function (s) { return s.mod === mod; })[0];
}
function renderStability(d) {
  var box = $('modStability'); if (!box) return; clear(box);
  var list = (d.stability || []).slice().sort(function (a, b) { return b.blamedOnThisVersion - a.blamedOnThisVersion || a.cleanMs - b.cleanMs; });
  if (!list.length) { box.appendChild(el('p', 'No crash has blamed a server mod yet.', 'mut')); return; }
  box.appendChild(table(['Mod', 'Version', 'On this version since', 'Crashes blamed', 'Crash-free for'], list.map(function (s) {
    var tr = el('tr');
    tr.appendChild(el('td', s.mod, 'code'));
    tr.appendChild(el('td', s.version, 'code'));
    tr.appendChild(el('td', s.sinceMs ? fmtShort(s.sinceMs) : 'the first start', 'nowrap'));
    tr.appendChild(el('td', s.blamedOnThisVersion + ' on this version, ' + s.blamedTotal + ' in total', s.blamedOnThisVersion ? 'warn' : 'mut'));
    tr.appendChild(el('td', span(s.cleanMs), s.blamedOnThisVersion ? '' : 'ok'));
    return tr;
  })));
}
function modChangeLine(x) {
  var d = el('div');
  var row = el('div', null, 'modchange');
  row.appendChild(el('span', x.kind === 'updated' ? x.mod + ' ' + x.from + ' \u2192 ' + x.to : (x.kind === 'added' ? '+ ' + x.mod + ' ' + (x.to || '') : '\u2212 ' + x.mod + ' ' + (x.from || '')), 'code'));
  var info = x.info;
  if (info && /^https?:\/\//.test(info.link || '')) {
    var hosted = info.source === 'modrinth' || info.source === 'curseforge', site = info.source === 'curseforge' ? 'CurseForge' : 'Modrinth';
    var a = el('a', hosted ? 'changelog' : 'homepage'); a.href = info.link; a.target = '_blank'; a.rel = 'noopener noreferrer';
    a.title = hosted ? 'This version on ' + site + (info.versionName ? ' (' + info.versionName + ')' : '') : 'The mod\'s own page (not on Modrinth or CurseForge)';
    row.appendChild(a);
    if (info.versionsLink && MODSITE.test(info.versionsLink)) { var all = el('a', 'all versions'); all.href = info.versionsLink; all.target = '_blank'; all.rel = 'noopener noreferrer'; row.appendChild(all); }
  }
  d.appendChild(row);
  if (info && info.changelog) {
    var det = el('details', null, 'changelog'); det.appendChild(el('summary', 'What changed in ' + (info.versionName || x.to || 'this version'), 'mut'));
    det.appendChild(el('div', info.changelog, 'changelog-text'));
    d.appendChild(det);
  }
  return d;
}
function renderModHistory(d) {
  var box = $('modHistory'); if (!box) return; clear(box);
  var h = (d && d.history) || [];
  if (!h.length) { box.appendChild(el('p', 'No changes yet. The first start recorded the current list; changes appear after the next update.', 'mut')); return; }
  box.appendChild(table(['When', 'Changes', 'Before', 'After', '', ''], h.slice(0, 50).map(function (e) {
    var tr = el('tr');
    tr.appendChild(el('td', fmtTime(e.atMs)));
    var c = el('td');
    (e.changes || []).slice(0, 12).forEach(function (x) { c.appendChild(modChangeLine(x)); });
    if ((e.changes || []).length > 12) c.appendChild(el('div', '+' + (e.changes.length - 12) + ' more', 'mut'));
    tr.appendChild(c);
    tr.appendChild(el('td', rateText(e.before)));
    tr.appendChild(el('td', rateText(e.after)));
    var b = e.before || {}, a = e.after || {}, flag = el('td');
    if (b.perDay >= 0 && a.perDay >= 0 && a.incidents >= 3 && a.perDay >= Math.max(1, b.perDay * 2)) flag.appendChild(el('span', 'crashes went up', 'warn'));
    else if (b.perDay > 0 && a.perDay >= 0 && b.incidents >= 3 && a.perDay <= b.perDay / 2) flag.appendChild(el('span', 'crashes went down', 'ok'));
    tr.appendChild(flag);
    tr.appendChild(historyDelete('mods', e.atMs));
    return tr;
  })));
}
// Delete one change from the mod or config history for good (two clicks).
function historyDelete(kind, atMs) {
  var td = el('td', null, 'actions');
  if (!canAct) return td;
  var b = el('button', 'Delete');
  b.title = 'Remove this change from the history (it is not tracked any more)';
  confirmClick(b, 'Click again to delete', function () {
    post('/api/history/delete', { kind: kind, atMs: atMs }).then(function (r) { toast(r.message); modsData = r; renderMods(); renderModHistory(r); renderConfigHistory(r); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
  });
  td.appendChild(b);
  return td;
}
function rateFlag(e) {
  var b = e.before || {}, a = e.after || {}, flag = el('td');
  if (b.perDay >= 0 && a.perDay >= 0 && a.incidents >= 3 && a.perDay >= Math.max(1, b.perDay * 2)) flag.appendChild(el('span', 'crashes went up', 'warn'));
  else if (b.perDay > 0 && a.perDay >= 0 && b.incidents >= 3 && a.perDay <= b.perDay / 2) flag.appendChild(el('span', 'crashes went down', 'ok'));
  return flag;
}
function renderConfigHistory(d) {
  var box = $('configHistory'); if (!box) return; clear(box);
  var h = (d && d.configHistory) || [];
  if (!h.length) { box.appendChild(el('p', 'No changes yet. The first look recorded the current files; changes appear when a file is edited.', 'mut')); return; }
  box.appendChild(table(['When', 'Changes', 'Before', 'After', '', ''], h.slice(0, 50).map(function (e) {
    var tr = el('tr');
    tr.appendChild(el('td', fmtTime(e.atMs)));
    var c = el('td');
    (e.changes || []).slice(0, 8).forEach(function (x) {
      var f = el('div');
      f.appendChild(el('div', (x.kind === 'added' ? '+ ' : x.kind === 'removed' ? '\u2212 ' : '') + x.file + (x.kind === 'changed' ? '' : ' (' + x.kind + ')'), 'code'));
      (x.removed || []).forEach(function (l) { f.appendChild(el('div', '\u2212 ' + l, 'code diff-del')); });
      (x.added || []).forEach(function (l) { f.appendChild(el('div', '+ ' + l, 'code diff-add')); });
      if (x.more) f.appendChild(el('div', '+' + x.more + ' more changed lines', 'mut'));
      if (x.note) f.appendChild(el('div', x.note, 'mut'));
      c.appendChild(f);
    });
    if ((e.changes || []).length > 8) c.appendChild(el('div', '+' + (e.changes.length - 8) + ' more files', 'mut'));
    tr.appendChild(c);
    tr.appendChild(el('td', rateText(e.before)));
    tr.appendChild(el('td', rateText(e.after)));
    tr.appendChild(rateFlag(e));
    tr.appendChild(historyDelete('configs', e.atMs));
    return tr;
  })));
}
// Player systems alerts (groups of players that crash clearly more), and the full table folded below them.
var SYS_NAMES = { memory: 'Max memory', gpu: 'Graphics card', os: 'Operating system', java: 'Java' };
function systemAlerts() { return ((last.suspects && last.suspects.systemAlerts) || []).slice(); }
function renderSystemAlerts(box, sevF) {
  var all = systemAlerts(), list = sevF ? all.filter(function (a) { return a.sev === sevF; }) : all;
  h3(box, 'Player systems');
  if (!list.length) box.appendChild(el('p', all.length ? 'No player systems alert has that severity.' : 'No alerts. A group of players with the same memory, graphics card, OS or Java is flagged when it crashes 1.5 times as often as average.', 'mut'));
  else box.appendChild(table(['Severity', 'Players with', 'Why', ''], list.map(function (a) {
    var tr = el('tr');
    var sv = el('td'); sv.appendChild(sevChip(a.sev)); tr.appendChild(sv);
    tr.appendChild(el('td', (SYS_NAMES[a.dimension] || a.dimension) + ': ' + a.group));
    tr.appendChild(el('td', a.players + ' players crash ' + a.perPlayer + ' times each in ' + a.days + ' days, against ' + a.average + ' on average.'));
    var act = el('td', null, 'actions');
    if (canAct) {
      alertActions(act, { kind: 'system', dim: a.key, cx: 0, cz: 0 }, 'more incidents come in for this group');
    }
    tr.appendChild(act);
    return tr;
  })));
  var s = last.suspects && last.suspects.systems;
  var det = fold('systems-all', 'note');
  det.appendChild(el('summary', 'All groups (crashes per player, last 30 days)'));
  if (!s || !s.players) det.appendChild(el('p', 'No system info yet. Players\' games send it with their mod list at start (needs this version of the mod on the client).', 'mut'));
  else {
    para(det, s.players + ' player(s) with system info, ' + s.incidents + ' incident(s) in ' + s.days + ' days: ' + s.average + ' per player on average. Players who never crashed count too.', 'mut');
    var grid = el('div', null, 'board');
    Object.keys(SYS_NAMES).forEach(function (k) {
      var col = el('div', null, 'col'); col.appendChild(el('h4', SYS_NAMES[k]));
      var rows = ((s.groups || {})[k] || []);
      if (!rows.length) col.appendChild(el('p', 'no data', 'mut'));
      else col.appendChild(table(['', 'Players', 'Crashes / player'], rows.map(function (r) {
        var tr = el('tr'); tr.appendChild(el('td', r.group)); tr.appendChild(el('td', String(r.players)));
        var td = el('td', String(r.perPlayer)); if (r.flag) td.appendChild(el('span', '  crashes more', 'warn')); tr.appendChild(td);
        return tr;
      })));
      grid.appendChild(col);
    });
    det.appendChild(grid);
  }
  box.appendChild(det);
}
function renderMods() {
  var d = modsData || {};
  $('modRulesFile').textContent = d.rulesFile || 'mod-rules.json';
  var hits = $('modHits'); clear(hits);
  (d.problems || []).forEach(function (p) { para(hits, 'Mod rules: ' + p, 'warn'); });
  if ((d.hits || []).length) {
    simpleTable(hits, ['Severity', 'Rule', 'What'], d.hits.map(function (x) { return [x.severity, x.rule, x.message]; }));
  } else if (d.ruleCount) hits.appendChild(el('p', 'None of your ' + d.ruleCount + ' mod rule(s) apply to this server.', 'mut'));
  else hits.appendChild(el('p', 'No mod rules yet. Add them in the Rules tab (Mod rules).', 'mut'));
}
var MODSITE = /^https:\/\/(modrinth\.com|www\.curseforge\.com)\//;
// Settings: CurseForge API key (admins set, replace or remove it; never shown again).
function curseForgeKeySettings(box, c) {
  var u = { sourceSetting: c.source, curseforgeKeySet: !!c.keySet };
  var wrap = fold('settings:cfkey', 'note', false);
  wrap.id = 'cfKeyBox';
  wrap.appendChild(el('summary', 'CurseForge API key: ' + (u.curseforgeKeySet ? 'set' + (c.keyHint ? ' (' + c.keyHint + ')' : '') : 'not set') + (u.sourceSetting === 'modrinth' ? ' (not used: modSource is modrinth)' : '')));
  wrap.appendChild(el('p', 'CurseForge only answers with an API key, and its terms do not allow one inside a public mod, so each server uses its own. Get one for free at console.curseforge.com (sign in, API keys) and paste it here. It is stored in crash-forensics/curseforge.json and never shown again. Without it, only Modrinth is used.', 'mut'));
  if (!isAdmin) { wrap.appendChild(el('p', 'Only admins can set the key.', 'mut')); box.appendChild(wrap); return; }
  var row = el('div', null, 'actions');
  // a plain text field (not a password field): browsers' password managers never fill or change it
  var inp = el('input', null, 'code'); inp.type = 'text'; inp.autocomplete = 'off'; inp.name = 'cf-api-key-' + Date.now(); inp.spellcheck = false;
  inp.setAttribute('data-lpignore', 'true'); inp.setAttribute('data-1p-ignore', 'true');
  inp.placeholder = u.curseforgeKeySet ? 'paste a new key to replace it' : 'paste the CurseForge API key ($2a$10$...)'; fitPlaceholder(inp);
  var info = el('div', null, 'mut');
  inp.addEventListener('input', function () {
    var v = inp.value.replace(/\s/g, '');
    cfKeyPending = v;
    inp.className = v ? 'code changed' : 'code';
    info.textContent = v ? v.length + ' characters' + (v.length < 40 ? ': too short for a CurseForge key' : /curseforge|^https?:|^www\./i.test(v) ? ': this is a web address, not the key' : v.indexOf('$2a$') === 0 ? ', looks right' : '') + '. Not saved yet.' : '';
    updateDirty();
  });
  var save = el('button', 'Save key', 'primary');
  save.addEventListener('click', function () {
    var v = inp.value.replace(/\s/g, '');
    if (!v) { toast('Paste the key first.', true); return; }
    save.disabled = true;
    post('/api/mods/curseforge-key', { key: v }).then(function (r) { toast(r.message); cfKeyPending = ''; inp.value = ''; loadSettings(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); }).then(function () { save.disabled = false; });
  });
  row.appendChild(inp); row.appendChild(save);
  if (u.curseforgeKeySet) {
    var rm = el('button', 'Remove key');
    confirmClick(rm, 'Click again: CurseForge is not asked any more', function () { post('/api/mods/curseforge-key', { key: '' }).then(function (r) { toast(r.message); loadSettings(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); }); });
    row.appendChild(rm);
  }
  wrap.appendChild(row);
  wrap.appendChild(info);
  box.appendChild(wrap);
}
// The server's mods compared with the client modpack on CurseForge (Mods tab): one table of differences.
var packShowExpected = false, packShowIgnored = false, packQuery = '', packShowAll = false;
function matchText(n) { return n === 0 ? 'No mods match' : n + ' mod' + (n === 1 ? ' matches' : 's match'); }
// A mod's side: staff's mark first, then CurseForge's tags or Modrinth's data ("" = needed on both / not known).
function packSide(c, m) {
  var o = (c.sideOverrides || {})[String(m.projectId)];
  if (o) return o === 'both' || o === 'ignore' ? '' : o;
  return m.side || '';
}
function packRows(c) {
  var rows = [];
  (c.versions || []).forEach(function (m) { rows.push({ m: m, kind: 'version', server: m.serverFile, pack: m.packFile }); });
  (c.packOnly || []).forEach(function (m) { rows.push({ m: m, kind: packSide(c, m) === 'client' ? 'client-only' : 'pack-only', server: '', pack: m.file + (m.optional ? ' (optional)' : '') }); });
  (c.serverOnly || []).forEach(function (m) { rows.push({ m: m, kind: packSide(c, m) === 'server' ? 'server-only' : 'server-missing', server: m.file, pack: '' }); });
  (c.packUpdates || []).forEach(function (m) { rows.push({ m: m, kind: 'update', server: m.file, pack: m.file }); });
  (c.matched || []).forEach(function (m) { rows.push({ m: m, kind: 'same', server: m.file, pack: m.file }); });
  // differences staff marked "ignore" (intentional): kept, but out of the way
  var marks = c.sideOverrides || {};
  rows.forEach(function (r) { if (r.kind !== 'same' && r.kind !== 'update' && marks[String(r.m.projectId)] === 'ignore') r.kind = 'ignored'; });
  return rows;
}
// The differences as a plain list for the pack author (Markdown-friendly), without ignored and expected ones.
function packListText(c, rows) {
  var p = c.pack || {}, lines = [];
  lines.push('Client pack check: ' + (p.name || 'the pack') + ' ' + (p.version || '').replace(/\.zip$/i, '') + ' compared with the server' + (c.checkedMs ? ' on ' + fmtShort(c.checkedMs) : ''));
  function group(title, kind, fmt) {
    var list = rows.filter(function (r) { return r.kind === kind; });
    if (!list.length) return;
    lines.push('', title + ' (' + list.length + '):');
    list.sort(function (a, b) { return a.m.project.localeCompare(b.m.project); }).forEach(function (r) { lines.push('- ' + fmt(r)); });
  }
  group('Missing in the pack (the server has it)', 'server-missing', function (r) { return r.m.project + ' (' + r.server + ')'; });
  group('Not on the server (only in the pack)', 'pack-only', function (r) { return r.m.project + ' (' + r.pack + ')'; });
  group('Different versions', 'version', function (r) { return r.m.project + ': server ' + r.server + ', pack ' + r.pack + (r.m.newer === 'server' ? ' (server is newer)' : ' (pack is newer)'); });
  var upd = rows.filter(function (r) { return r.m.update && r.pack && r.kind !== 'ignored'; });
  if (upd.length) {
    lines.push('', 'Updates for the pack (' + upd.length + '):');
    upd.sort(function (a, b) { return a.m.project.localeCompare(b.m.project); }).forEach(function (r) {
      lines.push('- ' + r.m.project + ': ' + r.pack + ' -> ' + r.m.update.name + (r.m.update.link ? ' ' + r.m.update.link : ''));
    });
  }
  if (lines.length === 1) lines.push('', 'No differences.');
  return lines.join('\n') + '\n';
}
function packCsv(c, rows) {
  function q(s) { s = String(s == null ? '' : s); return /[",\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s; }
  var out = [['Mod', 'Difference', 'Server', 'Client pack', 'Newer release', 'Link'].join(',')];
  rows.filter(function (r) { return r.kind !== 'same'; }).forEach(function (r) {
    out.push([r.m.project, PACK_KIND[r.kind][0], r.server, r.pack, r.m.update ? r.m.update.name : '', r.m.link || ''].map(q).join(','));
  });
  return out.join('\n') + '\n';
}
var PACK_KIND = {
  'version': ['Other version', 'warn'],
  'ignored': ['Ignored', 'mut'],
  'pack-only': ['Only in the pack', 'warn'],
  'server-missing': ['Only on the server', 'warn'],
  'update': ['Same on both', 'mut'],
  'same': ['Same on both', 'ok'],
  'client-only': ['Client-only (expected)', 'mut'],
  'server-only': ['Server-only (expected)', 'mut']
};
function renderClientPack(d) {
  var box = $('clientPack'); if (!box) return; clear(box);
  var c = d.clientPack, srvUpd = (d.updates && d.updates.mods) || {};
  // a mod only the server has: its update comes from the server's own update check
  function serverUpdate(m) {
    for (var i = 0; m.modIds && i < m.modIds.length; i++) { var u = srvUpd[m.modIds[i]]; if (u && u.update) return u.update; }
    return null;
  }
  if (!c) { box.appendChild(el('p', 'Not available.', 'mut')); return; }
  function compare() {
    post('/api/mods/compare-pack', {}).then(function (r) { toast(r.message); setTimeout(loadMods, 15000); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
  }
  function link(text, href) {
    if (MODSITE.test(href || '')) { var a = el('a', text); a.href = href; a.target = '_blank'; a.rel = 'noopener noreferrer'; return a; }
    return el('span', text);
  }
  // the pack itself is a setting (Settings, General; admins only). Here: compare, and a way to the setting.
  function toSetting(label) { var b = el('button', label); b.addEventListener('click', function () { openSettings('general', 'set-clientPack'); }); return b; }
  var bar = el('div', null, 'actions');
  if (canAct && c.configured) {
    var cb = el('button', c.running ? 'Comparing...' : 'Compare now'); cb.disabled = !!c.running;
    cb.addEventListener('click', function () { cb.disabled = true; compare(); });
    bar.appendChild(cb);
  }
  if (isAdmin && c.configured) bar.appendChild(toSetting('Change in Settings'));
  if (bar.firstChild) box.appendChild(bar);
  if (!c.configured) {
    var none = el('p', null, 'mut'); none.appendChild(document.createTextNode('No client pack set. '));
    if (isAdmin) none.appendChild(toSetting('Set it in Settings')); else none.appendChild(document.createTextNode('An admin sets it in Settings.'));
    box.appendChild(none); return;
  }
  if (!c.curseforgeKeySet) {
    var hint = el('p', null, 'warn'); hint.appendChild(document.createTextNode('This needs the CurseForge API key. '));
    var go = el('button', 'Set it in Settings'); go.addEventListener('click', function () { openSettings('general', 'cfKeyBox'); });
    hint.appendChild(go); box.appendChild(hint);
  }
  if (c.error) box.appendChild(el('p', c.error, 'warn'));
  if (!c.pack) { if (!c.error) box.appendChild(el('p', c.running ? 'Comparing now...' : 'Not compared yet.', 'mut')); return; }

  var p = c.pack, s = c.server || {}, info = el('p', null, 'mut');
  var ver = p.version.replace(/\.zip$/i, '');
  if (ver.toLowerCase().indexOf(p.name.toLowerCase()) === 0) ver = ver.slice(p.name.length).replace(/^[\s_-]+/, '');
  info.appendChild(link(p.name + (ver ? ' ' + ver : ''), p.link));
  info.appendChild(document.createTextNode((p.pinned ? ', pinned version' : ', newest file') + (p.fileDate ? ' from ' + fmtShort(Date.parse(p.fileDate)) : '') + '. Compared ' + sinceText(c.checkedMs) + '.'));
  box.appendChild(info);
  var mismatch = [];
  if (p.minecraft && s.minecraft && p.minecraft !== s.minecraft) mismatch.push('Minecraft ' + p.minecraft + ' in the pack, ' + s.minecraft + ' on the server');
  if (p.loader && s.loader && s.loader !== 'neoforge' && p.loader !== s.loader) mismatch.push(p.loader + ' in the pack, ' + s.loader + ' on the server');
  if (mismatch.length) box.appendChild(el('p', 'Different game setup: ' + mismatch.join('; ') + '.', 'warn'));

  var rows = packRows(c), real = rows.filter(function (r) { return PACK_KIND[r.kind][1] === 'warn'; });
  var updates = rows.filter(function (r) { return r.m.update; }).length;
  var expected = rows.filter(function (r) { return r.kind === 'client-only' || r.kind === 'server-only'; }).length;
  var ignored = rows.filter(function (r) { return r.kind === 'ignored'; }).length;
  var order = { 'version': 0, 'pack-only': 1, 'server-missing': 2, 'update': 3, 'client-only': 4, 'server-only': 5, 'ignored': 6, 'same': 7 };
  function matches(r, q) {
    return [r.m.project, r.server, r.pack].concat(r.m.modIds || []).some(function (s) { return (s || '').toLowerCase().indexOf(q) >= 0; });
  }
  var search = el('input'); search.className = 'namebox'; search.type = 'search'; search.maxLength = 60;
  search.placeholder = 'Search mods'; search.value = packQuery;
  search.title = 'Searches all mods, also the ones that match and the expected ones: by name, mod id or file.';
  var tbox = el('div'), count = el('span', '', 'mut');
  function draw() {
    var q = packQuery.trim().toLowerCase();
    var shown = rows.filter(function (r) {
      if (q) return matches(r, q);   // a search looks at everything
      if (r.kind === 'same') return false;
      if (r.kind === 'ignored') return packShowIgnored;
      return packShowExpected || (r.kind !== 'client-only' && r.kind !== 'server-only');
    }).sort(function (a, b) { return order[a.kind] - order[b.kind] || a.m.project.localeCompare(b.m.project); });
    count.textContent = q ? shown.length + ' found' : '';
    clear(tbox);
    if (!shown.length) { tbox.appendChild(el('p', q ? 'No mod matches "' + packQuery.trim() + '". Server jars CurseForge does not know are listed below the table.' : 'Nothing to show.', 'mut')); return; }
    var LIMIT = 50;
    tbox.appendChild(packTable(q || packShowAll ? shown : shown.slice(0, LIMIT)));
    if (!q && !packShowAll && shown.length > LIMIT) {
      var all = el('button', 'Show all ' + shown.length);
      all.addEventListener('click', function () { packShowAll = true; draw(); });
      tbox.appendChild(all);
    }
  }
  search.addEventListener('input', function () { packQuery = search.value; draw(); });
  var sbar = el('div', null, 'filters'); sbar.appendChild(search); sbar.appendChild(count);
  var bar = el('div', null, 'filters');
  bar.appendChild(el('span', matchText(c.same) + (real.length ? ', ' + real.length + ' difference' + (real.length === 1 ? '' : 's') : ', no differences that matter'), real.length ? 'warn' : 'ok'));
  if (updates) bar.appendChild(el('span', updates + ' mod' + (updates === 1 ? ' has' : 's have') + ' a newer release for the pack', 'mut'));
  if (expected) {
    var lab = el('label', null, 'mut'), cbx = el('input'); cbx.type = 'checkbox'; cbx.checked = packShowExpected;
    cbx.addEventListener('change', function () { packShowExpected = cbx.checked; draw(); });
    lab.appendChild(cbx); lab.appendChild(document.createTextNode(' show ' + expected + ' expected (client-only or server-only)'));
    bar.appendChild(lab);
  }
  if (ignored) {
    var il = el('label', null, 'mut'), icb = el('input'); icb.type = 'checkbox'; icb.checked = packShowIgnored;
    icb.addEventListener('change', function () { packShowIgnored = icb.checked; draw(); });
    il.appendChild(icb); il.appendChild(document.createTextNode(' show ' + ignored + ' ignored'));
    bar.appendChild(il);
  }
  box.appendChild(bar);
  // for the pack author: what to change, as text to paste or a spreadsheet
  var exp = el('div', null, 'actions'), out = el('div');
  var copyList = el('button', 'Copy as list');
  copyList.title = 'A list for the pack author: what is missing, other versions and updates. Ignored and expected differences are left out.';
  copyList.addEventListener('click', function () {
    var txt = packListText(c, rows);
    copyText(txt);
    clear(out);
    out.appendChild(el('p', 'Copied.', 'mut'));
    var ta = textarea('', 10); ta.value = txt; ta.readOnly = true; out.appendChild(ta);
  });
  var csv = el('button', 'Download CSV');
  csv.addEventListener('click', function () { download('client-pack-differences.csv', 'text/csv', packCsv(c, rows)); });
  exp.appendChild(copyList); exp.appendChild(csv);
  box.appendChild(exp); box.appendChild(out);
  box.appendChild(sbar);
  box.appendChild(tbox);
  // Staff's word on which side a mod runs on; client-only and server-only mods are expected differences.
  function sideCell(r) {
    var td = el('td');
    if (['version', 'pack-only', 'client-only', 'server-missing', 'server-only', 'ignored'].indexOf(r.kind) < 0 || !r.m.projectId) return td;
    var pid = String(r.m.projectId), mark = (c.sideOverrides || {})[pid] || '';
    var sel = el('select', null, 'mini'); sel.title = 'Which side this mod runs on (Auto = CurseForge\'s tags), or Ignore for an intentional difference';
    var choices = r.kind === 'version' || (r.kind === 'ignored' && r.m.serverFile) ? [['', 'Auto'], ['ignore', 'Ignore']] : [['', 'Auto'], ['client', 'Client'], ['server', 'Server'], ['both', 'Both'], ['ignore', 'Ignore']];
    choices.forEach(function (o) {
      var op = el('option', o[1]); op.value = o[0]; if (mark === o[0]) op.selected = true; sel.appendChild(op);
    });
    sel.addEventListener('change', function () {
      var v = sel.value;
      post('/api/mods/pack-side', { projectId: r.m.projectId, side: v }).then(function (res) {
        toast(res.message);
        c.sideOverrides = c.sideOverrides || {};
        if (v) c.sideOverrides[pid] = v; else delete c.sideOverrides[pid];
        renderClientPack(d); renderModTiles(d);
      }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
    });
    td.appendChild(sel);
    return td;
  }
  function packTable(shown) { return table(['Mod', 'Difference', 'Server', 'Client pack', 'Newer release'].concat(canAct ? ['Mark'] : []), shown.map(function (r) {
    var tr = el('tr'), name = el('td'), k = PACK_KIND[r.kind];
    name.appendChild(link(r.m.project, r.m.link));
    if (r.m.modIds && r.m.modIds.length) name.appendChild(el('div', r.m.modIds.join(', '), 'mut code'));
    tr.appendChild(name);
    var kd = el('td', k[0], k[1] + ' nowrap');
    if (r.kind === 'version') kd.appendChild(el('div', (r.m.newer === 'server' ? 'server' : 'pack') + ' is newer', 'mut'));
    tr.appendChild(kd);
    tr.appendChild(el('td', r.server || '—', r.server ? 'code' : 'mut'));
    tr.appendChild(el('td', r.pack || '—', r.pack ? 'code' : 'mut'));
    var nu = el('td'), up = r.m.update || (r.kind === 'server-missing' || r.kind === 'server-only' ? serverUpdate(r.m) : null);
    if (up) {
      nu.appendChild(link(up.name, up.link));
      if (up.date) nu.appendChild(el('div', fmtShort(Date.parse(up.date)), 'mut'));
    } else nu.appendChild(el('span', '—', 'mut'));
    tr.appendChild(nu);
    if (canAct) tr.appendChild(sideCell(r));
    return tr;
  })); }
  draw();
  var foot = [];
  if ((c.unknown || []).length) foot.push(c.unknown.length + ' server jar' + (c.unknown.length === 1 ? '' : 's') + ' not on CurseForge, not compared: ' + c.unknown.join(', '));
  if (c.ignored) foot.push(c.ignored + ' resource pack' + (c.ignored === 1 ? '' : 's') + ' or shader' + (c.ignored === 1 ? '' : 's') + ' in the pack left out');
  if (foot.length) box.appendChild(el('p', foot.join('. ') + '.', 'mut'));
}
// The row of numbers at the top of the Mods tab; each one jumps to its section.
function renderModTiles(d) {
  var k = $('modTiles'); if (!k) return; clear(k);
  function jump(id) { return function () { var s = $(id); if (s && s.scrollIntoView) s.scrollIntoView({ behavior: 'smooth' }); }; }
  function add(n, label, cls, sub, id) {
    tile(k, n, label, cls, sub);
    var t = k.lastChild; t.style.cursor = 'pointer'; t.title = 'Go to ' + label.toLowerCase();
    t.addEventListener('click', jump(id));
  }
  add((d.mods || []).length, 'Installed mods', '', 'on the server', 'mods-pack');
  var c = d.clientPack || {};
  if (c.configured && c.pack) {
    var real = packRows(c).filter(function (r) { return PACK_KIND[r.kind][1] === 'warn'; }).length;
    var pu = (c.packUpdates || []).length + (c.versions || []).concat(c.packOnly || []).filter(function (m) { return m.update; }).length;
    add(real, 'Client pack differences', real ? 't-high' : 't-ok', matchText(c.same).replace(' mods', '') + (pu ? ', ' + pu + ' update' + (pu === 1 ? '' : 's') : ''), 'mods-pack');
  } else add('-', 'Client pack differences', '', c.configured ? 'not compared yet' : 'no pack set', 'mods-pack');
  var hits = (d.hits || []).length;
  add(hits, 'Mod rule warnings', hits ? 't-high' : 't-ok', d.ruleCount ? d.ruleCount + ' rule' + (d.ruleCount === 1 ? '' : 's') : 'no rules yet', 'mods-rules');
  var now = Date.now(), recent = (d.history || []).filter(function (e) { return now - e.atMs <= 30 * 86400000; }).length;
  add(recent, 'Mod changes, 30 days', '', (d.history || []).length ? 'last ' + sinceText(d.history[0].atMs) : 'none recorded', 'mods-history');
}
function loadMods() {
  return api('/api/mods').then(function (d) { modsData = d; renderMods(); renderClientPack(d); renderStability(d); renderModTiles(d); renderModHistory(d); renderConfigHistory(d); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}

// Known fixes for this incident's findings and mods, and (once resolved) the form to record what fixed it.
function renderFixes(box, resp, id, again) {
  var known = resp.knownFixes || [], targets = resp.fixTargets || [];
  fixHints = {};
  var own = {}; targets.forEach(function (t) { own[t.key] = 1; });
  known.forEach(function (f) { (f.targets || []).forEach(function (k) { if (own[k] && (!fixHints[k] || fixHints[k].count < f.count)) fixHints[k] = { text: f.text, count: f.count }; }); });
  if (known.length) {
    h3(box, 'Known fixes');
    para(box, 'Wrong or outdated fixes can be deleted in the Fixes tab.', 'mut');
    known.forEach(function (f) {
      var d = el('div', null, 'note');
      d.appendChild(el('div', f.text));
      var last = (f.uses || [])[(f.uses || []).length - 1] || {};
      d.appendChild(el('div', 'Worked ' + f.count + ' time(s), last ' + (last.atMs ? fmtTime(last.atMs) : '?') + ' by ' + (last.by || '?') + (f.fromHere ? ' (recorded on this ' + curNoun + ')' : '') + '. For: ' + ((f.matched || []).length ? f.matched.join('; ') : 'this ' + curNoun + ' only'), 'mut'));
      if (f.tellPlayers) d.appendChild(el('div', 'Players with a matching crash are told this when they join.', 'mut'));
      var bar = el('div', null, 'actions');
      if (canAct && !f.fromHere) {
        var ok = el('button', 'This fix worked here', 'primary');
        ok.title = 'Count this fix for this ' + curNoun + ' too, without writing it again.';
        ok.addEventListener('click', function () {
          ok.disabled = true;
          post('/api/fix/worked', { id: id, fixId: f.id }).then(function (r) { toast(r.message); again(r.detail); }, function (e) { ok.disabled = false; toast(e.message, true); });
        });
        bar.appendChild(ok);
      }
      (f.uses || []).slice(-5).forEach(function (u) {
        if (u.incident === id || !u.incident) return;
        var b = el('button', 'Open ' + codeOf(u.incident)); b.title = u.incident;
        b.addEventListener('click', function () { openIncident(u.incident); });
        bar.appendChild(b);
      });
      d.appendChild(bar);
      box.appendChild(d);
    });
  }
  if (!canAct || resp.status !== 'resolved') return;
  var form = fold('fixform:' + id, 'note', !known.length);
  form.appendChild(el('summary', known.length ? 'Something else fixed it?' : 'What fixed it?'));
  if (known.length) form.appendChild(el('p', 'A new text is saved as its own fix; the suggested fixes above are not changed.', 'mut'));
  var txt = textarea('e.g. "Updated Create to 6.0.4 on the client"', 2); txt.maxLength = 300;
  form.appendChild(txt);
  form.appendChild(el('p', targets.length ? 'It belongs to (optional; with nothing ticked or typed, the fix stays with this ' + curNoun + ' only):' : 'No log findings or mod differences here. Words from the text below still make the fix reusable.', 'mut'));
  var boxes = [];
  targets.forEach(function (t) {
    var cb = el('input'); cb.type = 'checkbox'; cb.checked = t.role === 'root';
    var lb = el('label', ' ' + t.label + (t.role === 'root' || t.role === 'word' ? '' : t.role === 'diff' ? '  (mod difference)' : '  (' + t.role + ')'), t.role === 'root' ? '' : 'mut');
    lb.insertBefore(cb, lb.firstChild);
    var row = el('div'); row.appendChild(lb); form.appendChild(row);
    boxes.push([cb, t.key]);
  });
  // words or phrases from the description: later incidents whose text says them get this fix suggested
  var words = el('input', null, 'namebox'); words.type = 'text'; words.maxLength = 300;
  words.placeholder = 'Words from the text or actions, e.g. elytra, /home';
  words.title = 'Comma-separated. Later incidents and bug reports whose text contains one of them get this fix suggested. Each must be in this ' + curNoun + '\'s text or in what the player did (e.g. /forensics, create:mechanical_drill).';
  var wl = el('div', null, 'actions'); wl.appendChild(el('span', 'Also when the text or actions say:', 'mut')); wl.appendChild(words); form.appendChild(wl);
  var tell = el('input'); tell.type = 'checkbox'; tell.checked = true;
  var tl = el('label', targets.length ? ' Tell players this fix when they join after a matching crash (they see this text)' : ' Tell the player this fix when they join (they see this text)'); tl.insertBefore(tell, tl.firstChild);
  var tr = el('div'); tr.appendChild(tl); form.appendChild(tr);
  var save = el('button', 'Save fix', 'primary');
  save.addEventListener('click', function () {
    var keys = boxes.filter(function (x) { return x[0].checked; }).map(function (x) { return x[1]; });
    words.value.split(',').map(function (w) { return w.trim(); }).filter(Boolean).forEach(function (w) { keys.push('word:' + w); });
    post('/api/fix', { id: id, text: txt.value, targets: keys, tellPlayers: tell.checked }).then(function (r) { toast(r.message); again(r.detail); }, function (e) { toast(e.message, true); });
  });
  var bar = el('div', null, 'actions'); bar.appendChild(save); form.appendChild(bar);
  box.appendChild(form);
}

// All sources in one time-sorted list; loaded only when opened.
function renderTimelineBox(box, id) {
  var det = fold('timeline:' + id, 'note');
  det.appendChild(el('summary', 'Timeline: all sources (server log, client log, crash report, session)'));
  var body = el('div'); det.appendChild(body);
  var loaded = false;
  det.addEventListener('toggle', function () {
    if (!det.open || loaded) return;
    loaded = true;
    body.appendChild(el('p', 'Loading...', 'mut'));
    api('/api/incident/timeline?id=' + encodeURIComponent(id)).then(function (t) {
      clear(body);
      var ev = t.events || [];
      var zones = 'Server times are read in ' + t.serverZone + (t.clientLogs ? (t.clientZone ? ', the player\'s in ' + t.clientZone + ', so the order is right across time zones (the player\'s clock can still be off by a few seconds).' : '. The player\'s time zone is unknown (their game runs an older version of the mod), so their lines may be off by whole hours.') : '.');
      para(body, 'From 10 minutes before to 3 minutes after the ' + (curNoun === 'bug report' ? 'report was sent' : 'incident') + ', shown in your local time. ' + zones + (t.more ? ' Only the first 250 events are shown.' : ''), t.clientLogs && !t.clientZone ? 'warn' : 'mut');
      if (!ev.length) { para(body, 'Nothing with a time stamp in that window.', 'mut'); return; }
      body.appendChild(table(['Time', 'Source', 'What'], ev.map(function (e) {
        var tr = el('tr', null, e.ms === t.incidentMs && e.level === 'incident' ? 'grouphead' : '');
        var d = new Date(e.ms), rel = Math.round((e.ms - t.incidentMs) / 1000);
        var tt = el('td', d.toLocaleTimeString()); tt.appendChild(el('div', (rel >= 0 ? '+' : '') + rel + ' s', 'mut')); tr.appendChild(tt);
        tr.appendChild(el('td', e.source, 'mut'));
        tr.appendChild(el('td', e.text, e.level === 'error' ? 'err code' : e.level === 'warn' ? 'warn code' : 'code'));
        return tr;
      })));
    }, function (e) { clear(body); loaded = false; toast(e.message, true); });
  });
  box.appendChild(det);
}
