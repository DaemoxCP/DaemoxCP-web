// Each account's certificate on the databases page, in Chromium (MYSQL-ACCOUNT-CERTS.md 3.6): its state in words and
// with an icon (never by colour alone), and "How it connects": for a site's account the host, the port, the two files
// and the lines for mysqli and PDO, ready to copy; for an account with no site, the way to the SSL page. In English and
// in Italian, the texts read from the language files by key; the PHP lines compared with the exact lines a site's jail
// ran (the live check, kit webstep/acct-connect-live.js, runs the very lines this page shows).
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/database-certs-browser-test.js $D
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
// https: the clipboard is offered only to a secure page, as the panel's are.
const BASE = 'https://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

const LANGS = {};
for (const l of ['en', 'it']) LANGS[l] = JSON.parse(fs.readFileSync(path.join(resources, 'lang', l + '.json'), 'utf8'));
/** A day as the panel writes it in that language (panel.js panelDate, 21/12/2026), computed here by Node's own Intl. */
function day(lang, iso) {
    if (!iso) return '';
    const [y, m, d] = iso.split('-').map(Number);
    return new Date(y, m - 1, d).toLocaleDateString(lang, { day: 'numeric', month: 'short', year: 'numeric' });
}

function tr(lang, key, params) {
    let s = LANGS[lang][key];
    if (s === undefined) return '(missing ' + key + ')';
    for (const [k, v] of Object.entries(params || {})) s = s.split('{' + k + '}').join(v);
    return s;
}

const SITE_PATH = '/home/panel/shop.test/mysql_tls/';
// One row per state; the first a site's, its files in the site's folder. The last's path has a quote: the PHP string
// must escape it (the panel's names have none, the page does not count on it).
const ROWS = [
    { database: 'db_shop', user: 'u_shop', site: 'shop.test', cert: { state: 'own', until: '2027-12-19', daysLeft: 365 },
      connect: { host: '127.0.0.1', port: 3306, certFile: SITE_PATH + 'u_shop.pem', caFile: SITE_PATH + 'ca.pem' } },
    { database: 'db_end', user: 'u_end', site: 'end.test', cert: { state: 'ending', until: '2027-01-20', daysLeft: 31 },
      connect: { host: '127.0.0.1', port: 3307, certFile: "/home/panel/o'b.test/mysql_tls/u_end.pem", caFile: "/home/panel/o'b.test/mysql_tls/ca.pem" } },
    { database: 'db_old', user: 'u_old', site: '', cert: { state: 'ended', until: '2026-12-01', daysLeft: 0 } },
    { database: 'db_mis', user: 'u_mis', site: '', cert: { state: 'missing' } },
    { database: 'db_tls', user: 'u_tls', site: '', cert: { state: 'tls' }, open: true, host: '%' },
    { database: 'db_any', user: 'u_any', site: '', cert: { state: 'any' } },
    { database: 'db_none', user: 'u_none', site: '', cert: { state: 'none' } },
    { database: 'db_oth', user: 'u_oth', site: '', cert: { state: 'outside' } },
    { database: 'db_unk', user: 'u_unk', site: '', cert: { state: 'unknown' } },
    { database: 'db_old2', user: 'u_old2', site: '' }
];
const LOOK = { own: ['bg-success', 'fa-certificate'], ending: ['bg-warning', 'fa-hourglass-half'], ended: ['bg-danger', 'fa-circle-xmark'],
    missing: ['bg-danger', 'fa-file-circle-xmark'], tls: ['bg-secondary', 'fa-lock'], any: ['bg-warning', 'fa-users'],
    none: ['bg-danger', 'fa-lock-open'], outside: ['bg-secondary', 'fa-gear'], unknown: ['bg-secondary', 'fa-circle-question'] };

