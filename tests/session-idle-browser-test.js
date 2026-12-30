// The session's half hour without activity (r14) and its warning (r9), signed in on the panel of a FreeBSD test machine,
// with the browser's clock in the test's hands (Playwright's clock: the page's timers run when the test says so). As in
// DaemoxCP Mail (#289, #378), MAIL-PARITY.md stage 6:
//  A. Every page of the menu, ten minutes left alone: every request the page makes by itself carries X-Panel-Background,
//     so the server does not count it as activity. The Kafka page re-reads itself every 20 and 45 seconds.
//  B. The warning: nothing at 26 minutes; at 28 a dialog, the focus on "Stay signed in", the half hour and the time left
//     written; Enter stays (one request to /api/session), the focus goes back; after it the time starts again; Esc stays
//     too.
//  C. Two tabs: one used every five minutes, the other left alone for 31 minutes: the one left alone neither warns nor
//     signs out (BroadcastChannel).
//  D. Nobody answers: the page signs out by itself, the sign-in page says why, and the session is really gone.
//  E. A session the server ended: the page's next request goes to the sign-in page, which says the session ended.
//
// ONLY on a test machine: it signs in with a test passkey (a credential for Chrome's virtual authenticator, as
// CDP WebAuthn.addCredential takes it) and signs out.
//   BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" PASSKEY=<credential .json> \
//     CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/session-idle-browser-test.js
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');

const BASE = process.env.BASE;
const EN = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'src', 'main', 'resources', 'lang', 'en.json'), 'utf8'));
const PAGES = ['/home', '/virtualhosts', '/add_vhost', '/cloudflare', '/files', '/website_backups', '/ftp', '/list_mysql_user_db',
    '/add_mysql_user_db', '/change-mysql-password', '/primary_keys', '/sql_import', '/sql_export', '/truncate_db',
    '/php_config', '/mysql_config', '/mysql_ssl', '/kafka', '/updates', '/server', '/security', '/cron', '/admins', '/settings', '/account'];
const MINUTE = 60 * 1000;
let failed = 0;
function check(what, ok) { console.log((ok ? '  OK     ' : '  FAILED ') + what); if (!ok) failed++; }
const pause = ms => new Promise(r => setTimeout(r, ms));
// The page's own data requests: the panel's origin, not its files.
function own(url) {
    const u = new URL(url);
    return u.origin === new URL(BASE).origin && !/^\/(vendor|fa|cm|assets|i18n)\//.test(u.pathname)
        && !/\.(js|css|svg|woff2?|png|ico)$/.test(u.pathname);
}
const pathOf = r => new URL(r.url).pathname;
// Time goes by in steps, for every tab of the context, so that what the timers start (requests, messages between
// tabs) has time to happen.
async function minutes(page, n) {
    for (let i = 0; i < n; i++) { await page.context().clock.runFor(MINUTE); await pause(150); }
}
async function shown(page) {
    return page.evaluate(() => { const m = document.getElementById('panelSessionModal'); return !!m && m.classList.contains('show'); });
}
async function signIn(context) {
    const page = await context.newPage();
    const cdp = await context.newCDPSession(page);
    await cdp.send('WebAuthn.enable');
    const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: { protocol: 'ctap2',
        transport: 'internal', hasResidentKey: true, hasUserVerification: true, isUserVerified: true } });
    const credential = JSON.parse(fs.readFileSync(process.env.PASSKEY, 'utf8'));
    await cdp.send('WebAuthn.addCredential', { authenticatorId, credential: Object.assign(credential, { signCount: Math.floor(Date.now() / 1000) }) });
    await page.goto(BASE + '/index');
    await Promise.all([page.waitForURL(u => !['/', '/index'].includes(new URL(u).pathname), { timeout: 30000 }), page.click('#btnPasskey')]);
    return page;
}

