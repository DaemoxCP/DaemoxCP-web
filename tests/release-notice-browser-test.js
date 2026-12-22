// The new-version notice (ReleaseCheck) and the update with one click (PanelUpdate) on the Updates page, end to end on
// the FreeBSD test machine, ported from DaemoxCP Mail (ONE-CLICK-UPDATE.md stage 2). Here only the browser runs; the
// panel is the test machine's own, through an ssh tunnel. The texts it expects are read by key from en.json.
//
//   1. Updates: the "DaemoxCP Web version" card says the running version, and the daily check is on by default.
//   2. "Check now" asks GitHub for real; the card says the outcome in words, the button busy meanwhile. A second "Check
//      now" within a minute does not ask again.
//   3. The daily check switched off and on. Off asks for the recent confirmation, like every system change: cancelled,
//      the switch goes back; confirmed with a console code, it goes off. The page and a reload agree, and each change
//      is in the audit log.
//   4. A newer release (the page's API answer replaced in the browser): the card says it, with the link to the release
//      page; a link that is not a GitHub release page is not shown.
//   5. The Install button, first on the real routes (the state read without a confirmation; a start without the word,
//      with a version that is not one (refused by the web part, RootGate), with one that is not the newest release:
//      refused, and that one audited),
//      then with the server's answers given by the test, so nothing is installed: no button without a newer release;
//      with one, the button, the confirmation (Esc sends nothing), the refusal said in words; the steps of an update
//      running, each said in words too (the release's files and their signature one line); the panel down while it
//      restarts, and back without the session (the sign-in link, the page staying); every outcome (done, rolled back by
//      itself and by hand, failed, a download that failed, way back failed, interrupted, interrupted while
//      downloading) with its command; the program's message shown as text, never as markup; the reasons the button
//      cannot be pressed; the contrast of each outcome in both themes. The real update, which restarts the panel, is
//      tried on the VM on its own.
//   6. At 375 px the card fits the screen; no script errors.
//   7. Signed in again from the update's note: back to Updates, and only to the pages sign-in.js names.
//
// ONLY on the test machine: it signs in with console codes and switches the daily check off and on again. Usage:
//   HOST=<the panel's name> ADMIN=<an administrator's name> REMOTE=root@<test machine> REMOTE_KEY=<ssh key> \
//     [CHROMIUM=<chrome binary>] [PANEL_DIR=/home/panel] NODE_PATH=$(npm root -g) node tests/release-notice-browser-test.js
const { chromium } = require('playwright');
const { spawn, execFileSync } = require('child_process');
const net = require('net');
const fs = require('fs');
const path = require('path');

if (!process.env.REMOTE || !process.env.REMOTE_KEY || !process.env.HOST) {
    console.log('HOST, REMOTE and REMOTE_KEY are needed: the panel\'s name, the test machine and its SSH key');
    process.exit(2);
}
const REMOTE = process.env.REMOTE, HOST = process.env.HOST, ADMIN = process.env.ADMIN || '';
const PANEL_DIR = process.env.PANEL_DIR || '/home/panel';
if (ADMIN && !/^[A-Za-z][A-Za-z0-9_-]{2,31}$/.test(ADMIN)) { console.log('ADMIN is not an administrator\'s name'); process.exit(64); }
const SSH = ['-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10', '-i', process.env.REMOTE_KEY.replace(/^~/, process.env.HOME)];
const PORT = 25000 + Math.floor(Math.random() * 1000);
const BASE = 'https://' + HOST + ':' + PORT;
const DB = PANEL_DIR + '/database/daemoxcp-web.db';
const EN = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'src', 'main', 'resources', 'lang', 'en.json'), 'utf8'));
let failures = 0;
function check(what, ok) { console.log((ok ? '  OK     ' : '  FAILED ') + what); if (!ok) failures++; }
function remote(cmd) { return execFileSync('ssh', SSH.concat([REMOTE, cmd]), { encoding: 'utf8' }); }
function accessCode() {
    const m = remote('cd ' + PANEL_DIR + ' && /usr/local/openjdk25/bin/java -jar daemoxcp-web.jar --lang en --access-code ' + ADMIN + ' 2>/dev/null')
        .match(/([0-9]{4} [0-9]{4} [0-9]{4})/);
    return m ? m[1] : '';
}
// The audit log is a table of the panel's database (AuthStore.audit): read only, the action a constant of this test.
function auditCount(action) {
    return Number(remote('sqlite3 -readonly ' + DB + ' "select count(*) from audit_log where action = \'' + action + '\'"').trim() || 0);
}
function auditLast(action, n) {
    return remote('sqlite3 -readonly ' + DB + ' "select detail from audit_log where action = \'' + action + '\' order by id desc limit ' + n + '"');
}
function portOpen(port) {
    return new Promise(resolve => { const s = net.connect(port, '127.0.0.1', () => { s.destroy(); resolve(true); }); s.on('error', () => resolve(false)); });
}
// A text of the page by key, with its {values} filled in as t() does.
function tr(key, params) {
    if (!Object.prototype.hasOwnProperty.call(EN, key)) throw new Error('key missing from en.json: ' + key);
    return EN[key].replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) =>
        params && Object.prototype.hasOwnProperty.call(params, name) ? String(params[name]) : all);
}
const esc = s => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
// A key's text as a pattern: the values given filled in, every other {value} any text (a date, a reason).
function like(key, params) {
    return new RegExp(tr(key, params).split(/\{[A-Za-z0-9_]{1,40}\}/).map(esc).join('.*'));
}
const oneLine = s => s.replace(/\s+/g, ' ');

