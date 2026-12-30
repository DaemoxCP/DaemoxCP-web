// ---------- Update the server (UPDATES-LIKE-MAIL.md, stage 5; DaemoxCP Mail's update-center.js) ----------
// One card to know what there is to update and to do it: "Check for updates" downloads the lists and installs nothing,
// "Update everything" is ONE button that runs every step in order, checked, and stops at the first one that does not go
// well. Each row says its part's state in words; the rows hold no update buttons of their own (the owner, 20/12/2026:
// the protection in the back end, the administrator updates everything in peace, as in the mail panel). Each row's
// header is drawn again when its data arrive; its panel below stays where it is.
const uc = { os: null, versions: null, pk: null, jails: null, reboot: null, turn: null, interruption: null, plainBlocked: false, done: '' };

function ucButton(cls, icon, label, action, data) {
    const b = panelEl('button', 'btn btn-sm ' + cls);
    b.type = 'button';
    panelIconText(b, icon, label);
    b.setAttribute('data-action', action);
    Object.keys(data || {}).forEach(k => { b.dataset[k] = data[k]; });
    return b;
}

// A row's header: the state in words (never only with colour), an icon, the buttons, what follows under the words.
function ucHead(key, kind, title, text, buttons, extra) {
    const li = document.getElementById('uc-' + key);
    if (!li) return;
    const head = li.querySelector('.uc-head');
    head.className = 'uc-head d-flex flex-wrap align-items-start gap-2';
    head.replaceChildren();
    const icon = panelEl('i', 'fas mt-1 ' + ({ ok: 'fa-circle-check text-success', todo: 'fa-circle-exclamation text-warning',
        info: 'fa-circle-info text-primary', error: 'fa-circle-xmark text-danger' }[kind] || 'fa-circle-info'));
    icon.setAttribute('aria-hidden', 'true');
    const body = panelEl('div', 'flex-grow-1');
    const name = panelEl('div', 'fw-semibold', title);
    // The keys written in full: I18nTest checks that every text used exists in both languages.
    const word = { ok: t('uc.kind.ok'), todo: t('uc.kind.todo'), info: t('uc.kind.info'), error: t('uc.kind.error') }[kind] || '';
    name.append(panelEl('span', 'visually-hidden', ' (' + word + ')'));
    body.append(name, panelEl('div', 'small', text));
    if (extra) body.append(extra);
    head.append(icon, body);
    if (buttons && buttons.length) {
        const box = panelEl('div', 'd-flex flex-wrap gap-2');
        buttons.forEach(b => box.append(b));
        head.append(box);
    }
    li.hidden = false;
}

function ucHide(key) {
    const li = document.getElementById('uc-' + key);
    if (li) li.hidden = true;
}

// Opens a row's panel, under the row; the focus goes to it, in sight without scrolling elsewhere.
function ucOpen(key) {
    const detail = document.getElementById('uc-' + key + '-detail');
    if (!detail) return;
    detail.hidden = false;
    detail.setAttribute('tabindex', '-1');
    detail.focus({ preventScroll: true });
    detail.scrollIntoView({ block: 'nearest', behavior: panelScrollBehavior() });
}
function ucOpened(key) {
    const d = document.getElementById('uc-' + key + '-detail');
    return !!(d && !d.hidden);
}

// FreeBSD's patches and its newer releases; the packages, the jails and the restart arrive from their own reads (the
// events below). "Reread" redoes them all.
async function ucLoad(all) {
    const state = document.getElementById('ucState');
    if (!state) return;
    const read = panelKeepMark(sysApi);
    state.textContent = t('uc.reading');
    if (all) {
        uc.plainBlocked = false;
        // A job may have just changed what the rows say: they do not offer a step already done while they are read again.
        uc.os = uc.pk = uc.jails = null;
        ucRender();
        pkOverview();
        jailUpdLoad();
        if (typeof panelRebootRefresh === 'function') panelRebootRefresh();
    }
    ucInterruption();
    uc.os = await read('os_patch_status');
    uc.versions = await panelKeepMark(osVersions)();
    ucRender();
    state.textContent = '';
}

document.addEventListener('upd:packages', e => { uc.pk = e.detail; ucRender(); });
document.addEventListener('upd:jails', e => { uc.jails = e.detail; ucRender(); });
document.addEventListener('panel:reboot', e => { uc.reboot = e.detail; ucRender(); });

// The protected packages' steps: those of one family (php84 with its extensions, the MySQL server with its client) are
// updated together, so they are ONE step, named by the family's main package. A step is ready only if all its packages
// are.
function ucSteps(rows) {
    const steps = [];
    rows.forEach(p => {
        const key = p.family || p.name;
        let s = steps.find(x => x.key === key);
        if (!s) steps.push(s = { key: key, members: [] });
        s.members.push(p);
    });
    steps.forEach(s => {
        s.members.sort((a, b) => a.name.length - b.name.length || a.name.localeCompare(b.name));
        s.head = s.members[0];
        s.held = s.members.filter(p => !p.canUpdate);
    });
    return steps;
}

// The jails with something to update in their release (their FreeBSD's patches, their packages): a step each.
function ucJailSteps() {
    return (uc.jails || []).filter(x => x.s && x.s.success && x.s.running && x.s.sameRelease
        && (x.s.behind || (Array.isArray(x.s.packages) && x.s.packages.length)));
}

