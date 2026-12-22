/* The warning before the session ends for inactivity (rule r9, on rule r14's half hour), as in DaemoxCP Mail.
 *
 * The server ends a session after half an hour without a request of the administrator's (WebSessions.IDLE_SECONDS,
 * data-session-seconds on the dialog). Two minutes before, a dialog says so and offers to stay: staying is one request
 * (GET /api/session). Closing the dialog is staying too: whoever closes it is there. Nobody answers: the page signs out
 * by itself, so the session ends when the page says it does, and the sign-in page says why. A request the page makes by
 * itself is not activity (panelRepeat, panelLater, panelQuietly in panel.js), as for the server. The page counts from the
 * moment it sent its last request, the server from the moment it got it: the page's half hour ends first.
 * The panel's tabs tell each other their last request (BroadcastChannel): a tab left alone neither warns nor signs out
 * while another one is in use. Only on the pages with the panel's frame: the sign-in page has no dialog. */
document.addEventListener('DOMContentLoaded', function () {
    var template = document.getElementById('panelSessionTemplate');
    if (!template || typeof bootstrap === 'undefined') return;
    document.body.appendChild(template.content.cloneNode(true));
    var modal = document.getElementById('panelSessionModal');
    var seconds = Number(modal.getAttribute('data-session-seconds'));
    var sessionMs = seconds * 1000;
    var warnMs = 120 * 1000;
    if (!(sessionMs > warnMs)) return;
    var last = panelLastActivity || Date.now();
    var told = 0;
    var shown = false;
    var leaving = false;
    var opener = null;
    var channel = null;
    try { channel = new BroadcastChannel('daemoxcp-web-session'); } catch (e) { channel = null; }
    if (channel) {
        channel.onmessage = function (e) {
            // Another tab's last request: a time, and not one from the future.
            if (typeof e.data !== 'number' || e.data - Date.now() > 5000) return;
            last = Math.max(last, e.data);
        };
    }

    function left() {
        return last + sessionMs - Date.now();
    }

    function clock(ms) {
        var s = Math.max(0, Math.ceil(ms / 1000));
        return Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0');
    }

    function say(ms) {
        document.getElementById('panelSessionText').textContent =
            panelTr('session.idleText', { minutes: Math.round(seconds / 60), left: clock(ms) });
    }

    function show(ms) {
        say(ms);
        if (shown) return;
        shown = true;
        opener = document.activeElement;
        bootstrap.Modal.getOrCreateInstance(modal).show();
    }

    function hide() {
        if (!shown) return;
        bootstrap.Modal.getOrCreateInstance(modal).hide();
    }

    function stay() {
        fetch('/api/session', { headers: { 'Accept': 'application/json' } }).catch(function () { });
    }

    // where: '/index?session=idle' when the time ran out, '/index' when the administrator chose to sign out.
    function signOut(where) {
        if (leaving) return;
        leaving = true;
        // The 401 of a session already over must not take the page elsewhere first (panel.js).
        window.panelSessionEnded = true;
        // During the panel's own update (updates.js) the sign-in brings back to the Updates page and its outcome.
        if (window.panelUpdatePending) where += (where.indexOf('?') < 0 ? '?' : '&') + 'then=updates';
        panelPost('/logout', {}).catch(function () { }).then(function () { location.replace(where); });
    }

    modal.addEventListener('shown.bs.modal', function () {
        document.getElementById('panelSessionStay').focus();
    });
    modal.addEventListener('hidden.bs.modal', function () {
        shown = false;
        if (!leaving && left() <= warnMs) stay();
        if (opener && document.contains(opener) && typeof opener.focus === 'function') opener.focus();
        opener = null;
    });
    document.getElementById('panelSessionStay').addEventListener('click', hide);
    document.getElementById('panelSessionLeave').addEventListener('click', function () { signOut('/index'); });

    setInterval(function () {
        var own = panelLastActivity || 0;
        if (own > last) last = own;
        if (channel && own > told) {
            told = own;
            channel.postMessage(own);
        }
        if (leaving) return;
        var ms = left();
        if (ms <= 0) signOut('/index?session=idle');
        else if (ms <= warnMs) show(ms);
        else hide();
    }, 1000);
});
