// ---------------------------------------------------------------- Browser notifications
// While the panel is open: a desktop notification for each new high or critical incident (the bell in the top bar turns
// them on; the browser asks for permission once). Remembered per browser. Clicking a notification opens the incident.

var notifySeen = null;   // incident ids already known (null until the first list arrived)

function notifyOn() { return recall('cf-notify') === 'on' && typeof Notification !== 'undefined' && Notification.permission === 'granted'; }

function updateNotifyBtn() {
  var b = $('notifyBtn'); if (!b) return;
  if (typeof Notification === 'undefined') { b.hidden = true; return; }
  var on = notifyOn();
  b.setAttribute('aria-pressed', on ? 'true' : 'false');
  b.title = 'Notifications for new high and critical incidents: ' + (on ? 'on' : Notification.permission === 'denied' ? 'blocked in the browser settings' : 'off');
}

function notifyNew(incidents) {
  if (notifySeen === null) {   // the first list: everything already there is old news
    notifySeen = {};
    incidents.forEach(function (i) { notifySeen[i.id] = 1; });
    return;
  }
  var fresh = incidents.filter(function (i) { return !notifySeen[i.id]; });
  fresh.forEach(function (i) { notifySeen[i.id] = 1; });
  if (!notifyOn()) return;
  fresh.filter(function (i) { var s = sevOfIncident(i); return s === 'critical' || s === 'high'; }).slice(0, 3).forEach(function (i) {
    try {
      var n = new Notification(sevOfIncident(i).toUpperCase() + ': ' + kindName(i.category) + ' (' + (i.code || i.id) + ')', {
        body: incName(i) + (i.reason ? ' \u00b7 ' + String(i.reason).slice(0, 140) : ''), tag: i.id
      });
      n.onclick = function () { window.focus(); openIncident(i.id); n.close(); };
    } catch (e) { /* some browsers only allow notifications from a service worker */ }
  });
}

$('notifyBtn').addEventListener('click', function () {
  if (typeof Notification === 'undefined') return;
  if (notifyOn()) { keep('cf-notify', 'off'); updateNotifyBtn(); toast('Notifications off.'); return; }
  Notification.requestPermission().then(function (p) {
    if (p === 'granted') { keep('cf-notify', 'on'); toast('Notifications on: new high and critical incidents show up while the panel is open.'); }
    else toast('The browser did not allow notifications. Allow them for this site in its settings.', true);
    updateNotifyBtn();
  });
});
