// The Cloudflare accounts' page in Chromium, in English and in Italian, with /cloudflare_api simulated: the page in the
// pages' shape (PAGES-SHAPE.md, 06/12/2026). The values go as typed (rule r4: the server refuses, the page never trims),
// the status decides, a refusal is said with the server's reason, an answer that is not the panel's JSON is said by its
// status, the list is a table with its caption and its headers (rule r9), every button says which account it acts on,
// and an account's label is shown as text. Until then the page trimmed every value, sent the token in the body, took
// any answer's "success" whatever its status, showed "no account" when the list was refused, said "Edit" and "Delete"
// without the account, and wrote two of the table's headers in the script, not in the language files.
// The page is served with the panel's strict policy, and every refusal of it is a failure.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/cloudflare-browser-test.js $D
const { chromium } = require('playwright');
const { answerPanelDialogs } = require('./panel-dialogs');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
// The texts the page shows, read by key from the panel's own language files.
const IT = JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8'));
const EN = JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8'));
/** A moment of the panel's database (UTC) as the page writes it in that language (panel.js panelDateTime), by Node's Intl. */
const moment = (lang, utc) => new Date(utc.replace(' ', 'T') + 'Z').toLocaleString(lang, { dateStyle: 'medium', timeStyle: 'short' });
const fill = (text, name, value) => text.split('{' + name + '}').join(String(value));
const BASE = 'http://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

let lang = 'en';
let marked = false;
// Every request to /cloudflare_api: its method, its body (POST) and the token in its header.
const calls = [];
// The accounts the list gives: one saved before the rules of 06/12/2026, its label written as HTML, to be shown as text.
let ACCOUNTS = [
    { id: 3, label: 'Shop', email: 'ops@example.org', token_masked: 'kcat…uvwx', verified_at: '2026-12-01 10:00:00', created_at: '2026-12-01 09:00:00' },
    { id: 7, label: '<b>Old</b>', email: '', token_masked: 'abcd…wxyz', verified_at: '', created_at: '2026-01-01 09:00:00' }];
// What /cloudflare_api answers instead, for an action ("list" for the GET): {status, body}, a body that is a string going
// as it is, with its type.
const REPLY = {};
const DEFAULT = {
    test: { success: true, valid: true, message: 'Token valid and active.' },
    add: { success: true, message: EN['server.cf.added'], account_id: 9 },
    update: { success: true, message: EN['server.cf.changed'] },
    delete: { success: true, message: EN['server.cf.deleted'] },
};

