// The PHP configuration page in Chromium, in English and in Italian, with /php_config_api simulated.
// The values that come from the server (security checks, backup names, the reason OPcache is off)
// carry HTML: they must stay text. They used to go into innerHTML as they were, and the backup
// name inside an onclick too.
// In the pages' shape (PAGES-SHAPE.md section 13): every change sent with the session's token in its header and never in
// its body; a refused reload, a php.ini that could not be checked (nothing saved), a save whose PHP-FPM did not start
// again and an extension refused each said with the server's sentence; the outcome of an installation kept when the list
// is drawn again; "Logout" one request. With the script of before five of these fail.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/php-config-browser-test.js $D
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
// The texts the page shows, read by key from the panel's own language files, in both languages the test opens.
const IT = JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8'));
const EN = JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8'));
const extensionHeader = l => [l['php.ext.col.extension'], l['php.ext.col.category'], l['php.ext.col.package'], l['php.ext.col.status']].join('|');
const extensionTexts = l => ['php.ext.cat.essential', 'php.ext.cat.recommended', 'php.ext.loaded', 'php.ext.missing', 'php.ext.essentialOk', 'php.ext.install'].map(k => l[k]);
// "OPcache is not active: {reason}": the part before the reason
const opcacheOff = l => l['php.opcache.off'].split('{reason}')[0];
const BASE = 'http://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

let lang = 'en';
const FILE = 'php.ini.backup.1"><img src=x onerror="window.__xss=2">';
// What /php_config_api answers for each action. The category codes (`essential`, `recommended`) are
// the server's own (SSLWebServer): the page turns them into text.
const API = {
    info: { version: '8.3.12', fpm_running: true },
    fpm_status: { status: { process_count: 5, memory_mb: 120.5 } },
    get_params: { params: { memory_limit: '256M', display_errors: 'Off' } },
    extensions: { phpPrefix: 'php83', managed: [
        { ext: 'mbstring', category: 'essential', pkg: 'php83-mbstring', loaded: true, installed: true },
        { ext: 'intl', category: 'recommended', pkg: 'php83-intl', loaded: false, installed: false } ] },
    security_check: { checks: [{ setting: 'display_errors', current_value: '<b id="injected">On</b>', severity: 'high',
        message: '<img src=x onerror="window.__xss=1"> warning' }] },
    backups: { backups: [{ file: FILE, type: 'ini', modified: 1790000000000, size: 2048 }] },
    opcache: { opcache: { enabled: false, reason: '<img src=x onerror="window.__xss=3">' } },
    error_log: { log: [] },
    // php.ini as the server reads it: since MAIL-PARITY.md stage 6 an editor never read is never checked or saved.
    get_ini: { content: '[PHP]\nmemory_limit = 256M\n' },
};
// The changes the page sent (action, the X-CSRF-Token header, whether the body carried a token), and the answers the
// test gives each action: [status, body]. An action not in REPLY gets 200 {"success":false}.
const POSTS = [];
const REPLY = {};
let logouts = 0;

async function serve(route) {
    const req = route.request();
    const u = new URL(req.url());
    const p = u.pathname;
    if (p === '/php-config') {
        // PageGenerator writes the Italian page as name.html and the English one as name.en.html.
        const f = path.join(pages, 'phpconfig' + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/') || p.startsWith('/cm/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p === '/php_config_api' && req.method() === 'GET') {
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(API[u.searchParams.get('action')] || {}) });
    }
    if (p === '/logout') logouts++;
    if (p === '/php_config_api' && req.method() === 'POST') {
        const sent = JSON.parse(req.postData() || '{}');
        POSTS.push([sent.action, req.headers()['x-csrf-token'] || '', 'csrf_token' in sent]);
        const answer = REPLY[sent.action];
        if (answer) return route.fulfill({ status: answer[0], contentType: 'application/json; charset=utf-8', body: JSON.stringify(answer[1]) });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{"success":false}' });
}

async function clean(page) {
    return page.evaluate(() => window.__xss === undefined && !document.querySelector('img[src="x"]') && !document.getElementById('injected'));
}

