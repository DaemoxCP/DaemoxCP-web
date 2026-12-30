// The Fail2ban page (28/12/2026): who is banned, by whom and until when; a ban by hand for as long as one chooses; after
// how many tries fail2ban bans by itself; what a ban closes, SSH and the sites behind Cloudflare included or not; the
// addresses never banned; fail2ban's own state.
panelActions({
    guardLoad: function () { load(); },
    banAdd: function (event) { event.preventDefault(); banAdd(); },
    banUnit: function () { banUnitChanged(); },
    banAgain: function (event, node) { banAgain(node.dataset.address); },
    banEnd: function (event, node) { banEnd(node.dataset.address); },
    guardNumbers: function (event) { event.preventDefault(); saveNumbers(); },
    guardSsh: function () { changeSsh(); },
    guardSites: function () { changeSites(); },
    neverAdd: function (event) { event.preventDefault(); neverAdd(); },
    neverMine: function () { document.getElementById('neverAddress').value = state.you; },
    neverRemove: function (event, node) { neverRemove(node.dataset.address); },
    f2bGo: function () { f2bGo(); },
    f2bPrev: function () { f2bPrev(); },
    f2bStatus: function () { f2bStatus(); }
});

// What the server said last.
let state = { bans: [], guard: {} };

function el(id) { return document.getElementById(id); }

async function load() {
    const d = await sysApi('bans_status');
    if (panelRefused(d, el('bansBody'))) { el('bansCount').textContent = '-'; return; }
    show(d);
}

function show(d) {
    state = d;
    showWarnings();
    showBans();
    showGuard();
    showCloses();
    showNever();
    showCommands();
}

function said(id, text) {
    el(id).textContent = text || '';
    el(id).hidden = !text;
}

// ---------- a time in words ----------

// The two largest units of a time: "1 hour 30 minutes", "2 days".
function spanText(seconds) {
    let left = Math.max(0, Math.round(seconds));
    const out = [];
    [[86400, 'days'], [3600, 'hours'], [60, 'minutes'], [1, 'seconds']].forEach(function (u) {
        const n = Math.floor(left / u[0]);
        if (n && out.length < 2) { out.push(tn('securityPage.span.' + u[1], n)); left -= n * u[0]; }
        else if (out.length) out.push('');
    });
    return out.filter(Boolean).join(' ') || tn('securityPage.span.seconds', 0);
}

// A time in the largest unit of the list it divides into exactly, in a number and its unit.
function setSpan(numberId, unitId, seconds) {
    const units = [...el(unitId).options].map(function (o) { return Number(o.value); }).filter(Boolean).sort(function (a, b) { return b - a; });
    const unit = units.find(function (u) { return seconds >= u && seconds % u === 0; }) || units[units.length - 1];
    el(numberId).value = seconds / unit;
    el(unitId).value = String(unit);
}

// The seconds of a number and its unit; null when the number is not a whole one from 1 up.
function spanOf(numberId, unitId) {
    const n = el(numberId).value;
    return /^[0-9]{1,8}$/.test(n) && Number(n) > 0 ? Number(n) * Number(el(unitId).value) : null;
}

// ---------- what stands in the way ----------

function showWarnings() {
    const box = el('guardWarnings'), say = [];
    if (state.ipfw) say.push(t('securityPage.warn.ipfw'));
    else if (!state.pf) say.push(t('securityPage.warn.pfOff'));
    else if (!state.anchor) say.push(t('securityPage.warn.noAnchor'));
    else if (state.letInBefore.length) say.push(t('securityPage.warn.letInBefore', { rules: state.letInBefore.join(' / '), file: state.rulesFile }));
    if (!state.installed) say.push(t('securityPage.warn.notInstalled'));
    else if (!state.running) say.push(state.refused ? t('securityPage.warn.refused', { said: state.refused }) : t('securityPage.warn.stopped'));
    if (state.strange.length) say.push(t('securityPage.warn.strange', { file: state.byHandFile, lines: state.strange.join(' / ') }));
    box.replaceChildren(...say.map(function (text) {
        const p = panelEl('div', 'alert alert-warning py-2');
        panelIconText(p, 'fa-triangle-exclamation', text);
        return p;
    }));
}

// ---------- the bans ----------

function untilText(ban) {
    if (!ban.until) return t('securityPage.forEver');
    const left = (new Date(ban.until) - new Date(state.now)) / 1000;
    return t('securityPage.untilValue', { date: panelDateTime(ban.until), left: left > 0 ? spanText(Math.max(60, left)) : spanText(0) });
}

