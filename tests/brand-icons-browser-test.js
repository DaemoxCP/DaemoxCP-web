// DaemoxCP Web's logo on the real panel of a FreeBSD test machine (MAIL-PARITY.md stage 10, as DaemoxCP Mail's): here
// only the browser and Node run. No sign-in: the sign-in page and the icons are public.
//
//   1. The sign-in page links the tab's icon and the home screen icon, and draws the mark (an image that loaded,
//      decorative: alt="", the name follows it), in both themes.
//   2. The files as the panel serves them: favicon.svg and mark.svg as image/svg+xml, apple-touch-icon.png as
//      image/png, all with nosniff, and each byte for byte the file in the running jar.
//   3. A name outside vendor/ or with a folder in it: 404, not a file.
//
// ONLY on a test machine. Usage:
//   BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" REMOTE=root@<test machine> \
//     REMOTE_KEY=<ssh key> CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/brand-icons-browser-test.js [screenshots]
const { chromium } = require('playwright');
const { execFileSync } = require('child_process');
const crypto = require('crypto');
const https = require('https');
const fs = require('fs');
const path = require('path');

const BASE = process.env.BASE;
const map = (process.env.MAP || '').split(' ').filter(Boolean);
const SSH = ['-n', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10', '-o', 'IdentitiesOnly=yes',
    '-i', (process.env.REMOTE_KEY || '').replace(/^~/, process.env.HOME)];
const shots = process.argv[2];
let failures = 0;
function check(what, ok) { console.log((ok ? '  OK     ' : '  FAILED ') + what); if (!ok) failures++; }

function remote(command) {
    return execFileSync('ssh', [...SSH, process.env.REMOTE, command], { encoding: 'utf8', maxBuffer: 1 << 24 });
}

/**
 * A GET to the panel with the path sent as it is written (a browser, or Playwright's request, would resolve ".."),
 * to the machine's address with the panel's name for TLS and Host.
 */
function get(pathAsIs) {
    const url = new URL(BASE);
    const host = map.length === 2 && map[0] === url.hostname ? map[1] : url.hostname;
    return new Promise((resolve, reject) => {
        const req = https.request({ host, port: url.port || 443, servername: url.hostname, path: pathAsIs, method: 'GET',
            headers: { Host: url.host }, rejectUnauthorized: false, timeout: 20000 }, res => {
            const chunks = [];
            res.on('data', c => chunks.push(c));
            res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) }));
        });
        req.on('timeout', () => req.destroy(new Error('no answer in 20 s: ' + pathAsIs)));
        req.on('error', reject);
        req.end();
    });
}

/** The SHA-256 of a file inside the jar that runs on the test machine. */
function jarSha(entry) {
    return remote('unzip -p /home/panel/daemoxcp-web.jar ' + entry + ' | sha256 -q').trim();
}

(async () => {
    if (!BASE || !process.env.REMOTE || !process.env.REMOTE_KEY) throw new Error('BASE, REMOTE and REMOTE_KEY are needed');
    const browser = await chromium.launch({ executablePath: process.env.CHROMIUM,
        args: map.length === 2 ? ['--host-resolver-rules=MAP ' + map[0] + ' ' + map[1]] : [] });
    try {
        for (const scheme of ['light', 'dark']) {
            console.log('== 1. The sign-in page, ' + scheme + ' ==');
            const context = await browser.newContext({ ignoreHTTPSErrors: true, locale: 'en-GB', colorScheme: scheme });
            const page = await context.newPage();
            const response = await page.goto(BASE + '/index');
            check('the sign-in page (' + response.status() + ')', response.status() === 200);
            const links = await page.evaluate(() => [
                document.querySelector('link[rel="icon"]')?.getAttribute('href'),
                document.querySelector('link[rel="icon"]')?.getAttribute('type'),
                document.querySelector('link[rel="apple-touch-icon"]')?.getAttribute('href')]);
            check('the tab\'s icon is /vendor/favicon.svg, an SVG (' + links[0] + ', ' + links[1] + ')',
                links[0] === '/vendor/favicon.svg' && links[1] === 'image/svg+xml');
            check('the home screen icon is /vendor/apple-touch-icon.png (' + links[2] + ')', links[2] === '/vendor/apple-touch-icon.png');
            await page.waitForFunction(() => { const m = document.querySelector('.login-logo img'); return m && m.complete; }, null, { timeout: 15000 });
            // Arrays, not objects: the browser tests' object keys are the server's names (MockKeysTest).
            const [src, alt, natural, width, nameAfter, iconFont] = await page.evaluate(() => {
                const m = document.querySelector('.login-logo img');
                const r = m.getBoundingClientRect();
                const title = document.querySelector('h1');
                return [m.getAttribute('src'), m.getAttribute('alt'), m.naturalWidth, Math.round(r.width),
                    !!title && (m.compareDocumentPosition(title) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0 && title.textContent.trim().length > 0,
                    document.querySelectorAll('.login-logo i').length];
            });
            check('the mark is drawn (' + [src, natural, width].join(', ') + ')', src === '/vendor/mark.svg' && natural > 0 && width >= 48);
            check('the mark is decorative: alt="", the name follows it as the heading', alt === '' && nameAfter);
            check('no icon font in the logo', iconFont === 0);
            if (shots) { fs.mkdirSync(shots, { recursive: true }); await page.screenshot({ path: path.join(shots, 'brand-sign-in-' + scheme + '.png') }); }
            await context.close();
        }

        console.log('\n== 2. The files as the panel serves them ==');
        for (const [file, type] of [['favicon.svg', 'image/svg+xml'], ['mark.svg', 'image/svg+xml'], ['apple-touch-icon.png', 'image/png']]) {
            const r = await get('/vendor/' + file);
            const sha = crypto.createHash('sha256').update(r.body).digest('hex');
            check(file + ': ' + r.status + ', ' + r.headers['content-type'] + ', nosniff',
                r.status === 200 && r.headers['content-type'] === type && r.headers['x-content-type-options'] === 'nosniff');
            check(file + ': the file in the running jar, byte for byte', sha === jarSha('vendor/' + file));
        }
        const png = (await get('/vendor/apple-touch-icon.png')).body;
        check('the home screen icon is 180 x 180 (' + png.readUInt32BE(16) + ' x ' + png.readUInt32BE(20) + ')',
            png.readUInt32BE(16) === 180 && png.readUInt32BE(20) === 180);

        console.log('\n== 3. Names that are not a vendor file ==');
        for (const name of ['/vendor/../vendor/mark.svg', '/vendor/sub/mark.svg', '/vendor/nothing.png', '/vendor/.mark.svg',
            '/vendor/%2e%2e%2fbuild-info.properties', '/mark.svg']) {
            const r = await get(name);
            const text = r.body.toString('utf8');
            check(name + ': not a file (' + r.status + ')', !text.includes('<svg') && !text.includes('version=')
                && (r.status === 404 || !(r.headers['content-type'] || '').startsWith('image/')));
        }
    } finally {
        await browser.close();
    }
    console.log(failures === 0 ? '\nALL OK' : '\nFAILED: ' + failures);
    process.exit(failures === 0 ? 0 : 1);
})().catch(e => { console.log('Error: ' + e.message); process.exit(1); });
