// The "Empty database" page in Chromium: choosing the database, the confirmation text, the request
// to /api/truncate_database and the console with the counts per type, in the page's language. The
// server is simulated: it serves the page as the panel completes it (PageGenerator) and answers like
// EmptyDatabase, which EmptyDatabaseTest tests for real: emptied, partly emptied, refused.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/empty-database-browser-test.js $D
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
const BASE = 'http://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

// The page's texts, read by key from the language files the pages are built from.
const LANG = {
    en: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8')),
    it: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8')),
};
/** A text with its values: {name} becomes values.name, like t() in the page. */
function fill(text, values) {
    return text.replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) =>
        Object.prototype.hasOwnProperty.call(values, name) ? String(values[name]) : all);
}
/** The console lines the page writes: emptied, objects deleted, one line per type, an error. */
const emptied = l => LANG[l]['truncate.done'];
const dropped = (l, n) => fill(LANG[l]['truncate.dropped'], { n });
const countLine = (l, kind, n) => '  - ' + fill(LANG[l]['truncate.count.' + kind], { n });
const errorLine = (l, message) => fill(LANG[l]['truncate.error'], { message });
/** The part of a text before its first {value}. */
const prefixOf = text => text.split('{')[0];

let lang = 'en';
const requests = [];
let reply = { status: 200, body: {} };

async function serve(route) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === '/truncate-database') {
        // PageGenerator writes the Italian page as name.html and the English one as name.en.html.
        const f = path.join(pages, 'truncatedatabase' + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p === '/api/sql/databases') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true,
            users: [{ database: 'db_shop', username: 'u_shop', description: 'Shop' }] }) });
    }
    if (p === '/api/truncate_database') {
        requests.push({ body: JSON.parse(req.postData() || '{}'), token: req.headers()['x-csrf-token'] });
        return route.fulfill({ status: reply.status, contentType: 'application/json', body: JSON.stringify(reply.body) });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{"success":false}' });
}

/** The console lines: [class, text without the time]. */
async function lines(page) {
    return page.$$eval('#consoleOutput span', s => s.map(x => [x.className, x.textContent.replace(/^\[[^\]]*\] /, '')]));
}

/** Picks db_shop, types the text and presses the button; returns the new console lines. */
async function empty(page, text) {
    await page.waitForSelector('#databaseSelect option[value="db_shop"]', { state: 'attached' });
    await page.selectOption('#databaseSelect', 'db_shop');
    await page.fill('#confirmInput', text);
    const before = (await lines(page)).length;
    const n = requests.length;
    await page.click('#truncateBtn');
    await page.waitForFunction(() => !document.getElementById('truncateBtn').disabled
        || document.getElementById('databaseSelect').value === '');
    await page.waitForTimeout(100);
    check('a single request', requests.length === n + 1);
    return (await lines(page)).slice(before);
}

