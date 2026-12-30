// The frame of the web panel pages in Chromium: the sidebar with sections, the top bar,
// the panel that opens on the phone, the "Skip to content" link and the language switch.
// The server is simulated: it serves the pages as the panel completes them (PageGenerator,
// Italian or English according to the chosen language) and answers /api/language like the
// panel (I18nTest tests the real choice: cookie, account, Accept-Language).
//
// Usage (from the project root, after mvn package):
//   D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
//     && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
//   NODE_PATH=$(npm root -g) node tests/layout-browser-test.js $D [screenshots-folder]
const { chromium } = require('playwright');
const { policyHeaders, recordRefusals } = require('./strict-policy');
const { watchNames } = require('./screen-reader-watch');
const { componentFaults } = require('./component-colours');
const fs = require('fs');
const path = require('path');

const pagesDir = process.argv[2];
const shotsDir = process.argv[3];
const resourcesDir = path.join(__dirname, '..', 'src', 'main', 'resources');
// The page texts expected in each language, read by key from the panel's own language files: the test switches
// between Italian and English on purpose, so it needs both.
const IT = JSON.parse(fs.readFileSync(path.join(resourcesDir, 'lang', 'it.json'), 'utf8'));
const EN = JSON.parse(fs.readFileSync(path.join(resourcesDir, 'lang', 'en.json'), 'utf8'));
const BASE = 'http://panel.test';
let failedOnes = 0;
function isTrue(whatText, ok) {
    console.log((ok ? '  OK   ' : '  FAILED ') + whatText);
    if (!ok) failedOnes++;
}

let language = 'it';
const changes = [];
// The language menu as Layout writes it. Whatever the panel's languages are, the pages here get the one of Italian and
// English (language-menu.xx.html), and /home3 the one of three languages.
const SWITCH = /<div class="dropdown lang-switch">[\s\S]*?<\/ul><\/div>/g;
let menuSwaps = 0;
const PAGE_FILES = { '/index': 'index', '/home': 'home', '/home3': 'home', '/updates': 'updates', '/server': 'server', '/security': 'security', '/cron': 'cron', '/mysql_ssl': 'mysqlssl', '/account': 'account' };

async function serveRoute(route) {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (PAGE_FILES[p]) {
        const f = path.join(pagesDir, PAGE_FILES[p] + (language === 'it' ? '' : '.' + language) + '.html');
        let html = fs.readFileSync(f, 'utf8');
        const choice = fs.readFileSync(path.join(pagesDir, p === '/home3' ? 'language-menu-three.html' : 'language-menu.' + language + '.html'), 'utf8');
        html = html.replace(SWITCH, () => { if (p === '/home3') menuSwaps++; return choice; });
        return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', headers: policyHeaders(f), body: html.replace(/\{\{CSRF_TOKEN\}\}/g, 'csrf-test') });
    }
    if (p.startsWith('/i18n/')) return route.fulfill({ status: 200, contentType: 'application/javascript', body: fs.readFileSync(path.join(pagesDir, p)) });
    if (p.startsWith('/vendor/') || p.startsWith('/fa/') || p.startsWith('/assets/') || p.startsWith('/cm/')) {
        const f = path.join(resourcesDir, p);
        if (!fs.existsSync(f)) return route.fulfill({ status: 404, body: '' });
        const mimeType = p.endsWith('.css') ? 'text/css' : p.endsWith('.js') ? 'application/javascript' : p.endsWith('.woff2') ? 'font/woff2' : 'application/octet-stream';
        return route.fulfill({ status: 200, contentType: mimeType, body: fs.readFileSync(f) });
    }
    if (p === '/api/language') {
        // The token in its header since PAGES-SHAPE.md section 15 (06/12/2026), never in the body
        const bodyPart = JSON.parse(req.postData() || '{}');
        changes.push({ body: bodyPart, token: req.headers()['x-csrf-token'] });
        if (req.headers()['x-csrf-token'] !== 'csrf-test' || 'csrf_token' in bodyPart || !['it', 'en'].includes(bodyPart.language)) {
            return route.fulfill({ status: 403, contentType: 'application/json', body: '{"success":false}' });
        }
        language = bodyPart.language;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, language: language }) });
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{"success":false}' });
}

