// Database descriptions in the web panel's pages, in Chromium. A description with HTML, double
// quotes and a single quote in it (it could be saved before creation checked it) must stay text:
// in the menus of SQL Import, SQL Export, Empty database and Kafka (databaseOption, shared) and in
// the database list (cell, title, edit button). The menus used to put it in innerHTML and the edit
// button inside an onclick.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/database-descriptions-browser-test.js $D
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

const LANG_TITLE = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'src', 'main', 'resources', 'lang', 'en.json'), 'utf8'))['dbList.desc.title'];
const HOSTILE = '<img src=x onerror="window.__xss=1"> "\'); window.__xss=2; (\' end';
const USERS = [
    { id: 1, database: 'db_shop', username: 'u_shop', description: HOSTILE },
    { id: 2, database: 'db_blog', username: 'u_blog', description: '' },
];
// The English pages (name.en.html): the description must stay text whatever the language.
const PAGES = { '/sql-import': 'sqlimport', '/sql-export': 'sqlexport', '/truncate-database': 'truncatedatabase',
    '/kafka': 'kafka', '/list-db': 'listmysqluserdb' };

/** The saves the list page sent, with the token of their header, and what the server answers. */
let saved = [], saveReply = { success: true, message: 'Description updated.' };

function json(route, body) {
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
}

async function serve(route) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (PAGES[p]) {
        const f = path.join(pages, PAGES[p] + '.en.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/') || p.startsWith('/cm/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p === '/api/sql/databases') return json(route, { success: true, users: USERS });
    if (p === '/kafka_api') {
        const body = JSON.parse(req.postData() || '{}');
        if (body.action === 'get_mysql_users') return json(route, { success: true, users: USERS.map(u => Object.assign({ password: 'x', host: 'localhost' }, u)) });
        return json(route, { success: false });
    }
    if (p === '/update_mysql_description') {
        saved.push({ body: JSON.parse(req.postData() || '{}'), token: req.headers()['x-csrf-token'] });
        return json(route, saveReply);
    }
    if (p === '/get_mysql_user_db_list') return json(route, USERS.map(u => ({ database: u.database, user: u.username, password: 'x', description: u.description })));
    return json(route, { success: false });
}

/** No HTML from the description became an element, and no script ran. */
async function clean(page) {
    return page.evaluate(() => window.__xss === undefined && !document.querySelector('img[src="x"]'));
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    const ctx = await browser.newContext({ viewport: { width: 1366, height: 900 } });
    await ctx.route('**/*', serve);
    const page = await ctx.newPage();
    // The pages served with the strict policy (strict-policy.js): every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    let errors = [];
    page.on('pageerror', e => errors.push(String(e)));
    page.on('dialog', d => d.dismiss());

    for (const [url, name] of [['/sql-import', 'SQL Import'], ['/sql-export', 'SQL Export'], ['/truncate-database', 'Empty database']]) {
        console.log('\n== ' + name + ' ==');
        errors = [];
        await page.goto(BASE + url);
        await page.waitForSelector('#databaseSelect option[value="db_shop"]', { state: 'attached' });
        const options = await page.$$eval('#databaseSelect option', o => o.map(x => ({ v: x.value, t: x.textContent, u: x.dataset.username })));
        const shop = options.find(x => x.v === 'db_shop');
        check('the db_shop option: name, user and description as text', shop && shop.t === 'db_shop (u_shop) - ' + HOSTILE && shop.u === 'u_shop');
        check('no description, no dash', options.some(x => x.v === 'db_blog' && x.t === 'db_blog (u_blog)'));
        check('no element and no script from the description', await clean(page));
        check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    }
    await page.selectOption('#databaseSelect', 'db_shop');
    // The phrase is the panel's own, the same in every language (EmptyDatabase.confirmation()): not a translated text.
    check('Empty database: the confirmation text takes the user from the option',
        await page.textContent('#confirmTextDisplay') === 'EMPTY DATABASE db_shop OF USER u_shop');

    console.log('\n== Kafka ==');
    errors = [];
    await page.goto(BASE + '/kafka');
    await page.waitForSelector('#dbConnection option[value="0"]', { state: 'attached' });
    const kafka = await page.$$eval('#dbConnection option', o => o.map(x => ({ v: x.value, t: x.textContent })));
    check('option 0 is db_shop, with the description as text', kafka.some(x => x.v === '0' && x.t === 'db_shop (u_shop) - ' + HOSTILE));
    check('no element and no script from the description', await clean(page));
    check('no error from databaseOption', !errors.some(e => e.includes('databaseOption')));

    console.log('\n== Database list ==');
    errors = [];
    await page.goto(BASE + '/list-db');
    await page.waitForSelector('#mysqlUsersTable .description-text');
    const cell = page.locator('#mysqlUsersTable tr').first();
    check('the cell shows the description as it is', await cell.locator('.description-text').textContent() === HOSTILE);
    check('and so does the title: the double quotes do not close the attribute', await cell.locator('.description-text').getAttribute('title') === HOSTILE);
    check('no element and no script from the description', await clean(page));
    const pen = cell.locator('button.edit-desc-btn');
    check('the pen is a button, named with its database (it was an icon a keyboard never reached)',
        await pen.count() === 1 && await pen.getAttribute('aria-label') === LANG_TITLE + ': db_shop');
    // From the keyboard; a pen that is no button (as before 06/12/2026) is clicked, so the checks below still run.
    if (await pen.count() === 1) { await pen.focus(); await page.keyboard.press('Enter'); }
    else await cell.locator('.edit-desc-btn').click();
    await page.waitForSelector('#editDescModal.show');
    check('opened from the keyboard, its window named by its title',
        await page.getAttribute('#editDescModal', 'aria-labelledby') === 'editDescModalTitle'
        && (await page.textContent('#editDescModalTitle')).trim() === LANG_TITLE);
    check('Edit: the database, the user and the whole description in the field', await page.textContent('#editDescDb') === 'db_shop'
        && await page.textContent('#editDescUser') === 'u_shop' && await page.inputValue('#newDescription') === HOSTILE);
    check('the single quote in the description closed no string', await clean(page));
    await page.click('#confirmEditDesc');
    check('saving the old description as it is: the field says it is not allowed, nothing sent',
        saved.length === 0 && await page.$eval('#newDescription', e => !e.validity.valid));
    await page.fill('#newDescription', ' Shop');
    await page.click('#confirmEditDesc');
    check('a space at its start: refused by the field too, nothing sent (rule r4: never trimmed)', saved.length === 0);
    saveReply = { success: false, error: 'The description was not saved.' };
    await page.fill('#newDescription', 'Shop orders (prod)');
    await page.click('#confirmEditDesc');
    await page.waitForFunction(() => document.body.innerText.includes('The description was not saved.'), null, { timeout: 5000 }).catch(() => {});
    check('a valid one: one request, the CSRF token in its header and not in the body',
        saved.length === 1 && saved[0].token === 'csrf-test' && !('csrf_token' in saved[0].body)
        && saved[0].body.database === 'db_shop' && saved[0].body.username === 'u_shop' && saved[0].body.description === 'Shop orders (prod)');
    check('  the server\'s refusal said with its "error" text', (await page.textContent('body')).includes('The description was not saved.'));
    check('no JavaScript errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
    check('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    check('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);

    await browser.close();
    console.log(failures === 0 ? '\nAll checks passed.' : '\nFailed checks: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})();
