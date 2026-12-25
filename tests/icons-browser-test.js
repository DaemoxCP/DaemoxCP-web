// Every page of the panel with its icons (18/12/2026, the owner's wish: a free Font Awesome icon on everything that has
// one), signed in on the panel of a FreeBSD test machine. Measured on the page as the browser has it, after its scripts
// have run on the panel's real answers, hidden parts too (a dialog's, a tab's, a step of the sign-in): what a script
// writes counts as much as the template.
//
//   1. Every button, button-looking link, tab, menu entry and dropdown item with words has an icon beside them. The
//      language switch's buttons are the languages' codes (IT, EN): the icon before the group names them.
//   2. Every heading (h1 to h4) has an icon, or says that its icon is the one drawn right above it (data-icon-above:
//      the sign-in page's name under the mark, the passkey's heading under its fingerprint), and that one is there.
//   3. Every notice (.alert) with words shows an icon: its own, or the one frame.css draws for its kind.
//   4. Every icon is decorative (aria-hidden="true"): the words beside it say what it is (r9).
//   5. Every badge coloured for good, bad or watch out (green, red, yellow) shows an icon, its own or the one frame.css
//      draws for its colour; every role's badge shows the role's icon (panel.css). Grey and blue badges (numbers,
//      versions, names) need none.
// On 18/12/2026, before: 212 buttons, 27 headings and 8 notices without an icon on these pages.
//
// It changes nothing. ONLY on a test machine: it signs in with a test passkey (a credential for Chrome's virtual
// authenticator, as CDP WebAuthn.addCredential takes it).
//   BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" PASSKEY=<credential .json> \
//     CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/icons-browser-test.js
const { chromium } = require('playwright');
const fs = require('fs');

const BASE = process.env.BASE;
const PAGES = ['/home', '/virtualhosts', '/add_vhost', '/cloudflare', '/files', '/website_backups', '/ftp', '/list_mysql_user_db',
    '/add_mysql_user_db', '/change-mysql-password', '/primary_keys', '/sql_import', '/sql_export', '/truncate_db',
    '/php_config', '/mysql_config', '/mysql_ssl', '/kafka', '/updates', '/server', '/cron', '/admins', '/settings', '/account'];

// Floors, measured on the test machine's panel (18/12/2026, 103 state and role badges the same day): they only say that the
// pages were found and read.
const MIN_CONTROLS = 900, MIN_HEADINGS = 150, MIN_BADGES = 80;

let failed = 0;
function check(what, ok) { console.log((ok ? '  OK     ' : '  FAILED ') + what); if (!ok) failed++; }

async function signIn(context) {
    const page = await context.newPage();
    const cdp = await context.newCDPSession(page);
    await cdp.send('WebAuthn.enable');
    const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: { protocol: 'ctap2',
        transport: 'internal', hasResidentKey: true, hasUserVerification: true, isUserVerified: true } });
    const credential = JSON.parse(fs.readFileSync(process.env.PASSKEY, 'utf8'));
    await cdp.send('WebAuthn.addCredential', { authenticatorId, credential: Object.assign(credential, { signCount: Math.floor(Date.now() / 1000) }) });
    await page.goto(BASE + '/index');
    await Promise.all([page.waitForURL(u => !['/', '/index'].includes(new URL(u).pathname), { timeout: 30000 }), page.click('#btnPasskey')]);
    return page;
}

