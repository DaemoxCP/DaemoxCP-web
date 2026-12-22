// The pages that grew out of the Home of the web panel, in Chromium. Home: the Version column
// of the Services table, the "Other software" table and the package branch next to the versions,
// with the link to the Updates page. MySQL SSL: the TLS colors, which come from the state and
// not from the text. Updates: the "Package branch" tab (preview, branch name typed by
// hand, job followed to its outcome). The server is simulated: the real reads are tested by
// SoftwareVersionsTest and PkgBranchTest.
//
// The test loads the Italian pages: the texts it expects, and those the simulated server sends,
// are read by key from it.json, never written here.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/versions-branch-browser-test.js $D [screenshot-folder]
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const fs = require('fs');
const path = require('path');

const pagesDir = process.argv[2];
const shotsDir = process.argv[3];
const resourcesDir = path.join(__dirname, '..', 'src', 'main', 'resources');
const BASE = 'http://panel.test';
const IT = JSON.parse(fs.readFileSync(path.join(resourcesDir, 'lang', 'it.json'), 'utf8'));
// A text of the Italian page (or of the server, for the Italian page) by key, with its {values}
// filled in as t() does.
function tr(key, params) {
    if (!Object.prototype.hasOwnProperty.call(IT, key)) throw new Error('key missing from it.json: ' + key);
    return IT[key].replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) =>
        params && Object.prototype.hasOwnProperty.call(params, name) ? String(params[name]) : all);
}
// Like the page's tn(): key.one or key.other, with the number as {n}.
function trn(key, n, params) { return tr(key + (n === 1 ? '.one' : '.other'), Object.assign({ n: n }, params || {})); }
// The text of a key up to its first {value}.
function stem(key) { return tr(key).split('{')[0].trim(); }
// A CSS attribute selector with the exact value.
const attr = (name, value) => '[' + name + '=' + JSON.stringify(value) + ']';
let failedOnes = 0;
function isTrue(whatText, ok) {
    console.log((ok ? '  OK   ' : '  FAILED ') + whatText);
    if (!ok) failedOnes++;
}

const requestLog = [];
let branchNow = 'quarterly', rounds = 0, reads = 0;
// The MySQL TLS as /stats sends it: the text to show and the state the color comes from.
const TLS_YES = tr('server.mysqlSsl.state.enabled'), TLS_ENCRYPTED = tr('server.mysqlSsl.encrypted', { version: ' (TLSv1.3)' });
let tls = { sslEnabled: TLS_YES, sslState: 'enabled', panelConnection: TLS_ENCRYPTED, panelConnectionEncrypted: true,
    caCert: '/var/db/mysql/<img src=x onerror="window.injected=2">ca.pem', serverCert: '/var/db/mysql/server-cert.pem',
    cipher: 'TLS_AES_256_GCM_SHA384' };
const STATS = () => ({ success: true, services: { mysql: true, nginx: true, php: true, kafka: false },
    vhosts: 3, mysqlDatabases: 2, mysqlUsers: 2, mysqlSsl: tls });
