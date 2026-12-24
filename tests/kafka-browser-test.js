// The Kafka page in Chromium, in English and in Italian, with /kafka_api simulated.
// Besides the texts it checks two things that broke when the variables named t (which hid t(), the
// text function) were renamed: the topic badges showed the function's code instead of the name, and
// the compression request sent the function instead of the algorithm. It also checks that connector
// and topic names with quotes do not get out of the onclick handlers (now data-* attributes). And the presets and the
// settings (broker, memory) in the pages' shape (PAGES-SHAPE.md): values sent as written, the server's reason said, the
// status deciding, a reading that fails said instead of values that are not the ones in use.
// The page is served with the panel's strict policy, and every refusal of it is a failure.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/kafka-browser-test.js $D
const { chromium } = require('playwright');
const { answerPanelDialogs } = require('./panel-dialogs');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
// The texts the page shows, read by key from the panel's own language files, in both languages the test opens.
const IT = JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8'));
const EN = JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8'));
// A text with one of its values filled in, as the page's t() does: fill(text, 'n', 2)
const fill = (text, name, value) => text.split('{' + name + '}').join(String(value));
// The memory total as the page shows it: 2048 MB, 2.0 GB, without its <strong> (textContent), with the most this machine allows
const memoryTotal = l => fill(fill(l['kafka.memory.total.html'], 'mb', 2048), 'gb', '2.0').replace(/<[^>]*>/g, '') + ' ' + fill(l['kafka.memory.most'], 'max', 3072);
// The first line of the compression question, the one with the algorithm
const compressionQuestion = (l, algo) => fill(l['kafka.mig.compressionConfirm'], 'algo', algo).split('\n')[0];
const BASE = 'http://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

let lang = 'en';
const calls = [];
const ODD = "x'); window.__xss=1; ('";
const API = {
    status: { success: true, running: true },
    list_connectors_with_status: { success: true, connectors: [
        { name: 'mysql-db_shop-connector', taskState: 'RUNNING', databaseName: 'db_shop', mysqlDescription: 'Shop', topicPrefix: 'db_shop' },
        { name: ODD, taskState: 'FAILED' },
        { name: 'c-lost', connectorState: 'RUNNING', taskState: 'FAILED', failure: 'connection' },
        { name: 'c-behind', connectorState: 'RUNNING', taskState: 'FAILED', failure: 'binlog' },
        { name: 'c-refused', connectorState: 'RUNNING', taskState: 'FAILED', failure: 'refused' },
        { name: 'c-other', connectorState: 'RUNNING', taskState: 'FAILED', failure: 'other' },
        { name: 'c-odd', connectorState: 'RUNNING', taskState: 'FAILED', failure: 'constructor' },
        { name: 'c-stopped', connectorState: 'STOPPED', taskState: 'UNKNOWN' },
        { name: 'c-paused', connectorState: 'PAUSED', taskState: 'PAUSED' },
        { name: 'c-paused-failed', connectorState: 'PAUSED', taskState: 'FAILED', failure: 'binlog' } ] },
    copy_connector_again: { success: true },
    resume_connector: { success: true },
    list_topics: { success: true, topics: ['db_shop.db_shop.orders', 'schema-changes.db_shop', '__consumer_offsets', 'connect-offsets', "orphan.it's"] },
    get_mysql_users: { success: true, users: [{ username: 'u_shop', database: 'db_shop', description: 'Shop', password: 'x', ssl_type: 'required' }] },
    get_broker_config: { success: true, messageMaxBytes: 20971520, replicaFetchMaxBytes: 20971520 },
    get_memory_config: { success: true, set: true, inUse: true, connectHeapMb: 1024, brokerHeapMb: 1024, maxTotalMb: 3072 },
    list_presets: { success: true, presets: [{ presetName: 'p1', dbName: 'db_shop', dbHost: 'db.example.net', hasPassword: false, local: false, tableIncludeList: 'a,b' },
        { presetName: 'p2', dbName: 'db_here', dbHost: '127.0.0.1', hasPassword: false, local: true }] },
    migration_set_compression: { success: true, output: 'ok' },
    restart_connector: { success: true },
    export_presets: { success: true, presets: [{ presetName: 'p1', dbName: 'db_shop' }] },
    snapshot_progress: { success: true, kafkaDataMb: 2048, freeMb: 10240, usedPercent: 40, connectors: [
        { name: 'mysql-db_shop-connector', percent: 42, connectorState: 'RUNNING', taskState: 'RUNNING', topicsCreated: 3, tablesExpected: 7, topicPrefix: 'db_shop' } ] },
};

// What /kafka_api answers instead of API, for an action: {status, body}, a body that is a string going as it is, with its
// type (HTML when none is given).
const REPLY = {};

// What /kafka_sse streams (its events, as the server writes them), and the queries it was opened with.
let SSE = '';
const sseAsked = [];

// The full reset's button with a word typed in its box (the window stays closed: the input event is what counts).
async function resetEnabledWith(page, word) {
    return page.evaluate(w => {
        const box = document.getElementById('confirmCleanupText');
        box.value = w;
        box.dispatchEvent(new Event('input'));
        return !document.getElementById('confirmCleanupBtn').disabled;
    }, word);
}

