/*
 * DaemoxCP Web: what every page of the panel shares, loaded in the <head> of each one (CLASS-SPLIT.md, stage 2).
 * It used to be written inside every page; as a file of its own it is the same for all, the browser keeps it, and the
 * pages can run under a Content-Security-Policy without 'unsafe-inline' (r15).
 *
 * Loaded before the page exists: what needs the page waits for DOMContentLoaded. It declares no global named like
 * the pages' own (el, csrfToken): a page's "const el" next to a global function el would stop the whole page
 * (PageAssetsTest checks it).
 */

// ---------- The page's CSRF token: the page's own variable, or its hidden field, or the meta tag ----------
function panelToken() {
    try { if (typeof csrfToken !== 'undefined' && csrfToken) return csrfToken; } catch (e) { }
    var i = document.getElementById('csrf_token');
    if (i && i.value) return i.value;
    var m = document.querySelector('meta[name="csrf-token"]');
    return m ? m.getAttribute('content') : '';
}

// ---------- A value checked by its field's own rule (rule r4) ----------
// The field's pattern, minlength and maxlength are the server's profile (InputProfiles, {{input:NAME}} in the page):
// the scripts keep no copy of a rule. The value exactly as typed, nothing trimmed; printable ASCII only. The pattern is
// compiled as the browser compiles a field's (the v flag), whole.
function panelFits(input) {
    var v = input.value;
    if (input.minLength > 0 && v.length < input.minLength) return false;
    if (input.maxLength >= 0 && v.length > input.maxLength) return false;
    if (!/^[\x20-\x7E]*$/.test(v)) return false;
    var p = input.getAttribute('pattern');
    return !p || new RegExp('^(?:' + p + ')$', 'v').test(v);
}

// The same attributes for a field a script makes: the profile's, from the page's template (InputProfiles.template),
// as text for an input tag; autocomplete given replaces the profile's ("off" for a value that is not the user's own).
function panelInputAttrs(name, autocomplete) {
    var template = document.getElementById('panelInputProfiles');
    var i = template && template.content.querySelector('input[data-profile="' + name + '"]');
    if (!i) return '';
    return Array.prototype.filter.call(i.attributes, function (a) { return a.name !== 'data-profile'; })
        .map(function (a) { return a.name + '="' + escHtml(a.name === 'autocomplete' && autocomplete ? autocomplete : a.value) + '"'; }).join(' ');
}

// ---------- A change asked of the panel: a JSON POST, the session's token in the X-CSRF-Token header ----------
// The only place the server reads the token (ExchangeHelpers.csrf, PAGES-SHAPE.md); never in the body.
function panelPost(url, body) {
    return fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': panelToken() },
        body: JSON.stringify(body || {}) });
}
// ---------- An answer read in the pages' shape (PAGES-SHAPE.md): its status decides ----------
// A JSON object with a 2xx status, as it is. Anything else {success: false, status, error}: the answer's own "error" on
// a refusal, never a success's "message" (a 502 from something in front of the panel may carry one); its status when
// it is not JSON (a proxy's page, never shown); the network's error when there was no answer at all.
async function panelAnswer(request) {
    let r;
    try { r = await request; } catch (e) {
        return { success: false, status: 0, error: panelTr('common.networkError', { message: e && e.message ? e.message : String(e) }) };
    }
    const type = r.headers.get('content-type') || '';
    const d = type.includes('application/json') ? await r.json().catch(() => null) : null;
    const status = panelTr('common.serverError', { status: r.status });
    if (d === null || typeof d !== 'object' || Array.isArray(d)) return { success: false, status: r.status, error: status };
    if (!r.ok) return Object.assign({}, d, { success: false, status: r.status, error: typeof d.error === 'string' && d.error ? d.error : status });
    return d;
}
// A long work the server goes on with by itself ({success: true, running: number}): asked for until it ends, sooner at
// first and then every ten seconds; its answer. A network that comes and goes, or a panel starting again, is waited for.
// Not the administrator's own requests: a page left open on a long backup does not keep the session alive.
async function panelFollow(ask) {
    for (let pause = 1500, lost = 0; ; pause = Math.min(pause * 1.4, 10000)) {
        await new Promise(done => setTimeout(done, pause));
        const d = await panelAnswer(panelQuietly(ask));
        if (d.success && d.running) { lost = 0; continue; }
        if (!d.success && (d.status === 0 || d.status >= 502) && ++lost < 30) continue;
        return d;
    }
}
// A list the server answers as it is, a JSON array with a 2xx status (/get_mysql_user_db_list): the array; anything
// else read as panelAnswer reads it, so a refusal, a status that is not JSON or the network are {success: false, ...}.
async function panelList(request) {
    let r;
    try { r = await request; } catch (e) { return panelAnswer(Promise.reject(e)); }
    if (r.ok) {
        const d = await r.clone().json().catch(() => null);
        if (Array.isArray(d)) return d;
    }
    return panelAnswer(Promise.resolve(r));
}
// What an answer says went wrong: "error" in the pages' shape, "message" in the answers made before it.
function panelError(d, fallback) {
    if (d && typeof d.error === 'string' && d.error) return d.error;
    if (d && typeof d.message === 'string' && d.message) return d.message;
    return fallback;
}

// ---------- Actions: one listener for the whole page, instead of onclick written in the HTML ----------
// <button data-action="name"> calls the function registered with panelActions({ name: function (event, element) }),
// with "this" the element, as onclick did; data-on-change, data-on-input, data-on-submit and data-on-keydown the same
// for those events. As with onclick, an element inside another with an action runs first, then the outer one, unless
// the function stops the event (event.stopPropagation()).
var panelActionHandlers = {};
function panelActions(map) {
    Object.keys(map).forEach(function (name) { panelActionHandlers[name] = map[name]; });
}
(function () {
    var kinds = { click: 'data-action', change: 'data-on-change', input: 'data-on-input', submit: 'data-on-submit', keydown: 'data-on-keydown' };
    Object.keys(kinds).forEach(function (type) {
        var attr = kinds[type];
        document.addEventListener(type, function (event) {
            for (var node = event.target; node && node !== document; node = node.parentNode) {
                if (node.nodeType !== 1 || !node.hasAttribute(attr)) continue;
                var name = node.getAttribute(attr);
                var handler = panelActionHandlers[name];
                if (typeof handler !== 'function') { console.error('panel: no action named ' + name); return; }
                handler.call(node, event, node);
                if (event.cancelBubble) return;
            }
        });
    });
})();