// What "Update everything" would do now, in order: FreeBSD's patches, the packages nobody protects in one plan, each
// protected family, each PHP jail after the server, and last the Java the panel runs on, which stops the panel. The
// server's packages in the order the server gives (pk.order): a protected package the others' new versions depend on
// goes before them.
function ucPlanned() {
    const os = uc.os || {}, pk = uc.pk || {}, rows = pk.packages || [], sum = pk.summary || {};
    const out = [];
    if (ucJavaRunning()) return out;
    if (os.success && os.updatableWithFreebsdUpdate && os.readyExist && (!os.restartNeeded || os.beforeRestart))
        out.push({ kind: 'os', label: os.halfway ? t('uc.allOsHalfway') : t('uc.allOs', { target: os.readyTarget || '?' }) });
    if (pk.success && !pk.catalogError) {
        const plain = (sum.updates || 0) - rows.filter(p => p.update && p.locked).length;
        const steps = [], order = pk.order || [], needs = pk.needs || {};
        const place = s => { const i = order.indexOf(s.key); return i < 0 ? order.length : i; };
        if (plain > 0 && !uc.plainBlocked) steps.push({ kind: 'plain', key: '', label: tn('uc.allPlain', plain) });
        ucSteps(rows.filter(p => p.update && p.locked && !p.leftover && !p.javaFlow)).filter(x => !x.held.length).forEach(x => steps.push({ kind: 'package', key: x.key, step: x,
            label: x.members.length > 1 ? tn('uc.pkFamilyLine', x.members.length - 1, { name: x.head.name, from: x.head.installed, to: x.head.available })
                : x.head.name + ': ' + x.head.installed + ' → ' + x.head.available }));
        steps.sort((a, b) => place(a) - place(b)).forEach(s => out.push(Object.assign(s, { needs: needs[s.key] || [] })));
    }
    ucJailSteps().forEach(x => out.push({ kind: 'jail', phpVersion: x.v, label: t('uc.allJail', { v: x.v }) }));
    const java = pk.success && !pk.catalogError ? rows.find(p => p.javaFlow && p.locked && p.canUpdate) : null;
    if (java) out.push({ kind: 'java', key: java.name, row: java, needs: [], label: t('uc.allJava', { from: java.installed, to: java.available }) });
    return out;
}

// Is the panel's Java being updated now? A program outside the panel does it, with the panel stopped.
function ucJavaRunning() { return !!(uc.turn && uc.turn.java && uc.turn.java.running); }

// The panel answers while everything is being started again: it is back, and only the last checks are missing. Whoever
// signs in at once finds this page open while that lasts.
function ucJavaLastChecks() { return ucJavaRunning() && uc.turn.java.step === 'start'; }

