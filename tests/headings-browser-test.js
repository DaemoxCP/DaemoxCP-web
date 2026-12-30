// Every page of the panel, signed in on the panel of a FreeBSD test machine (MAIL-PARITY.md stage 7, from DaemoxCP
// Mail's pull request 286): the outline a screen reader walks with its heading keys. One h1, the page's title, first;
// then no level skipped on the way down (h2 under h1, h3 under h2...), among the headings shown and the hidden ones too
// (a screen reader reads them once they are shown). A dialog is a context of its own: its title is an h2 and its other
// headings are h3 or below, without skipping either. Measured on the page as the browser has it, after its scripts
// have run on the panel's real answers, so the headings a script writes count too (the outline as written, with the
// hidden sections, is read by PageHeadingsTest). On 18/12/2026, 25 of the 27 pages had no h1 (the title was an h2,
// three pages had none) and most went from h2 or h3 to h5 or h6 (the cards' titles); the dialogs' titles were h5.
// Also checked, page by page: the tab's title says which page it is (each different), <html lang> is the language
// shown, and the first thing the keyboard reaches is the link that skips to the content. It changes nothing.
//
// ONLY on a test machine: it signs in with a test passkey (a credential for Chrome's virtual authenticator, as
// CDP WebAuthn.addCredential takes it).
//   BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" PASSKEY=<credential .json> \
//     CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/headings-browser-test.js
const { chromium } = require('playwright');
const fs = require('fs');

const BASE = process.env.BASE;
const PAGES = ['/home', '/virtualhosts', '/add_vhost', '/cloudflare', '/files', '/website_backups', '/ftp', '/list_mysql_user_db',
    '/add_mysql_user_db', '/change-mysql-password', '/primary_keys', '/sql_import', '/sql_export', '/truncate_db',
    '/php_config', '/mysql_config', '/mysql_ssl', '/kafka', '/updates', '/server', '/security', '/cron', '/admins', '/settings', '/account'];

// Floors, measured on the test machine's panel (18/12/2026: 23 pages, 131 headings, 96 dialogs): they only say that the
// pages and their dialogs were found, not how many there must be.
const MIN_HEADINGS = 115, MIN_DIALOGS = 85;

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

// The levels of a list of headings that skip one on the way down, as "h2>h5 'text'"
function skips(list, start) {
    const out = []; let prev = start;
    for (const h of list) { if (h.level > prev + 1) out.push('h' + prev + '>h' + h.level + " '" + h.text + "'"); prev = h.level; }
    return out;
}

// The page as a screen reader walks it: its outline, its dialogs' headings, its tab title, its language and the first
// thing the Tab key reaches.
function outline() {
    const text = el => el.textContent.replace(/\s+/g, ' ').trim().slice(0, 40);
    const all = [...document.querySelectorAll('h1, h2, h3, h4, h5, h6')];
    const level = el => Number(el.tagName[1]);
    const list = all.filter(el => !el.closest('.modal, .offcanvas'));
    const modals = [...document.querySelectorAll('.modal')].map(m => ({
        id: m.id || '(no id)',
        list: [...m.querySelectorAll('h1, h2, h3, h4, h5, h6')].map(el => ({ level: level(el), text: text(el), title: el.classList.contains('modal-title') }))
    }));
    // A hidden input (the CSRF token's, first in three pages) is never reached by the Tab key.
    const focusable = [...document.querySelectorAll('a[href], button, input:not([type=hidden]), select, textarea, [tabindex]')]
        .filter(el => el.tabIndex >= 0 && !el.disabled && !el.closest('[hidden], template'));
    const first = focusable[0];
    return {
        list: list.map(el => ({ level: level(el), text: text(el) })), shown: list.filter(el => el.checkVisibility()).length, modals,
        title: document.title, lang: document.documentElement.lang,
        skip: first ? (first.getAttribute('href') || '') + ' ' + text(first) : '(nothing)',
        skipTarget: first && /^#./.test(first.getAttribute('href') || '') ? !!document.querySelector(first.getAttribute('href')) : false
    };
}

