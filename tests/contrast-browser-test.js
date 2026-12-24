// Every text of the panel readable, in the light theme and in the dark one: the contrast of each text with what is
// behind it, measured in the browser on the real panel of the TEST VM, at least 4.5:1 (3:1 for large text), the
// minimum of WCAG 1.4.3 that the panel's template promises (r9).
//
// The pages: the sign-in page with each of its steps, the not-found page, then every page of the menu, each in both
// themes (the admin's choice is left as it is: the theme is set on the page, nothing saved), and the pages reached from
// them: Account, the new site, the new database, the first site's edit page and the first database's password page when
// there is one. On each page what is hidden until a click is shown too: every tab is opened as a click opens it
// (Bootstrap's own show, so the page loads what the tab shows: MySQL's variables, its status, its processes), then the
// collapsed sections and all the tabs at once, then every dialog (shown one at a time, measured inside); everything
// that lights up under the pointer (buttons, links, list and menu items, the first rows of a table) is measured again
// there.
//
// A text is measured on its own colour against the colours behind it, composed up to the first opaque one; a
// background image or gradient behind it is said, not guessed. Disabled controls are left out (WCAG leaves them
// out), and so are texts hidden to the eye (visually-hidden) and the options of a select (drawn by the system).
//
// Through an SSH tunnel to the VM's port 2096 (self-signed certificate: errors ignored, for this test machine only);
// the panel's name resolved to the tunnel. Sign-in with a console code. It changes nothing on the panel.
//
// Usage (REMOTE and REMOTE_KEY: the test machine and its SSH key, for the console code):
//   ssh -i <ssh key> -N -L 127.0.0.1:2096:127.0.0.1:2096 root@<test machine> &
//   HOST=<the panel's name> ADMIN=<an administrator's name> REMOTE=root@<test machine> REMOTE_KEY=<ssh key> \
//     [PANEL_DIR=/home/panel] NODE_PATH=<playwright node_modules> node tests/contrast-browser-test.js
const { chromium } = require('playwright');
const { execSync } = require('child_process');
const HOST = process.env.HOST || '127.0.0.1';
// THEMES=light or THEMES=dark: one theme by itself, so that the two can run side by side
const ADMIN = process.env.ADMIN || '';
const PANEL_DIR = process.env.PANEL_DIR || '/home/panel';
const BASE = 'https://' + HOST + ':2096';
if (!process.env.REMOTE || !process.env.REMOTE_KEY) { console.log('REMOTE and REMOTE_KEY are needed: the test machine and its SSH key'); process.exit(2); }
const VM = "ssh -i '" + process.env.REMOTE_KEY.replace(/^~/, process.env.HOME) + "' -o IdentitiesOnly=yes -o ConnectTimeout=10 " + process.env.REMOTE;
let failed = 0;
const check = (what, ok) => { console.log((ok ? '  OK     ' : '  FAILED ') + what); if (!ok) failed++; };
const vm = cmd => execSync(VM + " '" + cmd + "'").toString().trim();