// ---------- WebAuthn: the options from the server in JSON, the authenticator's answer back in JSON ----------
function b64uToBuf(s) {
    s = s.replace(/-/g, '+').replace(/_/g, '/');
    while (s.length % 4) s += '=';
    const bin = atob(s), out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out.buffer;
}
function bufToB64u(buf) {
    const bytes = new Uint8Array(buf);
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function webauthnGetOptions(json) {
    const pk = Object.assign({}, json.publicKey);
    pk.challenge = b64uToBuf(pk.challenge);
    if (pk.allowCredentials) pk.allowCredentials = pk.allowCredentials.map(c => Object.assign({}, c, { id: b64uToBuf(c.id) }));
    return { publicKey: pk };
}
function webauthnCreateOptions(json) {
    const pk = Object.assign({}, json.publicKey);
    pk.challenge = b64uToBuf(pk.challenge);
    pk.user = Object.assign({}, pk.user, { id: b64uToBuf(pk.user.id) });
    if (pk.excludeCredentials) pk.excludeCredentials = pk.excludeCredentials.map(c => Object.assign({}, c, { id: b64uToBuf(c.id) }));
    return { publicKey: pk };
}
function webauthnCredentialJson(cred) {
    const r = cred.response;
    const out = { type: cred.type, id: cred.id, rawId: bufToB64u(cred.rawId), clientExtensionResults: {},
        response: { clientDataJSON: bufToB64u(r.clientDataJSON) } };
    if (r.attestationObject) out.response.attestationObject = bufToB64u(r.attestationObject);
    if (r.authenticatorData) {
        out.response.authenticatorData = bufToB64u(r.authenticatorData);
        out.response.signature = bufToB64u(r.signature);
        if (r.userHandle) out.response.userHandle = bufToB64u(r.userHandle);
    }
    return out;
}

// ---------- The question window and the notices (panelAsk, panelConfirm, panelPrompt, panelSay) ----------
function panelEl(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined && text !== null) e.textContent = String(text);
    return e;
}
function panelTr(key, params) { return typeof window.t === 'function' ? window.t(key, params) : key; }

// ---------- Dates, times and numbers in the panel's language, never the browser's ----------
// An English browser with the panel in Italian read "12/1/2027" (12 January to an Italian) for a certificate ending on
// 1 December: every page writes them here, with the panel's language (window.I18N_LANG), as DaemoxCP Mail does. A date
// alone ("2027-12-21") is that day where the reader is, not midnight UTC (a day earlier west of Greenwich).
// Whether this server has a service (nginx, php, mysql, kafka): the frame says it (Layout.sidebar). A page's text about
// one that is not installed is not shown.
function panelHas(service) {
    const frame = document.getElementById('sidebar');
    return !!frame && (frame.dataset.installed || '').split(' ').includes(service);
}

function panelLang() { return window.I18N_LANG || document.documentElement.lang || 'en'; }
function panelDateOf(value) {
    if (value instanceof Date) return value;
    const text = String(value == null ? '' : value);
    const day = /^(\d{4})-(\d{2})-(\d{2})$/.exec(text);
    if (day) return new Date(Number(day[1]), Number(day[2]) - 1, Number(day[3]));
    // A moment as the panel's database keeps it ("2026-12-21 15:43:00"): UTC (r13), never the reader's own time.
    if (/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}(:\d{2}(\.\d+)?)?$/.test(text)) return new Date(text.replace(' ', 'T') + 'Z');
    return new Date(value);
}
/** "1 dic 2027" / "Dec 1, 2027"; what is not a date comes back as it was. */
function panelDate(value) {
    const d = panelDateOf(value);
    return isNaN(d.getTime()) ? String(value == null ? '' : value) : d.toLocaleDateString(panelLang(), { day: 'numeric', month: 'short', year: 'numeric' });
}
/** "21 dic 2026, 15:43" / "Dec 21, 2026, 3:43 PM". */
function panelDateTime(value) {
    const d = panelDateOf(value);
    return isNaN(d.getTime()) ? String(value == null ? '' : value) : d.toLocaleString(panelLang(), { dateStyle: 'medium', timeStyle: 'short' });
}
/** The time of day with seconds, for the lines of a job's console. */
function panelTime(value) {
    const d = value === undefined ? new Date() : panelDateOf(value);
    return isNaN(d.getTime()) ? '' : d.toLocaleTimeString(panelLang());
}
/** A number with the panel language's separators. */
function panelNumber(n, options) { return Number(n).toLocaleString(panelLang(), options); }
// An icon and words for a button or a heading, set without markup: the Font Awesome icon first (decorative, the words
// say it), as every button and heading of the panel has one (icons-browser-test.js). For a script that changes their
// words: textContent alone would take the icon away.
function panelIconText(el, icon, text) {
    var i = document.createElement('i');
    i.className = 'fas ' + icon + ' me-1';
    i.setAttribute('aria-hidden', 'true');
    el.replaceChildren(i, document.createTextNode(String(text)));
}