function cell(label, ...content) {
    const td = panelEl('td');
    td.dataset.label = label;
    td.append(...content);
    return td;
}

function button(cls, icon, text, action, address) {
    const b = panelEl('button', 'btn btn-sm ' + cls);
    b.type = 'button';
    b.dataset.action = action;
    b.dataset.address = address;
    panelIconText(b, icon, text);
    b.append(panelEl('span', 'visually-hidden', ' ' + address));
    return b;
}

function showBans() {
    const bans = state.bans;
    el('bansCount').textContent = String(bans.length);
    said('bansNotRead', state.notRead.length ? t('securityPage.bans.notRead', { jails: state.notRead.join(', ') }) : '');
    if (!bans.length) {
        const td = panelEl('td', 'text-muted', t(state.notRead.length ? 'securityPage.bans.unknown' : 'securityPage.bans.nobody'));
        td.colSpan = 4;
        const tr = panelEl('tr');
        tr.append(td);
        el('bansBody').replaceChildren(tr);
        return;
    }
    el('bansBody').replaceChildren(...bans.map(function (ban) {
        const tr = panelEl('tr'), address = panelEl('th', '', ''), by = panelEl('span', '', ban.jail ? t('securityPage.byJail', { jail: ban.jail }) : t('securityPage.byHand'));
        address.scope = 'row';
        address.dataset.label = t('securityPage.address');
        address.append(panelEl('code', '', ban.address));
        const why = [];
        if (ban.note) why.push(panelEl('div', 'small text-muted text-long', ban.note));
        if (ban.since) why.push(panelEl('div', 'small text-muted', t('securityPage.since', { date: panelDateTime(ban.since) })));
        const buttons = panelEl('div', 'd-flex flex-wrap gap-2');
        buttons.append(button('btn-outline-secondary', 'fa-stopwatch', t('securityPage.change'), 'banAgain', ban.address),
            button('btn-outline-success', 'fa-unlock', t('securityPage.unban'), 'banEnd', ban.address));
        tr.append(address, cell(t('securityPage.by'), by, ...why), cell(t('securityPage.until'), untilText(ban)), cell(t('common.actions'), buttons));
        return tr;
    }));
}

function banUnitChanged() {
    const forEver = el('banUnit').value === '0';
    el('banNumber').disabled = forEver;
}

async function banAdd() {
    const address = el('banAddress'), note = el('banNote'), unit = el('banUnit').value;
    said('banError', '');
    if (!panelFits(address)) { said('banError', t('server.guard.address.address')); address.focus(); return; }
    if (note.value && !panelFits(note)) { said('banError', t('server.guard.note')); note.focus(); return; }
    const seconds = unit === '0' ? 0 : spanOf('banNumber', 'banUnit');
    if (seconds === null) { said('banError', t('server.guard.lasts')); el('banNumber').focus(); return; }
    if (!await panelConfirmDanger(t(seconds ? 'securityPage.confirmBan' : 'securityPage.confirmBanForEver', { address: address.value, time: spanText(seconds) }))) return;
    await busy('banGo', async function () {
        const d = await sysApi('ban_add', { address: address.value, seconds: seconds, note: note.value });
        if (!d.success) { said('banError', panelError(d, t('common.unknown'))); return; }
        panelSay('success', t('securityPage.banned', { address: d.address }));
        el('banForm').reset();
        banUnitChanged();
        await load();
    });
}

// Another time for an address of the list: the form with it, ready.
function banAgain(address) {
    const ban = state.bans.find(function (b) { return b.address === address; });
    el('banAddress').value = address;
    el('banNote').value = ban && ban.note || '';
    el('banForm').scrollIntoView({ block: 'center', behavior: panelScrollBehavior() });
    (el('banUnit').value === '0' ? el('banUnit') : el('banNumber')).focus({ preventScroll: true });
}

async function banEnd(address) {
    if (!await panelConfirm(t('securityPage.confirmUnban', { address: address }))) return;
    const d = await sysApi('ban_remove', { address: address });
    if (panelRefused(d)) { await load(); return; }
    if (d.still) panelSay('warning', d.still);
    else panelSay('success', t('securityPage.unbanned', { address: address }));
    await load();
}

async function busy(id, work) {
    el(id).disabled = true;
    try { await work(); } finally { el(id).disabled = false; }
}

// ---------- when fail2ban bans by itself ----------

