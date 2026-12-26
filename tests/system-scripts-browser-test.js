// The System scripts of the web panel (Updates and Server pages), in English, in Chromium.
// Every function of the two pages runs against a simulated /system_api: release jump, boot
// environments, trusted proxy, reboot, rc.d autostart, package locks, the "Update the server" card
// (the search, "Update everything"), my.cnf and the periodic report. For each one the
// test checks that the page throws no error, that what it writes (and every confirm/prompt it
// opens) contains no Italian, and that server text arrives escaped.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/system-scripts-browser-test.js $D
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const { answerPanelDialogs } = require('./panel-dialogs');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
const BASE = 'http://panel.test';
let failed = 0;
function check(what, ok, detail) {
    console.log((ok ? '  OK   ' : '  FAILED ') + what + (ok || !detail ? '' : '\n         ' + detail));
    if (!ok) failed++;
}

// Words that only an Italian sentence contains. The simulated server speaks English, so any of
// these in the page comes from the scripts. This is the detector of Italian: the Italian words
// below are what it looks for, and they stay on purpose.
const ITALIAN = /\b(il|della|delle|degli|non|sono|che|una|per|pacchett\w*|riavvi\w*|aggiorn\w*|Leggo|Scrivi|Guardo|Cerco|Nessun\w*|nessun\w*|cosa|niente|questo|quello|ancora|prima|dopo|errore|protett\w*|sblocc\w*|salto|ambiente|Conferma)\b|[àèéìòù]/;
const XSS = '<img src=x onerror="window.injected=1">';

function job(result, status = 'completed', step = 3) {
    return { success: true, job: { status, currentStep: step, totalSteps: 3, elapsedSeconds: 4,
        consoleLog: '[12:00:00] step one\n[12:00:01] step two\n', errorMessage: status === 'error' ? 'it broke ' + XSS : '', result } };
}

