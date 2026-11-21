'use strict';
// All server data is inserted with textContent / createTextNode only, never innerHTML.
(function () {
  var $ = function (id) { return document.getElementById(id); };
  var token = '';
  var timer = null;
  var actionsEnabled = false;
  var canAct = false;
  var canTeleport = false;
  var TABS = ['overview', 'alerts', 'events', 'mods', 'rules', 'fixes', 'reports'];
  var currentTab = 'overview';
  var openId = '';

  function store(k, v) { try { if (v === null) sessionStorage.removeItem(k); else sessionStorage.setItem(k, v); } catch (e) {} }
  function load(k) { try { return sessionStorage.getItem(k) || ''; } catch (e) { return ''; } }
  function keep(k, v) { try { localStorage.setItem(k, v); } catch (e) {} }
  function recall(k) { try { return localStorage.getItem(k) || ''; } catch (e) { return ''; } }

  function el(tag, text, cls) {
    var e = document.createElement(tag);
    if (text !== undefined && text !== null) e.textContent = String(text);
    if (cls) e.className = cls;
    return e;
  }
  function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); }

  function api(path, opts) {
    opts = opts || {};
    var headers = { 'X-Panel-Token': token };
    if (opts.body) headers['Content-Type'] = 'application/json';
    return fetch(path, { method: opts.method || 'GET', headers: headers, body: opts.body, cache: 'no-store' }).then(function (r) {
      if (r.status === 401) { signOut('Wrong or missing token.'); throw new Error('auth'); }
      if (r.status === 429) { throw new Error('Too many wrong tokens. Wait a minute.'); }
      return r.json().catch(function () { return {}; }).then(function (j) {
        if (!r.ok) throw new Error(j.message || ('HTTP ' + r.status));
        return j;
      });
    });
  }

  // Short notice under the header; it clears itself (errors stay a little longer so they can be read).
  var toastTimer = null;
  function toast(msg, bad) {
    var t = $('toast');
    t.textContent = msg;
    t.className = bad ? 'toast err' : 'toast';
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.textContent = ''; toastTimer = null; }, bad ? 8000 : 4000);
  }

  function signOut(why) {
    token = '';
    store('cf-token', null);
    if (timer) { clearInterval(timer); timer = null; }
    $('app').hidden = true; $('tabs').hidden = true; $('who').hidden = true; $('login').hidden = false; $('signout').hidden = true;
    $('loginerr').textContent = why || '';
  }

  function fmtTime(ms) { try { return new Date(ms).toLocaleString(); } catch (e) { return String(ms); } }
  function fmtAge(ms) { var s = Math.round(ms / 1000); return s < 90 ? s + ' s ago' : Math.round(s / 60) + ' min ago'; }

  function table(headers, rows) {
    var t = el('table'), h = el('tr');
    headers.forEach(function (x) { h.appendChild(el('th', x)); });
    t.appendChild(h);
    rows.forEach(function (r) { t.appendChild(r); });
    return t;
  }

  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () { toast('Copied: ' + text); }, function () { toast('Could not copy. Select and copy: ' + text, true); });
    } else toast('Copy this: ' + text);
  }

  function tpButton(dim, cx, cz) {
    var b = el('button', 'Teleport', 'primary');
    b.addEventListener('click', function (ev) {
      ev.stopPropagation();
      api('/api/tp', { method: 'POST', body: JSON.stringify({ dim: dim, cx: cx, cz: cz }) })
        .then(function (j) { toast(j.message); }, function (e) { toast(e.message, true); });
    });
    return b;
  }

  function renderChips(s) {
    var c = $('chips'); clear(c);
    var live = s.live || {};
    if (live.players) c.appendChild(el('span', live.players.length + ' online', 'chip'));
    if (live.ageMs > 60000) c.appendChild(el('span', 'live data ' + fmtAge(live.ageMs), 'chip bad'));
  }


  var KINDS = {
    abrupt: ['Connection broke', 'The server logged a normal-looking disconnect, but a connection error came just before it. The game most likely crashed, was killed, or lost its network.'],
    timeout: ['Timed out', 'The server stopped hearing from the player. This can be a client crash, a network drop, or the server stalling.'],
    exception: ['Network error', 'The connection failed with an internal error.'],
    client: ['Client crash report', 'The player\'s game sent crash data. The server did not log a matching disconnect, or this is the report that belongs to one. The sender\'s claims (name, time) are not verified.'],
    other: ['Other disconnect', 'A disconnect reason that is not on the ignore list.'],
    server: ['Server crash', 'The server itself crashed or stopped without a clean shutdown, so everyone online was disconnected. It was recorded when the server started again.']
  };
  function incName(i) { return i.name || (i.category === 'server' ? 'Server' : '?'); }
  function kindName(k) { return KINDS[k] ? KINDS[k][0] : String(k || 'unknown'); }
  function dur(ms) {
    var s = Math.round((ms || 0) / 1000);
    if (s < 90) return s + ' seconds';
    var m = Math.round(s / 60);
    if (m < 120) return m + ' minutes';
    return (Math.round(m / 6) / 10) + ' hours';
  }
  function ago(ms) { return dur(ms) + ' before'; }
  function dimName(d) {
    var names = { 'minecraft:overworld': 'Overworld', 'minecraft:the_nether': 'Nether', 'minecraft:the_end': 'End' };
    return names[d] || String(d);
  }
  function h3(box, t) { box.appendChild(el('h3', t)); }
  function para(box, t, cls) { box.appendChild(el('p', t, cls)); }
  function kv(box, pairs) {
    var d = el('dl', null, 'kv');
    pairs.forEach(function (p) { if (p[1] === undefined || p[1] === null || p[1] === '') return; d.appendChild(el('dt', p[0])); d.appendChild(el('dd', p[1])); });
    box.appendChild(d);
  }
  function simpleTable(box, heads, rows) {
    box.appendChild(table(heads, rows.map(function (r) { var tr = el('tr'); r.forEach(function (v) { tr.appendChild(el('td', v)); }); return tr; })));
  }


  // Two-step button instead of window.confirm(), which some browsers (embedded ones, or after "block dialogs") answer with "cancel" silently.
  function confirmClick(btn, ask, fn) {
    var label = btn.textContent, armed = false, t = null;
    btn.addEventListener('click', function () {
      if (armed) { clearTimeout(t); armed = false; btn.textContent = label; fn(); return; }
      armed = true; btn.textContent = ask;
      t = setTimeout(function () { armed = false; btn.textContent = label; }, 4000);
    });
  }
  function post(path, obj) { return api(path, { method: 'POST', body: JSON.stringify(obj) }); }
  function input(type, ph, w) { var i = el('input'); i.type = type; i.placeholder = ph; i.className = 'namebox'; if (w) i.style.width = w; return i; }
  function textarea(ph, rows) { var t = el('textarea'); t.placeholder = ph; t.rows = rows || 6; t.className = 'bigtext'; return t; }
  function sevClass(s) { return s === 'error' || s === 'fatal' ? 'bad' : (s === 'warn' ? 'warn' : 'mut'); }

  // One analyzer finding as heading + sentences. Text only.
  // Known fixes by target ("rule:id"), set while an incident is rendered so its findings can show them.
  var fixHints = null;
  function renderFinding(box, f) {
    var d = el('div', null, 'finding');
    d.appendChild(el('h4', (f.title || f.rule) + (f.count > 1 ? '  (x' + f.count + ')' : ''), sevClass(f.severity)));
    if (f.explanation) d.appendChild(el('p', f.explanation));
    if (f.action) d.appendChild(el('p', 'What to do: ' + f.action));
    if (f.notes) d.appendChild(el('p', 'Staff notes: ' + f.notes));
    var fx = fixHints && fixHints['rule:' + f.rule];
    if (fx) d.appendChild(el('p', 'Fixed before' + (fx.count > 1 ? ' (' + fx.count + '\u00d7)' : '') + ': ' + fx.text, 'ok'));
    if (f.firstLine) d.appendChild(el('p', 'First seen at line ' + f.firstLine + '.', 'mut'));
    box.appendChild(d);
  }
  function renderReport(box, r) {
    para(box, (r.type || 'log') + ', ' + (r.lines || 0) + ' lines' + (r.truncated ? ' (only part of it was read)' : ''), 'mut');
    var groups = [['Probable cause', r.root], ['Knock-on effects', r.fallout], ['Also noticed', r.info]];
    var any = false;
    groups.forEach(function (g) {
      if (!(g[1] || []).length) return;
      any = true; h3(box, g[0]);
      g[1].forEach(function (f) { renderFinding(box, f); });
    });
    (r.problems || []).forEach(function (p) { any = true; para(box, String(p), 'warn'); });
    if (!any) para(box, 'Nothing matched the rules. That does not mean the log is fine; it means no known pattern was found.', 'mut');
  }

  function readFile(file, cb) {
    function fail() { toast('Could not read that file.', true); }
    if (/\.gz$/i.test(file.name)) {
      if (typeof DecompressionStream === 'undefined') { toast('This browser cannot open .gz files. Unzip it first.', true); return; }
      new Response(file.stream().pipeThrough(new DecompressionStream('gzip'))).text().then(cb, function () { toast('That .gz file could not be unpacked.', true); });
      return;
    }
    var rd = new FileReader();
    rd.onload = function () { cb(String(rd.result || '')); };
    rd.onerror = fail;
    rd.readAsText(file);
  }

  // Notes: add, edit, delete.
  function renderNotes(box, id, notes, detailCb) {
    h3(box, 'Staff notes');
    if (!notes.length) para(box, 'No notes yet.', 'mut');
    notes.forEach(function (n) {
      var d = el('div', null, 'note');
      d.appendChild(el('div', n.author + ', ' + fmtTime(n.createdMs) + (n.editedMs ? ' (edited by ' + n.editedBy + ', ' + fmtTime(n.editedMs) + ')' : ''), 'mut'));
      var body = el('div', n.text, 'notetext');
      d.appendChild(body);
      if (canAct) {
        var ed = el('button', 'Edit'), del = el('button', 'Delete');
        ed.addEventListener('click', function () {
          clear(d);
          var t = textarea('', 5); t.value = n.text; d.appendChild(t);
          var save = el('button', 'Save', 'primary'), cancel = el('button', 'Cancel');
          save.addEventListener('click', function () { post('/api/note/edit', { id: id, noteId: n.id, text: t.value }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); }); });
          cancel.addEventListener('click', function () { detailCb(null); });
          d.appendChild(save); d.appendChild(cancel);
        });
        confirmClick(del, 'Click again to delete', function () {
          post('/api/note/delete', { id: id, noteId: n.id }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); });
        });
        var a = el('div', null, 'actions'); a.appendChild(ed); a.appendChild(del); d.appendChild(a);
      }
      box.appendChild(d);
    });
    if (!canAct) return;
    var t = textarea('Add a note for other staff', 4);
    var add = el('button', 'Add note', 'primary');
    add.addEventListener('click', function () { post('/api/note', { id: id, text: t.value }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); }); });
    box.appendChild(t); box.appendChild(el('div', null, 'actions')).appendChild(add);
  }

  // Ticket links (e.g. Ticket King transcripts).
  function renderTickets(box, id, links, detailCb) {
    h3(box, 'Ticket transcripts');
    if (!links.length) para(box, 'No ticket linked yet.', 'mut');
    var ul = el('ul');
    links.forEach(function (l) {
      var li = el('li');
      if (/^https:\/\//.test(l.url)) { var a = el('a', l.url); a.href = l.url; a.target = '_blank'; a.rel = 'noopener noreferrer'; li.appendChild(a); }
      else li.appendChild(el('span', l.url));
      li.appendChild(el('span', '  added by ' + l.addedBy + ', ' + fmtTime(l.atMs), 'mut'));
      if (canAct) {
        var rm = el('button', 'Remove');
        rm.addEventListener('click', function () { post('/api/ticket/remove', { id: id, url: l.url }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); }); });
        li.appendChild(rm);
      }
      ul.appendChild(li);
    });
    box.appendChild(ul);
    if (!canAct) return;
    var i = input('url', 'https://... ticket transcript link', '26em'); i.maxLength = 500;
    var add = el('button', 'Add link', 'primary');
    add.addEventListener('click', function () { post('/api/ticket', { id: id, url: i.value.trim() }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); }); });
    var f = el('div', null, 'actions'); f.appendChild(i); f.appendChild(add); box.appendChild(f);
  }

  // Attached logs: upload a file, paste text, or give an mclo.gs link.
  function renderLogs(box, id, logs, analysis, detailCb) {
    h3(box, 'Attached logs');
    para(box, 'Logs are stored in this incident\'s folder and analyzed with it (findings are shown near the top). A link must point straight at a text file (mclo.gs and pastebin.com links work as copied).', 'mut');
    if (!logs.length) para(box, 'No logs attached yet.', 'mut');
    logs.forEach(function (l) {
      var d = el('div', null, 'note');
      d.appendChild(el('div', l.name + ' (' + l.source + '), ' + (l.chars < 1000 ? l.chars + ' characters' : Math.round(l.chars / 1000) + ' k characters') + (l.truncated ? ', cut to the last part' : '') + ' - added by ' + l.addedBy + ', ' + fmtTime(l.atMs), 'mut'));
      var a = null;
      (analysis || []).forEach(function (x) { if (x.file === l.file) a = x; });
      if (a && a.report) {
        var r = a.report, nr = (r.root || []).length, nf = (r.fallout || []).length, ni = (r.info || []).length;
        d.appendChild(el('div', nr + nf + ni === 0 ? 'Analyzed: no known problem found in this log.' : 'Analyzed: ' + nr + ' probable cause(s), ' + nf + ' knock-on effect(s), ' + ni + ' other note(s). Details are under "What the attached logs show" near the top.', nr ? 'warn' : 'mut'));
      } else d.appendChild(el('div', 'Not analyzed.', 'mut'));
      var dl = el('button', 'Download');
      dl.addEventListener('click', function () {
        fetch('/api/log/download?id=' + encodeURIComponent(id) + '&file=' + encodeURIComponent(l.file), { headers: { 'X-Panel-Token': token }, cache: 'no-store' }).then(function (r) {
          if (!r.ok) return r.json().catch(function () { return {}; }).then(function (e) { throw new Error(e.message || ('HTTP ' + r.status)); });
          return r.blob();
        }).then(function (blob) {
          var url = URL.createObjectURL(blob), a = document.createElement('a');
          a.href = url; a.download = l.name.replace(/[^A-Za-z0-9._-]/g, '_') || 'log.txt';
          document.body.appendChild(a); a.click(); document.body.removeChild(a);
          setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
        }).catch(function (e) { toast(e.message, true); });
      });
      d.appendChild(dl);
      if (canAct) {
        var re = el('button', 'Re-run analysis');
        re.addEventListener('click', function () {
          re.disabled = true;
          post('/api/log/reanalyze', { id: id, file: l.file }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { re.disabled = false; toast(e.message, true); });
        });
        d.appendChild(re);
        var rm = el('button', 'Remove log');
        confirmClick(rm, 'Click again to remove', function () {
          post('/api/log/remove', { id: id, file: l.file }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); });
        });
        d.appendChild(rm);
      }
      box.appendChild(d);
    });
    if (!canAct) return;
    var f = el('input'); f.type = 'file'; f.accept = '.log,.txt,.gz,text/plain';
    var up = el('button', 'Upload file', 'primary');
    up.addEventListener('click', function () {
      if (!f.files || !f.files[0]) { toast('Choose a file first.', true); return; }
      var file = f.files[0];
      if (file.size > 20000000) { toast('That file is over 20 MB. Upload only its last part.', true); return; }
      readFile(file, function (text) {
        toast('Uploading and analyzing...');
        post('/api/log', { id: id, name: file.name, text: text, source: 'uploaded' }).then(function (r) { toast(r.message); detailCb(r.detail, true); }, function (e) { toast(e.message, true); });
      });
    });
    var row1 = el('div', null, 'actions'); row1.appendChild(f); row1.appendChild(up); box.appendChild(row1);
    var t = textarea('...or paste log text here', 6);
    var pb = el('button', 'Add pasted text', 'primary');
    pb.addEventListener('click', function () {
      if (!t.value.trim()) { toast('Paste some log text first.', true); return; }
      post('/api/log', { id: id, name: 'pasted.log', text: t.value, source: 'pasted' }).then(function (r) { toast(r.message); detailCb(r.detail, true); }, function (e) { toast(e.message, true); });
    });
    box.appendChild(t); box.appendChild(el('div', null, 'actions')).appendChild(pb);
    var u = input('url', 'https://... link to a log file (mclo.gs works too)', '22em'); u.maxLength = 500;
    var ub = el('button', 'Fetch link', 'primary');
    ub.addEventListener('click', function () {
      toast('Fetching...');
      post('/api/log/link', { id: id, url: u.value.trim() }).then(function (r) { toast(r.message); u.value = ''; detailCb(r.detail, true); }, function (e) { toast(e.message, true); });
    });
    var row3 = el('div', null, 'actions'); row3.appendChild(u); row3.appendChild(ub); box.appendChild(row3);
  }

  // The incident page: report first (always), then notes, tickets, logs. Every value goes in through textContent.
  function renderIncident(resp, box) {
    var j = resp.incident || {}, id = resp.id;
    openId = id;
    function again(d, jump) {
      if (d) { renderIncident(d, box); if (jump) { var f = $('findings'); if (f) f.scrollIntoView({ block: 'start' }); } }
      else api('/api/incident?id=' + encodeURIComponent(id)).then(function (x) { renderIncident(x, box); }, function (e) { toast(e.message, true); });
      refresh();
    }
    clear(box);
    var back = el('button', '\u2190 Back');
    back.addEventListener('click', closeIncident);
    var top = el('div', null, 'actions'); top.appendChild(back);
    if (canAct) {
      var delInc = el('button', 'Delete incident');
      delInc.title = 'Removes the incident with its logs, notes and analysis. Cannot be undone.';
      confirmClick(delInc, 'Click again to delete it for good', function () {
        post('/api/incident/delete', { id: id }).then(function (r) { toast(r.message); closeIncident(); setTimeout(refresh, 600); }, function (e) { toast(e.message, true); });
      });
      top.appendChild(delInc);
    }
    box.appendChild(top);
    var p = j.player || {}, srv = j.server || {}, lk = j.lastKnown;
    var isServer = j.category === 'server';
    box.appendChild(el('h2', isServer ? 'Server crash' : 'Incident: ' + (p.name || 'unknown player')));
    para(box, id, 'mut');
    var badges = el('p'); badges.appendChild(sevChip(resp.severityOverride ? resp.severityOverride.severity : (resp.autoSeverity ? resp.autoSeverity.severity : sevOfIncident({ category: j.category })))); if (resp.severityOverride) badges.appendChild(el('span', ' (set by ' + resp.severityOverride.by + ')', 'mut')); badges.appendChild(document.createTextNode(' ')); badges.appendChild(stChip(resp.status || 'new')); box.appendChild(badges);
    var sb = el('div', null, 'statusbar');
    STATUS_ORDER.forEach(function (st) {
      var b = el('button', STATUS[st]);
      b.setAttribute('aria-pressed', (resp.status || 'new') === st ? 'true' : 'false');
      b.disabled = !canAct;
      b.addEventListener('click', function () { post('/api/status', { id: id, status: st }).then(function (r) { toast(st === 'resolved' ? r.message + ' Write below what fixed it.' : r.message); again(r.detail); }, function (e) { toast(e.message, true); }); });
      sb.appendChild(b);
    });
    box.appendChild(sb);
    var vb = el('div', null, 'statusbar');
    vb.appendChild(el('span', 'Severity: ', 'mut'));
    [['auto', 'Automatic'], ['critical', 'Critical'], ['high', 'High'], ['medium', 'Medium'], ['low', 'Low']].forEach(function (o) {
      var b = el('button', o[1]);
      var cur = resp.severityOverride ? resp.severityOverride.severity : 'auto';
      b.setAttribute('aria-pressed', cur === o[0] ? 'true' : 'false');
      b.disabled = !canAct;
      b.addEventListener('click', function () { post('/api/severity', { id: id, severity: o[0] }).then(function (r) { toast(r.message); again(r.detail); }, function (e) { toast(e.message, true); }); });
      vb.appendChild(b);
    });
    box.appendChild(vb);
    if (resp.autoSeverity) {
      var why = el('details'); why.appendChild(el('summary', 'Why is the automatic severity ' + resp.autoSeverity.severity + '?', 'mut'));
      var wl = el('ul'); (resp.autoSeverity.reasons || []).forEach(function (r) { wl.appendChild(el('li', r)); }); why.appendChild(wl);
      why.appendChild(el('p', 'Scoring: 0 low, 1-2 medium, 3 high, 4 or more critical. A manual severity above replaces it.', 'mut'));
      box.appendChild(why);
    }
    para(box, kindName(j.category) + (KINDS[j.category] ? ' - ' + KINDS[j.category][1] : ''));
    kv(box, [
      ['When', j.time ? fmtTime(Date.parse(j.time)) : ''],
      ['Reason the server logged', j.reason],
      ['Stage', isServer ? ({ running: 'While the server was running', loading: 'While the server was starting (mods loading)', unclean: 'Stopped without a clean shutdown' }[j.phase] || j.phase)
        : j.phase === 'play' ? 'In the game' : (j.phase === 'login' || j.phase === 'configuration' ? 'While joining (' + j.phase + ')' : j.phase)],
      ['Players online when it went down', isServer && j.playersOnline ? (j.playersOnline.length ? j.playersOnline.join(', ') : 'nobody') : ''],
      ['Server had been up for', isServer && j.serverUptimeMs !== undefined ? dur(j.serverUptimeMs) : ''],
      ['Time in the game before it ended', j.sessionMs !== undefined ? dur(j.sessionMs) : ''],
      ['Server speed', srv.msptAvg !== undefined ? srv.msptAvg + ' ms per tick (' + (srv.msptAvg > 50 ? 'lagging' : 'healthy') + '), ' + srv.playersOnline + (isServer ? ' player(s) online (last check before it went down)' : ' other player(s) online') : '']
    ]);

    var ctx = resp.context || [];
    if (ctx.length) { h3(box, 'Shared with other players'); var cu = el('ul'); ctx.forEach(function (c) { cu.appendChild(el('li', c)); }); box.appendChild(cu); }

    renderFixes(box, resp, id, again);
    if (resp.session) renderSession(box, resp.session);
    if (resp.modDiff) renderModDiff(box, resp.modDiff, j.phase);

    var an = resp.analysis || [];
    if (an.length) {
      var ah = el('h3', 'What the attached logs show'); ah.id = 'findings'; box.appendChild(ah);
      an.forEach(function (a) { var d = el('div', null, 'note'); d.appendChild(el('div', a.name, 'mut')); if (a.report) renderReport(d, a.report); box.appendChild(d); });
    }

    if (lk) {
      h3(box, 'Last place the server saw them');
      para(box, dimName(lk.dim) + ', around X ' + lk.x + ', Y ' + lk.y + ', Z ' + lk.z + ' (chunk ' + lk.chunkX + ', ' + lk.chunkZ + '), ' + ago(lk.ageMs) + ' the end.');
      if (canTeleport && lk.dim) { var w = el('p'); w.appendChild(tpButton(lk.dim, lk.chunkX, lk.chunkZ)); box.appendChild(w); }
    }

    var be = j.blockEntities;
    if (be) {
      h3(box, 'What was around there (block entities)');
      if (be.error) para(box, 'Could not count: ' + be.error, 'mut');
      else {
        para(box, 'Looked at ' + be.chunksSampled + ' chunks in the ' + dimName(be.dimension) + ' (' + be.chunksLoaded + ' were loaded). Block entities are things like chests, machines and signs.', 'mut');
        var types = be.types || [];
        if (types.length) simpleTable(box, ['Type', 'How many'], types.slice(0, 25).map(function (t) { return [t.type, t.count]; }));
        else para(box, 'None found.', 'mut');
      }
    }

    var tr = j.trail;
    if (tr) {
      var chunks = tr.chunksSent || [];
      if (chunks.length) {
        h3(box, 'Last chunks sent to them');
        para(box, 'Newest first. These are the chunks the server had just sent when the connection ended; a lead, not proof.', 'mut');
        simpleTable(box, ['When', 'Where', 'Chunk'], chunks.slice().reverse().slice(0, 15).map(function (c) { return [ago(c.agoMs), dimName(c.dim), c.cx + ', ' + c.cz]; }));
      }
      var pos = tr.positions || [];
      if (pos.length) {
        h3(box, 'Where they moved');
        simpleTable(box, ['When', 'Where', 'X', 'Y', 'Z'], pos.slice().reverse().slice(0, 15).map(function (c) { return [ago(c.agoMs), dimName(c.dim), c.x, c.y, c.z]; }));
      }
    }

    var errs = j.nearbyNetworkErrors || [];
    h3(box, 'Connection errors logged just before');
    if (errs.length) simpleTable(box, ['When', 'Log line'], errs.map(function (e) { return [ago(e.agoMs), e.text]; }));
    else para(box, 'None.', 'mut');
    if (errs.length) para(box, 'The log does not say whose connection these belong to, so they may not all be this player.', 'mut');

    if ((j.notes || []).length) {
      h3(box, 'What this probably means');
      var ul = el('ul'); j.notes.forEach(function (n) { ul.appendChild(el('li', n)); }); box.appendChild(ul);
    }

    var evs = [];
    if (j.time) evs.push([Date.parse(j.time), 'Incident recorded: ' + kindName(j.category)]);
    (resp.statusHistory || []).forEach(function (h) { evs.push([h.atMs, 'Status set to ' + (STATUS[h.status] || h.status) + ' by ' + h.by]); });
    if (resp.severityOverride) evs.push([resp.severityOverride.atMs, 'Severity set to ' + resp.severityOverride.severity + ' by ' + resp.severityOverride.by]);
    (resp.notes || []).forEach(function (n) { evs.push([n.createdMs, 'Note by ' + n.author]); });
    (resp.logs || []).forEach(function (l) { evs.push([l.atMs, 'Log "' + l.name + '" attached by ' + l.addedBy]); });
    (resp.ticketLinks || []).forEach(function (l) { evs.push([l.atMs, 'Ticket link added by ' + l.addedBy]); });
    evs = evs.filter(function (e) { return e[0] > 0; }).sort(function (a, b) { return a[0] - b[0]; });
    if (evs.length > 1) {
      h3(box, 'Timeline');
      var tl = el('div', null, 'tl');
      evs.forEach(function (e) { var d = el('div'); d.appendChild(el('span', fmtTime(e[0]) + '  ', 't')); d.appendChild(document.createTextNode(e[1])); tl.appendChild(d); });
      box.appendChild(tl);
    }
    renderNotes(box, id, resp.notes || [], again);
    renderTickets(box, id, resp.ticketLinks || [], again);
    renderLogs(box, id, resp.logs || [], an, again);
    para(box, 'A standalone copy of this report (report.html) is kept in the incident folder: crash-forensics/incidents/' + id + '/', 'mut');
    box.hidden = false;
  }

  function closeIncident(keepScroll) {
    fixHints = null;
    openId = '';
    $('incidentView').hidden = true; clear($('incidentView'));
    $('views').hidden = false;
    if (keepScroll !== true) window.scrollTo(0, 0);
  }

  function openIncident(id) {
    api('/api/incident?id=' + encodeURIComponent(id)).then(function (j) {
      var v = $('incidentView'); renderIncident(j, v);
      $('views').hidden = true; v.hidden = false; window.scrollTo(0, 0);
    }, function (e) { toast(e.message, true); });
  }

  // The standalone Analyze tab: analyze, show, store nothing.
  function buildAnalyzeForm() {
    var box = $('analyzeForm'), out = $('analyzeResult');
    clear(box);
    function show(r) {
      clear(out);
      out.appendChild(el('h3', 'Result for ' + (r.name || 'log')));
      renderReport(out, r.report || {});
      para(out, 'Nothing from this analysis was stored.', 'mut');
      out.hidden = false;
    }
    function run(body) { toast('Analyzing...'); post('/api/analyze', body).then(function (r) { toast('Done.'); fixHints = null; show(r); }, function (e) { toast(e.message, true); }); }
    var t = textarea('Paste log text here', 8);
    var pb = el('button', 'Analyze pasted text', 'primary');
    pb.addEventListener('click', function () { if (!t.value.trim()) { toast('Paste some log text first.', true); return; } run({ text: t.value, name: 'pasted.log' }); });
    box.appendChild(t); box.appendChild(el('div', null, 'actions')).appendChild(pb);
    var f = el('input'); f.type = 'file'; f.accept = '.log,.txt,.gz,text/plain';
    var fb = el('button', 'Analyze file', 'primary');
    fb.addEventListener('click', function () {
      if (!f.files || !f.files[0]) { toast('Choose a file first.', true); return; }
      var file = f.files[0];
      if (file.size > 20000000) { toast('That file is over 20 MB. Use only its last part.', true); return; }
      readFile(file, function (text) { run({ text: text, name: file.name }); });
    });
    var r2 = el('div', null, 'actions'); r2.appendChild(f); r2.appendChild(fb); box.appendChild(r2);
    var u = input('url', 'https://... link to a log file (mclo.gs works too)', '22em'); u.maxLength = 500;
    var ub = el('button', 'Analyze link', 'primary');
    ub.addEventListener('click', function () { run({ url: u.value.trim() }); });
    var r3 = el('div', null, 'actions'); r3.appendChild(u); r3.appendChild(ub); box.appendChild(r3);
    var s1 = el('button', 'Server latest.log'), s2 = el('button', 'Newest crash report');
    s1.addEventListener('click', function () { run({ server: 'latest' }); });
    s2.addEventListener('click', function () { run({ server: 'crash' }); });
    var r4 = el('div', null, 'actions'); r4.appendChild(s1); r4.appendChild(s2); box.appendChild(r4);
  }

  // ---------------------------------------------------------------- SIEM helpers

  var STATUS = { 'new': 'New', investigating: 'Investigating', resolved: 'Resolved', false_positive: 'False positive' };
  var STATUS_ORDER = ['new', 'investigating', 'resolved', 'false_positive'];
  var DAY = 86400000;
  var last = { incidents: [], suspects: {}, dismissed: [], live: {} };

  function sevOfIncident(i) { if (i.severity) return i.severity; if (i.autoSeverity) return i.autoSeverity; return i.category === 'client' || i.category === 'abrupt' || i.category === 'exception' ? 'high' : (i.category === 'timeout' ? 'medium' : 'low'); }
  var SEVN = { critical: 0, high: 1, medium: 2, low: 3 };
  function lower(sev, n) { var o = ['critical', 'high', 'medium', 'low']; return o[Math.min(3, o.indexOf(sev) + n)]; }
  function sevOfSuspect(p, repeat) {
    if (p.sev) return p.sev;
    var sev;
    if (repeat) sev = (p.incidents || 0) >= 5 ? 'high' : 'medium';
    else sev = (p.players || 0) >= 4 ? 'critical' : ((p.players || 0) === 3 ? 'high' : 'medium');
    if (p.popularArea) sev = lower(sev, 1);
    return sev;
  }
  function sevChip(sev) { return el('span', sev, 'sev sev-' + sev); }
  function stChip(st) { return el('span', STATUS[st] || st, 'st st-' + st); }

  function svgEl(tag, attrs) {
    var e = document.createElementNS('http://www.w3.org/2000/svg', tag);
    Object.keys(attrs || {}).forEach(function (k) { e.setAttribute(k, String(attrs[k])); });
    return e;
  }
  function svgText(x, y, t, attrs) { var e = svgEl('text', attrs); e.setAttribute('x', x); e.setAttribute('y', y); e.textContent = String(t); return e; }

  // Vertical bars: items = [{label, value, cls, tip}]
  function barChart(box, items) {
    clear(box);
    var W = 460, H = 150, pad = 18, bw = (W - 20) / Math.max(1, items.length);
    var max = 1; items.forEach(function (x) { max = Math.max(max, x.value); });
    var svg = svgEl('svg', { 'class': 'chart', viewBox: '0 0 ' + W + ' ' + (H + 22), role: 'img' });
    svg.appendChild(svgEl('line', { 'class': 'axis', x1: 10, y1: H, x2: W - 10, y2: H }));
    items.forEach(function (x, i) {
      var h = Math.round((H - pad) * x.value / max), bx = 10 + i * bw + 2;
      var r = svgEl('rect', { 'class': 'bar ' + (x.cls || ''), x: bx, y: H - h, width: Math.max(2, bw - 4), height: h });
      var t = svgEl('title'); t.textContent = x.tip || (x.label + ': ' + x.value); r.appendChild(t);
      svg.appendChild(r);
      if (x.value) svg.appendChild(svgText(bx + (bw - 4) / 2, H - h - 3, x.value, { 'class': 'val', 'text-anchor': 'middle' }));
      if (items.length <= 16 || i % 2 === 0) svg.appendChild(svgText(bx + (bw - 4) / 2, H + 12, x.label, { 'text-anchor': 'middle' }));
    });
    box.appendChild(svg);
  }
  // Horizontal bars: items = [{label, value, cls}]
  function hbarChart(box, items) {
    clear(box);
    if (!items.length) { box.appendChild(el('p', 'Nothing yet.', 'mut')); return; }
    var W = 460, row = 24, lab = 130, H = items.length * row + 6;
    var max = 1; items.forEach(function (x) { max = Math.max(max, x.value); });
    var svg = svgEl('svg', { 'class': 'chart', viewBox: '0 0 ' + W + ' ' + H, role: 'img' });
    items.forEach(function (x, i) {
      var y = i * row + 3, w = Math.round((W - lab - 40) * x.value / max);
      svg.appendChild(svgText(0, y + 14, x.label.length > 20 ? x.label.slice(0, 19) + '…' : x.label, {}));
      var r = svgEl('rect', { 'class': 'bar ' + (x.cls || ''), x: lab, y: y + 3, width: Math.max(2, w), height: 14 });
      var t = svgEl('title'); t.textContent = x.label + ': ' + x.value; r.appendChild(t);
      svg.appendChild(r);
      svg.appendChild(svgText(lab + Math.max(2, w) + 5, y + 14, x.value, { 'class': 'val' }));
    });
    box.appendChild(svg);
  }

  function activeAlerts() {
    var out = [];
    ((last.suspects.chunkPeaks) || []).forEach(function (p) { out.push({ p: p, repeat: false, sev: sevOfSuspect(p, false) }); });
    ((last.suspects.repeatSpots) || []).forEach(function (p) { out.push({ p: p, repeat: true, sev: sevOfSuspect(p, true) }); });
    out.sort(function (a, b) { return SEVN[a.sev] - SEVN[b.sev] || (b.p.score || 0) - (a.p.score || 0); });
    return out;
  }

  // Mod alerts (server side: incident/ModSuspects), already without dismissed ones.
  function modAlerts() { return ((last.suspects && last.suspects.modSuspects) || []).slice(); }

  function modAlertTable(box, list) {
    box.appendChild(table(['Severity', 'Mod', 'Why', 'Incidents', ''], list.map(function (m) {
      var tr = el('tr');
      var sv = el('td'); sv.appendChild(sevChip(m.sev || 'medium')); tr.appendChild(sv);
      tr.appendChild(el('td', m.mod, 'code'));
      var why = el('td');
      if (m.kind === 'blamed') {
        why.appendChild(el('div', 'Named as the cause in ' + m.count + ' different incidents'));
        (m.reasons || []).forEach(function (r) { why.appendChild(el('div', r.title + (r.count > 1 ? '  (x' + r.count + ')' : ''), 'mut')); });
      } else {
        var parts = [];
        if (m.missingPlayers) parts.push(m.missingPlayers + ' missing it');
        if (m.versionPlayers) parts.push(m.versionPlayers + ' with a different version');
        why.appendChild(el('div', m.count + ' affected players differ from the server: ' + parts.join(', ')));
        (m.versions || []).forEach(function (v) { why.appendChild(el('div', v, 'mut')); });
      }
      if ((m.playerNames || []).length) why.appendChild(el('div', 'Players: ' + m.playerNames.join(', '), 'mut'));
      if (m.knownFix) why.appendChild(el('div', 'Known fix' + (m.knownFix.count > 1 ? ' (' + m.knownFix.count + '\u00d7)' : '') + ': ' + m.knownFix.text, 'ok'));
      tr.appendChild(why);
      var inc = el('td', null, 'actions');
      (m.incidents || []).slice(0, 5).forEach(function (id) {
        var mm = /^\d{4}(\d\d)(\d\d)T(\d\d)(\d\d)(\d\d)Z_([A-Za-z0-9_]+)_/.exec(id);
        var b = el('button', mm ? mm[6] + ' ' + mm[2] + '.' + mm[1] + ' ' + mm[3] + ':' + mm[4] + ':' + mm[5] : id);
        b.title = id;
        b.addEventListener('click', function () { openIncident(id); });
        inc.appendChild(b);
      });
      if ((m.incidentCount || 0) > 5) inc.appendChild(el('span', '+' + (m.incidentCount - 5) + ' more', 'mut'));
      tr.appendChild(inc);
      var act = el('td', null, 'actions');
      if (canAct) {
        var dis = el('button', 'Dismiss');
        dis.title = 'Hide this alert. It comes back if more ' + (m.kind === 'blamed' ? 'incidents' : 'players') + ' are affected.';
        dis.addEventListener('click', function () {
          post('/api/suspect/dismiss', { kind: 'mod', dim: m.key, cx: 0, cz: 0 }).then(function (r) { toast(r.message); refresh(); }, function (e) { toast(e.message, true); });
        });
        act.appendChild(dis);
      }
      tr.appendChild(act);
      return tr;
    })));
  }

  function download(name, mime, text) {
    var blob = new Blob([text], { type: mime }), url = URL.createObjectURL(blob), a = document.createElement('a');
    a.href = url; a.download = name; document.body.appendChild(a); a.click(); document.body.removeChild(a);
    setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
  }
  function csvCell(v) {
    var t = String(v === undefined || v === null ? '' : v);
    if (/^[=+\-@\t\r]/.test(t)) t = "'" + t;   // spreadsheet formula injection
    return '"' + t.replace(/"/g, '""') + '"';
  }
  function eventsCsv(list) {
    var rows = [['time_utc', 'id', 'player', 'type', 'severity', 'status', 'dimension', 'chunk_x', 'chunk_z', 'session_seconds', 'tickets', 'notes', 'logs']];
    list.forEach(function (i) {
      rows.push([new Date(i.timeMs).toISOString(), i.id, i.name, i.category, sevOfIncident(i), i.status, i.lastDim || '', i.lastDim ? i.lastCx : '', i.lastDim ? i.lastCz : '', Math.round((i.sessionMs || 0) / 1000), i.tickets || 0, i.notes || 0, i.logs || 0]);
    });
    return rows.map(function (r) { return r.map(csvCell).join(','); }).join('\r\n') + '\r\n';
  }

  // ---------------------------------------------------------------- Overview

  function tile(box, n, label, cls) {
    var t = el('div', null, 'tile ' + (cls || ''));
    t.appendChild(el('div', n, 'n')); t.appendChild(el('div', label, 'l')); box.appendChild(t);
  }

  function renderOverview() {
    var now = Date.now(), inc = last.incidents;
    var open = inc.filter(function (i) { return i.status === 'new' || i.status === 'investigating'; });
    var n24 = inc.filter(function (i) { return now - i.timeMs <= DAY; }).length;
    var w7 = inc.filter(function (i) { return now - i.timeMs <= 7 * DAY; });
    var pl7 = {}; w7.forEach(function (i) { if (i.name) pl7[i.name] = 1; });
    var alerts = activeAlerts().concat(modAlerts().map(function (m) { return { mod: m, sev: m.sev || 'medium' }; }));
    alerts.sort(function (a, b) { return SEVN[a.sev] - SEVN[b.sev]; });
    var crit = alerts.filter(function (a) { return a.sev === 'critical' || a.sev === 'high'; }).length;
    var k = $('kpis'); clear(k);
    tile(k, open.length, 'Open incidents', open.length ? 't-acc' : 't-ok');
    tile(k, alerts.length, 'Active alerts', alerts.length ? 't-med' : 't-ok');
    tile(k, crit, 'High / critical alerts', crit ? 't-crit' : 't-ok');
    tile(k, n24, 'Incidents, 24 h', n24 ? 't-high' : 't-ok');
    tile(k, w7.length, 'Incidents, 7 days', '');
    tile(k, Object.keys(pl7).length, 'Players affected, 7 days', '');
    var lv = last.live || {};
    tile(k, lv.msptAvg !== undefined ? lv.msptAvg + ' ms' : '-', 'Server tick' + (lv.players ? ', ' + lv.players.length + ' online' : ''), lv.msptAvg > 50 ? 't-crit' : 't-ok');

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

    var cnt = {}; inc.forEach(function (i) { cnt[i.status] = (cnt[i.status] || 0) + 1; });
    hbarChart($('chartStatus'), STATUS_ORDER.map(function (s) { return { label: STATUS[s], value: cnt[s] || 0, cls: s === 'resolved' ? 'b-ok' : (s === 'false_positive' ? 'b-mut' : '') }; }));

    var ta = $('topAlerts'); clear(ta);
    if (!alerts.length) ta.appendChild(el('p', 'No active alerts.', 'mut'));
    else ta.appendChild(table(['Severity', 'Where', 'Who'], alerts.slice(0, 5).map(function (a) {
      var tr = el('tr', null, 'click'), s = el('td'); s.appendChild(sevChip(a.sev)); tr.appendChild(s);
      if (a.mod) {
        tr.appendChild(el('td', 'mod ' + a.mod.mod));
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
    else simpleTable(tp, ['Player', 'Incidents'], pn.map(function (n) { return [n, pc[n]]; }));

    var lt = $('latest'); clear(lt);
    if (!inc.length) lt.appendChild(el('p', 'None recorded.', 'mut'));
    else lt.appendChild(table(['Time', 'Player', 'Type', 'Status'], inc.slice(0, 8).map(function (i) {
      var tr = el('tr', null, 'click');
      tr.appendChild(el('td', fmtTime(i.timeMs))); tr.appendChild(el('td', incName(i))); tr.appendChild(el('td', kindName(i.category)));
      var s = el('td'); s.appendChild(stChip(i.status)); tr.appendChild(s);
      tr.addEventListener('click', function () { openIncident(i.id); });
      return tr;
    })));
  }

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
    var d = '', a = '';
    pts.forEach(function (p, i) { var c = (i ? 'L' : 'M') + X(p[0]).toFixed(1) + ' ' + Y(p[1]).toFixed(1) + ' '; d += c; });
    a = d + 'L' + X(t1).toFixed(1) + ' ' + Y(lo).toFixed(1) + ' L' + X(t0).toFixed(1) + ' ' + Y(lo).toFixed(1) + ' Z';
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

  // ---------------------------------------------------------------- Fixes

  var fixesData = null;
  function loadFixes() {
    return api('/api/fixes').then(function (d) { fixesData = d; renderFixList(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
  }
  // Edit form for one fix: text, "tell players", and which of its targets it keeps.
  function openFixForm(f) {
    var box = $('fixForm'); clear(box);
    box.appendChild(el('h3', 'Edit fix'));
    var txt = textarea('What fixed it', 2); txt.maxLength = 300; txt.value = f.text;
    field(box, 'Fix', txt, 'Players see this text if "tell players" is on.');
    box.appendChild(el('p', 'It belongs to (untick to remove; add new ones by recording the fix on an incident):', 'mut'));
    var boxes = [];
    (f.targets || []).forEach(function (k, i) {
      var cb = el('input'); cb.type = 'checkbox'; cb.checked = true;
      var lb = el('label', ' ' + ((f.labels || [])[i] || k)); lb.insertBefore(cb, lb.firstChild);
      var row = el('div'); row.appendChild(lb); box.appendChild(row);
      boxes.push([cb, k]);
    });
    var tell = el('input'); tell.type = 'checkbox'; tell.checked = !!f.tellPlayers;
    var tl = el('label', ' Tell players this fix when they join after a matching crash'); tl.insertBefore(tell, tl.firstChild);
    var tr = el('div'); tr.appendChild(tl); box.appendChild(tr);
    para(box, 'Worked ' + f.count + ' time(s). The count and its incidents are kept.', 'mut');
    var save = el('button', 'Save', 'primary');
    save.addEventListener('click', function () {
      var keep = boxes.filter(function (x) { return x[0].checked; }).map(function (x) { return x[1]; });
      post('/api/fixes/edit', { fixId: f.id, text: txt.value, tellPlayers: tell.checked, targets: keep }).then(function (r) {
        toast(r.message); box.hidden = true; clear(box); fixesData = r; renderFixList();
      }, function (e) { toast(e.message, true); });
    });
    var cancel = el('button', 'Cancel');
    cancel.addEventListener('click', function () { box.hidden = true; clear(box); });
    var bar = el('div', null, 'actions'); bar.appendChild(save); bar.appendChild(cancel); box.appendChild(bar);
    box.hidden = false; box.scrollIntoView({ block: 'start' });
  }

  function renderFixList() {
    var all = (fixesData && fixesData.fixes) || [];
    var q = ($('fx-q').value || '').trim().toLowerCase();
    var list = all.filter(function (f) { return !q || (f.text + ' ' + (f.labels || []).join(' ')).toLowerCase().indexOf(q) >= 0; });
    var box = $('fixTable'); clear(box);
    $('fixCount').textContent = list.length + ' of ' + all.length + ' fix(es)';
    if (!list.length) { box.appendChild(el('p', all.length ? 'No fix matches.' : 'No fixes yet. Set an incident to Resolved and write what fixed it.', 'mut')); return; }
    box.appendChild(table(['Fix', 'For', 'Worked', 'Players told', ''], list.map(function (f) {
      var tr = el('tr');
      tr.appendChild(el('td', f.text));
      var fo = el('td'); (f.labels || []).forEach(function (l) { fo.appendChild(el('div', l, 'mut')); }); tr.appendChild(fo);
      var uses = f.uses || [], last = uses[uses.length - 1] || {};
      var wk = el('td', f.count + '\u00d7'); wk.appendChild(el('div', 'last ' + (last.atMs ? fmtTime(last.atMs) : '?') + ' by ' + (last.by || '?'), 'mut'));
      var ob = el('div', null, 'actions');
      uses.slice(-5).reverse().forEach(function (u) {
        var b = el('button', u.incident.replace(/^\d{4}(\d\d)(\d\d)T(\d\d)(\d\d).*?Z_([A-Za-z0-9_]+)_.*$/, '$5 $2.$1 $3:$4'));
        b.title = u.incident;
        b.addEventListener('click', function () { openIncident(u.incident); });
        ob.appendChild(b);
      });
      wk.appendChild(ob); tr.appendChild(wk);
      tr.appendChild(el('td', f.tellPlayers ? 'yes' : 'no', f.tellPlayers ? '' : 'mut'));
      var act = el('td', null, 'actions');
      if (canAct) {
        var ed = el('button', 'Edit');
        ed.addEventListener('click', function () { openFixForm(f); });
        act.appendChild(ed);
        var del = el('button', 'Delete');
        confirmClick(del, 'Click again to delete', function () {
          post('/api/fixes/remove', { fixId: f.id }).then(function (r) { toast(r.message); fixesData = r; renderFixList(); }, function (e) { toast(e.message, true); });
        });
        act.appendChild(del);
      }
      tr.appendChild(act);
      return tr;
    })));
  }

  // ---------------------------------------------------------------- Mods

  var modsData = null;
  function renderMods() {
    var d = modsData || {};
    $('modRulesFile').textContent = d.rulesFile || 'mod-rules.json';
    var hits = $('modHits'); clear(hits);
    (d.problems || []).forEach(function (p) { para(hits, 'Mod rules: ' + p, 'warn'); });
    if ((d.hits || []).length) {
      hits.appendChild(el('h3', 'Warnings from your mod rules'));
      simpleTable(hits, ['Severity', 'Rule', 'What'], d.hits.map(function (x) { return [x.severity, x.rule, x.message]; }));
    } else if (d.ruleCount) hits.appendChild(el('p', 'None of your ' + d.ruleCount + ' mod rule(s) apply to this server.', 'mut'));
    else hits.appendChild(el('p', 'No mod rules yet. Add your own in ' + (d.rulesFile || 'mod-rules.json') + ' (conflict, requires, minVersion).', 'mut'));
    var q = ($('mo-q').value || '').trim().toLowerCase();
    var mods = (d.mods || []).filter(function (m) { return !q || m.id.indexOf(q) >= 0; });
    $('modCount').textContent = mods.length + ' of ' + (d.mods || []).length + ' mod(s)';
    var t = $('modTable'); clear(t);
    if (!mods.length) t.appendChild(el('p', (d.mods || []).length ? 'No mod matches.' : 'The server has not reported its mod list.', 'mut'));
    else simpleTable(t, ['Mod id', 'Version'], mods.slice(0, 600).map(function (m) { return [m.id, m.version || '-']; }));
  }
  function loadMods() {
    return api('/api/mods').then(function (d) { modsData = d; renderMods(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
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
        d.appendChild(el('div', 'Worked ' + f.count + ' time(s), last ' + (last.atMs ? fmtTime(last.atMs) : '?') + ' by ' + (last.by || '?') + (f.fromHere ? ' (recorded on this incident)' : '') + '. For: ' + (f.matched || []).join('; '), 'mut'));
        if (f.tellPlayers) d.appendChild(el('div', 'Players with a matching crash are told this when they join.', 'mut'));
        var bar = el('div', null, 'actions');
        if (canAct && !f.fromHere) {
          var ok = el('button', 'This fix worked here', 'primary');
          ok.title = 'Count this fix for this incident too, without writing it again.';
          ok.addEventListener('click', function () {
            ok.disabled = true;
            post('/api/fix/worked', { id: id, fixId: f.id }).then(function (r) { toast(r.message); again(r.detail); }, function (e) { ok.disabled = false; toast(e.message, true); });
          });
          bar.appendChild(ok);
        }
        (f.uses || []).slice(-5).forEach(function (u) {
          if (u.incident === id) return;
          var b = el('button', 'Open ' + u.incident.replace(/^\d{4}(\d\d)(\d\d)T(\d\d)(\d\d).*?Z_([A-Za-z0-9_]+)_.*$/, '$5 $2.$1 $3:$4'));
          b.addEventListener('click', function () { openIncident(u.incident); });
          bar.appendChild(b);
        });
        d.appendChild(bar);
        box.appendChild(d);
      });
    }
    if (!canAct || resp.status !== 'resolved') return;
    var form = el('details', null, 'note');
    form.open = !known.length;
    form.appendChild(el('summary', known.length ? 'Something else fixed it?' : 'What fixed it?'));
    if (known.length) form.appendChild(el('p', 'A new text is saved as its own fix; the suggested fixes above are not changed.', 'mut'));
    if (!targets.length) { form.appendChild(el('p', 'Nothing to attach a fix to yet: attach and analyze a log first, or wait for the player\'s mod list.', 'mut')); box.appendChild(form); return; }
    var txt = textarea('e.g. "Updated Create to 6.0.4 on the client"', 2); txt.maxLength = 300;
    form.appendChild(txt);
    form.appendChild(el('p', 'It belongs to:', 'mut'));
    var boxes = [];
    targets.forEach(function (t) {
      var cb = el('input'); cb.type = 'checkbox'; cb.checked = t.role === 'root';
      var lb = el('label', ' ' + t.label + (t.role === 'root' ? '' : t.role === 'diff' ? '  (mod difference)' : '  (' + t.role + ')'), t.role === 'root' ? '' : 'mut');
      lb.insertBefore(cb, lb.firstChild);
      var row = el('div'); row.appendChild(lb); form.appendChild(row);
      boxes.push([cb, t.key]);
    });
    var tell = el('input'); tell.type = 'checkbox'; tell.checked = true;
    var tl = el('label', ' Tell players this fix when they join after a matching crash (they see this text)'); tl.insertBefore(tell, tl.firstChild);
    var tr = el('div'); tr.appendChild(tl); form.appendChild(tr);
    var save = el('button', 'Save fix', 'primary');
    save.addEventListener('click', function () {
      var keys = boxes.filter(function (x) { return x[0].checked; }).map(function (x) { return x[1]; });
      post('/api/fix', { id: id, text: txt.value, targets: keys, tellPlayers: tell.checked }).then(function (r) { toast(r.message); again(r.detail); }, function (e) { toast(e.message, true); });
    });
    var bar = el('div', null, 'actions'); bar.appendChild(save); form.appendChild(bar);
    box.appendChild(form);
  }

  // The player's game session (parsed from the client companion's session report on the server). Untrusted, so text only.
  function renderSession(box, s) {
    h3(box, 'Game session');
    para(box, 'Sent by ' + (s.from || 'the player') + '\'s game. The server cannot check these details.', 'mut');
    (s.warnings || []).forEach(function (w) { para(box, w, 'warn'); });
    kv(box, (s.rows || []).map(function (r) { return [r.label, r.ms ? fmtTime(r.ms) + (r.text.indexOf(' (') > 0 ? r.text.slice(r.text.indexOf(' (')) : '') : r.text]; }));
    var args = s.jvmArgs || [];
    if (args.length) {
      var d = el('details'); d.appendChild(el('summary', 'Java arguments (' + args.length + ')', 'mut'));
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

  // ---------------------------------------------------------------- Alerts

  function alertTable(box, list) {
    var rows = list.slice(0, 40).map(function (a) {
      var p = a.p, repeat = a.repeat;
      var tr = el('tr');
      var sv = el('td'); sv.appendChild(sevChip(a.sev)); tr.appendChild(sv);
      var where = el('td');
      where.appendChild(document.createTextNode(dimName(p.dim) + '  chunk ' + p.cx + ', ' + p.cz));
      where.appendChild(el('div', 'blocks ~' + p.blockX + ', ' + p.blockZ, 'mut'));
      if (p.crashReports) {
        var ty = (p.crashReportTypes || []).map(function (t) { return t.type + ' (' + t.kind + (t.count > 1 ? ', ' + t.count + '\u00d7' : '') + ')'; }).join(', ');
        where.appendChild(el('div', (p.fromCrashReports ? 'Only from crash reports: ' : 'Crash reports confirm it: ') + p.crashReports + ' report(s) name ' + ty + ' at ' + p.crashBlockX + ' ' + p.crashBlockY + ' ' + p.crashBlockZ, 'warn'));
      }
      tr.appendChild(where);
      var pl = el('td', repeat ? (p.incidents + ' incidents, one player') : (p.players + ' players'));
      pl.appendChild(el('div', (p.playerNames || []).slice(0, 8).join(', '), 'mut'));
      tr.appendChild(pl);
      var act = el('td', null, 'actions');
      var cmd = '/execute in ' + p.dim + ' run tp @s ' + p.blockX + ' ~ ' + p.blockZ;
      var copy = el('button', 'Copy tp command');
      copy.addEventListener('click', function () { copyText(cmd); });
      act.appendChild(copy);
      if (canTeleport) act.appendChild(tpButton(p.dim, p.cx, p.cz));
      if (canAct) {
        var dis = el('button', 'Dismiss');
        dis.title = 'Hide this alert. It comes back if more ' + (repeat ? 'incidents' : 'players') + ' are affected.';
        dis.addEventListener('click', function () {
          post('/api/suspect/dismiss', { kind: repeat ? 'repeat' : 'suspect', dim: p.dim, cx: p.cx, cz: p.cz })
            .then(function (r) { toast(r.message); refresh(); }, function (e) { toast(e.message, true); });
        });
        act.appendChild(dis);
      }
      tr.appendChild(act);
      tr.appendChild(el('td', p.score));
      var be = el('td');
      (p.blockEntitiesHere || []).slice(0, 6).forEach(function (b2) { be.appendChild(el('div', b2.type + ' x' + b2.count)); });
      tr.appendChild(be);
      var notes = el('td');
      notes.appendChild(el('div', repeat ? 'repeat spot' : 'shared by players', 'mut'));
      if (p.popularArea) notes.appendChild(el('div', 'popular area (many players pass here anyway)', 'warn'));
      if (p.plotLike) notes.appendChild(el('div', 'Sable plot-like coordinates', 'warn'));
      if (!repeat && p.excessPlayers !== undefined) notes.appendChild(el('div', 'excess over chance: ' + p.excessPlayers, 'mut'));
      tr.appendChild(notes);
      return tr;
    });
    box.appendChild(table(['Severity', 'Where', 'Who', 'Actions', 'Score', 'Block entities here', 'Notes'], rows));
  }

  function renderAlerts() {
    var box = $('suspects'); clear(box);
    var sevF = $('al-sev').value;
    var all = activeAlerts();
    var list = sevF ? all.filter(function (a) { return a.sev === sevF; }) : all;
    h3(box, 'Places');
    if (!list.length) box.appendChild(el('p', all.length ? 'No alert has that severity.' : 'No active alerts. A place becomes an alert when enough different players end up near it, or one player repeats it 3 or more times.', 'mut'));
    else alertTable(box, list);
    if (canTeleport && list.length) box.appendChild(el('p', 'Teleport runs as you, with your own permissions.', 'mut'));
    var mAll = modAlerts(), mList = sevF ? mAll.filter(function (m) { return m.sev === sevF; }) : mAll;
    h3(box, 'Mods');
    if (!mList.length) box.appendChild(el('p', mAll.length ? 'No mod alert has that severity.' : 'No mod alerts. A mod becomes an alert when the analysis of attached logs names it as the cause in several incidents, or several affected players are missing it or have a different version than the server.', 'mut'));
    else modAlertTable(box, mList);
    var dm = last.dismissed || [];
    if (dm.length) {
      h3(box, 'Dismissed (' + dm.length + ')');
      para(box, 'Hidden from this list and from Discord alerts. A dismissed alert comes back by itself if more players (or, for repeat spots, more incidents) are affected than when it was dismissed.', 'mut');
      box.appendChild(table(['Where', 'Kind', 'Count when dismissed', 'By', ''], dm.map(function (d) {
        var tr = el('tr');
        var isMod = d.kind === 'mod';
        tr.appendChild(el('td', isMod ? 'mod ' + d.mod : dimName(d.dim) + '  chunk ' + d.cx + ', ' + d.cz));
        tr.appendChild(el('td', isMod ? (d.modKind === 'blamed' ? 'mod named as cause' : 'mod difference') : (d.kind === 'repeat' ? 'repeat spot' : 'shared chunk')));
        var unit = isMod ? (d.modKind === 'blamed' ? ' incidents' : ' players') : (d.kind === 'repeat' ? ' incidents' : ' players');
        tr.appendChild(el('td', d.count + unit + (d.now !== undefined ? ' (now ' + d.now + ')' : '')));
        tr.appendChild(el('td', d.by + ', ' + fmtTime(d.atMs)));
        var act = el('td', null, 'actions');
        if (canAct) {
          var rb = el('button', 'Restore');
          rb.addEventListener('click', function () {
            post('/api/suspect/restore', { kind: d.kind, dim: d.dim, cx: d.cx, cz: d.cz })
              .then(function (r) { toast(r.message); refresh(); }, function (e) { toast(e.message, true); });
          });
          act.appendChild(rb);
        }
        tr.appendChild(act);
        return tr;
      })));
    }
    var sm = last.suspects.summary || {};
    if (sm.incidentsInWindow !== undefined) para(box, sm.incidentsInWindow + ' incident(s) in the last ' + sm.windowDays + ' days; ' + (sm.incidentsWithoutTrail || 0) + ' had no position trail and are not counted here.', 'mut');
  }

  function renderTypes() {
    var box = $('types'); clear(box);
    var types = (last.suspects && last.suspects.blockEntityTypes) || [];
    if (!types.length) { box.appendChild(el('p', 'Nothing ranked yet.', 'mut')); return; }
    var rows = types.slice(0, 15).map(function (r) {
      var tr = el('tr');
      [r.type, r.players, r.incidents, r.avgCountNearby, r.lift !== undefined ? r.lift + 'x' : 'needs 20 control samples'].forEach(function (v) { tr.appendChild(el('td', v)); });
      return tr;
    });
    box.appendChild(table(['Type', 'Players', 'Incidents', 'Avg nearby', 'Lift vs normal play'], rows));
  }

  // ---------------------------------------------------------------- Incidents

  function filteredEvents() {
    var q = $('ev-q').value.trim().toLowerCase(), cat = $('ev-cat').value, st = $('ev-status').value, range = parseInt($('ev-range').value, 10) || 0;
    var now = Date.now();
    return last.incidents.filter(function (i) {
      if (cat && i.category !== cat) return false;
      if (st && i.status !== st) return false;
      if (range && now - i.timeMs > range) return false;
      if (q && (String(i.name).toLowerCase().indexOf(q) < 0 && String(i.id).toLowerCase().indexOf(q) < 0)) return false;
      return true;
    });
  }

  function renderEvents() {
    var cs = $('ev-cat'), have = {};
    Array.prototype.forEach.call(cs.options, function (o) { have[o.value] = 1; });
    last.incidents.forEach(function (i) { if (!have[i.category]) { have[i.category] = 1; var o = el('option', kindName(i.category)); o.value = i.category; cs.appendChild(o); } });
    var box = $('incidents'); clear(box);
    var list = filteredEvents();
    if (!list.length) { box.appendChild(el('p', last.incidents.length ? 'No incident matches the filters.' : 'None recorded.', 'mut')); return; }
    var rows = list.slice(0, 300).map(function (i) {
      var tr = el('tr', null, 'click');
      tr.appendChild(el('td', fmtTime(i.timeMs)));
      var sv = el('td'); sv.appendChild(sevChip(sevOfIncident(i))); tr.appendChild(sv);
      tr.appendChild(el('td', incName(i)));
      tr.appendChild(el('td', kindName(i.category)));
      var st = el('td'); st.appendChild(stChip(i.status)); tr.appendChild(st);
      tr.appendChild(el('td', i.lastDim ? dimName(i.lastDim) + ' ' + i.lastCx + ', ' + i.lastCz : ''));
      tr.appendChild(el('td', dur(i.sessionMs)));
      tr.appendChild(el('td', (i.tickets || 0) + ' / ' + (i.notes || 0) + ' / ' + (i.logs || 0)));
      var act = el('td', null, 'actions');
      if (canTeleport && i.lastDim) act.appendChild(tpButton(i.lastDim, i.lastCx, i.lastCz));
      tr.appendChild(act);
      tr.addEventListener('click', function () { openIncident(i.id); });
      return tr;
    });
    box.appendChild(table(['Time', 'Severity', 'Player', 'Type', 'Status', 'Last chunk', 'Time in game', 'Tickets / notes / logs', ''], rows));
    box.appendChild(el('p', list.length + ' incident(s)' + (list.length > 300 ? ', first 300 shown (export for all)' : '') + '. Click a row to open the incident.', 'mut'));
  }

  // ---------------------------------------------------------------- Rules

  var rulesData = null, rulesAt = 0;
  function loadRules(force) {
    if (!force && rulesData && Date.now() - rulesAt < 60000) { renderRules(); return; }
    api('/api/rules').then(function (r) { setRules(r); }, function (e) { toast(e.message, true); });
    api('/api/rules/unmatched').then(renderUnmatched, function (e) { if (e.message !== 'auth') toast(e.message, true); });
  }

  function reEscape(s) { return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'); }
  function renderUnmatched(d) {
    var box = $('unmatched'); clear(box);
    var list = (d && d.unmatched) || [];
    if (!list.length) { box.appendChild(el('p', 'Every analyzed crash report has at least one probable cause. Nice.', 'mut')); return; }
    box.appendChild(table(['Exception', 'Crash reports', ''], list.slice(0, 50).map(function (g) {
      var tr = el('tr');
      var ex = el('td'); ex.appendChild(el('div', g.exception, 'code')); if (g.description && g.description !== g.exception) ex.appendChild(el('div', g.description, 'mut')); tr.appendChild(ex);
      var n = el('td', String(g.count));
      var ob = el('div', null, 'actions');
      (g.incidents || []).slice(0, 4).forEach(function (id) {
        var b = el('button', id.replace(/^\d{4}(\d\d)(\d\d)T(\d\d)(\d\d).*?Z_([A-Za-z0-9_]+)_.*$/, '$5 $2.$1 $3:$4')); b.title = id;
        b.addEventListener('click', function () { openIncident(id); });
        ob.appendChild(b);
      });
      n.appendChild(ob); tr.appendChild(n);
      var act = el('td', null, 'actions');
      if (canAct) {
        var mk = el('button', 'Make a rule');
        mk.addEventListener('click', function () {
          // Pattern: the exception text up to the first number, escaped, so the same crash matches with other values.
          var base = g.exception.replace(/\d.*$/, '').slice(0, 160).trim();
          var slug = base.replace(/^.*?([A-Za-z]+(?:Exception|Error))/, '$1').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 40) || 'crash';
          openRuleForm({ id: 'staff.' + slug, title: g.description || base, severity: 'error', role: 'root', applies: ['crash-report'], match: reEscape(base), explanation: '', action: '' }, false, true);
        });
        act.appendChild(mk);
      }
      tr.appendChild(act);
      return tr;
    })));
  }
  function setRules(r) { rulesData = r; rulesAt = Date.now(); renderRules(); }

  function field(box, label, node, hint) {
    var d = el('div', null, 'row');
    d.appendChild(el('label', label + ' ', 'mut'));
    d.appendChild(node);
    if (hint) d.appendChild(el('div', hint, 'mut'));
    box.appendChild(d);
    return node;
  }
  function select(opts, val) {
    var s = el('select');
    opts.forEach(function (o) { var op = el('option', o[1]); op.value = o[0]; s.appendChild(op); });
    s.value = val; return s;
  }

  // The add / edit form. rule = a staff rule or built-in rule object to edit, or null for a new one.
  function openRuleForm(rule, isBuiltin, prefill) {
    var box = $('ruleForm'); clear(box);
    var editing = !!rule && !prefill; rule = rule || {};
    box.appendChild(el('h3', editing ? (isBuiltin ? 'Edit built-in rule ' : 'Edit rule ') + rule.id : (prefill ? 'New rule for this crash' : 'Add a rule')));
    if (prefill) box.appendChild(el('p', 'Filled in from the crash. Check the pattern with "Test on sample" (paste the crash report), write what it means and what to do, then save.', 'mut'));
    if (isBuiltin) box.appendChild(el('p', 'Your version is saved in ' + ((rulesData && rulesData.file) || 'rules.json') + ' and replaces the built-in one. "Reset to built-in" undoes it.', 'mut'));
    var id = field(box, 'Id', input('text', 'staff.my-rule', '16em'), 'Letters, digits, dot, dash, underscore. Using the id of a built-in rule replaces that rule.');
    id.maxLength = 80; id.value = rule.id || ''; if (editing) id.readOnly = true;
    var title = field(box, 'Title', input('text', 'Short headline', '28em')); title.maxLength = 200; title.value = rule.title || '';
    var sev = field(box, 'Severity', select([['info', 'info'], ['warn', 'warn'], ['error', 'error'], ['critical', 'critical']], rule.severity || 'warn'));
    var role = field(box, 'Role', select([['root', 'root: probable cause'], ['fallout', 'fallout: knock-on effect'], ['info', 'info: worth knowing'], ['noise', 'noise: known harmless']], rule.role || 'info'));
    var ap = rule.applies && rule.applies.length === 1 ? (rule.applies[0] === 'log' ? 'log' : 'crash') : 'both';
    var applies = field(box, 'Applies to', select([['both', 'logs and crash reports'], ['log', 'logs only'], ['crash', 'crash reports only']], ap));
    var match = field(box, 'Pattern', input('text', 'text or regular expression that appears in a log line', '34em'), 'A Java regular expression, matched against each log line. Plain text works too (special characters like ( ) [ ] . need a backslash before them).');
    match.maxLength = 1000; match.value = rule.match || '';
    var ic = el('input'); ic.type = 'checkbox'; ic.checked = !!rule.ignoreCase;
    var icl = el('label', ' ignore upper/lower case', 'mut'); icl.insertBefore(ic, icl.firstChild); box.appendChild(icl);
    var expl = textarea('What this means, in plain words', 3); expl.maxLength = 1500; expl.value = rule.explanation || ''; field(box, 'Explanation', expl);
    var act = textarea('What staff should do about it', 3); act.maxLength = 1500; act.value = rule.action || ''; field(box, 'What to do', act);
    var notes = textarea('Optional: context for other staff about this rule', 3); notes.maxLength = 1500; notes.value = rule.notes || '';
    field(box, 'Staff notes', notes, 'Shown with this rule\'s findings. Logs analyzed before a change keep the old notes until you re-run their analysis.');
    var sample = textarea('Optional: paste a few log lines here to test the pattern before saving', 5);
    field(box, 'Test', sample);
    var out = el('div');
    function body() {
      return { id: id.value.trim(), title: title.value.trim(), severity: sev.value, role: role.value, applies: applies.value, match: match.value, ignoreCase: ic.checked, explanation: expl.value, action: act.value, notes: notes.value, scope: rule.scope || '' };
    }
    var test = el('button', 'Test on sample');
    test.addEventListener('click', function () {
      if (!sample.value.trim()) { toast('Paste some sample text first.', true); return; }
      var b = body(); b.sample = sample.value;
      post('/api/rules/test', b).then(function (r) {
        fixHints = null;
        clear(out); out.appendChild(el('h3', 'Test result'));
        var rep = r.report || {}; var n = (rep.root || []).length + (rep.fallout || []).length + (rep.info || []).length;
        if (!n) out.appendChild(el('p', 'The rule did not match anything in the sample.', 'warn')); else renderReport(out, rep);
      }, function (e) { toast(e.message, true); });
    });
    var save = el('button', 'Save rule', 'primary');
    save.addEventListener('click', function () {
      post('/api/rules/save', body()).then(function (r) { toast(r.message); box.hidden = true; clear(box); setRules(r); }, function (e) { toast(e.message, true); });
    });
    var cancel = el('button', 'Cancel');
    cancel.addEventListener('click', function () { box.hidden = true; clear(box); });
    var bar = el('div', null, 'actions'); bar.appendChild(test); bar.appendChild(save); bar.appendChild(cancel);
    box.appendChild(bar); box.appendChild(out);
    box.hidden = false; box.scrollIntoView({ block: 'start' });
  }

  function renderRules() {
    if (!rulesData) return;
    $('rulesFile').textContent = rulesData.file || 'rules.json';
    $('ru-add').hidden = !canAct;
    var pb = $('rulesProblems'); clear(pb);
    (rulesData.problems || []).forEach(function (p) { pb.appendChild(el('p', 'Rules problem: ' + p, 'warn')); });
    if (rulesData.fileProblem) pb.appendChild(el('p', rulesData.fileProblem, 'warn'));
    var staff = {}, builtin = {};
    (rulesData.staff || []).forEach(function (r) { staff[r.id] = r; });
    (rulesData.builtinIds || []).forEach(function (id) { builtin[id] = true; });
    var q = $('ru-q').value.trim().toLowerCase(), sv = $('ru-sev').value;
    var active = (rulesData.rules || []).slice();
    (rulesData.staff || []).forEach(function (r) {
      if (!r.disabled) return;
      active.push({ id: r.id, severity: r.severity || 'warn', role: r.role || 'info', title: r.title || r.id, explanation: r.explanation, action: r.action,
        appliesTo: !r.applies || r.applies.length !== 1 ? 'log + crash report' : (r.applies[0] === 'log' ? 'log' : 'crash report'), off: true });
    });
    var rules = active.filter(function (r) {
      if (sv && r.severity !== sv) return false;
      return !q || (r.id + ' ' + r.title).toLowerCase().indexOf(q) >= 0;
    });
    var box = $('rulesTable'); clear(box);
    if (!rules.length) box.appendChild(el('p', 'No rule matches.', 'mut'));
    else {
      var t = el('table'), h = el('tr');
      ['Severity', 'Id', 'Title', 'Role', 'Applies to', 'Source'].forEach(function (x) { h.appendChild(el('th', x)); });
      t.appendChild(h);
      rules.forEach(function (r) {
        var mine = staff[r.id];
        var tr = el('tr', null, 'click'), s = el('td'); s.appendChild(sevChip(r.severity)); tr.appendChild(s);
        tr.appendChild(el('td', r.id, 'code')); tr.appendChild(el('td', r.title)); tr.appendChild(el('td', r.role));
        var isBuiltin = !!builtin[r.id];
        var src = mine ? (isBuiltin ? 'built-in (edited)' : 'staff') : 'built-in';
        tr.appendChild(el('td', r.appliesTo)); tr.appendChild(el('td', src + (r.off ? ' (disabled)' : ''), mine && !r.off ? '' : 'mut'));
        if (r.off) tr.className = 'click mut';
        var dr = el('tr', null, 'ruledetail'); dr.hidden = true;
        var td = el('td'); td.colSpan = 6;
        td.appendChild(el('p', r.explanation || 'No explanation.'));
        if (r.action) td.appendChild(el('p', 'What to do: ' + r.action, 'mut'));
        if (mine && mine.notes) td.appendChild(el('p', 'Staff notes: ' + mine.notes));
        if (canAct) {
          var bar = el('div', null, 'actions');
          if (mine) {
            var ed = el('button', 'Edit'); ed.addEventListener('click', function () { openRuleForm(mine, isBuiltin); });
            var del = el('button', isBuiltin ? 'Reset to built-in' : 'Delete');
            confirmClick(del, isBuiltin ? 'Click again to undo your changes' : 'Click again to delete', function () {
              post('/api/rules/delete', { id: r.id }).then(function (x) { toast(x.message); setRules(x); }, function (e) { toast(e.message, true); });
            });
            var tg = el('button', r.off ? 'Enable' : 'Disable');
            tg.addEventListener('click', function () {
              post('/api/rules/disable', { id: r.id, disabled: !r.off }).then(function (x) { toast(x.message); setRules(x); }, function (e) { toast(e.message, true); });
            });
            bar.appendChild(ed); bar.appendChild(tg); bar.appendChild(del);
          } else {
            var edb = el('button', 'Edit');
            edb.addEventListener('click', function () { openRuleForm(r, true); });
            bar.appendChild(edb);
            var off = el('button', 'Disable');
            off.addEventListener('click', function () {
              post('/api/rules/disable', { id: r.id, disabled: true }).then(function (x) { toast(x.message); setRules(x); }, function (e) { toast(e.message, true); });
            });
            bar.appendChild(off);
          }
          td.appendChild(bar);
        }
        dr.appendChild(td);
        tr.addEventListener('click', function () { dr.hidden = !dr.hidden; });
        t.appendChild(tr); t.appendChild(dr);
      });
      box.appendChild(t);
      box.appendChild(el('p', rules.length + ' rule(s). Click one for its explanation.', 'mut'));
    }
    var offs = rulesData.disabled || [];
    if (offs.length) {
      box.appendChild(el('h3', 'Disabled built-in rules (' + offs.length + ')'));
      offs.forEach(function (id) {
        var d = el('div', null, 'actions'); d.appendChild(el('span', id + '  ', 'code'));
        if (canAct) {
          var on = el('button', 'Enable');
          on.addEventListener('click', function () {
            post('/api/rules/disable', { id: id, disabled: false }).then(function (x) { toast(x.message); setRules(x); }, function (e) { toast(e.message, true); });
          });
          d.appendChild(on);
        }
        box.appendChild(d);
      });
    }
  }

  // ---------------------------------------------------------------- shell

  function render(s) {
    var me = s.me || {};
    canAct = !!me.canAct;
    canTeleport = !!me.canTeleport;
    var who = $('who');
    who.hidden = false;
    if (me.role === 'staff') {
      var left = me.expiresInMs ? Math.max(1, Math.round(me.expiresInMs / 86400000)) + ' days left' : 'no expiry';
      who.textContent = me.name + ' (personal link, ' + left + ')';
    } else who.textContent = 'shared token';
    $('noactions').hidden = canAct;
    last = { incidents: s.incidents || [], suspects: s.suspects || {}, dismissed: s.dismissed || [], live: s.live || {} };
    $('susCount').textContent = (activeAlerts().length + modAlerts().length) || '';
    $('susCount').title = 'Active alerts';
    var open = last.incidents.filter(function (i) { return i.status === 'new' || i.status === 'investigating'; }).length;
    $('incCount').textContent = open || '';
    $('incCount').title = 'Open incidents (new or investigating)';
    renderChips(s); renderOverview(); renderAlerts(); renderTypes(); renderEvents();
    loadStats();
    if (currentTab === 'mods') loadMods();
  }

  function refresh() {
    return api('/api/state').then(render, function (e) { if (e.message !== 'auth') toast(e.message, true); });
  }

  function enter() {
    $('login').hidden = true; $('app').hidden = false; $('signout').hidden = false; $('tabs').hidden = false;
    buildAnalyzeForm();
    closeIncident();
    showTab(load('cf-tab') || 'overview');
    refresh().then(function () { if (pendingIncident) { var p = pendingIncident; pendingIncident = ''; openIncident(p); } });
    if (timer) clearInterval(timer);
    timer = setInterval(refresh, 10000);
  }

  $('loginform').addEventListener('submit', function (ev) {
    ev.preventDefault();
    token = $('token').value.trim();
    $('token').value = '';
    api('/api/state').then(function (s) { store('cf-token', token); enter(); render(s); }, function (e) { if (e.message !== 'auth') $('loginerr').textContent = e.message; });
  });
  $('signout').addEventListener('click', function () {
    api('/api/logout', { method: 'POST' }).then(function () {}, function () {}).then(function () { signOut(''); });
  });
  function showTab(name) {
    if (TABS.indexOf(name) < 0) name = 'overview';
    currentTab = name;
    if (openId) closeIncident(true);
    store('cf-tab', name);
    TABS.forEach(function (t) { $('tab-' + t).hidden = t !== name; });
    Array.prototype.forEach.call(document.querySelectorAll('#tabs button'), function (b) { b.setAttribute('aria-selected', b.getAttribute('data-tab') === name ? 'true' : 'false'); });
    if (name === 'rules') loadRules();
    if (name === 'mods') loadMods();
    if (name === 'fixes') loadFixes();
  }
  Array.prototype.forEach.call(document.querySelectorAll('#tabs button'), function (b) {
    b.addEventListener('click', function () { showTab(b.getAttribute('data-tab')); });
  });

  ['ev-q', 'ev-cat', 'ev-status', 'ev-range'].forEach(function (i) { $(i).addEventListener(i === 'ev-q' ? 'input' : 'change', renderEvents); });
  $('al-sev').addEventListener('change', renderAlerts);
  $('mo-q').addEventListener('input', renderMods);
  $('fx-q').addEventListener('input', renderFixList);
  $('ru-q').addEventListener('input', renderRules);
  $('ru-add').addEventListener('click', function () { openRuleForm(null); });
  $('ru-sev').addEventListener('change', renderRules);
  function stamp() { return new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19); }
  $('ev-csv').addEventListener('click', function () { download('crash-forensics-incidents-' + stamp() + '.csv', 'text/csv', eventsCsv(filteredEvents())); });
  $('rp-events').addEventListener('click', function () { download('crash-forensics-incidents-' + stamp() + '.csv', 'text/csv', eventsCsv(last.incidents)); });
  $('rp-alerts').addEventListener('click', function () { download('crash-forensics-alerts-' + stamp() + '.json', 'application/json', JSON.stringify({ alerts: last.suspects, dismissed: last.dismissed }, null, 2)); });
  function applyTheme(t) { document.documentElement.setAttribute('data-theme', t); }
  applyTheme(recall('cf-theme') === 'light' ? 'light' : 'dark');
  $('theme').addEventListener('click', function () {
    var t = document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
    applyTheme(t); keep('cf-theme', t);
  });

  // Staff link from /forensics panel: https://host/#session=TOKEN. The fragment never reaches the server or its logs;
  // it is moved to sessionStorage and removed from the address bar right away.
  var pendingIncident = '';
  var hm = /incident=([A-Za-z0-9_.-]{1,120})/.exec(location.hash || '');
  if (hm) pendingIncident = hm[1];
  var m = /session=([A-Za-z0-9_-]{20,100})/.exec(location.hash || '');
  if (m) { store('cf-token', m[1]); }
  if (m || hm) { try { history.replaceState(null, '', location.pathname + location.search); } catch (e) {} }

  var saved = load('cf-token');
  if (saved) { token = saved; api('/api/state').then(function (s) { enter(); render(s); }, function () { $('login').hidden = false; }); }
  else $('login').hidden = false;
})();