// What the page lacks, as [kind, words, id, dialog] rows, and how many of each kind were read. Arrays, not objects: the
// browser tests' object keys are the server's names (MockKeysTest).
function measure() {
    const words = el => (el.tagName === 'INPUT' ? el.value : el.textContent).replace(/\s+/g, ' ').trim().slice(0, 50);
    const ICON = 'i[class*="fa-"], svg, img';
    const hasIcon = el => !!el.querySelector(ICON);
    const missing = [], counted = [0, 0, 0, 0];
    const row = (kind, el) => missing.push([kind, words(el), el.id || '', (el.closest('.modal') || {}).id || '']);
    const controls = new Set(document.querySelectorAll('button, input[type=submit], input[type=button], a.btn, .nav-link, '
        + '.sidebar-menu a, .dropdown-item'));
    for (const el of controls) {
        if (el.closest('template') || el.classList.contains('btn-close') || !words(el)) continue;
        counted[0]++;
        if (el.matches('[data-set-lang]')) {
            const group = el.closest('.lang-switch');
            if (!group || !group.querySelector(':scope > i[class*="fa-"]')) row('language', el);
            continue;
        }
        if (!hasIcon(el)) row('control', el);
    }
    for (const el of document.querySelectorAll('h1, h2, h3, h4')) {
        if (el.closest('template') || !words(el)) continue;
        counted[1]++;
        if (hasIcon(el)) continue;
        const above = el.previousElementSibling;
        if (el.hasAttribute('data-icon-above') && above && (above.matches(ICON) || above.querySelector(ICON))) continue;
        row('heading', el);
    }
    for (const el of document.querySelectorAll('.alert')) {
        if (el.closest('template') || !words(el)) continue;
        counted[2]++;
        const own = [...el.querySelectorAll('i[class*="fa-"]')].some(i => !i.closest('button, a'));
        const drawn = getComputedStyle(el, '::before').content;
        if (!own && (!drawn || drawn === 'none' || drawn === 'normal')) row('notice', el);
    }
    const drawn = el => { const c = getComputedStyle(el, '::before').content; return !!c && c !== 'none' && c !== 'normal'; };
    for (const el of document.querySelectorAll('.badge')) {
        if (el.closest('template') || !words(el)) continue;
        const state = el.matches('.bg-success, .text-bg-success, .bg-danger, .text-bg-danger, .bg-warning, .text-bg-warning');
        const role = el.matches('.role-badge');
        if (!state && !role) continue;
        counted[3]++;
        if (role ? !drawn(el) : !(hasIcon(el) || drawn(el))) row('badge', el);
    }
    const spoken = [...document.querySelectorAll('i[class*="fa-"]')].filter(i => i.getAttribute('aria-hidden') !== 'true' && !i.closest('template'))
        .map(i => i.className + ' in ' + ((i.closest('[id]') || {}).id || i.parentElement.tagName));
    return [missing, counted, spoken.slice(0, 5), spoken.length];
}

function report(path, r, totals) {
    const [missing, counted, spoken, spokenCount] = r;
    totals[0] += counted[0]; totals[1] += counted[1]; totals[2] += counted[2]; totals[3] += counted[3];
    console.log(path + ' (' + counted[0] + ' controls, ' + counted[1] + ' headings, ' + counted[2] + ' notices, ' + counted[3] + ' state and role badges)');
    const of = kind => missing.filter(m => m[0] === kind).map(m => "'" + m[1] + "'" + (m[2] ? ' #' + m[2] : '') + (m[3] ? ' in #' + m[3] : ''));
    for (const [kind, what] of [['control', 'every button, tab and menu entry with an icon'], ['language', 'the language switch named by its icon'],
        ['heading', 'every heading with an icon'], ['notice', 'every notice with an icon'],
        ['badge', 'every green, red, yellow and role badge with an icon']]) {
        const list = of(kind);
        check(what + (list.length ? ': not ' + list.slice(0, 8).join(', ') + (list.length > 8 ? ' and ' + (list.length - 8) + ' more' : '') : ''), list.length === 0);
    }
    check('every icon decorative (aria-hidden)' + (spokenCount ? ': not ' + spoken.join(', ') : ''), spokenCount === 0);
}

(async () => {
    const map = (process.env.MAP || '').split(' ');
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM,
        args: map.length === 2 ? ['--host-resolver-rules=MAP ' + map[0] + ' ' + map[1]] : [] });
    const errors = [], totals = [0, 0, 0, 0];
    try {
        const context = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB' });
        const first = await context.newPage();
        first.on('pageerror', e => errors.push(String(e)));
        await first.goto(BASE + '/index');
        report('/index', await first.evaluate(measure), totals);
        await first.close();
        const page = await signIn(context);
        page.on('pageerror', e => errors.push(String(e)));
        const paths = PAGES.slice();
        for (let n = 0; n < paths.length; n++) {
            const path = paths[n];
            await page.goto(BASE + path);
            await page.waitForLoadState('networkidle', { timeout: 60000 }).catch(() => {});
            await page.waitForTimeout(1500);
            report(path, await page.evaluate(measure), totals);
            // The first site's page, reached from the list as an administrator reaches it.
            if (path === '/virtualhosts') {
                const site = await page.evaluate(() => (document.querySelector('a[href^="/mod_vhost?"]') || {}).getAttribute?.('href'));
                if (site) paths.splice(n + 1, 0, site);
                else console.log('  (no site on this panel: its page is not read)');
            }
        }
        console.log('');
        check('at least ' + MIN_CONTROLS + ' controls, ' + MIN_HEADINGS + ' headings and ' + MIN_BADGES + ' state and role badges read ('
            + totals[0] + ', ' + totals[1] + ', ' + totals[3] + '; ' + totals[2] + ' notices)',
            totals[0] >= MIN_CONTROLS && totals[1] >= MIN_HEADINGS && totals[3] >= MIN_BADGES);
        check('no script error (' + errors.slice(0, 3).join(' | ') + ')', errors.length === 0);
    } catch (e) { console.log('  FAILED ' + e.stack); failed++; }
    finally {
        await browser.close();
        console.log(failed === 0 ? '\nALL OK' : '\n' + failed + ' FAILED');
        process.exit(failed === 0 ? 0 : 1);
    }
})();