const PHP_DETAIL = tr('server.versions.phpExtensions.other', { n: 18 }), DEBEZIUM_DETAIL = tr('server.versions.debeziumDetail');
const VERSIONS = () => ({
    success: true, readAt: '2026-10-03T14:00:05+02:00', branch: branchNow,
    services: {
        nginx: { key: 'nginx', name: 'nginx', role: tr('server.versions.role.nginx'), installed: true, version: '1.28.0', source: '/usr/local/sbin/nginx -v',
            package: 'nginx-1.28.0_3,3', restart: true,
            restartNote: tr('server.versions.restart.started', { name: 'nginx', started: '28/09/2026 08:15', installed: '02/10/2026 09:00' }) },
        php: { key: 'php', name: 'PHP-FPM', role: tr('server.versions.role.php'), installed: true, version: '8.4.13', package: 'php84-8.4.13', detail: PHP_DETAIL },
        mysql: { key: 'mysql', name: 'MySQL', role: tr('server.versions.role.mysql'), installed: true, version: '8.4.6', running: true, package: 'mysql84-server-8.4.6' },
    },
    other: [
        { key: 'freebsd', name: 'FreeBSD', role: tr('server.versions.role.freebsd'), installed: true, version: '15.0-RELEASE-p3' },
        { key: 'kafka', name: 'Kafka', role: tr('server.versions.role.kafka'), installed: true, version: '4.1.0', package: 'kafka-4.1.0' },
        { key: 'debezium', name: 'Debezium', role: tr('server.versions.role.debezium'), installed: true, version: '3.5.0.Final',
            detail: DEBEZIUM_DETAIL },
        { key: 'sqlite', name: 'SQLite', role: tr('server.versions.role.sqlite'), installed: true, version: '<img src=x onerror="window.injected=1">', running: true },
    ],
});
function branchState() {
    return { success: true, branch: branchNow, changeable: true, to: [branchNow === 'latest' ? 'quarterly' : 'latest'],
        explanation: tr(branchNow === 'latest' ? 'server.branch.explain.latest' : 'server.branch.explain.quarterly'),
        fingerprint: branchNow === 'latest' ? 'bbbbbbbbbbbbbbbb' : 'aaaaaaaaaaaaaaaa',
        file: '/usr/local/etc/pkg/repos/zz-panel-branch.conf', panelOwnedFile: branchNow === 'latest',
        repository: [
            { name: 'FreeBSD-ports', role: tr('server.branch.role.packages'), branch: branchNow, enabled: true, url: 'pkg+https://pkg.FreeBSD.org/FreeBSD:15:amd64/' + branchNow },
            { name: 'FreeBSD-ports-kmods', role: tr('server.branch.role.kmods'), branch: branchNow, enabled: true, url: 'pkg+https://pkg.FreeBSD.org/FreeBSD:15:amd64/kmods_' + branchNow + '_0' },
        ] };
}

const BRANCH_DONE = tr('server.branch.done', { branch: 'latest' });

function json(route, bodyPart) { return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(bodyPart) }); }

