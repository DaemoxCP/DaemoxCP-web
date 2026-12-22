// The console of the "Import SQL" page in Chromium: how it colours the lines of an import, in English and in Italian.
// The server gives the level of each line it writes (consoleLevels next to consoleLog, SqlImportJob): the page colours
// the panel's lines by that level and never by their words, which are in the panel's language; it reads the words
// ERROR and WARNING (in any case) only in the lines of mysql and pv ("output"), which are theirs and in English. Until
// 25/11/2026 the page looked for four Italian words and their English ones in every line: in English "IMPORT COMPLETED"
// was not green, a file called error-notes.sql made its own "File:" line red, and mysql's "[Warning]" was not seen.
// Then, from 26/11/2026: an import whose statements mysql refused on the way (it goes past them with --force and
// exits 0) ends yellow, "completed with errors", not green; the names that come from the folder (files, databases,
// the history) stay text and choosing a file sends exactly its path; a file is a button, chosen with the keyboard too;
// the history says the states in the page's language; and the export page's file names stay text as well.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/sql-import-browser-test.js $D
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
const BASE = 'http://panel.test';
let failures = 0;
function check(what, ok, detail) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what + (ok || !detail ? '' : '\n           ' + detail));
    if (!ok) failures++;
}

// The texts the server writes, read by key from the language files.
const LANG = {
    en: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8')),
    it: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8')),
};
function fill(text, values) {
    return text.replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) =>
        Object.prototype.hasOwnProperty.call(values, name) ? String(values[name]) : all);
}

const XSS = '<img src=x onerror="window.__xss=1">';

/**
 * An import as SqlImportJob writes it: {level, text, colour expected in the page}. The colour is '' for a line
 * without a class; a blank line is not shown.
 */
function importLines(l) {
    const tr = (k, v) => fill(LANG[l][k], v || {});
    return [
        ['info', '=== ' + tr('server.w.sql.importStart') + ' ===', 'info'],
        ['', 'File: /home/panel/sql/error-notes.sql', ''],
        ['', tr('server.sqlImport.log.user', { user: 'u_shop' }), ''],
        ['warning', tr('server.sqlImport.log.noPv'), 'warning'],
        ['output', 'ERROR 1064 (42000) at line 3: You have an error in your SQL syntax', 'error'],
        ['output', 'mysql: [Warning] Using a password on the command line interface can be insecure.', 'warning'],
        ['output', 'Query OK, 1 row affected', ''],
        ['output', 'Query OK, 0 rows affected, 1 warning (0.00 sec)', 'warning'],
        ['output', XSS, ''],
        ['', '', null],
        ['success', tr('server.w.runImport.1'), 'success'],
        ['success', tr('server.w.runImport.2'), 'success'],
        ['error', tr('server.sqlImport.log.error', { code: 1 }), 'error'],
        ['error', tr('server.w.runImport.3', { message: 'Broken pipe' }), 'error'],
        ['', tr('server.w.sql.duration', { d: '1s' }), ''],
    ];
}

let lang = 'en';
let job = null;
/** The files in the folder, the history, and the requests that started an import. */
const NOTES = { name: 'error-notes.sql', sizeHuman: '1.0 KB', lastModified: Date.UTC(2026, 10, 25, 9, 0) };
let files = [NOTES];
let history = [];
const started = [];
let exported = [];