// The question window: title, text (one paragraph per line), the button that goes ahead (options.confirm, red
// with options.danger), the other button (options.cancel, Cancel if not given), and, with input, a field.
// Resolves true or false; with input, the text written or null.
// One question at a time: a question asked while another is open or still closing waits for its end. Bootstrap ignores
// a show() while the window closes, and fires "hidden" only once the backdrop has faded, after the window: a question
// asked in between took that event as its own "no", and its "Yes, go ahead" did nothing (measured in Chrome, 27/11).
var panelAskBusy = null;
function panelAsk(options) {
    if (panelAskBusy) return panelAskBusy.then(function () { return panelAsk(options); });
    var modal = document.getElementById('panelAskModal');
    var field = options.input || null;
    if (!modal || !window.bootstrap) {
        return Promise.resolve(field ? window.prompt(field.label || options.text || '', field.value || '') : window.confirm(options.text || ''));
    }
    panelIconText(document.getElementById('panelAskTitle'), options.danger ? 'fa-triangle-exclamation' : 'fa-circle-question',
        options.title || panelTr('dialog.confirmTitle'));
    var text = document.getElementById('panelAskText');
    text.replaceChildren();
    String(options.text || '').split('\n').forEach(function (line) { if (line.trim()) text.append(panelEl('p', '', line)); });
    var box = document.getElementById('panelAskField');
    var input = document.getElementById('panelAskInput');
    box.hidden = !field;
    if (field) {
        document.getElementById('panelAskLabel').textContent = field.label || '';
        input.value = field.value || '';
        if (field.maxlength) input.maxLength = field.maxlength; else input.removeAttribute('maxlength');
    }
    var go = document.getElementById('panelAskGo');
    go.className = 'btn ' + (options.danger ? 'btn-danger' : 'btn-primary');
    // The red button is for what removes, stops or cannot be undone: its icon warns, as its colour does.
    panelIconText(go, options.danger ? 'fa-triangle-exclamation' : 'fa-check', options.confirm || panelTr('dialog.confirmGo'));
    // A yes-or-no question names both answers (options.cancel): Cancel, Esc and closing give the second one.
    panelIconText(document.getElementById('panelAskCancel'), 'fa-xmark', options.cancel || panelTr('common.cancel'));
    var released;
    // What had the focus (the button that asked): it gets it back when the dialog closes, as a dialog must (WCAG 2.4.3).
    var asker = document.activeElement;
    panelAskBusy = new Promise(function (done) { released = done; });
    return new Promise(function (resolve) {
        var answered = false;
        var answer = function (value) { if (!answered) { answered = true; resolve(value); } };
        var yes = function () {
            answer(field ? input.value : true);
            bootstrap.Modal.getOrCreateInstance(modal).hide();
        };
        var enter = function (e) { if (e.key === 'Enter') { e.preventDefault(); yes(); } };
        go.onclick = yes;
        input.onkeydown = field ? enter : null;
        modal.addEventListener('shown.bs.modal', function () {
            // Bootstrap does not close a window still fading in: answered that quick (a click on the button that goes
            // ahead), it closes now, or the question would stay on the screen with its answer already given.
            if (answered) { bootstrap.Modal.getOrCreateInstance(modal).hide(); return; }
            // Cancel is the button with focus: Enter and Esc say no. With a field, the field.
            (field ? input : document.getElementById('panelAskCancel')).focus();
            if (field) input.select();
        }, { once: true });
        modal.addEventListener('hidden.bs.modal', function () {
            answer(field ? null : false); go.onclick = null; input.onkeydown = null;
            if (asker && asker !== document.body && asker.isConnected && typeof asker.focus === 'function') asker.focus();
            panelAskBusy = null; released();
        }, { once: true });
        bootstrap.Modal.getOrCreateInstance(modal).show();
    });
}
// One question: "Go ahead?", the sentence, Cancel and the button that goes ahead.
function panelConfirm(text, danger) {
    return panelAsk({ text: text, danger: !!danger, confirm: panelTr(danger ? 'dialog.confirmDanger' : 'dialog.confirmGo') });
}
// The same with the red button: for what removes, stops, restarts or cannot be undone.
function panelConfirmDanger(text) { return panelConfirm(text, true); }
// A name to write: the text written, or null for Cancel.
function panelPrompt(label, value, maxlength) {
    return panelAsk({ title: label, input: { label: label, value: value || '', maxlength: maxlength }, confirm: panelTr('dialog.ok') });
}

// How a script scrolls the page: smoothly, unless the system asks for less motion (r9; the styles' own rule is in
// touch-and-motion.css). el.scrollIntoView({ block: 'start', behavior: panelScrollBehavior() }).
function panelScrollBehavior() {
    return window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth';
}

// Something copied for whoever asks; done once it is. A browser that does not let it be copied is said: until 29/12/2026 it was
// silence, and what was pasted afterwards was whatever had been copied before (tests/silent-copies.js looks for it).
async function panelCopy(text, done) {
    try {
        await navigator.clipboard.writeText(text);
    } catch (e) {
        panelSay('warning', t('common.notCopied'));
        return;
    }
    if (done) done();
}