const API = {
    os_versions: () => ({ success: true, versions: [{ version: '15.1-RELEASE', endOfSupport: '2027-06-30' }] }),
    os_preflight: () => ({ success: true, currentValue: '15.0-RELEASE', target: '15.1-RELEASE', direction: 'minor', abi: 'FreeBSD:15:amd64',
        checkList: [{ level: 'ok', title: 'Disk space', detail: 'Enough.' }, { level: 'wait', title: 'Ports', detail: 'Check later.', output: 'ports-check-output' },
                    { level: 'block', title: 'ZFS', detail: 'Not on ZFS.' }],
        services: [{ name: 'nginx', active: true }, { name: 'kafka', active: false }], blocked: false }),
    jump_status: () => ({ success: true, version: { kernelInstalled: 'a', kernelRunning: 'b', userland: 'c' }, phase: 'needs-rebuild', file: '/var/db/x', restartNeeded: false }),
    jump_libraries: () => ({ measured: true, folder: '/var/db/freebsd-update', linesOld: 10, librariesOld: 4, linesNew: 9, librariesNew: 3, removedCount: 1,
        packages: 120, requests: 300, conflictCount: 1, removed: ['/lib/libfoo.so.1'], safe: false,
        hasConflicts: [{ library: 'libfoo.so.1', packages: ['bar'] }], command: 'pkg install -f bar', limit: 'Limits.' }),
    jump_continue: () => ({ success: true, jobId: 'j-jump' }),
    os_instructions: () => ({ success: true, environment: true, back: 'bectl activate before', steps: [{ n: 1, title: 'Fetch', cmd: 'freebsd-update upgrade -r 15.1-RELEASE', note: 'Downloads.' }], source: 'Handbook' }),
    be_list: () => ({ success: true, whatTheyAre: 'Boot environments.', howBack: 'bectl activate x', whenToDelete: 'After a month.',
        environments: [{ name: 'default', origin: 'install', explanation: 'The system.', inUse: true, why: 'running', space: '2G', created: '2026-01-01', deletable: false },
                   { name: 'before-15.1', origin: 'panel', explanation: 'Copy.', inUse: false, atReboot: false, why: 'spare', space: '10M', created: '2026-10-01', deletable: true }] }),
    be_delete: () => ({ success: true, note: 'Deleted.' }),
    os_verify: () => ({ success: true, allGood: false, inventory: '/var/db/inventory.json',
        checkList: [{ level: 'block', title: 'Service gone', detail: 'kafka is missing.' }, { level: 'ok', title: 'nginx', detail: 'Running.' }, { level: 'wait', title: 'Note', detail: 'Read this.', output: 'verify-note-output' }],
        environments: { success: false, error: 'bectl failed', output: 'bectl-error-output' } }),
    os_prepare: () => ({ success: true, jobId: 'j-prep' }),
    // The "Update the server" card (update-center.js): patches ready, no interruption, the turn free, a restart needed.
    os_patch_status: () => ({ success: true, userland: '15.0-RELEASE-p2', updatableWithFreebsdUpdate: true, readyExist: true,
        readyTarget: '15.0-RELEASE-p3', readyKernel: true, restartNeeded: false }),
    interruption_status: () => ({ success: true, notice: null, stillUnprotected: [] }),
    package_turn: () => ({ success: true, running: false }),
    reboot_state: () => ({ success: true, state: 'needed', installedKernel: '15.0-RELEASE-p3', runningKernel: '15.0-RELEASE-p2', scheduled: false }),
    updates_search: () => ({ success: true, jobId: 'j-search' }),
    update_everything: () => ({ success: true, jobId: 'j-all' }),
    // Cloudflare's addresses (CloudflareRanges) and the panel's port (PfPolicy), as the server writes them.
    proxy_status: () => proxyState(),
    proxy_check: () => Object.assign(proxyState(), { changed: proxyLast.ok !== false && !proxyLast.refused, last: proxyLast,
        pending: proxyLast.refused === 'half_gone_v4' }),
    proxy_accept: () => Object.assign(proxyState(), { v4: ['173.245.48.0/20'], changed: true, taken: true,
        last: { checkedAt: '2026-11-26T09:00:00Z', takenAt: '2026-11-26T09:05:00Z', ok: true,
            v4: { added: [], removed: ['198.51.100.0/24'] }, v6: { added: [], removed: [] } } }),
    panel_port_from: b => (panelPort = Object.assign({}, panelPort, { from: b.from, cloudflareOnly: b.from === 'cloudflare' })),
    reboot_preview: () => Object.assign({ success: true, reason: 'Kernel updated.', alreadyScheduled: '4242', pendingCommand: 'shutdown -r +5',
        rcActive: true, rcTried: false, noshutdown: false, services: [{ name: 'nginx' }], effect: 'Sites go down for a minute.' },
        // A job running (RunningWork): the server names it and refuses the restart.
        rebootBusy ? { busy: rebootBusy, busyNote: en('server.restartLock.busy', { what: rebootBusy }) } : {}),
    reboot_now: () => ({ success: true, note: 'Reboot in 1 minute.', output: 'Shutdown at ...' }),
    reboot_cancel: () => ({ success: true, wasThere: true, note: 'Cancelled.' }),
    rc_status: () => ({ success: true, rcvar: 'panel_enable="YES"', path: '/usr/local/etc/rc.d/panel', exists: true, on: false, enabled: '', name: 'panel',
        tried: false, dir: '/opt/panel', jar: 'panel.jar', log: '/var/log/panel.log', summary: 'Not enabled.', warning: 'Warning ' + XSS }),
    rc_preview: () => ({ success: true, text: '#!/bin/sh', path: '/usr/local/etc/rc.d/panel', dir: '/opt/panel', java: '/usr/local/bin/java', jar: 'panel.jar',
        log: '/var/log/panel.log', exists: false, enabled: '', name: 'panel', warning: '' }),
    rc_install: () => ({ success: true, name: 'panel', rcvar: 'x', loaded: true, enabledNow: 'YES', note: 'Done.' }),
    rc_remove_preview: () => ({ success: true, todoList: true, path: '/usr/local/etc/rc.d/panel', name: 'panel', enabled: 'YES', copy: '/var/backups/panel', effect: 'No autostart.' }),
    rc_remove: () => ({ success: true, note: 'Removed.' }),
    packages_status: () => ({ success: true, installedCount: 4, lockedCount: 1, packages: [
        { name: 'nginx', role: 'Web server', installed: true, locked: true, version: '1.28' },
        { name: 'openjdk21', role: 'Java', installed: true, locked: false, version: '21', inUse: 'kafka dependency', inUseDetected: true },
        { name: 'openjdk17', role: 'Java', installed: true, locked: false, version: '17', inUse: 'no use detected', inUseDetected: false },
        { name: 'mysql80-server', role: 'Old database', installed: true, leftover: true, version: '8.0', dataDirs: '/var/db/mysql80 (1G)' },
        { name: 'redis', role: 'Cache', installed: false }] }),
    packages_overview: () => ({ success: true, summary: { updates: 3, vulnerable: 1, fixable: 1, locked: 1, stackUnlocked: 2, panelRestart: true },
        catalogError: 'pkg version failed ' + XSS, vulnError: 'no vuln.xml',
        packages: [{ name: 'nginx', installed: '1.28.0', available: '1.28.1', update: true, locked: true, stack: true, role: 'Web server', canUpdate: true, whyNot: '',
                     advisory: { level: 'check', text: 'Check the changelog.' },
                     vuln: { verdict: 'fixed-by-upgrade', catalog: '1.28.1', explanation: 'Upgrading fixes it.', issues: [{ description: 'nginx bug', cve: ['CVE-1'], url: 'https://vuxml.FreeBSD.org/x.html' }] } },
                   { name: 'openjdk21', installed: '21.0.1', available: '21.0.2', update: true, locked: false, stack: true, role: 'Java', inUse: 'the panel runs on it',
                     panelRuntime: true, panelRestart: 'Restart the panel.', canUpdate: false, whyNot: 'The panel runs on it.' },
                   { name: 'mysql80-server', installed: '8.0', available: '', update: false, locked: false, stack: true, role: 'Old database', leftover: true, canUpdate: false, whyNot: '' }],
        others: [{ name: 'curl', installed: '8.1', available: '8.2' }] }),
    packages_lock: () => ({ success: true, changed: 1, output: 'Locking nginx' }),
    remove_leftover: () => ({ success: true, output: 'Removed' }),
    // The catalog still downloading (CatalogRefresh, pkg 2.9): the page says what follows comes from the previous one.
    updates_status: () => ({ success: true, catalog: 'running', upToDate: false, kernel: '15.0-p3', running: '15.0-p2', userland: '15.0-p3', rebootPending: true,
        affectedPanelPackages: [{ name: 'nginx', locked: true }, { name: 'php84', locked: false }], dryRun: 'Upgrading php84',
        mycnfIssues: [{ option: 'default_authentication_plugin', state: 'removed in 8.4', replacement: 'authentication_policy' }],
        lockedUpdates: [{ name: 'mysql80-server', current: '8.0.40', available: '8.4.6', majorJump: true, advisory: { level: 'wait', text: 'Use the migration.' } },
                        { name: 'nginx', current: '1.28.0', available: '1.28.1', advisory: { level: 'check', text: 'Check the changelog.' } },
                        { name: 'redis', current: '7.2', available: '7.4', majorJump: false }],
        vulnerable: [{ name: 'curl', fixedByUpgrade: true }, { name: 'mysql80-server', locked: true, updateAvailable: true, panelPackage: true,
                        fix: { verdict: 'fix-outside-branch', explanation: 'Only in latest.' } },
                     { name: 'libxml2', locked: true }, { name: 'zstd', fix: { verdict: 'unknown' } }],
        fixesError: 'VuXML timeout', audit: 'curl is vulnerable' }),
    mycnf_validate: () => ({ success: false, error: 'unknown variable', output: 'mysqld: unknown variable' }),
    mycnf_fix_84: () => ({ success: true, changes: 1, output: 'replaced' }),
    package_preflight: () => ({ success: true, name: 'nginx', current: '1.28.0', available: '1.28.1', signature: 'abcd1234',
        checks: [{ level: 'ok', label: 'Lock', detail: 'Locked.' }, { level: 'check', label: 'Config', detail: 'Check.' }, { level: 'block', label: 'Disk', detail: 'Full.' }],
        plan: { measured: true, command: 'pkg upgrade -n nginx', onBackup: true, unlockedPackages: ['nginx'],
            changes: [{ type: 'upgrade', name: 'nginx', from: '1.28.0', to: '1.28.1', reason: 'newer', stillVulnerable: true, repo: 'FreeBSD' },
                    { type: 'downgrade', name: 'pcre', from: '2', to: '1' }],
            blockers: [{ name: 'php84', reason: 'locked' }] }, blocked: false }),
    // One PHP jail whose catalog did not refresh (CatalogRefresh): its row says what it shows comes from the previous one.
    jails_updates_status: b => b.phpVersion ? jailRow || { success: true, running: true, freebsd: '15.1-RELEASE-p8', hostFreebsd: '15.1-RELEASE-p8',
        sameRelease: true, newerRelease: false, behind: false, catalog: 'failed', packages: [], vulnerable: [], snapshots: [] }
        : { success: true, jails: ['8.4'] },
    site_limits_status: () => limitsState,
    f2b_status: () => f2bState,
    report_status: () => ({ success: true, active: true, next: 'Next report on Monday.', host: 'smtp.example.com', port: '587', security: 'starttls',
        user: 'panel', passwordSet: true, sender: 'panel@example.com', senderName: 'Panel', recipient: 'me@example.com', frequency: 'weekly', hour: '08:00' }),
    report_save: () => ({ success: true }),
    report_password_clear: () => ({ success: true }),
    report_test: () => ({ success: true, dialog: '220 smtp ready' }),
    report_preview: () => ({ success: true, from: 'Web control panel (web1) <panel@example.com>', subject: '[web1] Urgent: Report', text: 'Body', thingsToDo: 2 }),
    report_send: () => ({ success: true, dialog: '250 ok', body: 'Body' }),
};
const JOBS = {
    'j-jump': () => job({ phase: 'awaiting-reboot', note: 'Kernel installed.' }),
    'j-prep': () => job({ backCommand: 'bectl activate before-15.1', folder: '/var/backups/etc' }),
    'j-search': () => job('Lists downloaded: 3 updates, FreeBSD patches ready.'),
    'j-all': () => job('Everything is updated: 1 step.' + XSS),
};

