// The Fail2ban page in Chromium, in English and in Italian, with /system_api simulated: who is banned, by whom and until
// when; a ban by hand for minutes, hours, days or for ever; the time of a ban changed; a ban ended; after how many wrong
// sign-ins fail2ban bans, SSH in or out, the addresses never banned; fail2ban's own card. Every mistake said before
// anything is asked of the server, every refusal said with the server's words, a list not read never "nobody", nothing
// the server says taken as markup, no sideways scroll at 320 px. The page is served with the panel's strict policy.
//
// Usage (from the project root, after mvn package), the pages from PageGenerator as in cloudflare-browser-test.js:
//   NODE_PATH=$(npm root -g) node tests/security-browser-test.js <pages> [folder for the pictures]
const { chromium } = require('playwright');
const { answerPanelDialogs } = require('./panel-dialogs');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const fs = require('fs');
const path = require('path');

const pages = process.argv[2], pictures = process.argv[3];
const resources = path.join(__dirname, '..', 'src', 'main', 'resources');
const TEXTS = { en: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'en.json'), 'utf8')), it: JSON.parse(fs.readFileSync(path.join(resources, 'lang', 'it.json'), 'utf8')) };
const BASE = 'https://panel.test';
let failures = 0;
function check(what, ok) {
    console.log((ok ? '  OK     ' : '  FAILED ') + what);
    if (!ok) failures++;
}

let lang = 'en';
const JAIL = 'daemoxcp-web-auth', FILE = '/usr/local/etc/fail2ban/jail.local';
const GUARD = { file: FILE, jail: JAIL, read: true, tries: 5, window: 600, lasts: 3600, ssh: 'closed', sshPorts: [22], leftOpen: [], action: 'pf[name=' + JAIL + ', actiontype=<allports>]' };
const SITES = { nginx: true, read: true, on: true, count: 3, file: '/usr/local/etc/nginx/daemoxcp-http.d/banned.conf', line: 'include /usr/local/etc/nginx/daemoxcp-http.d/*.conf;' };
const HAND = { address: '203.0.113.9', jail: '', note: 'tries <b>every</b> night', since: '2026-12-28T10:00:00Z', until: '2026-12-30T11:30:00Z' };
const FOR_EVER = { address: '2001:db8:1:2::/64', jail: '', note: '', since: '2026-12-28T10:00:00Z', until: null };
const BY_JAIL = { address: '198.51.100.66', jail: JAIL, note: '', since: '2026-12-28T09:30:00Z', until: '2026-12-28T10:30:00Z' };
const whole = () => ({ success: true, you: '203.0.113.77', installed: true, running: true, guard: { ...GUARD }, never: [{ address: '127.0.0.1/8', always: true }, { address: '::1', always: true }, { address: '192.0.2.4', always: false }],
    bans: [HAND, FOR_EVER, BY_JAIL], notRead: [], now: '2026-12-28T10:00:00Z', strange: [], sites: { ...SITES }, byHandFile: '/var/db/daemoxcp-web/banned-by-hand.list', pf: true, rulesFile: '/etc/pf.conf', anchor: true, letInBefore: [], handTable: 'daemoxcp_by_hand', handAnchor: 'f2b/daemoxcp-by-hand' });
const F2B = { success: true, installed: true, package: 'py311-fail2ban', enabled: true, enabledValue: 'YES', running: true, filter: true, filterPath: '/usr/local/etc/fail2ban/filter.d/' + JAIL + '.conf', jail: true, jailPath: FILE,
    jailName: JAIL, log: true, logPath: '/var/log/daemoxcp-web/auth.log', pfRunning: true, pfConf: '/etc/pf.conf', pfAnchorLoaded: true, pfLetInBefore: [], firewallTheirs: '', signInGuarded: true, protected: true, missing: [], banned: ['198.51.100.66'], jailStatus: 'Banned IP list: 198.51.100.66' };
let state, f2b, reply;
const calls = [], frame = new Set();