function ucRender() {
    if (!document.getElementById('ucList')) return;
    const os = uc.os || {}, pk = uc.pk || {}, rb = uc.reboot || {};
    const rows = pk.packages || [], sum = pk.summary || {};
    const reading = (key, title) => ucHead(key, 'info', title, t('uc.reading'));
    const canRestart = !!document.getElementById('panelRebootModal');

    // 0. "Update everything", at the top: the list of what it will do, in order, and ONE button. A protected package
    //    that is not locked first: the plan of the others would change it without its checks.
    if (ucJavaRunning()) ucHead('all', 'todo', t('uc.everythingTitle'), ucJavaLastChecks() ? t('uc.everythingJavaChecking') : t('uc.everythingJavaRunning'));
    else if (!uc.os || !uc.pk) reading('all', t('uc.everythingTitle'));
    else {
        const planned = ucPlanned();
        const unlocked = sum.stackUnlocked || 0;
        if (!uc.jails) {
            // The jails' catalogues still being read (each up to 45 s): the list so far, the button once they are known.
            const list = panelEl('ol', 'small mb-0 mt-1 ps-3');
            planned.forEach(p => list.append(panelEl('li', '', p.label)));
            ucHead('all', 'info', t('uc.everythingTitle'), t('uc.everythingWaitJails'), [], planned.length ? list : null);
        } else if (unlocked > 0) {
            ucHead('all', 'todo', t('uc.everythingTitle'), tn('pkgs.stackUnlocked', unlocked) + ' ' + t('uc.everythingProtectFirst'),
                [ucButton('btn-primary', 'fa-lock', t('pkgs.bulk.lockAll'), 'pkgLockAll', { lock: 'true' })]);
        } else if (planned.length) {
            const list = panelEl('ol', 'small mb-0 mt-1 ps-3');
            planned.forEach(p => list.append(panelEl('li', '', p.label)));
            ucHead('all', 'todo', t('uc.everythingTitle'), tn('uc.everythingSummary', planned.length),
                [ucButton('btn-primary', 'fa-arrow-up', tn('uc.everything', planned.length), 'ucEverything')], list);
        } else if (uc.plainBlocked) {
            ucHead('all', 'todo', t('uc.everythingTitle'), t('uc.everythingPlainBlocked'));
        } else {
            // Updates that wait but cannot be done from here (a new major version): not "nothing to update".
            const waiting = rows.filter(p => p.update && p.locked && !p.leftover).length;
            if (waiting && !uc.done) ucHead('all', 'todo', t('uc.everythingTitle'), tn('uc.everythingHeld', waiting));
            else ucHead('all', 'ok', t('uc.everythingTitle'), uc.done || t('uc.everythingNone'));
        }
    }

    // 1. The base system: an update left halfway first (or the restart it waits for), then a missing restart, then the patches ready, then what the check found. A newer release
    //    only when there is one, with its guide inside the row.
    const restart = () => canRestart ? [ucButton('btn-warning', 'fa-rotate-right', t('rb.open'), 'panelRebootOpen')] : [];
    const releaseOpen = ucOpened('os');
    if (!uc.os) reading('os', t('uc.os'));
    else if (!os.success) ucHead('os', 'error', t('uc.os'), os.error || t('common.errorShort'));
    else if (os.beforeRestart) ucHead('os', 'todo', t('uc.os'), t('uc.osHalfway'));
    else if (os.restartNeeded) ucHead('os', 'todo', t('uc.os'), os.halfway ? t('uc.osHalfwayRestart', { kernel: os.installedKernel || '' })
        : t('uc.osRestart', { now: os.userland, kernel: os.installedKernel || '' }), restart());
    else if (!os.updatableWithFreebsdUpdate) ucHead('os', 'info', t('uc.os'), os.updatesNote || '');
    else if (os.readyExist) {
        ucHead('os', 'todo', t('uc.os'), t('uc.osReady', { now: os.userland, target: os.readyTarget || '?' })
            + (os.readyKernel ? ' ' + t('uc.osReadyKernel') : ''));
    } else ucHead('os', 'ok', t('uc.os'), t('uc.osOk', { now: os.userland }));
    const tv = (uc.versions && uc.versions.success && uc.versions.versions) || [];
    if (uc.os && os.success && !os.restartNeeded && tv.length) {
        const v = tv[0];
        const line = panelEl('div', 'd-flex flex-wrap align-items-center gap-2 mt-2 small');
        line.append(panelEl('span', '', v.endOfSupport ? t('uc.osNewRelease', { version: v.version, date: panelDate(v.endOfSupport) })
            : t('uc.osNewReleaseNoDate', { version: v.version })));
        if (!releaseOpen) line.append(ucButton('btn-outline-primary', 'fa-forward', t('uc.osMoveTo', { version: v.version }), 'ucRelease'));
        document.querySelector('#uc-os .uc-head .flex-grow-1').append(line);
    }

    // 2. The packages, in one row: how many and how they are updated, the vulnerabilities; the held ones with their
    //    reason. The list one by one, collapsed below.
    const listed = uc.os && uc.pk && uc.jails && !(sum.stackUnlocked > 0) ? ucPlanned() : [];
    const anyListed = listed.some(p => p.kind === 'plain' || p.kind === 'package' || p.kind === 'java');
    const stack = rows.filter(p => p.update && p.locked && !p.leftover);
    const plain = (sum.updates || 0) - rows.filter(p => p.update && p.locked).length;
    const steps = ucSteps(stack);
    if (!uc.pk) reading('packages', t('uc.packages'));
    else if (!pk.success) ucHead('packages', 'error', t('uc.packages'), pk.error || t('common.errorShort'));
    else if (pk.catalogError) ucHead('packages', 'error', t('uc.packages'), t('pkgs.catalogError', { error: pk.catalogError }));
    else {
        const words = [];
        if (anyListed) words.push(t('uc.pkInAll'));
        else {
            if (plain > 0) words.push(tn('uc.pkPlain', plain));
            if (stack.length) words.push(steps.length === 1 && stack.length > 1 ? t('uc.pkStackFamily', { n: stack.length }) : tn('uc.pkStack', stack.length, { steps: steps.length }));
        }
        if (sum.fixable) words.push(tn('uc.packagesFix', sum.fixable));
        // Not read is not "none": the row must not be green then.
        if (typeof sum.vulnerable !== 'number') words.push(t('uc.pkVulnNotRead'));
        const open = (sum.vulnerable || 0) - (sum.fixable || 0);
        if (open > 0) words.push(tn('uc.pkVulnOpen', open));
        const extra = panelEl('div');
        const held = steps.filter(x => x.held.length);
        if (held.length) {
            words.push(t('uc.stackHeld'));
            const items = panelEl('ul', 'list-unstyled small mb-0 mt-1');
            held.forEach(x => items.append(panelEl('li', '', x.head.name + ': ' + x.head.installed + ' → ' + x.head.available + ' ('
                + x.held.map(p => (x.members.length > 1 ? p.name + ': ' : '') + (p.whyNot || t('pkgs.heldBack'))).join('; ') + ')')));
            extra.append(items);
        }
        if (words.length || sum.stackUnlocked > 0) ucHead('packages', 'todo', t('uc.packages'), words.join(' '), [], extra);
        else ucHead('packages', 'ok', t('uc.packages'), t('uc.pkOk'), [], extra);
    }

    // 3. The PHP versions' jails: each jail's update is a step of "Update everything", after FreeBSD; a jail on an older
    //    release has its release upgrade in the list below, with its way back.
    if (!uc.jails) reading('jails', t('uc.jails'));
    else if (!uc.jails.length) ucHide('jails');
    else {
        const words = [];
        const todo = ucJailSteps();
        uc.jails.forEach(x => {
            const s = x.s || {};
            if (!x.v) words.push(s.error || t('common.errorShort'));
            else if (!s.success) words.push(t('uc.jailsNotRead', { v: x.v, error: s.error || t('common.errorShort') }));
            else if (!s.running) words.push(t('uc.jailsNotRunning', { v: x.v }));
            else if (s.newerRelease) words.push(t('uc.jailsRelease', { v: x.v, from: s.freebsd || '?', to: s.hostFreebsd || '?' }));
            else if (!Array.isArray(s.packages) || typeof s.freebsd !== 'string') words.push(t('uc.jailsNotRead', { v: x.v, error: t('jailUpd.packagesNotRead') }));
        });
        if (todo.length) words.unshift(tn('uc.jailsTodo', todo.length));
        if (words.length) ucHead('jails', 'todo', t('uc.jails'), words.join(' '));
        else ucHead('jails', 'ok', t('uc.jails'), t('uc.jailsOk'));
    }

    // 4. MySQL 8.4, only when the server runs an older MySQL (a procedure of its own, with its checks), when its my.cnf
    //    has options MySQL 8.4 no longer knows (MySQL would not start at its next restart), or while a copy to go back
    //    to 8.0 is kept (until 27/12/2026 the row, and its way back, went away as soon as 8.4 was in).
    const old = rows.find(p => /^mysql[0-9]+-server$/.test(p.name) && Number(p.name.replace(/\D/g, '')) < 84);
    const mycnf = pk.success ? (pk.mycnfIssues || []) : [];
    if (old) {
        ucHead('mysql', 'todo', t('uc.mysql'), t('uc.mysqlTodo', { name: old.name, version: old.installed }),
            ucOpened('mysql') ? [] : [ucButton('btn-primary', 'fa-clipboard-check', t('uc.prepare'), 'ucMysql')]);
    } else if (mycnf.length) {
        ucHead('mysql', 'error', t('uc.mysql'), tn('uc.mycnfIssues', mycnf.length, { list: mycnf.map(m => m.option).join(', ') }),
            [ucButton('btn-danger', 'fa-wrench', t('sysPage.fixMycnf'), 'ucMycnfFix'),
             ucButton('btn-outline-primary', 'fa-vial', t('sysPage.validateConfig'), 'ucMycnfValidate')]);
    } else if (pk.mysql84Copies > 0) {
        ucHead('mysql', 'info', t('uc.mysql'), tn('uc.mysqlCopies', pk.mysql84Copies),
            ucOpened('mysql') ? [] : [ucButton('btn-outline-secondary', 'fa-box-archive', t('updates.mysql84.backups'), 'ucMysqlCopies')]);
    } else ucHide('mysql');

    // 5. The restart: the strip's state, the same as on every page.
    if (!uc.reboot) reading('reboot', t('uc.reboot'));
    else if (!rb.success) ucHead('reboot', 'error', t('uc.reboot'), rb.error || t('common.errorShort'));
    else if (rb.scheduled) ucHead('reboot', 'info', t('uc.reboot'), t('uc.rebootScheduled'));
    else if (rb.state === 'needed' && os.restartNeeded) ucHide('reboot');
    else if (rb.state === 'needed' || rb.state === 'advised') {
        ucHead('reboot', 'todo', t('uc.reboot'), rb.state === 'needed'
            ? t('rb.needed', { installed: rb.installedKernel, running: rb.runningKernel }) : t('rb.advised'), restart());
    } else ucHead('reboot', 'ok', t('uc.reboot'), t('uc.rebootNo'));
    ucWaitForTurn();
}