// Cloudflare's list in use, the last check and the panel's port: changed by the checks of the Settings page.
let panelPort = { success: true, port: 2096, from: 'cloudflare', name: 'panel.example.com', viaCloudflare: true, cloudflareOnly: true };
let proxyLast = { checkedAt: '2026-11-26T08:00:00Z', ok: true,
    v4: { added: ['198.51.100.0/24'], removed: [], official: ['173.245.48.0/20', '198.51.100.0/24'] },
    v6: { added: [], removed: ['2a06:98c0::/29'], official: ['2400:cb00::/32'] }, discardedV4: 0, discardedV6: 1 };
let proxyRefusal = null;
function proxyState() {
    return { ...(proxyRefusal ? { behind: proxyRefusal } : {}), success: true, v4: ['173.245.48.0/20', '198.51.100.0/24'], v6: ['2400:cb00::/32'],
        urlV4: 'https://www.cloudflare.com/ips-v4', urlV6: 'https://www.cloudflare.com/ips-v6', builtInOn: '2026-09-02',
        source: 'cloudflare.com', updatedAt: '2026-11-26T08:00:00Z', last: { checkedAt: '2026-11-26T08:00:00Z', ok: true }, panelPort };
}

// The panel's version and the GitHub releases (ReleaseCheck): what the server answers, changed by the checks below.
const RELEASE_URL = 'https://github.com/DaemoxCP/DaemoxCP-web/releases/tag/v0.10.0';
let release = { success: true, current: '0.9.0', enabled: true, repository: 'DaemoxCP/DaemoxCP-web', checkedAt: '2026-11-26T08:00:00Z', ok: true,
    newest: { version: '0.10.0', tag: 'v0.10.0', url: RELEASE_URL, publishedAt: '2026-11-25T10:00:00Z', preRelease: true } };
API.panel_release = () => release;
API.panel_release_check = () => Object.assign({}, release, { justChecked: true });
API.panel_release_auto = b => (release = Object.assign({}, release, { enabled: !!b.enabled }));
// The texts of the card, read by key: the test holds no text of its own for them.
const EN = JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8'));
const en = (key, values) => EN[key].replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) => (values && name in values) ? String(values[name]) : all);