// Measures the texts under root (a selector; the whole page when null). Runs in the page.
function measure(rootSelector) {
    const root = rootSelector ? document.querySelector(rootSelector) : document.body;
    const parse = c => {
        const m = /^rgba?\(([^)]+)\)$/.exec(c.trim());
        if (!m) return null;
        const p = m[1].split(/[\s,\/]+/).filter(Boolean).map(Number);
        return { r: p[0], g: p[1], b: p[2], a: p.length > 3 ? p[3] : 1 };
    };
    const over = (top, below) => ({
        r: top.r * top.a + below.r * (1 - top.a), g: top.g * top.a + below.g * (1 - top.a),
        b: top.b * top.a + below.b * (1 - top.a), a: 1 });
    const lum = c => {
        const f = v => { v /= 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); };
        return 0.2126 * f(c.r) + 0.7152 * f(c.g) + 0.0722 * f(c.b);
    };
    const hex = c => '#' + [c.r, c.g, c.b].map(v => Math.round(v).toString(16).padStart(2, '0')).join('');
    const name = el => el.tagName.toLowerCase() + (el.id ? '#' + el.id : '')
        + [...el.classList].slice(0, 3).map(c => '.' + c).join('');
    // What is behind el: the backgrounds from el up to the first opaque one, composed. A gradient gives one
    // background per colour it passes through (the text must read on each); a picture cannot be measured.
    function behind(el) {
        let stacks = [[]];
        for (let e = el; e; e = e.parentElement) {
            const s = getComputedStyle(e);
            const c = parse(s.backgroundColor);
            const img = s.backgroundImage;
            if (img && img !== 'none') {
                const stops = /url\(/.test(img) ? [] : (img.match(/rgba?\([^)]+\)/g) || []).map(parse).filter(Boolean);
                if (!stops.length) return { image: name(e) };
                stacks = stacks.flatMap(layers => stops.map(stop => [...layers, stop]));
                if (stops.every(stop => stop.a >= 1)) break;
            }
            if (c && c.a > 0) { stacks.forEach(layers => layers.push(c)); if (c.a >= 1) break; }
        }
        return { bgs: stacks.map(layers => {
            let bg = { r: 255, g: 255, b: 255, a: 1 };
            for (let i = layers.length - 1; i >= 0; i--) bg = over(layers[i], bg);
            return bg;
        }) };
    }
    function hiddenToTheEye(el) {
        for (let e = el; e; e = e.parentElement) {
            if (e.classList.contains('visually-hidden') || e.classList.contains('sr-only')) return true;
            const s = getComputedStyle(e);
            if (s.visibility === 'hidden' || s.display === 'none' || parseFloat(s.opacity) === 0) return true;
        }
        return false;
    }
    function disabled(el) {
        for (let e = el; e; e = e.parentElement) {
            if (e.matches(':disabled, [aria-disabled="true"], .disabled')) return true;
        }
        return false;
    }
    const seen = new Set(), bad = [], images = [];
    let measured = 0;
    // An element the page drew again meanwhile (a list refreshed by its script) is gone: nothing of it to measure
    if (!root) return { measured: 0, bad: [], images: [] };
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
        if (!n.nodeValue.trim()) continue;
        const el = n.parentElement;
        if (!el || seen.has(el)) continue;
        seen.add(el);
        if (el.closest('option, script, style, noscript, template')) continue;
        const rects = el.getClientRects();
        if (!rects.length || ![...rects].some(r => r.width >= 2 && r.height >= 2)) continue;
        if (hiddenToTheEye(el) || disabled(el)) continue;
        const s = getComputedStyle(el);
        const fg = parse(s.color);
        let alpha = 1;
        for (let e = el; e; e = e.parentElement) alpha *= parseFloat(getComputedStyle(e).opacity);
        const b = behind(el);
        const text = n.nodeValue.trim().replace(/\s+/g, ' ').slice(0, 60);
        if (b.image) { images.push(name(el) + ' "' + text + '" on ' + b.image); continue; }
        if (!fg) { images.push(name(el) + ' "' + text + '": colour ' + s.color); continue; }
        let ratio = Infinity, shown = null, bg = null;
        for (const candidate of b.bgs) {
            const seenColour = over({ ...fg, a: fg.a * alpha }, candidate);
            const l1 = lum(seenColour), l2 = lum(candidate);
            const r = (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
            if (r < ratio) { ratio = r; shown = seenColour; bg = candidate; }
        }
        const size = parseFloat(s.fontSize), bold = parseInt(s.fontWeight, 10) >= 700;
        const large = size >= 24 || (size >= 18.66 && bold);
        measured++;
        if (ratio < (large ? 3 : 4.5)) {
            bad.push({ where: name(el) + (el.parentElement ? ' in ' + name(el.parentElement) : ''), text,
                ratio: Math.round(ratio * 100) / 100, fg: hex(shown), bg: hex(bg), need: large ? 3 : 4.5 });
        }
    }
    return { measured, bad, images };
}

