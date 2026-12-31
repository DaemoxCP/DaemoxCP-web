/*
 * DaemoxCP Web: the "the server needs a restart" strip at the top of every page, its restart window, and the page in
 * read-only mode while a restart is scheduled (UPDATES-LIKE-MAIL.md, stage 5), as in DaemoxCP Mail (panel-reboot.js
 * there). The frame (Layout.rebootFrame) puts the strip's place for those who see the system, and the window only for
 * those who can change it; without the place this file does nothing.
 *
 * Before, that a restart was needed was said only on the Updates page, and the restart was on the Server page: kernel
 * patches stayed without effect until someone happened to come by. Loaded in the <head> after panel.js: what needs the
 * page waits for DOMContentLoaded.
 */
var panelReboot = { state: null, poll: null, at: 0, sawDown: false, notice: null };

// The restart's reads and changes, in the pages' shape (panel.js): the token in the header, a refusal as {success: false}.
function panelRebootApi(action, extra) {
    return panelAnswer(panelPost('/system_api', Object.assign({ action: action }, extra || {})));
}

function panelRebootButton(cls, icon, label, action) {
    var b = panelEl('button', 'btn btn-sm ' + cls);
    b.type = 'button';
    panelIconText(b, icon, label);
    b.setAttribute('data-action', action);
    return b;
}

// Why a restart: a kernel installed and not running (needed), or patches installed after the boot (advised).
function panelRebootWhy(r) {
    if (r && r.state === 'needed') return panelTr('rb.needed', { installed: r.installedKernel, running: r.runningKernel });
    if (r && r.state === 'advised') return panelTr('rb.advised');
    return '';
}

// The restart time in the viewer's time zone (r13: converted only to show it).
function panelRebootTime(ms) {
    return new Intl.DateTimeFormat(window.I18N_LANG || undefined, { hour: '2-digit', minute: '2-digit', timeZoneName: 'short' })
        .format(new Date(ms));
}

// When the window's content changes the pressed button may go: the focus would leave the window and Esc would no
// longer close it. It goes back to the close button (r9: the focus is never lost).
function panelRebootKeepFocus() {
    var modal = document.getElementById('panelRebootModal');
    if (modal && modal.classList.contains('show') && !modal.contains(document.activeElement)) {
        var close = modal.querySelector('.btn-close');
        if (close) close.focus();
    }
}

// The strip: there only when a restart is needed or advised, or one is scheduled; read again after every action.
// The pages that show the restart too (the Updates page) hear the state with the "panel:reboot" event.
function panelRebootRefresh() {
    var box = document.getElementById('panelRebootBanner');
    if (!box) return Promise.resolve(null);
    return panelRebootApi('reboot_state').then(function (r) {
        panelReboot.state = r;
        panelRestartLock(!!(r && r.success && r.scheduled));
        // A restart scheduled from another tab or by someone else: this page too follows it, and lands on the sign-in.
        if (r && r.success && r.scheduled && r.at && !panelReboot.poll) {
            panelReboot.at = panelRebootAt(r);
            panelReboot.sawDown = false;
            panelRebootWatch();
        }
        document.dispatchEvent(new CustomEvent('panel:reboot', { detail: r }));
        if (window.panelRebootPending) return r;
        if (!r || !r.success || (r.state === 'none' && !r.scheduled)) {
            box.hidden = true;
            box.replaceChildren();
            return r;
        }
        var line = panelEl('div', 'alert ' + (r.state === 'advised' && !r.scheduled ? 'alert-info' : 'alert-warning')
            + ' d-flex flex-wrap align-items-center gap-2 mb-0');
        line.setAttribute('role', 'status');
        var icon = panelEl('i', 'fas ' + (r.scheduled ? 'fa-clock' : 'fa-rotate-right'));
        icon.setAttribute('aria-hidden', 'true');
        var text = panelEl('span', 'flex-grow-1', r.scheduled
            ? (r.at ? panelTr('rb.lockedAt', { time: panelRebootTime(r.at) }) : panelTr('rb.locked')) : panelRebootWhy(r));
        line.append(icon, text);
        if (box.getAttribute('data-can-reboot') === 'true') {
            line.append(r.scheduled
                ? panelRebootButton('btn-outline-dark', 'fa-ban', panelTr('rb.cancel'), 'panelRebootCancel')
                : panelRebootButton('btn-warning', 'fa-rotate-right', panelTr('rb.open'), 'panelRebootOpen'));
        } else {
            line.append(panelEl('span', 'small', panelTr('rb.askSuperadmin')));
        }
        box.replaceChildren(line);
        box.hidden = false;
        return r;
    });
}

