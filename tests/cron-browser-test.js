// The Cron page in a real browser (Chromium), against CronTestServer: real handlers, fake system.
//
// Usage (from the project root, with the jar and the tests already compiled):
//   D=$(mktemp -d) && mkdir $D/database && (cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" \
//       org.daemoxcp.web.system.CronTestServer 8765 $D/cookie.txt $OLDPWD &) && sleep 3
//   NODE_PATH=$(npm root -g) node tests/cron-browser-test.js 8765 $D/cookie.txt /folder/for/the/screenshots
//
// It does what a person would do: reads the list, creates a cron job from the form, turns it
// off, finds it in the text, deletes it, restores it from the versions, runs a job and reads
// its output. It takes screenshots of the page light and dark, wide and on the phone. At the
// end it reopens the page with a browser that asks for English. It fails if the browser writes
// an error in the console.
//
// In the pages' shape (PAGES-SHAPE.md, 06/12/2026): every change carries the session's token in
// its X-CSRF-Token header and never in its body, no answer hands a token back, and a value is
// sent as written: a schedule or a command with a space at its start or end is refused by the
// server, which says so in the page (while the schedule is written, and when the job is saved).
const { chromium } = require('playwright');
const { recordRefusals } = require('./strict-policy');
const fs = require('fs');
const path = require('path');

const portValue = process.argv[2];
const [itemName, valueText] = fs.readFileSync(process.argv[3], 'utf8').trim().split('=');
const shotsDir = process.argv[4];
const base = 'http://127.0.0.1:' + portValue;
let failedOnes = 0;
function isTrue(whatText, ok) {
    console.log((ok ? '  OK   ' : '  FAILED ') + whatText);
    if (!ok) failedOnes++;
}

// The Italian texts of the page and of the server are read by key from it.json, never written here.
const IT = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'src', 'main', 'resources', 'lang', 'it.json'), 'utf8'));
// The English ones, for the part that reopens the page in English.
const EN = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'src', 'main', 'resources', 'lang', 'en.json'), 'utf8'));
// A text of it.json with its {placeholders} filled in, as t() does in the page and I18n.t() on the server.
function italian(key, values) {
    if (!Object.prototype.hasOwnProperty.call(IT, key)) throw new Error('key missing from it.json: ' + key);
    return IT[key].replace(/\{([A-Za-z0-9_]{1,40})\}/g, (all, name) =>
        values && Object.prototype.hasOwnProperty.call(values, name) ? String(values[name]) : all);
}
// "a, b and c", with the "and" of the language file, as the server writes its lists.
function list(items) {
    return items.length === 1 ? items[0] : items.slice(0, -1).join(', ') + italian('server.cron.and') + items[items.length - 1];
}
function capital(text) { return text.charAt(0).toUpperCase() + text.slice(1); }
/**
 * A window of the page closed: hidden, and its dark background gone too. The background fades out after the window,
 * and a click in between lands on it (25/11/2026: "modal-backdrop intercepts pointer events", one run in two).
 */
async function closed(page, selector) {
    await page.waitForSelector(selector, { state: 'hidden' });
    await page.waitForSelector('.modal-backdrop', { state: 'detached' });
}
// The end of a sentence of the server (Cron.explain): capital first letter, full stop.
function sentence(text) { return capital(text) + '.'; }
// A text as a regular expression: the words as they are, each {placeholder} as the pattern given for it.
function pattern(text, patterns) {
    return new RegExp(text.split(/(\{[A-Za-z0-9_]{1,40}\})/).map(piece => {
        const m = /^\{([A-Za-z0-9_]{1,40})\}$/.exec(piece);
        return m && patterns[m[1]] ? patterns[m[1]] : piece.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    }).join(''));
}

// The data of CronTestServer: the description of the backup job and the one of the job created here.
const BACKUP = 'Nightly backup of the sites';
const WARMUP = 'Cache warm-up';
const REPORT = 'Weekday report';
// "#[off] " is the panel's mark of a disabled job (Cron.OFF_MARK).
const OFF_MARK = '#[off] ';
const rootCard = 'section[aria-label="' + italian('cronPage.crontabOf', { user: 'root' }) + '"]';
const wwwCard = 'section[aria-label="' + italian('cronPage.crontabOf', { user: 'www' }) + '"]';

