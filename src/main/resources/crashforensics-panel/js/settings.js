// ---------------------------------------------------------------- Settings (config.json and discord.json)

var settingsData = null, cfgEdits = {}, dcEdits = {};
var SECTION_TITLES = { general: 'General', clientUploads: 'Crash reports from players', health: 'Health watch', lag: 'Lag capture', serverCrashes: 'Server crashes', players: 'Messages to players', watch: 'Watching the running server',
  detection: 'Alerts and detection', limits: 'Limits', tuning: 'Detail recorded', panel: 'Panel', panelAdvanced: 'Panel (advanced)', permissions: 'Permissions' };
// Short texts for the panel; config.json keeps the long explanations.
var SECTION_SHORT = {
  general: 'What is kept, for how long, and where mod updates come from.',
  panel: 'How staff reach this panel. Only publicUrl can be changed here.',
  clientUploads: 'Crash reports the client part of the mod sends.',
  health: 'Records a health incident when TPS or memory stay far from normal.',
  watch: 'Watches the running server, not only crashes.',
  lag: 'Records a lag incident with what was around the players.',
  serverCrashes: 'Turns server crash reports into incidents at the next start.',
  players: 'Chat messages to players about fixes.',
  permissions: 'Who counts as helper, staff or admin (LuckPerms nodes, or op levels). Change in config.json.',
  detection: 'When alerts are raised.',
  limits: 'Safety limits for disk use and Discord. Rarely need changing.',
  tuning: 'How much is recorded around a player. The defaults are fine.',
  panelAdvanced: 'HTTPS, proxies and link lifetime. Change in config.json.'
};
var FIELD_TEXT = {
  statsHistoryHours: ['Chart history (hours)', 'How far back the Overview charts go. 0 = live only.'],
  incidentLogTailLines: ['Server log lines', 'Lines of the server log attached to each incident.'],
  modChangelogs: ['Changelog links', 'Link each updated mod to its changelog.'],
  modUpdateCheck: ['Check for mod updates', 'Twice a day, by checksum. Nothing is downloaded.'],
  modSource: ['Update source', 'With a CurseForge key, "both" asks CurseForge first.'],
  clientPack: ['Client pack', 'CurseForge link or project id of the pack players use.'],
  incidentRetentionDays: ['Keep incidents (days)', '0 = keep forever.'],
  archiveEnabled: ['Archive old incidents', 'Zip them into crash-forensics/archive before removing.'],
  archiveMaxMb: ['Archive size (MB)', ''],
  panelPort: ['Port', ''], panelPublicUrl: ['Public address', 'Used in panel links and Discord posts.'], panelBind: ['Listen on', ''], panelActionsEnabled: ['Allow changes', 'Off = read-only panel.'],
  clientUploadEnabled: ['Accept uploads', ''], clientUploadMaxPerHour: ['Uploads per hour', 'Per address.'], clientUploadMaxKb: ['Largest upload (KB)', ''],
  healthWatch: ['Enabled', ''], healthTpsDropSeconds: ['TPS drop (seconds)', 'How long TPS must stay low.'], healthCooldownMinutes: ['Wait between incidents (min)', ''],
  runtimeWatch: ['CPU and stutters', 'Full CPU, long garbage collection or stuttering ticks.'],
  logWatch: ['Server log errors', 'Lists new errors and warnings under Alerts.'],
  logWatchDiscord: ['Post log errors to Discord', 'Serious ones only, at most one post per 10 minutes.'],
  sparkAutoProfile: ['spark profile on problems', 'Needs the spark mod. The link is added to the incident.'],
  sparkProfileSeconds: ['spark profile length (s)', ''],
  lagCapture: ['Enabled', ''], lagMsptThreshold: ['Tick time limit (ms)', '100 ms = 10 TPS.'], lagSeconds: ['For at least (seconds)', ''], lagCooldownMinutes: ['Wait between incidents (min)', ''],
  serverCrashIncidents: ['Enabled', ''], serverUncleanStopIncidents: ['Unclean stops too', 'When the server was killed without a crash report.'],
  playerFixMessages: ['Tell players known fixes', 'When they join after a crash with a fix marked "tell players".'],
  playerFixMessageDays: ['For crashes up to (days)', ''],
  knownIssuesOnJoin: ['Known issues on join', 'Tell players about /knownissues when they join (once a day, only when there are some).'],
  panelHelperPermission: ['Helper permission', 'LuckPerms node: view, notes, logs, ask for logs.'], panelHelperFallbackLevel: ['Helper op level', 'Without LuckPerms.'],
  panelStaffPermission: ['Staff permission', ''], panelStaffFallbackLevel: ['Staff op level', 'Without LuckPerms.'], panelAdminPermission: ['Admin permission', ''], panelAdminFallbackLevel: ['Admin op level', 'Without LuckPerms.'],
  suspectMinPlayers: ['Players for a place alert', 'Different players crashing near the same place.'],
  suspectWindowDays: ['Look back (days)', ''],
  modAlertMinCount: ['Crashes for a mod alert', 'Incidents that blame the same mod.'],
  spikeMinIncidents: ['Incidents for a spike', ''], spikeFactor: ['Spike factor', 'Times more than usual.'],
  actionLogMinutes: ['Player actions (minutes)', 'What each player did before an incident. 0 = off.'],
  maxIncidentFiles: ['Most incidents kept', ''], maxTotalKb: ['Most disk use (KB)', ''], cooldownSecondsPerPlayer: ['Wait per player (s)', ''], maxIncidentsPerMinute: ['Incidents per minute', ''], discordMaxPerMinute: ['Discord posts per minute', '']
};
var DC_FIELDS = [
  ['Bot and channels', [['botToken', 'Bot token', 'token'], ['incidentChannel', 'Incident channel id', 'id'], ['alertChannel', 'Alert channel id (empty = incident channel)', 'id'], ['digestChannel', 'Summary channel id (empty = incident channel)', 'id'], ['reportChannel', 'Bug report channel id (empty = incident channel)', 'id']]],
  ['What is posted', [['postIncidents', 'Player disconnect incidents', 'bool'], ['postServerCrashes', 'Server crashes', 'bool'], ['postClientCrashes', 'Players\' crash reports', 'bool'], ['postAlerts', 'Alerts (chunks, mods, systems, spikes, watch words)', 'bool'], ['postReports', 'Player bug reports', 'bool'],
    ['minSeverity', 'Only incidents of at least', 'sev'], ['delaySeconds', 'Wait before posting (seconds, so logs and analysis are in)', 'num'], ['updatePosts', 'Edit posts when analysis, fixes or status change', 'bool'], ['maxPerMinute', 'At most this many posts per minute', 'num']]],
  ['Mentions', [['pingRole', 'Role id to mention (empty = never)', 'id'], ['pingMinSeverity', 'Mention it for incidents of at least', 'sev']]],
  ['Summary', [['digest', 'Send the summary', 'digest'], ['digestWeekday', 'On (weekly)', 'day'], ['digestHourUtc', 'At hour (UTC, 0-23)', 'num']]],
  ['Buttons and commands', [['listen', 'Keep a live connection to Discord (needed for everything in this group and Tickets)', 'bool'], ['staffRoles', 'Staff role ids (comma separated; Administrators always count)', 'ids'],
    ['buttons', 'Status and fix buttons on incident posts', 'bool'], ['commands', 'Slash commands /status, /incident, /lastcrash', 'bool'], ['useSdlink', 'Use Simple Discord Link\'s linked accounts when installed', 'bool']]],
  ['Tickets', [['tickets', 'Watch ticket channels (e.g. Ticket King)', 'bool'], ['ticketCategories', 'Ticket category ids (comma separated)', 'ids'], ['ticketChannelPattern', 'Or channels whose name matches (pattern)', 'text'],
    ['ticketSuggest', 'Suggest an incident when the author or a named player crashed recently', 'bool'], ['ticketCapture', 'Keep a linked ticket\'s messages with the incident', 'bool'], ['ticketAttachments', 'Attach .log and .txt files posted in a linked ticket', 'bool']]],
  ['Bug report button', [['reportButtonChannel', 'Channel id for the message', 'id'], ['reportButtonTitle', 'Title', 'text'], ['reportButtonText', 'Message', 'area'], ['reportButtonLabel', 'Button label', 'text']]]];
