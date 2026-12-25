// The FTP users page in Chromium, in English and in Italian, with /api/ftp simulated: the server turned on with its form
// (what is missing is said before anything is asked), the work followed to its end, the server's facts, the users with
// the addresses they may enter from, a user added with its password shown once and copied, changed, stopped, removed,
// a refusal said with the server's words, nothing the server says taken as markup, no sideways scroll at 320 px.
// The page is served with the panel's strict policy, and every refusal of it is a failure.
//
// Usage (from the project root, after mvn package), the pages from PageGenerator as in cloudflare-browser-test.js:
//   NODE_PATH=$(npm root -g) node tests/ftp-browser-test.js <pages> [folder for the pictures]
const { chromium } = require('playwright');
const { answerPanelDialogs } = require('./panel-dialogs');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2], pictures = process.argv[3];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
const TEXTS = { en: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8')), it: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8')) };
// https: the clipboard is offered only to a secure page, as the panel's are.
const BASE = 'https://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

let lang = 'en';
const OFF = { on: false, name: '', certificate: 'OWN', passive: '', port: 21, dataFrom: 2100, dataTo: 2199, addresses: ['198.51.100.7'], acmeInstalled: true, users: 0, usersOn: 0, everyone: false };
const ON = { ...OFF, on: true, name: 'ftp.example.net', certificate: 'ACME', answers: true, notAfter: '2027-03-24T10:00:00Z', daysLeft: 89, fingerprint: 'AB:CD', users: 2, usersOn: 2, everyone: false };
const USERS = [
    { name: 'writer', site: 'blog.example.net', folder: '', addresses: [], on: false, folderMissing: true, created: '2026-12-01T10:00:00Z', passwordAt: '2026-12-01T10:00:00Z' },
    { name: 'designer', site: 'shop.example.net', folder: 'images', addresses: [{ address: '198.51.100.9', label: 'office' }, { address: '2001:db8:1::/64', label: '' }], on: true, created: '2026-12-02T10:00:00Z', passwordAt: '2026-12-03T10:00:00Z' }];
let state, reply, job;
const calls = [];
const whole = extra => ({ success: true, you: '203.0.113.5', maxAddresses: 50, server: state.server, sites: ['blog.example.net', 'shop.example.net'], ...(state.notRead ? { notRead: true } : { users: state.users }), ...extra });