// A notice after an interrupted package job: what the panel completed when it started again, the packages still
// unprotected. "I have checked" closes it, refused while a package is still unprotected.
async function ucInterruption() {
    const box = document.getElementById('ucNotice');
    if (!box) return;
    const r = await panelKeepMark(sysApi)('interruption_status');
    uc.interruption = r;
    const n = r && r.success ? r.notice : null;
    const still = (r && r.stillUnprotected) || [];
    if (!n && !still.length) { box.hidden = true; box.replaceChildren(); return; }
    const alert = panelEl('div', 'alert alert-warning mb-3');
    alert.setAttribute('role', 'status');
    const title = panelEl('div', 'fw-semibold');
    panelIconText(title, 'fa-triangle-exclamation', t('uc.noticeTitle'));
    alert.append(title);
    if (n && n.text) alert.append(panelEl('p', 'small mb-2', n.text));
    if (still.length) alert.append(panelEl('p', 'small mb-2', t('uc.noticeStill', { list: still.join(', ') })));
    const buttons = panelEl('div', 'd-flex flex-wrap gap-2');
    if (still.length) buttons.append(ucButton('btn-primary', 'fa-lock', t('uc.noticeProtect'), 'pkgLockAll', { lock: 'true' }));
    if (n) buttons.append(ucButton('btn-outline-secondary', 'fa-check', t('uc.noticeDismiss'), 'ucInterruptionDismiss'));
    alert.append(buttons);
    box.replaceChildren(alert);
    box.hidden = false;
}

async function ucInterruptionDismiss() {
    const r = await sysApi('interruption_dismiss');
    if (!panelRefused(r) && r.note) panelSay('success', r.note);
    ucInterruption();
}

// The job in progress, whoever started it, from here, another page or another administrator: what, and what it is
// doing now. Asked on opening and every 15 seconds, every 3 while it runs; meanwhile the buttons wait, and when it ends
// the card reads itself again.
let ucTurnTimer = null;
async function ucTurn() {
    clearTimeout(ucTurnTimer);
    const own = panelKeepMark(step => step());
    let r = null;
    try { r = await sysApi('package_turn'); } catch (e) { r = null; }
    const was = !!(uc.turn && uc.turn.running);
    uc.turn = r && r.success ? r : null;
    const now = !!(uc.turn && uc.turn.running);
    await own(ucRunningShow);
    ucJavaOutcome();
    if (ucJavaRunning()) { ucJavaFollow(); return; }
    ucWaitForTurn();
    if (was && !now) own(() => ucLoad(true));
    ucTurnTimer = panelLater(ucTurn, now ? 3000 : 15000);
}