function showGuard() {
    const g = state.guard;
    el('guardNone').hidden = g.read;
    el('guardSettings').hidden = !g.read;
    if (!g.read) return;
    el('guardTries').value = g.tries === null ? '' : g.tries;
    [['guardWindow', g.window], ['guardLasts', g.lasts]].forEach(function (x) {
        if (x[1] === null || x[1] < 1) el(x[0]).value = '';
        else setSpan(x[0], x[0] + 'Unit', x[1]);
    });
}

// ---------- what a ban closes ----------

function showCloses() {
    const g = state.guard, s = state.sites;
    const sites = !s.nginx ? 'noNginx' : !s.read ? 'notRead' : s.on ? 'closed' : 'open';
    el('guardSites').textContent = t('securityPage.sites.' + sites, { line: s.line });
    el('guardSitesGo').hidden = !s.nginx || !s.read;
    panelIconText(el('guardSitesGo'), s.on ? 'fa-door-open' : 'fa-door-closed', t(s.on ? 'securityPage.sites.leave' : 'securityPage.sites.close'));
    el('guardSitesGo').dataset.closed = String(!s.on);
    if (!g.read) {
        el('guardSsh').textContent = t('securityPage.ssh.noJail', { file: g.file });
        el('guardSshGo').hidden = true;
        return;
    }
    const ports = (g.leftOpen.length ? g.leftOpen : g.sshPorts).join(', ') || '22';
    // sshd on another port than the one the bans leave open: said, with the button that puts it right.
    const moved = g.ssh === 'open' && g.sshPorts.length > 0 && g.sshPorts.join() !== g.leftOpen.join();
    el('guardSsh').textContent = moved ? t('securityPage.ssh.moved', { open: ports, now: g.sshPorts.join(', ') })
        : g.ssh === 'other' ? t('securityPage.ssh.handmade', { file: g.file, line: g.action || '-' })
        : t(g.ssh === 'closed' ? 'securityPage.ssh.closed' : 'securityPage.ssh.open', { ports: ports });
    el('guardSshGo').hidden = g.ssh === 'other';
    panelIconText(el('guardSshGo'), g.ssh === 'closed' || moved ? 'fa-door-open' : 'fa-door-closed',
        t(moved ? 'securityPage.ssh.follow' : g.ssh === 'closed' ? 'securityPage.ssh.leave' : 'securityPage.ssh.close'));
    el('guardSshGo').dataset.closed = String(g.ssh === 'open' && !moved);
}

async function saveNumbers() {
    said('guardError', '');
    const tries = el('guardTries').value, window_ = spanOf('guardWindow', 'guardWindowUnit'), lasts = spanOf('guardLasts', 'guardLastsUnit');
    if (!/^[0-9]{1,3}$/.test(tries)) { said('guardError', t('server.guard.tries', { most: 100 })); el('guardTries').focus(); return; }
    if (window_ === null) { said('guardError', t('server.guard.window')); el('guardWindow').focus(); return; }
    if (lasts === null) { said('guardError', t('server.guard.lasts')); el('guardLasts').focus(); return; }
    if (!await panelConfirm(t('securityPage.auto.confirm', { tries: tries, window: spanText(window_), lasts: spanText(lasts) }))) return;
    await busy('guardGo', async function () {
        const d = await sysApi('guard_numbers', { tries: Number(tries), window: window_, lasts: lasts });
        if (!d.success) { said('guardError', panelError(d, t('common.unknown'))); return; }
        panelSay('success', t('securityPage.auto.saved'));
        await load();
    });
}

async function changeSsh() {
    const closed = el('guardSshGo').dataset.closed === 'true';
    if (!await panelConfirm(t(closed ? 'securityPage.ssh.confirmClose' : 'securityPage.ssh.confirmLeave'))) return;
    await busy('guardSshGo', async function () {
        const d = await sysApi('guard_ssh', { closed: closed });
        if (panelRefused(d)) return;
        panelSay('success', t('securityPage.ssh.saved'));
        await load();
    });
}

async function changeSites() {
    const closed = el('guardSitesGo').dataset.closed === 'true';
    if (!await panelConfirm(t(closed ? 'securityPage.sites.confirmClose' : 'securityPage.sites.confirmLeave'))) return;
    await busy('guardSitesGo', async function () {
        const d = await sysApi('guard_sites', { closed: closed });
        if (panelRefused(d)) return;
        panelSay('success', t('securityPage.ssh.saved'));
        await load();
    });
}

// ---------- the addresses never banned ----------