// Texts for the file manager's editor with the tokens of each mode it loads: comments, strings of both kinds,
// regular expressions, quotes, rules, a closing tag that does not match (an error), numbers, keywords.
const EDITOR_SAMPLES = [
    ['application/x-httpd-php', '<?php\n// a comment\n/* a block */\n$name = "text" . \'more\';\nfunction f(int $x): array { return [1, 2.5, true, null]; }\n?>\n<p class="a">x</b>\n'],
    ['javascript', 'const re = /ab+c/gi; // a comment\nlet s = `a ${re} b`, n = 0x1F, o = { k: \'v\' };\nif (n > 1) throw new Error("e");\n'],
    ['css', '/* a comment */\n@media (min-width: 40rem) { .a > b::after { color: #fff; content: "x"; margin: 0 1em !important; } }\n'],
    ['markdown', '# A title\n\n> a quote\n\n---\n\n*em* **strong** `code` [a link](https://example.org)\n\n- a list\n'],
    ['yaml', '# a comment\nkey: "value"\nlist:\n  - 1\n  - true\n'],
    ['text/x-sql', '-- a comment\nSELECT id, name FROM t WHERE x = \'a\' AND n > 2;\n'],
    ['shell', '#!/bin/sh\n# a comment\nfor f in *.txt; do echo "$f" \'b\'; done\n'],
];

// The states a page's script draws that this panel may not be in (no database for the primary keys' table, no PHP
// setting at each severity, no MySQL setting Debezium refuses, no account's certificate in every state): the same markup
// the script writes, put in the page beside its own and measured there. Kept in step with primary-keys.js,
// php-config.js, mysql-config.js and databases.js (CERT_LOOK, and the dialog's lines to copy).
const STATE_SAMPLES = {
    '/primary_keys': '<table class="table"><tbody>'
        + '<tr class="table-row-ok"><td><span class="status-ok"><i class="fas fa-check" aria-hidden="true"></i> Compatible</span></td></tr>'
        + '<tr class="table-row-error"><td><span class="status-error"><i class="fas fa-exclamation-triangle" aria-hidden="true"></i> Not trackable</span></td></tr>'
        + '</tbody></table>',
    '/php_config': ['critical', 'high', 'medium', 'warning', 'low', 'info']
        .map(s => '<span class="badge severity-' + s + ' me-2">' + s.toUpperCase() + '</span>').join(''),
    '/mysql_config': '<div class="row">' + ['kafka-protected', 'kafka-critical'].map(c => '<div class="col-md-3 mb-3"><div class="card ' + c + '">'
        + '<div class="card-body text-center"><h3 class="h6">Binlog Format</h3><p class="mb-1"><code>ROW</code></p>'
        + '<small class="text-muted">Required: ROW</small><br></div></div></div>').join('') + '</div>'
        + '<div class="variable-row kafka-protected"><span class="variable-name">binlog_format</span><span class="variable-value float-end">ROW</span></div>',
    '/list_mysql_user_db': [['bg-success', 'fa-certificate', 'Its own, until 2027-12-19'], ['bg-warning text-dark', 'fa-hourglass-half', 'Its own, ends on 2027-01-20'],
        ['bg-danger', 'fa-circle-xmark', 'Its own, ended on 2026-12-01'], ['bg-danger', 'fa-file-circle-xmark', 'Its own, copy missing'],
        ['bg-secondary', 'fa-lock', 'TLS, no certificate'], ['bg-warning text-dark', 'fa-users', 'Any of the CA\'s'], ['bg-danger', 'fa-lock-open', 'No TLS'],
        ['bg-secondary', 'fa-gear', 'Set outside the panel'], ['bg-secondary', 'fa-circle-question', 'Not read']]
        .map(b => '<span class="badge ' + b[0] + ' text-long me-2"><i class="fas ' + b[1] + ' me-1" aria-hidden="true"></i>' + b[2] + '</span>').join('')
        + '<button type="button" class="btn btn-link btn-sm p-0 d-block mt-1"><i class="fas fa-plug me-1" aria-hidden="true"></i>How it connects</button>'
        + '<pre class="connect-code mb-0"><code class="text-long">$mysqli = mysqli_init();</code></pre>'
        + '<span class="small text-success">Copied: mysqli.</span> <span class="small text-risk">Not copied: select the lines and copy them by hand.</span>',
};

