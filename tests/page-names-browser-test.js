// Every page of the menu, signed in on the panel of a FreeBSD test machine: the names its own scripts call exist on the
// page. As in DaemoxCP Mail, where Home called an escaper its page did not have (MAIL-PARITY.md stage 6). Here the
// Kafka page called pollKafkaJob, which no script declared (found 18/12/2026): deleting a connector with its topics
// stopped there with an error, so the job was never followed. The page's own scripts are read (the panel's files and
// the dictionary, not the vendor's libraries); the names called and not declared anywhere in them are looked up in the
// loaded page, and one that is not there fails.
//
// ONLY on a test machine: it signs in with a test passkey (a credential for Chrome's virtual authenticator, as
// CDP WebAuthn.addCredential takes it).
//   BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" PASSKEY=<credential .json> \
//     CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/page-names-browser-test.js
const { chromium } = require('playwright');
const fs = require('fs');

const BASE = process.env.BASE;
const PAGES = ['/home', '/virtualhosts', '/add_vhost', '/cloudflare', '/files', '/website_backups', '/ftp', '/list_mysql_user_db',
    '/add_mysql_user_db', '/change-mysql-password', '/primary_keys', '/sql_import', '/sql_export', '/truncate_db',
    '/php_config', '/mysql_config', '/mysql_ssl', '/kafka', '/updates', '/server', '/security', '/cron', '/admins', '/settings', '/account'];
const KEYWORDS = new Set(('if for while switch catch function return typeof new await async do else try finally throw '
    + 'delete void in of instanceof yield super this class import export case with').split(' '));