async function ucRunningShow() {
    const box = document.getElementById('ucRunning');
    if (!box) return;
    const turn = uc.turn;
    if (!turn || !turn.running) { box.hidden = true; return; }
    document.getElementById('ucRunningText').textContent = ucJavaRunning() ? (ucJavaLastChecks() ? t('uc.runningJavaChecking') : t('uc.runningJava')) : t('uc.running', { who: turn.who || '' });
    box.hidden = false;
    const logBox = document.getElementById('ucRunningLogBox');
    // The program that updates Java is not a job of the panel's: where it is, and its log, arrive with the turn.
    if (ucJavaRunning()) {
        const log = document.getElementById('ucRunningLog');
        log.textContent = turn.java.log || '';
        log.scrollTop = log.scrollHeight;
        logBox.hidden = !turn.java.log;
        ucRunningStep(ucJavaStep(turn.java.step));
        return;
    }
    if (!turn.jobId) { logBox.hidden = true; ucRunningNow(''); return; }
    const s = await sysApi('update_job_status', { jobId: turn.jobId });
    if (!(s && s.success && s.job)) return;
    const pre = document.getElementById('ucRunningLog');
    pre.textContent = s.job.consoleLog || '';
    pre.scrollTop = pre.scrollHeight;
    ucRunningNow(s.job.consoleLog || '');
    logBox.hidden = false;
}

// The current step, from the log: the chain's step ("=== Step 2 of 4: ... ===") and inside it its last "[n/m] ...",
// without the time the log puts in front of every line.
function ucRunningNow(text) {
    const el = document.getElementById('ucRunningNow');
    if (!el) return;
    const lines = String(text).split('\n').map(l => l.replace(/^\[\d{2}:\d{2}:\d{2}\]\s*/, '').replace(/^\d{4}-\d{2}-\d{2}T[\d:]+Z\s*/, '').trim());
    let chain = '', step = '', detail = '';
    // pkg counts its packages the same way: inside a script's step its line comes after the step, never in its place.
    const pkg = /^\[\d+\/\d+\] (Fetching|Extracting|Installing|Upgrading|Downgrading|Reinstalling|Deinstalling|Deleting) /;
    lines.forEach(l => {
        const c = l.match(/^=== (.+ \d+ .+ \d+: .+) ===$/);
        if (c && !/^(end|job)\b/.test(c[1])) { chain = c[1]; step = detail = ''; }
        if (pkg.test(l)) detail = l;
        else if (/^\[\d+\/\d+\] /.test(l)) { step = l; detail = ''; }
    });
    ucRunningStep([chain, step, detail].filter(Boolean).join(' — '));
}
function ucRunningStep(now) {
    const el = document.getElementById('ucRunningNow');
    if (!el) return;
    const text = now ? t('uc.runningNow', { step: now }) : '';
    if (el.textContent !== text) el.textContent = text;
    el.hidden = !now;
}

// Where the update of the panel's Java is, in words. The keys written in full, for I18nTest.
function ucJavaStep(step) {
    return { turn: t('uc.javaStep.turn'), checks: t('uc.javaStep.checks'), keep: t('uc.javaStep.keep'), stop: t('uc.javaStep.stop'),
        install: t('uc.javaStep.install'), test: t('uc.javaStep.test'), start: t('uc.javaStep.start'), back: t('uc.javaStep.back'),
        finish: t('uc.javaStep.finish') }[step] || '';
}

// Why it did not go as asked, in words; "detail" are names (services, users, packages) or an amount of space.
function ucJavaWhy(j) {
    const d = { detail: j.detail || '' };
    return { busy: t('uc.javaWhy.busy'), plan: t('uc.javaWhy.plan'), space: t('uc.javaWhy.space', d), other_java: t('uc.javaWhy.otherJava', d),
        port: t('uc.javaWhy.port'), copy: t('uc.javaWhy.copy'), not_stopped: t('uc.javaWhy.notStopped', d), not_started: t('uc.javaWhy.notStarted', d),
        install: t('uc.javaWhy.install'), broken: t('uc.javaWhy.broken'), services: t('uc.javaWhy.services', d), no_java: t('uc.javaWhy.noJava'),
        unprotected: t('uc.javaWhy.unprotected', d), interrupted: t('uc.javaWhy.interrupted'), signal: t('uc.javaWhy.interrupted') }[j.reason] || '';
}

// How the last update of the panel's Java went, at the top of the page: whoever started it was signed out by the panel's
// restart, and reads it here afterwards. Its log below when it did not go as asked.
function ucJavaOutcome() {
    const box = document.getElementById('ucJava');
    if (!box) return;
    const j = uc.turn ? uc.turn.java : null;
    const key = j && !j.running ? j.state + ' ' + j.updatedUtc : '';
    if (box.dataset.shown === key) return;
    box.dataset.shown = key;
    box.replaceChildren();
    box.hidden = !key;
    if (!key) return;
    const v = { from: j.from || '?', to: j.to || '?' };
    const words = { done: t('uc.javaDone', v), unchanged: t('uc.javaUnchanged', v), back: t('uc.javaBack', v), failed: t('uc.javaFailed', v),
        interrupted: t('uc.javaInterrupted', v) }[j.state] || '';
    const alert = panelEl('div', 'alert mb-3 ' + ({ done: 'alert-success', failed: 'alert-danger' }[j.state] || 'alert-warning'));
    alert.setAttribute('role', j.state === 'failed' ? 'alert' : 'status');
    const title = panelEl('div', 'fw-semibold');
    panelIconText(title, j.state === 'done' ? 'fa-circle-check' : 'fa-triangle-exclamation', words);
    alert.append(title);
    const why = ucJavaWhy(j);
    if (why) alert.append(panelEl('div', 'small mt-1', why));
    if (j.log) {
        const details = panelEl('details', 'mt-2');
        details.append(panelEl('summary', 'small', t('uc.showLog')), panelEl('pre', 'bg-dark text-light p-2 mt-2 mb-0 small mh-320 overflow-auto pre-wrap', j.log));
        alert.append(details);
    }
    box.append(alert);
}