const requests = [], tokens = [];
// Actions the simulated server answers late, in milliseconds (a slow read still running).
const DELAYS = {};
// The scheduled restart (RestartLock): the server answers every change with 409 and X-Panel-Restart.
let rebootBusy = null, restartLocked = false;
// A PHP jail's row other than the usual one, for one check.
let jailRow = null;
// The sites' limits (SiteLimits.status): on, 3 sites with their 6 rules, 4 processors.
// fail2ban's state (Fail2ban.status): guarding, two addresses banned.
let f2bState = { success: true, installed: true, package: 'py311-fail2ban', enabled: true, enabledValue: 'YES', running: true, filter: true,
    filterPath: '/usr/local/etc/fail2ban/filter.d/daemoxcp-web-auth.conf', jail: true, jailPath: '/usr/local/etc/fail2ban/jail.local',
    jailName: 'daemoxcp-web-auth', log: true, logPath: '/var/log/daemoxcp-web-auth.log', pfRunning: true, pfConf: '/etc/pf.conf',
    pfAnchorLoaded: true, protected: true, missing: [], banned: ['203.0.113.9', '198.51.100.4'], jailStatus: 'Banned IP list: 203.0.113.9 198.51.100.4' };
let limitsState = { success: true, accounting: true, tunable: true, loaderFile: '/boot/loader.conf.d/daemoxcp-web.conf', sites: 3, rules: 6,
    maxProcesses: 100, cpuPercent: 200, processors: 4, waitingForRestart: false };
function json(route, body) { return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) }); }
async function serve(route) {
    const req = route.request();
    const url = new URL(req.url());
    const p = url.pathname;
    const PAGES = { '/updates': 'updates.en', '/server': 'server.en', '/settings': 'settings.en' };
    if (PAGES[p]) {
        const html = fs.readFileSync(path.join(pages, PAGES[p] + '.html'), 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(PAGES[p]), body: html });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/') || p.startsWith('/cm/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    const body = req.postData() ? JSON.parse(req.postData()) : null;
    if (p !== '/system_api' || !body) return json(route, { success: true });
    requests.push(body);
    tokens.push(req.headers()['x-csrf-token'] || '');
    if (DELAYS[body.action]) await new Promise(r => setTimeout(r, DELAYS[body.action]));
    if (body.action === 'update_job_status') return json(route, (JOBS[body.jobId] || (() => ({ success: true, job: null })))());
    if (restartLocked) return route.fulfill({ status: 409, contentType: 'application/json', headers: { 'X-Panel-Restart': 'scheduled' },
        body: JSON.stringify({ success: false, restart_scheduled: true, error: en('server.restartLock.refused'), message: en('server.restartLock.refused') }) });
    const f = API[body.action];
    return json(route, f ? f(body) : { success: false, error: 'unknown action ' + body.action });
}

