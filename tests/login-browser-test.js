// The passwordless login of the web panel, end to end, in Chromium with a virtual authenticator.
// The real Java handlers run (LoginE2EServer): pages, SQLite, sessions, CSRF, WebAuthn checks.
//
//   1. First access: no email, no passkey. The code comes from the server console
//      (java ... --access-code), the page goes to Account to create a passkey.
//   2. Account: a passkey is created with the browser's authenticator, the login email is set
//      with a code sent to it.
//   3. Logout, then login with the passkey alone (no name, no password): straight to /home.
//   4. Deleting a database asks for the passkey too, and works with it.
//   5. Logout, then login with a code by email; a wrong code is refused.
//   6. Administrators and roles: the superadmin creates a viewer, who signs in with an email code
//      and sees a reduced menu, a read-only badge and refusals; promoted to operator, the menu
//      grows at the next page; deleted, the session ends at once.
//
// Usage (from the project root, after mvn package and compiling the tests):
//   D=$(mktemp -d) && mkdir $D/database && cp target/daemoxcp-web.jar $D/
//   NODE_PATH=$(npm root -g) node tests/login-browser-test.js $D
const { chromium } = require('playwright');
const { answerPanelDialogs } = require('./panel-dialogs');
const { spawn, execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const dir = process.argv[2];
const root = path.join(__dirname, '..');
// The texts the pages show, read by key from the panel's own language file (the panel answers in English here).
const EN = JSON.parse(fs.readFileSync(path.join(root, 'src', 'main', 'resources', 'lang', 'en.json'), 'utf8'));
const PORT = 18000 + Math.floor(Math.random() * 1000);
const BASE = 'http://panel.localhost:' + PORT;
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

function mails() {
    const f = path.join(dir, 'mail.log');
    if (!fs.existsSync(f)) return [];
    return fs.readFileSync(f, 'utf8').split('\n.\n').filter(m => m.trim()).map(m => ({
        to: (m.match(/^TO (.*)$/m) || [])[1], subject: (m.match(/^SUBJECT (.*)$/m) || [])[1],
        code: (m.match(/\b(\d{6})\b/) || [])[1] }));
}

function startServer() {
    const server = spawn('java', ['-cp', path.join(root, 'tests') + ':' + path.join(dir, 'daemoxcp-web.jar'),
        'org.daemoxcp.web.system.LoginE2EServer', String(PORT)], { cwd: dir, stdio: ['ignore', 'ignore', 'pipe'] });
    let log = '';
    return new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('server did not start:\n' + log)), 60000);
        server.stderr.on('data', d => {
            log += d;
            if (log.includes('READY')) { clearTimeout(timer); resolve(server); }
        });
        server.on('exit', c => reject(new Error('server exited ' + c + ':\n' + log)));
    });
}