// While the panel's Java is updated the panel stops and starts again, and the sessions of before end with it. This page
// asks every 3 seconds, straight with fetch: a panel that is down and one that is back without this session are told
// apart from the answer. Back: to the sign-in page, which brings here again; not even stopped (nothing to do, or
// refused): everything read again.
function ucJavaFollow() {
    if (uc.javaFollowed) return;
    uc.javaFollowed = true;
    clearTimeout(ucTurnTimer);
    // The 401 of this page's other requests must not take it to the sign-in page as an ended session (panel.js).
    window.panelUpdatePending = true;
    ucRender();
    const round = async () => {
        let res = null;
        try {
            res = await fetch('/system_api', { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': panelToken() },
                body: JSON.stringify({ action: 'package_turn' }) });
        } catch (e) { res = null; }
        if (res && (res.status === 401 || res.status === 403)) { location.replace('/index?then=updates'); return; }
        const r = res && res.ok ? await res.json().catch(() => null) : null;
        if (r && r.success) {
            uc.turn = r;
            ucRunningShow();
            if (!ucJavaRunning()) {
                uc.javaFollowed = false;
                window.panelUpdatePending = false;
                ucJavaOutcome();
                ucLoad(true);
                ucTurn();
                return;
            }
        } else ucRunningStep(t('uc.javaRestarting'));
        panelLater(round, 3000);
    };
    panelQuietly(round);
}

// The rows' buttons and "Check for updates" wait for the job in progress, and say so.
function ucWaitForTurn() {
    const busy = !!(uc.turn && uc.turn.running);
    const buttons = [...document.querySelectorAll('#ucList .uc-head button')];
    const search = document.getElementById('ucSearchButton');
    if (search) buttons.push(search);
    buttons.forEach(b => {
        b.disabled = busy;
        if (busy) { b.title = t('uc.runningWait'); b.setAttribute('aria-describedby', 'ucRunningText'); }
        else { b.removeAttribute('title'); b.removeAttribute('aria-describedby'); }
    });
}

// A job followed in its row: the time and the last step while it runs, then its outcome; the log collapsed below.
async function ucFollow(id, runId, logBoxId, logId, running, after) {
    const run = document.getElementById(runId), box = document.getElementById(logBoxId), pre = document.getElementById(logId);
    box.hidden = false;
    let s = null, j = null;
    for (let i = 0; i < 4800; i++) {
        s = await panelQuietly(() => sysApi('update_job_status', { jobId: id }));
        if (!panelNoAnswer(s)) {
            j = s.job;
            if (!j || j.status === 'unknown') break;
            pre.textContent = j.consoleLog || '';
            pre.scrollTop = pre.scrollHeight;
            if (j.status === 'completed' || j.status === 'error') break;
            run.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(running + ' (' + (j.elapsedSeconds || 0) + ' s)');
        }
        await new Promise(r => setTimeout(r, 3000));
    }
    const ok = j && j.status === 'completed';
    if (!j || j.status === 'unknown') {
        run.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(t('common.error', { message: panelError(s || {}, t('common.unknown')) }) + ' ' + t('sysPage.lostJob')) + '</div>';
    } else if (j.status !== 'completed' && j.status !== 'error') {
        run.innerHTML = '<div class="alert alert-warning py-2 mb-0" role="alert">' + escHtml(t('sysPage.anHourPassed')) + '</div>';
    } else {
        run.innerHTML = '<div class="alert alert-' + (ok ? 'success' : 'danger') + ' py-2 mb-0" role="' + (ok ? 'status' : 'alert') + '">'
            + escHtml(ok ? (j.result || t('uc.done', { s: j.elapsedSeconds || 0 })) : t('uc.failed') + ' ' + (j.errorMessage || j.result || '')) + '</div>';
    }
    if (after) after(ok, j);
}

// "Check for updates": the catalogues (the server's and each jail's), the vulnerabilities and FreeBSD's patches
// downloaded, on the package turn; nothing installed. Then everything read again.
async function ucSearch() {
    const state = document.getElementById('ucState');
    const outcome = document.getElementById('ucOutcome');
    outcome.replaceChildren();
    state.textContent = t('uc.searching');
    const r = await sysApi('updates_search', { confirm: 'SEARCH' });
    ucTurn();
    if (panelRefused(r)) { state.textContent = ''; return; }
    state.textContent = '';
    const run = panelEl('div');
    run.id = 'uc-search-run';
    outcome.append(run);
    ucFollow(r.jobId, 'uc-search-run', 'uc-log-box', 'uc-log', t('uc.searching'), () => ucLoad(true));
}

