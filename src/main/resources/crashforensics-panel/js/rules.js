// ---------------------------------------------------------------- Rules

var rulesData = null, rulesAt = 0;
function loadRules(force) {
  if (!force && rulesData && Date.now() - rulesAt < 60000) { renderRules(); return; }
  api('/api/rules').then(function (r) { setRules(r); }, function (e) { toast(e.message, true); });
  api('/api/rules/unmatched').then(renderUnmatched, function (e) { if (e.message !== 'auth') toast(e.message, true); });
  api('/api/modrules').then(renderModRules, function (e) { if (e.message !== 'auth') toast(e.message, true); });
  api('/api/ignored').then(renderIgnored, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}

// ---- ignored disconnect messages (config.json, detection.ignoredReasons)
var ignoredData = null, ignoredDraft = '';
/** A pattern for exactly this message: special characters escaped, numbers may change. */
function exactPattern(msg) {
  return String(msg || '').trim().replace(/[\\.\[\]{}()*+?^$|]/g, '\\$&').replace(/\d+/g, '\\d+').slice(0, 200);
}
function ignoredMatches(p, text) { try { return new RegExp('^(?:' + p + ')$', 'i').test(text); } catch (e) { return false; } }
function changeIgnored(action, pattern) {
  return post('/api/ignored/change', { action: action, pattern: pattern || '' }).then(function (r) { toast(r.message); ignoredDraft = ''; renderIgnored(r); return r; },
    function (e) { if (e.message !== 'auth') toast(e.message, true); throw e; });
}
function renderIgnored(d) {
  ignoredData = d;
  var box = $('ignored'); if (!box) return; clear(box);
  var ps = d.patterns || [];
  var defaults = d.defaults || [];
  box.appendChild(table(['Message (pattern)', 'Ignored since the start', ''], ps.map(function (p) {
    var tr = el('tr'), c = el('td'); c.appendChild(el('div', p.pattern, 'code'));
    if (p.broken) c.appendChild(el('div', 'Not a valid pattern: it is skipped. Remove it and add it again corrected.', 'bad'));
    else if (p.hidesErrors) c.appendChild(el('div', 'Also hides timeouts or network errors.', 'warn'));
    tr.appendChild(c);
    tr.appendChild(el('td', String(p.hits), p.hits ? '' : 'mut'));
    var a = el('td', null, 'actions');
    if (canAct) { var rm = el('button', 'Remove'); confirmClick(rm, 'Click again to remove', function () { changeIgnored('remove', p.pattern); }); a.appendChild(rm); }
    tr.appendChild(a); return tr;
  })));
  if (canAct) {
    var add = el('div', null, 'actions'), inp = input('text', 'A message to ignore, e.g. You have been idle for too long', '420px');
    inp.maxLength = 200; inp.value = ignoredDraft;
    var hint = el('div', '', 'mut');
    function updateHint() {
      ignoredDraft = inp.value;
      var v = inp.value.trim();
      if (!v) { hint.textContent = ''; return; }
      var hit = (d.recent || []).filter(function (x) { return ignoredMatches(v, x.reason); }).length;
      hint.textContent = ignoredMatches(v, 'Timed out') || ignoredMatches(v, 'Internal Exception: java.io.IOException: Connection reset') ? 'Careful: this also hides timeouts or network errors, which are often real problems.' : (hit ? 'Matches ' + hit + ' of the recently ignored messages below.' : '');
    }
    inp.addEventListener('input', updateHint);
    var b = el('button', 'Ignore this message', 'primary');
    b.addEventListener('click', function () { if (inp.value.trim()) changeIgnored('add', inp.value.trim()); });
    inp.addEventListener('keydown', function (e) { if (e.key === 'Enter') b.click(); });
    add.appendChild(inp); add.appendChild(b);
    var reset = el('button', 'Back to the defaults');
    confirmClick(reset, 'Click again: your own entries are removed', function () { changeIgnored('reset'); });
    add.appendChild(reset);
    box.appendChild(add); box.appendChild(hint);
    updateHint();
  }
  // test a message
  var tst = el('div', null, 'actions'), ti = input('text', 'Test a disconnect message: would it be recorded?', '420px'), out = el('span', '', 'mut');
  var tt = null;
  ti.addEventListener('input', function () {
    var v = ti.value.trim();
    clearTimeout(tt);
    if (!v) { out.textContent = ''; return; }
    tt = setTimeout(function () {
      api('/api/ignored/test?text=' + encodeURIComponent(v)).then(function (r) {
        if (ti.value.trim() !== v) return;
        out.textContent = r.ignored ? 'Ignored (matches ' + r.pattern + ')' : 'Recorded as an incident (' + kindName(r.kind) + ')';
        out.className = r.ignored ? 'mut' : 'warn';
      }, function () {});
    }, 300);
  });
  tst.appendChild(ti); tst.appendChild(out); box.appendChild(tst);
  var rec = d.recent || [];
  var det = fold('ignored:recent', 'note'); det.appendChild(el('summary', 'Recently ignored disconnects (' + rec.length + (rec.length >= 30 ? ', the last 30' : '') + ' since the server started)', 'mut'));
  if (!rec.length) det.appendChild(el('p', 'None since the server started.', 'mut'));
  else det.appendChild(table(['When', 'Message', 'Ignored by'], rec.slice().reverse().map(function (x) {
    var tr = el('tr'); tr.appendChild(el('td', fmtShort(x.atMs), 'nowrap')); tr.appendChild(el('td', x.reason, 'code')); tr.appendChild(el('td', x.pattern || '', 'code mut')); return tr;
  })));
  box.appendChild(det);
}
/** From an incident: open the Rules tab with this message ready to be ignored. */
function ignoreFromIncident(reason) {
  ignoredDraft = exactPattern(reason);
  showTab('rules'); loadRules(true);
  setTimeout(function () { var s = $('ignored'); if (s && s.scrollIntoView) s.scrollIntoView(); }, 300);
}

// ---- mod rules (mod-rules.json)
var SCOPES = { both: 'server and players', server: 'server only', client: 'players\' games only' };
function modRuleText(r) {
  if (r.type === 'conflict') return (r.mods || []).join(' + ') + ' must not be installed together';
  if (r.type === 'requires') return r.mod + ' needs ' + r.needs;
  if (r.type === 'minVersion') return r.mod + ' must be at least ' + r.version;
  return r.type;
}
function renderModRules(d) {
  $('modRulesName').textContent = (d && d.file) || 'mod-rules.json';
  $('mr-add').hidden = !canAct;
  var box = $('modRules'); clear(box);
  ((d && d.problems) || []).forEach(function (p) { para(box, 'Mod rules: ' + p, 'warn'); });
  var list = (d && d.rules) || [];
  if (!list.length) { box.appendChild(el('p', 'No mod rules yet.', 'mut')); return; }
  box.appendChild(table(['Severity', 'Rule', 'Checked on', 'Message', ''], list.map(function (r) {
    var tr = el('tr');
    var sv = el('td'); sv.appendChild(sevChip(r.severity || 'warn')); tr.appendChild(sv);
    var rt = el('td', modRuleText(r)); rt.appendChild(el('div', r.id, 'mut code')); tr.appendChild(rt);
    tr.appendChild(el('td', SCOPES[r.scope || 'both'] || r.scope));
    tr.appendChild(el('td', r.message || '', 'mut'));
    var act = el('td', null, 'actions');
    if (canAct) {
      var ed = el('button', 'Edit'); ed.addEventListener('click', function () { openModRuleForm(r); }); act.appendChild(ed);
      var del = el('button', 'Delete');
      confirmClick(del, 'Click again to delete', function () {
        post('/api/modrules/delete', { id: r.id }).then(function (x) { toast(x.message); renderModRules(x); }, function (e) { toast(e.message, true); });
      });
      act.appendChild(del);
    }
    tr.appendChild(act);
    return tr;
  })));
}
function openModRuleForm(rule) {
  var box = $('modRuleForm'); clear(box);
  var editing = !!rule; rule = rule || { type: 'requires', severity: 'warn', scope: 'both' };
  box.appendChild(el('h3', editing ? 'Edit mod rule ' + rule.id : 'Add a mod rule'));
  var type = field(box, 'Type', select([['requires', 'a mod needs another mod'], ['conflict', 'mods that must not be installed together'], ['minVersion', 'a mod must be at least a version']], rule.type));
  var mods = field(box, 'Mods', input('text', 'e.g. create, flywheel', '24em'), 'Two or more mod ids, separated by commas.'); mods.value = (rule.mods || []).join(', ');
  var mod = field(box, 'Mod', input('text', 'e.g. create', '14em')); mod.value = rule.mod || '';
  var needs = field(box, 'Needs', input('text', 'e.g. flywheel', '14em')); needs.value = rule.needs || '';
  var version = field(box, 'At least version', input('text', 'e.g. 6.0.4', '10em')); version.value = rule.version || '';
  var sev = field(box, 'Severity', select([['error', 'error'], ['warn', 'warn'], ['info', 'info']], rule.severity || 'warn'));
  var scope = field(box, 'Check on', select([['both', 'the server and players\' games'], ['server', 'the server only'], ['client', 'players\' games only']], rule.scope || 'both'));
  var msg = textarea('Optional: what staff should know or do, e.g. "Update Create to 6.0.4 or newer"', 2); msg.maxLength = 300; msg.value = rule.message || '';
  field(box, 'Message', msg);
  var id = field(box, 'Name', input('text', 'filled in for you if empty', '16em'), 'Letters, digits, dot, dash, underscore.'); id.maxLength = 60; id.value = rule.id || ''; if (editing) id.readOnly = true;
  function show() {
    var t = type.value;
    mods.parentNode.hidden = t !== 'conflict';
    mod.parentNode.hidden = t === 'conflict';
    needs.parentNode.hidden = t !== 'requires';
    version.parentNode.hidden = t !== 'minVersion';
  }
  type.addEventListener('change', show); show();
  var save = el('button', 'Save', 'primary');
  save.addEventListener('click', function () {
    var b = { id: id.value.trim(), type: type.value, severity: sev.value, scope: scope.value, message: msg.value };
    if (type.value === 'conflict') b.mods = mods.value; else b.mod = mod.value.trim();
    if (type.value === 'requires') b.needs = needs.value.trim();
    if (type.value === 'minVersion') b.version = version.value.trim();
    post('/api/modrules/save', b).then(function (x) { toast(x.message); box.hidden = true; clear(box); renderModRules(x); }, function (e) { toast(e.message, true); });
  });
  var cancel = el('button', 'Cancel'); cancel.addEventListener('click', function () { box.hidden = true; clear(box); });
  var bar = el('div', null, 'actions'); bar.appendChild(save); bar.appendChild(cancel); box.appendChild(bar);
  box.hidden = false; box.scrollIntoView({ block: 'start' });
}

function reEscape(s) { return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'); }
function renderUnmatched(d) {
  var box = $('unmatched'); clear(box);
  var list = (d && d.unmatched) || [];
  if (!list.length) { box.appendChild(el('p', 'Every analyzed crash report has at least one probable cause.', 'mut')); return; }
  box.appendChild(table(['Exception', 'Crash reports', ''], list.slice(0, 50).map(function (g) {
    // the count is the heading of the report buttons: "3 crash reports" 
    var tr = el('tr');
    var ex = el('td'); ex.appendChild(el('div', g.exception, 'code')); if (g.description && g.description !== g.exception) ex.appendChild(el('div', g.description, 'mut')); tr.appendChild(ex);
    var n = el('td');
    n.appendChild(el('div', g.count + ' crash report' + (g.count === 1 ? '' : 's'), 'mut'));
    var ob = el('div', null, 'actions');
    (g.incidents || []).slice(0, 4).forEach(function (id) {
      var b = el('button', codeOf(id)); b.title = id;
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
        openRuleForm({ id: 'staff.' + slug, title: g.description || base, severity: 'error', role: 'root', applies: ['crash-report'], match: reEscape(base), explanation: '', action: '' }, false, true, g.exception + (g.description ? '\n' + g.description : ''));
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
function openRuleForm(rule, isBuiltin, prefill, sampleText) {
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
  if (sampleText) sample.value = sampleText;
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

var ROLE_NAMES = { root: 'probable cause', fallout: 'knock-on effect', info: 'worth knowing', noise: 'known harmless' };
function renderRules() {
  if (!rulesData) return;
  $('rulesFile').textContent = rulesData.file || 'rules.json';
  $('ru-add').hidden = !canAct;
  $('sh-import-l').hidden = !canAct;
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
      tr.appendChild(el('td', r.id, 'code')); tr.appendChild(el('td', tplText(r.title))); tr.appendChild(el('td', ROLE_NAMES[r.role] || r.role));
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