// A notice. kind: success, danger, warning or info. It gives back the notice.
function panelSay(kind, text) {
    var k = { success: 1, danger: 1, warning: 1, info: 1 }[kind] ? kind : 'info';
    var s = String(text === undefined || text === null ? '' : text);
    var box = panelNoticeBox();
    var n = panelEl('div', 'alert alert-' + k + ' alert-dismissible shadow-sm mb-2');
    n.setAttribute('role', k === 'danger' || k === 'warning' ? 'alert' : 'status');
    // The kind said to assistive technology too, never by the colour alone; not twice when the text already begins with
    // it (t('common.error') is "Error: {message}": until 12/12/2026 a screen reader read "Error: Error: ...").
    var said = panelTr('notice.' + k);
    if (s.indexOf(said + ':') !== 0) n.append(panelEl('span', 'visually-hidden', said + ': '));
    s.split('\n').forEach(function (line) { if (line.trim()) n.append(panelEl('p', 'mb-1', line)); });
    var close = panelEl('button', 'btn-close');
    close.type = 'button';
    close.setAttribute('aria-label', panelTr('common.close'));
    close.addEventListener('click', function () { panelNoticeDrop(n); });
    n.append(close);
    box.append(n);
    // In a window taller than the screen, the notice in sight, next to the buttons that asked for it.
    if (box.id !== 'panelNotices' && n.scrollIntoView) n.scrollIntoView({ block: 'nearest' });
    if (k === 'success' || k === 'info') setTimeout(function () { panelNoticeDrop(n); }, 10000);
    return n;
}
// A notice taken away. Inside a window, if it had the focus (its own close button), the focus goes to the window: left
// on the body, Escape would no longer close the window.
function panelNoticeDrop(n) {
    var m = n.closest('.modal');
    var had = n.contains(document.activeElement);
    n.remove();
    if (m && had && m.classList.contains('show')) m.focus();
}
// Where a notice goes (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request 334). With a window open, inside the one
// on top, just above its buttons: above the page, a notice covered the window (its fields, its buttons), and for a screen
// reader an open window (aria-modal) hides the rest of the page, so a notice outside it was not read. Without a window,
// at the top of the page. The page's notices, while a window is open, lie under its backdrop (frame.css).
function panelNoticeBox(except) {
    var top = panelTopWindow(except);
    var box;
    if (top) {
        box = top.querySelector('.panel-dialog-notices');
        if (box) return box;
        box = panelEl('div', 'panel-dialog-notices');
        var foot = top.querySelector('.modal-footer');
        if (foot) foot.parentNode.insertBefore(box, foot);
        else (top.querySelector('.modal-body') || top.querySelector('.modal-content') || top).append(box);
        return box;
    }
    box = document.getElementById('panelNotices');
    if (!box) {
        box = panelEl('div', 'panel-notices');
        box.id = 'panelNotices';
        document.body.appendChild(box);
    }
    return box;
}
// The open window drawn on top (except that one): the highest z-index, since a window opened over others goes above them
// (show.bs.modal below); among equals the last in the page. The shared windows (a question, the confirmation of who you
// are) come early in the page, so the last open one in the page is not always the one on top.
function panelTopWindow(except) {
    var top = null, topZ = -1;
    Array.prototype.forEach.call(document.querySelectorAll('.modal.show'), function (m) {
        if (m === except) return;
        var z = parseInt(getComputedStyle(m).zIndex, 10) || 0;
        if (z >= topZ) { top = m; topZ = z; }
    });
    return top;
}
// A window that closes gives its notices to what is left: the window below, or the page. An error stays until it is
// closed, and a page that says something and then closes the window would have said it where nobody sees it.
document.addEventListener('hide.bs.modal', function (e) {
    if (e.defaultPrevented || !e.target.querySelector) return;
    var box = e.target.querySelector('.panel-dialog-notices');
    if (!box) return;
    var notices = Array.prototype.slice.call(box.children);
    box.remove();
    if (!notices.length) return;
    var to = panelNoticeBox(e.target);
    notices.forEach(function (n) { to.append(n); });
});
// ---------- A job followed: nothing answered is asked again, a refusal is said ----------
// The pages that follow a job by asking its state again and again (MAIL-PARITY.md stage 6, as DaemoxCP Mail) ask this
// first: true when nothing answered (the network, or a gateway that found no panel behind it while it restarts), and the
// page asks again later, the job going on without it. Anything else that is not an answer is a refusal (the job not
// known, the session gone): panelRefused says it once and the following stops, never "still running" for ever and
// never "done".
function panelNoAnswer(d) {
    return !!d && typeof d === 'object' && d.success === false && [0, 502, 503, 504].indexOf(d.status) >= 0;
}
// ---------- A refused answer, said before anything is drawn in its place ----------
// The page's readings refused together (a session gone, the root part not answering) said once in the corner, not
// once each: the first of them, with the server's words; the others keep their own place ("Not known").
var panelRefusedSaid = false;
function panelRefusedOnce(d) {
    if (!d || typeof d !== 'object' || d.success !== false) return false;
    if (!panelRefusedSaid) { panelRefusedSaid = true; panelRefused(d); }
    return true;
}
// The pages that draw what comes back (a table, a report, an editor, a state) ask this first: true when the answer is a
// refusal or there was none (panelAnswer's success false: the server's refusal, a status that is not JSON, the network),
// said once in red with the server's own words, role="alert"; the page then stops, so a refusal is never drawn as an
// empty table, a "nothing found", a "stopped" or a placeholder an editor would save (MAIL-PARITY.md stage 6, as DaemoxCP
// Mail). With a box, the words go there, in place of what it held (a table's body: one row across its columns); without,
// or with a list to choose from (a select holds no notice: it keeps one empty choice saying it), a notice of the page.
// An answer without "success" (an older one that is only its data, a list included) is not a refusal.
function panelRefused(d, box) {
    if (d && typeof d === 'object' && d.success !== false) return false;
    var text = panelTr('common.error', { message: panelError(d, panelTr('common.unknown')) });
    if (box && box.tagName === 'SELECT') {
        var o = panelEl('option', '', text);
        o.value = '';
        box.replaceChildren(o);
        box = null;
    }
    if (!box) { panelSay('danger', text); return true; }
    var a = panelEl('div', 'alert alert-danger mb-0', text);
    a.setAttribute('role', 'alert');
    if (box.tagName === 'TBODY') {
        var head = box.closest('table') && box.closest('table').tHead, row = document.createElement('tr'), cell = panelEl('td');
        cell.colSpan = head && head.rows[0] ? head.rows[0].cells.length : 1;
        cell.append(a);
        row.append(cell);
        box.replaceChildren(row);
    } else box.replaceChildren(a);
    return true;
}
// The outcome of an operation: the first text if it went well, the second as an error.
function panelSayResult(ok, okText, errorText) { panelSay(ok ? 'success' : 'danger', ok ? okText : errorText); }
// A site's PHP choice as the sites' pages say it (the site's page, the making form): {value, version, ready}.
function panelPhpOptionLabel(o) {
    if (o.value === 'host') return panelTr('vhostMod.phpVersion.host', { v: o.version });
    if (o.value === 'default') return panelTr('vhostMod.phpVersion.default', { v: o.version }) + (o.ready ? '' : ' (' + panelTr('vhostMod.phpVersion.notInstalled') + ')');
    return 'PHP ' + o.version;
}
// A notice for the next page, when this one changes at once.
function panelSayNext(kind, text) {
    try { sessionStorage.setItem('panelNoticeNext', JSON.stringify({ kind: kind, text: String(text) })); } catch (e) { }
}
(function () {
    var next = null;
    try { next = sessionStorage.getItem('panelNoticeNext'); sessionStorage.removeItem('panelNoticeNext'); } catch (e) { }
    if (!next) return;
    try { next = JSON.parse(next); } catch (e) { return; }
    var show = function () { panelSay(next.kind, next.text); };
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', show); else show();
})();

