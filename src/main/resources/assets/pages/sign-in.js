/* The sign-in page: a passkey, a code by email or a code from the server's console (the root part decides, stage 6). */

// Theme management for login page
(function() {
    function getBrowserTheme() { return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'; }
    function getTheme() { const saved = localStorage.getItem('theme'); if (saved === 'light' || saved === 'dark') return saved; return getBrowserTheme(); }
    function applyTheme(theme) { document.documentElement.setAttribute('data-theme', theme); const icon = document.getElementById('themeIconLogin'); if (icon) icon.className = theme === 'dark' ? 'fas fa-moon' : 'fas fa-sun'; }
    function toggleTheme() { const current = document.documentElement.getAttribute('data-theme'); const newTheme = current === 'dark' ? 'light' : 'dark'; localStorage.setItem('theme', newTheme); applyTheme(newTheme); }
    applyTheme(getTheme());
    window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => { if (!localStorage.getItem('theme')) applyTheme(getBrowserTheme()); });
    window.toggleLoginTheme = toggleTheme;
})();
panelActions({ toggleLoginTheme: function () { window.toggleLoginTheme(); } });

const el = id => document.getElementById(id);

function showError(msg) { el('successAlert').classList.add('d-none'); el('errorMessage').textContent = msg; el('errorAlert').classList.remove('d-none'); }
function showInfo(msg) { el('errorAlert').classList.add('d-none'); el('successAlert').textContent = msg; el('successAlert').classList.remove('d-none'); }
// Arrived here from a session that ended: the half hour without activity (panel-session.js signed out) or a session the
// server no longer has (panel.js: its twelve hours, the panel restarted), or the server's restart the page waited for
// (panel-reboot.js). Said once, and the address is the sign-in's again.
(function () {
    const reasons = { idle: 'login.sessionIdle', ended: 'login.sessionEnded', rebooted: 'login.sessionRebooted' };
    const why = new URLSearchParams(location.search).get('session');
    if (Object.prototype.hasOwnProperty.call(reasons, why)) {
        showInfo(t(reasons[why]));
        history.replaceState(null, '', '/index');
    }
})();
// Where to go once signed in, when a page sent the person here to come back to it: only the pages of this list, by
// name (the Updates page, after the panel's own update restarted it and its session with it: updates.js). Read now, before
// the address is the sign-in's again; anything else is the server's own choice.
const THEN = (function () {
    const pages = { updates: '/updates' };
    const then = new URLSearchParams(location.search).get('then');
    return Object.prototype.hasOwnProperty.call(pages, then) ? pages[then] : '';
})();
function hideAlerts() { el('errorAlert').classList.add('d-none'); el('successAlert').classList.add('d-none'); }
function go(step) {
    document.querySelectorAll('.step').forEach(s => s.classList.remove('active'));
    el('step-' + step).classList.add('active');
    hideAlerts();
    const first = { start: 'btnPasskey', code: 'emailCode', console: 'consoleCode' }[step];
    if (first) el(first).focus();
}
document.querySelectorAll('[data-back]').forEach(a => a.addEventListener('click', e => { e.preventDefault(); go('start'); }));
el('linkConsole').addEventListener('click', e => { e.preventDefault(); go('console'); });

// The one-time token in the X-CSRF-Token header (panelPost reads it from the hidden field); every answer, a refusal
// too, carries the token for the next request
async function post(url, body) {
    const d = await panelAnswer(panelPost(url, body));
    if (typeof d.csrf_token === 'string' && d.csrf_token) el('csrf_token').value = d.csrf_token;
    return d;
}
async function busy(btn, job) {
    btn.disabled = true;
    try { await job(); } catch (err) { showError(t('login.connectionError')); }
    btn.disabled = false;
}
function enter(d) {
    showInfo(t('login.success'));
    // The server's choice wins when it is not Home (a panel without a passkey goes to Account to make one).
    const to = d.redirect || '/home';
    window.location.href = to === '/home' && THEN ? THEN : to;
}

// Passkey: no name to type, the device knows which account the passkey is for
el('btnPasskey').addEventListener('click', function() {
    const btn = this;
    hideAlerts();
    if (!window.PublicKeyCredential || !navigator.credentials) { showError(t('login.passkey.unsupported')); return; }
    busy(btn, async () => {
        const o = await post('/api/passkeys/authenticate-options', {});
        if (!o.success) { showError(o.error || t('login.passkey.optionsError')); return; }
        let cred;
        try { cred = await navigator.credentials.get(webauthnGetOptions(o.options)); }
        catch (err) { showError(err && err.name === 'NotAllowedError' ? t('login.cancelled') : t('login.passkey.error', { message: err.message })); return; }
        const r = await post('/api/passkeys/authenticate', { request: o.request, credential: webauthnCredentialJson(cred) });
        if (r.success) enter(r); else showError(r.error || t('login.passkey.failed'));
    });
});

// Code by email: the response is the same for every address, so the page does not know whether it exists
let lastEmail = '';
async function requestCode(btn) {
    // Exactly as typed (rule r4): a space at an edge is refused, never taken away; the field's own rule (panelFits)
    const email = el('email').value;
    if (!panelFits(el('email'))) { showError(t('login.email.invalid')); el('email').focus(); return; }
    await busy(btn, async () => {
        const r = await post('/api/login/code/request', { email: email });
        if (!r.success) { showError(r.error || t('login.error')); return; }
        lastEmail = email;
        go('code');
        showInfo(r.message || t('login.code.sentText'));
    });
}
el('emailForm').addEventListener('submit', e => { e.preventDefault(); requestCode(el('btnSendCode')); });
el('linkResend').addEventListener('click', e => { e.preventDefault(); el('email').value = lastEmail; requestCode(el('btnVerifyCode')); });
el('emailCode').addEventListener('input', function() { this.value = this.value.replace(/[^0-9]/g, ''); });
el('codeForm').addEventListener('submit', e => {
    e.preventDefault();
    const code = el('emailCode').value;
    if (!/^[0-9]{6}$/.test(code)) { showError(t('login.code.enterValid')); return; }
    busy(el('btnVerifyCode'), async () => {
        const r = await post('/api/login/code/verify', { email: lastEmail, code: code });
        if (r.success) enter(r); else { showError(r.error || t('login.error')); el('emailCode').select(); }
    });
});

// Code from the server console: twelve digits, the spaces between the groups do not count
el('consoleCode').addEventListener('input', function() { this.value = this.value.replace(/[^0-9 ]/g, ''); });
el('consoleForm').addEventListener('submit', e => {
    e.preventDefault();
    const code = el('consoleCode').value.replace(/ /g, '');
    if (!/^[0-9]{12}$/.test(code)) { showError(t('login.console.enterValid')); return; }
    busy(el('btnConsole'), async () => {
        const r = await post('/api/login/console/verify', { code: code });
        if (r.success) enter(r); else { showError(r.error || t('login.error')); el('consoleCode').select(); }
    });
});