// The lines a site's jail ran on the VM (kit webstep/acctsites.js phpConnect, and acct-connect-live.js on these).
function expectedLines(row) {
    const q = s => "'" + s.replace(/\\/g, '\\\\').replace(/'/g, "\\'") + "'";
    const c = row.connect, cert = q(c.certFile), ca = q(c.caFile), user = q(row.user);
    const dsn = q('mysql:host=127.0.0.1;port=' + c.port + ';dbname=' + row.database);
    const pdo = p => '$pdo = new PDO(' + dsn + ', ' + user + ', $password, [\n    ' + p + 'SSL_KEY => ' + cert + ',\n    ' + p + 'SSL_CERT => '
        + cert + ',\n    ' + p + 'SSL_CA => ' + ca + ',\n    ' + p + 'SSL_VERIFY_SERVER_CERT => true,\n]);';
    // A Map, not an object: its names are the page's own (data-kind), never the server's (MockKeysTest).
    return new Map([
        ['mysqli', '$mysqli = mysqli_init();\n$mysqli->ssl_set(' + cert + ', ' + cert + ', ' + ca + ', null, null);\n'
            + '$mysqli->options(MYSQLI_OPT_SSL_VERIFY_SERVER_CERT, true);\n'
            + "$mysqli->real_connect('127.0.0.1', " + user + ', $password, ' + q(row.database) + ', ' + c.port + ', null, MYSQLI_CLIENT_SSL);'],
        ['pdo84', pdo('Pdo\\Mysql::ATTR_')],
        ['pdo83', pdo('PDO::MYSQL_ATTR_')]
    ]);
}

// What the SSL page's action answers for the accounts made outside the panel: {status, body}.
let HAND = { status: 200, body: { success: true, accounts: [] } };
const HAND_ASKED = [];
const hand = (user, state, bound) => ({ user: user, hosts: [{ host: '%', state: state }], state: state, bound: bound, why: null });

async function serve(route, lang) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === '/list-db') {
        // The generated pages: Italian under the page's name, English as name.en.html.
        const f = path.join(pages, 'listmysqluserdb' + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/') || p.startsWith('/cm/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    // The SSL page's list of the accounts made outside the panel, which the notice above the list counts.
    if (p === '/kafka_api' && JSON.parse(req.postData() || '{}').action === 'mysql_hand_accounts') {
        HAND_ASKED.push(req.headers()['x-csrf-token']);
        return route.fulfill({ status: HAND.status, contentType: 'application/json; charset=utf-8', body: JSON.stringify(HAND.body) });
    }
    if (p === '/get_mysql_user_db_list') return route.fulfill({ status: 200, contentType: 'application/json',
        body: JSON.stringify(ROWS.map(r => Object.assign({ description: '', open: false, host: 'localhost' }, r))) });
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: false }) });
}

/** A row's dialog opened by a click, focus inside it (Bootstrap and panel.js move it once the fade ends). */
async function openRow(page, n) {
    await page.locator('#mysqlUsersTable tr').nth(n).locator('button[data-action="showConnect"]').click();
    await page.waitForSelector('#connectModal.show');
    await page.waitForFunction(() => document.getElementById('connectModal').contains(document.activeElement));
}

/** Esc, then wait until the dialog is gone and its "hidden" event has run (after the backdrop's fade). */
async function closeDialog(page) {
    await page.keyboard.press('Escape');
    await page.waitForSelector('#connectModal', { state: 'hidden' });
    await page.waitForFunction(() => !document.querySelector('.modal-backdrop'));
}

