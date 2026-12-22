// The packages of the Updates page in Chromium, with the simulated server: the real reads (pkg version, pkg query,
// pkg audit) are tested by PackagePlanTest. Here we check that the list loads by itself, collapsed under the "Update the
// server" card's row, that every row states version, vulnerabilities and lock as text, that no row has an update button
// of its own (the updates are steps of "Update everything", UPDATES-LIKE-MAIL.md stage 5), that the card's row says the
// counts and the held packages with their reason, that Lock/Unlock send the right name, and that a leftover has
// "Remove".
//
// The test loads the Italian page: the texts it expects are read by key from it.json, never
// written here.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/packages-browser-test.js $D [screenshot-folder]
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
// A text of the Italian page by key, with its {values} filled in as the page's t() does.
function tr(key, params) {
    if (!Object.prototype.hasOwnProperty.call(IT, key)) throw new Error('key missing from it.json: ' + key);
    return IT[key].replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) =>
        params && Object.prototype.hasOwnProperty.call(params, name) ? String(params[name]) : all);
}
// Like the page's tn(): key.one or key.other, with the number as {n}.
function trn(key, n, params) { return tr(key + (n === 1 ? '.one' : '.other'), Object.assign({ n: n }, params || {})); }
let failedOnes = 0;
function isTrue(whatText, ok) {
    console.log((ok ? '  OK   ' : '  FAILED ') + whatText);
    if (!ok) failedOnes++;
}

const requestLog = [];
let reads = 0;
// The catalog and the vulnerabilities not read: the counts null, the rows marked (MAIL-PARITY.md stage 6).
let notRead = false;

const VULN_NGINX = { verdict: 'fixed-by-upgrade', installedVersion: '1.30.4,3', catalog: '1.30.5_1,3', firstFixed: '1.30.5,3',
    // What the server writes for the Italian page.
    explanation: tr('server.packagePlan.assessFix.2', { catalog: '1.30.5_1,3' }),
    issues: [{ description: 'nginx -- buffer overflow <img src=x onerror="window.injected=1">', cve: ['CVE-2026-90439'],
                 url: 'https://vuxml.FreeBSD.org/freebsd/7dc8fd4b.html' }] };
const VULN_EXPAT = { verdict: 'upgrade-not-enough', installedVersion: '2.8.1', catalog: '2.8.4', firstFixed: '2.8.5',
    explanation: tr('server.packagePlan.v.upgradeNotEnough', { v: '2.8.4', list: 'libexpat -- Improper Handling of Unicode Encoding' })
        + ' ' + tr('server.packagePlan.v.fixedFrom', { v: '2.8.5' }),
    issues: [{ description: 'libexpat -- Improper Handling of Unicode Encoding', cve: ['CVE-2026-93990'], url: 'https://vuxml.FreeBSD.org/freebsd/7fed71c4.html' }] };

function overview() {
    if (notRead) {
        const o = overviewRead();
        o.summary.updates = null;
        o.summary.vulnerable = null;
        o.summary.fixable = null;
        o.catalogError = 'pkg version -U -vRL= exited with code 3';
        o.vulnError = 'pkg audit exited with code 74';
        o.packages.forEach(p => { p.available = ''; p.update = false; p.canUpdate = false; delete p.vuln; p.availableUnknown = true; p.vulnUnknown = true; });
        o.others = [];
        return o;
    }
    return overviewRead();
}

function overviewRead() {
    return { success: true,
        summary: { updates: 7, vulnerable: 2, fixable: 1, locked: 3, stackUnlocked: 1, panelRestart: false },
        packages: [
            { name: 'nginx', installed: '1.30.4,3', available: '1.30.5_1,3', update: true, locked: true, stack: true, role: 'Web server',
              majorJump: false, canUpdate: true, whyNot: '', vuln: VULN_NGINX },
            { name: 'php84', installed: '8.4.19', available: '8.5.1', update: true, locked: true, stack: true, role: 'PHP-FPM',
              majorJump: true, canUpdate: false, whyNot: 'PHP 8.5 changes package names and sockets: wait.',
              advisory: { level: 'wait', text: 'PHP 8.5 changes package names and sockets: wait.' } },
            { name: 'kafka', installed: '3.9.1', available: '', update: false, locked: false, stack: true, role: 'Event streaming', leftover: true, canUpdate: false, whyNot: '' },
            { name: 'sqlite3', installed: '3.53.4,1', available: '', update: false, locked: false, stack: true, role: 'Panel database', canUpdate: false, whyNot: '' },
            { name: 'expat', installed: '2.8.1', available: '2.8.4', update: true, locked: false, stack: false, role: '', canUpdate: true, whyNot: '', vuln: VULN_EXPAT },
        ],
        others: [{ name: 'curl', installed: '8.20.0', available: '8.22.0' }, { name: 'pcre2', installed: '10.47_1', available: '10.49' }] };
}