// "Update everything": first each step's checks, the same as the step's own; then ONE confirmation that lists them;
// then ONE job that runs them in order and stops at the first one that does not go well. Cancelling changes nothing.
async function ucEverything() {
    ucOpen('all');
    const box = document.getElementById('all-run');
    const say = (cls, text) => { box.innerHTML = '<div class="alert ' + cls + ' py-2 mb-0">' + escHtml(text) + '</div>'; };
    const busy = text => { box.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(text); };
    const planned = ucPlanned();
    const go = [], out = [], approved = {}, waiting = [];
    const covered = names => names.every(n => Object.prototype.hasOwnProperty.call(approved, n));
    let java = null;
    const add = plan => ((plan && plan.changes) || []).forEach(c => { if (c.name && c.to) approved[c.name] = c.to; });
    // The new packages a step installs (a library the new version wants): the confirmation shows what will be done.
    const installs = plan => {
        const list = ((plan && plan.changes) || []).filter(c => c.type === 'install' && c.name && c.to).map(c => c.name + ' ' + c.to);
        return list.length ? ' — ' + t('uc.allInstalls', { list: list.join(', ') }) : '';
    };
    const stopOf = r => { const c = (r.checks || []).find(x => x.level === 'block'); return c ? c.label + ' — ' + c.detail : panelError(r, t('common.errorShort')); };
    for (let i = 0; i < planned.length; i++) {
        const p = planned[i];
        busy(t('uc.allChecking', { n: i + 1, total: planned.length, name: p.label }));
        if (p.kind === 'os' || p.kind === 'jail') { go.push(p); continue; }
        // Needs the new version of a protected package whose own step cannot run: left out too, with the reason.
        const missing = p.needs.filter(k => !go.some(g => g.key === k));
        if (missing.length) { out.push(p.label + ': ' + t('uc.allNeeds', { list: missing.join(', ') })); continue; }
        if (p.kind === 'plain') {
            const r = await sysApi('updates_status');
            const plan = r.plan || {};
            const changes = plan.changes || [];
            if (!r.success || !plan.measured || !changes.length) { out.push(p.label + ': ' + panelError(r, plan.error || t('uc.planNoChange'))); continue; }
            if (changes.some(c => c.type === 'remove' || c.type === 'downgrade')) { uc.plainBlocked = true; out.push(p.label + ': ' + t('uc.allPlanRemoves')); continue; }
            // A reinstalled package (one it uses has changed) is not an update, nor is a new one the plan installs (said
            // with "also installs"): said apart, so the counts match the list.
            // Nor is a protected one these need, already updated by its own step at this one's turn (plan.first).
            const again = changes.filter(c => c.type === 'reinstall').length, first = plan.first || [];
            const updated = changes.filter(c => c.type !== 'reinstall' && c.type !== 'install' && !first.includes(c.name)).length;
            const label = updated > 0 ? tn('uc.allPlain', updated) + (again ? ' ' + tn('uc.allPlainReinstall', again) : '')
                : tn('uc.allPlain', changes.length);
            go.push({ kind: 'plain', key: '', signature: r.signature, label: label + installs(plan) });
            add(plan);
            continue;
        }
        if (p.kind === 'java') { java = { p: p, r: await sysApi('package_preflight', { package: p.key }) }; continue; }
        const r = await sysApi('package_preflight', { package: p.step.head.name });
        if (!(r.success && r.canProceed && r.signature)) {
            // Held by protected packages that have an update of their own: if an earlier step does it, this one is
            // checked when its turn comes (below).
            const blockers = ((r.plan && r.plan.blockers) || []).map(b => b.name).filter(Boolean);
            if (blockers.length) { waiting.push({ p: p, r: r, blockers: blockers }); continue; }
            out.push(p.label + ': ' + stopOf(r));
            continue;
        }
        const services = (r.services || []).map(x => x.name || x).filter(Boolean);
        go.push({ kind: 'package', key: p.key, package: p.step.head.name, signature: r.signature,
            label: p.label + (services.length ? ' — ' + t('uc.allRestarts', { list: services.join(', ') }) : '') + installs(r.plan) });
        add(r.plan);
    }
    // The steps held only by a package an earlier step updates: after the other packages, before the jails, without a
    // fingerprint. The server checks them at their turn and runs them only if their plan stays within what was shown.
    const deferred = [];
    waiting.forEach(w => {
        if (!covered(w.blockers)) { out.push(w.p.label + ': ' + stopOf(w.r)); return; }
        add(w.r.plan);
        w.p.step.members.forEach(m => { approved[m.name] = m.available; });
        deferred.push({ kind: 'package', package: w.p.step.head.name, signature: '',
            label: w.p.label + ' — ' + t('uc.allDeferred', { after: w.blockers.join(', ') }) + installs(w.r.plan) });
    });
    if (deferred.length) {
        const jails = go.findIndex(g => g.kind === 'jail');
        go.splice(jails < 0 ? go.length : jails, 0, ...deferred);
    }
    // The panel's Java, the last: with packages its plan updates too, or waits for, only if a step before does them.
    if (java) {
        const r = java.r, blockers = ((r.plan && r.plan.blockers) || []).map(b => b.name).filter(Boolean);
        const ready = r.success && r.canProceed && r.signature, others = r.others || [];
        if (!ready && !(blockers.length && covered(blockers))) out.push(java.p.label + ': ' + stopOf(r));
        else if (!covered(others)) out.push(java.p.label + ': ' + t('uc.allNeeds', { list: others.filter(n => !covered([n])).join(', ') }));
        else {
            add(r.plan);
            approved[java.p.key] = java.p.row.available;
            const besides = (r.services || []).filter(Boolean);
            go.push({ kind: 'java', package: java.p.key, signature: ready ? r.signature : '',
                label: java.p.label + (besides.length ? ' — ' + t('uc.allRestarts', { list: besides.join(', ') }) : '') + installs(r.plan) });
        }
    }
    const lastJava = go.some(g => g.kind === 'java');
    box.innerHTML = '';
    ucRender();
    if (!go.length) { say('alert-warning', t('uc.allNone') + ' ' + out.join('; ')); return; }
    const lines = go.map((g, i) => (i + 1) + '. ' + g.label);
    const yes = await panelAsk({ title: tn('uc.everythingAskTitle', go.length),
        text: t('uc.everythingAskText') + '\n' + lines.join('\n') + (lastJava ? '\n' + t(panelHas('kafka') ? 'uc.everythingJavaNote' : 'uc.everythingJavaNoteNoKafka') : '')
            + (out.length ? '\n' + t('uc.allLeftOut') + ' ' + out.join('; ') : ''),
        confirm: tn('uc.everythingGo', go.length) });
    if (!yes) {
        document.getElementById('uc-all-detail').hidden = true;
        ucRender();
        // Asked again now: the checks may have found the panel downloading the lists, and the button would wait for the
        // next question, seconds later.
        ucTurn();
        return;
    }
    const a = await sysApi('update_everything', { confirm: 'UPDATE',
        steps: go.map(g => g.kind === 'jail' ? { kind: 'jail', phpVersion: g.phpVersion }
            : g.kind === 'os' ? { kind: 'os' }
            : g.kind === 'plain' ? { kind: 'plain', signature: g.signature || '' }
            : { kind: g.kind, package: g.package, signature: g.signature || '' }),
        approved: Object.keys(approved).map(n => ({ name: n, to: approved[n] })) });
    ucTurn();
    if (panelRefused(a)) { say('alert-danger', a.error || t('common.errorShort')); return; }
    ucFollow(a.jobId, 'all-run', 'all-log-box', 'all-log', t('uc.everythingRunning'), (ok, j) => {
        uc.done = ok && j ? j.result || '' : '';
        // The panel stops now for its Java: followed from the turn (ucJavaFollow), which reads everything again after it.
        if (ok && lastJava) ucTurn(); else ucLoad(true);
    });
}