(async () => {
    const map = (process.env.MAP || '').split(' ');
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM,
        args: map.length === 2 ? ['--host-resolver-rules=MAP ' + map[0] + ' ' + map[1]] : [] });
    const errors = [];
    try {
        const context = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB' });
        const first = await context.newPage();
        first.on('pageerror', e => errors.push(String(e)));
        await first.goto(BASE + '/index');
        const login = await first.evaluate(outline);
        const loginH1 = login.list.filter(h => h.level === 1);
        console.log('/index (' + login.list.length + ' headings)');
        check('one h1, first' + (loginH1.length === 1 && login.list[0].level === 1 ? " ('" + loginH1[0].text + "')"
            : ': ' + login.list.slice(0, 3).map(h => 'h' + h.level + " '" + h.text + "'").join(', ')), loginH1.length === 1 && login.list[0].level === 1);
        const ls = skips(login.list.slice(1), 1);
        check('no level skipped' + (ls.length ? ': ' + ls.join('; ') : ''), ls.length === 0);
        await first.close();
        const page = await signIn(context);
        page.on('pageerror', e => errors.push(String(e)));
        const titles = new Map([[login.title, '/index']]);
        let pageHeadings = 0, dialogs = 0;
        for (const path of PAGES) {
            await page.goto(BASE + path);
            await page.waitForLoadState('networkidle', { timeout: 60000 }).catch(() => {});
            await page.waitForTimeout(1500);
            const r = await page.evaluate(outline);
            pageHeadings += r.list.length;
            const h1 = r.list.filter(h => h.level === 1);
            console.log(path + ' (' + r.list.length + ' headings, ' + r.shown + ' shown; ' + r.modals.length + ' dialogs)');
            check('one h1, first' + (h1.length === 1 && r.list[0].level === 1 ? " ('" + h1[0].text + "')"
                : ': ' + r.list.slice(0, 3).map(h => 'h' + h.level + " '" + h.text + "'").join(', ')), h1.length === 1 && r.list[0].level === 1);
            const s = skips(r.list.slice(1), 1);
            check('no level skipped' + (s.length ? ': ' + s.join('; ') : ''), s.length === 0);
            const bad = [];
            for (const m of r.modals) {
                dialogs++;
                if (!m.list.length) continue;
                const ms = skips(m.list.slice(1), m.list[0].level)
                    .concat(m.list.slice(1).filter(h => h.level < 3).map(h => 'h' + h.level + " '" + h.text + "' beside the title"));
                if (m.list[0].level !== 2 || !m.list[0].title || ms.length)
                    bad.push(m.id + ' (h' + m.list[0].level + " '" + m.list[0].text + "'" + (ms.length ? '; ' + ms.join('; ') : '') + ')');
            }
            check(r.modals.length + ' dialogs: each titled by an h2, no level skipped' + (bad.length ? ': ' + bad.join(' | ') : ''), bad.length === 0);
            check("the tab's title: '" + r.title + "'" + (titles.has(r.title) ? ' (also ' + titles.get(r.title) + "'s)" : ''),
                r.title.trim().length > 0 && !titles.has(r.title));
            titles.set(r.title, path);
            check('<html lang="' + r.lang + '">', r.lang === 'en');
            check('the first thing the keyboard reaches skips to the content (' + r.skip + ')', r.skipTarget);
        }
        console.log('');
        check('at least ' + MIN_HEADINGS + ' headings and ' + MIN_DIALOGS + ' dialogs measured (' + PAGES.length + ' pages, '
            + pageHeadings + ', ' + dialogs + ')', pageHeadings >= MIN_HEADINGS && dialogs >= MIN_DIALOGS);
        check('no script error (' + errors.slice(0, 3).join(' | ') + ')', errors.length === 0);
    } catch (e) { console.log('  FAILED ' + e.stack); failed++; }
    finally {
        await browser.close();
        console.log(failed === 0 ? '\nALL OK' : '\n' + failed + ' FAILED');
        process.exit(failed === 0 ? 0 : 1);
    }
})();