// What had the focus may go away with its line: a ban ended, a file deleted, a list drawn again. The browser then leaves
// the focus on nothing, and whoever listens to the page starts again from its top. It goes to the title of the card, or of
// the window, the thing was in (28/12/2026). What a script chooses itself wins: this runs after it.
var panelFocused = { el: null, above: [] };
function panelAbove(el) {
    var above = [];
    for (var n = el && el.parentElement; n && n !== document.body; n = n.parentElement) above.push(n);
    return above;
}
function panelFocusNear(above) {
    for (var i = 0; i < above.length; i++) {
        var title = above[i].isConnected && Array.prototype.find.call(above[i].querySelectorAll('h1, h2, h3, h4, h5'), function (h) { return h.offsetParent !== null; });
        if (!title) continue;
        if (!title.hasAttribute('tabindex')) title.tabIndex = -1;
        title.focus({ preventScroll: true });
        return;
    }
}
document.addEventListener('focusin', function (e) { panelFocused = { el: e.target, above: panelAbove(e.target) }; });
new MutationObserver(function () {
    if (!panelFocused.el || panelFocused.el.isConnected) return;
    var above = panelFocused.above;
    panelFocused = { el: null, above: [] };
    if (!document.activeElement || document.activeElement === document.body) panelFocusNear(above);
}).observe(document.documentElement, { childList: true, subtree: true });

// Focus goes back to where it was when a window closes (r9). Bootstrap gives it back only to windows opened with
// data-bs-toggle, and a window opened on top of another leaves the one below without its Tab trap (measured in
// DaemoxCP Mail, 2026-11-18). On opening, who had focus is remembered; on closing, the window still open below
// takes back the trap, and focus returns to whoever had it or, if that is gone, to the window itself; with no window
// left, to the title of the card it was in.
document.addEventListener('show.bs.modal', function (e) {
    var a = document.activeElement;
    // Focus still inside a window that is closing (the question, answered, and right after it the confirmation of
    // who you are): the one to give it back to is whoever that window got it from.
    var closing = a && a.closest ? a.closest('.modal') : null;
    var above = null;
    if (closing && closing !== e.target && !closing.classList.contains('show')) { a = closing.panelFocusBefore || null; above = closing.panelFocusAbove; }
    e.target.panelFocusBefore = a && a !== document.body ? a : null;
    e.target.panelFocusAbove = above || panelAbove(e.target.panelFocusBefore);
});
// A window opened on top of another must also be drawn on top of it. Bootstrap gives every window the same z-index,
// so the one further down the page won: the confirmation of who you are, asked while the form of a Kafka connector
// was open, opened behind the form, and the creation stayed at "Connecting..." with nothing to press (measured on
// 26/11/2026). Each window opened over others goes 20 above them, its backdrop just below it, so the window below is
// dimmed and cannot be clicked until this one closes.
document.addEventListener('show.bs.modal', function (e) {
    var below = Array.prototype.filter.call(document.querySelectorAll('.modal.show'), function (m) { return m !== e.target; }).length;
    if (!below) return;
    var z = 1055 + 20 * below;
    e.target.style.zIndex = String(z);
    // Bootstrap adds this window's backdrop right after this event, in the same call.
    setTimeout(function () {
        var backdrops = document.querySelectorAll('.modal-backdrop');
        if (backdrops.length) backdrops[backdrops.length - 1].style.zIndex = String(z - 5);
    }, 0);
});
document.addEventListener('hidden.bs.modal', function (e) { e.target.style.zIndex = ''; });
document.addEventListener('shown.bs.modal', function (e) {
    if (e.target.contains(document.activeElement)) return;
    var inst = window.bootstrap && bootstrap.Modal.getInstance(e.target);
    var trap = inst && inst._focustrap;
    if (trap) { trap.deactivate(); trap.activate(); }
    if (!e.target.contains(document.activeElement)) e.target.focus();
});
document.addEventListener('hidden.bs.modal', function (e) {
    var top = panelTopWindow(e.target);
    if (top && window.bootstrap) {
        var inst = bootstrap.Modal.getInstance(top);
        var trap = inst && inst._focustrap;
        if (trap) { trap.deactivate(); trap.activate(); }
    }
    var back = e.target.panelFocusBefore;
    e.target.panelFocusBefore = null;
    var usable = back && document.contains(back) && back.offsetParent !== null && !back.disabled && (!top || top.contains(back));
    if (usable) back.focus();
    if (top && !top.contains(document.activeElement)) top.focus();
    if (!top && back && !document.contains(back)) panelFocusNear(e.target.panelFocusAbove);
});