// Every visible button, link, list or menu item of the page (dialogs aside), and the first rows of each table that
// lights its rows (table-hover), under the pointer one at a time: their colours on hover measured as the others. The
// transitions (0.15 s) are waited out.
async function measureHover(page) {
    const n = await page.evaluate(() => {
        let i = 0;
        const mark = b => {
            const r = b.getBoundingClientRect();
            if (!b.dataset.contrastHover && r.width && r.height && !b.closest('.modal') && !b.disabled
                && getComputedStyle(b).visibility !== 'hidden') b.dataset.contrastHover = String(i++);
        };
        document.querySelectorAll('.btn, button, a[href], [role="button"], .list-group-item-action, .dropdown-item').forEach(mark);
        document.querySelectorAll('.table-hover > tbody').forEach(tb => [...tb.rows].slice(0, 3).forEach(mark));
        return i;
    });
    const all = { measured: 0, bad: [], images: [] };
    for (let i = 0; i < n; i++) {
        const sel = '[data-contrast-hover="' + i + '"]';
        try { await page.hover(sel, { timeout: 2000, force: true }); } catch (e) { continue; }
        await page.waitForTimeout(200);
        const r = await page.evaluate(measure, sel);
        all.measured += r.measured; all.bad.push(...r.bad); all.images.push(...r.images);
    }
    await page.mouse.move(0, 0);
    return all;
}

// Chooses the first site in the file manager and opens its first text file, going down the first folder when a level
// has none (two levels at most): the file's name, or null.
async function openFirstFile(page, settle) {
    const siteName = await page.evaluate(() => { const o = [...document.querySelectorAll('#fmSite option')].find(x => x.value); return o ? o.value : null; });
    if (!siteName) return null;
    await page.selectOption('#fmSite', siteName);
    await settle();
    for (let level = 0; level < 3; level++) {
        const name = await page.evaluate(() => {
            const names = [...document.querySelectorAll('#fmRows .fm-name')];
            const file = names.find(n => /\.(html?|php|css|js|txt|json|xml|md)$/i.test(n.querySelector('.fm-label').textContent));
            const next = file || names.find(n => n.querySelector('.fa-folder'));
            if (next) next.click();
            return file ? file.querySelector('.fm-label').textContent : null;
        });
        await settle();
        if (name) {
            const shown = await page.waitForSelector('.CodeMirror', { timeout: 15000 }).catch(() => null);
            return shown ? name : null;
        }
    }
    return null;
}