function showNever() {
    const read = state.guard.read;
    el('neverNone').hidden = read;
    el('neverBox').hidden = !read;
    if (!read) return;
    el('neverList').replaceChildren(...state.never.map(function (n) {
        const li = panelEl('li', 'd-flex flex-wrap align-items-center gap-2 py-1');
        li.append(panelEl('code', '', n.address));
        if (n.always) li.append(panelEl('span', 'small text-muted', t('securityPage.never.machine')));
        else li.append(button('btn-outline-danger', 'fa-trash', t('securityPage.never.remove'), 'neverRemove', n.address));
        return li;
    }));
}

async function neverAdd() {
    const address = el('neverAddress');
    said('neverError', '');
    if (!panelFits(address)) { said('neverError', t('server.guard.address.address')); address.focus(); return; }
    if (!await panelConfirm(t('securityPage.never.confirmAdd', { address: address.value }))) return;
    await busy('neverGo', async function () {
        const d = await sysApi('never_add', { address: address.value });
        if (!d.success) { said('neverError', panelError(d, t('common.unknown'))); return; }
        panelSay('success', t('securityPage.never.added', { address: d.address }));
        address.value = '';
        await load();
    });
}

async function neverRemove(address) {
    if (!await panelConfirm(t('securityPage.never.confirmRemove', { address: address }))) return;
    const d = await sysApi('never_remove', { address: address });
    if (!panelRefused(d)) panelSay('success', t('securityPage.never.removed', { address: address }));
    await load();
}

// ---------- the same from the server's terminal ----------

function showCommands() {
    const jail = state.guard.jail, example = '198.51.100.7';
    el('guardCommands').replaceChildren(...[
        ['who', 'fail2ban-client get ' + jail + ' banip --with-time'],
        ['unban', 'fail2ban-client unban ' + example],
        ['hand', 'cat ' + state.byHandFile],
        ['pf', 'pfctl -a ' + state.handAnchor + ' -t ' + state.handTable + ' -T show'],
        ['sites', 'cat ' + state.sites.file],
        ['numbers', 'vi ' + state.guard.file + ' && fail2ban-client reload ' + jail],
        ['without', 'service fail2ban stop && sysrc fail2ban_enable=NO']
    ].flatMap(function (c) {
        const dd = panelEl('dd');
        dd.append(panelEl('code', '', c[1]));
        return [panelEl('dt', '', t('securityPage.about.' + c[0])), dd];
    }));
}

// ---------- the access guard (fail2ban) ----------
// The conditions, each with its own sign: "installed" is not "protected", and the
// row that counts is the last one. The sign always carries the word next to the color (r9).
function f2bRow(itemName, ok, detailText) {
    return '<tr><th scope="row" class="w-17rem">' + escHtml(itemName) + '</th><td>'
         + '<span class="badge bg-' + (ok ? 'success' : 'danger') + ' me-2">'
         + escHtml(ok ? t('sysPage.present') : t('sysPage.absent')) + '</span>'
         + (detailText ? '<code>' + escHtml(detailText) + '</code>' : '') + '</td></tr>';
}

// What is missing, with the names of the rows of the table: the server says it with the codes of its conditions.
const F2B_ROWS = {
    package: 'sysPage.f2bPackage', enabled: 'sysPage.f2bEnabled', running: 'sysPage.f2bRunning', filter: 'sysPage.f2bFilter', jail: 'sysPage.f2bJail',
    log: 'sysPage.f2bLog', pfRunning: 'sysPage.f2bPf', pfAnchor: 'sysPage.f2bAnchor', pfOrder: 'sysPage.f2bOrder'
};
function f2bMissing(r) {
    return t('sysPage.f2bMissing', { list: (r.missing || []).map(function (x) { return t(F2B_ROWS[x]); }).join('; ') });
}

// Nothing the button can add: all is there, or the firewall is somebody's own, and what it lacks is theirs to add.
function f2bNothing(r) {
    if (r.protected) return t('sysPage.f2bNothingToDo');
    if (r.firewallTheirs === 'ipfw') return t('sysPage.f2bTheirIpfw');
    if (r.firewallTheirs) return t('sysPage.f2bTheirFile', { file: r.firewallTheirs });
    return t('sysPage.f2bNotHere');
}

