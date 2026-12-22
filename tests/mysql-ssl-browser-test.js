// The MySQL TLS page in Chromium, in English and in Italian, with /kafka_api simulated: the page in the pages' shape
// (PAGES-SHAPE.md, 06/12/2026). The values go as typed (rule r4: the server refuses, the page never trims), the status
// decides, a refusal is said with the server's reason and with the steps that ran (its "output"), an answer that is
// not the panel's JSON is said by its status, and every field has its label (rule r9). Until then the page trimmed the
// port, the host, the domain and the PEM, took a 502 that said success for one, showed "check the log" with no log,
// never said a client certificate made but not kept, and took saved certificates not read for "none saved".
// Since 19/12/2026 a client certificate is made only for one of the panel's accounts, chosen from a list, and its ZIP,
// the only copy of its key, is downloaded at once; «Download latest certificate», which gave a kept key again, is gone.
// The page is served with the panel's strict policy, and every refusal of it is a failure.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/mysql-ssl-browser-test.js $D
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
const fill = (text, name, value) => text.split('{' + name + '}').join(String(value));
const BASE = 'http://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

let lang = 'en';
const calls = [];
const CONFIG = { success: true, sslMode: 'required', verifyServer: 0, requireClient: 0, port: '3306', publicHost: '',
    caCertPath: '/usr/local/etc/mysql/ssl/ca-cert.pem', serverCertPath: '/usr/local/etc/mysql/ssl/server-cert.pem',
    caExpiry: '', serverExpiry: '2027-01-01' };
const INFO = { success: true, canRevoke: true, accounts: ['alice', 'bob'],
    saved: [{ id: 12, username: 'alice', createdAt: '2026-12-01 10:00:00', expiresAt: '2027-12-01 10:00:00',
        generatedAt: '2026-12-01 10:00:00', state: 'valid', serial: '7F' }] };
// MySQL's accounts made outside the panel (MYSQL-ACCOUNT-CERTS.md 3.1), as MysqlBoundAccounts.list gives them.
const HAND = { success: true, accounts: [
    { user: 'app_reader', hosts: [{ host: '%', state: 'any' }, { host: 'localhost', state: 'none' }], state: 'mixed', bound: false, why: null },
    { user: 'backup', hosts: [{ host: 'localhost', state: 'own' }], state: 'own', bound: true, why: null },
    { user: 'legacy', hosts: [{ host: '%', state: 'outside' }], state: 'outside', bound: false, why: 'outside' },
    { user: 'etl', hosts: [{ host: '10.0.0.%', state: 'tls' }], state: 'tls', bound: false, why: 'connector' }] };
const API = {
    mysql_hand_accounts: HAND,
    get_mysql_host: { success: true, host: '192.0.2.10' },
    get_mysql_ssl_config: CONFIG,
    mysql_ssl_client_cert_info: INFO,
    mysql_ssl_diagnostics: { success: true, diagnostics: {
        items: [{ label: 'CA', usage: 'signs', path: '/usr/local/etc/mysql/ssl/ca-cert.pem', exists: true, ok: true, expiresAt: '2027-01-01', daysRemaining: 26, detail: '' }],
        server: { have_ssl: 'YES', require_secure_transport: 'ON', ssl_ca: '/a', ssl_cert: '/b' }, debeziumKeystore: true, debeziumTruststore: false } },
};
// What /kafka_api answers instead of API, for an action: {status, body}, a body that is a string going as it is, with its
// type.
const REPLY = {};