async function serve(route) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === '/kafka') {
        // PageGenerator writes the Italian page as name.html and the English one as name.en.html.
        const f = path.join(pages, 'kafka' + (lang === 'it' ? '' : '.' + lang) + '.html');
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
    if (p === '/kafka_sse') {
        sseAsked.push(new URL(req.url()).search);
        return route.fulfill({ status: 200, contentType: 'text/event-stream; charset=utf-8', headers: { 'Cache-Control': 'no-store' }, body: SSE });
    }
    if (p === '/kafka_api') {
        const body = JSON.parse(req.postData() || '{}');
        calls.push(body);
        const r = REPLY[body.action];
        if (r && typeof r.body === 'string') return route.fulfill({ status: r.status, contentType: r.type || 'text/html', body: r.body });
        if (r) return route.fulfill({ status: r.status, contentType: 'application/json; charset=utf-8', body: JSON.stringify(r.body) });
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(API[body.action] || { success: false }) });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{"success":false}' });
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    const ctx = await browser.newContext({ viewport: { width: 1366, height: 900 } });
    await ctx.route('**/*', serve);
    const page = await ctx.newPage();
    // Served with the strict policy (strict-policy.js): every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    let errors = [];
    const dialogs = [];
    page.on('pageerror', e => errors.push(String(e)));
    page.on('console', m => { if (m.type() === 'error' && !m.text().includes('Failed to load resource')) errors.push(m.text()); });
    // The panel's windows (panelConfirm): every question is recorded and accepted; a browser window would be a defect.
    const browserWindows = [];
    // The panel's notices (panelSay), {kind, message}.
    const notices = [];
    // The questions answered with Cancel instead (their beginning).
    const decline = [];
    await answerPanelDialogs(ctx, page, d => {
        if (d.type === 'browser') { browserWindows.push(d.message); return; }
        if (d.type === 'notice') { notices.push(d); return; }
        dialogs.push(d.message);
        return { accept: !decline.some(q => d.message.startsWith(q)) };
    });

    async function load() {
        await page.goto(BASE + '/kafka');
        await page.waitForFunction(() => document.getElementById('kafka-status').textContent !== '-');
        await page.waitForFunction(() => document.querySelectorAll('#topics-list .topic-badge').length > 0);
        await page.waitForFunction(() => document.querySelector('#presets-list table'));
    }

    console.log('\n== In English ==');
    await load();
    check('services: ' + await page.textContent('#kafka-status'), await page.textContent('#kafka-status') === EN['kafka.running']);
    check('title and heading', (await page.title()) === EN['nav.kafka'] + ' - ' + EN['brand.name'] && (await page.textContent('#main h1')).trim() === EN['nav.kafka']
        && (await page.textContent('#main .page-lead')).trim() === EN['kafka.subtitle']);
    const badges = await page.$$eval('#topics-list .topic-badge', b => b.map(x => x.textContent));
    check('the topic badges show the topic names: ' + badges.slice(0, 3).join(', '), badges.includes('db_shop.db_shop.orders')
        && badges.includes("orphan.it's") && !badges.some(x => x.includes('function') || x.includes('=>')));
    check('internal topics: ' + (await page.textContent('#topics-list button[data-bs-target="#it-collapse"]')).trim(),
        (await page.textContent('#topics-list button[data-bs-target="#it-collapse"]')).trim() === fill(EN['kafka.topics.internal'], 'n', 2));
    check('presets: included tables and missing password', (await page.textContent('#presets-list')).includes(fill(EN['kafka.preset.included.other'], 'n', 2))
        && (await page.textContent('#presets-list')).includes(EN['kafka.preset.noPw']));
    check('memory: ' + (await page.textContent('#memoryTotalDisplay')).trim(), (await page.textContent('#memoryTotalDisplay')).trim() === memoryTotal(EN));

    await page.click('#connectors-list button[data-name="' + ODD.replace(/"/g, '\\"') + '"].btn-warning');
    await page.waitForTimeout(300);
    const restart = calls.filter(c => c.action === 'restart_connector').pop();
    check('restarting the connector with the odd name: the whole name arrives, no script', restart && restart.name === ODD
        && await page.evaluate(() => window.__xss === undefined));

    // Why each connector does not run, in words, and the button that mends it (22/12/2026).
    const row = name => page.evaluate(n => {
        const b = [...document.querySelectorAll('#connectors-list button')].find(x => x.dataset.name === n).closest('.border');
        return [b.innerText, [...b.querySelectorAll('button')].map(x => x.dataset.action).join(' ')];
    }, name);
    for (const [name, key, buttons] of [['c-lost', 'connection', 'restartConnector deleteConnector'], ['c-behind', 'binlog', 'copyConnectorAgain deleteConnector'],
        ['c-refused', 'refused', 'restartConnector deleteConnector'], ['c-other', 'error', 'restartConnector deleteConnector'],
        ['c-stopped', 'stopped', 'resumeConnector deleteConnector'], ['c-paused', 'stopped', 'resumeConnector deleteConnector'],
        ['c-paused-failed', 'stopped', 'resumeConnector deleteConnector']]) {
        const [text, got] = await row(name);
        check(name + ': why, and its buttons (' + got + ')', text.includes(EN['kafka.conn.why.' + key]) && got === buttons
            && (!got.includes('restart') || text.includes(EN['kafka.conn.restart'])));
    }
    const [plain] = await row('mysql-db_shop-connector'), [oddReason] = await row('c-odd');
    check('one that runs, one with a reason the page does not know: no words', !Object.keys(EN).filter(k => k.startsWith('kafka.conn.why.'))
        .some(k => plain.includes(EN[k]) || oddReason.includes(EN[k])) && !oddReason.includes('undefined') && !oddReason.includes('function'));
    await page.click('#connectors-list button[data-name="c-behind"][data-action="copyConnectorAgain"]');
    await page.waitForTimeout(500);
    const copy = calls.filter(c => c.action === 'copy_connector_again').pop();
    check('the new copy: asked first, then started, and said', copy && copy.name === 'c-behind'
        && dialogs.some(d => d.startsWith(fill(EN['kafka.conn.newCopyConfirm'], 'name', 'c-behind').split('\n')[0]))
        && (await page.textContent('#activity-log')).includes(fill(EN['kafka.conn.newCopyStarted'], 'name', 'c-behind')));

    await page.click('#connectors-list button[data-name="c-stopped"][data-action="resumeConnector"]');
    await page.waitForTimeout(500);
    const resumed = calls.filter(c => c.action === 'resume_connector').pop();
    check('one stopped: started, and said', resumed && resumed.name === 'c-stopped'
        && (await page.textContent('#activity-log')).includes(fill(EN['kafka.conn.started'], 'name', 'c-stopped')));

    await page.selectOption('#mig-compression', 'lz4');
    await page.waitForTimeout(1500);
    const compression = calls.filter(c => c.action === 'migration_set_compression').pop();
    check('compression: the request carries the chosen algorithm', compression && compression.type === 'lz4');
    check('and the confirmation is in English', dialogs.some(d => d.startsWith(compressionQuestion(EN, 'lz4'))));
    check('the log: ' + (await page.textContent('#activity-log')).split('\n')[0], (await page.textContent('#activity-log')).includes(fill(EN['kafka.mig.compressionLog'], 'algo', 'lz4')));
    // The snapshot's progress bar: its width comes from data-width (panel.js sets it, since style= is refused).
    await page.evaluate(() => document.querySelector('[data-action="snapProgress"]').click());
    await page.waitForSelector('#snap-result .progress-bar');
    await page.waitForTimeout(300);
    const bar = await page.$eval('#snap-result .progress-bar', b => b.style.width + ' ' + b.textContent);
    check('the snapshot\'s progress bar as wide as its percentage: ' + bar, bar === '42% 42%');
    // The presets' export: never with the passwords, and nothing asked about them (it offered to include them).
    const dialogsBefore = dialogs.length;
    await page.evaluate(() => exportPresets());
    await page.waitForTimeout(500);
    const exported = calls.filter(c => c.action === 'export_presets').pop();
    check('the presets exported without their passwords, nothing asked', !!exported && !('includePasswords' in exported)
        && dialogs.length === dialogsBefore && (await page.textContent('#activity-log')).includes(EN['kafka.preset.exportedNoPw.one']));

    // A preset for this machine (05/12/2026): it keeps no password (F11) and needs none, since the panel reads this
    // MySQL as root through its socket. The page still flagged it "no pw", and Create opened the editor to ask for one.
    const pwBadges = await page.$$eval('#presets-list tbody tr', rows => rows.map(r => !!r.querySelector('.badge.bg-warning')));
    check('the missing password flagged on the other machine\'s preset, not on this machine\'s: ' + pwBadges, pwBadges.join() === 'true,false');
    async function hintOf(i) {
        await page.evaluate(n => editPreset(n), i);
        await page.waitForSelector('#presetModal.show');
        await page.waitForTimeout(300);
        const hint = (await page.textContent('#preset-pw-hint')).trim();
        await page.evaluate(() => bootstrap.Modal.getInstance(document.getElementById('presetModal')).hide());
        await page.waitForFunction(() => !document.querySelector('#presetModal.show') && !document.querySelector('.modal-backdrop'));
        return hint;
    }
    check('its editor says no password is needed', await hintOf(1) === EN['kafka.preset.pwLocal']);
    check('  the other machine\'s asks for one', await hintOf(0) === EN['kafka.preset.pwMissing']);
    const askCreate = n => fill(EN['kafka.preset.createConfirm'], 'name', n);
    const askNoPw = n => fill(EN['kafka.preset.noPwConfirm'], 'name', n).split('\n')[0];
    decline.push(askCreate('p2'), askNoPw('p1'));
    async function createAsks(i) {
        const before = dialogs.length;
        await page.click('#presets-list button[data-action="createFromPreset"][data-index="' + i + '"]');
        for (let k = 0; k < 50 && dialogs.length === before; k++) await page.waitForTimeout(100);
        await page.waitForFunction(() => !document.querySelector('#panelAskModal.show'));
        await page.waitForTimeout(300);
        return dialogs.length === before ? '' : dialogs[before];
    }
    const local = await createAsks(1);
    check('Create on this machine\'s preset asks to create it: ' + local.split('\n')[0], local.startsWith(askCreate('p2'))
        && !await page.evaluate(() => !!document.querySelector('#presetModal.show')));
    const other = await createAsks(0);
    check('  on the other machine\'s it asks for the password first: ' + other.split('\n')[0], other.startsWith(askNoPw('p1')));

    // The presets in the pages' shape (PAGES-SHAPE.md, 06/12/2026): the values go as written (rule r4) and never with
    // a field the server no longer knows, the server's refusal is said with its reason, the status decides, and an
    // import says each preset it refused. Until then the page trimmed the values, filled in an empty port or user,
    // sent seven fields nothing read, and the server's reason never reached the page.
    check('no request carries the page\'s own _silent', calls.length > 0 && calls.every(c => !('_silent' in c)));
    await page.evaluate(() => openPresetModal());
    await page.waitForSelector('#presetModal.show');
    await page.waitForTimeout(300);
    const typed = { presetName: ' shop ', description: ' Shop orders ', dbHost: ' db.example.net', dbPort: '3307', dbUser: 'u_shop ',
        dbPassword: ' Pw-1 ', dbName: 'db_shop', sslMode: 'verify_identity', topicPrefix: 'shop ', tableIncludeList: 'orders, items',
        tableExcludeList: 'logs,', baseName: ' base' };
    await page.evaluate(v => { for (const [k, x] of Object.entries(v)) document.getElementById('preset-' + k).value = x; }, typed);
    async function presetSaid() {
        await page.evaluate(() => { document.getElementById('presetModalResult').innerHTML = ''; return savePreset(); });
        // The window's answer, or the window closed (a page that takes a refusal for a success): a failed check, never a
        // crash of the test.
        await page.waitForFunction(() => document.querySelector('#presetModalResult .alert') || !document.querySelector('#presetModal.show'),
            null, { timeout: 10000 }).catch(() => null);
        const box = await page.$('#presetModalResult .alert');
        return box ? box.evaluate(e => [e.className, e.getAttribute('role'), e.textContent.trim()]) : ['', '', '(nothing said, the window '
            + (await page.$('#presetModal.show') ? 'open' : 'closed') + ')'];
    }
    REPLY.save_preset = { status: 400, body: { success: false, error: 'The preset\'s name: letters, digits, _ . - and single spaces.' } };
    let said = await presetSaid();
    const sentPreset = calls.filter(c => c.action === 'save_preset').pop();
    check('a preset saved: the values as written, nothing trimmed or filled in, no field the server does not know ('
        + JSON.stringify(sentPreset) + ')', !!sentPreset && JSON.stringify(Object.keys(sentPreset).sort())
        === JSON.stringify(['action'].concat(Object.keys(typed)).sort()) && Object.entries(typed).every(([k, v]) => sentPreset[k] === v));
    const stillOpen = async () => !!await page.$('#presetModal.show');
    check('  refused (400): said in the window with the server\'s reason, as an alert (' + said[2] + ')', said[0].includes('alert-danger')
        && said[1] === 'alert' && said[2] === REPLY.save_preset.body.error && await stillOpen());
    REPLY.save_preset = { status: 502, body: { success: true, message: 'Preset saved.' } };
    said = await presetSaid();
    check('  a 502 whose body says success: the status decides, not saved (' + said[2] + ')', said[0].includes('alert-danger')
        && said[2] === fill(EN['kafka.serverError'], 'status', 502) && await stillOpen());
    REPLY.save_preset = { status: 500, body: '<html>proxy error</html>' };
    said = await presetSaid();
    check('  an answer that is not JSON (500): said by its status, never its body (' + said[2] + ')',
        said[2] === fill(EN['kafka.serverError'], 'status', 500) && await stillOpen());
    // A body not labelled as the panel's JSON (a proxy's or a portal's page) is never the panel's answer, even when it reads
    // as JSON that says success.
    REPLY.save_preset = { status: 200, type: 'text/plain; charset=utf-8', body: '{"success":true}' };
    said = await presetSaid();
    check('  a 200 not labelled as JSON, its body reading as a success: never the panel\'s answer, not saved (' + said[2] + ')',
        said[2] === fill(EN['kafka.serverError'], 'status', 200) && await stillOpen());
    delete REPLY.save_preset;
    API.save_preset = { success: true };
    const listsBefore = calls.filter(c => c.action === 'list_presets').length;
    await page.evaluate(() => savePreset());
    await page.waitForFunction(() => !document.querySelector('#presetModal.show') && !document.querySelector('.modal-backdrop'));
    await page.waitForSelector('#presets-list table');
    check('  saved: the window closes, the log says so, the list read again', (await page.textContent('#activity-log'))
        .includes(fill(EN['kafka.preset.saved'], 'name', typed.presetName)) && calls.filter(c => c.action === 'list_presets').length > listsBefore);

    REPLY.delete_preset = { status: 404, body: { success: false, error: 'No preset named "p2".' } };
    let noticesBefore = notices.length;
    await page.evaluate(() => deletePreset(1));
    for (let k = 0; k < 50 && notices.length === noticesBefore; k++) await page.waitForTimeout(100);
    const deletion = calls.filter(c => c.action === 'delete_preset').pop();
    const deleteSaid = notices[notices.length - 1] || {};
    check('a preset\'s deletion refused (404): asked first, then said with the server\'s reason (' + deleteSaid.message + ')',
        !!deletion && deletion.presetName === 'p2' && dialogs.some(d => d.startsWith(fill(EN['kafka.preset.deleteConfirm'], 'name', 'p2').split('\n')[0]))
        && notices.length === noticesBefore + 1 && deleteSaid.kind === 'danger' && deleteSaid.message === REPLY.delete_preset.body.error);
    delete REPLY.delete_preset;

    API.import_presets = { success: true, imported: 1, updated: 0, skipped: 0, failed: 1, refused: [{ place: 2, error: 'The host is not one.' }] };
    const file = { type: 'kafka_presets', version: 1, presets: [{ presetName: 'new1', dbHost: 'db.example.net', dbName: 'db_new' },
        { presetName: 'new2', dbHost: 'db.example.net/x', dbName: 'db_new' }] };
    await page.setInputFiles('#presetImportFile', { name: 'presets.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(file)) });
    await page.waitForSelector('#presetResult .alert');
    const imported = calls.filter(c => c.action === 'import_presets').pop();
    const importBox = await page.$eval('#presetResult .alert', e => [e.className, Array.from(e.querySelectorAll('li')).map(li => li.textContent)]);
    check('an import with a preset refused: the file\'s presets sent as they are, the refused one said with its place and reason ('
        + importBox[1].join(' | ') + ')', !!imported && JSON.stringify(imported.presets) === JSON.stringify(file.presets)
        && imported.overwrite === false && importBox[0].includes('alert-warning') && importBox[1].length === 1
        && importBox[1][0] === fill(fill(EN['kafka.preset.importRefused'], 'place', 2), 'error', 'The host is not one.'));
    REPLY.import_presets = { status: 409, body: { success: false, error: 'Another Kafka operation is running.' } };
    noticesBefore = notices.length;
    await page.setInputFiles('#presetImportFile', { name: 'presets.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(file)) });
    for (let k = 0; k < 50 && notices.length === noticesBefore; k++) await page.waitForTimeout(100);
    const importSaid = notices[notices.length - 1] || {};
    check('  an import refused (409): said with the server\'s reason (' + importSaid.message + ')', importSaid.kind === 'danger'
        && importSaid.message === fill(EN['kafka.preset.importError'], 'error', REPLY.import_presets.body.error));
    delete REPLY.import_presets;

    REPLY.list_presets = { status: 500, body: { success: false, error: 'The presets could not be read.' } };
    await page.evaluate(() => loadPresets());
    await page.waitForSelector('#presets-list [role="alert"]', { timeout: 10000 }).catch(() => null);
    const loadBox = await page.$('#presets-list [role="alert"]');
    const loadSaid = loadBox ? (await loadBox.textContent()).trim() : '(no alert: ' + (await page.textContent('#presets-list')).trim() + ')';
    check('the presets not read (500): said with the server\'s reason, as an alert, no list (' + loadSaid + ')',
        loadSaid === REPLY.list_presets.body.error && !await page.$('#presets-list table'));
    delete REPLY.list_presets;
    await page.evaluate(() => loadPresets());
    await page.waitForSelector('#presets-list table');

    // The connector's table lists as written: "orders, items" is refused and said, never cleaned into "orders,items".
    const callsBefore = calls.length;
    const tables = await page.evaluate(async () => {
        document.getElementById('connTypeLocal').checked = true;
        document.getElementById('dbName').value = 'db_shop';
        document.getElementById('dbUser').value = 'u_shop';
        document.getElementById('tableIncludeList').value = 'orders, items';
        document.getElementById('tableExcludeList').value = 'logs';
        await createConnector();
        const i = document.getElementById('tableIncludeList');
        const x = document.getElementById('tableExcludeList');
        const box = document.querySelector('#connectorResult [role="alert"]');
        return [i.value, i.classList.contains('is-invalid'), i.getAttribute('aria-invalid'), document.getElementById('tableIncludeValidation').textContent,
            x.classList.contains('is-invalid'), box ? box.textContent : ''];
    });
    check('a table list with a space: refused as written, the wrong name said, the other list left alone, nothing sent ('
        + JSON.stringify(tables) + ')', tables[0] === 'orders, items' && tables[1] && tables[2] === 'true'
        && tables[3] === fill(EN['kafka.conn.badTables'], 'list', '" items"') && !tables[4] && tables[5] === EN['kafka.conn.fixTables']
        && !calls.slice(callsBefore).some(c => c.action !== 'status'));
    await page.evaluate(() => { document.getElementById('tableIncludeList').value = ''; document.getElementById('connectorResult').innerHTML = ''; });

    // The stream in the pages' shape (PAGES-SHAPE.md section 7, 06/12/2026): a refusal of stream_start said where the
    // result goes (until then only in the log), the connector's base name sent and no password for this machine, its
    // state asked under the name the server gave it (until then the form's base name, which no connector has), the
    // longest wait said as it is, a stop said as an alert (role="alert"), the reset's window usable again.
    const JOB = 'ab'.repeat(32);
    const sse = (...events) => events.map(([e, d]) => 'event: ' + e + '\ndata: ' + JSON.stringify(d) + '\n\n').join('');
    const sayError = text => fill(EN['common.error'], 'message', text);
    const declined = decline.splice(0);
    async function created(box, setUp) {
        await page.evaluate(id => { document.getElementById(id).innerHTML = ''; }, box);
        await page.evaluate(setUp);
        await page.waitForFunction(id => { const b = document.querySelector('#' + id + ' .alert'); return b && !b.querySelector('.fa-spinner'); },
            box, { timeout: 10000 }).catch(() => null);
        return page.$eval('#' + box, b => { const a = b.querySelector('.alert'); return a ? [a.className, a.getAttribute('role'), a.textContent.trim()] : ['', '', '(nothing)']; });
    }
    const localForm = () => {
        document.getElementById('connTypeLocal').checked = true;
        document.getElementById('dbName').value = 'db_shop';
        document.getElementById('dbUser').value = 'u_shop';
        document.getElementById('dbHost').value = 'localhost';
        document.getElementById('dbPort').value = '3306';
        document.getElementById('dbPassword').value = 'typed-pw';
        document.getElementById('connectorName').value = 'mysql-db_shop-connector';
        document.getElementById('topicPrefix').value = 'db_shop';
        document.getElementById('sslMode').value = 'required';
        return createConnector();
    };
    const busy = 'Another Kafka operation is running: the full reset.';
    REPLY.stream_start = { status: 409, body: { success: false, error: busy } };
    let streamSaid = await created('connectorResult', localForm);
    check('a stream the server refuses: said in the form as an alert (' + streamSaid.join(' | ') + ')', streamSaid[1] === 'alert'
        && streamSaid[0].includes('alert-danger') && streamSaid[2].startsWith(sayError(busy)));
    streamSaid = await created('presetResult', () => createFromPreset(1));
    check('  and under the presets', streamSaid[1] === 'alert' && streamSaid[2].startsWith(sayError(busy)));
    const resetSaid = await page.evaluate(async () => {
        await executeFullCleanup();
        return [document.getElementById('cleanupError').textContent, document.getElementById('cleanupError').getAttribute('role'),
            document.getElementById('confirmCleanupBtn').disabled, document.querySelector('#fullCleanupModal .btn-secondary').disabled];
    });
    check('  and in the reset\'s window, its buttons usable again (' + resetSaid.join(' | ') + ')', resetSaid[0] === '❌ ' + sayError(busy)
        && resetSaid[1] === 'alert' && resetSaid[2] === false && resetSaid[3] === false);
    delete REPLY.stream_start;

    API.stream_start = { success: true, job: JOB };
    const realName = 'mysql-db_shop-connector-1765000000000';
    SSE = sse(['progress', { phase: 'init', message: 'Starting', percent: 0 }], ['complete', { success: true, connectorName: realName,
        topicsCreated: 2, tablesAnalyzed: 2, elapsedSeconds: 3, message: 'Connector created! 2 topics in 3s' }]);
    const startsBefore = calls.filter(c => c.action === 'stream_start').length;
    streamSaid = await created('connectorResult', localForm);
    const start = calls.filter(c => c.action === 'stream_start').pop();
    const params = start && start.params || {};
    check('the creation sends the base name and, for this machine, no password (' + JSON.stringify(params) + ')',
        calls.filter(c => c.action === 'stream_start').length === startsBefore + 1 && start.streamAction === 'createConnector'
        && params.baseName === 'mysql-db_shop-connector' && !('name' in params) && params.dbPassword === '' && params.dbName === 'db_shop');
    check('  the stream opened with the job only: ' + sseAsked[sseAsked.length - 1], sseAsked[sseAsked.length - 1] === '?job=' + JOB);
    check('  made: said (' + streamSaid.join(' | ') + ')', streamSaid[2].startsWith(EN['kafka.conn.createdSynced']) && streamSaid[1] !== 'alert');
    await page.waitForTimeout(2600);
    check('  its state asked under the name the server gave it', calls.some(c => c.action === 'connector_status' && c.name === realName)
        && !calls.some(c => c.action === 'connector_status' && c.name === 'mysql-db_shop-connector'));
    check('  the log names it', (await page.textContent('#activity-log')).includes(fill(EN['kafka.conn.createdLog'], 'name', realName)));

    const longest = fill(EN['server.kafka.sse.pollingStopped'], 'name', realName);
    SSE = sse(['complete', { success: true, timeout: true, connectorName: realName, message: longest }]);
    streamSaid = await created('connectorResult', localForm);
    check('the longest wait reached: said as it is, as a warning (' + streamSaid[0] + ')', streamSaid[0].includes('alert-warning') && streamSaid[2] === longest);
    streamSaid = await created('presetResult', () => createFromPreset(1));
    check('  from a preset too', streamSaid[0].includes('alert-warning') && streamSaid[2] === longest);

    SSE = sse(['error_event', { success: false, error: 'Kafka Connect refused it' }]);
    streamSaid = await created('connectorResult', localForm);
    check('a creation that stops: its reason as an alert', streamSaid[1] === 'alert' && streamSaid[2].startsWith(sayError('Kafka Connect refused it')));
    streamSaid = await created('presetResult', () => createFromPreset(1));
    check('  from a preset too', streamSaid[1] === 'alert' && streamSaid[2].startsWith(sayError('Kafka Connect refused it')));
    SSE = '';
    streamSaid = await created('connectorResult', localForm);
    check('the stream lost: said as an alert (' + streamSaid.join(' | ') + ')', streamSaid[1] === 'alert' && streamSaid[2].startsWith(sayError(EN['kafka.reset.lost'])));
    streamSaid = await created('presetResult', () => createFromPreset(1));
    check('  from a preset too (' + streamSaid.join(' | ') + ')', streamSaid[1] === 'alert' && streamSaid[2].startsWith(sayError(EN['kafka.reset.lost'])));
    // A "success" without a job the server makes: no stream opened with it, said.
    for (const job of [undefined, '../x?y=1', 'AB'.repeat(32)]) {
        REPLY.stream_start = { status: 200, body: job === undefined ? { success: true } : { success: true, job: job } };
        const opened = sseAsked.length;
        streamSaid = await created('connectorResult', localForm);
        check('  a job that is not one (' + job + '): no stream opened, said (' + streamSaid.join(' | ') + ')', sseAsked.length === opened
            && streamSaid[1] === 'alert' && streamSaid[2].startsWith(sayError(EN['kafka.stream.failed'])));
    }
    delete REPLY.stream_start;

    SSE = sse(['progress', { step: 5, total: 8, percent: 62, message: 'Emptying', detail: '' }],
        ['error_event', { success: false, error: EN['server.kafka.reset.notStopped'] }]);
    const resetStopped = await page.evaluate(async () => {
        await executeFullCleanup();
        for (let i = 0; i < 50 && !document.getElementById('cleanupError').textContent; i++) await new Promise(r => setTimeout(r, 100));
        return [document.getElementById('cleanupError').textContent, document.getElementById('cleanupMessage').textContent,
            document.getElementById('confirmCleanupBtn').disabled];
    });
    check('a reset that stops: its reason as an alert in its window, the button usable again (' + resetStopped.join(' | ') + ')',
        resetStopped[0] === '❌ ' + sayError(EN['server.kafka.reset.notStopped']) && resetStopped[1] === '' && resetStopped[2] === false);
    // The reset's stream ending with no word of its end (the server gone, the connection cut): said, never left waiting.
    SSE = '';
    const resetLost = await page.evaluate(async () => {
        await executeFullCleanup();
        for (let i = 0; i < 50 && !document.getElementById('cleanupError').textContent; i++) await new Promise(r => setTimeout(r, 100));
        return [document.getElementById('cleanupError').textContent, document.getElementById('cleanupError').getAttribute('role'),
            document.getElementById('confirmCleanupBtn').disabled];
    });
    check('a reset whose stream is lost: said as an alert in its window, the button usable again (' + resetLost.join(' | ') + ')',
        resetLost[0] === '❌ ' + sayError(EN['kafka.reset.lost']) && resetLost[1] === 'alert' && resetLost[2] === false);
    decline.push(...declined);
    await page.evaluate(() => { for (const id of ['connectorResult', 'presetResult']) document.getElementById(id).innerHTML = ''; });

    // Orphan topics with no connector (after the full reset, 05/12/2026): no topic can be judged, and that is said as
    // information. It came back as an error, shown in red.
    API.orphan_topics = { success: true, orphans: [], live: 0, noConnector: true };
    await page.evaluate(() => orphanScan());
    await page.waitForFunction(() => !document.querySelector('#orphan-result .fa-spinner'));
    const orphanBox = await page.$eval('#orphan-result', e => [!!e.querySelector('.alert-info'), !!e.querySelector('.text-danger, .alert-danger, .alert-success'), e.textContent.trim()]);
    check('orphan topics with no connector: said as information, nothing offered: ' + orphanBox[2], orphanBox[0] && !orphanBox[1]
        && orphanBox[2] === EN['kafka.orphan.noConnector'] && !await page.$('#orphan-result [data-action="orphanDelete"]'));

    // The snapshot's card in the pages' shape (PAGES-SHAPE.md, 06/12/2026): each refusal said where its result goes
    // (role=alert), a size the server could not measure said as unknown (until then "0.0 GB" and "NaN GB"), the space's
    // table with its caption and its row headers, the orphans' list gone once a deletion has run.
    const errorText = text => fill(EN['common.error'], 'message', text);
    let snapSay = await page.evaluate(async () => {
        await snapProgress();
        const t = document.querySelector('#snap-result table');
        return [t && t.querySelector('caption.visually-hidden') ? t.querySelector('caption').textContent : '',
            t ? [...t.querySelectorAll('th[scope="row"]')].map(h => h.textContent) : [], t ? [...t.querySelectorAll('td')].map(d => d.textContent) : []];
    });
    check('the space: a table with its caption and a header for each row, the sizes in GB, how full in % (' + JSON.stringify(snapSay) + ')',
        snapSay[0] === EN['kafka.snap.spaceCaption'] && JSON.stringify(snapSay[1]) === JSON.stringify([EN['kafka.snap.diskData'], EN['kafka.snap.free']])
        && snapSay[2][0] === '2.0 GB' && snapSay[2][1] === '10.0 GB ' + fill(EN['kafka.snap.fsUsed'], 'pct', '40%'));
    REPLY.snapshot_progress = { status: 200, body: { success: true, freeMb: 512, connectors: [], phaseLog: '' } };
    snapSay = await page.evaluate(async () => {
        await snapProgress();
        return [...document.querySelectorAll('#snap-result table td')].map(d => d.textContent);
    });
    check('  sizes the server could not measure: "?", never 0 or NaN (' + JSON.stringify(snapSay) + ')',
        snapSay[0] === '?' && snapSay[1] === '0.5 GB ' + fill(EN['kafka.snap.fsUsed'], 'pct', '?'));
    REPLY.snapshot_progress = { status: 503, body: { success: false, error: EN['server.kafka.connect.noAnswer8083'] } };
    snapSay = await page.evaluate(async () => {
        await snapProgress();
        const a = document.querySelector('#snap-result [role="alert"]');
        return a ? a.textContent : '';
    });
    check('the progress refused (Connect down): its reason (role=alert) (' + snapSay + ')', snapSay === EN['server.kafka.connect.noAnswer8083']);
    delete REPLY.snapshot_progress;
    REPLY.snapshot_phase = { status: 404, body: { success: false, error: fill(EN['server.kafka.conn.notFound'], 'name', 'mysql-db_shop-connector') } };
    snapSay = await page.evaluate(async () => {
        await snapProgress();
        await snapPhase('mysql-db_shop-connector');
        const a = document.getElementById('phase-mysql-db_shop-connector').querySelector('[role="alert"]');
        return a ? a.textContent : '';
    });
    check('a phase refused (no such connector): its reason where the phase goes (role=alert) (' + snapSay + ')',
        snapSay === fill(EN['server.kafka.conn.notFound'], 'name', 'mysql-db_shop-connector'));
    delete REPLY.snapshot_phase;
    REPLY.orphan_topics = { status: 409, body: { success: false, error: EN['server.kafka.topicsOf.oddName'] } };
    snapSay = await page.evaluate(async () => {
        await orphanScan();
        const a = document.querySelector('#orphan-result [role="alert"]');
        return [a ? a.textContent : '', !!document.querySelector('#orphan-result [data-action="orphanDelete"]')];
    });
    check('the orphans\' scan refused (a name the panel does not accept): its reason (role=alert), nothing offered (' + JSON.stringify(snapSay) + ')',
        snapSay[0] === EN['server.kafka.topicsOf.oddName'] && !snapSay[1]);
    delete REPLY.orphan_topics;
    API.orphan_topics = { success: true, orphans: ['db_shop.db_shop.old', 'db_shop.db_shop.gone'], live: 3 };
    const someFailed = fill(EN['server.kafka.orphans.someFailed'], 'n', 1);
    REPLY.orphan_topics_delete = { status: 500, body: { success: false, error: someFailed, output: '  deleted: db_shop.db_shop.old\n  NOT deleted: db_shop.db_shop.gone\n' } };
    snapSay = await page.evaluate(async () => {
        await orphanScan();
        const offered = !!document.querySelector('#orphan-result [data-action="orphanDelete"]');
        await orphanDelete();
        const a = document.querySelector('#snap-result [role="alert"]');
        const pre = document.querySelector('#snap-result pre');
        return [offered, a ? a.textContent : '', pre ? pre.textContent : '', document.getElementById('orphan-result').innerHTML,
            !!document.querySelector('#snap-result [role="status"]')];
    });
    check('a deletion not all done: its reason (role=alert) and the steps, the list offered before gone, no "deleted" said (' + JSON.stringify(snapSay) + ')',
        snapSay[0] && snapSay[1] === errorText(someFailed) && snapSay[2] === '  deleted: db_shop.db_shop.old\n  NOT deleted: db_shop.db_shop.gone\n'
        && snapSay[3] === '' && !snapSay[4] && calls.filter(c => c.action === 'orphan_topics_delete').pop().confirm === 'DELETE');
    const deletionBusy = 'Another operation on Kafka is running: a change to Kafka\'s topics. Try again when it ends.';
    REPLY.orphan_topics_delete = { status: 409, body: { success: false, error: deletionBusy } };
    snapSay = await page.evaluate(async () => {
        await orphanDelete();
        const a = document.querySelector('#snap-result [role="alert"]');
        return [a ? a.textContent : '', !!document.querySelector('#snap-result pre')];
    });
    check('  refused (another Kafka operation): its reason (role=alert), no steps (' + JSON.stringify(snapSay) + ')',
        snapSay[0] === errorText(deletionBusy) && !snapSay[1]);
    REPLY.orphan_topics_delete = { status: 200, body: { success: true, deleted: 2, output: '  deleted: a\n  deleted: b\n' } };
    snapSay = await page.evaluate(async () => {
        await orphanDelete();
        const s = document.querySelector('#snap-result [role="status"]');
        const pre = document.querySelector('#snap-result pre');
        return [s ? s.textContent : '', pre ? pre.textContent : '', !!document.querySelector('#snap-result [role="alert"]')];
    });
    check('  all deleted: said as such (role=status) with the steps (' + JSON.stringify(snapSay) + ')',
        snapSay[0] === fill(EN['kafka.orphan.result'], 'ok', 2) && snapSay[1] === '  deleted: a\n  deleted: b\n' && !snapSay[2]);
    delete REPLY.orphan_topics_delete;
    API.orphan_topics = { success: true, orphans: [], live: 0, noConnector: true };

    // The settings (06/12/2026): a reading that fails is said where it is and leaves the boxes empty (until then they
    // showed Kafka's defaults or 1024 MB, as if they were the ones in use); the values go as typed, the server's reason
    // is said, the values already in use are said as such, and the most this machine allows is said in words.
    REPLY.get_broker_config = { status: 500, body: { success: false, error: EN['server.kafka.broker.noConfig'] } };
    REPLY.get_memory_config = { status: 500, body: { success: false, error: EN['server.kafka.mem.badFile'] } };
    const notRead = await page.evaluate(async () => {
        await loadBrokerConfig();
        await loadMemoryConfig();
        const b = document.querySelector('#brokerConfigResult [role="alert"]');
        const m = document.querySelector('#memoryConfigResult [role="alert"]');
        return [b ? b.textContent : '', m ? m.textContent : '',
            ['brokerMessageMaxBytes', 'brokerReplicaFetchMaxBytes', 'connectHeapMb', 'brokerHeapMb'].map(id => document.getElementById(id).value).join(''),
            document.getElementById('memoryTotalDisplay').textContent];
    });
    check('settings not read: each said where it is (role=alert), the boxes left empty, no total (' + JSON.stringify(notRead) + ')',
        notRead[0] === EN['server.kafka.broker.noConfig'] && notRead[1] === EN['server.kafka.mem.badFile'] && notRead[2] === '' && notRead[3] === '');
    delete REPLY.get_broker_config;

    // The memory the panel has not set (20/12/2026): Kafka installed by FreeBSD Web Panel, which wrote no record. Said
    // as it is, not as an error (until then "Kafka was not installed by the panel", red), and the heaps the installation
    // gives this machine offered in the boxes; with the memory not read, nothing offered; heaps in the record that the
    // services do not start with, said as such. The words stay: no "loaded" taking their place 3 seconds later.
    const memorySaid = async reply => {
        REPLY.get_memory_config = reply;
        return page.evaluate(async () => {
            await loadMemoryConfig();
            await new Promise(r => setTimeout(r, 3300));
            const box = document.querySelector('#memoryConfigResult');
            const s = box.querySelector('[role="status"]');
            // What is said, an alert there, its icon hidden, the two boxes, the total: an array (MockKeysTest).
            return [s ? s.textContent : '', !!box.querySelector('[role="alert"]'), !!box.querySelector('[role="status"] i[aria-hidden="true"]'),
                document.getElementById('connectHeapMb').value, document.getElementById('brokerHeapMb').value,
                document.getElementById('memoryTotalDisplay').textContent];
        });
    };
    let mem = await memorySaid({ status: 200, body: { success: true, set: false, connectHeapMb: 512, brokerHeapMb: 512, maxTotalMb: 3072 } });
    check('memory not set: said why (role=status, not an alert, its icon hidden), the installation\'s heaps offered, the most said ('
        + JSON.stringify(mem) + ')', mem[0] === EN['kafka.memory.notSet'] + ' ' + EN['kafka.memory.notSetOffered'] && !mem[1] && mem[2]
        && mem[3] === '512' && mem[4] === '512' && mem[5].includes('3072'));
    mem = await memorySaid({ status: 200, body: { success: true, set: false } });
    check('  the memory not read either: said why, nothing offered, no total (' + JSON.stringify(mem) + ')',
        mem[0] === EN['kafka.memory.notSet'] && !mem[1] && mem[3] === '' && mem[4] === '' && mem[5] === '');
    mem = await memorySaid({ status: 200, body: { success: true, set: true, inUse: false, connectHeapMb: 2048, brokerHeapMb: 1024, maxTotalMb: 6144 } });
    check('heaps in the record the services do not start with: said as such, the record\'s heaps in the boxes (' + JSON.stringify(mem) + ')',
        mem[0] === EN['kafka.memory.notInUse'] && !mem[1] && mem[3] === '2048' && mem[4] === '1024');
    mem = await memorySaid({ status: 200, body: { success: true, set: true, inUse: true, connectHeapMb: 1024, brokerHeapMb: 768, maxTotalMb: 3072 } });
    check('  in use: nothing said once "loaded" has gone (' + JSON.stringify(mem) + ')', mem[0] === '' && !mem[1] && mem[3] === '1024');
    delete REPLY.get_memory_config;
    await page.evaluate(async () => { await loadBrokerConfig(); await loadMemoryConfig(); });

    let sentBefore = calls.length;
    let noticesBefore2 = notices.length;
    await page.evaluate(async () => {
        document.getElementById('brokerMessageMaxBytes').value = '2097152';
        document.getElementById('brokerReplicaFetchMaxBytes').value = '1048576';
        await saveBrokerConfig();
    });
    const smallSaid = notices[notices.length - 1];
    check('the fetch under the message: said on the page, nothing sent', notices.length === noticesBefore2 + 1 && smallSaid.kind === 'warning'
        && smallSaid.message === EN['kafka.cfg.replicaTooSmall'] && !calls.slice(sentBefore).some(c => c.action === 'update_broker_config'));

    REPLY.update_broker_config = { status: 400, body: { success: false, error: EN['server.kafka.broker.range'] } };
    sentBefore = calls.length;
    const brokerRefused = await page.evaluate(async () => {
        document.getElementById('brokerMessageMaxBytes').value = '';
        document.getElementById('brokerReplicaFetchMaxBytes').value = '20971520';
        await saveBrokerConfig();
        const a = document.querySelector('#brokerConfigResult [role="alert"]');
        return a ? a.textContent : '';
    });
    const brokerSent = calls.slice(sentBefore).find(c => c.action === 'update_broker_config');
    check('the broker refused (400): the server\'s reason said (role=alert); the values went as typed, the empty one empty ('
        + JSON.stringify(brokerSent) + ')', brokerRefused === fill(EN['common.error'], 'message', EN['server.kafka.broker.range'])
        && !!brokerSent && brokerSent.messageMaxBytes === '' && brokerSent.replicaFetchMaxBytes === '20971520');
    REPLY.update_broker_config = { status: 200, body: { success: true, unchanged: true, message: EN['server.kafka.broker.unchanged'] } };
    const brokerSame = await page.evaluate(async () => {
        await loadBrokerConfig();
        await saveBrokerConfig();
        const ok = document.querySelector('#brokerConfigResult [role="status"]');
        return ok ? ok.textContent : '';
    });
    check('the broker\'s values already in use: said as such, never as saved (' + brokerSame + ')', brokerSame === EN['server.kafka.broker.unchanged']);
    REPLY.update_broker_config = { status: 200, body: { success: true, message: EN['server.kafka.broker.updated'] } };
    const brokerSaved = await page.evaluate(async () => {
        await saveBrokerConfig();
        const ok = document.querySelector('#brokerConfigResult [role="status"]');
        return ok ? ok.textContent : '';
    });
    check('the broker saved: said as saved (' + brokerSaved + ')', brokerSaved === EN['kafka.cfg.brokerSaved']);
    delete REPLY.update_broker_config;

    const tooMuch = fill(fill(EN['server.kafka.mem.tooMuch'], 'total', 4096), 'max', 3072);
    REPLY.update_memory_config = { status: 400, body: { success: false, error: tooMuch } };
    sentBefore = calls.length;
    const questionsBefore = dialogs.length;
    const memory = await page.evaluate(async () => {
        document.getElementById('connectHeapMb').value = '2048';
        document.getElementById('brokerHeapMb').value = '2048';
        updateMemoryTotal();
        const total = document.getElementById('memoryTotalDisplay');
        const shown = [total.textContent.trim(), total.className];
        document.getElementById('brokerHeapMb').value = '';
        updateMemoryTotal();
        shown.push(total.textContent);
        document.getElementById('brokerHeapMb').value = '2048';
        await saveMemoryConfig();
        const a = document.querySelector('#memoryConfigResult [role="alert"]');
        return shown.concat([a ? a.textContent : '']);
    });
    const memorySent = calls.slice(sentBefore).find(c => c.action === 'update_memory_config');
    const overText = fill(fill(EN['kafka.memory.total.html'], 'mb', 4096), 'gb', '4.0').replace(/<[^>]*>/g, '') + ' ' + fill(EN['kafka.memory.overMost'], 'max', 3072);
    check('the heaps over this machine\'s most: said in words, in red, while typed; nothing shown while one is empty ('
        + JSON.stringify(memory.slice(0, 3)) + ')', memory[0] === overText && memory[1].includes('text-danger') && memory[2] === '');
    check('the heaps refused (400): the server\'s reason said (role=alert), one question asked, the values as typed ('
        + JSON.stringify(memorySent) + ')', memory[3] === fill(EN['common.error'], 'message', tooMuch) && dialogs.length === questionsBefore + 1
        && !!memorySent && memorySent.connectHeapMb === '2048' && memorySent.brokerHeapMb === '2048');
    REPLY.update_memory_config = { status: 200, body: { success: true, unchanged: true, message: EN['server.kafka.mem.unchanged'] } };
    const memorySame = await page.evaluate(async () => {
        await loadMemoryConfig();
        await saveMemoryConfig();
        const ok = document.querySelector('#memoryConfigResult [role="status"]');
        return [ok ? ok.textContent : '', document.getElementById('memoryTotalDisplay').className];
    });
    check('the heaps already in use: said as such; the total within the most, not in red (' + memorySame.join(' | ') + ')',
        memorySame[0] === EN['server.kafka.mem.unchanged'] && memorySame[1].includes('text-info'));
    delete REPLY.update_memory_config;

    // The services (06/12/2026): a refusal said in a red notice with the server's reason, then the steps it ran; until
    // then a refusal said "Start failed: " with nothing after it, and a failed emptying of the logs looked like the logs.
    const logText = () => page.textContent('#activity-log');
    let noticesBefore3 = notices.length;
    const busyText = 'Another operation on Kafka is running: a change to Kafka\'s topics, just started. Try again when it ends.';
    REPLY.start_all = { status: 409, body: { success: false, error: busyText } };
    await page.evaluate(() => startAll());
    let said3 = notices.slice(noticesBefore3);
    check('start refused (409): the reason in a red notice and in the log (' + JSON.stringify(said3) + ')', said3.length === 1
        && said3[0].kind === 'danger' && said3[0].message === fill(EN['common.error'], 'message', busyText)
        && (await logText()).includes(fill(EN['common.error'], 'message', busyText)));
    noticesBefore3 = notices.length;
    REPLY.start_all = { status: 500, body: { success: false, error: EN['server.kafka.svc.notStarted'], output: '### Starting Kafka\nKAFKA STEPS' } };
    await page.evaluate(() => startAll());
    said3 = notices.slice(noticesBefore3);
    let shownLog = await logText();
    check('start not ending as asked (500): the reason said, then the steps under the errors\' title', said3.length === 1
        && said3[0].message === fill(EN['common.error'], 'message', EN['server.kafka.svc.notStarted'])
        && shownLog.includes(EN['kafka.startErrors'] + '\n### Starting Kafka\nKAFKA STEPS'));
    noticesBefore3 = notices.length;
    REPLY.start_all = { status: 200, body: { success: true, output: 'STARTED STEPS' } };
    await page.evaluate(() => startAll());
    check('started: the steps under the done title, no notice', notices.length === noticesBefore3
        && (await logText()).includes(EN['kafka.startDone'] + '\nSTARTED STEPS'));
    delete REPLY.start_all;
    REPLY.stop_all = { status: 500, body: { success: false, error: EN['server.kafka.svc.notStopped'], output: 'STOP STEPS' } };
    noticesBefore3 = notices.length;
    await page.evaluate(() => stopAll());
    said3 = notices.slice(noticesBefore3);
    check('stop not ending as asked: the reason said, the steps under the warnings\' title', said3.length === 1
        && said3[0].message === fill(EN['common.error'], 'message', EN['server.kafka.svc.notStopped'])
        && (await logText()).includes(EN['kafka.stopWarnings'] + '\nSTOP STEPS'));
    delete REPLY.stop_all;
    REPLY.clear_logs = { status: 500, body: { success: false, error: EN['server.kafka.logs.clearFailed'] } };
    const keptBefore = await logText();
    noticesBefore3 = notices.length;
    await page.evaluate(() => clearLogs());
    said3 = notices.slice(noticesBefore3);
    shownLog = await logText();
    check('the logs not emptied: said, and the page\'s log not wiped as if they had been', said3.length === 1
        && said3[0].message === fill(EN['common.error'], 'message', EN['server.kafka.logs.clearFailed'])
        && shownLog.includes(keptBefore.split('\n')[0]) && !shownLog.startsWith(EN['kafka.ready']));
    REPLY.clear_logs = { status: 200, body: { success: true, output: 'CLEARED COUNTS' } };
    await page.evaluate(() => clearLogs());
    shownLog = await logText();
    check('the logs emptied: the page\'s log started again, with the counts', shownLog.includes(EN['kafka.clearLogsTitle'] + '\nCLEARED COUNTS')
        && !shownLog.includes('STOP STEPS'));
    delete REPLY.clear_logs;
    REPLY.health_check = { status: 500, body: { success: false, error: EN['server.kafka.unavailable'] } };
    const healthSaid = await page.evaluate(async () => {
        await runHealthCheck();
        const a = document.querySelector('#health-result [role="alert"]');
        return a ? a.textContent : '';
    });
    check('the health check refused: its reason where its rows go (role=alert): ' + healthSaid,
        healthSaid === fill(EN['common.error'], 'message', EN['server.kafka.unavailable']));
    REPLY.health_check = { status: 200, body: { success: true, checks: [{ name: 'Kafka port (9092)', status: 'ok', detail: 'RUNNING' },
        { name: ODD, status: 'fail', detail: '<b>x</b>' }] } };
    const healthRows = await page.evaluate(async () => {
        await runHealthCheck();
        return [document.querySelectorAll('#health-result tbody tr').length, !!document.querySelector('#health-result b'),
            document.querySelector('#health-result tbody').textContent];
    });
    check('the health check\'s rows, their words as text (' + JSON.stringify(healthRows) + ')', healthRows[0] === 2 && !healthRows[1]
        && healthRows[2].includes('<b>x</b>') && healthRows[2].includes(ODD));
    delete REPLY.health_check;
    // The checks' tables (06/12/2026): each row's outcome in words for a screen reader, with headers and a caption;
    // until then it was only the colour of an icon hidden from them.
    const rowsSaid = await page.evaluate(() => {
        const table = document.querySelector('#health-result table');
        return [table.querySelector('caption') ? table.querySelector('caption').textContent : '',
            Array.from(table.querySelectorAll('thead th[scope="col"]')).map(h => h.textContent),
            Array.from(table.querySelectorAll('tbody tr')).map(r => r.querySelector('.visually-hidden').textContent + '|' + r.querySelector('th[scope="row"]').textContent)];
    });
    check('the health check\'s table: caption, headers, each outcome in words (' + JSON.stringify(rowsSaid) + ')',
        rowsSaid[0] === EN['kafka.health.title'] && JSON.stringify(rowsSaid[1]) === JSON.stringify([EN['kafka.check.colOutcome'], EN['kafka.check.colCheck'], EN['kafka.check.colDetail']])
        && JSON.stringify(rowsSaid[2]) === JSON.stringify([EN['kafka.check.ok'] + '|Kafka port (9092)', EN['kafka.check.fail'] + '|' + ODD]));
    REPLY.migration_sizing = { status: 500, body: { success: false, error: EN['server.kafka.sizing.failed'] } };
    REPLY.migration_preflight = { status: 409, body: { success: false, error: busyText } };
    const migSaid = await page.evaluate(async () => {
        await migSizing();
        await migPreflight();
        const s = document.querySelector('#mig-sizing [role="alert"]');
        const p = document.querySelector('#mig-preflight [role="alert"]');
        return [s ? s.textContent : '', p ? p.textContent : ''];
    });
    check('the sizing and the preflight refused: each reason where its result goes (role=alert) (' + JSON.stringify(migSaid) + ')',
        migSaid[0] === fill(EN['common.error'], 'message', EN['server.kafka.sizing.failed']) && migSaid[1] === fill(EN['common.error'], 'message', busyText));
    REPLY.migration_verify = { status: 200, body: { success: true, checks: [{ name: 'Storage in KRaft format', status: 'warn', detail: 'version=1' }] } };
    const verifySaid = await page.evaluate(async () => {
        await migVerify();
        const t = document.querySelector('#mig-verify table');
        return t ? [t.querySelector('caption').textContent, t.querySelector('tbody .visually-hidden').textContent] : [];
    });
    check('the check after the move: its table captioned with its step, the warning in words (' + JSON.stringify(verifySaid) + ')',
        verifySaid[0] === EN['kafka.mig.step4'] && verifySaid[1] === EN['kafka.check.warn']);
    delete REPLY.migration_sizing;
    delete REPLY.migration_preflight;
    delete REPLY.migration_verify;

    // The move's actions refused (PAGES-SHAPE.md, 06/12/2026): each reason where its result goes (role=alert), the steps
    // it ran under it; done only when done (until then a refused lock said "unlocked", a refused compression went to the
    // log as set, and a job no longer known was asked about every two seconds for ever).
    const errorSaid = text => fill(EN['common.error'], 'message', text);
    REPLY.migration_lock_packages = { status: 409, body: { success: false, error: EN['server.kafka.lock.noPackage'] } };
    let migSay = await page.evaluate(async () => {
        await migLock(true);
        const a = document.querySelector('#mig-sizing [role="alert"]');
        return [a ? a.textContent : '', !!document.querySelector('#mig-sizing [role="status"]'), document.getElementById('activity-log').textContent.split('\n')[0]];
    });
    check('the lock refused (no package): its reason (role=alert), no state said, the log says it (' + JSON.stringify(migSay) + ')',
        migSay[0] === errorSaid(EN['server.kafka.lock.noPackage']) && !migSay[1] && migSay[2].endsWith('pkg lock: ' + EN['server.kafka.lock.noPackage']));
    REPLY.migration_lock_packages = { status: 500, body: { success: false, error: EN['server.kafka.lock.unchanged'], output: '### pkg lock kafka\nLOCK STEPS' } };
    migSay = await page.evaluate(async () => {
        await migLock(true);
        const a = document.querySelector('#mig-sizing [role="alert"]');
        return [a ? a.textContent : '', document.querySelector('#mig-sizing pre') ? document.querySelector('#mig-sizing pre').textContent : ''];
    });
    check('  not done: its reason and the step under it (' + JSON.stringify(migSay) + ')',
        migSay[0] === errorSaid(EN['server.kafka.lock.unchanged']) && migSay[1] === '### pkg lock kafka\nLOCK STEPS');
    REPLY.migration_lock_packages = { status: 200, body: { success: true, locked: true, output: 'LOCKED' } };
    migSay = await page.evaluate(async () => {
        await migLock(true);
        const s = document.querySelector('#mig-sizing [role="status"]');
        return [s ? s.textContent : '', !!document.querySelector('#mig-sizing [role="alert"]')];
    });
    check('  locked: said as such (role=status)', migSay[0] === EN['kafka.mig.locked'] && !migSay[1]);
    delete REPLY.migration_lock_packages;

    REPLY.migration_set_compression = { status: 400, body: { success: false, error: EN['server.kafka.compression.badType'] } };
    migSay = await page.evaluate(async () => {
        document.getElementById('mig-compression').value = 'zstd';
        await migSetCompression();
        const a = document.querySelector('#mig-sizing [role="alert"]');
        return [a ? a.textContent : '', document.getElementById('activity-log').textContent.split('\n')[0]];
    });
    check('the compression refused: its reason (role=alert), never logged as set (' + JSON.stringify(migSay) + ')',
        migSay[0] === errorSaid(EN['server.kafka.compression.badType']) && !migSay[1].includes(fill(EN['kafka.mig.compressionLog'], 'algo', 'zstd')));
    delete REPLY.migration_set_compression;

    REPLY.migration_backup = { status: 503, body: { success: false, error: EN['server.kafka.backup.connectDown'] } };
    migSay = await page.evaluate(async () => {
        await migBackup();
        const a = document.querySelector('#mig-backup [role="alert"]');
        return a ? a.textContent : '';
    });
    check('the backup refused (Connect down): its reason (role=alert) (' + migSay + ')', migSay === errorSaid(EN['server.kafka.backup.connectDown']));
    delete REPLY.migration_backup;

    const missing = fill(fill(EN['server.kafka.mig.backupMissing'], 'dir', '/root/kafka-migration-backup/20261206-120000'), 'list', 'mysql-db_new-connector');
    REPLY.migration_start = { status: 409, body: { success: false, error: missing } };
    migSay = await page.evaluate(async () => {
        await migStart();
        const a = document.querySelector('#mig-run [role="alert"]');
        return a ? a.textContent : '';
    });
    check('the move refused (a connector not in the backup): its reason under "not started" (role=alert)',
        migSay === EN['kafka.mig.notStarted'] + missing);
    REPLY.migration_start = { status: 200, body: { success: true, jobId: 'kafka-migration-1', backupDir: '/root/kafka-migration-backup/20261206-120000', async: true } };
    REPLY.kafka_job_status = { status: 404, body: { success: false, error: EN['server.kafka.job.notFound'] } };
    const asksBefore = calls.filter(c => c.action === 'kafka_job_status').length;
    await page.evaluate(() => migStart());
    await page.waitForTimeout(4500);
    migSay = await page.evaluate(() => {
        const a = document.querySelector('#mig-run [role="alert"]');
        return a ? a.textContent : '';
    });
    const asks = calls.filter(c => c.action === 'kafka_job_status').length - asksBefore;
    check('a job no longer known: said (role=alert), and asked about once, not every two seconds (' + asks + ', ' + migSay + ')',
        asks === 1 && migSay === errorSaid(EN['server.kafka.job.notFound']));
    delete REPLY.migration_start;
    delete REPLY.kafka_job_status;

    REPLY.migration_restore_connectors = { status: 500, body: { success: false, error: fill(EN['server.kafka.restore.someFailed'], 'n', 2), output: 'RESTORE STEPS' } };
    migSay = await page.evaluate(async () => {
        await migRestore();
        const a = document.querySelector('#mig-verify [role="alert"]');
        return [a ? a.textContent : '', document.querySelector('#mig-verify pre') ? document.querySelector('#mig-verify pre').textContent : ''];
    });
    check('the restore not done for two: its reason (role=alert) and the steps (' + JSON.stringify(migSay) + ')',
        migSay[0] === errorSaid(fill(EN['server.kafka.restore.someFailed'], 'n', 2)) && migSay[1] === 'RESTORE STEPS');
    REPLY.migration_restore_connectors = { status: 200, body: { success: true, restored: 1, already: 2, output: 'MADE' } };
    migSay = await page.evaluate(async () => {
        await migRestore();
        const s = document.querySelector('#mig-verify [role="status"]');
        return s ? s.textContent : '';
    });
    check('  done: the counts said (role=status) (' + migSay + ')', migSay === fill(fill(EN['kafka.mig.restoreResult'], 'ok', 1), 'already', 2));
    delete REPLY.migration_restore_connectors;

    const blockedText = fill(EN['server.kafka.preflightBlocking'], 'list', '\n  - Heap: not set\n  - Script: old');
    REPLY.kafka_upgrade_4x = { status: 409, body: { success: false, error: blockedText } };
    migSay = await page.evaluate(async () => {
        await kafkaUpgrade4x();
        const a = document.querySelector('#mig-upgrade [role="alert"]');
        return a ? [a.textContent, a.querySelectorAll('br').length] : ['', 0];
    });
    check('the upgrade refused (two blocking checks): its reason under "not started" (role=alert), a line each (' + JSON.stringify(migSay) + ')',
        migSay[0] === EN['kafka.up.notStarted'] + blockedText.replace(/\n/g, '') && migSay[1] === 3);
    delete REPLY.kafka_upgrade_4x;
    REPLY.kafka_uninstall_preview = { status: 500, body: { success: false, error: EN['server.kafka.unavailable'] } };
    const askedBefore = dialogs.length;
    migSay = await page.evaluate(async () => {
        await kafkaUninstall();
        const a = document.querySelector('#kafka-uninstall-run [role="alert"]');
        return a ? a.textContent : '';
    });
    check('the uninstall\'s preview refused: its reason (role=alert), nothing asked (' + migSay + ')',
        migSay === errorSaid(EN['server.kafka.unavailable']) && dialogs.length === askedBefore);
    delete REPLY.kafka_uninstall_preview;

    REPLY.repair = { status: 409, body: { success: false, error: EN['server.kafka.repair.noPackage'] } };
    noticesBefore3 = notices.length;
    await page.evaluate(() => runRepair());
    said3 = notices.slice(noticesBefore3);
    check('the repair refused (no package): said in a red notice', said3.length === 1
        && said3[0].message === fill(EN['common.error'], 'message', EN['server.kafka.repair.noPackage']));
    delete REPLY.repair;
    await page.waitForTimeout(2500);

    // A window over another: the confirmation of who you are, asked while the connector's form is open (on the real
    // panel it opened behind the form, and the creation stayed at "Connecting..." with nothing to press).
    await page.evaluate(() => new bootstrap.Modal(document.getElementById('addConnectorModal')).show());
    await page.waitForSelector('#addConnectorModal.show');
    await page.waitForTimeout(400);
    page.evaluate(() => { window.panelConfirmIdentity(); }).catch(() => {});
    await page.waitForSelector('#panelConfirmModal.show');
    await page.waitForTimeout(500);
    // [the confirmation is on top, the form is below it]: plain values, so that no key of its own is made up here.
    const [confirmOnTop, formBelow] = await page.evaluate(() => {
        const box = document.querySelector('#panelConfirmModal .modal-content').getBoundingClientRect();
        const top = document.elementFromPoint(box.left + box.width / 2, box.top + 20);
        const form = document.querySelector('#addConnectorModal .modal-content').getBoundingClientRect();
        const formCorner = document.elementFromPoint(form.left + 10, form.bottom - 10);
        return [!!top && !!top.closest('#panelConfirmModal'), !!formCorner && !formCorner.closest('#addConnectorModal')];
    });
    check('the confirmation of who you are opens on top of the connector\'s form, the form below it', confirmOnTop && formBelow);
    await page.keyboard.press('Escape');
    await page.waitForFunction(() => !document.querySelector('#panelConfirmModal.show'));
    await page.waitForTimeout(500);
    const [zIndexLeft, formOnTop] = await page.evaluate(() => {
        const form = document.querySelector('#addConnectorModal .modal-content').getBoundingClientRect();
        const centre = document.elementFromPoint(form.left + form.width / 2, form.top + 40);
        return [document.getElementById('panelConfirmModal').style.zIndex, !!centre && !!centre.closest('#addConnectorModal')];
    });
    check('closed with Esc: the form is on top again, the confirmation back in its place', zIndexLeft === '' && formOnTop);
    await page.evaluate(() => bootstrap.Modal.getInstance(document.getElementById('addConnectorModal')).hide());
    await page.waitForTimeout(500);
    check('the full reset asks for the English word: ' + (await page.textContent('#fullCleanupModal code')).trim(),
        (await page.textContent('#fullCleanupModal code')).trim() === EN['kafka.reset.word']
        && await resetEnabledWith(page, EN['kafka.reset.word']) && !await resetEnabledWith(page, IT['kafka.reset.word'])
        && !await resetEnabledWith(page, EN['kafka.reset.word'].toLowerCase()) && !await resetEnabledWith(page, ''));
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);

    console.log('\n== In Italian ==');
    lang = 'it';
    errors = [];
    await load();
    check('services: ' + await page.textContent('#kafka-status'), await page.textContent('#kafka-status') === IT['kafka.running']);
    check('internal topics: ' + (await page.textContent('#topics-list button[data-bs-target="#it-collapse"]')).trim(),
        (await page.textContent('#topics-list button[data-bs-target="#it-collapse"]')).trim() === fill(IT['kafka.topics.internal'], 'n', 2));
    check('presets: the included tables', (await page.textContent('#presets-list')).includes(fill(IT['kafka.preset.included.other'], 'n', 2)));
    check('memory: ' + (await page.textContent('#memoryTotalDisplay')).trim(), (await page.textContent('#memoryTotalDisplay')).trim() === memoryTotal(IT));
    await page.selectOption('#mig-compression', 'snappy');
    await page.waitForTimeout(1500);
    check('the compression confirmation in Italian', dialogs.some(d => d.startsWith(compressionQuestion(IT, 'snappy')))
        && calls.filter(c => c.action === 'migration_set_compression').pop().type === 'snappy');
    check('the full reset asks for the Italian word: ' + (await page.textContent('#fullCleanupModal code')).trim(),
        (await page.textContent('#fullCleanupModal code')).trim() === IT['kafka.reset.word']
        && await resetEnabledWith(page, IT['kafka.reset.word']) && !await resetEnabledWith(page, EN['kafka.reset.word']));
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    check('no browser window (alert, confirm, prompt)' + (browserWindows.length ? ': ' + browserWindows.join(' | ') : ''), browserWindows.length === 0);

    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