function f2bTable(r) {
    return '<div class="table-responsive"><table class="table table-sm align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('serverPage.f2b.title')) + '</caption><tbody>'
      + f2bRow(t('sysPage.f2bPackage'), r.installed, r.package)
      + f2bRow(t('sysPage.f2bEnabled'), r.enabled, r.enabledValue)
      + f2bRow(t('sysPage.f2bRunning'), r.running, '')
      + f2bRow(t('sysPage.f2bFilter'), r.filter, r.filterPath)
      + f2bRow(t('sysPage.f2bJail'), r.jail, r.jailPath + ' [' + r.jailName + ']')
      + f2bRow(t('sysPage.f2bLog'), r.log, r.logPath)
      + f2bRow(t('sysPage.f2bPf'), r.pfRunning, r.pfRunning && r.pfNoFile ? t('sysPage.f2bNoFile', { file: r.pfConf }) : r.pfConf)
      + f2bRow(t('sysPage.f2bAnchor'), r.pfAnchorLoaded, 'anchor "f2b/*"')
      + (r.pfAnchorLoaded ? f2bRow(t('sysPage.f2bOrder'), !r.pfLetInBefore.length, r.pfLetInBefore.join(' / ')) : '')
      + '</tbody></table></div>'
      + '<div class="alert alert-' + (r.protected ? 'success' : r.signInGuarded ? 'warning' : 'danger') + ' py-2 mb-0">'
      + '<i class="fas fa-' + (r.protected ? 'shield-halved' : 'triangle-exclamation')
      + ' me-1" aria-hidden="true"></i><strong>'
      + escHtml(r.protected ? t('sysPage.f2bProtected') : r.signInGuarded ? t('sysPage.f2bOnlyPanel') : t('sysPage.f2bNotProtected')) + '</strong>'
      + (r.protected ? '' : ' ' + escHtml(f2bMissing(r)))
      + '</div>'
      + '<p class="small text-muted mb-0 mt-2">' + escHtml(t('sysPage.f2bBanned')) + ': '
      + (!Array.isArray(r.banned) ? escHtml(t('sysPage.f2bBannedNotRead'))
         : r.banned.length ? r.banned.map(ip => '<code>' + escHtml(ip) + '</code>').join(' ')
                           : escHtml(t('sysPage.f2bNobody'))) + '</p>';
}

async function f2bStatus() {
    const el = document.getElementById('f2b-result'), pre = document.getElementById('f2b-log');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bReading'));
    const r = await sysApi('f2b_status');
    if (panelRefused(r, el)) return;
    pre.style.display = r.jailStatus ? 'block' : 'none';
    pre.textContent = r.jailStatus || '';
    el.innerHTML = f2bTable(r);
}

async function f2bPrev() {
    const el = document.getElementById('f2b-result'), pre = document.getElementById('f2b-log');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bPreparing'));
    const r = await sysApi('f2b_preview');
    if (panelRefused(r, el)) return;
    pre.style.display = 'block';
    pre.textContent = r.filterText + '\n' + r.jailText;
    const steps = r.steps || [];
    el.innerHTML =
        (r.before ? f2bTable(r.before) : '')
      + '<h3 class="h6 mt-3"><i class="fas fa-list-check me-2" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bWouldDo')) + '</h3>'
      + (steps.length
         ? '<ul class="small mb-2">' + steps.map(x => '<li><code>' + escHtml(x) + '</code></li>').join('') + '</ul>'
         : '<div class="alert alert-secondary py-2">' + escHtml(f2bNothing(r.before || {})) + '</div>')
      + (steps.length
         ? '<button class="btn btn-warning" data-action="f2bGo"><i class="fas fa-shield-halved me-1" aria-hidden="true"></i>'
           + escHtml(t('sysPage.f2bInstallBtn')) + '</button>'
         : '');
}

async function f2bGo() {
    if (!await panelConfirm(t('sysPage.confirmF2bInstall'))) return;
    const el = document.getElementById('f2b-result'), pre = document.getElementById('f2b-log');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bInstalling'));
    const r = await sysApi('f2b_install', { confirm: 'INSTALL FAIL2BAN' });
    // Refused before any step (another job, the session): said, not drawn as an installation half done.
    if (!(r.steps || []).length && panelRefused(r, el)) return;
    pre.style.display = 'block';
    pre.textContent = (r.steps || []).map(x => (x.ok ? '[ok]   ' : '[NO]   ') + x.step + ': ' + x.detail).join('\n');
    el.innerHTML = '<div class="alert alert-' + (r.success ? 'success' : 'warning') + ' py-2 mb-2">'
        + (r.success ? '<i class="fas fa-shield-halved me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bDone'))
                     : '<strong>' + escHtml(t('sysPage.f2bHalfDone')) + '</strong> ' + escHtml(r.after && (r.after.missing || []).length ? f2bMissing(r.after) : r.error))
        + '</div>'
        + (r.after ? f2bTable(r.after) : '');
}

load();
f2bStatus();