(async () => {
    const map = (process.env.MAP || '').split(' ');
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM,
        args: map.length === 2 ? ['--host-resolver-rules=MAP ' + map[0] + ' ' + map[1]] : [] });
    try {
        const context = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB' });
        const requests = [];
        context.on('request', r => {
            if (own(r.url())) requests.push({ url: r.url(), method: r.method(), background: r.headers()['x-panel-background'] === '1', page: r.frame().page() });
        });
        const page = await signIn(context);
        await context.clock.install();
        const errors = [];
        page.on('pageerror', e => errors.push(String(e)));

        console.log('\n== A. A page left alone: its own requests are not activity ==');
        const refreshing = [];
        for (const p of PAGES) {
            await page.goto(BASE + p);
            // The whole opening of the page first. Updates reads its cards one after the other, and a read that fell
            // inside the ten minutes would be counted as one the page made by itself.
            const quiet = await page.waitForLoadState('networkidle', { timeout: 120000 }).then(() => true, () => false);
            if (!quiet) console.log('  note   ' + p + ': still asking after two minutes, its opening may be counted');
            await pause(500);
            const from = requests.length;
            await minutes(page, 10);
            await pause(1500);
            const later = requests.slice(from).filter(r => r.page === page);
            const marked = later.filter(r => r.background).length;
            const unmarked = later.filter(r => !r.background).map(r => r.method + ' ' + pathOf(r) + new URL(r.url).search);
            if (marked) refreshing.push(p);
            check(p + ': ' + later.length + ' requests in ten minutes alone, ' + marked + ' marked as the page\'s own'
                + (unmarked.length ? ', not marked: ' + [...new Set(unmarked)].join(', ') : ''), unmarked.length === 0);
        }
        // Fewer seen means the test saw nothing: the Kafka page re-reads its status, connectors and topics.
        check('the Kafka page re-read itself, every request marked (' + refreshing.join(', ') + ')', refreshing.includes('/kafka'));

        console.log('\n== B. The warning ==');
        await page.goto(BASE + '/virtualhosts');
        await page.waitForLoadState('networkidle').catch(() => {});
        await page.focus('#logoutButton');
        await minutes(page, 26);
        check('26 minutes: no warning yet', !(await shown(page)));
        await minutes(page, 2);
        await page.context().clock.runFor(1000); await pause(600);
        const dialog = await page.evaluate(() => {
            const m = document.getElementById('panelSessionModal');
            const title = document.getElementById(m.getAttribute('aria-labelledby'));
            return { shown: m.classList.contains('show'), role: m.getAttribute('role'), modal: m.getAttribute('aria-modal'),
                title: title ? title.textContent.trim() : '', text: document.getElementById('panelSessionText').textContent,
                described: m.getAttribute('aria-describedby'), focus: document.activeElement && document.activeElement.id };
        });
        check('28 minutes: the warning is there, a modal dialog named by its title ("' + dialog.title + '")',
            dialog.shown && dialog.role === 'dialog' && dialog.modal === 'true' && dialog.title === EN['session.idleTitle']);
        check('it says the half hour and the time left ("' + dialog.text + '")',
            dialog.described === 'panelSessionText' && /\b30\b/.test(dialog.text) && /\b[01]:[0-5]\d\b/.test(dialog.text));
        check('the focus is on "Stay signed in" (' + dialog.focus + ')', dialog.focus === 'panelSessionStay');
        let stays = requests.filter(r => pathOf(r) === '/api/session').length;
        const answer = page.waitForResponse(r => new URL(r.url()).pathname === '/api/session', { timeout: 10000 }).catch(() => null);
        await page.keyboard.press('Enter');
        await page.context().clock.runFor(1000); await pause(600);
        const response = await answer;
        check('Enter: the dialog closes and one request goes to /api/session, not marked, answered 200',
            !(await shown(page)) && requests.filter(r => pathOf(r) === '/api/session' && !r.background).length === stays + 1
            && response && response.status() === 200);
        check('the focus is back where it was (' + await page.evaluate(() => document.activeElement && document.activeElement.id) + ')',
            await page.evaluate(() => document.activeElement && document.activeElement.id === 'logoutButton'));
        await minutes(page, 26);
        check('after staying the half hour starts again: no warning 26 minutes later', !(await shown(page)));
        await minutes(page, 2);
        await page.context().clock.runFor(1000); await pause(600);
        check('28 minutes after staying: the warning again', await shown(page));
        stays = requests.filter(r => pathOf(r) === '/api/session').length;
        await page.keyboard.press('Escape');
        await page.context().clock.runFor(1000); await pause(800);
        check('Esc closes it and stays too: one more request to /api/session',
            !(await shown(page)) && requests.filter(r => pathOf(r) === '/api/session').length === stays + 1);

        console.log('\n== C. Two tabs: the one used keeps the other ==');
        const other = await context.newPage();
        await other.goto(BASE + '/account');
        await other.waitForLoadState('networkidle').catch(() => {});
        await page.goto(BASE + '/virtualhosts');
        await page.waitForLoadState('networkidle').catch(() => {});
        let warned = false;
        for (let m = 1; m <= 31; m++) {
            await minutes(page, 1);
            if (m % 5 === 0) { await other.evaluate(() => fetch('/api/theme')); await page.context().clock.runFor(2000); await pause(300); }
            warned = warned || await shown(page);
        }
        check('31 minutes alone while the other tab is used: no warning, still signed in (' + new URL(page.url()).pathname + ')',
            !warned && new URL(page.url()).pathname === '/virtualhosts');
        await other.close();

        console.log('\n== D. Nobody answers ==');
        const logouts = requests.filter(r => pathOf(r) === '/logout').length;
        // From one last request of this tab's, so that the minutes count from a known moment.
        await page.evaluate(() => fetch('/api/theme'));
        await page.context().clock.runFor(2000); await pause(300);
        await minutes(page, 28);
        check('28 minutes without anything: the warning', await shown(page));
        await minutes(page, 2);
        await page.waitForURL(u => u.pathname === '/index', { timeout: 15000 }).catch(() => {});
        await page.waitForLoadState('networkidle').catch(() => {});
        const info = await page.evaluate(() => document.getElementById('successAlert').textContent);
        check('30 minutes: the page signed out by itself (' + (requests.filter(r => pathOf(r) === '/logout').length - logouts)
            + ' logout) and is on the sign-in page, its address back to /index (' + page.url() + ')', new URL(page.url()).pathname === '/index'
            && new URL(page.url()).search === '' && requests.filter(r => pathOf(r) === '/logout').length > logouts);
        check('the sign-in page says why ("' + info + '")', info === EN['login.sessionIdle']);
        const after = await context.newPage();
        await after.goto(BASE + '/home');
        check('the session is really gone: /home goes to the sign-in page (' + new URL(after.url()).pathname + ')',
            new URL(after.url()).pathname === '/index');
        await after.close();
        check('no page errors (' + errors.join(' | ') + ')', errors.length === 0);

        console.log('\n== E. A session the server ended ==');
        const second = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB' });
        const one = await signIn(second);
        await one.goto(BASE + '/virtualhosts');
        await one.waitForLoadState('networkidle').catch(() => {});
        const two = await second.newPage();
        await two.goto(BASE + '/account');
        await two.evaluate(() => panelPost('/logout', {}));
        await one.evaluate(() => fetch('/api/theme'));
        await one.waitForURL(u => u.pathname === '/index', { timeout: 15000 }).catch(() => {});
        await one.waitForLoadState('networkidle').catch(() => {});
        const said = await one.evaluate(() => { const a = document.getElementById('successAlert'); return a ? a.textContent : ''; });
        check('signed out in another tab: the next request takes the page to the sign-in page (' + one.url() + '), which says the session ended',
            new URL(one.url()).pathname === '/index' && said === EN['login.sessionEnded']);
        await second.close();
    } catch (e) { console.log('  FAILED ' + e.stack); failed++; }
    finally {
        await browser.close();
        console.log(failed === 0 ? '\nALL OK' : '\n' + failed + ' FAILED');
        process.exit(failed === 0 ? 0 : 1);
    }
})();
