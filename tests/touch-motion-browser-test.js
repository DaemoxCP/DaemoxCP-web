// Every page of the panel under a finger, and for who asked the system for less motion, signed in on the panel of a
// FreeBSD test machine (MAIL-PARITY.md stage 7, from DaemoxCP Mail's pull request 288). On a phone (touch, 390 px wide)
// every button, field, menu entry, tab, summary and check box's label shown is at least 44 by 44 px (a label, 44 px
// high: its width is its words), in the page and in each of its dialogs, and a field's text is at least 16 px (with
// less, iOS zooms into the page and does not zoom back). The screen must say it is a touch screen (pointer: coarse), or
// nothing here would be measured. With the system asking for less motion nothing on the page has a transition and
// panelScrollBehavior() says 'auto'; without, it says 'smooth'. Narrow: a table shown as cards keeps each cell's column
// name, and at 320 px no page scrolls sideways. Until 18/12/2026 the 191 small buttons were 31 px high under a finger,
// the fields' text 14 px, and the transitions ran for everyone. A check box or a radio inside its label is measured by
// the label; a btn-check (hidden) by its .btn label.
//
// ONLY on a test machine: it signs in with a test passkey (a credential for Chrome's virtual authenticator, as
// CDP WebAuthn.addCredential takes it).
//   BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" PASSKEY=<credential .json> \
//     CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/touch-motion-browser-test.js
const { chromium } = require('playwright');
const fs = require('fs');

const BASE = process.env.BASE;
const PAGES = ['/home', '/virtualhosts', '/add_vhost', '/cloudflare', '/files', '/website_backups', '/ftp', '/list_mysql_user_db',
    '/add_mysql_user_db', '/change-mysql-password', '/primary_keys', '/sql_import', '/sql_export', '/truncate_db',
    '/php_config', '/mysql_config', '/mysql_ssl', '/kafka', '/updates', '/server', '/security', '/cron', '/admins', '/settings', '/account'];

// Floors, measured on the test machine's panel (18/12/2026: 1450 controls, 96 dialogs, 289 cells shown as cards): they
// only say that the pages, their dialogs and their tables were found, not how many there must be.
const MIN_CONTROLS = 1300, MIN_DIALOGS = 85, MIN_CELLS = 250;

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

// The controls shown inside `scope` (a selector, or the page) that are smaller than 44 px, and how many were measured.
function measure(scope) {
    const root = scope ? document.querySelector(scope) : document;
    const name = el => (el.id ? '#' + el.id : el.tagName.toLowerCase() + (el.className && typeof el.className === 'string'
        ? '.' + el.className.trim().split(/\s+/).slice(0, 3).join('.') : '')) + " '" + (el.textContent || el.value || el.getAttribute('aria-label') || '')
        .replace(/\s+/g, ' ').trim().slice(0, 25) + "'";
    const controls = [...root.querySelectorAll('button, .btn, input:not([type=hidden]), select, textarea, .sidebar-link, '
        + '.nav-link, .dropdown-item, summary, .form-check-label, .footer-links a')]
        .filter(el => (scope || !el.closest('.modal')) && el.checkVisibility() && !el.closest('.visually-hidden, .visually-hidden-focusable'))
        // A btn-check is a hidden radio or check box: the .btn label beside it is the target, measured on its own.
        .filter(el => !el.classList.contains('btn-check'));
    const small = [], tinyText = [];
    let measured = 0;
    for (const el of controls) {
        if (!el.getBoundingClientRect().width || !el.getBoundingClientRect().height) continue;
        // A check box or a radio inside its label is reached through the label: the label is measured.
        const holder = el.matches('input[type=checkbox], input[type=radio]') && el.closest('label');
        // A file editor (CodeMirror) takes the keys in a one-line textarea kept out of sight: the editor is the target.
        const editor = el.matches('.CodeMirror textarea') && el.closest('.CodeMirror');
        const r = (holder || editor || el).getBoundingClientRect();
        measured++;
        const label = el.classList.contains('form-check-label');
        // A check box or a radio inside a .form-check is reached through its label, measured on its own.
        const inCheck = el.matches('input[type=checkbox], input[type=radio]') && el.closest('.form-check')
            && el.closest('.form-check').querySelector('.form-check-label');
        if (!inCheck && (r.height < 43.5 || (!label && r.width < 43.5)))
            small.push(name(holder || editor || el) + ' ' + Math.round(r.width) + 'x' + Math.round(r.height));
        if (el.matches('input:not([type=checkbox]):not([type=radio]):not([type=range]):not([type=button]):not([type=submit]), select, textarea')
            && parseFloat(getComputedStyle(el).fontSize) < 16)
            tinyText.push(name(el) + ' ' + getComputedStyle(el).fontSize);
    }
    return { measured, small, tinyText };
}