function json(route, bodyPart) { return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(bodyPart) }); }

async function serveRoute(route) {
    const req = route.request();
    const url = new URL(req.url());
    const p = url.pathname;
    if (p === '/updates') {
        const html = fs.readFileSync(path.join(pagesDir, 'updates.html'), 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders('updates'), body: html });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pagesDir, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resourcesDir, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const mimeType = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: mimeType, body: fs.readFileSync(f) });
    }
    const bodyPart = req.postData() ? JSON.parse(req.postData()) : null;
    requestLog.push({ method: req.method(), path: p, body: bodyPart, token: req.headers()['x-csrf-token'] });
    if (p !== '/system_api' || !bodyPart) return json(route, { success: true });
    switch (bodyPart.action) {
        case 'packages_overview': reads++; return json(route, overview());
        case 'packages_lock': return json(route, { success: true, changed: 1, output: '  ' + bodyPart.package + ': ' + (bodyPart.lock ? 'locked' : 'unlocked') + '\n' });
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

    console.log('\n== The tab reads itself ==');
    await page.goto(BASE + '/updates');
    await page.click('#pk-list summary');
    await page.waitForSelector('#pk-body table');
    isTrue('one read when the page opens', reads === 1);
    const headRow = await page.textContent('#pk-body');
    isTrue('summary: updates, vulnerable, fixable, locked', headRow.includes(trn('pkgs.sum.updates', 7)) && headRow.includes(trn('pkgs.sum.vulnerable', 2))
        && headRow.includes(trn('pkgs.sum.fixable', 1)) && headRow.includes(trn('pkgs.sum.locked', 3)));
    isTrue('warning about the stack package that is not locked, with the button to lock them', headRow.includes(trn('pkgs.stackUnlocked', 1))
        && await page.locator('#pk-body .alert button', { hasText: tr('pkgs.bulk.lockAll') }).count() === 1);
    const rowsHtml = await page.$$eval('#pk-body tbody tr:not([hidden])', tr => tr.map(r => r.cells[0].querySelector('code').textContent));
    isTrue('one row per package: ' + rowsHtml.join(', '), rowsHtml.join(',') === 'nginx,php84,kafka,sqlite3,expat');
    const nginx = await page.textContent('#pk-body tbody tr:nth-child(1)');
    isTrue('nginx: versions, "the upgrade fixes it", locked', nginx.includes('1.30.4,3') && nginx.includes('1.30.5_1,3')
        && nginx.includes(tr('pkgs.v.fixable')) && nginx.includes(tr('pkgs.locked')));
    isTrue('locked nginx: Unlock only, its update a step of "Update everything"',
        await page.locator('#pk-body button[data-pkg="nginx"]').count() === 1
        && await page.locator('#pk-body button[data-pkg="nginx"]', { hasText: tr('pkgs.unlock') }).count() === 1);
    isTrue('no row runs an update of its own', await page.locator('#pk-body [data-action="pkUpdOpen"]').count() === 0);
    isTrue('php84 with the "wait" advisory: "held back"',
        (await page.textContent('#pk-body tbody tr:has(code:text-is("php84"))')).includes(tr('pkgs.heldBack')));
    const row = await page.textContent('#uc-packages .uc-head');
    isTrue('the card\'s row: the plain packages, the protected ones and their steps, the fixable and open vulnerabilities',
        row.includes(trn('uc.pkPlain', 5)) && row.includes(trn('uc.pkStack', 2, { steps: 2 })) && row.includes(trn('uc.packagesFix', 1))
        && row.includes(trn('uc.pkVulnOpen', 1)));
    isTrue('  the held package with its reason', row.includes(tr('uc.stackHeld'))
        && row.includes('php84: 8.4.19 → 8.5.1 (PHP 8.5 changes package names and sockets: wait.)'));
    isTrue('  "Update everything" asks to protect the unprotected package first, with the button',
        (await page.textContent('#uc-all .uc-head')).includes(tr('uc.everythingProtectFirst'))
        && await page.locator('#uc-all button[data-action="pkgLockAll"]').count() === 1);
    isTrue('a leftover has "Remove the leftover", neither Update nor Lock', await page.locator('#pk-body button[data-pkg="kafka"]').count() === 1
        && (await page.textContent('#pk-body button[data-pkg="kafka"]')).includes(tr('sysPage.removeLeftover')));
    isTrue('sqlite3 up to date and not locked: Lock button', (await page.textContent('#pk-body tbody tr:has(code:text-is("sqlite3"))')).includes(tr('pkgs.upToDate'))
        && await page.locator('#pk-body button[data-pkg="sqlite3"]', { hasText: tr('pkgs.lock') }).count() === 1);
    isTrue('expat: "the upgrade is not enough"', (await page.textContent('#pk-body tbody tr:has(code:text-is("expat"))')).includes(tr('pkgs.v.notEnough')));
    isTrue('the other packages, at the bottom and closed', (await page.textContent('#pk-body details summary')).includes(trn('pkgs.others', 2)));
    await page.click('#pk-body tbody tr:nth-child(1) button.btn-link');
    const det = await page.textContent('#pk-det-0');
    isTrue('nginx details: explanation and CVE with the link to VuXML', det.includes(VULN_NGINX.explanation) && det.includes('CVE-2026-90439')
        && await page.getAttribute('#pk-det-0 a', 'href') === 'https://vuxml.FreeBSD.org/freebsd/7dc8fd4b.html');
    isTrue('the description with HTML inside stays text', await page.locator('#pk-body img').count() === 0 && await page.evaluate(() => window.injected) === undefined);
    isTrue('every cell has its label for the phone', await page.locator('#pk-body tbody tr:not([id]) td:not([data-label]):not(.text-end)').count() === 0);
    if (shotsDir) await page.locator('#pk-body').screenshot({ path: path.join(shotsDir, 'packages-tab.png') });

    console.log('\n== The catalog and the vulnerabilities not read ==');
    notRead = true;
    await page.goto(BASE + '/updates');
    await page.click('#pk-list summary');
    await page.waitForSelector('#pk-body table');
    const badges = await page.$$eval('#pk-body .d-flex .badge', b => b.map(x => [x.textContent, x.className]));
    isTrue('the counts not read: "-" in grey, never 0 in green (' + badges.map(b => b[0]).join(' | ') + ')',
        badges.some(b => b[0] === tr('pkgs.sum.updates.other', { n: '-' }) && b[1].includes('bg-secondary'))
        && badges.some(b => b[0] === tr('pkgs.sum.vulnerable.other', { n: '-' }) && b[1].includes('bg-secondary'))
        && !badges.some(b => b[1].includes('bg-success')) && badges.some(b => b[0] === trn('pkgs.sum.locked', 3)));
    const sqliteUnread = await page.textContent('#pk-body tbody tr:has(code:text-is("sqlite3"))');
    isTrue('a package: its version and its vulnerabilities "-", never "up to date" or "no known vulnerabilities"',
        !sqliteUnread.includes(tr('pkgs.upToDate')) && !sqliteUnread.includes(tr('pkgs.noVuln'))
        && (await page.$$eval('#pk-body tbody tr:has(code:text-is("sqlite3")) td', c => [c[2].textContent.trim(), c[3].textContent.trim()])).join('|') === '-|-');
    isTrue('the two errors said, as alerts', await page.locator('#pk-body [role="alert"]').count() === 2);
    notRead = false;
    await page.goto(BASE + '/updates');
    await page.click('#pk-list summary');
    await page.waitForSelector('#pk-body table');

    console.log('\n== Lock and unlock a package ==');
    let countBefore = requestLog.length;
    await page.locator('#pk-body button[data-pkg="sqlite3"]', { hasText: tr('pkgs.lock') }).first().click();
    await page.waitForFunction(() => document.getElementById('pkg-result').textContent.includes('sqlite3'));
    const lock = requestLog.slice(countBefore).find(r => r.body && r.body.action === 'packages_lock');
    isTrue('Lock sqlite3: sends name, lock=true, the CSRF token in its header and not in the body', lock && lock.body.package === 'sqlite3' && lock.body.lock === true && lock.token === 'csrf-test' && !('csrf_token' in lock.body));
    await page.waitForSelector('#pk-body table');
    isTrue('and the table reads itself again', reads >= 2);

    isTrue('no error in the page' + (errorList.length ? ': ' + errorList.join(' | ') : ''), errorList.length === 0);
    isTrue('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    isTrue('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    await browser.close();
    console.log(failedOnes === 0 ? '\nALL GREEN' : '\n' + failedOnes + ' CHECKS FAILED');
    process.exit(failedOnes === 0 ? 0 : 1);
})();