async function openTab(page, id) {
    await page.click('button[data-bs-target="#' + id + '"]');
    await page.waitForSelector('#' + id + '.active.show');
    await page.waitForTimeout(300);
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    const ctx = await browser.newContext({ viewport: { width: 1366, height: 900 } });
    await ctx.route('**/*', serve);
    const page = await ctx.newPage();
    // The page served with the strict policy (strict-policy.js): every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    let errors = [];
    page.on('pageerror', e => errors.push(String(e)));
    page.on('console', m => { if (m.type() === 'error' && !m.text().includes('Failed to load resource')) errors.push(m.text()); });

    console.log('\n== In English ==');
    await page.goto(BASE + '/php-config');
    await page.waitForFunction(() => document.getElementById('phpFpmStatus').textContent !== '-');
    check('PHP-FPM status: ' + await page.textContent('#phpFpmStatus'), await page.textContent('#phpFpmStatus') === EN['php.fpmRunning']);
    // A figure, not a warning: a yellow badge carries the warning sign (frame.css), and 120 MB is no problem (21/12/2026).
    await page.waitForFunction(() => document.getElementById('fpmMemory').textContent !== '-');
    const memory = await page.$eval('#fpmMemory', e => [e.textContent, e.className]);
    check('the memory as a figure, never as a warning (' + memory.join(' | ') + ')', memory[0] === '120.5 MB' && !/warning|danger/.test(memory[1]));
    check('the page title', (await page.title()) === EN['nav.php'] + ' - ' + EN['brand.name']);
    await page.waitForSelector('#extensionsList table', { state: 'attached' });
    const head = await page.$$eval('#extensionsList thead th', t => t.map(x => x.textContent));
    check('extensions: ' + head.join(', '), head.slice(0, 4).join('|') === extensionHeader(EN));
    const ext = await page.textContent('#extensionsList');
    check('categories, states and buttons in the page language', extensionTexts(EN).every(text => ext.includes(text)));

    await openTab(page, 'security');
    check('security check: the server value and message as text', (await page.textContent('#securityContent')).includes('<img src=x')
        && (await page.textContent('#securityContent')).includes('<b id="injected">On</b>'));
    check('no element and no script from the server values', await clean(page));

    await openTab(page, 'backups');
    check('the backup name as text', (await page.textContent('#backupsContent')).includes(FILE));
    await page.click('#backupsContent button[data-type="ini"]');
    await page.waitForSelector('#restoreModal.show');
    check('Restore: the dialog shows the whole file name', await page.textContent('#restoreFileName') === FILE);
    check('no script from the file name, not even on click', await clean(page));
    await page.click('#restoreModal .btn-secondary');
    await page.waitForSelector('#restoreModal', { state: 'hidden' });

    await openTab(page, 'opcache');
    check('OPcache off: the reason as text', (await page.textContent('#opcacheContent')).startsWith(opcacheOff(EN) + '<img'));
    check('no script from the reason', await clean(page));
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);

    console.log('\n== In Italian ==');
    lang = 'it';
    errors = [];
    await page.goto(BASE + '/php-config');
    await page.waitForFunction(() => document.getElementById('phpFpmStatus').textContent !== '-');
    check('PHP-FPM status: ' + await page.textContent('#phpFpmStatus'), await page.textContent('#phpFpmStatus') === IT['php.fpmRunning']);
    await page.waitForSelector('#extensionsList table', { state: 'attached' });
    const headIt = await page.$$eval('#extensionsList thead th', t => t.map(x => x.textContent));
    check('extensions: ' + headIt.join(', '), headIt.slice(0, 4).join('|') === extensionHeader(IT));
    const extIt = await page.textContent('#extensionsList');
    check('categories, states and buttons in Italian', extensionTexts(IT).every(text => extIt.includes(text)));
    await openTab(page, 'opcache');
    check('OPcache off: ' + (await page.textContent('#opcacheContent')).slice(0, 24), (await page.textContent('#opcacheContent')).startsWith(opcacheOff(IT) + '<img'));
    check('no script from the reason', await clean(page));
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);

    console.log("\n== The pages' shape: the token in its header, a refusal said by its status, as text ==");
    errors = [];
    POSTS.length = 0;
    const notices = () => page.evaluate(() => (document.getElementById('panelNotices') || document.createElement('div')).textContent);
    const noticeWith = text => page.waitForFunction(t => (document.getElementById('panelNotices') || document.createElement('div')).textContent.includes(t), text, { timeout: 5000 });
    REPLY.reload_fpm = [500, { success: false, error: '<b id="injected">Not reloaded</b>' }];
    await page.$eval('#btnReloadPhp', b => b.click());
    await noticeWith('Not reloaded').catch(() => {});
    check('a refused reload (500): its own sentence on the page, as text', (await notices()).includes('<b id="injected">Not reloaded</b>') && await clean(page));

    // php.ini's tab opened first, as the administrator does: its Save is there, and saves only what was read.
    await openTab(page, 'phpini');
    await page.waitForFunction(() => typeof phpIniEditor !== 'undefined' && phpIniEditor && phpIniEditor.getValue().includes('memory_limit'));
    REPLY.validate = [413, { success: false, error: 'Too big to be checked' }];
    await page.$eval('#btnSaveIni', b => b.click());
    await page.waitForSelector('#panelAskModal.show');
    await page.$eval('#panelAskGo', b => b.click());
    await noticeWith('Too big to be checked').catch(() => {});
    check('a php.ini that could not be checked (413): said as such, not as a syntax error, nothing saved',
        (await notices()).includes('Too big to be checked') && !(await notices()).includes(IT['php.syntaxErrorFix'])
        && !POSTS.some(x => x[0] === 'save_ini'));
    await page.waitForFunction(() => !document.querySelector('#panelAskModal.show'));

    REPLY.validate = [200, { success: true, valid: true }];
    REPLY.save_ini = [500, { success: false, error: IT['server.php.savedNotRestarted'] }];
    await page.$eval('#btnSaveIni', b => b.click());
    await page.waitForSelector('#panelAskModal.show');
    await page.$eval('#panelAskGo', b => b.click());
    await noticeWith(IT['server.php.savedNotRestarted']).catch(() => {});
    check('saved but PHP-FPM not started again (500): said so, not "saved and restarted"', (await notices()).includes(IT['server.php.savedNotRestarted'])
        && POSTS.some(x => x[0] === 'save_ini'));
    await page.waitForFunction(() => !document.querySelector('#panelAskModal.show'));

    REPLY.install_extension = [409, { success: false, error: 'Another job holds the turn' }];
    await page.$eval('#extensionsList button[data-action="installExt"]', b => b.click());
    await page.waitForFunction(() => document.getElementById('extInstallLog').textContent.includes('Another job holds the turn'), null, { timeout: 5000 }).catch(() => {});
    const extLog = await page.textContent('#extInstallLog');
    check('an extension refused (409): its sentence in the extension\'s card (' + extLog.trim().slice(0, 80) + ')', extLog.includes('Another job holds the turn'));

    // Done: the outcome stays on the card after the list is drawn again (until 06/12/2026 it went with the list).
    REPLY.install_extension = [200, { success: true, jobId: 'php-ext-1', async: true }];
    REPLY.install_extension_status = [200, { success: true, job: { status: 'completed', consoleLog: 'Installing php83-intl',
        result: { success: true, message: 'intl installed and loaded' } } }];
    await page.$eval('#extensionsList button[data-action="installExt"]', b => b.click());
    await page.waitForFunction(() => document.getElementById('extInstallLog').textContent.includes('intl installed and loaded'), null, { timeout: 8000 }).catch(() => {});
    await page.waitForTimeout(600);
    const doneLog = await page.textContent('#extInstallLog');
    check('an extension installed: its outcome and its log stay on the card, with the restart button (' + doneLog.trim().slice(0, 60) + ')',
        doneLog.includes('intl installed and loaded') && doneLog.includes('Installing php83-intl')
        && !!(await page.$('#extInstallLog button[data-action="restartFpmNow"]')));

    check('every change with the token in its header, none in its body (' + POSTS.map(x => x[0]).join(', ') + ')',
        POSTS.length >= 5 && POSTS.every(x => x[1] === 'csrf-test' && !x[2]));

    // OPcache on: its settings, and why its statistics are not shown (they were the panel's own php command's, born and
    // gone with it: 0 scripts, 0 hits, started that second).
    console.log("\n== OPcache on: php.ini's settings, no statistics ==");
    API.opcache = { opcache: { enabled: true, config: { memoryMb: 128, internedStringsMb: 8, maxFiles: 10000, validateTimestamps: true,
        revalidateSeconds: 2, jit: 'disable', jitBufferMb: 64 } } };
    await openTab(page, 'opcache');
    await page.$eval('#btnRefreshOpcache', b => b.click());
    await page.waitForFunction(() => document.getElementById('opcacheContent').textContent.includes('MB'), null, { timeout: 5000 }).catch(() => {});
    const opText = (await page.textContent('#opcacheContent')).replace(/\s+/g, ' ');
    const opRows = await page.$$eval('#opcacheContent tr', rows => rows.map(r => Array.from(r.cells).map(c => c.textContent.trim()).join('=')));
    check('the note, then the seven settings (' + opRows.join(', ') + ')', opText.includes(IT['php.opcache.statsNote']) && opRows.length === 7
        && opRows.includes(IT['php.opcache.memoryLimit'] + '=128 MB') && opRows.includes(IT['php.opcache.maxFiles'] + '=10000')
        && opRows.includes(IT['php.opcache.validateTimestamps'] + '=' + IT['common.yes'])
        && opRows.includes(IT['php.opcache.revalidate'] + '=' + IT['php.opcache.seconds'].replace('{n}', '2')) && opRows.includes(IT['php.opcache.jit'] + '=disable'));
    check('  no statistics: no hit rate, no cached scripts', !opText.includes('Hit Rate') && !opText.includes('Hits'));

    // The sites' folder not read (DaemoxCP Mail's pull request 354): where the sites' PHP runs is not known. Until
    // 18/12/2026 that was "no site on this server's PHP", and the step to finish the move switched its PHP-FPM off.
    console.log("\n== The sites' folder not read: said, no step offered, its counts - ==");
    API.versions = { success: true, versions: [{ version: '8.4', state: 'ready', freebsd: '15.0', php: '8.4.10', sites: ['a.example.net'] }],
        default: '8.4', sitesOnHost: null, sitesInJails: null, moved: false, hostPhp: '8.3', hostPhpState: {}, hostFpmOn: true,
        targets: [{ id: 'host', version: '8.3', host: true, default: false }, { id: '8.4', version: '8.4', host: false, default: true, sites: 2 }],
        preferred: 'host' };
    await page.evaluate(() => document.querySelector('[data-action="loadVersions"]').click());
    await page.waitForSelector('#phpSitesStep', { timeout: 5000 }).catch(() => {});
    const step = await page.evaluate(() => { const s = document.getElementById('phpSitesStep');
        return s ? [s.textContent, !!s.querySelector('[role="alert"]'), s.querySelectorAll('button').length] : ['', false, -1]; });
    check('the step: the notice, as an alert, and no button (' + step[0].trim().slice(0, 70) + ')',
        step[0].includes(IT['php.sites.notRead']) && step[1] && step[2] === 0);
    const options = await page.evaluate(() => Array.from(document.querySelectorAll('#phpTargetSelect option')).map(o => o.textContent));
    check('the chooser: the server\'s PHP with its sites "-", the jail with its 2 (' + options.join(' | ') + ')',
        options.length === 2 && options[0].endsWith(IT['php.target.sites'].replace('{n}', '-')) && options[1].endsWith(IT['php.target.sites'].replace('{n}', '2')));
    logouts = 0;
    await page.$eval('#logoutButton', b => b.click());
    await page.waitForTimeout(800);
    check('Logout: one request, not one per listener (' + logouts + ')', logouts === 1);
    const ownErrors = errors.filter(e => !e.startsWith('API Error:'));
    check('no JavaScript errors' + (ownErrors.length ? ': ' + ownErrors.join(' | ') : ''), ownErrors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);

    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