async function serve(route) {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    const json = (status, body) => route.fulfill({ status, contentType: 'application/json; charset=utf-8', body: JSON.stringify(body) });
    if (p === '/ftp') {
        const f = path.join(pages, 'ftp' + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p), 'utf8') });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : p.endsWith('.svg') ? 'image/svg+xml' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p !== '/api/ftp') return json(404, { success: false });
    if (req.method() === 'GET') {
        if (url.searchParams.get('jobId')) return json(200, { success: true, job: job() });
        return json(200, whole());
    }
    const body = JSON.parse(req.postData() || '{}');
    calls.push({ body, token: req.headers()['x-csrf-token'] });
    const r = reply ? reply(body) : whole();
    return json(r.success ? 200 : 400, r);
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    for (lang of ['en', 'it']) {
        const T = TEXTS[lang], say = (k, v) => Object.entries(v || {}).reduce((s, [a, b]) => s.split('{' + a + '}').join(String(b)), T[k]);
        console.log('== ' + lang + ' ==');
        const ctx = await browser.newContext({ viewport: { width: 1366, height: 1000 }, permissions: ['clipboard-read', 'clipboard-write'] });
        await ctx.route('**/*', serve);
        const page = await ctx.newPage();
        const refused = await recordRefusals(page);
        const errors = [], notices = [], dialogs = [];
        let goAhead = true;
        page.on('pageerror', e => errors.push(String(e)));
        await answerPanelDialogs(ctx, page, d => {
            if (d.type === 'notice') { notices.push(d); return; }
            if (d.type === 'browser') { errors.push('a window of the browser: ' + d.message); return; }
            dialogs.push(d.message);
            return { accept: goAhead };
        });
        const text = id => page.locator('#' + id).innerText();
        const visible = id => page.locator('#' + id).isVisible();
        const last = () => calls[calls.length - 1].body;
        const until = async f => { for (let i = 0; i < 100; i++) { if (await f()) return true; await page.waitForTimeout(50); } return false; };
        const picture = async name => { if (pictures) await page.screenshot({ path: path.join(pictures, 'ftp-' + name + '-' + lang + '.png'), fullPage: true }); };

        state = { server: { ...OFF }, users: [] }; reply = null; calls.length = 0;
        await page.goto(BASE + '/ftp');
        await until(async () => (await text('ftpBadge')) === T['ftpPage.server.off']);
        check('off: the form is there, no user can be added, and why', await visible('ftpServerForm') && !await visible('ftpNewBtn') && (await text('ftpUsers')) === T['ftpPage.users.offFirst']);
        check('  the server has a public address: it is not asked', !await visible('ftpPassiveBox'));
        await picture('off');
        await page.click('#ftpOnBtn');
        check('turned on without a name: said, nothing asked of the server', (await text('ftpServerError')) === T['ftpPage.server.nameWrong'] && calls.length === 0);
        await page.fill('#ftpName', 'ftp.example.net');
        reply = () => ({ success: false, error: 'Refused <b>here</b>' });
        await page.click('#ftpOnBtn');
        await until(() => visible('ftpServerError'));
        check('a refusal: the server\'s words, as text', (await text('ftpServerError')) === 'Refused <b>here</b>');
        check('  what was asked: its kind, its name, the record at Cloudflare; the token in the header', JSON.stringify(last()) === JSON.stringify({ action: 'turn_on', kind: 'acme', name: 'ftp.example.net', publish: true, passive: '' }) && calls[0].token === 'csrf-test');
        let turns = 0;
        job = () => ++turns < 2 ? { status: 'running', consoleLog: 'line one\n' } : { status: 'completed', consoleLog: 'line one\nline two\n', result: { success: true, message: T['server.ftp.done.on'] } };
        reply = () => { state = { server: { ...ON }, users: USERS }; return { success: true, jobId: 'ftp-on-1', async: true }; };
        await page.click('#ftpOnBtn');
        check('the work followed to its end, its log on the page', await until(async () => (await text('ftpLog')).includes(T['server.ftp.done.on'])) && (await text('ftpLog')).includes('line two'));
        await until(async () => (await text('ftpBadge')) === T['ftpPage.server.on']);
        check('on: its facts, the form closed', (await text('ftpConnect')) === say('ftpPage.server.connectValue', { server: 'ftp.example.net', port: 21 }) && !await visible('ftpServerForm') && (await text('ftpWho')) === T['ftpPage.server.whoList']);
        const rows = page.locator('.ftp-user');
        check('a user whose folder is gone: why it cannot enter, the other without that line', (await text('ftpUsers')).split(T['ftpPage.users.folderMissing']).length === 2);
        check('the users: both, where from, the stopped one said in words', await rows.count() === 2 && (await rows.nth(1).innerText()).includes('198.51.100.9 (office), 2001:db8:1::/64')
            && (await rows.nth(0).innerText()).includes(T['ftpPage.users.off']) && (await rows.nth(0).innerText()).includes(T['ftpPage.users.fromAnywhere']));
        await picture('on');

        await page.click('#ftpNewBtn');
        await page.click('#ftpSaveBtn');
        check('a new user without a name: said', (await text('ftpUserError')) === T['server.ftp.err.name']);
        await page.fill('#ftpUser', 'photos');
        await page.fill('#ftpFolder', '../x');
        await page.click('#ftpSaveBtn');
        check('  a folder outside the site: said', (await text('ftpUserError')) === T['server.ftp.err.folder']);
        await page.fill('#ftpFolder', 'shop/images');
        await page.click('#ftpSaveBtn');
        check('  no address and not "from anywhere": said, never opened to everyone by itself', (await text('ftpUserError')) === T['ftpPage.users.listEmpty']);
        await page.fill('#ftpAddresses', '198.51.100.9 the office\n');
        await page.click('#ftpMineBtn');
        await page.selectOption('#ftpSite', 'shop.example.net');
        await picture('new');
        reply = b => whole({ name: b.name, password: 'Abcdefghjkmnpqrstuvwxyz2' });
        await page.click('#ftpSaveBtn');
        await until(() => visible('ftpSecret'));
        check('added: the site, the folder, the two addresses with the label', JSON.stringify(last()) === JSON.stringify({ action: 'add_user', domain: 'shop.example.net', name: 'photos', folder: 'shop/images',
            addresses: [{ address: '198.51.100.9', label: 'the office' }, { address: '203.0.113.5', label: '' }] }));
        check('  its password on the page, with the server and the encryption', (await text('secretPassword')) === 'Abcdefghjkmnpqrstuvwxyz2' && (await text('secretServer')).startsWith('ftp.example.net') && await page.evaluate(() => document.activeElement.id === 'ftpSecret'));
        await picture('secret');
        await page.click('[data-action="ftpCopy"]');
        await until(() => notices.some(n => n.message.includes(T['ftpPage.secret.copied'])));
        const copied = await page.evaluate(() => navigator.clipboard.readText());
        check('  copied whole', copied.includes('Abcdefghjkmnpqrstuvwxyz2') && copied.includes('photos') && copied.includes('ftp.example.net'));
        await page.click('[data-action="ftpSecretDone"]');
        check('  put away: gone from the page too', !await visible('ftpSecret') && !(await page.content()).includes('Abcdefghjkmnpqrstuvwxyz2'));

        reply = null;
        await rows.nth(1).locator('[data-action="ftpEdit"]').click();
        check('changed: its values in the form, its name and site fixed', await page.locator('#ftpUser').isDisabled() && await page.locator('#ftpSite').isDisabled()
            && (await page.inputValue('#ftpAddresses')) === '198.51.100.9 office\n2001:db8:1::/64' && (await page.inputValue('#ftpFolder')) === 'images');
        await page.check('#ftpFromAll');
        await page.click('#ftpSaveBtn');
        await until(() => notices.some(n => n.message.includes(say('ftpPage.users.saved', { name: 'designer' }))));
        check('  saved from anywhere: an empty list', JSON.stringify(last()) === JSON.stringify({ action: 'change_user', domain: 'shop.example.net', name: 'designer', folder: 'images', addresses: [] }));
        const before = calls.length;
        goAhead = false;
        await rows.nth(1).locator('[data-action="ftpRemove"]').click();
        await until(() => dialogs.some(d => d.includes(say('ftpPage.users.removeConfirm', { name: 'designer' }))));
        check('removed only after a yes', calls.length === before);
        goAhead = true;
        reply = () => whole({ warning: T['server.ftp.why.notAll'] });
        await rows.nth(1).locator('[data-action="ftpSwitch"]').click();
        await until(() => notices.some(n => n.message.includes(T['server.ftp.why.notAll'])));
        check('stopped: asked, and what could not be put in force said', last().on === false && notices.some(n => n.kind === 'warning' && n.message.includes(T['server.ftp.why.notAll'])));
        check('every button of a user says whose it is', await page.evaluate(() => [...document.querySelectorAll('.ftp-user-actions button')].every(b => /writer|designer/.test(b.getAttribute('aria-label')))));

        await page.setViewportSize({ width: 320, height: 800 });
        await page.click('#ftpNewBtn');
        check('at 320 px: nothing beyond the side', await page.evaluate(() => document.documentElement.scrollWidth <= 320));
        await picture('narrow');
        state = { server: { ...ON, answers: false, certificate: 'OWN', name: '', everyone: true }, users: USERS };
        await page.setViewportSize({ width: 1366, height: 1000 });
        await page.goto(BASE + '/ftp?domain=shop.example.net');
        await until(async () => (await text('ftpBadge')) === T['ftpPage.server.stopped']);
        check('not answering: said; its own certificate with the fingerprint, the address to use, everyone', (await text('ftpCertificate')).includes('AB:CD') && (await text('ftpConnect')).includes('198.51.100.7') && (await text('ftpWho')) === T['ftpPage.server.whoEveryone']);
        check('  it can be turned off and set again', await visible('ftpOffBtn') && await visible('ftpSettingsBtn'));
        check('opened from a site: that site\'s user first', (await rows.nth(0).innerText()).includes('designer'));
        state = { server: { ...OFF, stillRuns: true }, users: USERS };
        await page.goto(BASE + '/ftp');
        await until(async () => (await text('ftpBadge')) === T['ftpPage.server.stillRuns']);
        check('off, but still running: said, and it can be turned off again', (await text('ftpBadge')) === T['ftpPage.server.stillRuns'] && await visible('ftpOffBtn') && !await visible('ftpSettingsBtn'));
        state = { server: { ...ON, usersNotRead: true }, notRead: true };
        await page.goto(BASE + '/ftp');
        await until(async () => (await text('ftpUsers')).includes(T['ftpPage.users.notRead']));
        check('a list that cannot be read: said, never shown as an empty one, no new user', (await text('ftpUsers')).includes(T['ftpPage.users.notRead']) && !await visible('ftpNewBtn') && (await text('ftpWho')) === '-');
        reply = () => { state = { server: { ...ON, users: 0, usersOn: 0 }, users: [] }; return whole({ message: 'kept as /x' }); };
        await page.click('[data-action="ftpAgain"]');
        await until(async () => (await text('ftpUsers')) === T['ftpPage.users.none']);
        check('  started again after a yes: no user, and where the old list is', last().action === 'start_again' && dialogs.includes(T['ftpPage.users.againConfirm']) && await until(() => notices.some(n => n.message.includes('kept as /x'))));
        reply = null;
        state = { server: { ...OFF, addresses: ['2001:db8::7'] }, users: [] };
        await page.goto(BASE + '/ftp');
        await until(() => visible('ftpServerForm'));
        check('no public IPv4 address on the server: it is asked', await visible('ftpPassiveBox'));
        check('no text without its translation, no error, nothing against the policy', !(await page.content()).match(/>(ftpPage|server\.ftp)\.[a-zA-Z.]+</) && errors.length === 0 && refused.length === 0);
        if (errors.length || refused.length) console.log(errors, refused);
        await ctx.close();
    }
    await browser.close();
    console.log(failures ? '\n' + failures + ' CHECKS FAILED' : '\nALL CHECKS PASSED');
    process.exit(failures ? 1 : 0);
})();