async function serve(route) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === '/mysql_ssl') {
        // PageGenerator writes the Italian page as name.html and the English one as name.en.html.
        const f = path.join(pages, 'mysqlssl' + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f),
            body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p === '/stats') return route.fulfill({ status: 200, contentType: 'application/json; charset=utf-8', body: JSON.stringify({ success: true,
        services: { mysql: true }, mysqlSsl: { sslState: 'enabled', sslEnabled: 'Yes', panelConnectionLocal: true, panelConnection: 'socket',
            caCert: 'ca-cert.pem', serverCert: 'server-cert.pem', cipher: 'TLS_AES_256_GCM_SHA384' } }) });
    if (p === '/kafka_api') {
        const body = JSON.parse(req.postData() || '{}');
        calls.push({ body: body, token: req.headers()['x-csrf-token'] });
        const r = REPLY[body.action];
        if (r && typeof r.body === 'string') return route.fulfill({ status: r.status, contentType: r.type, body: r.body });
        if (r) return route.fulfill({ status: r.status, contentType: 'application/json; charset=utf-8', body: JSON.stringify(r.body) });
        return route.fulfill({ status: 200, contentType: 'application/json; charset=utf-8', body: JSON.stringify(API[body.action] || { success: false }) });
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
    let goAhead = true;   // false: the panel's question answered with Cancel
    await answerPanelDialogs(ctx, page, d => {
        if (d.type === 'browser') { browserWindows.push(d.message); return; }
        if (d.type === 'notice') { notices.push(d); return; }
        dialogs.push(d.message);
        return { accept: goAhead };
    });

    async function load() {
        await page.goto(BASE + '/mysql_ssl');
        await page.waitForFunction(() => document.getElementById('ssl-badge-port').textContent !== '-');
        await page.waitForFunction(() => document.getElementById('mysql-ip-value').textContent !== '');
    }
    const lastCall = action => (calls.filter(c => c.body.action === action).pop() || {}).body;
    // The log under the cards: [its box's class, its text]; and the last notice.
    const log = () => page.evaluate(() => [document.getElementById('mysql-ssl-log-box').className, document.getElementById('mysql-ssl-log-text').textContent]);
    const lastNotice = () => notices[notices.length - 1] || { kind: '', message: '' };
    // A page function run to its end (the functions are the page's own, as its buttons call them).
    const run = (name, ...args) => page.evaluate(([n, a]) => window[n](...a), [name, args]);

    console.log('\n== In English ==');
    await load();
    check('the expiry not known: a dash, not "N/A" (' + await page.textContent('#ssl-ca-expiry') + ')',
        await page.textContent('#ssl-ca-expiry') === fill(EN['sslPage.expires'], 'date', '—')
        && await page.textContent('#ssl-server-expiry') === fill(EN['sslPage.expires'], 'date', 'Jan 1, 2027'));
    check('every request carries the page\'s token', calls.length > 0 && calls.every(c => c.token === 'csrf-test'));
    // Every field has its label (r9): a <label for>, never the placeholder alone.
    const unlabelled = await page.evaluate(() => [...document.querySelectorAll('#mysqlConfigSection input:not([type=hidden]), #mysqlConfigSection select, #mysqlConfigSection textarea')]
        .filter(f => !f.id || !document.querySelector('label[for="' + f.id + '"]')).map(f => f.id || f.outerHTML.slice(0, 40)));
    check('every field has its label' + (unlabelled.length ? ': not ' + unlabelled.join(', ') : ''), unlabelled.length === 0);
    // The panel's CA for the clients from outside: no button to press while it is not known.
    check('the CA not known: its download not offered', await page.$eval('#ssl-ca-download', e => e.disabled));
    // The panel's own client certificate, its rights' button and the certificates marked exposed: gone on 19/12/2026
    // (revoked at the start, MYSQL-ACCOUNT-CERTS.md 3.5).
    check('no warning about exposed certificates, no rights\' button', await page.evaluate(() => !document.getElementById('ssl-exposed')
        && typeof window.fixCertPerms === 'undefined' && !document.querySelector('[onclick*="fixCertPerms"], [data-action="fixCertPerms"]')));

    // The options, through their button: the values as typed, the numbers as numbers.
    await page.click('[data-bs-target="#mysqlSslPanel"]');
    await page.waitForSelector('#mysqlSslPanel.show');
    await page.selectOption('#ssl-opt-mode', 'optional');
    await page.selectOption('#ssl-opt-verify', '1');
    await page.evaluate(() => { document.getElementById('ssl-opt-port').value = ' 3307'; document.getElementById('ssl-opt-host').value = ' db.example.net '; });
    REPLY.set_mysql_ssl_options = { status: 400, body: { success: false, error: 'The port: a number from 1 to 65535.' } };
    let before = calls.length;
    await page.click('[data-action="saveMysqlSslOptions"]');
    await page.waitForFunction(() => document.getElementById('mysql-ssl-log-text').textContent.includes('✗'));
    const sent = lastCall('set_mysql_ssl_options');
    check('the options sent as typed, nothing trimmed (' + JSON.stringify(sent) + ')', calls.length > before && !!sent
        && JSON.stringify(Object.keys(sent).sort()) === JSON.stringify(['action', 'port', 'publicHost', 'requireClient', 'sslMode', 'verifyServer'])
        && sent.port === ' 3307' && sent.publicHost === ' db.example.net ' && sent.verifyServer === 1 && sent.requireClient === 0 && sent.sslMode === 'optional');
    let said = await log();
    check('  refused (400): the server\'s reason in the log, the box red, and said as an alert (' + said[1].trim() + ')',
        said[0].includes('alert-danger') && said[1].includes('✗ The port: a number from 1 to 65535.')
        && lastNotice().kind === 'danger' && lastNotice().message === 'The port: a number from 1 to 65535.');
    check('  the log is a live region', await page.$eval('#mysql-ssl-log', e => e.getAttribute('aria-live') === 'polite' && e.getAttribute('role') === 'status'));
    REPLY.set_mysql_ssl_options = { status: 502, body: { success: true, message: 'Saved' } };
    await run('saveMysqlSslOptions');
    said = await log();
    check('  a 502 whose body says success: the status decides, not saved, its message never said as the reason (' + said[1].trim() + ')',
        said[1].includes('✗ ' + fill(EN['kafka.serverError'], 'status', 502)) && !said[1].includes('✓') && !said[1].includes('Saved'));
    REPLY.set_mysql_ssl_options = { status: 500, type: 'text/html', body: '<html>proxy error</html>' };
    await run('saveMysqlSslOptions');
    said = await log();
    check('  an answer that is not JSON: said by its status, never its body (' + said[1].trim() + ')',
        said[1].includes('✗ ' + fill(EN['kafka.serverError'], 'status', 500)) && !said[1].includes('proxy'));
    REPLY.set_mysql_ssl_options = { status: 200, type: 'text/plain; charset=utf-8', body: '{"success":true}' };
    await run('saveMysqlSslOptions');
    said = await log();
    check('  a 200 not labelled as JSON, its body reading as a success: not the panel\'s answer (' + said[1].trim() + ')',
        said[1].includes('✗ ' + fill(EN['kafka.serverError'], 'status', 200)));
    REPLY.set_mysql_ssl_options = { status: 200, body: { success: true, message: 'Saved and applied.' } };
    const configsBefore = calls.filter(c => c.body.action === 'get_mysql_ssl_config').length;
    await run('saveMysqlSslOptions');
    said = await log();
    check('  saved: the box no longer red, the message, the settings read again (' + said[1].trim() + ')', said[0].includes('alert-info')
        && said[1].includes('✓ Saved and applied.') && calls.filter(c => c.body.action === 'get_mysql_ssl_config').length > configsBefore);

    // The self-signed set: a refusal with its steps, then a success with its steps.
    REPLY.mysql_ssl_generate_selfsigned = { status: 500, body: { success: false, error: EN['server.mysqlSsl.genFailed'],
        output: '✓ CA key\n✗ server key: exit 3\n' } };
    await run('generateSelfsignedSsl');
    said = await log();
    check('the self-signed set refused: its reason and the steps that ran (' + said[1].trim().replace(/\n/g, ' / ') + ')',
        said[1].includes('✗ ' + EN['server.mysqlSsl.genFailed'] + '\n✓ CA key\n✗ server key: exit 3') && lastNotice().message === EN['server.mysqlSsl.genFailed']
        && dialogs.length === 1);
    REPLY.mysql_ssl_generate_selfsigned = { status: 200, body: { success: true, log: '✓ CA key\n✓ server key\n', message: 'Applied.' } };
    await run('generateSelfsignedSsl');
    said = await log();
    check('  made: the steps and the message', said[1].includes('✓ ' + EN['sslPage.generated'] + '\n✓ CA key\n✓ server key\nApplied.'));

    // The panel's CA, which the clients from outside check MySQL with: downloaded as the file the server gave, never a key.
    CONFIG.caPem = '-----BEGIN CERTIFICATE-----\nQUJD\n-----END CERTIFICATE-----\n';
    await run('loadMysqlSslConfig');
    check('the CA known: its download offered, with its name from the language file', await page.$eval('#ssl-ca-download', e => !e.disabled)
        && (await page.textContent('#ssl-ca-download')).trim() === EN['sslPage.caDownload']);
    const [download] = await Promise.all([page.waitForEvent('download'), page.click('#ssl-ca-download')]);
    const got = fs.readFileSync(await download.path(), 'utf8');
    said = await log();
    check('  downloaded: mysql-ca.pem, the CA as the server gave it, said', download.suggestedFilename() === 'mysql-ca.pem'
        && got === CONFIG.caPem && said[1].includes('✓ ' + EN['sslPage.caDownloaded']));
    check('  no choice of another certificate left on the page (MySQL\'s is always the panel\'s)',
        await page.$$eval('input[name="certType"], #cp-import, #cp-letsencrypt, [data-action="importMysqlCerts"], [data-action="runLetsEncrypt"]',
            e => e.length === 0) && (await page.textContent('#cp-selfsigned')).includes(EN['sslPage.panelCaOnly']));
    delete CONFIG.caPem;

    // The client certificates: only for the panel's accounts, chosen from a list.
    await page.waitForFunction(() => document.getElementById('client-cert-user').options.length > 0);
    check('a certificate for outside: the panel\'s accounts to choose from, nothing to type', await page.$eval('#client-cert-user',
        e => e.tagName === 'SELECT' && [...e.options].map(o => o.value).join() === 'alice,bob' && !e.disabled)
        && await page.$eval('#client-cert-no-accounts', e => e.hidden));
    check('  the key given once said beside it, named for a screen reader', await page.$eval('#client-cert-user', e => e.getAttribute('aria-describedby')) === 'client-cert-key-once'
        && (await page.textContent('#client-cert-key-once')).trim() === EN['sslPage.serverOnly']);
    check('  no «download latest certificate» any more', await page.evaluate(() => typeof window.downloadLatestClientCert === 'undefined'
        && !document.querySelector('[data-action="downloadLatestClientCert"]')));
    await page.selectOption('#client-cert-user', 'bob');
    REPLY.mysql_ssl_generate_client_cert = { status: 500, body: { success: false, error: EN['server.mysqlSsl.clientGenFailed'] } };
    await page.click('[data-action="generateClientCert"]');
    await page.waitForFunction(() => document.getElementById('mysql-ssl-log-text').textContent.includes('✗'));
    said = await log();
    check('a client certificate not made: the account chosen sent, the reason said', lastCall('mysql_ssl_generate_client_cert').username === 'bob'
        && Object.keys(lastCall('mysql_ssl_generate_client_cert')).sort().join() === 'action,username'
        && said[1].includes('✗ ' + EN['server.mysqlSsl.clientGenFailed']) && lastNotice().message === EN['server.mysqlSsl.clientGenFailed']);
    delete REPLY.mysql_ssl_generate_client_cert;
    const zipBytes = Buffer.from('PK\u0003\u0004 the ZIP of the test');
    API.mysql_ssl_generate_client_cert = { success: true, zip: zipBytes.toString('base64'), filename: 'bob-mysql-client-certificate.zip', serial: '7F' };
    const [zipDownload] = await Promise.all([page.waitForEvent('download'), page.click('[data-action="generateClientCert"]')]);
    const zipGot = fs.readFileSync(await zipDownload.path());
    said = await log();
    check('  made: its ZIP downloaded at once, under the server\'s name, as the server gave it', zipDownload.suggestedFilename() === 'bob-mysql-client-certificate.zip'
        && zipGot.equals(zipBytes));
    check('  said: the key is only in the ZIP (' + said[1].trim().split('\n').pop() + ')', said[1].includes('✓ ' + fill(EN['sslPage.clientMade'], 'user', 'bob')));
    API.mysql_ssl_generate_client_cert = Object.assign({}, API.mysql_ssl_generate_client_cert, { warning: EN['server.mysqlSsl.client.notSaved'] });
    await Promise.all([page.waitForEvent('download'), run('generateClientCert')]);
    await page.waitForFunction(() => !!document.querySelector('#client-cert-info table'));
    said = await log();
    check('  made but not kept: said as a warning (' + lastNotice().kind + ')', said[1].includes('⚠ ' + API.mysql_ssl_generate_client_cert.warning)
        && notices.some(n => n.kind === 'warning' && n.message === API.mysql_ssl_generate_client_cert.warning));
    // Seven columns (number, name, created, expires, saved, state and actions), no folder: none is kept on the server.
    check('  the saved certificates without a folder\'s column', await page.$$eval('#client-cert-info thead th', h => h.length) === 7
        && !(await page.textContent('#client-cert-info tbody')).includes('clients'));
    // Its dates in the panel's language (21/12/2026): the database's UTC moments, written as the other pages write them.
    const savedDates = await page.$$eval('#client-cert-info tbody tr:first-child td', c => c.slice(2, 4).map(x => x.textContent.trim()));
    check('  its dates in the panel\'s language (' + savedDates.join(' | ') + ')', savedDates[0] === 'Dec 1, 2026' && savedDates[1] === 'Dec 1, 2027');
    // The certificates' tables: their headers and captions (r9).
    const tables = await page.$$eval('#client-cert-info table', ts => ts.map(t => !!t.querySelector('caption') && [...t.querySelectorAll('thead th')].every(h => h.getAttribute('scope') === 'col')));
    check('  the saved certificates\' table with caption and headers (' + tables + ')', tables.length === 1 && tables.every(x => x));
    // A revocation: the number as text, from the saved certificate's button.
    REPLY.mysql_ssl_revoke_client_cert = { status: 409, body: { success: false, error: EN['server.mysqlSsl.revoke.shared'] } };
    // Pressed as a keyboard would (the notices said before may cover it on the screen).
    await page.evaluate(() => document.querySelector('#client-cert-info button[data-certid="12"]').click());
    await page.waitForFunction(() => document.getElementById('mysql-ssl-log-text').textContent.includes('✗'));
    const revoked = lastCall('mysql_ssl_revoke_client_cert');
    check('a revocation: the saved certificate\'s number as text, nothing else', !!revoked && revoked.certId === '12' && !('exposedSerial' in revoked));
    check('  refused: said with its reason', (await log())[1].includes('✗ ' + REPLY.mysql_ssl_revoke_client_cert.body.error));
    delete REPLY.mysql_ssl_revoke_client_cert;
    API.mysql_ssl_revoke_client_cert = { success: true, message: 'Revoked.' };
    await page.waitForSelector('#client-cert-info button[data-certid="12"]');
    await page.evaluate(() => document.querySelector('#client-cert-info button[data-certid="12"]').click());
    await page.waitForFunction(() => document.getElementById('mysql-ssl-log-text').textContent.includes('Revoked.'));
    const revokedAgain = lastCall('mysql_ssl_revoke_client_cert');
    check('  revoked: said, by its number alone', revokedAgain.certId === '12' && Object.keys(revokedAgain).sort().join() === 'action,certId');
    // Under 60 days left (MYSQL-ACCOUNT-CERTS.md stage 5): the row says it in words with an icon, a notice above the
    // list says what to do (a new one for the client: the panel cannot renew it), and it can still be revoked.
    const row = (id, user, state, daysLeft) => Object.assign({ id: id, username: user, createdAt: '2026-12-01 10:00:00', expiresAt: '2027-12-01 10:00:00',
        generatedAt: '2026-12-01 10:00:00', state: state, serial: id.toString(16).toUpperCase() }, daysLeft === undefined ? {} : { daysLeft: daysLeft });
    API.mysql_ssl_client_cert_info = Object.assign({}, INFO, { saved: [row(21, 'alice', 'valid', 59), row(22, 'bob', 'valid', 60), row(23, 'carol', 'valid', 1),
        row(24, 'dave', 'expired', 0), row(25, 'erin', 'revoked', 10), row(26, 'alice', 'valid', 0)] });
    await run('verifyClientCert');
    // [words, class, icon's class, revocable]: the test's own, never the server's names (MockKeysTest)
    const badges = await page.$$eval('#client-cert-info tbody tr', rs => rs.map(r => { const b = r.querySelector('.badge'); return [b.textContent.trim(), b.className,
        (b.querySelector('i') || {}).className || '', !!r.querySelector('button[data-action="revokeClientCert"]')]; }));
    const [TEXT, CLS, ICON, REVOKE] = [0, 1, 2, 3];
    const ending = n => fill((n === 1 ? EN['sslPage.state.ending.one'] : EN['sslPage.state.ending.other']), 'n', n);
    check('59 days left: "' + badges[0][TEXT] + '", yellow with its icon, still revocable', badges[0][TEXT] === ending(59) && badges[0][CLS].includes('bg-warning')
        && badges[0][ICON].includes('fa-hourglass-half') && badges[0][REVOKE]);
    check('  60 days left: valid as before', badges[1][TEXT] === EN['sslPage.state.valid'] && badges[1][CLS].includes('bg-success') && badges[1][REVOKE]);
    check('  1 day: the singular', badges[2][TEXT] === ending(1));
    check('  0 days, still valid today: said ending, never a negative number', badges[5][TEXT] === ending(0));
    check('  expired and revoked: their own words, whatever days the answer carries', badges[3][TEXT] === EN['sslPage.state.expired'] && badges[4][TEXT] === EN['sslPage.state.revoked']
        && !badges[3][REVOKE] && !badges[4][REVOKE]);
    const notice = await page.$$eval('#client-cert-info .alert-warning[role="alert"]', a => a.map(x => x.textContent.trim()));
    check('  one notice above the list: how many, whose (each account once), what to do', notice.length === 1
        && notice[0] === fill(fill(EN['sslPage.endingSoon.other'], 'n', 3), 'users', 'alice, carol'));
    API.mysql_ssl_client_cert_info = Object.assign({}, INFO, { saved: [row(21, 'alice', 'valid', 30), row(22, 'bob', 'valid', 400)] });
    await run('verifyClientCert');
    check('  one ending: the singular notice', (await page.$$eval('#client-cert-info .alert-warning[role="alert"]', a => a.map(x => x.textContent.trim()))).join('|')
        === fill(fill(EN['sslPage.endingSoon.one'], 'n', 1), 'users', 'alice'));
    API.mysql_ssl_client_cert_info = Object.assign({}, INFO, { saved: [row(22, 'bob', 'valid', 400), row(27, 'zed', 'valid')] });
    await run('verifyClientCert');
    check('  none ending (and one without its days): no notice', await page.$$eval('#client-cert-info .alert-warning', a => a.length) === 0
        && (await page.$$eval('#client-cert-info tbody .badge', b => b.map(x => x.textContent.trim()))).join('|') === EN['sslPage.state.valid'] + '|' + EN['sslPage.state.valid']);
    // The saved certificates not read: said, not taken for "none saved".
    API.mysql_ssl_client_cert_info = Object.assign({}, INFO, { saved: [], savedUnread: 'The saved certificates were not read.' });
    await run('verifyClientCert');
    const unread = await page.textContent('#client-cert-info');
    check('the saved certificates not read: said, not "none saved"', unread.includes('The saved certificates were not read.') && !unread.includes(EN['sslPage.noSaved'])
        && !!await page.$('#client-cert-info [role="alert"]'));
    API.mysql_ssl_client_cert_info = INFO;
    REPLY.mysql_ssl_client_cert_info = { status: 500, type: 'text/html', body: '<html>gateway</html>' };
    await run('verifyClientCert');
    check('  the information not answered: said by its status, as an alert', (await page.textContent('#client-cert-info')).includes(fill(EN['kafka.serverError'], 'status', 500))
        && !!await page.$('#client-cert-info [role="alert"]'));
    delete REPLY.mysql_ssl_client_cert_info;
    // No account made yet: said in words, nothing to choose nor to make.
    API.mysql_ssl_client_cert_info = Object.assign({}, INFO, { accounts: [] });
    await run('loadClientAccounts');
    check('no account yet: said in words, the list and its button off, the words named for a screen reader',
        await page.$eval('#client-cert-user', e => e.disabled && e.options.length === 0) && await page.$eval('#client-cert-make', e => e.disabled)
        && await page.$eval('#client-cert-no-accounts', e => !e.hidden && e.textContent.trim()) === EN['sslPage.noAccounts']
        && (await page.$eval('#client-cert-user', e => e.getAttribute('aria-describedby'))).split(' ').includes('client-cert-no-accounts'));
    API.mysql_ssl_client_cert_info = INFO;
    await run('loadClientAccounts');
    check('  an account made: offered again', await page.$eval('#client-cert-user', e => !e.disabled && e.options.length === 2)
        && await page.$eval('#client-cert-no-accounts', e => e.hidden));

    // The diagnostics, in the page's language: no fixed English words.
    await run('loadSslDiagnostics');
    const diag = await page.textContent('#ssl-diagnostics');
    check('the diagnostics: their words from the language file', diag.includes(EN['sslPage.mysqlServer'])
        && diag.includes(fill(fill(EN['sslPage.debeziumJks'], 'keystore', EN['sslPage.yes']), 'truststore', EN['sslPage.no']))
        && await page.$eval('#ssl-diagnostics table', t => !!t.querySelector('caption') && [...t.querySelectorAll('thead th')].every(h => h.getAttribute('scope') === 'col')));
    REPLY.mysql_ssl_diagnostics = { status: 503, body: { success: false, error: 'Busy.' } };
    await run('loadSslDiagnostics');
    check('  refused: said as an alert', (await page.textContent('#ssl-diagnostics')).includes('Busy.') && !!await page.$('#ssl-diagnostics [role="alert"]'));
    delete REPLY.mysql_ssl_diagnostics;

    // MySQL's accounts made outside the panel (MYSQL-ACCOUNT-CERTS.md 3.1, stage 5): each with its hosts and what they
    // require, in words and with an icon; bound to a certificate of its own here, its ZIP downloaded at once; given back.
    await page.waitForSelector('#hand-accounts-box tbody tr');
    // [account, hosts, the badges of the state's cell as [words, class, icon], the actions' words, button's action, its name]
    const handRows = () => page.$$eval('#hand-accounts-box tbody tr', rs => rs.map(r => {
        const btn = r.cells[3].querySelector('button');
        return [r.cells[0].textContent.trim(), r.cells[1].textContent.trim(),
            [...r.cells[2].querySelectorAll('.badge')].map(b => [b.textContent.trim(), b.className, (b.querySelector('i') || {}).className || '']),
            r.cells[3].textContent.trim(), btn ? btn.dataset.action : '', btn ? btn.getAttribute('aria-label') : ''];
    }));
    check('the section: its heading with its icon, its words from the language file', (await page.textContent('#hand-accounts-title')).trim() === EN['sslPage.hand.title']
        && await page.$eval('#hand-accounts-title i', i => i.getAttribute('aria-hidden') === 'true'));
    const handNotice = await page.$$eval('#hand-accounts-box .alert-warning[role="alert"]', a => a.map(x => x.textContent.trim()));
    check('  one notice: how many do not open only with their own certificate', handNotice.length === 1 && handNotice[0] === fill(EN['sslPage.hand.notice.other'], 'n', 3));
    let hr = await handRows();
    check('  four rows, the table with its caption and its headers', hr.length === 4 && await page.$eval('#hand-accounts-box table', t => !!t.querySelector('caption')
        && [...t.querySelectorAll('thead th')].every(h => h.getAttribute('scope') === 'col')));
    check('  not the same on every host: each host with its own word, the account\'s state in words, yellow, its icon; offered to bind, named',
        hr[0][0] === 'app_reader' && hr[0][1].includes('%') && hr[0][1].includes(EN['sslPage.hand.state.any']) && hr[0][1].includes(EN['sslPage.hand.state.none'])
        && hr[0][2].length === 1 && hr[0][2][0][0] === EN['sslPage.hand.state.mixed'] && hr[0][2][0][1].includes('bg-warning') && hr[0][2][0][2].includes('fa-shuffle')
        && hr[0][4] === 'bindAccount' && hr[0][5] === fill(EN['sslPage.hand.bindOf'], 'user', 'app_reader') && hr[0][3] === EN['sslPage.hand.bind']);
    check('  bound: said in words beside its name, its own certificate, green; offered to give back, named', hr[1][0].includes(EN['sslPage.hand.bound'])
        && hr[1][2][0][0] === EN['sslPage.hand.state.own'] && hr[1][2][0][1].includes('bg-success') && hr[1][2][0][2].includes('fa-certificate')
        && hr[1][4] === 'unbindAccount' && hr[1][5] === fill(EN['sslPage.hand.unbindOf'], 'user', 'backup'));
    check('  every state in words with its icon, hidden from screen readers, never by colour alone', await page.$$eval('#hand-accounts-box .badge', bs => bs.length >= 6
        && bs.every(b => { const i = b.querySelector('i'); return !!i && i.getAttribute('aria-hidden') === 'true' && /\bfa-[a-z]/.test(i.className) && b.textContent.trim() !== ''; })));
    check('  one that cannot be bound: why, in place of a button (a requirement set by hand; a connector logging in with it)',
        hr[2][4] === '' && hr[2][3] === EN['sslPage.hand.why.outside'] && hr[2][2][0][0] === EN['sslPage.hand.state.outside']
        && hr[3][4] === '' && hr[3][3] === EN['sslPage.hand.why.connector'] && hr[3][2][0][0] === EN['sslPage.hand.state.tls']);
    // Bound: asked first, then the ZIP downloaded at once under the server's name, said, and the lists read again.
    const handAsked = () => calls.filter(c => c.body.action === 'mysql_hand_accounts').length;
    const accountsAsked = () => calls.filter(c => c.body.action === 'mysql_ssl_client_cert_info').length;
    let listsBefore = [handAsked(), accountsAsked()], dialogsBefore = dialogs.length;
    const boundZip = Buffer.from('PK bound test');
    const boundSaid = fill(EN['server.mysqlSsl.hand.bound'], 'user', 'app_reader');
    REPLY.mysql_bind_account = { status: 200, body: { success: true, zip: boundZip.toString('base64'), filename: 'app_reader-mysql-client-certificate.zip',
        serial: '1A', message: boundSaid } };
    const [handDownload] = await Promise.all([page.waitForEvent('download'), page.click('[data-action="bindAccount"][data-user="app_reader"]')]);
    await page.waitForFunction(text => document.getElementById('mysql-ssl-log-text').textContent.includes(text), '✓ ' + boundSaid);
    const bindBody = lastCall('mysql_bind_account');
    check('bound: asked first in the panel\'s window, in its words', dialogs.length === dialogsBefore + 1
        && dialogs[dialogs.length - 1] === fill(EN['sslPage.hand.bindConfirm'], 'user', 'app_reader'));
    check('  the account sent as its name, nothing else, with the page\'s token', JSON.stringify(bindBody) === JSON.stringify({ action: 'mysql_bind_account', username: 'app_reader' })
        && calls.filter(c => c.body.action === 'mysql_bind_account').every(c => c.token === 'csrf-test'));
    check('  its ZIP downloaded at once, under the server\'s name, as the server gave it', handDownload.suggestedFilename() === 'app_reader-mysql-client-certificate.zip'
        && fs.readFileSync(await handDownload.path()).equals(boundZip));
    for (let i = 0; i < 40 && (handAsked() <= listsBefore[0] || accountsAsked() <= listsBefore[1]); i++) await page.waitForTimeout(50);
    check('  said, and both lists read again (this one, and the accounts a certificate can be made for)', lastNotice().message === boundSaid
        && lastNotice().kind === 'success' && handAsked() > listsBefore[0] && accountsAsked() > listsBefore[1]);
    // Cancelled: nothing sent.
    goAhead = false;
    const bindsBefore = calls.filter(c => c.body.action === 'mysql_bind_account').length;
    dialogsBefore = dialogs.length;
    await page.click('[data-action="bindAccount"][data-user="app_reader"]');
    for (let i = 0; i < 40 && dialogs.length === dialogsBefore; i++) await page.waitForTimeout(50);
    await page.waitForTimeout(300);
    goAhead = true;
    check('  cancelled in the panel\'s window: nothing sent', dialogs.length === dialogsBefore + 1 && calls.filter(c => c.body.action === 'mysql_bind_account').length === bindsBefore);
    // Refused: the server's reason, as an alert and in the log.
    const otherSaid = EN['server.mysqlSsl.hand.refused.outside'];
    REPLY.mysql_bind_account = { status: 409, body: { success: false, error: otherSaid } };
    await page.click('[data-action="bindAccount"][data-user="app_reader"]');
    await page.waitForFunction(text => document.getElementById('mysql-ssl-log-text').textContent.includes(text), '✗ ' + otherSaid);
    check('  refused: the server\'s reason in the log and as a notice', (await log())[0].includes('alert-danger') && lastNotice().message === otherSaid
        && lastNotice().kind === 'danger');
    delete REPLY.mysql_bind_account;
    // Given back.
    const unboundSaid = fill(EN['server.mysqlSsl.hand.unbound'], 'user', 'backup');
    REPLY.mysql_unbind_account = { status: 200, body: { success: true, message: unboundSaid } };
    dialogsBefore = dialogs.length;
    await page.click('[data-action="unbindAccount"][data-user="backup"]');
    await page.waitForFunction(text => document.getElementById('mysql-ssl-log-text').textContent.includes(text), '✓ ' + unboundSaid);
    check('given back: asked first in its words, the name alone sent, said', dialogs[dialogsBefore] === fill(EN['sslPage.hand.unbindConfirm'], 'user', 'backup')
        && JSON.stringify(lastCall('mysql_unbind_account')) === JSON.stringify({ action: 'mysql_unbind_account', username: 'backup' })
        && lastNotice().message === unboundSaid);
    delete REPLY.mysql_unbind_account;
    // The list not read: said, never "none"; not the panel's JSON: said by its status.
    REPLY.mysql_hand_accounts = { status: 503, body: { success: false, error: EN['server.mysqlSsl.hand.unread'] } };
    await run('loadHandAccounts');
    let box = await page.textContent('#hand-accounts-box');
    // Red, as every refusal of the panel's pages (refused-answers-browser-test: a warning's yellow is no refusal).
    check('the list not read: the server\'s words as a red alert, not "none"', box.includes(EN['server.mysqlSsl.hand.unread']) && !box.includes(EN['sslPage.hand.none'])
        && !!await page.$('#hand-accounts-box [role="alert"].alert-danger'));
    REPLY.mysql_hand_accounts = { status: 502, type: 'text/html', body: '<html>gateway</html>' };
    await run('loadHandAccounts');
    check('  not the panel\'s answer: said by its status, never its body', (await page.textContent('#hand-accounts-box')).includes(fill(EN['kafka.serverError'], 'status', 502))
        && !(await page.textContent('#hand-accounts-box')).includes('gateway'));
    delete REPLY.mysql_hand_accounts;
    API.mysql_hand_accounts = { success: true, accounts: [] };
    await run('loadHandAccounts');
    box = await page.textContent('#hand-accounts-box');
    check('none made outside the panel: said in words, no table, no notice', box.trim() === EN['sslPage.hand.none'] && !await page.$('#hand-accounts-box table')
        && !await page.$('#hand-accounts-box .alert'));
    API.mysql_hand_accounts = { success: true, accounts: [HAND.accounts[1], Object.assign({}, HAND.accounts[0], { state: 'own', hosts: [{ host: '%', state: 'own' }] })] };
    await run('loadHandAccounts');
    check('  all with their own certificate: no notice', !await page.$('#hand-accounts-box .alert') && (await handRows()).length === 2);
    API.mysql_hand_accounts = HAND;
    await run('loadHandAccounts');
    await page.setViewportSize({ width: 320, height: 800 });
    check('at 320 px the accounts made outside the panel do not scroll sideways', await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1
        && document.getElementById('hand-accounts').scrollWidth <= document.getElementById('hand-accounts').clientWidth + 1));
    await page.setViewportSize({ width: 1366, height: 900 });
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);

    console.log('\n== In Italian ==');
    lang = 'it';
    errors = [];
    await load();
    check('the expiry not known: a dash (' + await page.textContent('#ssl-ca-expiry') + ')', await page.textContent('#ssl-ca-expiry') === fill(IT['sslPage.expires'], 'date', '—'));
    check('the labels in Italian', (await page.textContent('#ssl-ca-download')).trim() === IT['sslPage.caDownload']
        && (await page.textContent('label[for="client-cert-user"]')).trim() === IT['sslPage.account']);
    REPLY.set_mysql_ssl_options = { status: 500, type: 'text/html', body: '<html>proxy error</html>' };
    await run('saveMysqlSslOptions');
    check('an answer that is not JSON: said in Italian', (await log())[1].includes('✗ ' + fill(IT['kafka.serverError'], 'status', 500)));
    await run('loadSslDiagnostics');
    check('the diagnostics in Italian', (await page.textContent('#ssl-diagnostics')).includes(IT['sslPage.mysqlServer']));
    await page.waitForSelector('#hand-accounts-box tbody tr');
    check('the accounts made outside the panel in Italian', (await page.textContent('#hand-accounts-title')).trim() === IT['sslPage.hand.title']
        && (await page.textContent('#hand-accounts-box tbody tr:first-child td:nth-child(3)')).trim() === IT['sslPage.hand.state.mixed']
        && (await page.textContent('#hand-accounts-box .alert-warning')).trim() === fill(IT['sslPage.hand.notice.other'], 'n', 3));
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    check('no browser window (alert, confirm, prompt)' + (browserWindows.length ? ': ' + browserWindows.join(' | ') : ''), browserWindows.length === 0);

    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