async function serve(route) {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    const json = (status, body) => route.fulfill({ status, contentType: 'application/json; charset=utf-8', body: JSON.stringify(body) });
    if (p === '/security') {
        const f = path.join(pages, 'security' + (lang === 'it' ? '' : '.' + lang) + '.html');
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: fs.readFileSync(f, 'utf8').replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pages, p), 'utf8') });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/')) {
        const f = path.join(resources, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const type = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : p.endsWith('.svg') ? 'image/svg+xml' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: type, body: fs.readFileSync(f) });
    }
    if (p !== '/system_api') return json(404, { success: false });
    const body = JSON.parse(req.postData() || '{}');
    if (body.action === 'bans_status') return state.noAnswer ? json(503, { success: false, error: state.noAnswer }) : json(200, state);
    if (body.action === 'f2b_status') return json(200, f2b);
    // The frame's own questions (the update centre): not this page's.
    if (!/^(ban|guard|never|f2b)_/.test(body.action)) { frame.add(body.action); return json(200, { success: false, error: 'not here' }); }
    calls.push({ body, token: req.headers()['x-csrf-token'] });
    return json(200, reply ? reply(body) : { success: true, address: body.address });
}

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    for (lang of ['en', 'it']) {
        const T = TEXTS[lang], say = (k, v) => Object.entries(v || {}).reduce((s, [a, b]) => s.split('{' + a + '}').join(String(b)), T[k]);
        const span = (unit, n) => say('securityPage.span.' + unit + (n === 1 ? '.one' : '.other'), { n });
        console.log('== ' + lang + ' ==');
        const ctx = await browser.newContext({ viewport: { width: 1366, height: 1000 }, timezoneId: 'Europe/Rome' });
        await ctx.route('**/*', serve);
        const page = await ctx.newPage();
        const refused = await recordRefusals(page);
        const errors = [], notices = [], dialogs = [];
        let goAhead = true;
        page.on('pageerror', e => errors.push(String(e)));
        await answerPanelDialogs(ctx, page, d => {
            if (d.type === 'notice') { notices.push(d); return; }
            if (d.type === 'browser') { errors.push('a window of the browser: ' + d.message); return; }
            dialogs.push(d.message);
            return { accept: goAhead };
        });
        const text = id => page.locator('#' + id).innerText();
        const visible = id => page.locator('#' + id).isVisible();
        const last = () => calls.length ? calls[calls.length - 1].body : null;
        const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
        const until = async f => { for (let i = 0; i < 100; i++) { if (await f()) return true; await page.waitForTimeout(50); } return false; };
        const noticed = async t => until(() => notices.some(n => n.message.includes(t)));
        const picture = async name => { if (pictures) await page.screenshot({ path: path.join(pictures, 'security-' + name + '-' + lang + '.png'), fullPage: true }); };
        const open = async () => { calls.length = notices.length = dialogs.length = 0; await page.goto(BASE + '/security'); };
        const rows = page.locator('#bansBody tr');

        state = whole(); f2b = { ...F2B }; reply = null;
        await open();
        await until(async () => await rows.count() === 3);
        check('three banned, and the count says so', await rows.count() === 3 && (await text('bansCount')) === '3');
        const first = await rows.nth(0).innerText();
        check('by hand: who, why, since when, until when and how long is left', first.includes(T['securityPage.byHand']) && first.includes(HAND.note) && first.includes('2026') && first.includes(span('days', 2) + ' ' + span('hours', 1)));
        check('  the note as text, never as markup', await rows.nth(0).locator('b').count() === 0);
        check('for ever, in words', (await rows.nth(1).innerText()).includes(T['securityPage.forEver']));
        check('by fail2ban: its jail, the end in the reader\'s own time', (await rows.nth(2).innerText()).includes(say('securityPage.byJail', { jail: JAIL })) && /11[:.]30/.test(await rows.nth(2).innerText()) && (await rows.nth(2).innerText()).includes(span('minutes', 30)));
        check('no warning when everything is in place', (await text('guardWarnings')).trim() === '');
        check('the numbers of the jail, each in its own unit', await page.inputValue('#guardTries') === '5' && await page.inputValue('#guardWindow') === '10' && await page.inputValue('#guardWindowUnit') === '60' && await page.inputValue('#guardLasts') === '1' && await page.inputValue('#guardLastsUnit') === '3600');
        check('SSH closed too: said, with its port', (await text('guardSsh')) === say('securityPage.ssh.closed', { ports: 22 }) && (await text('guardSshGo')).trim() === T['securityPage.ssh.leave']);
        check('the sites behind Cloudflare closed too: said, with the button to leave them out', (await text('guardSites')) === T['securityPage.sites.closed'] && (await text('guardSitesGo')).trim() === T['securityPage.sites.leave']);
        check('  and the file nginx reads, among the commands', (await text('guardCommands')).includes('cat ' + SITES.file));
        check('the server itself cannot be taken away from the never banned, the others can', await page.locator('#neverList li').count() === 3 && await page.locator('#neverList [data-action="neverRemove"]').count() === 1);
        check('the same things from the terminal', (await text('guardCommands')).includes('fail2ban-client get ' + JAIL + ' banip --with-time') && (await text('guardCommands')).includes('pfctl -a f2b/daemoxcp-by-hand -t daemoxcp_by_hand -T show') && (await text('guardCommands')).includes('cat /var/db/daemoxcp-web/banned-by-hand.list'));
        check('fail2ban\'s own card, read when the page opens', await until(async () => (await text('f2b-result')).includes('198.51.100.66')));
        check('every button of a ban says whose it is', await page.evaluate(() => [...document.querySelectorAll('#bansBody button')].every(b => /203\.0\.113\.9|2001:db8:1:2::|198\.51\.100\.66/.test(b.textContent))));
        await picture('all');

        console.log(' -- a ban by hand');
        await page.click('#banGo');
        check('no address: said, nothing asked', (await text('banError')) === T['server.guard.address.address'] && calls.length === 0 && dialogs.length === 0);
        await page.fill('#banAddress', 'example.net');
        await page.click('#banGo');
        check('a name is not an address', (await text('banError')) === T['server.guard.address.address'] && calls.length === 0);
        await page.fill('#banAddress', '198.51.100.7');
        await page.fill('#banNote', 'perch\u00e9');
        await page.click('#banGo');
        check('a note with an accent: what is allowed', (await text('banError')) === T['server.guard.note'] && calls.length === 0);
        await page.fill('#banNote', 'loud one');
        for (const bad of ['', '0', '-1', '1.5']) {
            await page.fill('#banNumber', bad);
            await page.click('#banGo');
            check('for "' + bad + '" days: said, nothing asked', (await text('banError')) === T['server.guard.lasts'] && calls.length === 0);
        }
        await page.fill('#banNumber', '3');
        goAhead = false;
        await page.click('#banGo');
        await until(() => dialogs.length > 0);
        check('the question says the address and the time', dialogs[0].includes('198.51.100.7') && dialogs[0].includes(span('days', 3)));
        await page.waitForTimeout(300);
        check('  no: nothing asked of the server', calls.length === 0);
        goAhead = true;
        reply = () => ({ success: false, error: 'Refused <i>here</i>' });
        await page.click('#banGo');
        await until(() => visible('banError'));
        check('a refusal: the server\'s words, as text, and what was written stays', (await text('banError')) === 'Refused <i>here</i>' && await page.inputValue('#banAddress') === '198.51.100.7');
        reply = null;
        await page.click('#banGo');
        await noticed(say('securityPage.banned', { address: '198.51.100.7' }));
        check('banned for three days: 259200 seconds, with the note, the token in the header', same(last(), { action: 'ban_add', address: '198.51.100.7', seconds: 259200, note: 'loud one' }) && calls[calls.length - 1].token === 'csrf-test');
        check('  said, and the form is empty again', notices.some(n => n.message.includes('198.51.100.7')) && await until(async () => await page.inputValue('#banAddress') === ''));
        for (const [unit, seconds] of [['60', 120], ['3600', 7200], ['86400', 172800]]) {
            await page.fill('#banAddress', '198.51.100.8');
            await page.fill('#banNumber', '2');
            await page.selectOption('#banUnit', unit);
            const before = calls.length;
            await page.click('#banGo');
            await until(() => calls.length > before);
            check('two of ' + unit + ' seconds each: ' + seconds, last().seconds === seconds);
            await until(async () => await page.inputValue('#banAddress') === '');
        }
        await page.fill('#banAddress', '198.51.100.8');
        await page.selectOption('#banUnit', '0');
        check('for ever: the number is not asked', await page.isDisabled('#banNumber'));
        dialogs.length = 0;
        let before = calls.length;
        await page.click('#banGo');
        await until(() => calls.length > before);
        check('  0 seconds, after a question that says for ever', last().seconds === 0 && dialogs[0].includes(say('securityPage.confirmBanForEver', { address: '198.51.100.8' }).split('\n')[0]));
        check('  and the number is back for the next one', await until(async () => !await page.isDisabled('#banNumber')));
        reply = b => ({ success: true, address: '2001:db8:9::/64' });
        await page.fill('#banAddress', '2001:db8:9::5');
        await page.click('#banGo');
        check('an IPv6 address: the notice says the network that was banned', await noticed(say('securityPage.banned', { address: '2001:db8:9::/64' })));
        reply = null;

        console.log(' -- its time changed, and its end');
        await rows.nth(0).locator('[data-action="banAgain"]').click();
        check('another time: the form with the address and the note, the number ready', await page.inputValue('#banAddress') === HAND.address && await page.inputValue('#banNote') === HAND.note && await page.evaluate(() => document.activeElement.id) === 'banNumber');
        goAhead = false;
        before = calls.length;
        dialogs.length = 0;
        await rows.nth(2).locator('[data-action="banEnd"]').click();
        await until(() => dialogs.length > 0);
        await page.waitForTimeout(200);
        check('ended only after a yes', dialogs[0].includes(say('securityPage.confirmUnban', { address: BY_JAIL.address }).split('\n')[0]) && calls.length === before);
        goAhead = true;
        await rows.nth(2).locator('[data-action="banEnd"]').click();
        check('ended', await noticed(say('securityPage.unbanned', { address: BY_JAIL.address })) && same(last(), { action: 'ban_remove', address: BY_JAIL.address }));
        check('  the focus on the card\'s title, not lost with the line', await until(async () => await page.evaluate(() => /^H[1-6]$/.test(document.activeElement.tagName) && document.activeElement.closest('.card') !== null && document.activeElement.closest('.card').querySelector('#bansBody') !== null)));
        reply = () => ({ success: true, still: 'STILL INSIDE' });
        await rows.nth(0).locator('[data-action="banEnd"]').click();
        check('still kept out by a network: a warning, not "no longer banned"', await noticed('STILL INSIDE') && notices.find(n => n.message.includes('STILL INSIDE')).kind === 'warning' && !notices.some(n => n.message.includes(say('securityPage.unbanned', { address: HAND.address }))));
        reply = null;

        console.log(' -- when fail2ban bans by itself');
        await page.fill('#guardTries', '0');
        before = calls.length;
        for (const [id, value, key] of [['guardTries', '', 'server.guard.tries'], ['guardWindow', '', 'server.guard.window'], ['guardLasts', '0', 'server.guard.lasts']]) {
            await page.fill('#guardTries', '3'); await page.fill('#guardWindow', '5'); await page.fill('#guardLasts', '2');
            await page.fill('#' + id, value);
            await page.click('#guardGo');
            check('"' + value + '" in ' + id + ': said, nothing asked', (await text('guardError')) === say(key, { most: 100 }) && calls.length === before);
        }
        await page.fill('#guardLasts', '2');
        await page.selectOption('#guardLastsUnit', '86400');
        dialogs.length = 0;
        await page.click('#guardGo');
        await until(() => calls.length > before);
        check('the numbers, in seconds, after a question that says them in words', same(last(), { action: 'guard_numbers', tries: 3, window: 300, lasts: 172800 }) && dialogs[0] === say('securityPage.auto.confirm', { tries: 3, window: span('minutes', 5), lasts: span('days', 2) }));
        check('  saved, and said', await noticed(T['securityPage.auto.saved']));
        dialogs.length = 0;
        await page.click('#guardSshGo');
        await until(() => last().action === 'guard_ssh');
        check('SSH left out, after a question', last().closed === false && dialogs[0].includes(T['securityPage.ssh.confirmLeave'].split('\n')[0]));

        dialogs.length = 0;
        goAhead = false;
        before = calls.length;
        await page.click('#guardSitesGo');
        await until(() => dialogs.length > 0);
        await page.waitForTimeout(200);
        check('the sites left out only after a yes', dialogs[0] === T['securityPage.sites.confirmLeave'] && calls.length === before);
        goAhead = true;
        await page.click('#guardSitesGo');
        await until(() => last().action === 'guard_sites');
        check('  left out', last().closed === false && await noticed(T['securityPage.ssh.saved']));

        console.log(' -- the addresses never banned');
        await page.click('[data-action="neverMine"]');
        check('my address, with one button', await page.inputValue('#neverAddress') === '203.0.113.77');
        await page.click('#neverGo');
        check('added', await noticed(say('securityPage.never.added', { address: '203.0.113.77' })) && same(last(), { action: 'never_add', address: '203.0.113.77' }));
        await until(async () => await page.inputValue('#neverAddress') === '');
        before = calls.length;
        await page.fill('#neverAddress', 'office');
        await page.click('#neverGo');
        check('a word is not an address', (await text('neverError')) === T['server.guard.address.address'] && calls.length === before);
        await page.locator('#neverList [data-action="neverRemove"]').click();
        check('taken away', await noticed(say('securityPage.never.removed', { address: '192.0.2.4' })) && same(last(), { action: 'never_remove', address: '192.0.2.4' }));

        console.log(' -- what stands in the way');
        const guard = async g => { state = whole(); Object.assign(state.guard, g); await open(); await until(async () => (await text('guardSsh')) !== ''); };
        await guard({ ssh: 'open', leftOpen: [22] });
        check('SSH left out: said, with the button to close it', (await text('guardSsh')) === say('securityPage.ssh.open', { ports: 22 }) && (await text('guardSshGo')).trim() === T['securityPage.ssh.close']);
        await page.click('#guardSshGo');
        await until(() => calls.length > 0);
        check('  closed', last().closed === true);
        await guard({ ssh: 'open', leftOpen: [22], sshPorts: [2222] });
        check('sshd moved to another port: said, and one button follows it', (await text('guardSsh')) === say('securityPage.ssh.moved', { open: 22, now: 2222 }) && (await text('guardSshGo')).trim() === T['securityPage.ssh.follow']);
        await page.click('#guardSshGo');
        await until(() => calls.length > 0);
        check('  left out again, on the port of now', last().closed === false);
        await guard({ ssh: 'other', action: 'pf[name=x, port="2096"]' });
        check('a rule written by hand: shown, never offered to be changed', (await text('guardSsh')).includes('pf[name=x, port="2096"]') && !await visible('guardSshGo'));
        const sites = async s => { state = whole(); Object.assign(state.sites, s); await open(); await until(async () => (await text('guardSites')) !== ''); };
        await sites({ on: false, count: 0 });
        check('the sites left out: said, with the button to close them', (await text('guardSites')) === T['securityPage.sites.open'] && (await text('guardSitesGo')).trim() === T['securityPage.sites.close']);
        await page.click('#guardSitesGo');
        await until(() => calls.length > 0);
        check('  closed', same(last(), { action: 'guard_sites', closed: true }));
        await sites({ nginx: false, read: false });
        check('no nginx: no sites to close, no button', (await text('guardSites')) === T['securityPage.sites.noNginx'] && !await visible('guardSitesGo'));
        await sites({ read: false });
        check('an nginx.conf of the administrator\'s own: said, with the line it lacks', (await text('guardSites')) === say('securityPage.sites.notRead', { line: SITES.line }) && !await visible('guardSitesGo'));
        await guard({ window: 90, lasts: 5400 });
        check('a time that is not a whole number of hours: in minutes, or seconds', await page.inputValue('#guardWindow') === '90' && await page.inputValue('#guardWindowUnit') === '1' && await page.inputValue('#guardLasts') === '90' && await page.inputValue('#guardLastsUnit') === '60');
        state = whole(); state.bans = [];
        await open();
        check('nobody banned: said', await until(async () => (await text('bansBody')).includes(T['securityPage.bans.nobody'])));
        state.notRead = [JAIL, 'sshd'];
        await open();
        await until(() => visible('bansNotRead'));
        check('a list not read: said, never "nobody"', (await text('bansNotRead')) === say('securityPage.bans.notRead', { jails: JAIL + ', sshd' }) && !(await text('bansBody')).includes(T['securityPage.bans.nobody']) && (await text('bansBody')).includes(T['securityPage.bans.unknown']));
        state = { ...whole(), installed: false, running: false, guard: { file: FILE, jail: JAIL, read: false }, never: undefined, bans: [HAND], pf: false, anchor: false };
        f2b = { ...F2B, installed: false, running: false, jail: false, signInGuarded: false, protected: false, missing: ['package', 'jail'], banned: [] };
        await open();
        await until(async () => (await text('guardWarnings')) !== '');
        check('no fail2ban and pf off: both said, a ban by hand still possible', (await text('guardWarnings')).includes(T['securityPage.warn.notInstalled']) && (await text('guardWarnings')).includes(T['securityPage.warn.pfOff']) && await page.isEnabled('#banGo') && await rows.count() === 1);
        check('  SSH: where its choice would be; the sites have theirs without fail2ban', (await text('guardSsh')) === say('securityPage.ssh.noJail', { file: FILE }) && !await visible('guardSshGo') && await visible('guardSitesGo'));
        check('  nothing to choose yet, and where to go', await visible('guardNone') && !await visible('guardSettings') && await visible('neverNone') && !await visible('neverBox'));
        await picture('nothing');
        const refusal = "While reading from '/usr/local/etc/fail2ban/jail.local' [line 12]: section '<i>x</i>' already exists";
        state = { ...whole(), running: false, refused: refusal };
        await open();
        check('fail2ban refuses its configuration: the file and the line, as text', await until(async () => (await text('guardWarnings')).includes(say('securityPage.warn.refused', { said: refusal }))));
        state = { ...whole(), running: false, anchor: false, strange: ['203.0.113.300', '<b>x</b>'] };
        f2b = { ...F2B };
        await open();
        await until(async () => (await text('guardWarnings')) !== '');
        check('pf without the anchor, fail2ban stopped, a line written wrong by hand', (await text('guardWarnings')).includes(T['securityPage.warn.noAnchor']) && (await text('guardWarnings')).includes(T['securityPage.warn.stopped']) && (await text('guardWarnings')).includes('203.0.113.300 / <b>x</b>'));
        const RULE = 'pass in quick on em0 all flags S/SA <b>keep state</b>';
        state = { ...whole(), letInBefore: [RULE] };
        f2b = { ...F2B, protected: false, missing: ['pfOrder'], pfLetInBefore: [RULE] };
        await open();
        await until(async () => (await text('guardWarnings')) !== '');
        check('a rule that lets everybody in above the bans: said, with the rule', (await text('guardWarnings')) === say('securityPage.warn.letInBefore', { rules: RULE, file: '/etc/pf.conf' }));
        check('  in fail2ban\'s card too, which is not green', await until(async () => (await text('f2b-result')).includes(T['sysPage.f2bOrder'])) && (await text('f2b-result')).includes(RULE)
            && (await text('f2b-result')).includes(T['sysPage.f2bOnlyPanel']));
        console.log(' -- somebody\'s own firewall');
        const card = async part => until(async () => (await text('f2b-result')).includes(part));
        const missing = (...rows) => say('sysPage.f2bMissing', { list: rows.map(r => T['sysPage.' + r]).join('; ') });
        for (const [theirs, words] of [['ipfw', T['sysPage.f2bTheirIpfw']], ['/usr/local/etc/pf.conf', say('sysPage.f2bTheirFile', { file: '/usr/local/etc/pf.conf' })]]) {
            state = { ...whole(), pf: theirs !== 'ipfw', ipfw: theirs === 'ipfw', anchor: false };
            f2b = { ...F2B, pfRunning: theirs !== 'ipfw', pfConf: theirs === 'ipfw' ? '/etc/pf.conf' : theirs, pfAnchorLoaded: false, firewallTheirs: theirs, protected: false, missing: theirs === 'ipfw' ? ['pfRunning', 'pfAnchor'] : ['pfAnchor'] };
            await open();
            check(theirs + ': who refuses the banned, and what is missing with the names of the rows', await card(T['sysPage.f2bOnlyPanel']) && await card(theirs === 'ipfw' ? missing('f2bPf', 'f2bAnchor') : missing('f2bAnchor')));
            check('  above, what it means', await until(async () => (await text('guardWarnings')).includes(T[theirs === 'ipfw' ? 'securityPage.warn.ipfw' : 'securityPage.warn.noAnchor'])));
            reply = body => ({ success: true, steps: [], before: f2b, filterText: '', jailText: '' });
            await page.click('[data-action="f2bPrev"]');
            check('  the button adds nothing, and says why and what is theirs to add, never "everything is there"', await card(words) && !(await text('f2b-result')).includes(T['sysPage.f2bNothingToDo']) && await page.locator('[data-action="f2bGo"]').count() === 0);
            reply = null;
        }
        f2b = { ...F2B, pfNoFile: true };
        state = whole();
        await open();
        check('pf on without its file: said', await card(say('sysPage.f2bNoFile', { file: '/etc/pf.conf' })));
        reply = body => body.action === 'f2b_install' ? { success: false, steps: [{ ok: true, step: 'log', detail: '' }], error: 'missing: ["pfAnchor"]', after: { ...F2B, protected: false, missing: ['pfAnchor'] } }
            : { success: true, steps: ['add'], before: f2b, filterText: '', jailText: '' };
        await page.click('[data-action="f2bPrev"]');
        await page.click('[data-action="f2bGo"]');
        check('done halfway: what is missing, with its name and not its code', await card(T['sysPage.f2bHalfDone']) && await card(missing('f2bAnchor')) && !(await text('f2b-result')).includes('["pfAnchor"]'));
        f2b = { ...F2B };
        await open();
        reply = body => ({ success: true, steps: [], before: f2b, filterText: '', jailText: '' });
        await page.click('[data-action="f2bPrev"]');
        check('all there: said', await card(T['sysPage.f2bNothingToDo']));
        reply = null;
        f2b = { ...F2B };
        state = { noAnswer: 'Out of <b>order</b>' };
        await open();
        check('the page refused: the server\'s words, never "nobody"', await until(async () => (await text('bansBody')).includes('Out of <b>order</b>')) && (await text('bansCount')) === '-');

        console.log(' -- fail2ban\'s card');
        state = whole();
        f2b = { ...F2B, banned: [] };
        await open();
        check('nobody banned there', await until(async () => (await text('f2b-result')).includes(T['sysPage.f2bNobody'])));
        f2b = { ...F2B, banned: null, jailStatus: 'ERROR   Failed to access socket path' };
        await page.click('[data-action="f2bStatus"]');
        check('its list not read is never "nobody"', await until(async () => (await text('f2b-result')).includes(T['sysPage.f2bBannedNotRead'])) && !(await text('f2b-result')).includes(T['sysPage.f2bNobody']));

        console.log(' -- narrow');
        f2b = { ...F2B };
        for (const width of [320, 375, 768]) {
            await page.setViewportSize({ width, height: 800 });
            await open();
            await until(async () => await rows.count() === 3);
            check('at ' + width + ' px: nothing beyond the side', await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
            if (width === 320) await picture('narrow');
        }
        await page.setViewportSize({ width: 1366, height: 1000 });
        check('no text without its translation, no error, nothing against the policy', !(await page.content()).match(/>(securityPage|server\.guard|sysPage)\.[a-zA-Z.]+</) && errors.length === 0 && refused.length === 0);
        if (errors.length || refused.length) console.log(errors, refused);
        await ctx.close();
    }
    await browser.close();
    console.log('asked by the frame: ' + [...frame].join(', '));
    console.log(failures ? '\n' + failures + ' CHECKS FAILED' : '\nALL CHECKS PASSED');
    process.exit(failures ? 1 : 0);
})();