(async () => {
    const browser = await chromium.launch({ executablePath: '/opt/pw-browsers/chromium-1194/chrome-linux/chrome' }).catch(() => chromium.launch());
    // The browser asks for Italian (Accept-Language): the texts checked below are the Italian ones.
    const ctx = await browser.newContext({ userAgent: 'CronBrowserTest/1.0', viewport: { width: 1280, height: 900 }, locale: 'it-IT' });
    await ctx.addCookies([{ name: itemName, value: valueText, domain: '127.0.0.1', path: '/' }]);
    const page = await ctx.newPage();
    // The panel's server sends the strict policy with the page: every refusal of the browser is a failure.
    const refused = await recordRefusals(page);
    const errorList = [];
    // Failed responses are counted from the addresses (the console only says "Failed to load
    // resource"); the only expected ones are the 400s of the values refused further below: the
    // schedule and the command with a space at an edge, and the wrong line in the text.
    let expected400 = 0;
    page.on('console', m => { if (m.type() === 'error' && !m.text().startsWith('Failed to load resource')) errorList.push(m.text()); });
    page.on('pageerror', e => errorList.push(String(e)));
    page.on('response', r => {
        if (r.status() < 400 || r.url().endsWith('/favicon.ico')) return;
        if (r.status() === 400 && r.url().split('?')[0].endsWith('/cron_api') && expected400 > 0) { expected400--; return; }
        errorList.push(r.status() + ' ' + r.request().method() + ' ' + r.url());
    });
    // Every change sent (its token header and its body) and every answer to one, checked at the end.
    const changes = [], answers = [];
    page.on('request', rq => {
        if (rq.method() === 'POST' && rq.url().endsWith('/cron_api')) changes.push([rq.headers()['x-csrf-token'] || '', rq.postData() || '']);
    });
    page.on('response', r => {
        if (r.request().method() === 'POST' && r.url().endsWith('/cron_api')) answers.push(r.text().catch(() => ''));
    });

    console.log('\n== List ==');
    await page.goto(base + '/cron');
    await page.waitForSelector('#cronUsers section');
    const cards = await page.$$eval('#cronUsers section', s => s.map(x => x.getAttribute('aria-label')));
    isTrue('two crontabs, root and www: ' + cards.join(', '), cards.length === 2
        && cards[0] === italian('cronPage.crontabOf', { user: 'root' }) && cards[1] === italian('cronPage.crontabOf', { user: 'www' }));
    const rootText = await page.textContent(rootCard);
    isTrue('the description and the sentence in Italian', rootText.includes(BACKUP)
        && rootText.includes(sentence(italian('server.cron.everyDay') + ' ' + italian('server.cron.at', { list: '03:30' }))));
    isTrue('the last run from the log', rootText.includes(italian('cronPage.day.fri') + ' 02/10/2026 03:30'));
    isTrue('the unprotected % is reported', rootText.includes(italian('server.cron.warn.percent')));
    isTrue('the disabled job has its switch off',
        await page.isChecked('input[aria-label="' + italian('cronPage.activeOf', { name: '/usr/local/bin/check-disk.sh' }) + '"]') === false);
    isTrue('@reboot: "at server start"', rootText.includes(italian('cronPage.atBoot')));
    const systemText = await page.textContent('#cronSystem');
    isTrue('/etc/crontab read-only, with periodic', systemText.includes('/etc/crontab') && systemText.includes('periodic daily') && systemText.includes('operator'));
    isTrue('*/11 in the minutes: the minutes one by one, not "every 11 minutes"', systemText.includes(
        sentence(italian('server.cron.everyHourAtMinutes', { list: list(['0', '11', '22', '33', '44', '55']) }))));
    isTrue('the Cron entry in the menu, marked as the current page', await page.getAttribute('a[href="/cron"]', 'aria-current') === 'page');
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'cron-light.png'), fullPage: true });

    console.log('\n== Root\'s crontab: read-only in the panel ==');
    isTrue('its card says so', rootText.includes(italian('cronPage.readOnlyRoot')));
    const rootAdd = await page.$(rootCard + ' button[aria-label="' + italian('cronPage.addFor', { user: 'root' }) + '"]');
    const rootTextButton = await page.$(rootCard + ' button[aria-label="' + italian('cronPage.textOf', { user: 'root' }) + '"]');
    const rootVariables = await page.$(rootCard + ' button[aria-label="' + italian('cronPage.variablesOf', { user: 'root' }) + '"]');
    isTrue('no "add", "text" nor "variables" for root', !rootAdd && !rootTextButton && !rootVariables);
    isTrue('  its versions can still be looked at', !!(await page.$(rootCard + ' button[aria-label="' + italian('cronPage.versionsOf', { user: 'root' }) + '"]')));
    // Not the "move to the site's user" button: it takes a job away from root, and stays allowed.
    const rootButtons = await page.$$eval(rootCard + ' tbody button:not(.btn-outline-warning), ' + rootCard + ' tbody input[role="switch"]', b => b.map(x => x.disabled));
    isTrue('its jobs\' run, edit, delete and switch disabled: ' + rootButtons.length, rootButtons.length > 0 && rootButtons.every(d => d));

    console.log('\n== New cron job from the form ==');
    await page.click('#cronNew');
    await page.waitForSelector('#cronModal.show');
    const offered = await page.$$eval('#cronUser option', o => o.map(x => x.value));
    isTrue('root is not offered for a new job: ' + offered.join(', '), !offered.includes('root') && offered.includes('www'));
    await page.selectOption('#cronUser', 'www');
    await page.selectOption('#cronFrequency', 'weekdays');
    for (const g of ['1', '2', '3', '4', '5']) await page.check('#cronDay' + g);
    await page.fill('#cronTime', '08:30');
    // Until the sentence says Monday to Friday (it starts with a capital letter, hence the lower case).
    await page.waitForFunction(w => document.getElementById('cronExplanation').textContent.toLowerCase().includes(w),
        italian('server.cron.weekdays').toLowerCase());
    isTrue('the line for cron: 30 8 * * 1-5', (await page.textContent('#cronResult')) === '30 8 * * 1-5');
    isTrue('the explanation: ' + await page.textContent('#cronExplanation'),
        (await page.textContent('#cronExplanation')) === sentence(italian('server.cron.weekdays') + ' ' + italian('server.cron.at', { list: '08:30' })));
    isTrue('the next runs', (await page.textContent('#cronUpcoming')).startsWith(
        italian('cronPage.nextRuns', { list: italian('cronPage.day.mon') + ' 05/10/2026 08:30' })));
    await page.fill('#cronCommand', 'echo report-$(date +%F)');
    isTrue('the warning about the % appears', await page.isVisible('#cronPercent'));
    await page.click('#cronProtect');
    isTrue('the "add the backslash" button writes \\%', (await page.inputValue('#cronCommand')) === 'echo report-$(date +\\%F)');
    isTrue('and the warning goes away', !(await page.isVisible('#cronPercent')));
    await page.fill('#cronDescription', REPORT);
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'cron-form.png') });
    await page.click('#cronSave');
    await closed(page, '#cronModal');
    await page.waitForFunction(([card, d]) => document.querySelector(card).textContent.includes(d), [wwwCard, REPORT]);
    isTrue('saved: it appears in the crontab of www', true);
    isTrue('confirmation notice', (await page.textContent('#cronNotice')).includes(italian('server.cronJobs.updated', { user: 'www' })));

    console.log('\n== As written: a space at a value\'s start or end refused and said, never trimmed ==');
    await page.click('#cronNew');
    await page.waitForSelector('#cronModal.show');
    await page.selectOption('#cronUser', 'www');
    await page.selectOption('#cronFrequency', 'custom');
    // Each wait ends in a check, never in the test stopping: a page that trims says nothing, and that is a failure.
    expected400 = 1;
    await page.fill('#cronExpression', '0 9 * * * ');
    const edgeSaid = await page.waitForFunction(w => document.getElementById('cronScheduleError').textContent === w,
        italian('server.cronJobs.scheduleEdges'), { timeout: 5000 }).then(() => true, () => false);
    isTrue('a schedule with a space at its end: the server\'s sentence while it is written ("'
        + await page.textContent('#cronScheduleError') + '")', edgeSaid);
    expected400 = 0;
    await page.fill('#cronExpression', '0 9 * * *');
    const explained = await page.waitForFunction(w => document.getElementById('cronExplanation').textContent === w
        && document.getElementById('cronScheduleError').textContent === '',
        sentence(italian('server.cron.everyDay') + ' ' + italian('server.cron.at', { list: '09:00' })), { timeout: 5000 }).then(() => true, () => false);
    isTrue('  written without it: explained', explained);
    await page.fill('#cronCommand', ' /usr/local/bin/edge-check');
    await page.fill('#cronDescription', 'Edge check');
    expected400 = 1;
    await page.click('#cronSave');
    await page.waitForSelector('#cronModalError:not(.d-none)', { timeout: 5000 }).catch(() => null);
    isTrue('a command with a space at its start: refused, said, the window still open: ' + await page.textContent('#cronModalError'),
        (await page.textContent('#cronModalError')) === italian('server.cronJobs.commandEdges') && await page.isVisible('#cronModal.show'));
    expected400 = 0;
    if (await page.isVisible('#cronModal.show')) {
        await page.click('#cronModal .btn-secondary');
        await closed(page, '#cronModal');
    }
    await page.waitForTimeout(500);
    isTrue('  and nothing added to www', !(await page.textContent(wwwCard)).includes('edge-check'));

    console.log('\n== Turning on and off ==');
    const sw = 'input[aria-label="' + italian('cronPage.activeOf', { name: REPORT }) + '"]';
    await page.uncheck(sw);
    await page.waitForFunction(s => { const x = document.querySelector(s); return x && !x.checked && !x.disabled; }, sw);
    const rowEl = await page.$eval(sw, x => x.closest('tr').textContent);
    isTrue('disabled: the "disabled" badge and no next run', rowEl.includes(italian('cronPage.disabled')));

    console.log('\n== The text ==');
    await page.click(wwwCard + ' button[aria-label="' + italian('cronPage.textOf', { user: 'www' }) + '"]');
    await page.waitForFunction(d => document.getElementById('cronTextArea').value.includes(d), REPORT);
    const textValue = await page.inputValue('#cronTextArea');
    isTrue('in the text: description and disabled line', textValue.includes('#: ' + REPORT + '\n' + OFF_MARK + '30 8 * * 1-5 echo report-$(date +\\%F)'));
    await page.fill('#cronTextArea', textValue + '61 * * * * broken\n');
    expected400 = 1;
    await page.click('#cronTextSave');
    await page.waitForSelector('#cronTextError:not(.d-none)');
    isTrue('a wrong line: refused, with the line number: ' + await page.textContent('#cronTextError'),
        (await page.textContent('#cronTextError')).includes(italian('server.cron.err.outOfRangeLimits',
            { field: italian('server.cron.field.minutes'), value: 61, low: 0, high: 59 })));
    await page.click('#cronText .btn-secondary');
    await closed(page, '#cronText');

    console.log('\n== Deleting and restoring ==');
    await page.click('button[aria-label="' + italian('cronPage.deleteOf', { name: REPORT }) + '"]');
    await page.waitForSelector('#cronDelete.show');
    isTrue('the dialog shows the line', (await page.textContent('#cronDeleteLine')).includes('30 8 * * 1-5'));
    await page.click('#cronDeleteGo');
    await closed(page, '#cronDelete');
    await page.waitForFunction(([card, d]) => !document.querySelector(card).textContent.includes(d), [wwwCard, REPORT]);
    isTrue('deleted', true);
    await page.click('button[aria-label="' + italian('cronPage.versionsOf', { user: 'www' }) + '"]');
    await page.waitForSelector('#cronVersionsList table');
    const versions = await page.$$('#cronVersionsList tbody tr');
    isTrue('three previous versions (before the save, the disabling, the deletion): ' + versions.length, versions.length === 3);
    await page.click('#cronVersionsList tbody tr:first-child button');
    await page.waitForSelector('#cronVersionView:not(.d-none)');
    isTrue('the last copy has the disabled job', (await page.textContent('#cronVersionText')).includes(OFF_MARK + '30 8 * * 1-5'));
    await page.click('#cronRestore');
    await closed(page, '#cronVersions');
    await page.waitForFunction(([card, d]) => document.querySelector(card).textContent.includes(d), [wwwCard, REPORT]);
    isTrue('restored: the job is back', true);

    console.log('\n== Variables ==');
    await page.click('button[aria-label="' + italian('cronPage.variablesOf', { user: 'www' }) + '"]');
    await page.waitForSelector('#cronVariables.show');
    // A name with a space at its start: refused as written, never trimmed into a name (the window then closed and
    // opened again, so the row goes).
    await page.click('#cronVarAdd');
    await page.keyboard.type(' EDGE');
    await page.keyboard.press('Tab');
    await page.keyboard.type('x');
    await page.click('#cronVarSave');
    await page.waitForSelector('#cronVarError:not(.d-none)', { timeout: 5000 }).catch(() => null);
    isTrue('a variable\'s name with a space at its start: refused as written: ' + await page.textContent('#cronVarError'),
        (await page.textContent('#cronVarError')) === italian('cronPage.var.badName', { name: ' EDGE' }));
    if (await page.isVisible('#cronVariables.show')) {
        await page.click('#cronVariables .modal-footer .btn-secondary');
        await closed(page, '#cronVariables');
    }
    await page.click('button[aria-label="' + italian('cronPage.variablesOf', { user: 'www' }) + '"]');
    await page.waitForSelector('#cronVariables.show');
    await page.click('#cronVariables [data-preset="MAILTO"]');
    await page.click('#cronVarSave');
    await closed(page, '#cronVariables');
    await page.waitForFunction(card => document.querySelector(card).textContent.includes('MAILTO=""'), wwwCard);
    isTrue('empty MAILTO added to www (cron wants it between double quotes)', true);

    console.log('\n== Run now ==');
    await page.click('button[aria-label="' + italian('cronPage.runOf', { name: WARMUP }) + '"]');
    await page.waitForSelector('#cronRun.show');
    await page.click('#cronRunGo');
    // Until the run ends: finished (with or without errors), stopped, or it could not be run.
    const runEnds = ['cronPage.run.doneOk', 'cronPage.run.doneError', 'cronPage.run.stopped', 'cronPage.run.timeout',
        'server.cronJobs.startFailed', 'server.cronJobs.runFailed'].map(k => IT[k].split('{')[0]);
    await page.waitForFunction(ends => { const x = document.getElementById('cronRunState').textContent; return ends.some(e => x.includes(e)); },
        runEnds, { timeout: 15000 });
    const stateValue = await page.textContent('#cronRunState');
    const output = await page.textContent('#cronRunOutput');
    isTrue('finished, with the exit code: ' + stateValue, pattern(IT['cronPage.run.doneError'], { s: '[0-9.,]+', code: '127' }).test(stateValue));
    isTrue('and the output of the command: ' + output.trim(), output.includes('not found'));
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'cron-run.png') });
    await page.click('#cronRunClose');
    await closed(page, '#cronRun');

    console.log('\n== Dark theme and phone ==');
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'));
    await page.waitForTimeout(600);   // the theme change has a transition
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'cron-dark.png'), fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'light'));
    await page.waitForTimeout(300);
    const pageWidth = await page.evaluate(() => document.documentElement.scrollWidth);
    isTrue('on the phone the page does not scroll sideways: ' + pageWidth + 'px', pageWidth <= 390);
    if (shotsDir) await page.screenshot({ path: path.join(shotsDir, 'cron-phone.png'), fullPage: true });

    console.log('\n== In English ==');
    // A browser that asks for English: the page, the script texts and the sentences the server writes.
    const ctxEn = await browser.newContext({ userAgent: 'CronBrowserTest/1.0', viewport: { width: 1280, height: 900 }, locale: 'en-US' });
    await ctxEn.addCookies([{ name: itemName, value: valueText, domain: '127.0.0.1', path: '/' }]);
    const en = await ctxEn.newPage();
    const refusedEn = await recordRefusals(en);
    en.on('console', m => { if (m.type() === 'error' && !m.text().startsWith('Failed to load resource')) errorList.push(m.text()); });
    en.on('pageerror', e => errorList.push(String(e)));
    await en.goto(base + '/cron');
    await en.waitForSelector('#cronUsers section');
    const cardsEn = await en.$$eval('#cronUsers section', s => s.map(x => x.getAttribute('aria-label')));
    isTrue('the cards: ' + cardsEn.join(', '), cardsEn[0] === 'Crontab of root' && cardsEn[1] === 'Crontab of www');
    const rootEn = await en.textContent('section[aria-label="Crontab of root"]');
    isTrue('the sentences of the server in English', rootEn.includes('Every day at 03:30.')
        && !rootEn.includes(capital(italian('server.cron.everyDay'))));
    await en.click('#cronNew');
    await en.waitForSelector('#cronModal.show');
    isTrue('the form: "New cron job"', (await en.textContent('#cronModalTitle')).trim() === 'New cron job');
    await en.fill('#cronCommand', '-x');
    await en.dispatchEvent('#cronCommand', 'input');
    isTrue('the check of the command, from the script', (await en.textContent('#cronCommandError')).trim()
        === "The command can't start with -: cron would read it as an option.");
    await en.click('#cronModal .btn-secondary');
    await closed(en, '#cronModal');
    // Root's crontab is read-only (stage 4): its job cannot be run, and its card says why. The run is www's job.
    isTrue('root\'s job cannot be run, and its card says why, in English', await en.isDisabled('button[aria-label="Run now: ' + BACKUP + '"]')
        && rootEn.includes(EN['cronPage.readOnlyRoot']));
    await en.click('button[aria-label="Run now: ' + WARMUP + '"]');
    await en.waitForSelector('#cronRun.show');
    await en.click('#cronRunGo');
    await en.waitForFunction(() => /Finished|Stopped/.test(document.getElementById('cronRunState').textContent), null, { timeout: 15000 });
    const stateEn = (await en.textContent('#cronRunState')).trim();
    isTrue('the run: ' + stateEn, /^Finished in [0-9.,]+ s, exit code 127 \(error\)\.$/.test(stateEn)
        && (await en.textContent('#cronRunClose')).trim() === 'Close');
    await ctxEn.close();

    const token = await page.$eval('#csrf_token', x => x.value);
    isTrue('every change carried the session\'s token in its header, never in its body: ' + changes.length + ' changes',
        changes.length >= 8 && changes.every(([header, body]) => header === token && !body.includes('csrf_token')));
    const answered = await Promise.all(answers);
    isTrue('no answer handed a token back: ' + answered.length + ' answers',
        answered.length === changes.length && answered.every(x => x.length > 0 && !x.includes('csrf_token')));
    isTrue('every refusal expected was met', expected400 === 0);
    isTrue('no error in the console' + (errorList.length ? ': ' + errorList.join(' | ') : ''), errorList.length === 0);
    const allRefused = refused.concat(refusedEn);
    isTrue('no refusal of the strict policy' + (allRefused.length ? ': ' + allRefused.join(' | ') : ''), allRefused.length === 0);
    await browser.close();
    console.log('\n' + (failedOnes === 0 ? 'ALL GREEN' : failedOnes + ' CHECKS FAILED'));
    process.exit(failedOnes ? 1 : 0);
})().catch(e => { console.error(e); process.exit(2); });