// Newer than the panel that runs: a release the real repository does not have.
const NEWER = { version: '9.1.0', tag: 'v9.1.0', url: 'https://github.com/DaemoxCP/DaemoxCP-web/releases/tag/v9.1.0',
    publishedAt: '2026-12-01T10:00:00Z', preRelease: false };

(async () => {
    const tunnel = spawn('ssh', SSH.concat(['-N', '-o', 'ExitOnForwardFailure=yes', '-L', PORT + ':127.0.0.1:2096', REMOTE]), { stdio: 'ignore' });
    let up = false;
    for (let i = 0; i < 40 && !up; i++) { await new Promise(r => setTimeout(r, 250)); up = await portOpen(PORT); }
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM, args: ['--host-resolver-rules=MAP ' + HOST + ' 127.0.0.1'] });
    const errors = [];
    const signIn = async p => {
        await p.click('#linkConsole');
        await p.fill('#consoleCode', accessCode());
        await Promise.all([p.waitForURL(u => !['/', '/index'].includes(new URL(String(u)).pathname), { timeout: 30000 }), p.click('#btnConsole')]);
    };
    try {
        const context = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB' });
        const page = await context.newPage();
        page.on('pageerror', e => errors.push(e.message));
        await page.goto(BASE + '/index');
        await signIn(page);
        const ready = () => page.waitForFunction(() => !document.getElementById('relAuto').disabled, null, { timeout: 60000 });
        // The recent confirmation, with a console code, whenever the panel asks for it (it lasts five minutes).
        const confirmWithConsole = async () => {
            await page.click('#panelConfirmModal [data-confirm="console"]');
            await page.waitForSelector('#panelConfirmConsoleCode', { state: 'visible' });
            await page.fill('#panelConfirmConsoleCode', accessCode());
            await page.click('#panelConfirmModal [data-confirm="console-verify"]');
            await page.waitForSelector('#panelConfirmModal', { state: 'hidden', timeout: 20000 });
        };
        const confirmWhenAsked = () => page.waitForSelector('#panelConfirmModal.show', { timeout: 5000 }).then(confirmWithConsole, () => {});

        console.log('== 1. The card on Updates ==');
        await page.goto(BASE + '/updates');
        await ready();
        const running = (await page.locator('#relRunning').innerText()).trim();
        check('it says the running version (' + running + ')', new RegExp('^' + esc(tr('rel.running', { version: '@' })).replace('@', '\\d+\\.\\d+\\.\\d+') + '$').test(running));
        check('the daily check is on by default', await page.locator('#relAuto').isChecked());
        const hint = (await page.locator('#relAutoHint').innerText()).trim();
        check('the switch says what leaves the server (' + hint.slice(0, 70) + '...)', hint === tr('rel.autoHint', { repository: 'DaemoxCP/DaemoxCP-web' }));
        check('the switch has its label', await page.locator('label[for="relAuto"]').count() === 1);
        check('the card says how a release is installed: the button, or the same program from the terminal',
            (await page.locator('#panelRelease').innerText()).includes(tr('rel.how')));

        console.log('\n== 2. Check now, for real ==');
        const button = page.locator('#relCheckButton');
        const asked = page.waitForResponse(r => r.url().endsWith('/system_api') && (r.request().postData() || '').includes('"panel_release_check"'), { timeout: 60000 });
        await button.click();
        const busy = await button.isDisabled() && await page.locator('#relCheckIcon.fa-spinner').count() === 1;
        check('the button is busy meanwhile', busy);
        const answer = await (await asked).json();
        await page.waitForFunction(() => !document.getElementById('relCheckButton').disabled, null, { timeout: 60000 });
        const outcome = oneLine((await page.locator('#relOutcome').innerText()).trim());
        console.log('  (the panel got: ' + JSON.stringify({ ok: answer.ok, error: answer.error, newest: answer.newest }) + ')');
        check('GitHub was asked and the answer saved (' + answer.checkedAt + ')', !!answer.checkedAt);
        if (answer.error === 'not_found')
            check('404: the card says the repository is not public yet (' + outcome + ')', outcome.includes(tr('rel.err.not_found', { repository: 'DaemoxCP/DaemoxCP-web' })));
        else
            check('the card says the outcome in words (' + outcome + ')', outcome.length > 20 && !/undefined|\{|null/.test(outcome));
        await button.click();
        await page.waitForFunction(() => !document.getElementById('relCheckButton').disabled, null, { timeout: 30000 });
        const again = (await page.locator('#relOutcome').innerText()).trim();
        check('a second "Check now" within a minute does not ask again (' + again.split('\n').pop() + ')', again.includes(tr('rel.justChecked')));

        console.log('\n== 3. The daily check off and on ==');
        const offBefore = auditCount('RELEASE_CHECK_OFF'), onBefore = auditCount('RELEASE_CHECK_ON');
        // Off is a system change (system.manage): the panel asks for a recent confirmation first, as for every other.
        await page.locator('#relAuto').click();
        await page.waitForSelector('#panelConfirmModal.show', { timeout: 20000 });
        check('switching it off asks for the confirmation', true);
        // Escape once the window has the focus (during its fade-in it does not listen yet).
        await page.waitForFunction(() => document.getElementById('panelConfirmModal').contains(document.activeElement), null, { timeout: 10000 });
        await page.keyboard.press('Escape');
        await page.waitForSelector('#panelConfirmModal', { state: 'hidden', timeout: 10000 });
        await page.waitForFunction(() => !document.getElementById('relAuto').disabled, null, { timeout: 20000 });
        check('cancelled: the switch goes back on, and says why (' + (await page.locator('#relAutoState').innerText()).trim() + ')',
            await page.locator('#relAuto').isChecked() && (await page.locator('#relAutoState').innerText()).trim() !== '');
        check('cancelled: nothing in the audit log', auditCount('RELEASE_CHECK_OFF') === offBefore);
        await page.locator('#relAuto').click();
        await page.waitForSelector('#panelConfirmModal.show', { timeout: 20000 });
        await confirmWithConsole();
        const offText = tr('rel.autoOff');
        await page.waitForFunction(t => !document.getElementById('relAuto').disabled && document.getElementById('relAutoState').textContent === t, offText, { timeout: 20000 });
        check('off: the card says so (' + (await page.locator('#relAutoState').innerText()).trim() + ')', !(await page.locator('#relAuto').isChecked()));
        await page.reload();
        await ready();
        check('after a reload it is still off', !(await page.locator('#relAuto').isChecked()));
        check('the audit log has it (RELEASE_CHECK_OFF)', auditCount('RELEASE_CHECK_OFF') === offBefore + 1);
        // On again within the minutes of that confirmation: no window.
        await page.locator('#relAuto').click();
        const onText = tr('rel.autoOn');
        await page.waitForFunction(t => !document.getElementById('relAuto').disabled && document.getElementById('relAutoState').textContent === t, onText, { timeout: 20000 });
        await page.reload();
        await ready();
        check('on again, after a reload too', await page.locator('#relAuto').isChecked());
        check('the audit log has it (RELEASE_CHECK_ON)', auditCount('RELEASE_CHECK_ON') === onBefore + 1);

        console.log('\n== 4. A newer release ==');
        // The page's own API answer, with a release in it. The real answer is read through the page first (route.fetch
        // would ask from Node, which does not know the test machine's name).
        const realStatus = await page.evaluate(() => sysApi('panel_release'));
        check('the real answer, read first (' + JSON.stringify({ current: realStatus.current, error: realStatus.error }) + ')', realStatus.success === true);
        const fake = (release) => async route => {
            const body = route.request().postData() || '';
            if (!body.includes('"panel_release"')) return route.continue();
            const answer = Object.assign({}, realStatus, { newest: release, ok: true, checkedAt: '2026-12-06T08:00:00Z' });
            delete answer.error;
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(answer) });
        };
        await page.route('**/system_api', fake(NEWER));
        await page.reload();
        await page.waitForSelector('#relOutcome .alert', { timeout: 60000 });
        const said = oneLine((await page.locator('#relOutcome .alert').innerText()).trim());
        check('the card says it (' + said + ')', like('rel.available', { version: NEWER.version }).test(said));
        const link = page.locator('#relOutcome .alert a');
        check('with the link to the release page (' + await link.getAttribute('href') + ')', await link.getAttribute('href') === NEWER.url);
        await page.unroute('**/system_api');
        await page.route('**/system_api', fake(Object.assign({}, NEWER, { url: 'https://attacker.example/releases/tag/v9.1.0' })));
        await page.reload();
        await page.waitForSelector('#relOutcome .alert', { timeout: 60000 });
        check('a link that is not a GitHub release page is not shown', await page.locator('#relOutcome .alert a').count() === 0);
        await page.unroute('**/system_api');

        console.log('\n== 5. The Install button ==');
        await page.goto(BASE + '/updates');
        await ready();
        const realUpdate = realStatus.update || {};
        check('the real answer: the program installed, nothing to install (' + JSON.stringify({ installed: realUpdate.installed, notNow: realUpdate.notNow }) + ')',
            realUpdate.installed === true && realUpdate.canInstall === false && realUpdate.notNow === 'nothing_newer');
        check('and the card shows no button', await page.locator('#relInstallButton').count() === 0);
        // The real routes, before the answers given below: the state is read without a confirmation; the start wants the
        // word, then a valid version that is the newest release; every start asked for with the word is audited.
        const realState = await page.evaluate(() => sysApi('panel_update_status'));
        check('the real state, read like the release (' + JSON.stringify({ success: realState.success, installed: realState.installed, notNow: realState.notNow }) + ')',
            realState.success === true && realState.installed === true && realState.notNow === 'nothing_newer');
        const startsBefore = auditCount('PANEL_UPDATE');
        // A start is a system change: the confirmation of section 3 may have lapsed, and the panel asks for it again.
        const asking = confirmWhenAsked();
        const noWord = await page.evaluate(() => sysApi('panel_update_start', { release: '9.9.9' }));
        await asking;
        check('a start without the word is refused (' + noWord.error + ')', noWord.success === false && noWord.error === tr('server.common.confirmMissing'));
        const badVersion = await page.evaluate(() => sysApi('panel_update_start', { release: '1.0.3<b>', confirm: 'INSTALL' }));
        // Refused by the web part before root (RootGate: "release" has a strict shape), so it is not in the audit log.
        check('a version that is not one is refused before root (' + badVersion.error + ')', badVersion.success === false && badVersion.error === tr('server.access.badShape'));
        const notOut = await page.evaluate(() => sysApi('panel_update_start', { release: '9.9.9', confirm: 'INSTALL' }));
        check('a version that is not the newest release is refused (' + notOut.error + ')', notOut.success === false && notOut.error === 'not_newest');
        const audited = auditLast('PANEL_UPDATE', 1);
        check('the refusal that reached root is in the audit log (' + audited.trim() + ')',
            auditCount('PANEL_UPDATE') === startsBefore + 1 && /to 9\.9\.9 NOT started: not_newest/.test(audited));

        let started = 0, statusAnswer = null;
        const withUpdate = (update, release) => async route => {
            const body = route.request().postData() || '';
            if (body.includes('"panel_update_start"')) {
                started++;
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: false, error: 'busy', detail: 'SQL import (imp-3)' }) });
            }
            if (body.includes('"panel_update_status"')) {
                if (statusAnswer === 'down') return route.abort('connectionrefused');
                // As the panel answers once it restarted: the session of the earlier run is gone (WebSessions).
                if (statusAnswer === 'signedOut') return route.fulfill({ status: 401, contentType: 'application/json',
                    headers: { 'X-Panel-Session': 'ended' }, body: '{"success":false,"error":"Session expired: sign in again."}' });
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(update) });
            }
            if (!body.includes('"panel_release"')) return route.continue();
            const answer = Object.assign({}, realStatus, { newest: release, ok: true, checkedAt: '2026-12-06T08:00:00Z', update: update });
            delete answer.error;
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(answer) });
        };
        const show = async (update, release) => {
            await page.unroute('**/system_api');
            await page.route('**/system_api', withUpdate(Object.assign({ success: true, installed: true, running: false, canInstall: false }, update), release));
            await page.reload();
            await ready();
            return (await page.locator('#relUpdate').innerText()).trim();
        };
        await page.route('**/system_api', route => route.continue());

        let text = await show({ canInstall: true }, NEWER);
        const label = (await page.locator('#relInstallButton').innerText()).trim();
        check('a newer release and the program there: the button (' + label + ')', label === tr('rel.upd.install', { version: NEWER.version }));
        check('a real button, with what it does said next to it and tied to it',
            await page.locator('#relInstallButton').evaluate(b => b.tagName === 'BUTTON' && b.type === 'button'
                && document.getElementById(b.getAttribute('aria-describedby')) !== null) && oneLine(text).includes(tr('rel.upd.what')));
        await page.click('#relInstallButton');
        await page.waitForSelector('#panelAskModal.show', { timeout: 10000 });
        const ask = oneLine(await page.locator('#panelAskModal').innerText());
        check('it asks first, saying what happens (' + ask.slice(0, 80) + '...)', ask.includes(tr('rel.upd.confirm', { version: NEWER.version })));
        // Esc reaches the dialog once the focus is inside it (Bootstrap moves it there when the dialog is shown).
        await page.waitForFunction(() => document.getElementById('panelAskModal').contains(document.activeElement), null, { timeout: 10000 });
        await page.keyboard.press('Escape');
        await page.waitForSelector('#panelAskModal', { state: 'hidden', timeout: 10000 });
        check('Esc: nothing sent to the server', started === 0);
        await page.click('#relInstallButton');
        await page.waitForSelector('#panelAskModal.show', { timeout: 10000 });
        await page.click('#panelAskGo');
        const busyText = tr('rel.upd.no.busy', { job: 'SQL import (imp-3)' });
        await page.waitForFunction(t => document.getElementById('relUpdate').textContent.includes(t), busyText, { timeout: 10000 });
        check('confirmed: one request, and the refusal said in words, naming the job', started === 1);
        // 19/12/2026: the refusal took the button's place, so "the update can start when it has finished" left nothing
        // to press but a reload of the page.
        check('the button is still there to press once the job has finished, the reason under it as an alert with an'
            + ' icon not read aloud', await page.locator('#relInstallButton').isEnabled().catch(() => false)
            && await page.locator('#relInstallButton + #relInstallRefused[role="alert"]').count() === 1
            && (await page.locator('#relInstallRefused').innerText()).trim() === busyText
            && await page.locator('#relInstallRefused i[aria-hidden="true"]').count() === 1);
        await page.click('#relInstallButton');
        await page.waitForSelector('#panelAskModal.show', { timeout: 10000 });
        await page.click('#panelAskGo');
        await page.waitForFunction(() => document.querySelectorAll('#relInstallRefused').length === 1, null, { timeout: 10000 });
        for (let i = 0; i < 50 && started < 2; i++) await page.waitForTimeout(100);
        check('pressed again: a second request, and still one reason under the button', started === 2
            && await page.locator('#relInstallRefused').count() === 1 && await page.locator('#relInstallButton').count() === 1);

        const inProgress = { running: true, last: { state: 'running', step: 'first_start', command: 'upgrade', version: NEWER.version, from: '1.0.2', updated: '2026-12-16T10:00:00Z', message: 'x' } };
        text = await show(inProgress, NEWER);
        check('an update running: the steps, not the button (' + text.split('\n')[0] + ')',
            text.startsWith(tr('rel.upd.running', { version: NEWER.version, from: '1.0.2' })) && await page.locator('#relInstallButton').count() === 0);
        const steps = await page.$$eval('#relUpdate li', lis => lis.map(li => li.textContent.trim()));
        const step = (key, state) => tr('rel.upd.step.' + key) + ' (' + tr('rel.upd.' + state) + ')';
        check('done, in progress and to do, said in words too (' + steps.length + ' steps)', steps.length === 12
            && steps[0] === step('download', 'stepDone') && steps[1] === step('files', 'stepDone') && steps[7] === step('swap', 'stepDone')
            && steps[8] === step('first_start', 'stepNow') && steps[11] === step('compare_second', 'stepNext'));
        check('the icons are not read aloud', await page.$$eval('#relUpdate li i', is => is.length > 0 && is.every(i => i.getAttribute('aria-hidden') === 'true')));
        check('the card announces changes (aria-live on the update\'s part)', await page.locator('#relUpdate').getAttribute('aria-live') === 'polite');
        text = await show({ running: true, last: Object.assign({}, inProgress.last, { step: 'signature' }) }, NEWER);
        const filesNow = await page.$$eval('#relUpdate li', lis => lis.map(li => li.textContent.trim()));
        check('the signature checked is the files\' line, in progress (never a step going back)',
            filesNow[0] === step('download', 'stepDone') && filesNow[1] === step('files', 'stepNow') && filesNow[2] === step('checks', 'stepNext'));
        statusAnswer = 'down';
        await page.waitForFunction(t => document.getElementById('relUpdate').textContent.includes(t), tr('rel.upd.restarting'), { timeout: 15000 });
        check('the panel down while it restarts: the page says so and waits', true);
        statusAnswer = 'signedOut';
        await page.waitForSelector('#relUpdate a.btn', { timeout: 15000 }).catch(() => {});
        check('back without the session: the page stays and says so, sign in again (' + new URL(page.url()).pathname + ')',
            new URL(page.url()).pathname === '/updates' && (await page.locator('#relUpdate').innerText().catch(() => '')).includes(tr('rel.upd.signIn')));
        check('the sign-in brings back to Updates afterwards', await page.locator('#relUpdate a.btn').getAttribute('href').catch(() => '') === '/index?then=updates');
        await page.evaluate(() => sysApi('panel_update_status')).catch(() => null);
        await page.waitForTimeout(4000);
        check('it stays: the next refused requests (401, the session ended) do not take it away', new URL(page.url()).pathname === '/updates');
        statusAnswer = null;
        await page.evaluate(() => { window.panelUpdatePending = false; });

        const work = '/home/daemoxcp-web-update-2026-12-16-100000', be = 'before-panel-upgrade-2026-12-16-100000';
        const last = (state, extra) => ({ last: Object.assign({ state: state, step: 'compare_first', command: 'upgrade', version: NEWER.version, from: '1.0.2',
            work: work, bootEnvironment: be, updated: '2026-12-16T10:05:00Z', message: 'the state changed from the snapshot: <b>nginx -t: ERROR</b>' }, extra || {}) });
        const v = { version: NEWER.version, from: '1.0.2' };
        const outcomes = [
            ['done', last('done', { step: 'done', message: 'fine' }), like('rel.upd.done', v), 'daemoxcp-web-update rollback', 'alert-success'],
            ['rolled back by itself', last('rolled_back'), like('rel.upd.rolledBack', Object.assign({ step: tr('rel.upd.step.compare_first') }, v)),
                'daemoxcp-web-update rollback --full ' + work, 'alert-warning'],
            ['rolled back by hand', last('rolled_back', { command: 'rollback', step: 'rollback', version: '1.0.2' }), like('rel.upd.rolledBackByHand', { version: '1.0.2' }), '', 'alert-info'],
            ['failed before the swap', last('failed', { step: 'signature', message: 'the signature is not the project\'s' }),
                like('rel.upd.failed', Object.assign({ step: tr('rel.upd.step.files') }, v)), '', 'alert-warning'],
            ['a download that failed', last('failed', { step: 'download', downloadError: 'not_found', downloadFile: 'daemoxcp-web.jar',
                message: 'download failed: not_found daemoxcp-web.jar' }),
                like('rel.upd.downloadFailed', Object.assign({ reason: tr('rel.upd.dl.not_found', { file: 'daemoxcp-web.jar' }) }, v)), '', 'alert-warning'],
            ['way back failed', last('rollback_failed', { step: 'rollback' }), like('rel.upd.rollbackFailed', Object.assign({ step: tr('rel.upd.step.rollback') }, v)),
                'daemoxcp-web-update rollback --full ' + work, 'alert-danger'],
            ['interrupted', last('interrupted', { step: 'first_start' }), like('rel.upd.interrupted', Object.assign({ step: tr('rel.upd.step.first_start') }, v)),
                'daemoxcp-web-update status', 'alert-danger'],
            ['interrupted while downloading', last('interrupted', { step: 'download', message: 'downloading the release' }), like('rel.upd.interruptedDownload', v), '', 'alert-warning'],
        ];
        const contrast = [];
        for (const [what, update, saidRe, command, cls] of outcomes) {
            text = await show(update, null);
            const codes = await page.$$eval('#relUpdate pre code', cs => cs.map(c => c.textContent));
            check(what + ': said (' + text.split('\n')[0].slice(0, 90) + '...)', saidRe.test(oneLine(text)));
            check(what + ': ' + (command ? 'with the command ' + command : 'no command needed') + ', in a ' + cls + ' box',
                (command ? codes.includes(command) : !codes.some(c => c.startsWith('daemoxcp-web-update'))) && await page.locator('#relUpdate .alert.' + cls).count() === 1);
            if (update.last.message.includes('<b>')) {
                // Gone back by hand from the terminal: the card says so, without the program's message.
                const shown = codes.some(c => c.includes('<b>nginx -t: ERROR</b>')), byHand = update.last.command === 'rollback';
                check(what + (byHand ? ': no program message, nor markup' : ': the program\'s message as text, not markup'),
                    (byHand ? !shown : shown) && await page.locator('#relUpdate b').count() === 0);
            }
            if (update.last.downloadError) check(what + ': its reason in words, not the raw message', !codes.some(c => c.includes('download failed')));
            for (const theme of ['light', 'dark']) {
                const r = await page.evaluate(theme => {
                    document.documentElement.setAttribute('data-theme', theme);
                    const rgb = s => (s.match(/[\d.]+/g) || []).map(Number);
                    const lum = c => { const v = c.slice(0, 3).map(x => { x /= 255; return x <= 0.03928 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4); });
                        return 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2]; };
                    const bgOf = el => { let bg = [255, 255, 255, 0];
                        for (let e = el; e; e = e.parentElement) { const c = rgb(getComputedStyle(e).backgroundColor); if (c.length === 3 || (c.length === 4 && c[3] > 0)) { bg = c; if (c.length === 3 || c[3] >= 1) break; } }
                        return bg; };
                    let worst = 99;
                    for (const el of document.querySelectorAll('#relUpdate p, #relUpdate code')) {
                        if (!el.textContent.trim()) continue;
                        let bg = bgOf(el);
                        if (bg.length === 4 && bg[3] < 1) { const under = rgb(getComputedStyle(document.getElementById('panelRelease')).backgroundColor); bg = [0, 1, 2].map(i => bg[i] * bg[3] + under[i] * (1 - bg[3])); }
                        const a = lum(rgb(getComputedStyle(el).color)), b = lum(bg);
                        worst = Math.min(worst, (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05));
                    }
                    return worst;
                }, theme);
                contrast.push(what + ' ' + theme + ' ' + r.toFixed(2));
                if (r < 4.5) check(what + ', ' + theme + ' theme: contrast ' + r.toFixed(2) + ':1', false);
            }
            await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
        }
        check('every outcome readable in both themes, at least 4.5:1 (lowest ' + contrast.map(c => Number(c.split(' ').pop())).reduce((a, b) => Math.min(a, b), 99).toFixed(2) + ':1)',
            contrast.every(c => Number(c.split(' ').pop()) >= 4.5));

        for (const [why, detail, key, params] of [
            ['busy', 'Database deletion (db-17)', 'rel.upd.no.busy', { job: 'Database deletion (db-17)' }],
            ['restart', null, 'rel.upd.no.restart', {}],
            ['jump', null, 'rel.upd.no.jump', {}],
            ['work_part', 'it does not answer', 'rel.upd.no.work_part', { detail: 'it does not answer' }],
            ['handoff', 'a symbolic link', 'rel.upd.no.handoff', { detail: 'a symbolic link' }],
            ['not_installed', null, 'rel.upd.no.not_installed', {}],
            ['no_daemon', null, 'rel.upd.no.no_daemon', {}]]) {
            text = await show(Object.assign({ canInstall: false, notNow: why }, detail ? { notNowDetail: detail } : {}), NEWER);
            check('cannot be pressed now (' + why + '): no button, the reason in words', await page.locator('#relInstallButton').count() === 0
                && oneLine(text).includes(tr(key, params)));
        }
        await page.unroute('**/system_api');

        console.log('\n== 6. A phone, and errors ==');
        await page.setViewportSize({ width: 375, height: 812 });
        await page.goto(BASE + '/updates');
        await ready();
        const fits = await page.evaluate(() => {
            const card = document.getElementById('panelRelease').getBoundingClientRect();
            return card.right <= window.innerWidth + 1 && card.left >= -1;
        });
        check('at 375 px the card fits the screen', fits);
        check('no script errors (' + errors.join(' | ').slice(0, 160) + ')', errors.length === 0);

        console.log('\n== 7. Signed in again from the update\'s note: back to Updates ==');
        const landing = async (then, homeFirst) => {
            const fresh = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB' });
            const p = await fresh.newPage();
            // An administrator with a passkey is sent to /home by the server (AuthHandlers.loggedIn): the answer of the
            // real sign-in, with that redirect, when this machine's administrator has none (changed in the page only).
            if (homeFirst) await p.addInitScript(() => {
                const send = window.fetch;
                window.fetch = async function (input, init) {
                    const res = await send.call(this, input, init);
                    if (!String(input).endsWith('/api/login/console/verify')) return res;
                    const body = await res.clone().json().catch(() => null);
                    if (!body || !body.redirect) return res;
                    body.redirect = '/home';
                    return new Response(JSON.stringify(body), { status: res.status, headers: res.headers });
                };
            });
            await p.goto(BASE + '/index' + (then ? '?then=' + then : ''));
            // A sign-in that goes somewhere else (another site, or nowhere) is a red check with the address, not a stop.
            await signIn(p).catch(() => {});
            const u = new URL(p.url());
            const where = u.origin === new URL(BASE).origin ? u.pathname : u.href;
            await fresh.close();
            return where;
        };
        const plain = await landing('');
        // An administrator without a passkey is sent to make one first (AuthHandlers): that comes before any page.
        const home = plain === '/home';
        console.log('    without "then" the sign-in leads to ' + plain + (home ? '' : ': the passkey first, before any page'));
        for (const [then, where] of [['updates', home ? '/updates' : plain], ['%2F%2Fexample.org', plain], ['updates%3F', plain],
            ['__proto__', plain], ['constructor', plain]]) {
            const got = await landing(then);
            check('then=' + then + ': ' + got + ' (only the pages named in sign-in.js)', got === where);
        }
        if (!home) {
            check('the server says /home, then=updates: /updates', await landing('updates', true) === '/updates');
            check('the server says /home, then=//example.org: /home', await landing('%2F%2Fexample.org', true) === '/home');
        }
    } catch (e) {
        check('the run went to the end (' + e.message.split('\n')[0] + ')', false);
    } finally {
        await browser.close();
        tunnel.kill();
    }
    console.log(failures ? '\n' + failures + ' CHECKS FAILED' : '\nALL OK');
    process.exit(failures ? 1 : 0);
})();
