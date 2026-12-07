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
  // a dependency problem: jump to what the server's mods declare about that mod
  var dep = f.values && (f.values.dep || '');
  if (dep && /^[a-z][a-z0-9_.-]{1,63}$/.test(dep)) {
    var jb = el('button', 'Find ' + dep + ' in the server and client pack');
    jb.addEventListener('click', function () {
      packQuery = dep; showTab('mods');
      setTimeout(function () { if (modsData) renderClientPack(modsData); var s = $('mods-pack'); if (s && s.scrollIntoView) s.scrollIntoView(); }, 300);
    });
    var bar = el('div', null, 'actions'); bar.appendChild(jb); d.appendChild(bar);
  }
  box.appendChild(d);
}
function renderReport(box, r, generic) {
  para(box, (r.type || 'log') + ', ' + (r.lines || 0) + ' lines' + (r.truncated ? ' (only part of it was read)' : ''), 'mut');
  var groups = [['Probable cause', r.root], ['Knock-on effects', r.fallout], ['Also noticed', r.info]];
  var any = false;
  var gen = {}; (generic || []).forEach(function (x) { gen[x] = 1; });
  groups.forEach(function (g) {
    var list = (g[1] || []).filter(function (f) { return !gen[f.rule]; });
    if (!list.length) return;
    any = true; h3(box, g[0]);
    list.forEach(function (f) { renderFinding(box, f); });
  });
  // what describes every crash (summary, thread, system): useful, but folded away
  var details = [].concat(r.root || [], r.fallout || [], r.info || []).filter(function (f) { return gen[f.rule]; });
  if (details.length) {
    any = true;
    var det = el('details', null, 'note'); det.appendChild(el('summary', 'Crash details (' + details.map(function (f) { return f.title; }).join(', ').slice(0, 120) + ')', 'mut'));
    details.forEach(function (f) { renderFinding(det, f); });
    box.appendChild(det);
  }
  (r.problems || []).forEach(function (p) { any = true; para(box, String(p), 'warn'); });
  if (!any) para(box, 'No known problem found.', 'mut');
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
// spark (when installed): start a profile or heap summary, and the links of the last runs
function sparkRow(box, sk) {
  var r = el('div', null, 'nowrow');
  r.appendChild(el('span', 'spark', 'mut'));
  var v = el('span', null, 'v');
  if (!sk.installed) { v.textContent = 'not installed (optional)'; v.className = 'v mut'; r.appendChild(v); box.appendChild(r); return; }
  v.appendChild(document.createTextNode(sk.busy ? 'running... ' : 'ready '));
  if (canAct) {
    [['Profile', 'profile', 'Records what the server spends its time on, then gives a link to spark\'s viewer'], ['Heap summary', 'heap', 'What fills the memory right now']].forEach(function (b) {
      var bt = el('button', b[0]); bt.title = b[2]; bt.disabled = !!sk.busy;
      bt.addEventListener('click', function () { bt.disabled = true; post('/api/spark/run', { what: b[1] }).then(function (x) { toast(x.message); }, function (e) { if (e.message !== 'auth') toast(e.message, true); bt.disabled = false; }); });
      v.appendChild(bt);
    });
  }
  r.appendChild(v); box.appendChild(r);
  (sk.runs || []).slice(0, 3).forEach(function (x) {
    var rr = el('div', null, 'nowrow');
    rr.appendChild(el('span', sinceText(x.atMs), 'mut'));
    var vv = el('span', null, 'v');
    if (/^https:\/\//.test(x.link)) { var a = el('a', x.what); a.href = x.link; a.target = '_blank'; a.rel = 'noopener noreferrer'; vv.appendChild(a); } else vv.appendChild(el('span', x.what));
    if (x.incident) { var ib = el('button', codeOf(x.incident)); ib.addEventListener('click', function () { openIncident(x.incident); }); vv.appendChild(ib); }
    else vv.appendChild(el('span', ' by ' + x.by, 'mut'));
    rr.appendChild(vv); box.appendChild(rr);
  });
}
// Text with https links turned into real links (everything else stays text).
function linkedText(text, cls) {
  var d = el('div', null, cls), re = /https:\/\/[^\s"'<>]+/g, at = 0, m;
  while ((m = re.exec(text))) {
    if (m.index > at) d.appendChild(document.createTextNode(text.slice(at, m.index)));
    var a = el('a', m[0]); a.href = m[0]; a.target = '_blank'; a.rel = 'noopener noreferrer'; d.appendChild(a);
    at = m.index + m[0].length;
  }
  if (at < text.length) d.appendChild(document.createTextNode(text.slice(at)));
  return d;
}
function renderNotes(box, id, notes, detailCb) {
  h3(box, 'Staff notes');
  if (!notes.length) para(box, 'No notes yet.', 'mut');
  notes.forEach(function (n) {
    var d = el('div', null, 'note');
    d.appendChild(el('div', n.author + ', ' + fmtTime(n.createdMs) + (n.editedMs ? ' (edited by ' + n.editedBy + ', ' + fmtTime(n.editedMs) + ')' : ''), 'mut'));
    var body = linkedText(n.text || '', 'notetext');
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
  if (!canHelp) return;
  var t = textarea('Add a note for other staff', 4);
  var add = el('button', 'Add note', 'primary');
  add.addEventListener('click', function () { post('/api/note', { id: id, text: t.value }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); }); });
  box.appendChild(t); box.appendChild(el('div', null, 'actions')).appendChild(add);
}

// Ticket links (e.g. Ticket King transcripts).
// Discord tickets the bot linked (by incident ID or staff's "Link this ticket"), with their messages; plus other transcript links.
function renderTickets(box, id, links, detailCb, dtickets) {
  h3(box, 'Discord tickets');
  dtickets = dtickets || [];
  if (!dtickets.length) para(box, 'None yet. When a player posts this ' + curNoun + '\'s ID in a Discord ticket, the bot links it here.', 'mut');
  dtickets.forEach(function (tk) {
    var card = el('div', null, 'note');
    var head = el('div', null, 'actions');
    var name = '#' + (tk.name || tk.channel);
    if (/^\d{15,21}$/.test(tk.guild || '') && /^\d{15,21}$/.test(tk.channel || '')) { var a = el('a', name); a.href = 'https://discord.com/channels/' + tk.guild + '/' + tk.channel; a.target = '_blank'; a.rel = 'noopener noreferrer'; head.appendChild(a); }
    else head.appendChild(el('span', name, 'code'));
    head.appendChild(el('span', 'linked by ' + (tk.linkedBy || '?') + ', ' + fmtTime(tk.linkedAtMs) + (tk.closedAtMs ? ' · closed ' + fmtTime(tk.closedAtMs) : ' · open'), 'mut'));
    if (canAct) {
      var un = el('button', 'Unlink');
      confirmClick(un, 'Click again to unlink', function () { post('/api/ticket/unlink', { id: id, channel: tk.channel }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); }); });
      head.appendChild(un);
    }
    card.appendChild(head);
    var msgs = tk.messages || [];
    var det = fold('ticket:' + id + ':' + tk.channel, 'note', msgs.length <= 6);
    det.appendChild(el('summary', msgs.length + ' message' + (msgs.length === 1 ? '' : 's') + (tk.truncated ? ' (the first 300 are kept)' : ''), 'mut'));
    msgs.slice().sort(function (x, y) { return (x.atMs || 0) - (y.atMs || 0); }).forEach(function (m) {
      var row = el('div', null, 'tmsg');
      var who = el('div', null, 'tmsg-h'); who.appendChild(el('b', m.author || '?')); if (m.bot) who.appendChild(el('span', ' bot', 'mut')); who.appendChild(el('span', '  ' + fmtShort(m.atMs), 'mut'));
      row.appendChild(who);
      if (m.text) row.appendChild(el('div', m.text, 'tmsg-t'));
      if ((m.files || []).length) row.appendChild(el('div', 'Files: ' + m.files.join(', '), 'mut'));
      det.appendChild(row);
    });
    card.appendChild(det);
    box.appendChild(card);
  });
  var other = fold('ticketlinks:' + id, 'note', links.length > 0);
  other.appendChild(el('summary', 'Other transcript links (' + links.length + ')', 'mut'));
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
  other.appendChild(ul);
  if (canHelp) {
    var i = input('url', 'https://... transcript link from another ticket system', '26em'); i.maxLength = 500;
    var add = el('button', 'Add link');
    add.addEventListener('click', function () { post('/api/ticket', { id: id, url: i.value.trim() }).then(function (r) { toast(r.message); detailCb(r.detail); }, function (e) { toast(e.message, true); }); });
    var f = el('div', null, 'actions'); f.appendChild(i); f.appendChild(add); other.appendChild(f);
  }
  box.appendChild(other);
}

// Attached logs: upload a file, paste text, or give an mclo.gs link.
function renderLogs(box, id, logs, analysis, detailCb) {
  h3(box, 'Attached logs');
  para(box, 'Logs are analyzed when added; findings show near the top. Links must point at a text file (mclo.gs and pastebin.com work).', 'mut');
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
      fetch('/api/log/download?id=' + encodeURIComponent(id) + '&file=' + encodeURIComponent(l.file), { headers: token ? { 'X-Panel-Token': token } : {}, cache: 'no-store', credentials: 'same-origin' }).then(function (r) {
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
  if (!canHelp) return;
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
  var more = fold('logmore:' + id, 'note', false);
  more.appendChild(el('summary', 'Paste text or give a link instead', 'mut'));
  box.appendChild(more);
  box = more;
  var t = textarea('Paste log text here', 6);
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
  var isReport = j.category === 'report';
  curNoun = isReport ? 'bug report' : 'incident';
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
    var delInc = el('button', 'Delete ' + curNoun);
    delInc.title = 'Removes the ' + curNoun + ' with its logs, notes and analysis. Cannot be undone.';
    confirmClick(delInc, 'Click again to delete it for good', function () {
      post('/api/incident/delete', { id: id }).then(function (r) { toast(r.message); closeIncident(); setTimeout(refresh, 600); }, function (e) { toast(e.message, true); });
    });
  }
  // Bug report for the mod's issue tracker (text to paste, or a zip with the files). Personal details are removed on the server.
  function bugUrl(fmt) { return '/api/incident/bugreport?id=' + encodeURIComponent(id) + '&format=' + fmt; }
  function getBlob(url) {
    return fetch(url, { headers: token ? { 'X-Panel-Token': token } : {}, cache: 'no-store', credentials: 'same-origin' }).then(function (r) {
      if (!r.ok) return r.json().catch(function () { return {}; }).then(function (e) { throw new Error(e.message || ('HTTP ' + r.status)); });
      return r.blob();
    });
  }
  var brText = el('button', 'Copy bug report');
  brText.title = (j.category === 'report'
    ? 'Issue text for the mod author: what the player wrote, staff notes, environment, errors from the attached logs and mod list.'
    : 'Issue text for the mod author: environment, likely cause, staff notes, crash report, errors and mod list.') + ' Player names and addresses are removed. Notes staff write on this ' + curNoun + ' are included.';
  brText.addEventListener('click', function () {
    getBlob(bugUrl('md')).then(function (b) { return b.text(); }).then(function (txt) {
      copyText(txt);
      var out = $('bugReportBox'); if (!out) return;
      clear(out); out.hidden = false;
      out.appendChild(el('p', 'Copied. Paste it into a new issue on the mod\'s issue tracker; the first line is a suggested title. Check it before posting.', 'mut'));
      var ta = textarea('', 12); ta.value = txt; ta.readOnly = true; out.appendChild(ta);
    }).catch(function (e) { toast(e.message, true); });
  });
  var brZip = el('button', 'Download bug report (.zip)');
  brZip.addEventListener('click', function () {
    getBlob(bugUrl('zip')).then(function (blob) {
      var url = URL.createObjectURL(blob), a = document.createElement('a');
      a.href = url; a.download = 'bug-report-' + id + '.zip';
      document.body.appendChild(a); a.click(); document.body.removeChild(a);
      setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
    }).catch(function (e) { toast(e.message, true); });
  });
  top.appendChild(brText); top.appendChild(brZip);
  // report straight to the mod author: their issue tracker, with the issue text filled in (GitHub) or copied
  (resp.issueTrackers || []).forEach(function (it) {
    var gh = /^https:\/\/github\.com\/([A-Za-z0-9_.-]+)\/([A-Za-z0-9_.-]+)/.exec(it.url);
    var b = el('button', 'Report to ' + it.mod);
    b.title = gh ? 'Opens a new issue on ' + gh[1] + '/' + gh[2] + ' with the bug report filled in (also copied).' : 'Opens ' + it.url + ' and copies the bug report text.';
    b.addEventListener('click', function () {
      var win = window.open('about:blank', '_blank');   // opened right away, so pop-up blockers allow it
      getBlob(bugUrl('md')).then(function (x) { return x.text(); }).then(function (md) {
        copyText(md);
        var m = /<!-- Suggested title: (.*?) -->/.exec(md), title = m ? m[1] : 'Crash';
        var body = md.replace(/<!--[\s\S]*?-->\s*/, '');
        var url = it.url;
        if (gh) {
          var base = 'https://github.com/' + gh[1] + '/' + gh[2] + '/issues/new?title=' + encodeURIComponent(title) + '&body=';
          var room = 7500 - base.length, enc = encodeURIComponent(body);
          if (enc.length > room) {
            var cut = body.slice(0, Math.floor(room / 3));
            enc = encodeURIComponent(cut + '\n\n_(cut: the full report is in your clipboard, paste it below)_');
          }
          url = base + enc;
        }
        if (win) win.location = url; else window.open(url, '_blank');
        toast('Bug report copied. ' + (gh ? 'Check the issue before posting.' : 'Paste it into a new issue there.'));
      }).catch(function (e) { if (win) win.close(); toast(e.message, true); });
    });
    top.appendChild(b);
  });
  if (delInc) { top.appendChild(el('span', null, 'spacer')); top.appendChild(delInc); }
  box.appendChild(top);
  var brBox = el('div', null, 'report'); brBox.id = 'bugReportBox'; brBox.hidden = true; box.appendChild(brBox);
  var p = j.player || {}, srv = j.server || {}, lk = j.lastKnown;
  var isServer = j.category === 'server';
  var noPlayer = isServer || j.category === 'lag' || j.category === 'health';
  box.appendChild(el('h2', isServer ? 'Server crash' : j.category === 'lag' ? 'Server lag' : j.category === 'health' ? 'Server health: ' + ((j.health && j.health.title) || '') : isReport ? 'Bug report from ' + (p.name || 'unknown player') : 'Incident: ' + (p.name || 'unknown player')));
  if (resp.code) {
    var cid = el('div', null, 'idrow'); cid.appendChild(el('span', isReport ? 'Report ID' : 'Incident ID', 'mut')); cid.appendChild(el('span', resp.code, 'code big-id'));
    cid.title = 'Folder: ' + id;
    var cp = el('button', 'Copy'); cp.title = 'Players see this ID and can give it in a Discord ticket; the bot then links the ticket here';
    cp.addEventListener('click', function () { try { navigator.clipboard.writeText(resp.code).then(function () { toast('Copied ' + resp.code); }); } catch (e) { toast(resp.code); } });
    cid.appendChild(cp);
    if (!noPlayer && p.name && /^[A-Za-z0-9_]{1,16}$/.test(p.name)) {
      var pp = el('button', 'Player page'); pp.title = 'Everything about ' + p.name;
      pp.addEventListener('click', function () { openPlayer(p.name); });
      cid.appendChild(pp);
      if (canHelp) {
        var ask = el('button', 'Ask for their log');
        ask.title = 'Shows ' + p.name + ' a "Send my log" link in game (now, or when they next join). Needs the client part of the mod.';
        ask.addEventListener('click', function () {
          ask.disabled = true;
          post('/api/incident/ask-log', { id: id }).then(function (r) { toast(r.message); again(r.detail); }, function (e) { toast(e.message, true); ask.disabled = false; });
        });
        cid.appendChild(ask);
      }
    }
    box.appendChild(cid);
  }
  // severity: one chip (automatic, or set by staff) with a small menu to change it, then the status
  var manual = resp.severityOverride, autoSev = resp.autoSeverity ? resp.autoSeverity.severity : sevOfIncident({ category: j.category });
  var badges = el('div', null, 'sevline');
  badges.appendChild(sevChip(manual ? manual.severity : autoSev, !!manual));
  badges.appendChild(el('span', manual ? 'set by ' + manual.by : 'automatic', 'mut'));
  if (canAct) {
    var sevSel = el('select', null, 'mini'); sevSel.title = 'Change the severity. Automatic goes back to the computed one (' + autoSev + ').';
    [['', 'change'], ['auto', 'Automatic (' + autoSev + ')'], ['critical', 'Critical'], ['high', 'High'], ['medium', 'Medium'], ['low', 'Low']].forEach(function (o) {
      var op = el('option', o[1]); op.value = o[0]; sevSel.appendChild(op);
    });
    sevSel.addEventListener('change', function () {
      var v = sevSel.value; if (!v) return;
      post('/api/severity', { id: id, severity: v }).then(function (r) { toast(r.message); again(r.detail); }, function (e) { toast(e.message, true); sevSel.value = ''; });
    });
    badges.appendChild(sevSel);
  }
  badges.appendChild(stChip(resp.status || 'new'));
  box.appendChild(badges);
  var sb = el('div', null, 'statusbar');
  STATUS_ORDER.forEach(function (st) {
    var b = el('button', STATUS[st]);
    b.setAttribute('aria-pressed', (resp.status || 'new') === st ? 'true' : 'false');
    b.disabled = !canAct;
    b.addEventListener('click', function () { post('/api/status', { id: id, status: st }).then(function (r) { toast(st === 'resolved' ? r.message + ' Write below what fixed it.' : r.message); again(r.detail); }, function (e) { toast(e.message, true); }); });
    sb.appendChild(b);
  });
  box.appendChild(sb);
  if (resp.autoSeverity) {
    var why = fold('why:' + id); why.appendChild(el('summary', 'Why is the automatic severity ' + resp.autoSeverity.severity + '?', 'mut'));
    var wl = el('ul'); (resp.autoSeverity.reasons || []).forEach(function (r) { wl.appendChild(el('li', r)); }); why.appendChild(wl);
    why.appendChild(el('p', 'Scoring: 0 low, 1-2 medium, 3 high, 4 or more critical. A severity set by staff replaces it.', 'mut'));
    box.appendChild(why);
  }
  if (!isReport) para(box, kindName(j.category) + (KINDS[j.category] ? ' - ' + KINDS[j.category][1] : ''));
  kv(box, [
    ['When', j.time ? fmtTime(Date.parse(j.time)) : ''],
    [noPlayer || j.category === 'client' ? 'What happened' : 'Reason the server logged', isReport ? '' : j.reason],
    ['Stage', isReport ? '' : noPlayer ? ({ running: 'While the server was running', loading: 'While the server was starting (mods loading)', unclean: 'Stopped without a clean shutdown', lag: 'Lag spike', tps: 'TPS drop', 'memory-spike': 'Memory spike', 'memory-full': 'Memory nearly full', 'memory-climb': 'Memory keeps climbing', entities: 'Entity build-up', 'mass-disconnect': 'Mass disconnect', 'disk-low': 'Disk space low', 'disk-filling': 'Disk filling up', 'world-growth': 'World folder growing fast', 'slow-start': 'Slow server start', 'cpu-high': 'Server using all the CPU', 'gc-pressure': 'Memory clean-up (GC) pauses', 'tick-spikes': 'Server stuttering' }[j.phase] || j.phase)
      : j.phase === 'play' ? 'In the game' : (j.phase === 'login' || j.phase === 'configuration' ? 'While joining (' + j.phase + ')' : j.phase)],
    ['Players online when it went down', isServer && j.playersOnline ? (j.playersOnline.length ? j.playersOnline.join(', ') : 'nobody') : ''],
    ['Server had been up for', isServer && j.serverUptimeMs !== undefined ? dur(j.serverUptimeMs) : ''],
    ['Time in the game before it ended', j.sessionMs !== undefined ? dur(j.sessionMs) : ''],
    ['Server speed', srv.msptAvg !== undefined ? srv.msptAvg + ' ms per tick (' + (srv.msptAvg > 50 ? 'lagging' : 'healthy') + '), ' + srv.playersOnline + (isServer ? ' player(s) online (last check before it went down)' : j.category === 'lag' || j.category === 'health' ? ' player(s) online' : ' other player(s) online') : '']
  ]);
  if (canAct && j.reason && (j.category === 'other' || j.category === 'timeout' || j.category === 'exception')) {
    var ig = el('div', null, 'actions'), igb = el('button', 'This message is normal: stop recording it');
    igb.title = 'Opens the ignored messages in the Rules tab with this message filled in, for you to check and add';
    igb.addEventListener('click', function () { ignoreFromIncident(j.reason); });
    ig.appendChild(igb); box.appendChild(ig);
  }

  if (isReport) renderBugReport(box, resp, j);
  renderFixes(box, resp, id, again);

  var an = resp.analysis || [];
  if (an.length) {
    var ah = el('h3', 'What the attached logs show'); ah.id = 'findings'; box.appendChild(ah);
    an.forEach(function (a) {
    var d = el('div', null, 'note'); d.appendChild(el('div', a.name, 'mut')); if (a.report) renderReport(d, a.report, resp.genericRules);
    // a crash report no rule explains: one click to a new rule, filled in from its exception
    var rep = a.report || {}, sum = (rep.info || []).filter(function (f) { return f.rule === 'crash.summary'; })[0];
    var exc = sum && sum.values ? (sum.values.exception || sum.values.what || '') : '';
    if (canAct && rep.type === 'crash-report' && !(rep.root || []).length && exc) {
      var mk = el('button', 'Make a rule for this crash');
      mk.title = 'Opens a new rule in the Rules tab, filled in from this crash, so the next one is explained';
      mk.addEventListener('click', function () {
        var base = exc.replace(/\d.*$/, '').slice(0, 160).trim();
        var slug = base.replace(/^.*?([A-Za-z]+(?:Exception|Error))/, '$1').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 40) || 'crash';
        showTab('rules');
        setTimeout(function () {
          openRuleForm({ id: 'staff.' + slug, title: (sum.values.what || base).slice(0, 200), severity: 'error', role: 'root', applies: ['crash-report'], match: reEscape(base), explanation: '', action: '' }, false, true, exc);
        }, 400);
      });
      var bar = el('div', null, 'actions'); bar.appendChild(mk); d.appendChild(bar);
    }
    box.appendChild(d);
  });
  }

  if ((j.notes || []).length) {
    h3(box, 'About this ' + curNoun);
    var ul = el('ul'); j.notes.forEach(function (n) { ul.appendChild(el('li', n)); }); box.appendChild(ul);
  }

  renderRelated(box, resp.similar || [], resp.id || j.id);
  var ctx = resp.context || [];
  if (ctx.length) { h3(box, 'Alerts for this place'); var cu = el('ul'); ctx.forEach(function (c) { cu.appendChild(el('li', c)); }); box.appendChild(cu); }

  if (j.health) renderHealth(box, j.health);
  if (j.lag) renderLag(box, j.lag);
  if (resp.session) renderSession(box, resp.session);
  if (resp.modDiff) renderModDiff(box, resp.modDiff, j.phase);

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

  if (j.playerActions) Object.keys(j.playerActions).sort().forEach(function (name) { renderActions(box, j.playerActions[name] || [], false, name); });
  var tr = j.trail;
  if (tr) {
    renderActions(box, tr.actions || [], isReport);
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
  if (!noPlayer && j.category !== 'report') {
  h3(box, 'Connection errors logged just before');
  if (errs.length) simpleTable(box, ['When', 'Log line'], errs.map(function (e) { return [ago(e.agoMs), e.text]; }));
  else para(box, 'None.', 'mut');
  if (errs.length) para(box, 'The log does not say whose connection these belong to, so they may not all be this player.', 'mut');
  }

  renderTimelineBox(box, id);

  var evs = [];
  if (j.time) evs.push([Date.parse(j.time), isReport ? 'Bug report sent' : 'Incident recorded: ' + kindName(j.category)]);
  (resp.statusHistory || []).forEach(function (h) { evs.push([h.atMs, 'Status set to ' + (STATUS[h.status] || h.status) + ' by ' + h.by]); });
  if (resp.severityOverride) evs.push([resp.severityOverride.atMs, 'Severity set to ' + resp.severityOverride.severity + ' by ' + resp.severityOverride.by]);
  (resp.notes || []).forEach(function (n) { evs.push([n.createdMs, 'Note by ' + n.author]); });
  (resp.logs || []).forEach(function (l) { evs.push([l.atMs, 'Log "' + l.name + '" attached by ' + l.addedBy]); });
  (resp.ticketLinks || []).forEach(function (l) { evs.push([l.atMs, 'Ticket link added by ' + l.addedBy]); });
  evs = evs.filter(function (e) { return e[0] > 0; }).sort(function (a, b) { return a[0] - b[0]; });
  if (evs.length > 1) {
    h3(box, 'History');
    var tl = el('div', null, 'tl');
    evs.forEach(function (e) { var d = el('div'); d.appendChild(el('span', fmtTime(e[0]) + '  ', 't')); d.appendChild(document.createTextNode(e[1])); tl.appendChild(d); });
    box.appendChild(tl);
  }
  renderNotes(box, id, resp.notes || [], again);
  renderTickets(box, id, resp.ticketLinks || [], again, resp.discordTickets || []);
  renderLogs(box, id, resp.logs || [], an, again);
  para(box, 'A standalone copy of this page (report.html) is kept in its folder: crash-forensics/incidents/' + id + '/', 'mut');
  box.hidden = false;
}

// The time column only as wide as its text, so the action gets the rest of the row.
function narrowFirst(tbl) {
  if (!tbl || !tbl.querySelectorAll) return;
  Array.prototype.forEach.call(tbl.querySelectorAll('tr > :first-child'), function (c) { c.style.width = '1%'; c.style.whiteSpace = 'nowrap'; });
}
// What the player did before (server side: blocks, items, containers, commands...), newest first.
function renderActions(box, acts, isReport, who, title) {
  if (!acts.length) return;
  h3(box, title || (who ? 'What ' + who + ' did before the crash' : 'What they did before ' + (isReport ? 'reporting' : 'it happened')));
  if (!who) para(box, 'Seen by the server; keybinds and screens are in the client-actions file when the player has the client part.', 'mut');
  var rows = acts.slice().reverse().map(function (a) {
    var what = a.text + (a.count > 1 ? '  \u00d7' + a.count + (a.spanMs ? ' in ' + dur(a.spanMs) : '') : '');
    return [ago(a.agoMs), what];
  });
  simpleTable(box, ['When', 'What'], rows.slice(0, 30));
  narrowFirst(box.lastChild);
  if (rows.length > 30) {
    var more = fold('actions:' + (who || '') + rows.length, 'note', false);
    more.appendChild(el('summary', rows.length - 30 + ' earlier', 'mut'));
    simpleTable(more, ['When', 'What'], rows.slice(30));
    narrowFirst(more.lastChild);
    box.appendChild(more);
  }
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