(async () => {
    const server = await startServer();
    const browser = await chromium.launch({ args: ['--host-resolver-rules=MAP panel.localhost 127.0.0.1'] });
    try {
        const context = await browser.newContext({ locale: 'en-US' });
        const page = await context.newPage();
        const errors = [];
        page.on('pageerror', e => errors.push(e.message));
        page.on('response', r => { if (['fetch', 'xhr'].includes(r.request().resourceType()) && /text\/html/.test(r.headers()['content-type'] || ''))
            console.log('  (not served by the test server: ' + new URL(r.url()).pathname + ')'); });
        const cdp = await context.newCDPSession(page);
        await cdp.send('WebAuthn.enable');
        const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: {
            protocol: 'ctap2', transport: 'internal', hasResidentKey: true, hasUserVerification: true,
            isUserVerified: true, automaticPresenceSimulation: true } });

        console.log('== 1. First access: a code from the server console ==');
        await page.goto(BASE + '/');
        check('the login page has no password field', await page.locator('input[type=password]').count() === 0);
        check('it offers a passkey and an email code', await page.locator('#btnPasskey').isVisible() && await page.locator('#email').isVisible());
        let out = '';
        try {
            out = execFileSync('java', ['-cp', path.join(dir, 'daemoxcp-web.jar'), 'org.daemoxcp.web.Main', '--access-code'],
                { cwd: dir, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
        } catch (e) {
            console.log(String(e.stdout || '').split('\n').slice(-15).join('\n') + '\n' + String(e.stderr || '').split('\n').slice(-15).join('\n'));
        }
        const m = out.match(/One-time access code for Admin: (\d{4} \d{4} \d{4})/);
        check('--access-code prints a twelve-digit code for the only admin', !!m);
        await page.click('#linkConsole');
        check('"Code from the server console" shows the console step with the command to run',
            await page.locator('#step-console').isVisible() && (await page.locator('#step-console').innerText()).includes('--access-code'));
        await page.fill('#consoleCode', '0000 0000 0000');
        await page.click('#btnConsole');
        await page.waitForSelector('#errorAlert:not(.d-none)');
        check('a wrong console code: an error, still on the login page', new URL(page.url()).pathname === '/');
        await page.fill('#consoleCode', m ? m[1] : '');
        await Promise.all([page.waitForURL('**/account?setup=passkey'), page.click('#btnConsole')]);
        check('the right code: signed in, sent to Account to create a passkey', new URL(page.url()).pathname === '/account');
        await page.waitForSelector('#setupNotice:not(.d-none)');
        check('Account explains why: no passkey yet', await page.locator('#setupNotice').isVisible());

        console.log('\n== 2. Account: a passkey and the login email ==');
        await page.waitForSelector('#btnAddPasskey:not([disabled])');
        await page.click('#btnAddPasskey');
        await page.waitForSelector('#addPasskeyModal.show');
        await page.fill('#passkeyName', 'Laptop');
        await page.click('#registerPasskeyBtn');
        await page.waitForFunction(() => document.getElementById('passkeysList').innerText.includes('Laptop'), null, { timeout: 15000 });
        const { credentials } = await cdp.send('WebAuthn.getCredentials', { authenticatorId });
        check('the passkey is created in the authenticator, discoverable, and listed on the page',
            credentials.length === 1 && credentials[0].isResidentCredential && credentials[0].rpId === 'panel.localhost');
        check('the passkey says the address it was made for', (await page.locator('#passkeysList').innerText())
            .includes(EN['account.passkey.for'].split('{address}').join('panel.localhost')));
        await page.fill('#newEmail', 'admin@example.org');
        await page.click('#btnEmailCode');
        await page.waitForSelector('#emailConfirmForm:not(.d-none)');
        const change = mails().pop();
        check('a code goes to the new address', change && change.to === 'admin@example.org' && /^\d{6}$/.test(change.code || ''));
        await page.fill('#emailCode', change ? change.code : '');
        await page.click('#btnEmailConfirm');
        await page.waitForFunction(() => document.getElementById('currentEmail').textContent.includes('admin@example.org'), null, { timeout: 10000 });
        check('confirmed: the page shows the login email', true);

        console.log('\n== 3. Logout, then the passkey alone ==');
        await Promise.all([page.waitForURL(u => new URL(u).pathname === '/' || new URL(u).pathname === '/index'), page.click('#logoutButton')]);
        check('logout: back on the login page', await page.locator('#btnPasskey').isVisible());
        await Promise.all([page.waitForURL('**/home'), page.click('#btnPasskey')]);
        check('"Sign in with a passkey": no name, no password, straight to /home', new URL(page.url()).pathname === '/home');
        const after = (await cdp.send('WebAuthn.getCredentials', { authenticatorId })).credentials;
        check('the authenticator signed (its counter moved)', after.length === 1 && after[0].signCount > credentials[0].signCount);
        // The Home from the real /api/account (20/12/2026): an email and a passkey for this address, so the only way
        // said missing is the SMTP server, which this bench does not set (its codes go to a file).
        await page.waitForFunction(() => !document.getElementById('signInAlert').classList.contains('start-hidden'), null,
            { timeout: 10000 }).catch(() => {});
        const ways = await page.locator('#signInAlertList li').allInnerTexts();
        check('the Home says only the SMTP server is missing (' + ways.join(' | ') + ')',
            ways.length === 1 && ways[0].startsWith(EN['home.signIn.noSmtp']));

        console.log('\n== 4. Deleting a database asks for the passkey ==');
        await page.goto(BASE + '/list_mysql_user_db');
        await page.waitForSelector('button.btn-danger[data-action="deleteDatabase"]');
        await page.click('button.btn-danger[data-action="deleteDatabase"]');
        await page.waitForSelector('#dbPreview:not(.d-none)');
        check('the confirmation says a passkey is needed', await page.locator('#dbPasskeyBlock').isVisible());
        await page.fill('#dbTyped', 'db_shop');
        await page.waitForSelector('#confirmDelete:not([disabled])', { timeout: 10000 });
        await page.click('#confirmDelete');
        await page.waitForSelector('#dbResult:not(.d-none)', { timeout: 15000 });
        await page.waitForFunction(() => /deleted|removed/i.test(document.getElementById('dbResult').innerText), null, { timeout: 15000 }).catch(() => {});
        const outcome = await page.locator('#dbResult').innerText();
        check('with the passkey the deletion goes through (' + outcome.split('\n')[0].slice(0, 60) + ')', /deleted|removed/i.test(outcome)
            && await page.locator('#dbError').isHidden());

        console.log('\n== 5. Logout, then a code by email ==');
        await page.goto(BASE + '/home');
        await Promise.all([page.waitForURL(u => new URL(u).pathname === '/' || new URL(u).pathname === '/index'), page.click('#logoutButton')]);
        const before = mails().length;
        await page.fill('#email', 'ADMIN@example.org');
        await page.click('#btnSendCode');
        await page.waitForSelector('#step-code:not(.d-none)');
        const login = mails().slice(before).pop();
        // The subject of en.json's sign-in code email (CodeMail, like DaemoxCP Mail's), whatever the server's name
        const subjectShape = new RegExp('^' + EN['mail.code.login.subject'].split('{server}').map(x => x.replace(/[.*+?^$()|[\]\\]/g, '\\$&')).join('.+') + '$');
        check('one email, to the stored address, subject in English (' + (login && login.subject) + ')', login && login.to === 'admin@example.org'
            && subjectShape.test(login.subject || '') && !/\d{6}/.test(login.subject || ''));
        await page.fill('#emailCode', login && login.code === '000000' ? '111111' : '000000');
        await page.click('#btnVerifyCode');
        await page.waitForSelector('#errorAlert:not(.d-none)');
        check('a wrong code: an error, no session', new URL(page.url()).pathname === '/' || new URL(page.url()).pathname === '/index');
        await page.fill('#emailCode', login ? login.code : '');
        await Promise.all([page.waitForURL('**/home'), page.click('#btnVerifyCode')]);
        check('the right code: /home (a passkey exists, no setup notice)', new URL(page.url()).pathname === '/home');

        console.log('\n== 6. Administrators and roles ==');
        // The panel's windows: questions accepted; changing the administrators asks who you are first (Access.CONFIRMED),
        // confirmed with the browser's passkey.
        const asked = [], browserWindows = [];
        await answerPanelDialogs(context, page, d => {
            if (d.type === 'browser') { browserWindows.push(d.message); return; }
            if (d.type === 'notice') return;
            asked.push(d.type);
            return { accept: true };
        });
        await page.goto(BASE + '/admins');
        await page.waitForFunction(() => document.getElementById('adminsBody').innerText.includes('Admin'));
        check('the Administrators page lists the superadmin, marked as you',
            (await page.locator('#adminsBody').innerText()).includes('You') && (await page.locator('#adminsBody .role-superadmin').count()) === 1);
        check('the roles table has the four roles and comes from the real permissions',
            (await page.locator('#roleMatrix thead .role-badge').count()) === 4
            && (await page.locator('#roleMatrix td[data-role="viewer"] .fa-pen').count()) === 0
            && (await page.locator('#roleMatrix td[data-role="superadmin"] .fa-minus').count()) === 0);
        await page.click('button[data-bs-target="#addAdminModal"]');
        await page.waitForSelector('#addAdminModal.show');
        await page.fill('#newUsername', 'vera');
        await page.fill('#newEmail', 'vera@example.org');
        await page.selectOption('#newRole', 'viewer');
        await page.click('#addAdminForm button[type=submit]');
        await page.waitForFunction(() => document.getElementById('adminsBody').innerText.includes('vera'));
        check('a viewer is created from the page', (await page.locator('#adminsBody .role-viewer').count()) === 1
            && (await page.locator('#admMsg').innerText()).includes('vera'));
        check('creating an administrator asked who you are first, and the passkey confirmed it', asked.includes('identity'));

        // The viewer signs in, in another browser, with a code sent to her email.
        const other = await browser.newContext({ locale: 'en-US' });
        const vera = await other.newPage();
        vera.on('pageerror', e => errors.push('vera: ' + e.message));
        await vera.goto(BASE + '/');
        const sentBefore = mails().length;
        await vera.fill('#email', 'vera@example.org');
        await vera.click('#btnSendCode');
        await vera.waitForSelector('#step-code:not(.d-none)');
        const veraCode = mails().slice(sentBefore).pop();
        await vera.fill('#emailCode', veraCode ? veraCode.code : '');
        await Promise.all([vera.waitForURL('**/account?setup=passkey'), vera.click('#btnVerifyCode')]);
        check('the viewer signs in with an email code and is asked for a passkey', new URL(vera.url()).pathname === '/account');
        const topbar = await vera.locator('.topbar-actions').innerText();
        check('the top bar shows who is signed in and the role', topbar.includes('vera') && topbar.includes('Viewer'));
        const menu = await vera.$$eval('.sidebar-link', l => l.map(a => a.getAttribute('href')));
        // (MySQL, nginx, PHP and Kafka are not installed here: their items are missing for everybody.)
        check('the viewer menu: updates and cron yes; files, administrators and settings no',
            menu.includes('/updates') && menu.includes('/cron') && !menu.includes('/files') && !menu.includes('/admins') && !menu.includes('/settings'));
        const denied = await vera.goto(BASE + '/admins');
        check('opening /admins anyway: 403 with "Access denied" inside the panel frame',
            denied.status() === 403 && (await vera.locator('#main h1').innerText()).includes('Access denied') && await vera.locator('.sidebar').count() === 1);
        await vera.goto(BASE + '/list_mysql_user_db');
        check('the database list says "Read only" in the top bar', await vera.locator('.topbar-readonly').isVisible());
        const refused = await vera.evaluate(async () => {
            const r = await fetch('/delete_mysql_user', { method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ username: 'u_shop', database: 'db_shop', csrf_token: document.getElementById('csrf_token').value }) });
            return { status: r.status, body: await r.json() };
        });
        check('a deletion sent by hand anyway: 403 forbidden', refused.status === 403 && refused.body.forbidden === true);

        // Promoted to operator: the menu grows at the next page, with no new sign-in.
        await page.locator('#adminsBody tr', { hasText: 'vera' }).locator('[data-edit]').click();
        await page.waitForSelector('#editAdminModal.show');
        await page.selectOption('#editRole', 'operator');
        await page.click('#editAdminForm button[type=submit]');
        await page.waitForFunction(() => document.querySelector('#adminsBody .role-operator') !== null);
        await vera.goto(BASE + '/list_mysql_user_db');
        const menu2 = await vera.$$eval('.sidebar-link', l => l.map(a => a.getAttribute('href')));
        check('promoted to operator: files in the menu, no "Read only" on databases',
            menu2.includes('/files') && await vera.locator('.topbar-readonly').count() === 0);

        // Deleted: her session ends at once.
        await page.locator('#adminsBody tr', { hasText: 'vera' }).locator('[data-delete]').click();
        await page.waitForFunction(() => !document.getElementById('adminsBody').innerText.includes('vera'));
        await vera.goto(BASE + '/home');
        check('deleted: her next page is the sign-in page', ['/', '/index'].includes(new URL(vera.url()).pathname)
            && await vera.locator('#btnPasskey').isVisible());
        await other.close();

        check('no JavaScript errors on any page', errors.length === 0);
        check('no browser window (alert, confirm, prompt)', browserWindows.length === 0);
        if (errors.length) console.log(errors.join('\n'));
    } catch (e) {
        failures++;
        console.log('  FAILED ' + e.message.split('\n')[0]);
    } finally {
        await browser.close();
        server.kill();
    }
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
