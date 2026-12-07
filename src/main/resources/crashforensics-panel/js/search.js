// ---------------------------------------------------------------- Search (top bar)
// One box for everything: incidents and bug reports (ID, player, what happened), mods (installed and in the client pack),
// fixes and rules. Fixes, mods and rules are fetched once when the first search needs them. "/" focuses the box.

var searchExtra = null, searchLoading = null;

function searchSources() {
  if (searchExtra) return Promise.resolve(searchExtra);
  if (searchLoading) return searchLoading;
  function get(p) { return api(p).catch(function () { return null; }); }
  searchLoading = Promise.all([modsData ? Promise.resolve(modsData) : get('/api/mods'), fixesData ? Promise.resolve(fixesData) : get('/api/fixes'), rulesData ? Promise.resolve(rulesData) : get('/api/rules')])
    .then(function (r) {
      searchExtra = { mods: r[0] || {}, fixes: r[1] || {}, rules: r[2] || {}, at: Date.now() };
      searchLoading = null;
      return searchExtra;
    });
  return searchLoading;
}

function searchHits(q, extra) {
  var groups = [];
  function has() { for (var i = 0; i < arguments.length; i++) if (String(arguments[i] || '').toLowerCase().indexOf(q) >= 0) return true; return false; }
  var qid = q.replace(/^cf[-_ ]?/, '');
  function idHit(i) { return String(i.code || '').toLowerCase().replace('-', '').indexOf(qid) >= 0; }
  var names = {}, players = [];
  (last.incidents || []).concat(last.reports || []).forEach(function (i) {
    var n = i.name; if (!n || names[n.toLowerCase()] || !/^[A-Za-z0-9_]{1,16}$/.test(n) || String(n).toLowerCase().indexOf(q) < 0) return;
    names[n.toLowerCase()] = 1; if (players.length < 5) players.push(n);
  });
  groups.push(['Players', players.map(function (n) { return { title: n, sub: 'Player page', go: function () { openPlayer(n); } }; })]);
  var inc = (last.incidents || []).filter(function (i) { return idHit(i) || has(i.name, i.reason, kindName(i.category)); }).slice(0, 8);
  groups.push(['Incidents', inc.map(function (i) {
    return { title: codeOf(i.id) + '  ' + incName(i) + ' · ' + kindName(i.category), sub: fmtShort(i.timeMs) + (i.reason ? ' · ' + i.reason : ''), go: function () { openIncident(i.id); } };
  })]);
  var rep = (last.reports || []).filter(function (i) { return idHit(i) || has(i.name, i.reason); }).slice(0, 6);
  groups.push(['Bug reports', rep.map(function (i) {
    return { title: codeOf(i.id) + '  ' + (i.name || '?'), sub: fmtShort(i.timeMs) + ' · ' + (i.reason || ''), go: function () { openIncident(i.id); } };
  })]);
  if (extra) {
    var seen = {}, mods = [];
    var c = extra.mods.clientPack || {};
    if (c.pack) packRows(c).forEach(function (r) {
      if (mods.length >= 8 || seen[r.m.project] || !has(r.m.project, r.server, r.pack, (r.m.modIds || []).join(' '))) return;
      seen[r.m.project] = 1;
      mods.push({ title: r.m.project, sub: PACK_KIND[r.kind][0] + (r.server ? ' · server: ' + r.server : '') + (r.pack && r.pack !== r.server ? ' · pack: ' + r.pack : ''), go: function () { searchMod(r.m.project); } });
    });
    (extra.mods.mods || []).forEach(function (m) {
      if (mods.length >= 8 || seen[m.id] || !has(m.id)) return;
      seen[m.id] = 1;
      mods.push({ title: m.id + (m.version ? ' ' + m.version : ''), sub: 'Installed on the server', go: function () { searchMod(m.id); } });
    });
    groups.push(['Mods', mods]);
    var fx = (extra.fixes.fixes || []).filter(function (f) { return has(f.text, (f.labels || []).join(' ')); }).slice(0, 5);
    groups.push(['Fixes', fx.map(function (f) {
      return { title: f.text, sub: 'Worked ' + f.count + ' time' + (f.count === 1 ? '' : 's') + ((f.labels || []).length ? ' · ' + f.labels.join('; ') : ''), go: function () { showTab('fixes'); $('fx-q').value = f.text.slice(0, 40); renderFixList(); } };
    })]);
    var ru = (extra.rules.rules || []).filter(function (r) { return has(r.id, r.title, r.explanation); }).slice(0, 5);
    groups.push(['Rules', ru.map(function (r) {
      return { title: tplText(r.title || r.id), sub: r.id, go: function () { showTab('rules'); $('ru-q').value = r.id; setTimeout(renderRules, 300); } };
    })]);
  }
  return groups.filter(function (g) { return g[1].length; });
}

function searchMod(name) {
  packQuery = name;
  showTab('mods');
  setTimeout(function () { if (modsData) renderClientPack(modsData); var s = $('mods-pack'); if (s && s.scrollIntoView) s.scrollIntoView(); }, 300);
}

function renderSearch() {
  var box = $('gs-res'), q = $('gs-q').value.trim().toLowerCase();
  clear(box);
  if (q.length < 2) { box.hidden = true; return; }
  box.hidden = false;
  var first = null;
  function draw(extra) {
    if ($('gs-q').value.trim().toLowerCase() !== q) return;   // typed on meanwhile
    clear(box);
    var groups = searchHits(q, extra);
    if (!groups.length) { box.appendChild(el('div', extra ? 'Nothing found.' : 'Searching...', 'mut gs-empty')); return; }
    first = null;
    groups.forEach(function (g) {
      box.appendChild(el('div', g[0], 'gs-head'));
      g[1].forEach(function (h) {
        var b = el('button', null, 'gs-hit');
        b.appendChild(el('div', h.title, 'gs-title'));
        if (h.sub) b.appendChild(el('div', h.sub, 'mut gs-sub'));
        b.addEventListener('click', function () { closeSearch(); h.go(); });
        if (!first) first = h;
        box.appendChild(b);
      });
    });
    box.firstHit = first;
  }
  draw(searchExtra);
  if (!searchExtra || Date.now() - searchExtra.at > 60000) { searchExtra = null; searchSources().then(draw); }
}

function closeSearch() { $('gs-res').hidden = true; $('gs-q').blur(); }

$('gs-q').addEventListener('input', renderSearch);
$('gs-q').addEventListener('focus', renderSearch);
$('gs-q').addEventListener('keydown', function (e) {
  if (e.key === 'Escape') { $('gs-q').value = ''; closeSearch(); }
  if (e.key === 'Enter') { var f = $('gs-res').firstHit; if (f) { closeSearch(); f.go(); } }
});
document.addEventListener('click', function (e) { if (!$('gsearch').contains(e.target)) $('gs-res').hidden = true; });
document.addEventListener('keydown', function (e) {
  var t = e.target, typing = t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || t.isContentEditable);
  if (e.key === '/' && !typing && !$('gsearch').hidden) { e.preventDefault(); $('gs-q').focus(); }
});