// With a restart scheduled the panel changes nothing (RestartLock on the server, which refuses anyway): the page's
// buttons look switched off and do nothing, and whoever presses one reads why and what to do. The strip, the windows,
// the menu and the parts that open and close stay: only the page's content (#main) is locked.
function panelRestartLock(on) {
    document.body.classList.toggle('panel-restart-locked', on);
}

// The restart's own buttons stay usable while it is scheduled, as the server lets their actions through (RestartLock):
// the Server page's preview, "Restart now" (an earlier time) and "Cancel the restart". Until 21/12/2026 the lock stopped
// the Server page's cancel too, and only the strip's could cancel (found by the restart lock's flow on the VM).
var PANEL_RESTART_OWN = ['rebootPreview', 'rebootNow', 'rebootCancel', 'panelRebootOpen', 'panelRebootCancel'];

function panelRestartBlocked(e) {
    if (!document.body.classList.contains('panel-restart-locked')) return;
    var el = e.type === 'submit' ? e.target
        : e.target.closest && e.target.closest('button, input[type="submit"], input[type="button"], input[type="checkbox"], input[type="radio"], [data-action]');
    if (!el || !el.closest('#main')) return;
    if (el.closest('#panelRebootBanner, .modal, .panel-notices, [data-bs-toggle], [data-bs-dismiss], summary, .btn-close')) return;
    if (PANEL_RESTART_OWN.indexOf(el.getAttribute('data-action')) >= 0) return;
    e.preventDefault();
    e.stopImmediatePropagation();
    if (!panelReboot.notice || !panelReboot.notice.isConnected) panelReboot.notice = panelSay('warning', panelTr('rb.lockedClick'));
}
document.addEventListener('click', panelRestartBlocked, true);
document.addEventListener('submit', panelRestartBlocked, true);

// The window: why, what stops, when; then the time and the server's return.
function panelRebootOpen() {
    var body = document.getElementById('panelRebootBody');
    var go = document.getElementById('panelRebootGo');
    var when = document.getElementById('panelRebootWhen');
    if (!body || !go) return;
    body.replaceChildren(panelEl('p', 'text-muted mb-0', panelTr('rb.reading')));
    go.disabled = true;
    go.hidden = false;
    when.hidden = false;
    bootstrap.Modal.getOrCreateInstance(document.getElementById('panelRebootModal')).show();
    panelRebootApi('reboot_preview').then(function (r) {
        body.replaceChildren();
        // Refused, or a restart the panel would not come back from (no automatic start), or one the system forbids
        // (/var/run/noshutdown), or one that would cut a job off: said, and no button.
        var stop = !r.success ? (r.error || panelTr('common.errorShort'))
            : !r.rcActive ? panelTr('rb.notBack')
            : r.noshutdown ? panelTr('rb.noshutdown')
            : r.busy ? (r.busyNote || panelTr('rb.busy')) : '';
        // Why, from the strip's state; the preview's own reason only when the strip has none (the same fact, said once).
        var why = panelRebootWhy(panelReboot.state) || (r.success && r.reason ? r.reason : '');
        if (why) body.append(panelEl('p', '', why));
        if (stop) {
            body.append(panelEl('div', 'alert alert-danger mb-0', stop));
            when.hidden = true;
            go.hidden = true;
            panelRebootKeepFocus();
            return;
        }
        var services = (r.services || []).map(function (s) { return s && s.name ? s.name : String(s); }).join(', ');
        if (services) body.append(panelEl('p', '', panelTr('rb.stops', { list: services })));
        body.append(panelEl('p', '', panelTr('rb.sitesDown')));
        body.append(panelEl('p', 'mb-0', panelTr('rb.panelBack')));
        go.disabled = false;
    });
}

function panelRebootGo() {
    var go = document.getElementById('panelRebootGo');
    var body = document.getElementById('panelRebootBody');
    var picked = document.querySelector('input[name="panelRebootMinutes"]:checked');
    var minutes = picked ? Number(picked.value) : 1;
    go.disabled = true;
    panelRebootApi('reboot_now', { confirm: 'REBOOT THE SERVER', minutes: minutes }).then(function (r) {
        if (!r.success) {
            body.append(panelEl('div', 'alert alert-danger mt-2 mb-0', r.error || panelTr('common.errorShort')));
            go.disabled = false;
            return;
        }
        panelReboot.at = Date.now() + minutes * 60000;
        panelReboot.sawDown = false;
        body.replaceChildren(panelEl('p', 'fw-semibold', panelTr('rb.at', { time: panelRebootTime(panelReboot.at) })),
            panelRebootButton('btn-outline-secondary', 'fa-ban', panelTr('rb.cancel'), 'panelRebootCancel'));
        go.hidden = true;
        document.getElementById('panelRebootWhen').hidden = true;
        panelRebootKeepFocus();
        panelRebootRefresh();
        panelRebootWatch();
    });
}