// The phrase is the same in both languages, not a translated text: EmptyDatabase.confirmation()
// checks it on the server.
const CONFIRMATION = 'EMPTY DATABASE db_shop OF USER u_shop';
const COUNTS = { events_dropped: 1, triggers_dropped: 0, views_dropped: 0, procedures_dropped: 0, functions_dropped: 0, tables_dropped: 2, total_dropped: 3 };

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    const ctx = await browser.newContext({ viewport: { width: 1366, height: 900 } });
    await ctx.route('**/*', serve);
    const page = await ctx.newPage();
    // The pages served with the strict policy (strict-policy.js): every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    const errors = [];
    page.on('pageerror', e => errors.push(String(e)));
    page.on('console', m => { if (m.type() === 'error' && !m.text().includes('Failed to load resource')) errors.push(m.text()); });
    page.on('dialog', d => d.dismiss());

    console.log('\n== Confirmation ==');
    await page.goto(BASE + '/truncate-database');
    await page.waitForSelector('#databaseSelect option[value="db_shop"]', { state: 'attached' });
    await page.selectOption('#databaseSelect', 'db_shop');
    check('the text to type: ' + await page.textContent('#confirmTextDisplay'), await page.textContent('#confirmTextDisplay') === CONFIRMATION);
    await page.fill('#confirmInput', CONFIRMATION.toLowerCase());
    check('typed in lower case, the button stays disabled', await page.isDisabled('#truncateBtn'));
    await page.fill('#confirmInput', CONFIRMATION);
    check('typed exactly, the button is enabled', !(await page.isDisabled('#truncateBtn')));

    console.log('\n== Emptied ==');
    reply = { status: 200, body: Object.assign({ success: true }, COUNTS) };
    let added = await empty(page, CONFIRMATION);
    const r = requests[requests.length - 1];
    check('the request: database and text, the CSRF token in its header and not in the body', r.body.database === 'db_shop'
        && r.body.confirm_text === CONFIRMATION && r.token === 'csrf-test' && !('csrf_token' in r.body));
    let texts = added.map(x => x[1]);
    check('the console: emptied, total, events and tables', texts.includes(emptied('en')) && texts.includes(dropped('en', 3))
        && texts.includes(countLine('en', 'events', 1)) && texts.includes(countLine('en', 'tables', 2)));
    // The name of each type, the text before the ':' (Triggers, Views, Stored procedures, Stored functions).
    const zeroTypes = ['triggers', 'views', 'procedures', 'functions'].map(k => LANG.en['truncate.count.' + k].split(':')[0]);
    check('the types at zero are not listed', !texts.some(t => zeroTypes.some(name => t.includes(name))));
    check('the form is empty again', await page.inputValue('#databaseSelect') === '' && await page.isHidden('#confirmZone'));

    console.log('\n== Partly emptied ==');
    const error = 'One object could not be deleted: TABLE `locked` (MySQL error 1205, SQLSTATE HY000)';
    reply = { status: 502, body: Object.assign({ success: false, error: error }, COUNTS, { events_dropped: 0, total_dropped: 2 }) };
    added = await empty(page, CONFIRMATION);
    texts = added.map(x => x[1]);
    check('the server error, in red', added.some(x => x[0] === 'error' && x[1] === errorLine('en', error)));
    check('and what was deleted anyway, as a warning', added.some(x => x[0] === 'warning' && x[1] === dropped('en', 2))
        && texts.includes(countLine('en', 'tables', 2)) && !texts.includes(emptied('en')));
    check('the button is enabled again and the choice stays', !(await page.isDisabled('#truncateBtn')) && await page.inputValue('#databaseSelect') === 'db_shop');

    console.log('\n== Refused ==');
    reply = { status: 403, body: { success: false, error: 'Invalid security token: reload the page. <img src=x onerror="window.__xss=1">' } };
    added = await empty(page, CONFIRMATION);
    const red = added.filter(x => x[0] === 'error');
    check('only the error, no counts', red.length === 1 && red[0][1].startsWith(errorLine('en', 'Invalid security token'))
        && !added.some(x => x[1].startsWith(prefixOf(LANG.en['truncate.dropped']))));
    check('a message with HTML in it stays text', await page.evaluate(() => window.__xss === undefined && !document.querySelector('#consoleOutput img')));

    console.log('\n== In Italian ==');
    lang = 'it';
    await page.goto(BASE + '/truncate-database');
    reply = { status: 200, body: Object.assign({ success: true }, COUNTS) };
    texts = (await empty(page, CONFIRMATION)).map(x => x[1]);
    check('the console in Italian: ' + texts.filter(t => t.startsWith('  -') || t.startsWith(prefixOf(LANG.it['truncate.dropped']))).join(' | '),
        texts.includes(emptied('it')) && texts.includes(dropped('it', 3)) && texts.includes(countLine('it', 'events', 1))
        && texts.includes(countLine('it', 'tables', 2)));

    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