async function serve(route) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === '/cloudflare') {
        // PageGenerator writes the Italian page as name.html and the English one as name.en.html.
        const f = path.join(pages, 'cloudflare' + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f),
            body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    // With `marked`, every text of the language file reads "[its key]": a text the script writes itself shows without
    // the brackets, even one that is the same word in both languages ("Email").
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p), 'utf8')
        + (marked ? '\nfor (const k of Object.keys(window.I18N)) window.I18N[k] = "[" + k + "]";\n' : '') });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p === '/cloudflare_api') {
        const post = req.method() === 'POST';
        const body = post ? JSON.parse(req.postData() || '{}') : null;
        calls.push({ method: req.method(), body: body, token: req.headers()['x-csrf-token'] });
        const action = post ? body.action : 'list';
        const r = REPLY[action];
        if (r && typeof r.body === 'string') return route.fulfill({ status: r.status, contentType: r.type, body: r.body });
        if (r) return route.fulfill({ status: r.status, contentType: 'application/json; charset=utf-8', body: JSON.stringify(r.body) });
        const d = post ? DEFAULT[action] || { success: false, error: EN['server.cf.badAction'] } : { success: true, accounts: ACCOUNTS };
        return route.fulfill({ status: d.success ? 200 : 400, contentType: 'application/json; charset=utf-8', body: JSON.stringify(d) });
    }
    return route.fulfill({ status: 404, contentType: 'application/json', body: '{"success":false}' });
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    const ctx = await browser.newContext({ viewport: { width: 1366, height: 900 } });
    await ctx.route('**/*', serve);
    const page = await ctx.newPage();
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    let errors = [];
    page.on('pageerror', e => errors.push(String(e)));
    page.on('console', m => { if (m.type() === 'error' && !m.text().includes('Failed to load resource')) errors.push(m.text()); });
    const browserWindows = [];
    const notices = [];
    const dialogs = [];
    let goAhead = true;
    await answerPanelDialogs(ctx, page, d => {
        if (d.type === 'browser') { browserWindows.push(d.message); return; }
        if (d.type === 'notice') { notices.push(d); return; }
        dialogs.push(d.message);
        return { accept: goAhead };
    });

    // Waits until the condition holds (a notice arrives in this process after the page shows it), at most five seconds.
    async function until(condition) {
        for (let i = 0; i < 100; i++) {
            if (await condition()) return true;
            await page.waitForTimeout(50);
        }
        return false;
    }
    const gets = () => calls.filter(c => c.method === 'GET').length;
    const posts = () => calls.filter(c => c.method === 'POST');
    const lastPost = () => (posts().pop() || {}).body;
    const lastNotice = () => notices[notices.length - 1] || { kind: '', message: '' };
    // The list's box once it no longer says it is loading.
    async function listed() {
        await page.waitForFunction(() => !document.querySelector('#cfAccountsBox .fa-spinner'));
    }
    async function load() {
        await page.goto(BASE + '/cloudflare');
        await listed();
    }
    // A button pressed from the keyboard: the focus on it, then Enter (the notices in the corner never in the way).
    async function press(selector) {
        await page.focus(selector);
        await page.keyboard.press('Enter');
    }
    // A page function run to its end (the functions are the page's own, as its buttons call them).
    const run = (name, ...args) => page.evaluate(([n, a]) => window[n](...a), [name, args]);
    const values = () => page.evaluate(() => ['cfLabel', 'cfEmail', 'cfToken'].map(i => document.getElementById(i).value));
    // Whether an element is out of sight: what the eye sees, not only its hidden attribute (a display class wins over it).
    const unseen = id => page.evaluate(i => { const e = document.getElementById(i);
        return getComputedStyle(e).display === 'none' || e.getClientRects().length === 0; }, id);
    const testSaid = () => page.evaluate(() => { const a = document.querySelector('#cfTestResult .alert');
        return a ? [a.className, a.textContent, a.getAttribute('role') || ''] : ['', '', '']; });

    console.log('\n== In English ==');
    await load();
    check('the list read once, with a GET and nothing in the body', gets() === 1 && posts().length === 0);
    check('adding at first: the token\'s hint for editing and the Cancel button out of sight', await unseen('cfTokenHint') && await unseen('cfCancelEdit'));
    const table = await page.evaluate(() => {
        const t = document.querySelector('#cfAccountsBox table');
        if (!t) return null;
        const heads = [...t.querySelectorAll('thead th')];
        // [its caption and the caption's class, the headers, all of scope col, the rows' cells as [column, text], the
        // buttons, any <b> in the rows, in its scrolling box]
        return [t.caption ? [t.caption.textContent, t.caption.className] : null, heads.map(h => h.textContent),
            heads.every(h => h.getAttribute('scope') === 'col'),
            [...t.querySelectorAll('tbody tr')].map(r => [...r.cells].map(c => [c.getAttribute('data-label'), c.textContent.trim()])),
            [...t.querySelectorAll('tbody button')].map(b => [b.dataset.action, b.dataset.id, b.getAttribute('aria-label'), b.type]),
            !!t.querySelector('tbody b'), t.parentElement.classList.contains('table-responsive')];
    });
    const [caption, headers, scopes, rows, buttons, bold, wrapped] = table || [];
    const heads = [EN['dbList.col.description'], EN['cf.col.email'], EN['cf.col.token'], EN['cf.col.verified'], EN['common.actions']];
    check('the accounts as a table: its caption for screen readers, its headers from the language file, each a column header',
        !!table && !!caption && caption[0] === EN['cf.accounts'] && caption[1].includes('visually-hidden')
        && JSON.stringify(headers) === JSON.stringify(heads) && scopes && wrapped);
    check('  every cell says its column, for the narrow screen (' + (table ? JSON.stringify(rows[0]) : '') + ')', !!table
        && rows.length === 2 && rows.every(r => JSON.stringify(r.map(c => c[0])) === JSON.stringify(heads))
        && rows[0][1][1] === 'ops@example.org' && rows[0][2][1] === 'kcat…uvwx' && rows[1][1][1] === '-');
    check('  a label saved as HTML shown as its text, never as HTML', !!table && rows[1][0][1] === '<b>Old</b>' && !bold);
    check('  the verification\'s moment in the panel\'s language, never as the database keeps it (' + (table ? rows[0][3][1] : '') + ')',
        !!table && rows[0][3][1] === moment('en', '2026-12-01 10:00:00') && rows[1][3][1] === '-');
    check('  each button a button, saying what it does and to which account', !!table && JSON.stringify(buttons) === JSON.stringify([
        ['cfEdit', '3', fill(EN['cf.editOne'], 'name', 'Shop'), 'button'], ['cfDelete', '3', fill(EN['cf.deleteOne'], 'name', 'Shop'), 'button'],
        ['cfEdit', '7', fill(EN['cf.editOne'], 'name', '<b>Old</b>'), 'button'], ['cfDelete', '7', fill(EN['cf.deleteOne'], 'name', '<b>Old</b>'), 'button']]));

    // Every field has its label (r9): a <label for>, never the placeholder alone, and its help read with it.
    const fields = await page.evaluate(() => ['cfLabel', 'cfEmail', 'cfToken'].map(id => {
        const f = document.getElementById(id), l = document.querySelector('label[for="' + id + '"]');
        const help = (f.getAttribute('aria-describedby') || '').split(' ').filter(Boolean);
        return [!!l, l ? l.textContent.trim() : '', help.length > 0 && help.every(h => !!document.getElementById(h)), f.required, f.placeholder];
    }));
    check('every field has its label and its help', fields.every(f => f[0] && f[2]));
    // The star is for the eye only (aria-hidden), the words for screen readers only (visually-hidden): the text has both.
    check('  the labels and the placeholders from the language file, the required ones said in words too (' + fields[0][1] + ')',
        fields[0][1] === EN['cf.label'] + ' *' + EN['common.required']
        && fields[1][1] === EN['cf.email'] && fields[2][1] === EN['cf.tokenLabel'] + ' *' + EN['common.required']
        && fields[1][4] === EN['cf.emailPlaceholder'] && fields[2][4] === EN['cf.tokenPlaceholder'] && fields[0][3] && !fields[1][3] && fields[2][3]);

    // The token shown and hidden: the button says which to screen readers too.
    await page.click('[data-action="cfToggleToken"]');
    const shown = await page.evaluate(() => [document.getElementById('cfToken').type, document.querySelector('[data-action="cfToggleToken"]').getAttribute('aria-pressed')]);
    await page.click('[data-action="cfToggleToken"]');
    const hidden = await page.evaluate(() => [document.getElementById('cfToken').type, document.querySelector('[data-action="cfToggleToken"]').getAttribute('aria-pressed')]);
    check('the token shown and hidden again, the button pressed and not', JSON.stringify(shown) === '["text","true"]' && JSON.stringify(hidden) === '["password","false"]');

    // A token tested: sent as typed, the token in the header, the answer said where the button is.
    await page.fill('#cfToken', ' abc tok ');
    await page.click('[data-action="cfTest"]');
    await page.waitForFunction(() => !!document.querySelector('#cfTestResult .alert'));
    let said = await testSaid();
    check('a token tested: sent as typed, nothing trimmed, the page\'s token in the header (' + JSON.stringify(lastPost()) + ')',
        JSON.stringify(lastPost()) === JSON.stringify({ action: 'test', token: ' abc tok ' }) && posts().pop().token === 'csrf-test');
    check('  valid: said in green', said[0].includes('alert-success') && said[1] === 'Token valid and active.');
    check('  the result is a live region', await page.$eval('#cfTestResult', e => e.getAttribute('aria-live') === 'polite'));
    REPLY.test = { status: 200, body: { success: true, valid: false, message: 'Invalid API Token' } };
    await run('cfTest');
    said = await testSaid();
    check('  not valid: Cloudflare\'s words, in red, as an alert', said[0].includes('alert-danger') && said[1] === 'Invalid API Token' && said[2] === 'alert');
    REPLY.test = { status: 400, body: { success: false, error: EN['server.cf.badToken'] } };
    await run('cfTest');
    said = await testSaid();
    check('  refused by the panel (400): its reason', said[0].includes('alert-danger') && said[1] === fill(EN['common.error'], 'message', EN['server.cf.badToken']));
    REPLY.test = { status: 502, body: { success: true, valid: true, message: 'Token valid and active.' } };
    await run('cfTest');
    said = await testSaid();
    check('  a 502 whose body says valid: the status decides, never said valid (' + said[1] + ')', said[0].includes('alert-danger')
        && said[1] === fill(EN['common.error'], 'message', fill(EN['common.serverError'], 'status', 502)));
    delete REPLY.test;

    // An account added: the values as typed, no number; refused, then added.
    await page.fill('#cfLabel', ' Main ');
    await page.fill('#cfEmail', ' a@b.co');
    await page.fill('#cfToken', 'tok ');
    REPLY.add = { status: 400, body: { success: false, error: EN['server.cf.badLabel'] } };
    let n = notices.length;
    await page.click('[data-action="cfSave"]');
    await until(() => notices.length > n);
    check('an account added: the values sent as typed, nothing trimmed, no account number (' + JSON.stringify(lastPost()) + ')',
        JSON.stringify(lastPost()) === JSON.stringify({ action: 'add', label: ' Main ', email: ' a@b.co', token: 'tok ' }));
    check('  refused (400): said in red with the server\'s reason, the form kept as typed', lastNotice().kind === 'danger'
        && lastNotice().message === fill(EN['common.error'], 'message', EN['server.cf.badLabel']) && JSON.stringify(await values()) === '[" Main "," a@b.co","tok "]');
    REPLY.add = { status: 500, type: 'text/html', body: '<html>proxy error</html>' };
    n = notices.length;
    await run('cfSave');
    await until(() => notices.length > n);
    check('  an answer that is not JSON: said by its status, never its body (' + lastNotice().message + ')', lastNotice().kind === 'danger'
        && lastNotice().message === fill(EN['common.error'], 'message', fill(EN['common.serverError'], 'status', 500)));
    REPLY.add = { status: 502, body: { success: true, message: 'Added' } };
    n = notices.length;
    await run('cfSave');
    await until(() => notices.length > n);
    check('  a 502 whose body says success: not added, its message never said', lastNotice().kind === 'danger' && !lastNotice().message.includes('Added')
        && JSON.stringify(await values()) === '[" Main "," a@b.co","tok "]');
    delete REPLY.add;
    let g = gets();
    n = notices.length;
    await run('cfSave');
    await until(() => notices.length > n);
    await until(() => gets() > g);
    check('  added: said in green with the server\'s words, the form emptied, the list read again', lastNotice().kind === 'success'
        && lastNotice().message === EN['server.cf.added'] && JSON.stringify(await values()) === '["","",""]' && gets() > g);

    // An account changed: the form filled from the list, the token not required; sent with its number.
    await listed();
    await press('button[data-action="cfEdit"][data-id="3"]');
    // [the form's title, the button's words, the token required, its star hidden, its words hidden, the focus]; the hint
    // and Cancel in sight.
    const editing = await page.evaluate(() => [document.getElementById('cfFormTitle').textContent, document.getElementById('cfSaveLabel').textContent,
        document.getElementById('cfToken').required, document.getElementById('cfTokenStar').hidden, document.getElementById('cfTokenRequired').hidden,
        document.activeElement.id]);
    check('editing, from the keyboard: the form filled from the list, the token empty and no longer required, said so; the focus on the first field',
        JSON.stringify(await values()) === '["Shop","ops@example.org",""]' && JSON.stringify(editing) === JSON.stringify([fill(EN['cf.editAccount'], 'name', 'Shop'),
            EN['cf.saveChanges'], false, true, true, 'cfLabel']) && !(await unseen('cfTokenHint')) && !(await unseen('cfCancelEdit')));
    await page.fill('#cfLabel', 'Shop 2');
    g = gets();
    n = notices.length;
    await press('[data-action="cfSave"]');
    await until(() => notices.length > n);
    check('  saved: its number as a number, the empty token sent as it is (the server keeps the account\'s own) (' + JSON.stringify(lastPost()) + ')',
        JSON.stringify(lastPost()) === JSON.stringify({ action: 'update', label: 'Shop 2', email: 'ops@example.org', token: '', account_id: 3 }));
    await until(() => gets() > g);
    const back = await page.evaluate(() => [document.getElementById('cfFormTitle').textContent, document.getElementById('cfToken').required,
        document.getElementById('cfTokenStar').hidden]);
    check('  changed: said, the form back to adding, the token required again', lastNotice().kind === 'success' && lastNotice().message === EN['server.cf.changed']
        && JSON.stringify(back) === JSON.stringify([EN['cf.addAccount'], true, false]) && await unseen('cfTokenHint') && await unseen('cfCancelEdit') && gets() > g);
    await listed();
    await press('button[data-action="cfEdit"][data-id="7"]');
    check('  another account: its own values, its label as text in the title', JSON.stringify(await values()) === '["<b>Old</b>","",""]'
        && await page.textContent('#cfFormTitle') === fill(EN['cf.editAccount'], 'name', '<b>Old</b>'));
    await press('#cfCancelEdit');
    check('  editing cancelled: the form empty and adding again', JSON.stringify(await values()) === '["","",""]'
        && await page.textContent('#cfFormTitle') === EN['cf.addAccount'] && await page.$eval('#cfToken', e => e.required));

    // An account deleted: asked first, with its name; declined, nothing sent.
    goAhead = false;
    let p = posts().length;
    await press('button[data-action="cfDelete"][data-id="3"]');
    await until(() => dialogs.length > 0);
    await page.waitForTimeout(300);
    check('a deletion asked first, with the account\'s name; declined: nothing sent', dialogs.pop() === fill(EN['cf.confirmDelete'], 'name', 'Shop')
        && posts().length === p);
    goAhead = true;
    REPLY.delete = { status: 404, body: { success: false, error: EN['server.cf.notFound'] } };
    n = notices.length;
    await run('cfDelete', 3);
    await until(() => notices.length > n);
    check('  refused (404): the server\'s reason, in red', JSON.stringify(lastPost()) === JSON.stringify({ action: 'delete', account_id: 3 })
        && lastNotice().kind === 'danger' && lastNotice().message === fill(EN['common.error'], 'message', EN['server.cf.notFound']));
    delete REPLY.delete;
    g = gets();
    n = notices.length;
    await run('cfDelete', 7);
    await until(() => notices.length > n);
    await until(() => gets() > g);
    check('  deleted: said in green, the list read again', JSON.stringify(lastPost()) === JSON.stringify({ action: 'delete', account_id: 7 })
        && lastNotice().kind === 'success' && lastNotice().message === EN['server.cf.deleted'] && gets() > g);
    check('every request carries the page\'s token', posts().length > 0 && posts().every(c => c.token === 'csrf-test'));

    // The list refused, or not the panel's answer: said, never "no account".
    await listed();
    const box = () => page.evaluate(() => { const a = document.querySelector('#cfAccountsBox .alert');
        return [a ? a.className : '', a ? a.getAttribute('role') : '', document.getElementById('cfAccountsBox').textContent.trim()]; });
    REPLY.list = { status: 500, body: { success: false, error: EN['server.common.internalError'] } };
    await run('cfLoad');
    let b = await box();
    check('the list refused (500): said as an alert with the server\'s reason, never "no account" (' + b[2] + ')', b[0].includes('alert-danger') && b[1] === 'alert'
        && b[2] === EN['cf.loadError'] + ' ' + EN['server.common.internalError'] && !b[2].includes(EN['cf.noAccounts']));
    REPLY.list = { status: 502, type: 'text/html', body: '<html>bad gateway</html>' };
    await run('cfLoad');
    b = await box();
    check('  not the panel\'s answer: said by its status (' + b[2] + ')', b[2] === EN['cf.loadError'] + ' ' + fill(EN['common.serverError'], 'status', 502));
    REPLY.list = { status: 200, body: { success: true } };
    await run('cfLoad');
    b = await box();
    check('  an answer without its list: said as a refusal', b[0].includes('alert-danger') && b[2] === EN['cf.loadError']);
    REPLY.list = { status: 200, body: { success: true, accounts: [] } };
    await run('cfLoad');
    b = await box();
    check('  no account: said so', b[0] === '' && b[2] === EN['cf.noAccounts']);
    delete REPLY.list;

    // A phone's screen: nothing wider than it, the table read as cards.
    await page.setViewportSize({ width: 375, height: 812 });
    await load();
    const narrow = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth,
        getComputedStyle(document.querySelector('#cfAccountsBox thead')).display === 'none' || getComputedStyle(document.querySelector('#cfAccountsBox thead')).position === 'absolute']);
    check('a phone\'s screen (375 px): nothing wider than it (' + narrow[0] + ' of ' + narrow[1] + '), the table as cards', narrow[0] <= narrow[1] && narrow[2]);
    await page.setViewportSize({ width: 1366, height: 900 });

    console.log('\n== Every text the script writes from the language file ==');
    marked = true;
    await load();
    const markedTable = await page.evaluate(() => {
        const t = document.querySelector('#cfAccountsBox table');
        return [t.caption.textContent, [...t.querySelectorAll('thead th')].map(h => h.textContent),
            [...t.querySelectorAll('tbody tr:first-child td')].map(c => c.getAttribute('data-label')),
            [...t.querySelectorAll('tbody tr:first-child button')].map(b => b.getAttribute('aria-label'))];
    });
    const keys = ['dbList.col.description', 'cf.col.email', 'cf.col.token', 'cf.col.verified', 'common.actions'].map(k => '[' + k + ']');
    check('the caption, the headers, each cell\'s column and the buttons, each a key of the language file: ' + JSON.stringify(markedTable),
        JSON.stringify(markedTable) === JSON.stringify(['[cf.accounts]', keys, keys, ['[cf.editOne]', '[cf.deleteOne]']]));
    marked = false;
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);

    console.log('\n== In Italian ==');
    lang = 'it';
    errors = [];
    await load();
    const itHeads = await page.$$eval('#cfAccountsBox thead th', t => t.map(h => h.textContent));
    check('the table\'s headers in Italian', JSON.stringify(itHeads) === JSON.stringify([IT['dbList.col.description'], IT['cf.col.email'], IT['cf.col.token'],
        IT['cf.col.verified'], IT['common.actions']]));
    const itVerified = (await page.textContent('#cfAccountsBox tbody tr:first-child td:nth-child(4)')).trim();
    check('  the verification\'s moment in Italian (' + itVerified + ')', itVerified === moment('it', '2026-12-01 10:00:00'));
    check('  the labels in Italian', (await page.textContent('label[for="cfToken"]')).trim() === IT['cf.tokenLabel'] + ' *' + IT['common.required']
        && await page.getAttribute('button[data-action="cfEdit"][data-id="3"]', 'aria-label') === fill(IT['cf.editOne'], 'name', 'Shop'));
    REPLY.list = { status: 502, type: 'text/html', body: '<html>bad gateway</html>' };
    await run('cfLoad');
    b = await box();
    check('  not the panel\'s answer: said in Italian', b[2] === IT['cf.loadError'] + ' ' + fill(IT['common.serverError'], 'status', 502));
    delete REPLY.list;
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    check('no browser window (alert, confirm, prompt)' + (browserWindows.length ? ': ' + browserWindows.join(' | ') : ''), browserWindows.length === 0);

    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