async function round(browser, lang) {
    console.log('\n== ' + lang + ' ==');
    const ctx = await browser.newContext({ viewport: { width: 1366, height: 900 }, ignoreHTTPSErrors: true });
    await ctx.grantPermissions(['clipboard-read', 'clipboard-write'], { origin: BASE });
    await ctx.route('**/*', r => serve(r, lang));
    const page = await ctx.newPage();
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    const errors = [];
    page.on('pageerror', e => errors.push(String(e)));
    await page.goto(BASE + '/list-db');
    await page.waitForSelector('#mysqlUsersTable tr:nth-child(' + ROWS.length + ') button[data-action="showConnect"]');

    check('the table has the Certificate column, named', (await page.$$eval('thead th', t => t.map(x => x.textContent.trim()))).includes(tr(lang, 'dbList.col.cert')));
    const badges = await page.$$eval('#mysqlUsersTable tr', rows => rows.map(r => {
        const b = r.querySelector('.badge');
        const i = b && b.querySelector('i');
        // [class, words, icon's class, icon's aria-hidden]: the test's own, never the server's names (MockKeysTest)
        return b ? [b.className, b.textContent.trim(), i ? i.className : '', i ? i.getAttribute('aria-hidden') : null] : null;
    }));
    ROWS.forEach((row, n) => {
        const state = row.cert && LOOK[row.cert.state] ? row.cert.state : 'unknown';
        const [cls, text, icon, hidden] = badges[n] || [];
        const words = tr(lang, 'dbList.cert.' + state, { date: day(lang, (row.cert || {}).until) });
        check(row.user + ': "' + words + '", its colour and its own icon (aria-hidden: the words say it)',
            text === words && (cls || '').includes(LOOK[state][0]) && (icon || '').includes(LOOK[state][1]) && hidden === 'true');
    });
    const buttons = await page.$$eval('button[data-action="showConnect"]', bs => bs.map(b => ({ label: b.getAttribute('aria-label'), text: b.textContent.trim() })));
    check('every row has its "How it connects" button, named with its user',
        buttons.length === ROWS.length && buttons.every((b, n) => b.label === tr(lang, 'dbList.connect.of', { user: ROWS[n].user })
            && b.text === tr(lang, 'dbList.connect.button')));

    // A site's account, opened from the keyboard.
    const first = page.locator('#mysqlUsersTable tr').nth(0).locator('button[data-action="showConnect"]');
    await first.focus();
    await page.keyboard.press('Enter');
    await page.waitForSelector('#connectModal.show');
    await page.waitForFunction(() => document.getElementById('connectModal').contains(document.activeElement));
    check('opened from the keyboard, focus inside, named by its title',
        await page.getAttribute('#connectModal', 'aria-labelledby') === 'connectModalTitle'
        && (await page.textContent('#connectModalTitle')).trim() === tr(lang, 'dbList.connect.titleSite', { site: 'shop.test', database: 'db_shop' }));
    check('the state in a sentence, with its date', (await page.textContent('#connectState')) === tr(lang, 'dbList.cert.long.own', { date: day(lang, '2027-12-19') }));
    const shown = await page.evaluate(() => ['Host', 'Port', 'User', 'Database', 'CertFile', 'CaFile'].map(k => document.getElementById('connect' + k).textContent));
    check('host, port, user, database and the two files', JSON.stringify(shown)
        === JSON.stringify(['127.0.0.1', '3306', 'u_shop', 'db_shop', SITE_PATH + 'u_shop.pem', SITE_PATH + 'ca.pem']));
    check('the site part shown, the no-site part hidden', await page.isVisible('#connectSite') && !(await page.isVisible('#connectNoSite')));
    const code = await page.$$eval('#connectCode code', cs => Object.fromEntries(cs.map(c => [c.dataset.kind, c.textContent])));
    const want = expectedLines(ROWS[0]);
    for (const k of ['mysqli', 'pdo84', 'pdo83']) check('the ' + k + ' lines, exactly as the jail ran them', code[k] === want.get(k));
    const titles = await page.$$eval('#connectCode h4', h => h.map(x => x.textContent));
    check('each block under its heading (h4 under the dialog\'s h3)', JSON.stringify(titles)
        === JSON.stringify(['dbList.connect.mysqli', 'dbList.connect.pdo84', 'dbList.connect.pdo83'].map(k => tr(lang, k))));

    // Copy: the clipboard gets the block as shown, and that is said in the dialog.
    const copies = page.locator('#connectCode button[data-action="copyConnect"]');
    check('three copy buttons, each named with its block', await copies.count() === 3
        && await copies.nth(1).getAttribute('aria-label') === tr(lang, 'dbList.connect.copyOf', { kind: tr(lang, 'dbList.connect.pdo84') }));
    await copies.nth(1).focus();
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => document.querySelectorAll('#connectCode [aria-live]')[1].textContent !== '');
    check('PDO 8.4 copied as shown', await page.evaluate(() => navigator.clipboard.readText()) === want.get('pdo84'));
    check('  and said, in a live region', (await page.$$eval('#connectCode [aria-live]', s => s[1].textContent)) === tr(lang, 'dbList.connect.copied', { kind: tr(lang, 'dbList.connect.pdo84') }));
    // Refused by the browser: the lines selected for a copy by hand, and that said.
    await page.evaluate(() => { navigator.clipboard.writeText = () => Promise.reject(new Error('refused')); });
    await copies.nth(0).click();
    await page.waitForFunction(() => document.querySelectorAll('#connectCode [aria-live]')[0].textContent !== '');
    check('clipboard refused: said, and the lines selected', (await page.$$eval('#connectCode [aria-live]', s => s[0].textContent)) === tr(lang, 'dbList.connect.copyFailed')
        && await page.evaluate(() => window.getSelection().toString()) === want.get('mysqli'));
    await closeDialog(page);
    check('Esc closes it, and focus goes back to the button', await page.evaluate(() => document.activeElement
        && document.activeElement.dataset.action === 'showConnect' && document.activeElement.dataset.index === '0'));

    // The quote in a path: escaped in the PHP string; another port.
    await openRow(page, 1);
    const code2 = await page.$$eval('#connectCode code', cs => Object.fromEntries(cs.map(c => [c.dataset.kind, c.textContent])));
    const want2 = expectedLines(ROWS[1]);
    check('a quote in a path is escaped, the port is the one MySQL gave', code2.mysqli === want2.get('mysqli') && code2.pdo84 === want2.get('pdo84')
        && code2.mysqli.includes("'/home/panel/o\\'b.test/mysql_tls/u_end.pem'") && code2.mysqli.includes(', 3307, '));
    check('a certificate ending soon says so, with its date', (await page.textContent('#connectState')) === tr(lang, 'dbList.cert.long.ending', { date: day(lang, '2027-01-20') }));
    check('the copy said for the last row is gone', (await page.$$eval('#connectCode [aria-live]', s => s.map(x => x.textContent).join(''))) === '');
    await closeDialog(page);

    // Accounts with no site: no lines, the way to the SSL page; TLS only said as such.
    for (const [n, key] of [[4, 'dbList.connect.noSiteTls'], [2, 'dbList.connect.noSite'], [9, 'dbList.connect.noSite']]) {
        await openRow(page, n);
        const state = ROWS[n].cert ? ROWS[n].cert.state : 'unknown';
        check(ROWS[n].user + ': no site, its state and "' + key.split('.').pop() + '", a link to the SSL page',
            !(await page.isVisible('#connectSite')) && await page.isVisible('#connectNoSite')
            && (await page.textContent('#connectNoSiteText')) === tr(lang, key)
            && (await page.textContent('#connectState')) === tr(lang, 'dbList.cert.long.' + state, { date: day(lang, (ROWS[n].cert || {}).until) })
            && await page.getAttribute('#connectNoSite a', 'href') === '/mysql_ssl'
            && (await page.textContent('#connectModalTitle')).trim() === tr(lang, 'dbList.connect.titleNoSite', { user: ROWS[n].user }));
        await closeDialog(page);
    }

    // Narrow screen: the lines wrap, nothing scrolls sideways.
    await page.setViewportSize({ width: 320, height: 700 });
    await openRow(page, 0);
    check('at 320 px the dialog does not scroll sideways', await page.evaluate(() => {
        const body = document.querySelector('#connectModal .modal-body');
        return body.scrollWidth <= body.clientWidth + 1 && document.documentElement.scrollWidth <= window.innerWidth + 1;
    }));
    await closeDialog(page);

    // MySQL's accounts made outside the panel that do not open only with their own certificate (MYSQL-ACCOUNT-CERTS.md 3.1):
    // how many, said above the list, with the way to the SSL page where they are bound; none, refused or not read: nothing.
    await page.setViewportSize({ width: 1366, height: 900 });
    const notice = async () => [await page.isVisible('#handNotice'), (await page.textContent('#handNoticeText')).trim(),
        await page.getAttribute('#handNotice a', 'href'), (await page.textContent('#handNotice a')).trim()];
    check('no account made outside the panel: no notice, asked with the page\'s token', !(await notice())[0] && HAND_ASKED.length >= 1
        && HAND_ASKED.every(t => t === 'csrf-test'));
    const plural = (n) => tr(lang, 'dbList.hand.notice.' + (n === 1 ? 'one' : 'other'), { n: n });
    // A bound one changed by hand since (open again) is the SSL page's to say: never counted here as not bound.
    HAND = { status: 200, body: { success: true, accounts: [hand('app_reader', 'any', false), hand('legacy', 'none', false), hand('backup', 'own', true),
        hand('tidy', 'own', false), hand('etl', 'tls', false), hand('changed', 'any', true)] } };
    await page.evaluate(() => loadHandNotice());
    let said = await notice();
    check('three not opening only with their own certificate: "' + said[1] + '", the way to the SSL page', said[0] && said[1] === plural(3)
        && said[2] === '/mysql_ssl#hand-accounts' && said[3] === tr(lang, 'dbList.connect.toSsl'));
    HAND = { status: 200, body: { success: true, accounts: [hand('app_reader', 'any', false), hand('backup', 'own', true)] } };
    await page.evaluate(() => loadHandNotice());
    check('  one: the singular', (await notice())[1] === plural(1));
    HAND = { status: 200, body: { success: true, accounts: [hand('backup', 'own', true), hand('tidy', 'own', false)] } };
    await page.evaluate(() => loadHandNotice());
    check('  all bound or with their own certificate: no notice', !(await notice())[0]);
    // Refused or not read after a notice was shown: gone, never a count of before.
    const oneOpen = { status: 200, body: { success: true, accounts: [hand('app_reader', 'any', false)] } };
    HAND = oneOpen;
    await page.evaluate(() => loadHandNotice());
    const wasShown = (await notice())[0];
    HAND = { status: 403, body: { success: false, error: 'Forbidden' } };
    await page.evaluate(() => loadHandNotice());
    check('  the services\' view not given (403): the notice shown before gone, nothing said', wasShown && !(await notice())[0]);
    HAND = oneOpen;
    await page.evaluate(() => loadHandNotice());
    HAND = { status: 503, body: { success: false, error: tr(lang, 'server.mysqlSsl.hand.unread') } };
    await page.evaluate(() => loadHandNotice());
    check('  not read (503): the notice gone', !(await notice())[0]);
    HAND = { status: 200, body: { success: true, accounts: [] } };

    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    await ctx.close();
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    for (const lang of ['en', 'it']) await round(browser, lang);
    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
