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
  box.appendChild(el('p', 'It belongs to (untick to remove):', 'mut'));
  var boxes = [];
  (f.targets || []).forEach(function (k, i) {
    var cb = el('input'); cb.type = 'checkbox'; cb.checked = true;
    var lb = el('label', ' ' + ((f.labels || [])[i] || k)); lb.insertBefore(cb, lb.firstChild);
    var row = el('div'); row.appendChild(lb); box.appendChild(row);
    boxes.push([cb, k]);
  });
  var words = el('input', null, 'namebox'); words.type = 'text'; words.maxLength = 300;
  words.placeholder = 'e.g. elytra, invisible block';
  words.title = 'Comma-separated. Incidents and bug reports whose text contains one of them get this fix suggested.';
  var wl = el('div', null, 'actions'); wl.appendChild(el('span', 'Add words from incident texts:', 'mut')); wl.appendChild(words); box.appendChild(wl);
  var tell = el('input'); tell.type = 'checkbox'; tell.checked = !!f.tellPlayers;
  var tl = el('label', ' Tell players this fix when they join after a matching crash'); tl.insertBefore(tell, tl.firstChild);
  var tr = el('div'); tr.appendChild(tl); box.appendChild(tr);
  para(box, 'Worked ' + f.count + ' time(s). The count and its incidents are kept.', 'mut');
  var save = el('button', 'Save', 'primary');
  save.addEventListener('click', function () {
    var keep = boxes.filter(function (x) { return x[0].checked; }).map(function (x) { return x[1]; });
    words.value.split(',').map(function (w) { return w.trim(); }).filter(Boolean).forEach(function (w) { keep.push('word:' + w); });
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
    var fo = el('td'); (f.labels || []).forEach(function (l) { fo.appendChild(el('div', l, 'mut')); });
    if (!(f.targets || []).length) fo.appendChild(el('div', 'Only its own incident (no findings or words)', 'mut'));
    tr.appendChild(fo);
    var uses = f.uses || [], last = uses[uses.length - 1] || {};
    var wk = el('td', f.count + '\u00d7'); wk.appendChild(el('div', 'last ' + (last.atMs ? fmtTime(last.atMs) : '?') + ' by ' + (last.by || '?'), 'mut'));
    var ob = el('div', null, 'actions');
    uses.slice(-5).reverse().forEach(function (u) {
      if (!u.incident) { ob.appendChild(el('span', 'imported ', 'mut')); return; }
      var b = el('button', codeOf(u.incident));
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