// ---------- A page's own requests are not the administrator (the session's half hour without activity) ----------
// The server ends a session after half an hour without a request of the administrator's (WebSessions.IDLE_SECONDS). A
// refresh the page does by itself, on a timer, or the following of a job the administrator started but does not do, is
// not the administrator: panelRepeat, panelLater and panelQuietly run it with the X-Panel-Background header, and the
// server does not move the session's last activity for it. Before (18/12/2026) every request counted: the Kafka page,
// left open, re-read itself every 20 seconds and its session never ended for inactivity.
// The task must make its request before its first await: the mark lasts while it runs, not after.
var panelBackground = false;
function panelMarked(task) {
    return function () {
        var was = panelBackground;
        panelBackground = true;
        try { return task.apply(this, arguments); } finally { panelBackground = was; }
    };
}
function panelRepeat(task, ms) { return setInterval(panelMarked(task), ms); }
// The same once, for a page that reschedules itself after each answer: also the following of a job.
function panelLater(task, ms) { return setTimeout(panelMarked(task), ms); }
// A task that asks for more when its answer comes (in a .then) takes the mark with it: called while the mark is on,
// this gives back the next step marked too; otherwise the step as it is.
function panelKeepMark(task) { return panelBackground ? panelMarked(task) : task; }
// One request of a loop that follows a job with an await between its rounds: panelQuietly(() => fetch(...)).
function panelQuietly(task) { return panelMarked(task)(); }
// The time of the page's last request of the administrator's own, for panel-session.js.
var panelLastActivity = Date.now();

// ---------- Confirming who you are before a dangerous operation (403 with X-Panel-Confirmation: needed) ----------
(function () {

// The WebAuthn functions are the shared ones, above.
    var send = window.fetch.bind(window);
    var pending = null;
    var finish = null;
    // A scheduled restart (409 with X-Panel-Restart): the panel changes nothing until it happens. The page shows its
    // own error too, but not every page does: this notice says why, once every ten seconds at most.
    var restartSaidAt = 0;
    function restartRefused(res) {
        var now = Date.now();
        if (now - restartSaidAt < 10000) return;
        restartSaidAt = now;
        res.clone().json().then(function (b) { return b && b.error; }, function () { return ''; }).then(function (text) {
            panelSay('warning', text || panelTr('restart.locked'));
        });
    }
    window.fetch = function (input, init) {
        var url = typeof input === 'string' ? input : (input && input.url) || String(input);
        var own = new URL(url, location.href).origin === location.origin;
        // A page's own request carries the mark, read now: after the first await it is gone (panelMarked).
        if (own && panelBackground) {
            var headers = new Headers((init && init.headers) || (input && input.headers) || {});
            headers.set('X-Panel-Background', '1');
            init = Object.assign({}, init || {}, { headers: headers });
        }
        if (own && !panelBackground) panelLastActivity = Date.now();
        // Only for a URL: a Request already sent cannot be sent again (its body has been read).
        var again = typeof input === 'string' || input instanceof URL;
        return send(input, init).then(function (res) {
            if (own && again && res.status === 403 && res.headers.get('X-Panel-Confirmation') === 'needed') {
                return window.panelConfirmIdentity().then(function (ok) { return ok ? send(input, init) : res; });
            }
            if (own && res.status === 409 && res.headers.get('X-Panel-Restart')) restartRefused(res);
            // The session is over (401 with X-Panel-Session: ended): its half hour without activity, its twelve hours,
            // or the panel restarted (the sessions are kept in memory). The page goes to the sign-in, which says so,
            // instead of filling up with errors. Other 401s (a wrong code) stay with the page. Not while the panel's own
            // update is followed (window.panelUpdatePending, updates.js): its restart ends the session, and the Updates
            // page says so and offers to sign in back to it. Nor while the server's restart is awaited
            // (window.panelRebootPending, panel-reboot.js): the sign-in comes once the server is back, saying it restarted.
            if (own && res.status === 401 && res.headers.get('X-Panel-Session') === 'ended' && !window.panelSessionEnded
                    && !window.panelUpdatePending && !window.panelRebootPending) {
                window.panelSessionEnded = true;
                location.replace('/index?session=ended');
            }
            return res;
        });
    };
    // The session's token in the X-CSRF-Token header, as every change (PAGES-SHAPE.md); never in the body.
    function post(action, body) {
        return panelAnswer(send('/api/stepup', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': panelToken() },
            body: JSON.stringify(Object.assign({ action: action }, body || {}))
        }));
    }
    function say(kind, text) {
        var box = document.getElementById('panelConfirmMsg');
        box.className = 'small mt-2' + (kind ? ' text-' + kind : '');
        box.textContent = text || '';
    }
    function part(name) { return document.querySelector('#panelConfirmModal [data-confirm="' + name + '"]'); }
    function net(e) { say('danger', panelTr('common.networkError', { message: e && e.message ? e.message : String(e) })); }
    function done() {
        var f = finish;
        finish = null;
        bootstrap.Modal.getOrCreateInstance(document.getElementById('panelConfirmModal')).hide();
        if (f) f(true);
    }
    var wired = false;
    function wire() {
        if (wired) return;
        wired = true;
        var modal = document.getElementById('panelConfirmModal');
        var code = document.getElementById('panelConfirmCode');
        var consoleCode = document.getElementById('panelConfirmConsoleCode');
        // One confirmation at a time, as the sign-in page's buttons (busy): until its answer the window's buttons are
        // disabled and a click, or Enter, sends nothing. Before 21/12/2026 a second click on the passkey while the first
        // was on its way sent a second passkey; the server, taking the two in the other order, saw a passkey whose
        // counter went back, which it counts as a failed sign-in, and fail2ban blocked the administrator's own address.
        var working = false;
        function once(job) {
            if (working) return;
            working = true;
            var buttons = ['passkey', 'email', 'verify', 'console-verify'].map(part);
            buttons.forEach(function (b) { b.disabled = true; });
            modal.setAttribute('aria-busy', 'true');
            Promise.resolve().then(job).catch(net).then(function () {
                working = false;
                buttons.forEach(function (b) { b.disabled = false; });
                modal.removeAttribute('aria-busy');
            });
        }
        part('passkey').addEventListener('click', function () {
            once(function () {
                say('', '');
                return post('passkey_options').then(function (o) {
                    if (!o.success) { say('danger', o.error || panelTr('login.passkey.failed')); return; }
                    return navigator.credentials.get(webauthnGetOptions(o.options)).then(function (cred) {
                        return post('passkey_verify', { request: o.request, credential: webauthnCredentialJson(cred) }).then(function (r) {
                            if (r.success) done(); else say('danger', r.error || panelTr('login.passkey.failed'));
                        });
                    }, function (err) {
                        say('danger', err && err.name === 'NotAllowedError' ? panelTr('login.cancelled')
                            : panelTr('login.passkey.error', { message: err && err.message ? err.message : String(err) }));
                    });
                });
            });
        });
        part('email').addEventListener('click', function () {
            once(function () {
                say('', '');
                return post('code_request').then(function (r) {
                    if (!r.success) { say('danger', r.error || panelTr('common.unknownError')); return; }
                    part('code').hidden = false;
                    say('success', r.message || '');
                    code.focus();
                });
            });
        });
        var verify = function () {
            if (working) return;
            var value = code.value;
            if (!/^[0-9]{6}$/.test(value)) { say('danger', panelTr('login.code.enterValid')); code.focus(); return; }
            once(function () {
                return post('code_verify', { code: value }).then(function (r) {
                    if (r.success) done(); else { say('danger', r.error || panelTr('common.unknownError')); code.focus(); }
                });
            });
        };
        part('verify').addEventListener('click', verify);
        code.addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); verify(); } });
        part('console').addEventListener('click', function () {
            say('', '');
            part('console-code').hidden = false;
            part('console').setAttribute('aria-expanded', 'true');
            consoleCode.focus();
        });
        var verifyConsole = function () {
            if (working) return;
            var value = consoleCode.value.replace(/[ -]/g, '');
            if (!/^[0-9]{12}$/.test(value)) { say('danger', panelTr('login.console.enterValid')); consoleCode.focus(); return; }
            once(function () {
                return post('console_verify', { code: value }).then(function (r) {
                    if (r.success) done(); else { say('danger', r.error || panelTr('common.unknownError')); consoleCode.focus(); }
                });
            });
        };
        part('console-verify').addEventListener('click', verifyConsole);
        consoleCode.addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.preventDefault(); verifyConsole(); } });
        modal.addEventListener('hidden.bs.modal', function () {
            var f = finish;
            finish = null;
            if (f) f(false);
        });
    }
    // Opens the window with the ways this account has, and answers true when the confirmation succeeded.
    function ask() {
        var modal = document.getElementById('panelConfirmModal');
        if (!modal || !window.bootstrap) return Promise.resolve(false);
        wire();
        return panelAnswer(send('/api/account')).then(function (state) {
            // The account not read (refused, no answer): the reason in the window, never "this account has no way".
            var refused = state.success === false;
            var passkey = !refused && !!state.passkeysAvailable && (state.passkeys || []).length > 0 && !!window.PublicKeyCredential;
            var email = !refused && !!state.email;
            part('choose').hidden = !(passkey && email);
            part('passkey-only').hidden = !(passkey && !email);
            part('email-only').hidden = !(!passkey && email);
            part('none').hidden = refused || passkey || email;
            part('passkey').hidden = !passkey;
            part('email').hidden = !email;
            part('code').hidden = true;
            part('console-code').hidden = true;
            part('console').setAttribute('aria-expanded', 'false');
            document.getElementById('panelConfirmCode').value = '';
            document.getElementById('panelConfirmConsoleCode').value = '';
            // The command with the name of whoever is confirming: the code is valid only for them.
            document.getElementById('panelConfirmConsoleCommand').textContent =
                'java -jar daemoxcp-web.jar --access-code' + (state.username ? ' ' + state.username : '');
            say('', '');
            if (refused) say('danger', panelTr('common.error', { message: panelError(state, panelTr('common.unknown')) }));
            return new Promise(function (resolve) {
                finish = resolve;
                bootstrap.Modal.getOrCreateInstance(modal).show();
            });
        });
    }
    window.panelConfirmIdentity = function () {
        // Several requests that ask for it at the same time wait for the same window, then are all sent again.
        if (!pending) pending = ask().finally(function () { pending = null; });
        return pending;
    };
})();