// A newer FreeBSD release: its guide (the checks, the instructions, the check after, the way back) opens in the row.
function ucRelease() {
    ucOpen('os');
    ucRender();
}

// MySQL 8.4: its checks open in the row.
function ucMysql() {
    ucOpen('mysql');
    ucRender();
    my84Preflight();
}

// Already on 8.4: the copies to go back to 8.0 open in the row.
function ucMysqlCopies() {
    ucOpen('mysql');
    ucRender();
    my84Backups();
}

// my.cnf's options MySQL 8.4 no longer knows: the check (mysqld reads the file, nothing changes) and the fix (a copy
// first), their outcome in the MySQL row.
async function mycnfValidate() {
    const el = document.getElementById('upd-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.mysqldReading'));
    const r = await sysApi('mycnf_validate');
    el.innerHTML = '<div class="alert alert-' + (r.success ? 'success' : 'danger') + ' py-2 small">'
        + (r.success
            ? '<i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.configValid'))
            : '<i class="fas fa-times me-1" aria-hidden="true"></i>' + escHtml(r.error || t('sysPage.configRejected'))
              + ' ' + escHtml(t('sysPage.dontRestartMysql'))) + '</div>'
        + '<pre class="bg-dark text-light p-2 small mb-2 mh-240 overflow-auto pre-wrap">'
        + escHtml(r.output || '') + '</pre>'
        + '<button class="btn btn-sm btn-outline-primary" data-action="ucLoad"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readStateAgain')) + '</button>';
}

async function mycnfFix() {
    if (!await panelConfirm(t('sysPage.confirmMycnfFix'))) return;
    const el = document.getElementById('upd-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.fixingMycnf'));
    const r = await sysApi('mycnf_fix_84', { confirm: 'FIX' });
    el.innerHTML = '<div class="alert alert-' + (r.success ? 'success' : 'danger') + ' py-2 small">'
        + (r.success
            ? '<i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.mycnfFixed', { n: r.changes || 0 }))
            : '<i class="fas fa-times me-1" aria-hidden="true"></i>' + escHtml(r.error || t('common.errorShort'))) + '</div>'
        + '<pre class="bg-dark text-light p-2 small mb-2 mh-280 overflow-auto pre-wrap">'
        + escHtml(r.output || '') + '</pre>'
        + '<button class="btn btn-sm btn-outline-primary" data-action="ucLoad"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readStateAgain')) + '</button>';
}

function ucMycnf(run) {
    ucOpen('mysql');
    run();
}

panelActions({
    ucLoad: function () { ucLoad(true); },
    ucMycnfFix: function () { ucMycnf(mycnfFix); },
    ucMycnfValidate: function () { ucMycnf(mycnfValidate); },
    ucSearch: function () { ucSearch(); },
    ucEverything: function () { ucEverything(); },
    ucRelease: function () { ucRelease(); },
    ucMysql: function () { ucMysql(); },
    ucMysqlCopies: function () { ucMysqlCopies(); },
    ucInterruptionDismiss: function () { ucInterruptionDismiss(); }
});

document.addEventListener('DOMContentLoaded', () => {
    if (!document.getElementById('ucList')) return;
    ucLoad();
    ucTurn();
});