(async () => {
    if (!/^[A-Za-z][A-Za-z0-9_-]{2,31}$/.test(ADMIN)) { console.log('ADMIN=<an administrator\'s name> is needed'); process.exit(64); }
    const browser = await chromium.launch({ headless: true, channel: 'chrome', args: HOST === '127.0.0.1' ? [] : ['--host-resolver-rules=MAP ' + HOST + ' 127.0.0.1'] });
    let total = 0;
    const report = (label, r) => {
        total += r.measured;
        const sameColours = new Map();
        for (const b of r.bad) {
            const k = b.fg + ' on ' + b.bg + ' (' + b.ratio + ':1, needs ' + b.need + ')';
            if (!sameColours.has(k)) sameColours.set(k, []);
            sameColours.get(k).push(b.where + ' "' + b.text + '"');
        }
        check(label + ': ' + r.measured + ' texts, all readable', r.bad.length === 0);
        for (const [k, list] of sameColours) {
            console.log('           ' + k + ', ' + list.length + 'x:');
            for (const w of list.slice(0, 4)) console.log('             ' + w);
        }
        for (const i of r.images.slice(0, 3)) console.log('           (not measured: ' + i + ')');
    };
    try {
        for (const theme of (process.env.THEMES || 'light,dark').split(',')) {
            console.log('\n== The ' + theme + ' theme');
            const context = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1400, height: 1000 },
                locale: 'en-US', colorScheme: theme });
            const page = await context.newPage();
            const errors = [];
            page.on('pageerror', e => errors.push(String(e)));
            page.on('dialog', d => d.dismiss());
            // Whatever the admin chose, the theme measured is this one; nothing saved.
            const settle = async () => {
                await page.waitForLoadState('networkidle', { timeout: 30000 }).catch(() => {});
                await page.evaluate(t => document.documentElement.setAttribute('data-theme', t), theme);
                await page.waitForTimeout(400);
                return page.evaluate(() => document.documentElement.getAttribute('data-theme'));
            };
            // Shows what a click would show: each tab opened in turn as a click opens it (what it loads is read only),
            // then the collapsed sections and every tab at once
            const openAll = async () => {
                const tabs = '[data-bs-toggle="tab"], [data-bs-toggle="pill"]';
                const n = await page.evaluate(sel => document.querySelectorAll(sel).length, tabs);
                for (let i = 0; i < n; i++) {
                    await page.evaluate(([sel, j]) => {
                        const t = document.querySelectorAll(sel)[j];
                        if (t && window.bootstrap) window.bootstrap.Tab.getOrCreateInstance(t).show();
                    }, [tabs, i]);
                    await settle();
                }
                await page.evaluate(() => {
                    document.querySelectorAll('.collapse:not(.show)').forEach(e => e.classList.add('show'));
                    document.querySelectorAll('.tab-pane:not(.active)').forEach(e => e.classList.add('show', 'active'));
                });
            };

            await page.goto(BASE + '/');
            check('the sign-in page in the ' + theme + ' theme', await settle() === theme);
            const steps = await page.evaluate(() => [...document.querySelectorAll('.step[id]')].map(s => s.id));
            for (const id of steps) {
                await page.evaluate(i => document.querySelectorAll('.step').forEach(s => s.classList.toggle('active', s.id === i)), id);
                report('  the sign-in page, ' + id, await page.evaluate(measure, null));
                report('  the sign-in page, ' + id + ', what lights up under the pointer', await measureHover(page));
            }
            // The page of a path the panel does not have (SSLWebServer.onlyItsPath): the same signed in or not
            await page.goto(BASE + '/contrast-no-such-page');
            check('the not-found page in the ' + theme + ' theme', await settle() === theme);
            report('  the not-found page', await page.evaluate(measure, null));
            report('  the not-found page, what lights up under the pointer', await measureHover(page));
            await page.goto(BASE + '/');
            await settle();
            const code = vm('cd ' + PANEL_DIR + ' && /usr/local/openjdk25/bin/java -jar daemoxcp-web.jar --lang en --access-code ' + ADMIN + ' 2>/dev/null')
                .match(/([0-9]{4} [0-9]{4} [0-9]{4})/)[1];
            await page.click('#linkConsole');
            await page.fill('#consoleCode', code);
            await page.click('#btnConsole');
            await page.waitForURL(u => new URL(String(u)).pathname !== '/', { timeout: 30000 });
            // A panel with no passkey yet goes to Account to make one; its prompt is not part of this test
            await page.goto(BASE + '/home');
            await settle();
            const pages = await page.evaluate(() => [...new Set([...document.querySelectorAll('nav a[href^="/"], .sidebar a[href^="/"], aside a[href^="/"]')]
                .map(a => a.getAttribute('href').split('#')[0]).filter(h => h && h !== '/logout' && h !== '/'))]);
            check('the menu\'s pages found (' + pages.length + ')', pages.length >= 10);
            // The pages reached from the menu's: Account, the new site, the new database, and the edit page of the
            // first site and the password page of the first database when there is one
            for (const p of ['/account', '/add_vhost', '/add_mysql_user_db']) if (!pages.includes(p)) pages.push(p);
            const firstLink = async (from, prefix) => {
                await page.goto(BASE + from);
                await settle();
                await page.waitForSelector('a[href^="' + prefix + '"]', { timeout: 15000 }).catch(() => {});
                return page.evaluate(pre => { const a = document.querySelector('a[href^="' + pre + '"]'); return a ? a.getAttribute('href') : null; }, prefix);
            };
            const site = await firstLink('/virtualhosts', '/mod_vhost?');
            check('a site\'s edit page found', site !== null);
            if (site) pages.push(site);
            const password = await firstLink('/list_mysql_user_db', '/change-mysql-password?');
            // With no database on this panel the page is measured for a name that does not exist: its form and its
            // answer to that
            pages.push(password || '/change-mysql-password?user=contrast_none&db=contrast_none');

            for (const p of pages) {
                await page.goto(BASE + p);
                await settle();
                await openAll();
                report('  ' + p, await page.evaluate(measure, null));
                report('  ' + p + ', what lights up under the pointer', await measureHover(page));
                if (STATE_SAMPLES[p]) {
                    await page.evaluate(html => {
                        const box = document.createElement('div');
                        box.id = 'contrastStates';
                        box.innerHTML = html;
                        (document.querySelector('main .container, main .container-fluid, main') || document.body).appendChild(box);
                    }, STATE_SAMPLES[p]);
                    report('  ' + p + ', the states it may not be in', await page.evaluate(measure, '#contrastStates'));
                    await page.evaluate(() => document.getElementById('contrastStates').remove());
                }
                // The file manager's editor, as a click on a file opens it (the first site's first file; reading only)
                if (p === '/files') {
                    const opened = await openFirstFile(page, settle);
                    check('  /files: a file opened in the editor (' + opened + ')', opened !== null);
                    if (opened) report('  /files, the editor with ' + opened, await page.evaluate(measure, '.CodeMirror'));
                    // The tokens a site's file may have and that one may not: an editor of the same theme beside it
                    for (const [mode, sample] of EDITOR_SAMPLES) {
                        const theme = await page.evaluate(([m, text]) => {
                            const real = document.querySelector('.CodeMirror');
                            if (!real || !window.CodeMirror) return null;
                            const name = [...real.classList].find(c => c.startsWith('cm-s-')).slice(5);
                            document.getElementById('contrastSample')?.remove();
                            const box = document.createElement('div');
                            box.id = 'contrastSample';
                            real.parentNode.appendChild(box);
                            window.CodeMirror(box, { value: text, mode: m, theme: name, lineNumbers: true }).refresh();
                            return name;
                        }, [mode, sample]);
                        if (theme) report('  /files, the editor (' + theme + ') with ' + mode, await page.evaluate(measure, '#contrastSample'));
                    }
                }
                const modals = await page.evaluate(() => [...document.querySelectorAll('.modal[id]')].map(m => m.id));
                for (const id of modals) {
                    await page.evaluate(i => { const m = document.getElementById(i); m.classList.add('show'); m.style.display = 'block'; }, id);
                    report('  ' + p + ' #' + id, await page.evaluate(measure, '#' + id));
                    await page.evaluate(i => { const m = document.getElementById(i); m.classList.remove('show'); m.style.display = 'none'; }, id);
                }
            }
            check('no script error (' + errors.slice(0, 3).join(' | ') + ')', errors.length === 0);
            await context.close();
        }
    } finally {
        await browser.close();
    }
    console.log('\n' + total + ' texts measured');
    console.log(failed ? failed + ' FAILED' : 'ALL OK');
    process.exit(failed ? 1 : 0);
})().catch(e => { console.error(e); process.exit(1); });