async function serve(route) {
    const req = route.request();
    const u = new URL(req.url()), p = u.pathname;
    const json = body => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
    if (p === '/sql-import' || p === '/sql-export') {
        // PageGenerator writes the Italian page as name.html and the English one as name.en.html.
        const f = path.join(pages, p.slice(1).replace('-', '') + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p === '/api/sql/files') return json({ success: true, directory: '/home/panel/sql', files });
    if (p === '/api/sql/export/files') return json({ success: true, directory: '/home/panel/sql_exports', files: exported });
    if (p === '/api/sql/databases') return json({ success: true, users: [{ database: 'db_shop', username: 'u_shop', description: 'Shop' }] });
    if (p === '/api/sql/import/start') { started.push(JSON.parse(req.postData() || '{}')); return json({ success: true, jobId: 'job-1' }); }
    if (p === '/api/sql/import/status') return u.searchParams.get('jobId') ? json({ success: true, job }) : json({ success: true, jobs: history });
    return json({ success: false });
}

/** The job the status answers with: consoleLog and consoleLevels as SqlImportJob.toJson() writes them. */
function jobOf(lines, withLevels) {
    const j = { status: 'completed', progressPercent: 100, bytesProcessedHuman: '1.0 KB', fileSizeHuman: '1.0 KB',
        elapsedSeconds: 1, errorMessage: '', consoleLog: lines.map(x => x[1] + '\n').join('') };
    if (withLevels) j.consoleLevels = lines.map(x => x[0]);
    return j;
}

/** What the console shows of the server's log: [class, text] per line; the page's own lines (with the time) left out. */
async function shown(page) {
    return page.evaluate(() => {
        const out = [];
        for (const n of document.getElementById('consoleOutput').childNodes) {
            if (n.nodeType === 1) out.push([n.className, n.textContent]);
            else for (const t of n.textContent.split('\n')) if (t.trim()) out.push(['', t]);
        }
        return out.filter(x => !/^\[\d/.test(x[1]));
    });
}

/** An import from the page; the job's outcome is completed unless one is given. */
async function run(page, lines, withLevels, outcome) {
    job = Object.assign(jobOf(lines, withLevels), outcome || {});
    await page.goto(BASE + '/sql-import');
    await page.waitForSelector('.file-card');
    await page.waitForSelector('#databaseSelect option[value="db_shop"]', { state: 'attached' });
    await page.click('.file-card');
    await page.selectOption('#databaseSelect', 'db_shop');
    await page.click('#btnStartImport');
    await page.waitForFunction(() => /\b(bg-success|bg-danger|text-bg-warning)\b/.test(document.getElementById('statusBadge').className));
    return shown(page);
}

/** The page's own console lines (with the time in front): [class, text without the time]. */
async function ownLines(page) {
    return page.$$eval('#consoleOutput span', s => s.map(x => [x.className, x.textContent]).filter(x => /^\[\d/.test(x[1]))
        .map(x => [x[0], x[1].replace(/^\[[^\]]*\] /, '')]));
}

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

    for (const l of ['en', 'it']) {
        console.log('\n== The console, ' + (l === 'en' ? 'in English' : 'in Italian') + ' ==');
        lang = l;
        const lines = importLines(l);
        const got = await run(page, lines, true);
        const want = lines.filter(x => x[2] !== null).map(x => [x[2], x[1]]);
        check('every line of the server is shown, in order, without the blank one: ' + got.length + '/' + want.length,
            got.length === want.length && got.every((g, i) => g[1] === want[i][1]),
            JSON.stringify(got.map(g => g[1])));
        for (let i = 0; i < want.length && i < got.length; i++)
            check((want[i][0] || 'plain') + ': ' + want[i][1].slice(0, 70), got[i][0] === want[i][0], 'shown as "' + got[i][0] + '"');
        check('a line with HTML in it stays text', await page.evaluate(() => window.__xss === undefined && !document.querySelector('#consoleOutput img')));
    }

    console.log('\n== A level the page does not know ==');
    lang = 'en';
    const odd = [['onmouseover=alert(1)', 'a line with a strange level', '']];
    const got = await run(page, odd, true);
    check('no class from the server ends up in the page: shown plain', got.length === 1 && got[0][0] === '' && got[0][1] === odd[0][1]);

    console.log('\n== A job without levels ==');
    // A page left open across an update of the panel, or an older server: the lines show, plain.
    const plain = importLines('en');
    const noLevels = await run(page, plain, false);
    check('all the lines show, none coloured', noLevels.length === plain.filter(x => x[2] !== null).length && noLevels.every(x => x[0] === ''));

    for (const l of ['en', 'it']) {
        console.log('\n== Statements refused on the way, ' + (l === 'en' ? 'in English' : 'in Italian') + ' ==');
        // mysql --force goes past them and exits 0: the server says completed_with_errors and how many
        lang = l;
        await run(page, importLines(l), true, { status: 'completed_with_errors', sqlErrors: 2, errorMessage: 'two' });
        const badge = await page.$eval('#statusBadge', b => [b.className, b.textContent]);
        check('the badge: ' + badge[1], badge[1] === LANG[l]['sqlImport.completedWithErrors'] && /text-bg-warning/.test(badge[0]));
        check('the box is yellow, not green', await page.$eval('#importStatus', b => b.classList.contains('warning') && !b.classList.contains('completed')));
        const own = await ownLines(page);
        const last = own[own.length - 1] || ['', ''];
        check('the last line says it, as a warning: ' + last[1], last[0] === 'warning' && last[1] === fill(LANG[l]['sqlImport.doneWithErrors.other'], { n: 2 }));
    }

    console.log('\n== Names from the folder ==');
    // A name is whatever was put in the folder: it must stay text, and choosing it must send exactly that name (the
    // server takes a file of the imports' folder by its name, never a path: PAGES-SHAPE.md section 3).
    lang = 'en';
    const TRICKY = { name: "x'); window.__xss=2; ('" + XSS + '.sql', sizeHuman: XSS, lastModified: '<b>today</b>' };
    files = [TRICKY, NOTES];
    await page.goto(BASE + '/sql-import');
    await page.waitForSelector('.file-card');
    check('the names are shown as text', await page.$eval('.file-card', c => c.textContent.includes('<img src=x onerror') && c.textContent.includes('<b>today</b>')));
    check('a file\'s date in the panel\'s language, from the server\'s milliseconds (' + await page.$$eval('.file-card', c => c[1].textContent.replace(/\s+/g, ' ').trim()) + ')',
        await page.$$eval('.file-card', c => c[1].textContent.includes('Nov 25, 2026')));
    check('and nothing of them became HTML', await page.evaluate(() => !document.querySelector('#filesList img') && !document.querySelector('#filesList b')
        && window.__xss === undefined));
    check('every file is a button, not pressed', await page.$$eval('.file-card', b => b.length === 2 && b.every(x => x.tagName === 'BUTTON' && x.getAttribute('aria-pressed') === 'false')));
    await page.focus('.file-card');
    await page.keyboard.press('Enter');
    check('chosen with the keyboard: pressed, and the only one', await page.$$eval('.file-card', b => b[0].getAttribute('aria-pressed') === 'true'
        && b[0].classList.contains('selected') && b[1].getAttribute('aria-pressed') === 'false'));
    await page.waitForSelector('#databaseSelect option[value="db_shop"]', { state: 'attached' });
    await page.selectOption('#databaseSelect', 'db_shop');
    job = jobOf([['', 'done']], true);
    await page.click('#btnStartImport');
    await page.waitForFunction(() => /bg-success/.test(document.getElementById('statusBadge').className));
    check('the name sent is the one in the folder, quotes and all', started[started.length - 1].sqlFile === TRICKY.name);
    check('no script ran from a name', await page.evaluate(() => window.__xss === undefined));
    files = [NOTES];

    console.log('\n== The history ==');
    history = [
        { status: 'completed_with_errors', sqlFile: '/home/panel/sql/' + XSS + '.sql', database: '<b>db</b>', startTime: 3, endTime: 4 },
        { status: 'cancelled', sqlFile: '/home/panel/sql/a.sql', database: 'db_shop', startTime: 2, endTime: 3 },
        { status: '<i>odd</i>', sqlFile: '', database: '', startTime: 1, endTime: 0 }];
    for (const l of ['en', 'it']) {
        lang = l;
        await page.goto(BASE + '/sql-import');
        await page.waitForFunction(() => document.querySelectorAll('#jobHistoryBody tr').length === 3);
        const rows = await page.$$eval('#jobHistoryBody tr', r => r.map(x => [...x.querySelectorAll('td')].map(td => td.textContent.trim())));
        check(l + ': the states in the page\'s language: ' + rows.map(r => r[2]).join(' | '),
            rows[0][2] === LANG[l]['sqlImport.completedWithErrors'] && rows[1][2] === LANG[l]['sqlImport.cancelled'] && rows[2][2] === '<i>odd</i>');
        check(l + ': file and database names as text', rows[0][0] === XSS + '.sql' && rows[0][1] === '<b>db</b>');
        check(l + ': nothing of them became HTML', await page.evaluate(() => !document.querySelector('#jobHistoryBody img, #jobHistoryBody b, #jobHistoryBody i')
            && window.__xss === undefined));
    }
    history = [];

    console.log('\n== The export page ==');
    lang = 'en';
    exported = [{ name: XSS + '.sql', sizeHuman: '<b>2 KB</b>', modified: '<i>now</i>' }];
    await page.goto(BASE + '/sql-export');
    await page.waitForSelector('#exportedFilesList .file-card, .file-card');
    check('the exported files\' names are text', await page.evaluate(() => {
        const c = document.querySelector('.file-card');
        return c.textContent.includes('<img src=x onerror') && c.textContent.includes('<b>2 KB</b>') && !c.querySelector('img, b, i:not(.fas)')
            && window.__xss === undefined;
    }));

    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