(async () => {
    const map = (process.env.MAP || '').split(' ');
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM,
        args: map.length === 2 ? ['--host-resolver-rules=MAP ' + map[0] + ' ' + map[1]] : [] });
    const errors = [];
    try {
        console.log('== Under a finger (390 px, touch) ==');
        const phone = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB', viewport: { width: 390, height: 844 },
            deviceScaleFactor: 2, isMobile: true, hasTouch: true });
        const first = await phone.newPage();
        first.on('pageerror', e => errors.push(String(e)));
        await first.goto(BASE + '/index');
        check('the browser says it is a touch screen (pointer: coarse)', await first.evaluate(() => matchMedia('(pointer: coarse)').matches));
        const login = await first.evaluate(measure, null);
        check('/index: ' + login.measured + ' controls, each at least 44 px' + (login.small.length ? ': ' + login.small.join('; ') : ''), login.small.length === 0);
        check('/index: every field\'s text at least 16 px' + (login.tinyText.length ? ': ' + login.tinyText.join('; ') : ''), login.tinyText.length === 0);
        await first.close();
        const page = await signIn(phone);
        page.on('pageerror', e => errors.push(String(e)));
        let total = login.measured, dialogs = 0, tableCells = 0;
        for (const path of PAGES) {
            await page.goto(BASE + path);
            await page.waitForLoadState('networkidle', { timeout: 60000 }).catch(() => {});
            await page.waitForTimeout(1200);
            // What a tap would show: collapsed sections, the other tabs.
            await page.evaluate(() => {
                document.querySelectorAll('.collapse:not(.show)').forEach(e => e.classList.add('show'));
                document.querySelectorAll('.tab-pane:not(.active)').forEach(e => e.classList.add('show', 'active'));
                document.querySelectorAll('details').forEach(e => { e.open = true; });
            });
            const r = await page.evaluate(measure, null);
            total += r.measured;
            check(path + ': ' + r.measured + ' controls, each at least 44 px' + (r.small.length ? ': ' + r.small.slice(0, 12).join('; ')
                + (r.small.length > 12 ? ' (+' + (r.small.length - 12) + ')' : '') : ''), r.small.length === 0);
            check(path + ': every field\'s text at least 16 px' + (r.tinyText.length ? ': ' + r.tinyText.slice(0, 8).join('; ') : ''), r.tinyText.length === 0);
            // Below 992 px a table-cards table is a pile of cards: each row a block, each cell showing which column
            // it was (data-label, written before it by ::before).
            const cells = await page.evaluate(() => {
                const name = td => (td.closest('table').id || td.closest('table').getAttribute('aria-label') || 'table')
                    + " '" + td.textContent.trim().slice(0, 20) + "'";
                const rows = [...document.querySelectorAll('.table-cards tbody tr')].filter(tr => tr.cells.length > 1 && tr.checkVisibility());
                const all = rows.flatMap(tr => [...tr.cells]).filter(td => td.checkVisibility() && td.textContent.trim());
                const shown = td => getComputedStyle(td, '::before').content.replace(/^"|"$/g, '');
                return [all.length, all.filter(td => !td.dataset.label).slice(0, 6).map(name),
                    all.filter(td => td.dataset.label && shown(td) !== td.dataset.label).slice(0, 6).map(name),
                    rows.filter(tr => getComputedStyle(tr).display !== 'block').slice(0, 6).map(tr => name(tr.cells[0]))];
            });
            const [count, bare, unshown, notCards] = cells;
            tableCells += count;
            if (bare.length) check(path + ': a table shown as cards, a cell without its column\'s name: ' + bare.join('; '), false);
            if (unshown.length) check(path + ': a table shown as cards, a column\'s name not written before its cell: ' + unshown.join('; '), false);
            if (notCards.length) check(path + ': a table-cards row still drawn as a table row: ' + notCards.join('; '), false);
            const modals = await page.evaluate(() => [...document.querySelectorAll('.modal[id]')].map(m => m.id));
            for (const id of modals) {
                await page.evaluate(i => { const m = document.getElementById(i); m.classList.add('show'); m.style.display = 'block'; }, id);
                const d = await page.evaluate(measure, '#' + id);
                await page.evaluate(i => { const m = document.getElementById(i); m.classList.remove('show'); m.style.display = 'none'; }, id);
                dialogs++; total += d.measured;
                if (d.small.length || d.tinyText.length)
                    check(path + ' #' + id + ': ' + d.measured + ' controls at least 44 px, text at least 16 px: '
                        + d.small.concat(d.tinyText).slice(0, 10).join('; '), false);
            }
        }
        // The side menu, opened as a finger would.
        await page.goto(BASE + '/home');
        const toggle = await page.$('[data-bs-toggle="offcanvas"][data-bs-target="#sidebar"]');
        check('the button that opens the menu is there', !!toggle);
        if (toggle) { await toggle.click(); await page.waitForTimeout(600); }
        const menu = await page.evaluate(() => [...document.querySelectorAll('.sidebar-link')].filter(el => el.checkVisibility({ visibilityProperty: true }))
            .map(el => Math.round(el.getBoundingClientRect().height)));
        check('the menu, opened: ' + menu.length + ' entries, each at least 44 px high (' + [...new Set(menu)].join(', ') + ')',
            menu.length >= 15 && menu.every(h => h >= 44));
        check('at least 23 pages, ' + MIN_CONTROLS + ' controls and ' + MIN_DIALOGS + ' dialogs measured (' + PAGES.length + ', ' + total + ', ' + dialogs + ')',
            PAGES.length >= 23 && total >= MIN_CONTROLS && dialogs >= MIN_DIALOGS);
        // Each cell is checked above; this floor only says the tables were found at all.
        check('the tables shown as cards: ' + tableCells + ' cells, each a block with its column\'s name written before it (at least ' + MIN_CELLS + ')',
            tableCells >= MIN_CELLS);
        // At 320 px (r9) nothing makes the page scroll sideways.
        await page.setViewportSize({ width: 320, height: 700 });
        const wide = [];
        for (const path of PAGES) {
            await page.goto(BASE + path);
            await page.waitForLoadState('networkidle', { timeout: 60000 }).catch(() => {});
            await page.waitForTimeout(600);
            // Against the 320 px set, not window.innerWidth: on a phone (isMobile) Chrome zooms a page that is too wide
            // out to fit it, and innerWidth grows with it: the pages of before passed with 7 px too many (13 on Updates).
            const over = await page.evaluate(() => document.documentElement.scrollWidth - 320);
            if (over > 1) wide.push(path + ' +' + over + ' px');
        }
        check('at 320 px no page scrolls sideways (' + PAGES.length + ' pages' + (wide.length ? ': ' + wide.join(', ') : '') + ')', wide.length === 0);
        await phone.close();

        console.log('\n== Less motion asked, and not ==');
        for (const motion of ['reduce', 'no-preference']) {
            const context = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB', reducedMotion: motion });
            const p = await signIn(context);
            p.on('pageerror', e => errors.push(String(e)));
            for (const path of ['/home', '/mysql_config', '/php_config', '/server']) {
                await p.goto(BASE + path);
                await p.waitForLoadState('networkidle', { timeout: 60000 }).catch(() => {});
                const [moving, sample, scroll] = await p.evaluate(() => {
                    const all = [...document.querySelectorAll('*')].filter(el => getComputedStyle(el).transitionDuration
                        .split(',').some(d => parseFloat(d) > 0));
                    return [all.length, all.slice(0, 4).map(el => el.tagName.toLowerCase() + '.' + String(el.className).split(' ')[0]),
                        typeof panelScrollBehavior === 'function' ? panelScrollBehavior() : '(not defined)'];
                });
                if (motion === 'reduce') {
                    check(path + ', less motion: no transition (' + moving + (moving ? ': ' + sample.join(', ') : '') + ')', moving === 0);
                    check(path + ", less motion: scripts scroll at once ('" + scroll + "')", scroll === 'auto');
                } else {
                    check(path + ', motion allowed: the transitions are there (' + moving + ')', path !== '/home' || moving > 0);
                    check(path + ", motion allowed: scripts scroll smoothly ('" + scroll + "')", scroll === 'smooth');
                }
            }
            await context.close();
        }
        check('no script error (' + errors.slice(0, 3).join(' | ') + ')', errors.length === 0);
    } catch (e) { console.log('  FAILED ' + e.stack); failed++; }
    finally {
        await browser.close();
        console.log(failed === 0 ? '\nALL OK' : '\n' + failed + ' FAILED');
        process.exit(failed === 0 ? 0 : 1);
    }
})();