async function textValue(page, sel) { return (await page.textContent(sel)).replace(/\s+/g, ' ').trim(); }

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    const ctx = await browser.newContext({ viewport: { width: 1366, height: 900 } });
    await ctx.route('**/*', serveRoute);
    const page = await ctx.newPage();
    // The pages served with the strict policy (strict-policy.js): every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const unnamed = await watchNames(page);
    const errorList = [];
    page.on('pageerror', e => errorList.push(String(e)));
    page.on('console', m => { if (m.type() === 'error' && !m.text().includes('Failed to load resource')) errorList.push(m.text()); });

    console.log('\n== The sidebar ==');
    await page.goto(BASE + '/home');
    const sections = await page.$$eval('.sidebar-section-title', e => e.map(x => x.textContent.trim()));
    isTrue('four sections: ' + sections.join(', '), JSON.stringify(sections) === JSON.stringify([IT['nav.section.sites'], IT['nav.section.databases'], IT['nav.section.services'], IT['nav.section.system']]));
    const entries = await page.$$eval('.sidebar-link', e => e.map(x => x.textContent.trim()));
    isTrue(entries.length + ' entries, from Home to Settings', entries.length === 21 && entries[0] === IT['nav.home'] && entries[entries.length - 1] === IT['nav.settings']);
    const serviceLinks = await page.$$eval('.sidebar-section', (s, title) => {
        const section = s.find(x => x.querySelector('.sidebar-section-title').textContent.trim() === title);
        return section ? [...section.querySelectorAll('.sidebar-link')].map(a => a.getAttribute('href')) : [];
    }, IT['nav.section.services']);
    isTrue('Services: PHP, MySQL configuration and SSL, Kafka', JSON.stringify(serviceLinks) === JSON.stringify(['/php_config', '/mysql_config', '/mysql_ssl', '/kafka']));
    isTrue('Home marked as the current page', await page.getAttribute('.sidebar-link.active', 'href') === '/home'
        && await page.getAttribute('.sidebar-link.active', 'aria-current') === 'page' && await page.locator('.sidebar-link.active').count() === 1);
    isTrue('the sidebar is visible and fixed on the left', await page.isVisible('#sidebar')
        && await page.evaluate(() => getComputedStyle(document.getElementById('sidebar')).position) === 'fixed');
    isTrue('the menu button is not shown on the computer', !(await page.isVisible('.topbar-toggle')));
    isTrue('the sections are lists with their name (aria-labelledby)', await page.evaluate(() =>
        [...document.querySelectorAll('.sidebar-section ul')].every(u => document.getElementById(u.getAttribute('aria-labelledby')))));
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'frame-home.png') });

    await page.goto(BASE + '/updates');
    isTrue('Updates: active entry and "System > Updates" at the top', await page.getAttribute('.sidebar-link.active', 'href') === '/updates'
        && await textValue(page, '.topbar-title') === IT['nav.section.system'] + ' › ' + IT['nav.updates']);
    await page.goto(BASE + '/account');
    isTrue('Account: no active entry on the left, the Account button marked at the top', await page.locator('.sidebar-link.active').count() === 0
        && await page.getAttribute('.topbar a[href="/account"]', 'aria-current') === 'page');

    console.log('\n== Skip to content ==');
    await page.goto(BASE + '/cron');
    await page.keyboard.press('Tab');
    isTrue('the first Tab goes to "Skip to content"', await page.evaluate(() => document.activeElement.textContent.trim()) === IT['layout.skipToContent']
        && await page.evaluate(() => document.activeElement.classList.contains('skip-link')));
    await page.keyboard.press('Enter');
    isTrue('and Enter goes to the page content', await page.evaluate(() => document.activeElement.id) === 'main');

    console.log('\n== The language menu ==');
    const GLOBE = '.lang-switch .dropdown-toggle';
    const choose = async l => { await page.click(GLOBE); await page.click(`[data-set-lang="${l}"]`); };
    const ticked = () => page.$$eval('.lang-switch [aria-current="true"]', e => e.map(x => x.dataset.setLang).join(' '));
    isTrue('Italian: the globe says it, the list is closed', await textValue(page, GLOBE) === IT['layout.language'] + ': ItalianoIT'
        && await page.isVisible('.lang-switch .fa-globe') && await page.isVisible('.lang-switch .lang-name') && !await page.isVisible('.lang-switch .lang-code')
        && !await page.isVisible('[data-set-lang="en"]') && await page.getAttribute('html', 'lang') === 'it');
    await page.focus(GLOBE);
    await page.keyboard.press('Enter');
    await page.keyboard.press('ArrowDown');
    isTrue('with the keyboard: Enter opens it, the arrow goes to the first language', await page.isVisible('[data-set-lang="en"]')
        && await page.evaluate(() => document.activeElement.dataset.setLang) === 'it' && await page.getAttribute(GLOBE, 'aria-expanded') === 'true');
    isTrue('each language in its own language, the one in use ticked and no other', await ticked() === 'it'
        && await page.$$eval('.lang-switch [data-set-lang]', e => e.map(x => x.lang + ':' + x.textContent + ':' + getComputedStyle(x.querySelector('.fa-check')).visibility).join(' ')) === 'it:Italiano:visible en:English:hidden');
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'language-menu.png') });
    await page.keyboard.press('Escape');
    isTrue('Esc closes it and gives the focus back to the globe', !await page.isVisible('[data-set-lang="en"]')
        && await page.evaluate(() => document.activeElement.classList.contains('dropdown-toggle')));
    await Promise.all([page.waitForNavigation(), choose('en')]);
    isTrue('the request: the language in the body, the CSRF token in its header and not in the body', changes.length === 1
        && changes[0].body.language === 'en' && changes[0].token === 'csrf-test' && !('csrf_token' in changes[0].body));
    isTrue('the page comes back in English: lang, sections, entry, top bar', await page.getAttribute('html', 'lang') === 'en'
        && JSON.stringify(await page.$$eval('.sidebar-section-title', e => e.map(x => x.textContent.trim()))) === JSON.stringify([EN['nav.section.sites'], EN['nav.section.databases'], EN['nav.section.services'], EN['nav.section.system']])
        && await textValue(page, '.topbar-title') === EN['nav.section.system'] + ' › ' + EN['nav.cron'] && await textValue(page, '#logoutButton') === EN['nav.logout']);
    isTrue('English ticked, and the footer in English', await ticked() === 'en'
        && (await textValue(page, 'footer')).replace(/( DaemoxCP \w+) \d+\.\d+\.\d+,/, '$1 {version},').includes(EN['footer.textVersion']));
    isTrue('the scripts\' dictionary is the English one', await page.evaluate(updates => window.I18N_LANG === 'en' && t('nav.updates') === updates, EN['nav.updates']));
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'frame-english.png') });
    await choose('en');
    await page.waitForTimeout(300);
    isTrue('choosing the current language again sends nothing', changes.length === 1);
    await Promise.all([page.waitForNavigation(), choose('it')]);
    isTrue('and back to Italian', await page.getAttribute('html', 'lang') === 'it' && await textValue(page, '.topbar-title') === IT['nav.section.system'] + ' › ' + IT['nav.cron']);

    console.log('\n== With three languages: the same menu ==');
    menuSwaps = 0;
    await page.goto(BASE + '/home3');
    const names = await page.$$eval('.lang-switch [data-set-lang]', e => e.map(x => x.dataset.setLang + ':' + x.lang + ':' + x.textContent));
    isTrue('one more line in the list, nothing else changes: ' + names.join(' '), menuSwaps === 1 && await ticked() === 'it'
        && names.join(' ') === 'it:it:Italiano en:en:English es:es:Español');
    await page.evaluate(() => { panelSay('danger', 'a long notice in the same corner '.repeat(4)); });
    await page.click(GLOBE);
    isTrue('open, it is above a notice that comes out at the same corner', await page.evaluate(() => {
        const b = document.querySelector('[data-set-lang="es"]').getBoundingClientRect(), n = document.querySelector('#panelNotices .alert').getBoundingClientRect();
        return n.top < b.bottom && n.left < b.right && document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2).closest('.lang-switch') !== null;
    }));
    await page.click(GLOBE);
    const before = changes.length;
    await Promise.all([page.waitForNavigation(), choose('en')]);
    isTrue('choosing English sends the request with the token and reloads in English', changes.length === before + 1
        && changes[before].body.language === 'en' && changes[before].token === 'csrf-test' && await page.getAttribute('html', 'lang') === 'en');
    await choose('es');
    await page.waitForFunction(text => document.getElementById('panelNotices').textContent.includes(text), EN['common.serverError'].replace('{status}', '403'), { timeout: 5000 }).catch(() => null);
    isTrue('a language the server refuses: the error, in a notice the screen reader reads', changes.length === before + 2
        && (await page.$$eval('#panelNotices [role=alert]', e => e.map(x => x.textContent).join(' '))).includes(EN['common.serverError'].replace('{status}', '403')) && await page.getAttribute('html', 'lang') === 'en');
    language = 'it';

    console.log('\n== Plural forms ==');
    const javaPlurals = JSON.parse(fs.readFileSync(path.join(pagesDir, 'plural-categories.json'), 'utf8'));
    const differences = await page.evaluate(table => {
        const out = [];
        for (const lang of Object.keys(table)) {
            const rules = new Intl.PluralRules(lang);
            for (const n of Object.keys(table[lang])) {
                const browser = rules.select(Number(n));
                if (browser !== table[lang][n]) out.push(lang + ' ' + n + ': Java ' + table[lang][n] + ', browser ' + browser);
            }
        }
        return out;
    }, javaPlurals);
    isTrue(Object.keys(javaPlurals).length + ' languages: Java gives the plural form the browser gives' + (differences.length ? ': ' + differences.slice(0, 8).join('; ') : ''),
        Object.keys(javaPlurals).length >= 20 && differences.length === 0);
    await page.goto(BASE + '/home');
    const one = Object.keys(IT).find(k => k.endsWith('.one') && (IT[k.slice(0, -4) + '.other'] || '').includes('{n}')), counted = one.slice(0, -4);
    isTrue('tn() in Italian: 1 is .one, 2 is .other, a million (a form with no text) falls back to .other (' + counted + ')',
        await page.evaluate(b => tn(b, 1) === t(b + '.one', { n: 1 }) && tn(b, 2) === t(b + '.other', { n: 2 })
            && tn(b, 1000000) === t(b + '.other', { n: 1000000 }) && new Intl.PluralRules('it').select(1000000) === 'many', counted));

    console.log('\n== On the phone ==');
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto(BASE + '/updates');
    isTrue('the globe shows the code alone, the name stays for a screen reader', await page.isVisible('.lang-switch .lang-code')
        && await page.evaluate(() => document.querySelector('.lang-switch .lang-name').offsetWidth) <= 1);
    await page.click(GLOBE);
    isTrue('and its list stays inside the page', await page.evaluate(() => {
        const box = document.querySelector('.lang-switch .dropdown-menu').getBoundingClientRect();
        return box.width > 0 && box.left >= 0 && box.right <= window.innerWidth;
    }));
    await page.click(GLOBE);
    isTrue('the sidebar is closed, the menu button is shown', !(await page.isVisible('.sidebar-link.active')) && await page.isVisible('.topbar-toggle'));
    const pageWidth = await page.evaluate(() => document.documentElement.scrollWidth);
    isTrue('the page does not scroll sideways: ' + pageWidth + 'px', pageWidth <= 390);
    isTrue('on the phone the page name stays, without the section', await page.isVisible('.topbar-title') && !(await page.isVisible('.topbar-section')));
    await page.click('.topbar-toggle');
    await page.waitForSelector('#sidebar.show');
    await page.waitForTimeout(400);
    isTrue('the button opens the menu, with the active entry', await page.isVisible('.sidebar-link.active')
        && await page.getAttribute('.topbar-toggle', 'aria-controls') === 'sidebar');
    isTrue('the focus goes into the open menu', await page.evaluate(() => document.getElementById('sidebar').contains(document.activeElement)));
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'frame-phone-menu.png') });
    await page.keyboard.press('Escape');
    await page.waitForFunction(() => !document.getElementById('sidebar').classList.contains('show'));
    isTrue('Esc closes it', !(await page.isVisible('.sidebar-link.active')));
    await page.click('.topbar-toggle');
    await page.waitForSelector('#sidebar.show');
    await page.waitForTimeout(400);
    await page.click('#sidebar .btn-close');
    await page.waitForFunction(() => !document.getElementById('sidebar').classList.contains('show'));
    isTrue('the X closes it too', !(await page.isVisible('.sidebar-link.active')));

    console.log('\n== One question at a time ==');
    // Bootstrap fires a window's "hidden" when its backdrop has faded, after the window itself: a question asked in
    // between took that event as its own "no", and its "Yes, go ahead" did nothing (measured in Chrome on 27/11).
    await page.setViewportSize({ width: 1366, height: 900 });
    await page.goto(BASE + '/home');
    const shownWith = text => page.waitForFunction(t => document.querySelector('#panelAskModal.show') && document.activeElement
        && ['panelAskCancel', 'panelAskInput'].includes(document.activeElement.id) && document.getElementById('panelAskText').textContent.includes(t), text, { timeout: 5000 });
    await page.evaluate(() => { window.answers = []; panelConfirm('first question').then(a => answers.push(['first', a])); });
    await shownWith('first question');
    await page.click('#panelAskGo');
    await page.evaluate(() => { panelConfirm('second question').then(a => answers.push(['second', a])); });
    const second = await shownWith('second question').then(() => true, () => false);
    isTrue('a question asked while the previous one closes: shown after it', second);
    if (second) await page.click('#panelAskGo');
    await page.waitForFunction(() => answers.length === 2, null, { timeout: 5000 }).catch(() => null);
    isTrue('  and its "Yes, go ahead" answers yes (' + JSON.stringify(await page.evaluate(() => answers)) + ')',
        JSON.stringify(await page.evaluate(() => answers)) === JSON.stringify([['first', true], ['second', true]]));
    await page.waitForFunction(() => !document.querySelector('#panelAskModal.show') && !document.querySelector('.modal-backdrop'), null, { timeout: 5000 });
    await page.evaluate(() => { window.answers = []; panelConfirm('A').then(a => answers.push(['A', a])); panelConfirmDanger('B').then(a => answers.push(['B', a])); });
    await shownWith('A');
    await page.click('#panelAskGo');
    const b = await shownWith('B').then(() => true, () => false);
    isTrue('two questions at once: one after the other, never the second over the first', b);
    if (b) await page.keyboard.press('Escape');
    await page.waitForFunction(() => answers.length === 2, null, { timeout: 5000 }).catch(() => null);
    isTrue('  each with its own answer (' + JSON.stringify(await page.evaluate(() => answers)) + ')',
        JSON.stringify(await page.evaluate(() => answers)) === JSON.stringify([['A', true], ['B', false]]));
    await page.waitForFunction(() => !document.querySelector('#panelAskModal.show'), null, { timeout: 5000 });
    // Bootstrap ignores closing a window still fading in: "Go ahead" clicked that quick answered yes and left the
    // question on the screen (measured with the e2e of the certificates on 05/12).
    await page.waitForFunction(() => !panelAskBusy && !document.querySelector('.modal-backdrop'), null, { timeout: 5000 });
    await page.evaluate(() => {
        window.answers = []; window.fading = null;
        panelConfirm('quick').then(a => answers.push(['quick', a]));
        // Clicked before the window is open: the focus not in it yet (it goes to Cancel once open).
        window.fading = !document.getElementById('panelAskModal').contains(document.activeElement);
        document.getElementById('panelAskGo').click();
    });
    await page.waitForFunction(() => answers.length === 1, null, { timeout: 5000 }).catch(() => null);
    const gone = await page.waitForFunction(() => !document.querySelector('#panelAskModal.show') && !document.querySelector('.modal-backdrop'), null, { timeout: 5000 })
        .then(() => true, () => false);
    isTrue('"Go ahead" clicked while the question still fades in (' + await page.evaluate(() => window.fading) + '): yes, and the window closes once open ('
        + JSON.stringify(await page.evaluate(() => answers)) + ')',
        await page.evaluate(() => window.fading) === true && gone && JSON.stringify(await page.evaluate(() => answers)) === JSON.stringify([['quick', true]]));
    await page.evaluate(() => { window.answers = []; panelPrompt('a name', 'x').then(a => answers.push(['name', a])); });
    await shownWith('');
    await page.fill('#panelAskInput', 'typed');
    await page.click('#panelAskGo');
    await page.waitForFunction(() => answers.length === 1, null, { timeout: 5000 }).catch(() => null);
    isTrue('  a name to write still comes back as written', JSON.stringify(await page.evaluate(() => answers)) === JSON.stringify([['name', 'typed']]));

    console.log('\n== A notice says its kind once ==');
    // The kind is said to screen readers too (a hidden word before the text), never by the colour alone; never twice:
    // t('common.error') already begins with it, and until 12/12/2026 a screen reader read "Error: Error: ...".
    const notices = await page.evaluate(() => {
        document.querySelectorAll('#panelNotices .alert').forEach(n => n.remove());
        panelSay('danger', panelTr('common.error', { message: 'the disk is full' }));
        panelSay('danger', 'the disk is full');
        panelSay('success', 'saved');
        return [document.documentElement.lang, [...document.querySelectorAll('#panelNotices .alert')]
            .map(n => [n.textContent.replace(/\s+/g, ' ').trim(), n.querySelectorAll('.visually-hidden').length])];
    });
    const L = notices[0] === 'en' ? EN : IT, said = notices[1];
    isTrue('an error whose text begins with its kind says it once (' + (said[0] || [])[0] + ')', said.length === 3
        && said[0][0] === L['common.error'].replace('{message}', 'the disk is full') && said[0][0].startsWith(L['notice.danger'] + ': ') && said[0][1] === 0);
    isTrue('  one that does not: its kind for screen readers before it (' + (said[1] || [])[0] + ')', said.length === 3
        && said[1][0] === L['notice.danger'] + ': the disk is full' && said[1][1] === 1);
    isTrue('  a success the same (' + (said[2] || [])[0] + ')', said.length === 3 && said[2][0] === L['notice.success'] + ': saved' && said[2][1] === 1);

    console.log('\n== Dark theme ==');
    await page.setViewportSize({ width: 1366, height: 900 });
    await page.evaluate(() => { localStorage.setItem('theme', 'dark'); });
    await page.goto(BASE + '/home');
    await page.waitForTimeout(400);
    isTrue('the top bar takes the colours of the dark theme', await page.evaluate(() =>
        getComputedStyle(document.querySelector('.topbar')).backgroundColor) === 'rgb(11, 21, 39)');
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'frame-dark.png') });

    // The same switch and the same theme before and after signing in: until 1.0.5 the language in use was red on the sign-in
    // page and grey inside, and the mail panel's sign-in page kept the sun in the dark theme (seen by the owner, 25/12/2026).
    console.log('\n== The top right, before and after signing in ==');
    const LOOK = ['color', 'backgroundColor', 'borderTopColor', 'fontSize', 'fontWeight', 'height'];
    const corner = async () => {
        await page.click(GLOBE);
        await page.waitForTimeout(400); // Bootstrap's buttons fade from one colour to the other
        const seen = await page.evaluate(names => ['.dropdown-toggle', '.dropdown-menu', '.active', '[data-set-lang]:not(.active)'].map(w => {
            const s = getComputedStyle(document.querySelector('.lang-switch ' + w));
            return names.map(n => s[n]).join(' ');
        }), LOOK);
        await page.click(GLOBE);
        return seen;
    };
    for (const chosen of ['light', 'dark']) {
        await page.evaluate(v => localStorage.setItem('theme', v), chosen);
        await page.goto(BASE + '/index');
        await page.waitForTimeout(300);
        const before = await corner();
        const icon = await page.getAttribute('#themeIconLogin', 'class');
        isTrue('sign-in, ' + chosen + ': the theme button shows the ' + (chosen === 'dark' ? 'moon' : 'sun'), icon === (chosen === 'dark' ? 'fas fa-moon' : 'fas fa-sun'));
        await page.goto(BASE + '/home');
        await page.waitForTimeout(300);
        const after = await corner();
        isTrue('  the language menu looks the same as inside: ' + before[0], JSON.stringify(before) === JSON.stringify(after));
        if (JSON.stringify(before) !== JSON.stringify(after)) console.log('         inside: ' + after.join(' | ') + '\n         before: ' + before.join(' | '));
    }
    for (const saved of ['auto', null]) {
        await page.goto(BASE + '/index');
        await page.evaluate(v => { if (v) localStorage.setItem('theme', v); else localStorage.removeItem('theme'); }, saved);
        await page.emulateMedia({ colorScheme: 'light' });
        await page.goto(BASE + '/index');
        const seen = () => page.evaluate(() => document.documentElement.getAttribute('data-theme') + ' ' + document.getElementById('themeIconLogin').className);
        const day = await seen();
        await page.emulateMedia({ colorScheme: 'dark' });
        await page.waitForTimeout(200);
        const night = await seen();
        isTrue('no choice (' + saved + '): the sign-in page follows the system', day === 'light fas fa-sun' && night === 'dark fas fa-moon');
    }
    await page.emulateMedia({ colorScheme: null });

    console.log('\n== Every component of Bootstrap in the panel\'s colours ==');
    for (const chosen of ['light', 'dark']) {
        await page.evaluate(v => localStorage.setItem('theme', v), chosen);
        for (const where of ['/home', '/index']) {
            await page.goto(BASE + where);
            const faults = await componentFaults(page);
            isTrue(where + ', ' + chosen + ': no blue of its own, readable, its marks seen' + (faults.length ? ': ' + faults.join(' | ') : ''), faults.length === 0);
        }
    }

    isTrue('no errors in the pages' + (errorList.length ? ': ' + errorList.join(' | ') : ''), errorList.length === 0);
    isTrue('every table, header, field and button a screen reader can name, every heading at its level' + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);
    isTrue('no refusal of the strict policy' + (refused.length ? ': ' + refused.join(' | ') : ''), refused.length === 0);
    await browser.close();
    console.log('\n' + (failedOnes === 0 ? 'ALL GREEN' : failedOnes + ' CHECKS FAILED'));
    process.exit(failedOnes ? 1 : 0);
})().catch(e => { console.error(e); process.exit(2); });