// Without comments, strings, regular expressions and the text of template literals, whose ${...} keep their code: a
// small reader, because a quote inside a regular expression (escHtml's /'/g) or a template's text ("MB (") would
// otherwise be read as code.
const REGEX_AFTER = new Set(['return', 'typeof', 'case', 'do', 'else', 'in', 'of', 'new', 'delete', 'void', 'throw', 'yield', 'await']);
function strip(src) {
    let out = '', i = 0, depth = 0, last = '';
    const n = src.length, open = [];
    function template(j) {
        while (j < n) {
            if (src[j] === '\\') { j += 2; continue; }
            if (src[j] === '`') { out += ' "" '; last = 'x'; return j + 1; }
            if (src[j] === '$' && src[j + 1] === '{') { out += ' ( '; depth++; open.push(depth); last = '('; return j + 2; }
            j++;
        }
        return n;
    }
    while (i < n) {
        const c = src[i], d = src[i + 1];
        if (c === '/' && d === '/') { while (i < n && src[i] !== '\n') i++; continue; }
        if (c === '/' && d === '*') { const e = src.indexOf('*/', i + 2); i = e < 0 ? n : e + 2; out += ' '; continue; }
        if (c === "'" || c === '"') {
            let j = i + 1;
            while (j < n && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
            out += ' "" '; last = 'x'; i = j + 1; continue;
        }
        if (c === '`') { i = template(i + 1); continue; }
        if (c === '}' && open.length && depth === open[open.length - 1]) { open.pop(); depth--; out += ' ) '; i = template(i + 1); continue; }
        if (c === '/' && (last === '' || /[(,=:[!&|?{};+\-*%<>~^]/.test(last) || REGEX_AFTER.has(last))) {
            let j = i + 1, inClass = false;
            while (j < n && src[j] !== '\n') {
                if (src[j] === '\\') { j += 2; continue; }
                if (src[j] === '[') inClass = true; else if (src[j] === ']') inClass = false; else if (src[j] === '/' && !inClass) break;
                j++;
            }
            j++;
            while (j < n && /[a-z]/.test(src[j])) j++;
            out += ' /r/ '; last = 'x'; i = j; continue;
        }
        if (/[A-Za-z_$]/.test(c)) {
            let j = i;
            while (j < n && /[\w$]/.test(src[j])) j++;
            const word = src.slice(i, j);
            out += word; last = word; i = j; continue;
        }
        if (c === '{') depth++;
        else if (c === '}') depth--;
        out += c;
        if (!/\s/.test(c)) last = /[0-9)\].]/.test(c) ? 'x' : c;
        i++;
    }
    return out;
}
function declared(src) {
    const names = new Set();
    const add = re => { let m; while ((m = re.exec(src)) !== null) names.add(m[1]); };
    add(/function\s*\*?\s*([A-Za-z_$][\w$]*)/g);
    add(/(?:const|let|var)\s+([A-Za-z_$][\w$]*)/g);
    add(/(?:window|globalThis|self)\.([A-Za-z_$][\w$]*)\s*=/g);
    add(/\b([A-Za-z_$][\w$]*)\s*=(?!=)/g);
    add(/\b([A-Za-z_$][\w$]*)\s*=>/g);
    add(/class\s+([A-Za-z_$][\w$]*)/g);
    add(/catch\s*\(\s*([A-Za-z_$][\w$]*)/g);
    // Parameters and destructured names: every name inside a parameter list.
    let m; const lists = /(?:function\s*\*?\s*[\w$]*\s*\(([^()]*)\)|\(([^()]*)\)\s*=>|(?:const|let|var)\s*[\[{]([^\]}]*)[\]}])/g;
    while ((m = lists.exec(src)) !== null) for (const n of (m[1] || m[2] || m[3] || '').match(/[A-Za-z_$][\w$]*/g) || []) names.add(n);
    return names;
}
function called(src) {
    const names = new Set(); let m; const re = /(^|[^.\w$])([A-Za-z_$][\w$]*)\s*\(/g;
    while ((m = re.exec(src)) !== null) if (!KEYWORDS.has(m[2])) names.add(m[2]);
    return names;
}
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

(async () => {
    const map = (process.env.MAP || '').split(' ');
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM,
        args: map.length === 2 ? ['--host-resolver-rules=MAP ' + map[0] + ' ' + map[1]] : [] });
    let found = 0;
    try {
        const context = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB' });
        const page = await signIn(context);
        for (const p of PAGES) {
            await page.goto(BASE + p);
            await page.waitForLoadState('networkidle', { timeout: 60000 }).catch(() => {});
            const sources = await page.evaluate(async () => {
                const out = [];
                for (const s of document.scripts) {
                    // The vendor's libraries (Bootstrap, CodeMirror) are not the panel's: only the panel's own scripts.
                    if (s.src) { if (!/\/(vendor|cm)\//.test(s.src)) { try { out.push(await fetch(s.src).then(r => r.text())); } catch (e) { /* not ours */ } } }
                    else out.push(s.textContent);
                }
                return out;
            });
            const src = strip(sources.join('\n;\n'));
            const decl = declared(src);
            const calls = called(src);
            const candidates = [...calls].filter(n => !decl.has(n));
            // A page whose scripts were not read would pass with nothing looked up.
            if (calls.size < 50) { console.log('  FAILED ' + p + ': only ' + calls.size + ' names called: its scripts were not read'); found++; continue; }
            const missing = await page.evaluate(names => names.filter(n => {
                try { return typeof eval(n) === 'undefined'; } catch (e) { return true; }
            }), candidates);
            const files = await page.evaluate(() => [...document.scripts].map(s => s.src).filter(Boolean).length);
            console.log((missing.length ? '  FAILED ' : '  OK     ') + p + ': ' + (missing.length ? 'not defined: ' + missing.join(', ')
                : 'every name it calls is there') + ' (' + candidates.length + ' names looked up, ' + files + ' script files)');
            found += missing.length;
        }
    } catch (e) { console.log('  FAILED ' + e.stack); found++; }
    finally {
        await browser.close();
        console.log(found === 0 ? '\nALL OK' : '\n' + found + ' FAILED');
        process.exit(found === 0 ? 0 : 1);
    }
})();