// ---------- The theme: light, dark, or the system's; the choice is also saved in the account ----------
// Theme management
function getPreferredTheme() {
    const saved = localStorage.getItem('theme');
    if (saved && saved !== 'auto') return saved;
    return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

function applyTheme(theme) {
    const effectiveTheme = theme === 'auto'
        ? (window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light')
        : theme;
    document.documentElement.setAttribute('data-theme', effectiveTheme);
    const icon = document.getElementById('themeIcon');
    if (icon) {
        const stored = localStorage.getItem('theme') || 'auto';
        if (stored === 'auto') icon.className = 'fas fa-circle-half-stroke';
        else if (stored === 'dark') icon.className = 'fas fa-moon';
        else icon.className = 'fas fa-sun';
    }
}

function toggleTheme() {
    const current = localStorage.getItem('theme') || 'auto';
    let next;
    if (current === 'auto') next = 'light';
    else if (current === 'light') next = 'dark';
    else next = 'auto';
    localStorage.setItem('theme', next);
    applyTheme(next);
    // Saved in the account too, for the administrator's other browsers; a refusal is said, with the server's reason.
    const notSaved = function (why) { panelSay('danger', panelTr('layout.themeNotSaved') + '\n' + why); };
    panelPost('/api/theme', { theme: next }).then(function (r) {
        return r.json().catch(function () { return {}; }).then(function (d) {
            if (!r.ok || !d.success) notSaved(panelError(d, 'HTTP ' + r.status));
        });
    }).catch(function (e) { notSaved(panelTr('common.networkError', { message: e.message })); });
}

// A browser that never chose (nothing saved in it) takes the theme saved in the account, once: only one of the three,
// and never over a choice made on this page while the answer was on its way. Only on a session's pages (their top bar
// has the logout button): the sign-in page has no account to ask, and the question would only be a 401.
document.addEventListener('DOMContentLoaded', function () {
    if (localStorage.getItem('theme') || !document.getElementById('logoutButton')) return;
    fetch('/api/theme').then(function (r) { return r.json(); }).then(function (d) {
        if (['auto', 'light', 'dark'].indexOf(d.theme) < 0 || localStorage.getItem('theme')) return;
        localStorage.setItem('theme', d.theme);
        applyTheme(d.theme);
    }).catch(function () { });
});

// Listen for system theme changes
window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
    const stored = localStorage.getItem('theme') || 'auto';
    if (stored === 'auto') applyTheme('auto');
});