function panelRebootCancel() {
    panelRebootApi('reboot_cancel').then(function (r) {
        if (panelReboot.poll) { clearInterval(panelReboot.poll); panelReboot.poll = null; }
        window.panelRebootPending = false;
        var body = document.getElementById('panelRebootBody');
        if (body) body.replaceChildren(panelEl('div', 'alert alert-' + (r.success ? 'success' : 'danger') + ' mb-0',
            r.success ? panelTr('rb.cancelled') : (r.error || panelTr('common.errorShort'))));
        if (!r.success) panelSay('danger', r.error || panelTr('common.errorShort'));
        else if (!document.getElementById('panelRebootModal') || !document.getElementById('panelRebootModal').classList.contains('show'))
            panelSay('success', panelTr('rb.cancelled'));
        panelRebootKeepFocus();
        panelRebootRefresh();
    });
}

// After the restart time: while the server shuts down or is down (no answer, or the page of what is in front of it, a
// 5xx), the strip says it is restarting. When it answers again after having been down, the session is gone (sessions
// last for one start of the panel): the sign-in page, which says the server restarted. If after ten minutes it was
// never down, the restart did not happen, and the strip says what it reads.
// A page that slept meanwhile (a closed laptop, a hidden tab) finds the server back without having seen it down: long after
// the time a lost session is not the shutdown's any more, and it goes to the sign-in too. One cancelled or moved from
// another page: asked every 30 seconds before the time; once it has come, over after a minute and a half (a server that
// shuts down may answer so for a moment).
function panelRebootWaiting() {
    var box = document.getElementById('panelRebootBanner');
    var line = panelEl('div', 'alert alert-warning mb-0', panelTr('rb.waiting'));
    line.setAttribute('role', 'status');
    if (box) { box.replaceChildren(line); box.hidden = false; }
    var body = document.getElementById('panelRebootBody');
    if (body) body.replaceChildren(panelEl('p', 'mb-0', panelTr('rb.waiting')));
}

// The restart's time by this browser's clock, which may be minutes away from the server's: what is counted here starts from it.
function panelRebootAt(r) {
    return r.now ? Date.now() + (r.at - r.now) : r.at;
}

// The one that was followed is no more: the strip is read again, and follows the new one if there is one.
function panelRebootAgain() {
    clearInterval(panelReboot.poll);
    panelReboot.poll = null;
    window.panelRebootPending = false;
    panelRebootRefresh();
}

function panelRebootWatch() {
    if (panelReboot.poll) clearInterval(panelReboot.poll);
    panelReboot.asked = Date.now();
    panelReboot.poll = panelRepeat(function () {
        var early = Date.now() < panelReboot.at;
        if (early && Date.now() - panelReboot.asked < 30000) return;
        panelReboot.asked = Date.now();
        // From here a lost session is the restart's, not a reason to leave at once (panel.js reads this).
        if (!early) window.panelRebootPending = true;
        panelRebootApi('reboot_state').then(function (r) {
            if (!panelReboot.poll) return;
            var known = r && r.success && !r.scheduledUnknown, on = known && r.scheduled && r.at;
            if (early) {
                if (known && (!r.scheduled || (on && Math.abs(panelRebootAt(r) - panelReboot.at) > 30000))) panelRebootAgain();
                return;
            }
            var down = !r || r.status === 0 || r.status >= 500;
            if (down) {
                panelReboot.sawDown = true;
                panelRebootWaiting();
            } else if (r.status === 401) {
                if (panelReboot.sawDown || Date.now() > panelReboot.at + 3 * 60000) {
                    clearInterval(panelReboot.poll);
                    location.replace('/index?session=' + (panelReboot.sawDown ? 'rebooted' : 'ended'));
                } else {
                    panelRebootWaiting();
                }
            } else if (on && panelRebootAt(r) > Date.now()) {
                panelRebootAgain();
            } else if (Date.now() > panelReboot.at + (known && !r.scheduled ? 1.5 : 10) * 60000) {
                panelRebootAgain();
            }
        });
    }, 5000);
}

panelActions({
    panelRebootOpen: panelRebootOpen,
    panelRebootGo: panelRebootGo,
    panelRebootCancel: panelRebootCancel
});

// The window is in a <template> (Layout.rebootFrame) and goes at the end of the page: inside the page, before its
// title, its <h2> came before the page's own h1.
document.addEventListener('DOMContentLoaded', function () {
    var tpl = document.getElementById('panelRebootTemplates');
    if (tpl) document.body.appendChild(tpl.content.cloneNode(true));
    panelRebootRefresh();
});
