// "Changed by hand" on the Server page, and its line on the Home, in Chromium, in English and in Italian, with the panel's
// answers simulated: what is written there beside what the panel would write, both as text; "leave mine" and "use the panel's",
// with its confirmation, the copy it names, a refusal; nothing changed by hand; long files; 320 px.
//
// Usage (from the project root): as server-dns-browser-test.js. The same as DaemoxCP Mail's.
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');
const { policyHeaders, recordRefusals } = require('./strict-policy');

const pages = process.argv[2], pictures = process.argv[3];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
const TEXTS = { en: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8')), it: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8')) };
const BASE = 'http://panel.test';
let failures = 0;
const check = (what, ok) => { console.log((ok ? '  OK     ' : '  FAILED ') + what); if (!ok) failures++; };

let lang = 'en', items = [], answer = null, statusFails = false, looked = 0;
const calls = [];
const ITEM = { id: 'other-users', where: '/etc/sysctl.conf', kept: false, gone: false, yours: ['security.bsd.see_other_uids=1'], panels: ['security.bsd.see_other_uids=0'] };

async function serve(route) {
    const req = route.request(), p = new URL(req.url()).pathname;
    const json = body => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
    if (p === '/server' || p === '/home') {
        const file = p.slice(1) + (lang === 'it' ? '' : '.' + lang);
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
    if (p === '/system_api' && req.method() === 'POST') {
        const body = JSON.parse(req.postData());
        if (body.action === 'hand_status') { if (body.now) looked++; return json(statusFails ? { success: false, error: 'not <b>read</b>' } : { success: true, items: items }); }
        if (body.action === 'hand_choose') { calls.push(body); return json(answer()); }
    }
    return json({ success: false, error: 'not simulated' });
}

(async () => {
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM || '/opt/pw-browsers/chromium' }).catch(() => chromium.launch());
    for (lang of ['en', 'it']) {
        const T = TEXTS[lang], say = (k, v) => Object.entries(v || {}).reduce((s, [a, b]) => s.split('{' + a + '}').join(String(b)), T[k]);
        console.log('== ' + lang + ' ==');
        const ctx = await browser.newContext({ viewport: { width: 1366, height: 1000 }, locale: lang === 'en' ? 'en-GB' : 'it-IT', timezoneId: 'Europe/Rome' });
        await ctx.route('**/*', serve);
        const page = await ctx.newPage();
        const errors = [];
        page.on('pageerror', e => errors.push(String(e)));
        const refusals = await recordRefusals(page);
        const state = page.locator('#by-hand-state'), list = page.locator('#by-hand-list'), kept = page.locator('#by-hand-kept-box');
        const until = async f => { for (let i = 0; i < 100; i++) { if (await f()) return true; await page.waitForTimeout(50); } return false; };
        const has = (where, words) => until(async () => (await where.innerText()).includes(words));
        const open = async (values, words) => { items = values; await page.goto(BASE + '/server'); return has(state, words); };
        const picture = async name => { if (pictures) await page.locator('#by-hand').screenshot({ path: path.join(pictures, 'by-hand-' + name + '-' + lang + '.png') }); };

        check('nothing changed by hand: said, no list', await open([], T['byHand.none']) && await list.locator('button').count() === 0 && await kept.isHidden());

        const what = T['hand.other-users'], evil = '<img src=x onerror=alert(1)> = <b>mine</b>';
        const one = { ...ITEM, what: what }, two = { id: 'pool:site.example.net', where: '/usr/local/etc/php-fpm.d/site_example_net.conf', kept: false, gone: true, what: T['hand.pool'], yours: [], panels: ['pm = ondemand'] };
        const many = { id: 'nginx-include', where: '/usr/local/etc/nginx/nginx.conf', kept: false, gone: false, what: T['hand.nginx-include'], yours: [evil].concat(Array.from({ length: 59 }, (_, i) => 'line ' + i)), panels: [] };
        check('three things: how many, and that they stay as they are', await open([one, two, many], say('byHand.some.other', { n: 3 })));
        const first = list.locator('> div').nth(0), second = list.locator('> div').nth(1), third = list.locator('> div').nth(2);
        const words = await first.innerText();
        check('  what it is for, where it is, the two texts', words.includes(what) && words.includes(ITEM.where) && words.includes('security.bsd.see_other_uids=1') && words.includes('security.bsd.see_other_uids=0')
            && words.includes(T['byHand.yours']) && words.includes(T['byHand.panels']));
        check('  one taken away: said', (await second.innerText()).includes(T['byHand.gone']));
        check('  what is written there is shown as text', (await third.innerText()).includes(evil) && await third.locator('img, b').count() === 0);
        check('  a long one is cut, and says of how much; the panel would only take away', (await third.innerText()).includes(say('byHand.more.other', { n: 20 }))
            && (await third.innerText()).includes(T['byHand.takesAway']));
        await picture('three');

        calls.length = 0;
        answer = () => { items = [{ ...one, kept: true }, two, many]; return { success: true, copy: '' }; };
        await first.getByRole('button', { name: T['byHand.leave'] }).click();
        check('"leave mine": asked of the server, no confirmation needed, one less', await has(state, say('byHand.some.other', { n: 2 })) && await has(state, T['byHand.left'])
            && calls.length === 1 && calls[0].id === 'other-users' && calls[0].text === 'mine');
        check('  it is among the ones left, with only the other button', await kept.isVisible() && (await page.locator('#by-hand-kept-title').innerText()) === T['byHand.kept.one']
            && await page.locator('#by-hand-kept button').count() === 1);

        const dialog = page.locator('.modal.show');
        calls.length = 0;
        await first.getByRole('button', { name: T['byHand.use'] }).click();
        check('"use the panel\'s" asks first, naming the file', await until(async () => await dialog.count() === 1) && await has(dialog, two.where));
        await dialog.getByRole('button', { name: T['common.cancel'], exact: true }).click();
        check('  no: nothing asked of the server', await until(async () => await dialog.count() === 0) && calls.length === 0);
        answer = () => ({ success: false, error: 'the service <i>did not</i> start' });
        await first.getByRole('button', { name: T['byHand.use'] }).click();
        await until(async () => await dialog.count() === 1);
        await dialog.getByRole('button', { name: T['byHand.use'] }).click();
        check('  refused: why, as text, and the buttons are there again', await has(first, 'the service <i>did not</i> start') && await first.locator('button').first().isEnabled());
        await until(async () => await dialog.count() === 0);
        answer = () => { items = [{ ...one, kept: true }]; return { success: true, copy: '/var/db/daemoxcp-web/by-hand/20261229-120000-pool' }; };
        await first.getByRole('button', { name: T['byHand.use'] }).click();
        await until(async () => await dialog.count() === 1);
        await dialog.getByRole('button', { name: T['byHand.use'] }).click();
        check('  done: said, with the copy of what was there', await has(state, say('byHand.usedCopy', { copy: '/var/db/daemoxcp-web/by-hand/20261229-120000-pool' }))
            && await has(state, T['byHand.noOther']) && calls.length === 2 && calls.every(c => c.id === 'pool:site.example.net' && c.text === 'panel'));
        await until(async () => await dialog.count() === 0);

        const target = '/usr/local/dotfiles/<i>one</i>.conf';
        await open([{ ...one, link: target }], T['byHand.some.one']);
        check('a link of theirs: where it leads, as text', (await first.innerText()).includes(ITEM.where + ', ' + T['byHand.link'] + ' ' + target));
        await first.getByRole('button', { name: T['byHand.use'] }).click();
        await until(async () => await dialog.count() === 1);
        check('  the question says that the link goes, and their file stays', await has(dialog, say('byHand.useLink', { to: target })));
        await dialog.getByRole('button', { name: T['common.cancel'], exact: true }).click();
        await until(async () => await dialog.count() === 0);
        await open([{ ...one, link: target, folder: true }], T['byHand.some.one']);
        await first.getByRole('button', { name: T['byHand.use'] }).click();
        await until(async () => await dialog.count() === 1);
        check('  the folder is the link: the question says that their file is written, after a copy', await has(dialog, say('byHand.useFolder', { to: target }))
            && !(await dialog.innerText()).includes(say('byHand.useLink', { to: target })));
        await dialog.getByRole('button', { name: T['common.cancel'], exact: true }).click();
        await until(async () => await dialog.count() === 0);

        await open([one, many], say('byHand.some.other', { n: 2 }));
        items = [one];
        looked = 0;
        await page.locator('#by-hand [data-action="byHandLook"]').click();
        check('"look now": the server looks again, not its last answer', await has(state, T['byHand.some.one']) && looked === 1);
        await open([one, many], say('byHand.some.other', { n: 2 }));
        await page.setViewportSize({ width: 320, height: 900 });
        check('no sideways scroll at 320 px', await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
        await picture('320');
        await page.setViewportSize({ width: 1366, height: 1000 });
        statusFails = true;
        check('the server does not say: why, as text', await open([], 'not <b>read</b>'));
        statusFails = false;

        const home = page.locator('#byHandAlert');
        items = [one, two, { ...many, kept: true }];
        await page.goto(BASE + '/home');
        check('the Home says how many, without the ones left, and leads to the card', await has(home, say('home.byHand.other', { n: 2 }))
            && await home.locator('a').getAttribute('href') === '/server#by-hand');
        if (pictures) await home.screenshot({ path: path.join(pictures, 'by-hand-home-' + lang + '.png') });
        items = [{ ...one, kept: true }];
        const heard = page.waitForResponse(r => (r.request().postData() || '').includes('hand_status'));
        await page.goto(BASE + '/home');
        await heard;
        await page.waitForTimeout(300);
        check('  and nothing when all were left so', await home.isHidden());
        check('no page errors' + (errors.length ? ': ' + errors.join(' | ') : ''), errors.length === 0);
        check('nothing the strict policy refuses' + (refusals.length ? ': ' + refusals.join(' | ') : ''), refusals.length === 0);
        await ctx.close();
    }
    await browser.close();
    console.log(failures ? '\n' + failures + ' CHECKS FAILED' : '\nALL OK');
    process.exit(failures ? 1 : 0);
})();