// Apply theme on load (the button's icon is in the page: once it is there)
document.addEventListener('DOMContentLoaded', function () { applyTheme(getPreferredTheme()); });
panelActions({ toggleTheme: function () { toggleTheme(); } });

// ---------- Logout ----------
document.addEventListener('DOMContentLoaded', function () {
    var button = document.getElementById('logoutButton');
    if (!button) return;
    button.addEventListener('click', function (e) {
        e.preventDefault();
        // A session already over (401) is out as well: the sign-in page; any other refusal said, the page kept.
        panelAnswer(panelPost('/logout', {})).then(function (d) {
            if (d.success || d.status === 401) window.location.href = '/index';
            else panelSay('danger', panelError(d, panelTr('common.errorShort')));
        });
    });
});

// ---------- The language: the menu behind the globe ----------
document.addEventListener('DOMContentLoaded', function () {
    var change = function (lang) {
        if (lang === document.documentElement.lang) return;
        // The session's token, or before login the sign-in page's, in the X-CSRF-Token header (panelPost)
        panelAnswer(panelPost('/api/language', { language: lang })).then(function (d) {
            // Refused: the server's words when it gave them, the language's own otherwise.
            if (d.success) location.reload();
            else panelSay('danger', panelTr('common.error', { message: panelError(d, panelTr('layout.languageError')) }));
        });
    };
    document.querySelectorAll('[data-set-lang]').forEach(function (button) {
        button.addEventListener('click', function () { change(button.getAttribute('data-set-lang')); });
    });
});

// ---------- The menu: the page you are on always in view ----------
document.addEventListener('DOMContentLoaded', function () {
    // The entry of the page you are on always in view, even at the bottom of a long menu.
    (function () {
        var active = document.querySelector('.sidebar-link.active');
        var sidebar = document.getElementById('sidebar');
        // Only where the bar is fixed and visible: on the phone it is closed, and scrolling is not needed.
        if (active && sidebar && window.matchMedia('(min-width: 992px)').matches
                && active.offsetTop + active.offsetHeight > sidebar.clientHeight) {
            sidebar.scrollTop = active.offsetTop - sidebar.clientHeight / 2;
        }
    })();
});

// ---------- Widths given as data: data-width="42" is a width of 42% ----------
// A progress bar's width comes from the data, and under the strict policy the HTML a page builds may not carry
// style="width:42%": it says data-width, and this sets the width on the element (as a script may) as soon as the element
// is in the page, before it is drawn. A value that is not a number sets nothing, as "width:undefined%" did.
(function () {
    function apply(root) {
        if (!root || (root.nodeType !== 1 && root.nodeType !== 9)) return;
        var list = Array.prototype.slice.call(root.querySelectorAll('[data-width]'));
        if (root.nodeType === 1 && root.hasAttribute('data-width')) list.push(root);
        list.forEach(function (e) {
            var w = parseFloat(e.getAttribute('data-width'));
            if (isFinite(w)) e.style.width = Math.max(0, Math.min(100, w)) + '%';
        });
    }
    document.addEventListener('DOMContentLoaded', function () {
        apply(document);
        new MutationObserver(function (changes) {
            changes.forEach(function (c) {
                if (c.type === 'attributes') apply(c.target);
                else c.addedNodes.forEach(apply);
            });
        }).observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['data-width'] });
    });
})();

// ---------- Card tables (class table-cards): below 992px each row is a card, each cell named by its column ----------
document.addEventListener('DOMContentLoaded', function () {
    // Card tables (class `table-cards`): below 992px each row is a card and each
    // cell shows the name of its column, in data-label. The name comes from the table's
    // header, also for the rows that the page's scripts add later.
    (function () {
        function caption(tableEl) {
            const headRow = tableEl.tHead && tableEl.tHead.rows[tableEl.tHead.rows.length - 1];
            if (!headRow) return;
            const nameList = [];
            for (const th of headRow.cells) for (let i = 0; i < th.colSpan; i++) nameList.push(th.textContent.trim());
            for (const bodyPart of tableEl.tBodies) for (const tr of bodyPart.rows) {
                let col = 0;
                for (const td of tr.cells) {
                    if (td.colSpan === 1 && nameList[col] && !td.hasAttribute('data-label')) td.setAttribute('data-label', nameList[col]);
                    col += td.colSpan;
                }
            }
        }
        document.querySelectorAll('table.table-cards').forEach(caption);
        new MutationObserver(changes => {
            for (const c of changes) {
                const tableEl = c.target.closest && c.target.closest('table.table-cards');
                if (tableEl) { caption(tableEl); continue; }
                for (const n of c.addedNodes) {
                    if (n.nodeType !== 1) continue;
                    if (n.matches('table.table-cards')) caption(n);
                    else n.querySelectorAll('table.table-cards').forEach(caption);
                }
            }
        }).observe(document.body, { childList: true, subtree: true });
    })();
});