var OPTIONS = { sev: ['low', 'medium', 'high', 'critical'], digest: ['off', 'daily', 'weekly'], day: ['monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday'] };
function humanize(k) {
  var s = k.replace(/([a-z0-9])([A-Z])/g, '$1 $2').toLowerCase();
  s = s.charAt(0).toUpperCase() + s.slice(1);
  return s.replace(/\btps\b/gi, 'TPS').replace(/\bmspt\b/gi, 'ms per tick').replace(/\bkb\b/gi, 'KB').replace(/\bmb\b/gi, 'MB').replace(/\burl\b/gi, 'URL').replace(/\btls\b/gi, 'TLS').replace(/\bms\b/g, 'ms');
}
function loadSettings() {
  api('/api/settings').then(function (d) { settingsData = d; cfgEdits = {}; dcEdits = {}; cfKeyPending = ''; renderSettings(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
var cfKeyPending = '';
function dirtyCount() { return Object.keys(cfgEdits).length + Object.keys(dcEdits).length + (cfKeyPending ? 1 : 0); }
function updateDirty() {
  var n = dirtyCount();
  $('st-save').disabled = !n || !canAct; $('st-undo').disabled = !n;
  $('st-save').textContent = n ? 'Save ' + n + ' change' + (n === 1 ? '' : 's') : 'Save changes';
  $('st-dirty').textContent = n ? 'Not saved yet.' : '';
  renderSettingsTabs();
}
function fieldInput(type, value, opts, onChange) {
  var i;
  if (type === 'boolean' || type === 'bool') { i = el('input'); i.type = 'checkbox'; i.checked = !!value; i.addEventListener('change', function () { onChange(i.checked, i); }); return i; }
  if (opts) { i = el('select'); opts.forEach(function (o) { var op = el('option', o); op.value = o; if (o === value) op.selected = true; i.appendChild(op); }); i.addEventListener('change', function () { onChange(i.value, i); }); return i; }
  if (type === 'area') { i = el('textarea'); i.rows = 4; i.value = value || ''; i.addEventListener('input', function () { onChange(i.value, i); }); return i; }
  i = el('input'); i.type = type === 'int' || type === 'number' || type === 'num' ? 'number' : 'text';
  if (i.type === 'number') i.step = type === 'number' ? 'any' : '1';
  i.value = value === undefined || value === null ? '' : String(value);
  i.addEventListener('input', function () { onChange(i.type === 'number' ? (i.value === '' ? null : Number(i.value)) : i.value, i); });
  return i;
}
// Settings has its own tabs. Every pane is built at once and only shown or hidden, so changes not saved yet
// survive switching tabs. Access and Staff actions are for admins only.
var SETTINGS_PANES = [['general', 'General'], ['recording', 'Recording'], ['discord', 'Discord'], ['advanced', 'Advanced'], ['access', 'Access', true], ['audit', 'Staff actions', true]];
var SECTION_PANE = { general: 'general', panel: 'general', players: 'general', clientUploads: 'recording', serverCrashes: 'recording', health: 'recording', watch: 'recording',
  lag: 'recording', detection: 'recording', tuning: 'recording', limits: 'advanced', panelAdvanced: 'advanced', permissions: 'access' };
var PANE_INTRO = {
  general: 'The basics: how long things are kept, the panel address, mod updates and messages to players.',
  recording: 'What becomes an incident or an alert, and how much is recorded with it.',
  discord: 'The bot, its channels and what it posts.',
  advanced: 'Safety limits and panel internals. The defaults are fine for most servers.',
  access: 'Who can open the panel and what they may do.'
};
var settingsPane = load('cf-settings-tab') || 'general', fieldPane = {};
function settingsPanes() { return SETTINGS_PANES.filter(function (p) { return !p[2] || isAdmin; }); }
function paneOk(name) { return settingsPanes().some(function (p) { return p[0] === name; }); }
// Opens Settings on one of its tabs (and optionally scrolls to an element in it).
function openSettings(pane, scrollId) {
  settingsPane = pane; store('cf-settings-tab', pane);
  if (currentTab !== 'settings') showTab('settings'); else showSettingsPane(pane);
  if (scrollId) setTimeout(function () {
    var x = $(scrollId); if (!x) return;
    if ('open' in x) x.open = true;
    if (x.scrollIntoView) x.scrollIntoView({ block: 'center' });
    if (x.tagName === 'INPUT' || x.tagName === 'SELECT') x.focus();
  }, 400);
}
function dirtyPanes() {
  var d = {};
  Object.keys(cfgEdits).forEach(function (k) { d[fieldPane[k] || 'general'] = 1; });
  if (Object.keys(dcEdits).length) d.discord = 1;
  if (cfKeyPending) d.general = 1;
  return d;
}
function renderSettingsTabs() {
  var bar = $('st-tabs'); if (!bar) return; clear(bar);
  var dirty = dirtyPanes();
  settingsPanes().forEach(function (p) {
    var b = el('button', p[1]); b.setAttribute('role', 'tab'); b.setAttribute('aria-selected', p[0] === settingsPane ? 'true' : 'false');
    if (dirty[p[0]]) { var dot = el('span', '●', 'dot'); dot.title = 'Changes not saved yet'; b.appendChild(dot); }
    b.addEventListener('click', function () { showSettingsPane(p[0]); });
    bar.appendChild(b);
  });
}
function showSettingsPane(name) {
  if (!paneOk(name)) name = 'general';
  settingsPane = name; store('cf-settings-tab', name);
  settingsPanes().forEach(function (p) { var x = $('st-pane-' + p[0]); if (x) x.hidden = p[0] !== name; });
  $('st-bar').hidden = name === 'access' || name === 'audit';   // nothing there goes through Save
  renderSettingsTabs();
  if (name === 'audit') loadAudit();
}
function cfgSection(sec) {
  var wrap = el('div', null, 'set-sec');
  var onlyFile = sec.locked ? (sec.fields.some(function (f) { return !f.locked && !f.secret && f.type !== 'list'; }) ? ' (mostly in config.json only)' : ' (change in config.json only)') : '';
  var head = el('h3', SECTION_TITLES[sec.name] || humanize(sec.name));
  if (onlyFile) head.appendChild(el('span', onlyFile, 'mut sec-note'));
  wrap.appendChild(head);
  var about = el('p', SECTION_SHORT[sec.name] || sec.about, 'mut');
  if (SECTION_SHORT[sec.name]) about.title = sec.about;   // the full text from config.json on hover
  wrap.appendChild(about);
  var g = el('div', null, 'set-grid');
  sec.fields.forEach(function (f) {
    fieldPane[f.name] = SECTION_PANE[sec.name] === 'access' && !isAdmin ? 'advanced' : (SECTION_PANE[sec.name] || 'advanced');
    var ft = FIELD_TEXT[f.name] || [];
    var lbl = el('label', ft[0] || humanize(f.key), 'lbl'); lbl.title = sec.name + '.' + f.key + ' in config.json';
    if (f.restart) lbl.appendChild(el('span', 'needs a restart', 'badge-r'));
    g.appendChild(lbl);
    var inp;
    if (f.secret) inp = el('span', f.set ? 'set (hidden)' : 'not set', 'mut');
    else if (f.type === 'list') inp = el('span', (f.value || []).join(', ') || '(none)', 'code');
    else {
      inp = fieldInput(f.type, f.value, f.options || null, function (v, node) {
        var same = v === f.value || (typeof v === 'number' && v === Number(f.value));
        if (same || v === null) delete cfgEdits[f.name]; else cfgEdits[f.name] = v;
        node.className = same ? '' : 'changed'; updateDirty();
      });
      if (f.locked || !canAct) inp.disabled = true;
      inp.id = 'set-' + f.name;   // other tabs link to a field (e.g. Mods to the client pack)
    }
    g.appendChild(inp);
    var hint = [];
    if (ft[1]) hint.push(ft[1]);
    if (!f.secret && f.type !== 'list' && JSON.stringify(f.value) !== JSON.stringify(f['default'])) hint.push('Default: ' + (f.type === 'boolean' ? (f['default'] ? 'on' : 'off') : String(f['default']) || '(empty)') + '.');
    if (hint.length) g.appendChild(el('div', hint.join(' '), 'mut hint'));
  });
  wrap.appendChild(g);
  return wrap;
}
function renderSettings() {
  var box = $('settings'); if (!box || !settingsData) return; clear(box);
  fieldPane = {};
  var panes = {};
  settingsPanes().forEach(function (p) {
    var d = el('div', null, 'st-pane'); d.id = 'st-pane-' + p[0]; d.setAttribute('role', 'tabpanel'); d.hidden = true;
    if (PANE_INTRO[p[0]]) d.appendChild(el('p', PANE_INTRO[p[0]], 'mut'));
    panes[p[0]] = d; box.appendChild(d);
  });
  if (panes.access) { var acc = el('div'); acc.id = 'accessBox'; panes.access.appendChild(acc); loadAccess(); }
  if (panes.audit) auditPane(panes.audit);
  // the ignored disconnect messages live in the Rules tab
  var ign = el('p', null, 'mut'); ign.appendChild(document.createTextNode('Disconnect messages that are normal and should not be recorded are edited in the '));
  var igl = el('button', 'Rules tab', 'linkish'); igl.addEventListener('click', function () { showTab('rules'); setTimeout(function () { var x = $('ignored'); if (x && x.scrollIntoView) x.scrollIntoView(); }, 300); }); ign.appendChild(igl);
  ign.appendChild(document.createTextNode('.'));
  panes.recording.appendChild(ign);
  ((settingsData.config && settingsData.config.sections) || []).forEach(function (sec) {
    var to = SECTION_PANE[sec.name] || 'advanced';
    if (!panes[to]) to = 'advanced';   // permissions, for staff who do not see Access
    panes[to].appendChild(cfgSection(sec));
  });
  curseForgeKeySettings(panes.general, settingsData.curseforge || {});
  discordPane(panes.discord, settingsData.discord);
  updateDirty();
  showSettingsPane(settingsPane);
}
function discordPane(box, dc) {
  if (!dc) { box.appendChild(el('p', 'Discord is not available on this server.', 'mut')); return; }
  box.appendChild(el('p', dc.status || '', 'mut'));
  var da = el('div', null, 'actions');
  if (dc.inviteUrl) { var inv = el('a', 'Invite the bot to your Discord server'); inv.href = dc.inviteUrl; inv.target = '_blank'; inv.rel = 'noopener noreferrer'; da.appendChild(inv); }
  if (canAct) {
    var tb = el('button', 'Send a test message'), tout = el('div');
    tb.addEventListener('click', function () {
      if (dirtyCount()) { toast('Save your changes first, then test.', true); return; }
      tb.disabled = true; tb.textContent = 'Testing...';
      post('/api/settings/discord/test', {}).then(function (r) {
        clear(tout); (r.lines || []).forEach(function (l) { tout.appendChild(el('div', l, r.ok ? 'ok' : 'warn')); });
      }, function (e) { if (e.message !== 'auth') toast(e.message, true); }).then(function () { tb.disabled = false; tb.textContent = 'Send a test message'; });
    });
    da.appendChild(tb); box.appendChild(da); box.appendChild(tout);
  } else box.appendChild(da);
  DC_FIELDS.forEach(function (grp) {
    var det = el('div', null, 'set-sec');
    det.appendChild(el('h3', grp[0]));
    var g = el('div', null, 'set-grid');
    grp[1].forEach(function (f) {
      var key = f[0], kind = f[2];
      g.appendChild(el('label', f[1], 'lbl'));
      var inp;
      if (kind === 'token') {
        inp = el('div', null, 'actions');
        var ti = el('input'); ti.type = 'password'; ti.autocomplete = 'new-password'; ti.name = 'discord-bot-token'; ti.placeholder = dc.tokenSet ? 'set (hidden): paste a new one to replace it' : 'not set: paste the bot token'; fitPlaceholder(ti);
        ti.disabled = !canAct;
        ti.addEventListener('input', function () { var v = ti.value.trim(); if (v) dcEdits.botToken = v; else delete dcEdits.botToken; ti.className = v ? 'changed' : ''; updateDirty(); });
        inp.appendChild(ti);
        if (dc.tokenSet && canAct) { var rt = el('button', 'Remove token'); confirmClick(rt, 'Click again: the bot stops', function () { dcEdits = { removeToken: true }; saveDiscord(); }); inp.appendChild(rt); }
      } else {
        var cur = kind === 'ids' ? (dc[key] || []).join(', ') : dc[key];
        inp = fieldInput(kind === 'ids' ? 'text' : kind, cur, OPTIONS[kind], function (v, node) {
          var same = v === cur || (v === '' && !cur) || (kind === 'ids' && String(v).split(/[,\s]+/).filter(Boolean).join(', ') === cur);
          if (same || v === null) delete dcEdits[key]; else dcEdits[key] = typeof v === 'string' ? v.trim() : v;
          node.className = same ? '' : 'changed'; updateDirty();
        });
        if (!canAct) inp.disabled = true;
      }
      g.appendChild(inp);
    });
    det.appendChild(g);
    if (grp[0] === 'Bug report button') reportButtonActions(det, dc);
    box.appendChild(det);
  });
  box.appendChild(el('p', 'Channel, category and role ids: turn on Developer Mode in Discord (Settings, Advanced), then right-click and Copy ID. The bot token is never shown again once saved. To read ticket messages, switch on "Message Content Intent" for the bot in the Discord Developer Portal (Bot page), and give the bot access to the ticket category. After changing the bot\'s permissions, invite it again with the invite link above.', 'mut'));
}
// The message with the "Report a problem" button: players press it in Discord and get a bug report form.
function reportButtonActions(det, dc) {
  det.appendChild(el('p', 'The bot posts this message with a button. A player who presses it gets a form (Minecraft name, what happened, where and when); the report lands in Bug reports like one sent in game, and they get its ID. With Simple Discord Link their name is filled in for them. Needs the live connection (Buttons and commands).', 'mut'));
  var rb = dc.reportButton, a = el('div', null, 'actions');
  if (rb) a.appendChild(el('span', 'Posted in channel ' + rb.channel + ': posting again updates that message.', 'mut'));
  if (canAct) {
    var b = el('button', rb ? 'Update the message' : 'Post the message', 'primary');
    b.addEventListener('click', function () {
      if (dirtyCount()) { toast('Save your changes first.', true); return; }
      b.disabled = true;
      post('/api/settings/discord/report-button', {}).then(function (r) { toast(r.message); loadSettings(); }, function (e) { if (e.message !== 'auth') toast(e.message, true); b.disabled = false; });
    });
    a.appendChild(b);
  }
  det.appendChild(a);
}
// ---- Access (admins only): personal links and the in-game role of their owners
function loadAccess() {
  api('/api/access').then(renderAccess, function (e) { if (e.message !== 'auth') toast(e.message, true); });
}
var ROLE_NAMES = { admin: 'admin', staff: 'staff', helper: 'helper', none: 'no access any more', unknown: 'not checked yet' };
var ROLE_CHOICES = [['admin', 'Admin'], ['staff', 'Staff'], ['helper', 'Helper'], ['none', 'No access'], ['auto', 'Automatic (groups / op level)']];
function setRole(who, role, done) {
  post('/api/access/role', { who: who, role: role }).then(function (r) { toast(r.message); renderAccess(r); }, function (e) { if (e.message !== 'auth') toast(e.message, true); if (done) done(); });
}
function renderAccess(d) {
  var box = $('accessBox'); if (!box) return; clear(box);
  var how = d.luckPerms
    ? 'Roles come from LuckPerms (' + d.helperPermission + ', ' + d.staffPermission + ', ' + d.adminPermission + '), with operator level ' + d.helperOpLevel + ' / ' + d.staffOpLevel + ' / ' + d.adminOpLevel + ' where the node is not set. Changing a role here sets those nodes on the player in LuckPerms.'
    : 'Helpers are operators of level ' + d.helperOpLevel + '+, staff level ' + d.staffOpLevel + '+, admins level ' + d.adminOpLevel + '+ (no LuckPerms on this server, so roles are changed with the op list).';
  box.appendChild(el('p', how + ' Helpers can look, add notes and logs and ask for logs; staff can do everything else; admins also manage access. Roles are checked every 30 seconds. A link comes from /forensics panel in game' + (d.linkDays > 0 ? ' and lasts ' + d.linkDays + ' days.' : ' and does not expire.') + ' The shared token ' + (d.sharedActions ? 'can also make changes.' : 'can only look.') + ' The admin token (adminToken in crash-forensics/tokens.json) has admin rights without a personal link; it is never shown here. To replace it, delete it from the file and restart the server.', 'mut'));
  var editable = d.luckPerms && isAdmin && canAct;
  var links = d.links || [];
  if (!links.length) box.appendChild(el('p', 'Nobody has a personal link yet.', 'mut'));
  else box.appendChild(table(['Who', 'Role now', 'Made', 'Last used', 'Expires', ''], links.map(function (l) {
    var tr = el('tr');
    var who = el('td', l.name); if (l.online) who.appendChild(el('span', '  online', 'ok')); tr.appendChild(who);
    var rc = el('td');
    if (editable) {
      var sel = el('select', null, 'mini');
      ROLE_CHOICES.forEach(function (o) { var op = el('option', o[1]); op.value = o[0]; if (o[0] === l.role) op.selected = true; sel.appendChild(op); });
      if (!ROLE_CHOICES.some(function (o) { return o[0] === l.role; })) { var cur = el('option', ROLE_NAMES[l.role] || l.role); cur.value = ''; cur.selected = true; sel.insertBefore(cur, sel.firstChild); }
      sel.addEventListener('change', function () { if (sel.value) { sel.disabled = true; setRole(l.id, sel.value, function () { sel.disabled = false; }); } });
      rc.appendChild(sel);
    } else rc.appendChild(el('span', ROLE_NAMES[l.role] || l.role, l.role === 'none' ? 'warn' : l.role === 'admin' ? '' : 'mut'));
    tr.appendChild(rc);
    tr.appendChild(el('td', fmtShort(l.createdMs), 'nowrap'));
    tr.appendChild(el('td', l.lastUsedMs ? sinceText(l.lastUsedMs) : 'never', 'nowrap mut'));
    tr.appendChild(el('td', l.expiresMs ? fmtShort(l.expiresMs) : 'never', 'nowrap mut'));
    var a = el('td', null, 'actions');
    if (canAct) {
      var rv = el('button', 'End link');
      confirmClick(rv, 'Click again to end it', function () {
        post('/api/access/revoke', { id: l.id }).then(function (r) { toast(r.message); renderAccess(r); }, function (e) { if (e.message !== 'auth') toast(e.message, true); });
      });
      a.appendChild(rv);
    }
    tr.appendChild(a);
    return tr;
  })));
  // roles given here to players without a link yet (they may not have joined): a folded list
  var pend = d.pending || [];
  if (pend.length) {
    var pf = fold('settings:pending-roles', 'note', false);
    pf.appendChild(el('summary', 'Roles given, no panel link yet (' + pend.length + ')'));
    pf.appendChild(el('p', 'They get their link with /forensics panel in game. The role is already set in LuckPerms.', 'mut'));
    pf.appendChild(table(['Who', 'Role', 'Joined', 'Given', 'By', ''], pend.map(function (g) {
      var tr = el('tr');
      tr.appendChild(el('td', g.name || g.id));
      var rc = el('td');
      if (editable) {
        var sel = el('select', null, 'mini');
        ROLE_CHOICES.forEach(function (o) { var op = el('option', o[1]); op.value = o[0]; if (o[0] === g.role) op.selected = true; sel.appendChild(op); });
        sel.addEventListener('change', function () { sel.disabled = true; setRole(g.id, sel.value, function () { sel.disabled = false; }); });
        rc.appendChild(sel);
      } else rc.appendChild(el('span', ROLE_NAMES[g.role] || g.role));
      tr.appendChild(rc);
      tr.appendChild(el('td', g.joined ? 'yes' : 'not yet', g.joined ? 'mut' : 'warn'));
      tr.appendChild(el('td', fmtShort(g.atMs), 'nowrap mut'));
      tr.appendChild(el('td', g.by || '-', 'mut'));
      var a = el('td', null, 'actions');
      if (editable) {
        var rm = el('button', 'Remove role');
        rm.title = 'Removes the CrashForensics permissions from them in LuckPerms (Automatic).';
        confirmClick(rm, 'Click again to remove it', function () { setRole(g.id, 'auto'); });
        a.appendChild(rm);
      }
      tr.appendChild(a);
      return tr;
    })));
    box.appendChild(pf);
  }
  // someone without a link yet: give them a role by name, then they run /forensics panel
  if (editable) {
    var row = el('div', null, 'actions');
    row.appendChild(el('span', 'Give a role:', 'mut'));
    var nm = el('input', null, 'namebox'); nm.placeholder = 'Minecraft name'; nm.maxLength = 16;
    var rs = el('select');
    ROLE_CHOICES.forEach(function (o) { var op = el('option', o[1]); op.value = o[0]; if (o[0] === 'helper') op.selected = true; rs.appendChild(op); });
    var go = el('button', 'Set');
    go.addEventListener('click', function () {
      if (!/^[A-Za-z0-9_]{1,16}$/.test(nm.value.trim())) { toast('Type a Minecraft name.', true); return; }
      go.disabled = true; setRole(nm.value.trim(), rs.value, function () { go.disabled = false; });
    });
    row.appendChild(nm); row.appendChild(rs); row.appendChild(go);
    box.appendChild(row);
    box.appendChild(el('p', 'They do not need to have joined yet. Once they join, /forensics panel gives them their link.', 'mut'));
  }
}

function showSettingsResult(lines, bad) {
  var r = $('settingsResult'); clear(r);
  (lines || []).forEach(function (l) { r.appendChild(el('div', l, bad ? 'bad' : 'mut')); });
}
function saveDiscord() {
  return post('/api/settings/discord', { edits: dcEdits }).then(function (r) {
    dcEdits = {}; showSettingsResult(r.lines); settingsData = r.settings; renderSettings(); toast('Discord settings saved.');
  }, function (e) { if (e.message !== 'auth') { toast(e.message, true); showSettingsResult([e.message], true); } });
}
$('st-save').addEventListener('click', function () {
  var jobs = [];
  if (Object.keys(cfgEdits).length) jobs.push(function () {
    return post('/api/settings/save', { edits: cfgEdits }).then(function (r) { cfgEdits = {}; showSettingsResult(r.lines); settingsData = r.settings; }, function (e) { if (e.message !== 'auth') { toast(e.message, true); showSettingsResult([e.message], true); } throw e; });
  });
  if (Object.keys(dcEdits).length) jobs.push(saveDiscord);
  if (cfKeyPending) jobs.push(function () {
    return post('/api/mods/curseforge-key', { key: cfKeyPending }).then(function (r) { cfKeyPending = ''; toast(r.message); return api('/api/settings').then(function (d) { settingsData = d; }); }, function (e) { if (e.message !== 'auth') toast(e.message, true); throw e; });
  });
  jobs.reduce(function (p, j) { return p.then(j); }, Promise.resolve()).then(function () { renderSettings(); toast('Settings saved.'); }, function () { renderSettings(); });
});
$('st-undo').addEventListener('click', function () { cfgEdits = {}; dcEdits = {}; cfKeyPending = ''; renderSettings(); });
