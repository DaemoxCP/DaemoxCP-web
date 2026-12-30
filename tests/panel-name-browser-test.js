// "The panel's name" (Server page) and its notice on the Home, in Chromium, in both languages, on a computer and on a phone:
// the name the panel has; opened with another one, what that means and one button that makes it the panel's; the request
// carries no name (the server reads the one of the page's address); what happens to the old name; a refusal; the keyboard.
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/panel-name-browser-test.js $D
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
const BASE = 'http://panel.test';
let failed = 0;
function check(what, ok, detail) {
    console.log((ok ? '  OK   ' : '  FAILED ') + what + (ok || !detail ? '' : '\n         ' + detail));
    if (!ok) failed++;
}
const XSS = '<img src=x onerror="window.injected=1">';
let LANG = 'en', TEXTS = {};
const say = (key, values) => TEXTS[key].replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) => (values && name in values) ? String(values[name]) : all);

let state, refuse, openedAs;
const asked = [];
function fresh() {
    asked.length = 0;
    refuse = false;
    openedAs = 'new.example.net';
    state = { success: true, name: 'old.example.net', other: 'new.example.net', oldStays: false };
}
function json(route, body) { return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) }); }
async function serve(route) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === '/server' || p === '/') {
        const file = (p === '/' ? 'home' : 'server') + (LANG === 'it' ? '' : '.' + LANG);
        const html = fs.readFileSync(path.join(pages, file + '.html'), 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(file), body: html });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p === '/stats') return json(route, { success: true, services: {}, openedAs: openedAs });
    const body = req.postData() ? JSON.parse(req.postData()) : null;
    if (p !== '/system_api' || !body) return json(route, { success: true });
    if (body.action === 'panel_name_status') return json(route, state);
    if (body.action === 'panel_name') {
        asked.push(body);
        if (refuse) return json(route, { success: false, error: 'The name could not be saved.' + XSS });
        state = { success: true, name: 'new.example.net' };
        return json(route, { ...state, changed: true });
    }
    return json(route, { success: false, error: 'not in this test' });
}

(async () => {
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM || '/opt/pw-browsers/chromium' });
    for (const lang of ['en', 'it']) for (const wide of [true, false]) {
        LANG = lang;
        TEXTS = JSON.parse(fs.readFileSync(path.join(resources, 'lang', lang + '.json'), 'utf8'));
        fresh();
        const where = lang + (wide ? ', computer' : ', phone');
        console.log('== ' + where);
        const ctx = await browser.newContext({ viewport: wide ? { width: 1280, height: 900 } : { width: 320, height: 640 } });
        await ctx.route('**/*', serve);
        const page = await ctx.newPage();
        const errors = [];
        page.on('pageerror', e => errors.push(e.message));
        const refusals = await recordRefusals(page);
        const text = s => page.locator(s).innerText();
        const wideness = () => page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);

        await page.goto(BASE + '/');
        await page.waitForSelector('#nameAlert:not(.start-hidden)');
        check(where + ': the Home says the panel was opened with another name', (await text('#nameAlertTitle')) === say('home.panelName.title', { name: 'new.example.net' }));
        check(where + ': and leads to the card', await page.getAttribute('#nameAlert a', 'href') === '/server#panel-name');
        check(where + ': nothing goes out of the Home', await wideness() <= 0, String(await wideness()));
        openedAs = '';
        await page.reload();
        await page.waitForFunction(() => document.getElementById('vhostCount').textContent.trim() !== '');
        check(where + ': opened with its own name, no notice', await page.locator('#nameAlert').isHidden());

        await page.goto(BASE + '/server#panel-name');
        await page.waitForSelector('#name-change');
        check(where + ': the name it has', (await text('#name-now')) === say('panelName.now', { name: 'old.example.net' }));
        const card = await text('#name-other');
        check(where + ': the name it was opened with, and that the old one stops opening it',
            card.includes(say('panelName.openedAs', { other: 'new.example.net', name: 'old.example.net' })) && card.includes(say('panelName.oldCloses', { name: 'old.example.net' })));
        if (process.argv[3]) await page.locator('#panel-name').screenshot({ path: path.join(process.argv[3], 'panel-name-' + lang + (wide ? '' : '-phone') + '.png') });
        refuse = true;
        await page.click('#name-change');
        await page.waitForSelector('#name-result .alert-danger');
        check(where + ': a refusal in the server\'s words, the button still there', (await text('#name-result')).includes('The name could not be saved.' + XSS)
            && await page.locator('#name-change').isEnabled());
        refuse = false;
        asked.length = 0;
        await page.focus('#name-change');
        await page.keyboard.press('Enter');
        await page.waitForSelector('#name-result .alert-success');
        check(where + ': asked once, without a name in it', asked.length === 1 && Object.keys(asked[0]).every(k => ['action', 'csrf_token'].includes(k)), JSON.stringify(asked));
        check(where + ': done, the new name shown, nothing more to choose', (await text('#name-result')).includes(say('panelName.done', { name: 'new.example.net' }))
            && (await text('#name-now')) === say('panelName.now', { name: 'new.example.net' }) && await page.locator('#name-change').count() === 0);
        state = { success: true, name: 'old.example.net', other: 'new.example.net', oldStays: true };
        await page.reload();
        await page.waitForSelector('#name-change');
        check(where + ': the old name has a passkey too: it says it goes on opening the panel', (await text('#name-other')).includes(say('panelName.oldStays', { name: 'old.example.net' })));
        check(where + ': nothing goes out of the screen', await wideness() <= 0, String(await wideness()));
        check(where + ': no error, nothing injected, nothing refused by the page\'s policy', errors.length === 0 && !(await page.evaluate(() => window.injected)) && refusals.length === 0,
            errors.concat(refusals.map(String)).join(' '));
        await ctx.close();
    }
    await browser.close();
    console.log(failed ? '\n' + failed + ' FAILED' : '\nALL OK');
    process.exit(failed ? 1 : 0);
})();