async function serveRoute(route) {
    const req = route.request();
    const url = new URL(req.url());
    const p = url.pathname;
    const PAGE_FILES = { '/home': 'home', '/updates': 'updates', '/mysql_ssl': 'mysqlssl' };
    if (PAGE_FILES[p]) {
        const html = fs.readFileSync(path.join(pagesDir, PAGE_FILES[p] + '.html'), 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(PAGE_FILES[p]), body: html });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pagesDir, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/') || p.startsWith('/cm/')) {
        const f = path.join(resourcesDir, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const mimeType = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: mimeType, body: fs.readFileSync(f) });
    }
    const bodyPart = req.postData() ? JSON.parse(req.postData()) : null;
    requestLog.push({ path: p, body: bodyPart, token: req.headers()['x-csrf-token'] });
    if (p === '/services_action') return json(route, { success: true });
    if (p === '/stats') return json(route, STATS());
    if (p === '/kafka_api') return json(route, { success: false });
    if (p !== '/system_api' || !bodyPart) return json(route, { success: true });
    switch (bodyPart.action) {
        case 'versions': reads++; return json(route, VERSIONS());
        case 'branch_status': return json(route, branchState());
        case 'branch_preview': return json(route, { success: true, possible: true, from: branchNow, to: bodyPart.to, fingerprint: branchState().fingerprint,
            file: '/usr/local/etc/pkg/repos/zz-panel-branch.conf',
            changes: [{ name: 'FreeBSD-ports', from: 'pkg+https://pkg.FreeBSD.org/FreeBSD:15:amd64/quarterly', to: 'pkg+https://pkg.FreeBSD.org/${ABI}/latest' }],
            warnings: [tr('server.branch.warn.noUpgrade', { branch: bodyPart.to })], content: '# Written by the panel\nFreeBSD-ports: { url: "pkg+https://pkg.FreeBSD.org/${ABI}/latest" }\n', howBack: '' });
        case 'branch_change': rounds = 0; return json(route, { success: true, jobId: 'sys-branch-1', async: true });
        case 'update_job_status':
            rounds++;
            if (rounds < 2) return json(route, { success: true, job: { status: 'running', consoleLog: '[12:00:00] ' + tr('server.branch.log.downloading', { branch: 'latest' }) + '\n' } });
            branchNow = 'latest';
            return json(route, { success: true, job: { status: 'completed', errorMessage: '', consoleLog: '[12:00:09] All repositories are up to date.\n',
                result: { message: BRANCH_DONE } } });
        default: return json(route, { success: true });
    }
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 900 } });
    await ctx.route('**/*', serveRoute);
    const page = await ctx.newPage();
    // The pages served with the strict policy (strict-policy.js): every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    const errorList = [];
    page.on('pageerror', e => errorList.push(String(e)));
    page.on('console', m => { if (m.type() === 'error') errorList.push(m.text()); });

    const SERVICES_TABLE = 'table' + attr('aria-label', tr('home.services.table'));
    console.log('\n== Services: the Version column ==');
    await page.goto(BASE + '/home');
    await page.waitForFunction(s => document.getElementById('versionsStatus').textContent.startsWith(s), stem('home.ver.readAt'));
    const ng = await page.textContent('#ver-nginx');
    isTrue('nginx 1.28.0, package, "needs a restart" with the note', ng.includes('1.28.0') && ng.includes(tr('home.ver.package', { pkg: 'nginx-1.28.0_3,3' }))
        && ng.includes(tr('home.ver.restartNeeded')) && ng.includes('28/09/2026 08:15'));
    isTrue('PHP-FPM with the extensions, MySQL running', (await page.textContent('#ver-php')).includes(PHP_DETAIL)
        && (await page.textContent('#ver-mysql')).includes(tr('home.ver.running')));
    const stateValue = await page.textContent('#versionsStatus');
    isTrue('summary with the branch: ' + stateValue, stateValue.includes(trn('home.ver.toRestart', 1)) && stateValue.includes(tr('home.ver.branch') + ' quarterly.')
        && await page.getAttribute('#versionsStatus a', 'href') === '/updates#branch');
    // The name of a button: the action, then the service ("Start NGINX").
    const named = (action, service) => 'button' + attr('aria-label', tr(action) + ' ' + service);
    isTrue('the buttons have a name: Start, Restart, Reload the configuration of, Stop NGINX',
        await page.locator(named('home.action.start', 'NGINX')).count() === 1 && await page.locator(named('home.action.restart', 'NGINX')).count() === 1
        && await page.locator(named('home.action.reload', 'NGINX')).count() === 1
        && await page.locator(named('home.action.stop', 'MySQL')).count() === 1);

    console.log('\n== Other software ==');
    const otherRows = await page.$$eval('#otherSoftwareRows tr', tr => tr.map(r => [...r.cells].map(c => c.textContent.trim())));
    isTrue('one row per program: ' + otherRows.map(r => r[0]).join(', '), otherRows.length === 4 && otherRows[1][0] === 'Kafka' && otherRows[2][0] === 'Debezium');
    isTrue('Debezium: the version and where it comes from', otherRows[2][2].includes('3.5.0.Final') && otherRows[2][2].includes(DEBEZIUM_DETAIL));
    isTrue('a version with HTML inside stays text', await page.locator('#otherSoftwareRows img').count() === 0
        && await page.evaluate(() => window.injected) === undefined);
    if (shotsDir) await page.locator(SERVICES_TABLE).screenshot({ path: path.join(shotsDir, 'web-services.png') });

    isTrue('the Home no longer has the MySQL TLS nor the branch: they have their own pages',
        await page.locator('#mysqlSslEnabled, #branch').count() === 0);

    console.log('\n== MySQL SSL: the color comes from the state, not from the text ==');
    await page.goto(BASE + '/mysql_ssl');
    await page.waitForFunction(() => document.querySelector('#mysqlSslEnabled .badge'));
    isTrue('TLS on: "yes" in green (it was yellow before)', await page.getAttribute('#mysqlSslEnabled .badge', 'class') === 'badge text-bg-success'
        && (await page.textContent('#mysqlSslEnabled')) === TLS_YES);
    isTrue('panel connection encrypted: green', await page.getAttribute('#mysqlPanelConnection .badge', 'class') === 'badge text-bg-success'
        && (await page.textContent('#mysqlPanelConnection')) === TLS_ENCRYPTED);
    isTrue('a path with HTML inside stays text', await page.locator('#mysqlCaCert img').count() === 0
        && (await page.textContent('#mysqlCaCert')).includes('<img') && await page.evaluate(() => window.injected) === undefined);
    if (shotsDir) await page.locator('table:has(#mysqlSslEnabled)').screenshot({ path: path.join(shotsDir, 'web-tls-green.png') });
    for (const [stateValue, textValue, colorName] of [['broken', tr('server.mysqlSsl.state.broken'), 'danger'], ['disabled', tr('server.mysqlSsl.state.disabled'), 'warning'],
                                          ['unknown', tr('server.mysqlSsl.notDetermined'), 'secondary'], ['new-state', TLS_YES, 'secondary']]) {
        tls = { ...tls, sslState: stateValue, sslEnabled: textValue };
        await page.evaluate(() => loadMysqlTls());
        // Each text differs from the previous one: when it changes, the badge has been redrawn.
        await page.waitForFunction(t => document.getElementById('mysqlSslEnabled').textContent === t, textValue);
        isTrue('state ' + stateValue + ' ("' + textValue + '"): ' + colorName, await page.getAttribute('#mysqlSslEnabled .badge', 'class') === 'badge text-bg-' + colorName);
    }
    tls = { ...tls, panelConnection: tr('server.mysqlSsl.plainLocal'), panelConnectionEncrypted: false };
    await page.evaluate(() => loadMysqlTls());
    await page.waitForFunction(t => document.getElementById('mysqlPanelConnection').textContent === t, tr('server.mysqlSsl.plainLocal'));
    isTrue('panel connection in clear: yellow, with the text readable', await page.getAttribute('#mysqlPanelConnection .badge', 'class') === 'badge text-bg-warning');

    console.log('\n== Updates: the package branch ==');
    await page.goto(BASE + '/updates#branch');
    await page.waitForSelector('#branch-body table');
    isTrue('the tab reads itself: quarterly', (await page.textContent('#branch-body')).includes(tr('updates.branch.from', { branch: 'quarterly' })));
    await page.locator('#branch-body button', { hasText: tr('updates.branch.switchTo', { branch: 'latest' }) }).first().click();
    await page.waitForSelector('#branch-confirm');
    isTrue('preview, and "Change branch" disabled until the branch is typed', (await page.textContent('#branch-preview')).includes('${ABI}/latest')
        && await page.isDisabled('#branch-go'));
    await page.fill('#branch-confirm', 'latest');
    await page.click('#branch-go');
    const post = requestLog.find(r => r.body && r.body.action === 'branch_change');
    isTrue('the request: branch, confirmation, fingerprint, CSRF token', post && post.body.to === 'latest' && post.body.confirm === 'latest'
        && post.body.fingerprint === 'aaaaaaaaaaaaaaaa' && post.token === 'csrf-test' && !('csrf_token' in post.body));
    await page.waitForFunction(m => document.getElementById('branch-result').textContent.includes(m), BRANCH_DONE, { timeout: 15000 });
    await page.waitForFunction(b => document.getElementById('branch-body').textContent.includes(b), tr('updates.branch.from', { branch: 'latest' }));
    isTrue('outcome in green, log, and the tab reads itself again: now latest', await page.locator('#branch-result .alert-success').count() === 1
        && (await page.textContent('#branch-log')).includes('All repositories are up to date'));
    if (shotsDir) await page.locator('#branch-body').evaluate(e => e.closest('.card').scrollIntoView());
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'web-branch.png') });

    console.log('\n== Dark theme and phone ==');
    await page.goto(BASE + '/home');
    await page.waitForFunction(s => document.getElementById('versionsStatus').textContent.startsWith(s), stem('home.ver.readAt'));
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    await page.waitForTimeout(600);
    if (shotsDir) await page.locator('table' + attr('aria-label', tr('home.otherSoftware.table'))).screenshot({ path: path.join(shotsDir, 'web-other-dark.png') });
    await page.setViewportSize({ width: 390, height: 844 });
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
    await page.waitForTimeout(300);
    const pageWidth = await page.evaluate(() => document.documentElement.scrollWidth);
    isTrue('on the phone the page does not scroll sideways: ' + pageWidth + 'px', pageWidth <= 390);
    isTrue('the box of the Services table closes after the table',
        await page.evaluate(s => !document.querySelector(s).closest('.table-responsive').querySelector('h1, h2, h3, h4, h5, h6'), SERVICES_TABLE));
    if (shotsDir) {
        await page.locator(SERVICES_TABLE).scrollIntoViewIfNeeded();
        await page.screenshot({ path: path.join(shotsDir, 'web-phone.png') });
    }

    isTrue('no error in the page' + (errorList.length ? ': ' + errorList.join(' | ') : ''), errorList.length === 0);
    isTrue('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    isTrue('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    await browser.close();
    console.log('\n' + (failedOnes === 0 ? 'ALL GREEN' : failedOnes + ' CHECKS FAILED'));
    process.exit(failedOnes ? 1 : 0);
})().catch(e => { console.error(e); process.exit(2); });