(async () => {
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM || '/opt/pw-browsers/chromium' });
    const ctx = await browser.newContext();
    await ctx.route('**/*', serve);
    const page = await ctx.newPage();
    // The pages served with the strict policy (strict-policy.js): every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    // Every question of the panel's windows (panelConfirm, panelPrompt) and every notice (panelSay): their text must
    // be English; questions are accepted. A browser window (alert, confirm, prompt) would be a defect.
    const dialogs = [], browserWindows = [];
    await answerPanelDialogs(ctx, page, d => {
        if (d.type === 'browser') { browserWindows.push(d.message); return; }
        dialogs.push(d.message);
        return d.type === 'notice' ? undefined : { accept: true };
    });
    // The jobs are followed with a 1.5 s pause per round: a faster clock keeps the test short. The pauses of the page's
    // periodic reads (15 s and more: the package turn of the "Update the server" card) stay, or the page never goes quiet.
    await ctx.addInitScript(() => {
        const st = window.setTimeout;
        window.setTimeout = (f, ms, ...a) => st(f, ms >= 15000 ? ms : Math.min(ms || 0, 20), ...a);
    });

    // The parts hidden until a script shows them (class start-hidden in web.css, since the strict policy refuses
    // style="display:none"): none visible unless its script set its display.
    async function hiddenAtStart(pageName) {
        const [n, visible] = await page.evaluate(() => {
            const all = [...document.querySelectorAll('.start-hidden')];
            return [all.length, all.filter(e => !e.style.display && getComputedStyle(e).display !== 'none').map(e => e.id || e.className)];
        });
        check(pageName + ': the ' + n + ' parts hidden until used are hidden', n > 0 && visible.length === 0, visible.join(', '));
    }

    async function run(pageName, fn, elementId, expect) {
        const before = errors.length, dlg = dialogs.length;
        await page.evaluate(async ([fn]) => { await window.eval(fn); }, [fn]);
        await page.waitForTimeout(150);
        const text = await page.evaluate(id => (document.getElementById(id) || {}).innerText || '', elementId);
        const newDialogs = dialogs.slice(dlg);
        const it = (text.match(ITALIAN) || newDialogs.join('\n').match(ITALIAN) || [null])[0];
        check(pageName + ': ' + fn + ' runs without errors', errors.length === before, errors.slice(before).join(' | '));
        check(pageName + ': ' + fn + ' writes no Italian', !it, 'found "' + it + '" in: ' + (text + ' ' + newDialogs.join(' ')).slice(0, 400));
        if (expect) check(pageName + ': ' + fn + ' shows "' + expect + '"', text.includes(expect), text.slice(0, 300));
        return text;
    }

    await page.goto(BASE + '/updates');
    await page.waitForLoadState('networkidle');
    await hiddenAtStart('Updates');
    const U = 'Updates';

    // The server refuses a session's second slow read while the first runs (SlowReads, security review 01/12/2026,
    // finding F58): the page queues its own. A jail's row still being read, then "Check now" and a quick read.
    DELAYS.jails_updates_status = 1500;
    const order = await page.evaluate(async () => {
        const seen = [];
        await Promise.all([sysApi('jails_updates_status', { phpVersion: '8.4' }).then(() => seen.push('jail')),
            sysApi('panel_release_check').then(() => seen.push('release')), sysApi('versions').then(() => seen.push('versions'))]);
        return seen;
    });
    delete DELAYS.jails_updates_status;
    check(U + ': a slow read asked while another runs waits for it, a quick one does not (' + order.join(', ') + ')',
        order.join() === 'versions,jail,release');

    // The version card reads by itself when the page opens. What it shows, as a list: the running version, the outcome,
    // the link and its text, the switch's state and whether it is on.
    const rel = () => page.evaluate(() => [document.getElementById('relRunning').textContent,
        document.getElementById('relOutcome').innerText, (document.querySelector('#relOutcome a') || {}).href || '',
        (document.querySelector('#relOutcome a') || {}).textContent || '', document.getElementById('relAutoState').textContent,
        document.getElementById('relAuto').checked]);
    let [running, outcome, link, linkText, autoState, autoOn] = await rel();
    check('Updates: the version card says which version runs', running === en('rel.running', { version: '0.9.0' }), running);
    check('Updates: a newer pre-release is told, with the link to its release page',
        outcome.includes(en('rel.availablePre', { version: '0.10.0' }).split('{date}')[0]) && link === RELEASE_URL && linkText === en('rel.link'),
        outcome + ' | ' + link);
    check('Updates: the daily check is on, and says so', autoOn && autoState === en('rel.autoOn'), autoState);
    await page.click('#relCheckButton');
    await page.waitForFunction(() => !document.getElementById('relCheckButton').disabled);
    [running, outcome, link, linkText, autoState, autoOn] = await rel();
    check('Updates: "Check now" a minute after the last one says it is that result', outcome.includes(en('rel.justChecked')), outcome);
    await page.click('#relAuto');
    await page.waitForFunction(() => !document.getElementById('relAuto').disabled);
    [running, outcome, link, linkText, autoState, autoOn] = await rel();
    check('Updates: the switch turns the daily check off on the server', !autoOn && autoState === en('rel.autoOff')
        && requests.filter(x => x.action === 'panel_release_auto').map(x => x.enabled).join() === 'false', autoState);
    release = Object.assign({}, release, { newest: Object.assign({}, release.newest, { url: 'https://attacker.example/releases/tag/v0.10.0' }) });
    await page.evaluate(() => relLoad());
    check('Updates: a link that is not a GitHub release page is not shown', await page.evaluate(() => !document.querySelector('#relOutcome a')));
    release = { success: true, current: '0.9.0', enabled: true, repository: 'DaemoxCP/DaemoxCP-web', checkedAt: '2026-11-26T08:00:00Z', ok: false, error: 'not_found' };
    await page.evaluate(() => relLoad());
    [running, outcome] = await rel();
    check('Updates: a failed check says why (the repository is not public yet)', outcome.includes(en('rel.err.not_found', { repository: 'DaemoxCP/DaemoxCP-web' })), outcome);
    // The rows' panels and lists opened, as the administrator does (a closed list's text is not shown).
    await page.evaluate(() => { ucRelease(); ucOpen('mysql'); document.getElementById('pk-list').open = true; document.getElementById('jail-list').open = true; });
    check(U + ': the release guide opens with the nearest newer release chosen', await page.evaluate(() => document.getElementById('os-target').value) === '15.1-RELEASE');
    const preflight = await run(U, 'osPreflight()', 'os-result', 'Prepare the jump to 15.1-RELEASE');
    check('Updates: a check before the jump shows its command output', preflight.includes('ports-check-output'), preflight.slice(0, 300));
    await run(U, 'jumpStatus()', 'os-result', 'Check the libraries that go away');
    await run(U, 'jumpLibraries()', 'os-result', 'Some package still uses a library');
    await run(U, 'jumpProceed()', 'os-result', 'A reboot is needed');
    await run(U, 'osInstructions()', 'os-result', 'Source: Handbook');
    await run(U, 'beShow()', 'os-result', 'Your ways back');
    // After a deletion, the outcome and then the redrawn table (the old list would be a lie).
    await run(U, "beDelete('before-15.1')", 'os-result', 'Your ways back');
    const verify = await run(U, 'osVerify()', 'os-result', 'Something did not come back as before');
    check('Updates: a check after the jump shows its command output', verify.includes('verify-note-output'), verify.slice(0, 300));
    check('Updates: the boot environments that could not be read show bectl\'s output', verify.includes('bectl-error-output'), verify.slice(0, 300));
    await run(U, "osPrepare('15.1-RELEASE')", 'os-result', 'Preparation complete.');
    // The "Update the server" card: the search, then "Update everything" with the steps it would do (here FreeBSD's
    // patches alone: the catalogue not read, the jail up to date), one confirmation, one job followed to its end.
    await page.evaluate(() => ucLoad(true));
    await page.waitForFunction(() => document.getElementById('ucState').textContent === '');
    const card = await page.evaluate(() => document.getElementById('ucList').innerText);
    check(U + ': the card says FreeBSD\'s patches are ready, the packages not read, the restart needed',
        card.includes(en('uc.osReady', { now: '15.0-RELEASE-p2', target: '15.0-RELEASE-p3' })) && card.includes('pkg version failed')
        && card.includes(en('rb.needed', { installed: '15.0-RELEASE-p3', running: '15.0-RELEASE-p2' })), card.slice(0, 600));
    await run(U, 'ucSearch()', 'ucOutcome', 'Lists downloaded: 3 updates');
    await run(U, 'ucEverything()', 'all-run', 'Everything is updated: 1 step.');
    const all = requests.filter(r => r.action === 'update_everything').pop() || {};
    check(U + ': "Update everything" sends the steps its confirmation listed', JSON.stringify(all.steps) === '[{"kind":"os"}]'
        && Array.isArray(all.approved), JSON.stringify(all));
    await run(U, 'pkOverview()', 'pk-body', '1 locked');
    await run(U, "pkLock('nginx', false)", 'pk-body', EN['pkgs.unlock']);
    // Both report the outcome, then redraw the package table.
    await run(U, 'pkgLockAll(false)', 'pkg-result', '1 package changed');
    await run(U, "pkgRemoveLeftover('mysql80-server')", 'pkg-result', 'Removed: mysql80-server');
    await run(U, 'mycnfValidate()', 'upd-result', 'do NOT restart MySQL');
    await run(U, 'mycnfFix()', 'upd-result', 'my.cnf fixed: 1 options');
    await run(U, 'jailUpdLoad()', 'jailUpdList', EN['sysPage.catalog.failed']);
    // What was not read is said (DaemoxCP Mail's pull request 354): until 18/12/2026 a jail whose pkg failed was "up to
    // date", with nothing vulnerable, no way back and "as the server".
    jailRow = { success: true, running: true, sameRelease: false, newerRelease: false, behind: false, catalog: 'refreshed' };
    const unread = await run(U, 'jailUpdLoad()', 'jailUpdList', EN['jailUpd.packagesNotRead']);
    check('Updates: a jail whose FreeBSD, vulnerabilities and snapshots were not read says each, never up to date or none',
        ['jailUpd.freebsdNotRead', 'jailUpd.vulnerableNotRead', 'jailUpd.snapshotsNotRead'].every(k => unread.includes(EN[k]))
        && ['jailUpd.upToDate', 'jailUpd.asServer', 'jailUpd.noSnapshots', 'jailUpd.nothing'].every(k => !unread.includes(EN[k])), unread.slice(0, 400));
    check('  and offers no update', await page.evaluate(() => !document.querySelector('#jailUpdList [data-action="jailUpdUpdate"]')));
    jailRow = { success: true, running: true, freebsd: '15.1-RELEASE-p6', hostFreebsd: '15.1-RELEASE-p8', sameRelease: true,
        newerRelease: false, behind: true, catalog: 'refreshed', vulnerable: [], snapshots: [] };
    const behind = await run(U, 'jailUpdLoad()', 'jailUpdList', EN['jailUpd.packagesNotRead']);
    check('  behind the server, its packages not read: a step of "Update everything" (it reads them again, and stops if it cannot)',
        behind.includes(EN['uc.jailInAll']) && !behind.includes(EN['jailUpd.upToDate']), behind.slice(0, 300));
    jailRow = null;

    await page.goto(BASE + '/server');
    await page.waitForLoadState('networkidle');
    await hiddenAtStart('Server');
    const S = 'Server';
    // The sites' limits: what was read as it is; what was not (null) "-", never 0 sites, 0 rules or half of one processor.
    const limitsOn = await run(S, 'limitsStatus()', 'limits-result', en('serverPage.limits.on', { sites: 3, rules: 6 }));
    check('Server: the sites\' limits as read', limitsOn.includes(en('serverPage.limits.what', { processes: 100, cpu: 200, processors: 4 })), limitsOn);
    limitsState = Object.assign({}, limitsState, { sites: null, rules: null, cpuPercent: null, processors: null });
    const limitsUnread = await run(S, 'limitsStatus()', 'limits-result', en('serverPage.limits.on', { sites: '-', rules: '-' }));
    check('Server: the sites\' limits not read show "-"', limitsUnread.includes(en('serverPage.limits.what', { processes: 100, cpu: '-', processors: '-' })), limitsUnread);
    // fail2ban's banned addresses: listed; none "nobody"; its client that did not answer "not read", never nobody.
    await run(S, 'f2bStatus()', 'f2b-result', '203.0.113.9');
    f2bState = Object.assign({}, f2bState, { banned: [] });
    await run(S, 'f2bStatus()', 'f2b-result', EN['sysPage.f2bNobody']);
    f2bState = Object.assign({}, f2bState, { banned: null, jailStatus: 'ERROR   Failed to access socket path: /var/run/fail2ban/fail2ban.sock' });
    const f2bUnread = await run(S, 'f2bStatus()', 'f2b-result', EN['sysPage.f2bBannedNotRead']);
    check('Server: fail2ban\'s list not read is never "nobody"', !f2bUnread.includes(EN['sysPage.f2bNobody']), f2bUnread.slice(-200));
    await run(S, 'rebootPreview()', 'reb-result', 'There is already a scheduled reboot (process 4242)');
    const reboot = await run(S, 'rebootNow()', 'reb-result', 'The panel comes back by itself');
    check('Server: the reboot shows the output of shutdown', reboot.includes('Shutdown at'), reboot.slice(0, 300));
    await run(S, 'rebootCancel()', 'reb-result', 'Cancelled.');
    // Until the restart the panel changes nothing: said under the button; a job running hides the button.
    await run(S, 'rebootPreview()', 'reb-result', en('sysPage.rebootLocksPanel'));
    rebootBusy = 'Security patches (os-patch-1)';
    await run(S, 'rebootPreview()', 'reb-result', en('server.restartLock.busy', { what: rebootBusy }));
    check('Server: with a job running there is no button to restart', await page.evaluate(() => !document.querySelector('#reb-result [data-action="rebootNow"]')));
    rebootBusy = null;
    restartLocked = true;
    const said = dialogs.length;
    await run(S, 'rcGo()', 'rc-result', en('server.restartLock.refused'));
    await page.waitForTimeout(400);
    check('Server: a change refused for the restart: the panel\'s notice says why, once',
        dialogs.slice(said).filter(d => d.includes(en('server.restartLock.refused'))).length === 1, dialogs.slice(said).join(' | '));
    restartLocked = false;
    // The page locked by a scheduled restart (the strip's lock): the Server page's own "Cancel the restart" goes through,
    // as the server lets reboot_cancel through; another button of the page does nothing (found on the VM on 21/12/2026).
    await page.evaluate(() => { panelRestartLock(true); document.getElementById('reb-result').textContent = ''; });
    const cancels = requests.filter(r => r.action === 'reboot_cancel').length, rcs = requests.filter(r => r.action === 'rc_status').length;
    await page.click('[data-action="rebootCancel"]');
    await page.waitForFunction(() => document.getElementById('reb-result').innerText.includes('Cancelled.'), null, { timeout: 10000 }).catch(() => {});
    await page.click('[data-action="rcStatus"]', { force: true });
    await page.waitForTimeout(400);
    check('Server, page locked: its "Cancel the restart" goes through, another button does nothing',
        requests.filter(r => r.action === 'reboot_cancel').length === cancels + 1 && requests.filter(r => r.action === 'rc_status').length === rcs,
        requests.slice(-3).map(r => r.action).join(', '));
    await page.evaluate(() => panelRestartLock(false));
    await run(S, 'rcStatus()', 'rc-result', 'Enabled at boot');
    await run(S, 'rcPrev()', 'rc-result', 'Install and enable');
    await run(S, 'rcGo()', 'rc-result', 'Installed.');
    await run(S, 'rcRemovePreview()', 'rc-result', 'Would be removed from rc.conf');
    await run(S, 'rcRemove()', 'rc-result', 'Removed.');

    // The periodic report and the trusted proxy are panel settings: they live in System > Settings.
    check('Server no longer carries the report and the proxy', await page.evaluate(() =>
        !document.getElementById('report-result') && !document.getElementById('proxy-result')));
    await page.goto(BASE + '/settings');
    await page.waitForLoadState('networkidle');
    await hiddenAtStart('Settings');
    const T = 'Settings';
    await run(T, 'proxyStatus()', 'proxy-result', en('sysPage.proxyOutside'));
    // Loopback is no trusted proxy any more (security review 01/12/2026, finding F53): the page lists only Cloudflare's ranges.
    check('Settings: only Cloudflare\'s ranges listed as proxies, no local one', await page.evaluate(() => {
        const t = document.getElementById('proxy-result').innerText;
        return t.includes('173.245.48.0/20') && t.includes('2400:cb00::/32') && !t.includes('127.0.0') && !/::1\b/.test(t);
    }));
    const portState = () => page.evaluate(() => [document.getElementById('panel-port-state').textContent, document.getElementById('panel-port-cloudflare').checked]);
    let [portText, portOn] = await portState();
    check('Settings: the panel\'s port only from Cloudflare, said with its name', portOn
        && portText === en('sysPage.panelPort.cloudflare', { port: 2096, name: 'panel.example.com' }), portText);
    await run(T, 'proxyCheck()', 'proxy-result', en('sysPage.proxyUpdated', { added: 1, removed: 1 }));
    check('Settings: the ranges added and removed are listed', await page.evaluate(() => {
        const t = document.getElementById('proxy-result').innerText;
        return t.includes('198.51.100.0/24') && t.includes('2a06:98c0::/29');
    }));
    const proxySays = () => page.evaluate(() => document.getElementById('proxy-result').innerText);
    check('  and pf goes by them too', (await proxySays()).includes(en('sysPage.proxyInForce')));
    // Until 27/12/2026 a list pf had refused was said in pf's table all the same.
    proxyRefusal = "pf's table NOT replaced (pfctl: Cannot allocate memory.)";
    await run(T, 'proxyCheck()', 'proxy-result', en('sysPage.proxyBehind', { what: proxyRefusal }));
    check('Settings: pf did not take the new list: said, and not that it goes by it', !(await proxySays()).includes(en('sysPage.proxyInForce')));
    await run(T, 'proxyStatus()', 'proxy-result', en('sysPage.proxyBehind', { what: proxyRefusal }));
    proxyRefusal = null;
    proxyLast = { checkedAt: '2026-11-26T09:00:00Z', ok: true, refused: 'too_wide_v4', v4: { added: ['10.0.0.0/8'], removed: [], official: [] },
        v6: { added: [], removed: [], official: [] } };
    await run(T, 'proxyCheck()', 'proxy-result', en('sysPage.proxyRefused.tooWide', { family: 'IPv4' }));
    check('Settings: a broken answer has nothing to take', await page.evaluate(() => !document.querySelector('#proxy-result button')));
    proxyLast = { checkedAt: '2026-11-26T09:00:00Z', ok: true, refused: 'half_gone_v4', v4: { added: [], removed: ['173.245.48.0/20'], official: [] },
        v6: { added: [], removed: [], official: [] } };
    await run(T, 'proxyCheck()', 'proxy-result', en('sysPage.proxyRefused.halfGone', { family: 'IPv4' }));
    check('Settings: more than half gone: what it removes, and the button to take the lists', await page.evaluate(() => {
        const el = document.getElementById('proxy-result');
        return el.innerText.includes('173.245.48.0/20') && !!el.querySelector('button[data-action="proxyAccept"]');
    }));
    await run(T, 'proxyAccept()', 'proxy-result', en('sysPage.proxyTaken', { added: 0, removed: 1 }));
    check('Settings: taken after the question in the panel\'s window, asked once', dialogs.some(d => d.includes(en('sysPage.proxyTakeConfirm')))
        && requests.filter(x => x.action === 'proxy_accept').length === 1);
    proxyLast = { checkedAt: '2026-11-26T10:00:00Z', ok: false, error: 'status', url: 'https://www.cloudflare.com/ips-v4', status: 500,
        errorWords: 'https://www.cloudflare.com/ips-v4 answered 500 instead of 200. ' + XSS };
    await run(T, 'proxyCheck()', 'proxy-result', 'answered 500 instead of 200.');
    panelPort = Object.assign({}, panelPort, { viaCloudflare: false, resolved: false, cloudflareOnly: false });
    await run(T, 'proxyStatus()', 'proxy-result', en('sysPage.proxyOutside'));
    [portText, portOn] = await portState();
    check('Settings: a name that cannot be resolved now is said so', portText === en('sysPage.panelPort.unresolved', { port: 2096, name: 'panel.example.com' }), portText);
    panelPort = Object.assign({}, panelPort, { viaCloudflare: true, resolved: true, cloudflareOnly: true });
    await page.click('#panel-port-cloudflare');
    await page.waitForFunction(() => !document.getElementById('panel-port-cloudflare').disabled);
    [portText, portOn] = await portState();
    check('Settings: the switch lets every address in, on the server', !portOn && portText === en('sysPage.panelPort.everyone', { port: 2096 })
        && requests.filter(x => x.action === 'panel_port_from').map(x => x.from).join() === 'everyone', portText);
    await page.click('#panel-port-cloudflare');
    await page.waitForFunction(() => !document.getElementById('panel-port-cloudflare').disabled);
    [portText, portOn] = await portState();
    check('Settings: and back to Cloudflare only', portOn && portText === en('sysPage.panelPort.cloudflare', { port: 2096, name: 'panel.example.com' }), portText);
    await run(T, 'reportLoad()', 'report-result', 'The SMTP server it leaves from');
    check('Settings: every report field has a label tied to it', await page.evaluate(() =>
        ['report-host', 'report-port', 'report-security', 'report-user', 'report-password', 'report-sender', 'report-name', 'report-to', 'report-freq', 'report-hour', 'report-active']
            .every(id => document.querySelector('label[for="' + id + '"]'))));
    await run(T, 'reportSave()', 'report-result', 'Saved.');
    await run(T, 'reportTest()', 'report-result', 'Connection succeeded.');
    await run(T, 'reportPreview()', 'report-result', '2 things to do at the top of the report.');
    // As in DaemoxCP Mail: the sender and the subject first, as the recipient will read them, then the text, scrolled to its top.
    check('Settings: the preview names the sender and the subject before the text', await page.evaluate(() => {
        const pre = document.getElementById('report-log');
        return pre.textContent.includes('From: Web control panel (web1) <panel@example.com>\nSubject: [web1] Urgent: Report\n\nBody')
            && pre.scrollTop === 0;
    }), await page.evaluate(() => document.getElementById('report-log').textContent));
    await run(T, 'reportSend()', 'report-result', 'Sent.');

    check('the server text with markup stayed text', await page.evaluate(() => !window.injected));
    const sent = a => requests.filter(r => r.action === a).map(r => r.confirm);
    check('the fixed confirmation phrases reach the server unchanged',
        sent('be_delete')[0] === 'DELETE' && sent('os_prepare')[0] === 'PREPARE'
        && sent('reboot_now')[0] === 'REBOOT THE SERVER' && sent('rc_install')[0] === 'INSTALL RC' && sent('rc_remove')[0] === 'REMOVE RC'
        && sent('mycnf_fix_84')[0] === 'FIX' && sent('updates_search')[0] === 'SEARCH' && sent('update_everything')[0] === 'UPDATE'
        && sent('report_send')[0] === 'SEND' && sent('jump_continue')[0] === 'CONTINUE',
        JSON.stringify(requests.filter(r => r.confirm).map(r => r.action + '=' + r.confirm)));
    // The pages' shape (PAGES-SHAPE.md): the session's token in the X-CSRF-Token header of every call, never in the body.
    check('every call to /system_api (' + requests.length + ') carries the token in its header and not in its body',
        requests.length > 50 && tokens.every(t => t === 'csrf-test') && requests.every(r => !('csrf_token' in r)),
        tokens.filter(t => t !== 'csrf-test').length + ' without the header, ' + requests.filter(r => 'csrf_token' in r).length + ' with it in the body');
    check('no page errors overall', errors.length === 0, errors.join(' | '));
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    check('no browser window (alert, confirm, prompt) overall', browserWindows.length === 0, browserWindows.join(' | '));

    await browser.close();
    console.log(failed ? '\n' + failed + ' CHECKS FAILED' : '\nALL GREEN');
    process.exit(failed ? 1 : 0);
})();
