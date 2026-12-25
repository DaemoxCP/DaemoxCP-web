panelActions({
    ftpSettings: function () { showServerForm(document.getElementById('ftpServerForm').hidden); },
    ftpKind: function () { kindChanged(); },
    ftpOn: function (event) { event.preventDefault(); turnOn(); },
    ftpOff: function () { turnOff(); },
    ftpNew: function () { openForm(null); },
    ftpCancel: function () { closeForm(); },
    ftpFrom: function () { fromChanged(); },
    ftpAddMine: function () { addMine(); },
    ftpSave: function (event) { event.preventDefault(); saveUser(); },
    ftpEdit: function (event, node) { openForm(userNamed(node.dataset.name)); },
    ftpSwitch: function (event, node) { switchUser(userNamed(node.dataset.name)); },
    ftpPassword: function (event, node) { newPassword(userNamed(node.dataset.name)); },
    ftpRemove: function (event, node) { removeUser(userNamed(node.dataset.name)); },
    ftpAgain: function () { startAgain(); },
    ftpCopy: function () { copySecret(); },
    ftpSecretDone: function () { hideSecret(); }
});

// What the server said last: the server, the sites that may have users, the users.
let state = null;
// The user the form changes; null when it makes a new one.
let editing = null;

function el(id) { return document.getElementById(id); }
function post(body) { return panelAnswer(panelPost('/api/ftp', body)); }
function userNamed(name) { return (state.users || []).find(function (u) { return u.name === name; }); }
// ?domain=: the page opened from a site shows that site's users first, and offers it in the form.
const asked = new URLSearchParams(location.search).get('domain') || '';

async function load() {
    const d = await panelAnswer(fetch('/api/ftp'));
    if (panelRefused(d, el('ftpUsers'))) { el('ftpBadge').textContent = t('common.errorShort'); return; }
    show(d);
}

function show(d) {
    state = d;
    showServer(d.server);
    showUsers();
}

// ---------- the server ----------

function showServer(s) {
    const badge = el('ftpBadge');
    const kind = s.stillRuns ? 'stillRuns' : !s.on ? 'off' : s.answers ? 'on' : 'stopped';
    badge.className = 'badge ms-2 bg-' + { off: 'secondary', on: 'success', stopped: 'danger', stillRuns: 'danger' }[kind];
    badge.textContent = t({ off: 'ftpPage.server.off', on: 'ftpPage.server.on', stopped: 'ftpPage.server.stopped', stillRuns: 'ftpPage.server.stillRuns' }[kind]);
    el('ftpSettingsBtn').hidden = !s.on;
    el('ftpOffBtn').hidden = !s.on && !s.stillRuns;
    el('ftpFacts').hidden = !s.on;
    el('ftpNewBtn').hidden = !s.on || !!state.notRead;
    if (s.on) {
        el('ftpConnect').textContent = t('ftpPage.server.connectValue', { server: serverName(s), port: s.port });
        const until = s.notAfter ? panelDate(s.notAfter) : '-';
        el('ftpCertificate').textContent = s.certificate === 'ACME' ? t('ftpPage.server.certAcme', { until: until, days: s.daysLeft })
            : t('ftpPage.server.certOwn', { until: until, fingerprint: s.fingerprint || '-' });
        el('ftpWho').textContent = s.usersNotRead ? '-' : !s.usersOn ? t('ftpPage.server.whoNobody') : s.everyone ? t('ftpPage.server.whoEveryone') : t('ftpPage.server.whoList');
        el('ftpPorts').textContent = t('ftpPage.server.portsValue', { port: s.port, from: s.dataFrom, to: s.dataTo });
    } else if (!el('ftpOnBtn').disabled) showServerForm(true);
    el('ftpOnText').textContent = t(s.on ? 'ftpPage.server.apply' : 'ftpPage.server.turnOn');
}

function serverName(s) { return s.name || s.passive || (s.addresses || [])[0] || location.hostname; }

function showServerForm(open) {
    const f = el('ftpServerForm'), s = state.server;
    if (open && f.hidden) {
        el(s.on && s.certificate === 'OWN' ? 'ftpKindOwn' : 'ftpKindAcme').checked = true;
        el('ftpName').value = s.name || '';
        el('ftpPassive').value = s.passive || '';
        // Made once: on a server that already has its name the records are there.
        el('ftpPublish').checked = !s.name;
        kindChanged();
    }
    f.hidden = !open;
    el('ftpSettingsBtn').setAttribute('aria-expanded', String(open));
}

function kindChanged() {
    const s = state.server;
    // Behind a router the server does not know its public address: only then it is asked.
    el('ftpPassiveBox').hidden = !s.passive && (s.addresses || []).some(function (a) { return !a.includes(':'); });
    el('ftpNameBox').hidden = !el('ftpKindAcme').checked;
}

function said(id, text) {
    el(id).textContent = text || '';
    el(id).hidden = !text;
}

function log(kind, text, lines) {
    const box = el('ftpLog');
    box.hidden = false;
    const said = panelEl('div', kind ? 'alert alert-' + kind + ' py-2 mb-2' : 'small text-muted mb-1');
    if (kind) said.setAttribute('role', kind === 'success' ? 'status' : 'alert');
    said.textContent = text;
    box.replaceChildren(said);
    if (lines) { const pre = panelEl('pre', 'log-viewer log-160'); pre.textContent = lines; box.append(pre); pre.scrollTop = pre.scrollHeight; }
}

async function turnOn() {
    const acme = el('ftpKindAcme').checked, name = acme ? el('ftpName').value : '';
    said('ftpServerError', '');
    if (acme && (!name || !el('ftpName').checkValidity())) { said('ftpServerError', t('ftpPage.server.nameWrong')); el('ftpName').focus(); return; }
    const passive = el('ftpPassiveBox').hidden ? '' : el('ftpPassive').value;
    if (!await panelConfirm(t(state.server.on ? 'ftpPage.server.applyConfirm' : 'ftpPage.server.turnOnConfirm'))) return;
    const d = await post({ action: 'turn_on', kind: acme ? 'acme' : 'own', name: name, publish: acme && el('ftpPublish').checked, passive: passive });
    if (d.success !== true) { said('ftpServerError', panelError(d, t('common.unknown'))); return; }
    follow(d.jobId, 'ftpPage.server.turningOn');
}

async function turnOff() {
    if (!await panelConfirmDanger(t('ftpPage.server.turnOffConfirm'))) return;
    const d = await post({ action: 'turn_off' });
    if (d.success !== true) { panelSay('danger', panelError(d, t('common.unknown'))); return; }
    follow(d.jobId, 'ftpPage.server.turningOff');
}

async function follow(id, running) {
    const buttons = ['ftpOnBtn', 'ftpOffBtn', 'ftpSettingsBtn'];
    buttons.forEach(function (b) { el(b).disabled = true; });
    const from = Date.now();
    log('', t(running, { s: 0 }), ' ');
    for (;;) {
        await new Promise(function (r) { setTimeout(r, 1500); });
        const d = await panelQuietly(function () { return panelAnswer(fetch('/api/ftp?jobId=' + encodeURIComponent(id))); });
        if (panelNoAnswer(d)) continue;           // nothing answered: asked again, the job goes on
        const j = d.job;
        if (!j) { log('danger', panelError(d, t('common.unknown'))); break; }
        if (j.status === 'completed' || j.status === 'error') {
            const ok = j.status === 'completed';
            log(ok ? 'success' : 'danger', (j.result || {}).message || j.errorMessage || '', j.consoleLog);
            if (ok) showServerForm(false);
            break;
        }
        log('', t(running, { s: Math.round((Date.now() - from) / 1000) }), j.consoleLog || ' ');
    }
    buttons.forEach(function (b) { el(b).disabled = false; });
    load();
}

// ---------- the users ----------

function showUsers() {
    const box = el('ftpUsers');
    if (state.notRead) { box.replaceChildren(notReadBox()); return; }
    const users = state.users.slice().sort(function (a, b) {
        return (b.site === asked) - (a.site === asked) || a.site.localeCompare(b.site) || a.name.localeCompare(b.name);
    });
    if (!users.length) {
        box.replaceChildren(panelEl('p', 'text-muted mb-0', t(state.server.on ? 'ftpPage.users.none' : 'ftpPage.users.offFirst')));
        return;
    }
    box.replaceChildren(...users.map(userRow));
}

// A list that cannot be read is never shown as an empty one: what it means, and the way out.
function notReadBox() {
    const box = panelEl('div', 'alert alert-danger mb-0', ''), again = panelEl('button', 'btn btn-outline-danger mt-2');
    again.type = 'button';
    again.dataset.action = 'ftpAgain';
    panelIconText(again, 'fa-rotate-left', t('ftpPage.users.again'));
    box.append(panelEl('p', 'mb-0', t('ftpPage.users.notRead')), again);
    return box;
}

async function startAgain() {
    if (!await panelConfirmDanger(t('ftpPage.users.againConfirm'))) return;
    const d = await post({ action: 'start_again' });
    if (d.success !== true) { panelSay('danger', panelError(d, t('common.unknown'))); return; }
    done(d, d.message);
}

function userRow(u) {
    const card = panelEl('div', 'ftp-user card mb-2' + (u.on ? '' : ' ftp-user-off')), row = panelEl('div', 'card-body py-2 px-3 ftp-user-row');
    const facts = panelEl('div', 'ftp-user-facts'), name = panelEl('strong', 'me-2', u.name);
    facts.append(name, panelEl('span', 'badge bg-' + (u.on ? 'success' : 'secondary'), t(u.on ? 'ftpPage.users.on' : 'ftpPage.users.off')));
    facts.append(panelEl('div', 'small', u.site + ' / public_html/' + u.folder));
    if (u.folderMissing) facts.append(panelEl('div', 'small text-danger', t('ftpPage.users.folderMissing')));
    facts.append(panelEl('div', 'small text-muted', u.addresses.length
        ? t('ftpPage.users.onlyFrom', { list: u.addresses.map(function (a) { return a.address + (a.label ? ' (' + a.label + ')' : ''); }).join(', ') })
        : t('ftpPage.users.fromAnywhere')));
    facts.append(panelEl('div', 'small text-muted', t('ftpPage.users.passwordAt', { date: panelDate(u.passwordAt) })));
    const actions = panelEl('div', 'ftp-user-actions');
    actions.append(button(u, 'ftpEdit', 'primary', 'fa-pen', 'ftpPage.users.edit', 'ftpPage.users.editOne'),
        button(u, 'ftpPassword', 'primary', 'fa-key', 'ftpPage.users.password', 'ftpPage.users.passwordOne'),
        u.on ? button(u, 'ftpSwitch', 'secondary', 'fa-pause', 'ftpPage.users.stop', 'ftpPage.users.stopOne')
            : button(u, 'ftpSwitch', 'success', 'fa-play', 'ftpPage.users.start', 'ftpPage.users.startOne'),
        button(u, 'ftpRemove', 'danger', 'fa-trash-can', 'ftpPage.users.remove', 'ftpPage.users.removeOne'));
    row.append(facts, actions);
    card.append(row);
    return card;
}

function button(u, action, kind, icon, text, label) {
    const b = panelEl('button', 'btn btn-outline-' + kind);
    b.type = 'button';
    b.dataset.action = action;
    b.dataset.name = u.name;
    b.setAttribute('aria-label', t(label, { name: u.name }));
    panelIconText(b, icon, t(text));
    return b;
}

// One form for both: a new user, or what may be changed of one (its site and its name stay).
function openForm(u) {
    editing = u;
    const site = el('ftpSite');
    site.replaceChildren(...(u ? [u.site] : state.sites).map(function (s) { const o = panelEl('option', '', s); o.value = s; return o; }));
    if (!u && state.sites.includes(asked)) site.value = asked;
    site.disabled = el('ftpUser').disabled = !!u;
    el('ftpUser').value = u ? u.name : '';
    el('ftpFolder').value = u ? u.folder : '';
    el('ftpAddresses').value = u ? u.addresses.map(function (a) { return a.address + (a.label ? ' ' + a.label : ''); }).join('\n') : '';
    el(u && !u.addresses.length ? 'ftpFromAll' : 'ftpFromList').checked = true;
    const six = (state.server.addresses || []).some(function (a) { return a.includes(':'); });
    el('ftpFamilies').textContent = t(six ? 'ftpPage.users.bothFamilies' : 'ftpPage.users.onlyIpv4');
    el('ftpMineBtn').hidden = !state.you;
    el('ftpMineText').textContent = t('ftpPage.users.addMine', { address: state.you });
    panelIconText(el('ftpUserFormTitle'), u ? 'fa-pen' : 'fa-user-plus', u ? t('ftpPage.users.editOne', { name: u.name }) : t('ftpPage.users.new'));
    panelIconText(el('ftpSaveBtn'), 'fa-check', t(u ? 'ftpPage.users.save' : 'ftpPage.users.create'));
    said('ftpUserError', '');
    fromChanged();
    el('ftpUserForm').hidden = false;
    el('ftpNewBtn').setAttribute('aria-expanded', 'true');
    el('ftpUserForm').scrollIntoView({ block: 'nearest', behavior: panelScrollBehavior() });
    (u ? el('ftpFolder') : site).focus();
}

function closeForm() {
    el('ftpUserForm').hidden = true;
    el('ftpNewBtn').setAttribute('aria-expanded', 'false');
    editing = null;
}

function fromChanged() { el('ftpAddressesBox').hidden = !el('ftpFromList').checked; }

function addMine() {
    const box = el('ftpAddresses'), lines = box.value.split('\n').map(function (l) { return l.trim(); }).filter(Boolean);
    if (!lines.some(function (l) { return l.split(/\s+/)[0] === state.you; })) lines.push(state.you);
    box.value = lines.join('\n');
    box.focus();
}

// One address a line, then its label if there is one: "198.51.100.7 office".
function addressesWritten() {
    return el('ftpAddresses').value.split('\n').map(function (l) { return l.trim(); }).filter(Boolean).map(function (l) {
        const at = l.search(/\s/);
        return at < 0 ? { address: l, label: '' } : { address: l.slice(0, at), label: l.slice(at).trim() };
    });
}

async function saveUser() {
    const only = el('ftpFromList').checked, list = only ? addressesWritten() : [], name = el('ftpUser'), folder = el('ftpFolder');
    said('ftpUserError', '');
    if (!editing && !el('ftpSite').value) { said('ftpUserError', t('ftpPage.users.siteWrong')); return; }
    if (!editing && (!name.value || !panelFits(name))) { said('ftpUserError', t('server.ftp.err.name')); name.focus(); return; }
    if (folder.value && !panelFits(folder)) { said('ftpUserError', t('server.ftp.err.folder')); folder.focus(); return; }
    if (only && !list.length) { said('ftpUserError', t('ftpPage.users.listEmpty')); el('ftpAddresses').focus(); return; }
    const made = !editing;
    el('ftpSaveBtn').disabled = true;
    const d = await post({ action: made ? 'add_user' : 'change_user', domain: el('ftpSite').value, name: name.value, folder: folder.value, addresses: list });
    el('ftpSaveBtn').disabled = false;
    if (d.success !== true) { said('ftpUserError', panelError(d, t('common.unknown'))); return; }
    closeForm();
    done(d, made ? null : t('ftpPage.users.saved', { name: name.value }));
}

// The answer to a change: the page as it is now, what could not be put in force, and a password if there is one.
function done(d, text) {
    show(d);
    if (d.warning) panelSay('warning', d.warning);
    else if (text) panelSay('success', text);
    if (d.password) showSecret(d);
}

async function switchUser(u) {
    if (u.on && !await panelConfirm(t('ftpPage.users.stopConfirm', { name: u.name }))) return;
    const d = await post({ action: 'change_user', domain: u.site, name: u.name, on: !u.on });
    if (d.success !== true) { panelSay('danger', panelError(d, t('common.unknown'))); return; }
    done(d, t(u.on ? 'ftpPage.users.stopped' : 'ftpPage.users.started', { name: u.name }));
}

async function newPassword(u) {
    if (!await panelConfirm(t('ftpPage.users.passwordConfirm', { name: u.name }))) return;
    const d = await post({ action: 'new_password', domain: u.site, name: u.name });
    if (d.success !== true) { panelSay('danger', panelError(d, t('common.unknown'))); return; }
    done(d, null);
}

async function removeUser(u) {
    if (!await panelConfirmDanger(t('ftpPage.users.removeConfirm', { name: u.name }))) return;
    const d = await post({ action: 'remove_user', domain: u.site, name: u.name });
    if (d.success !== true) { panelSay('danger', panelError(d, t('common.unknown'))); return; }
    if (el('secretName').textContent === u.name) hideSecret();
    done(d, t('ftpPage.users.removed', { name: u.name }));
}

// ---------- a password said once ----------

function showSecret(d) {
    el('secretServer').textContent = serverName(d.server) + ' : ' + d.server.port;
    el('secretName').textContent = d.name;
    el('secretPassword').textContent = d.password;
    el('ftpSecret').hidden = false;
    el('ftpSecret').scrollIntoView({ block: 'nearest', behavior: panelScrollBehavior() });
    el('ftpSecret').focus();
}

function hideSecret() {
    el('ftpSecret').hidden = true;
    ['secretServer', 'secretName', 'secretPassword'].forEach(function (id) { el(id).textContent = ''; });
}

async function copySecret() {
    const text = t('ftpPage.secret.server') + ': ' + serverName(state.server) + '\n' + t('ftpPage.secret.port') + ': ' + state.server.port + '\n'
        + t('ftpPage.secret.kind') + ': ' + t('ftpPage.secret.kindValue') + '\n' + t('ftpPage.secret.name') + ': ' + el('secretName').textContent + '\n'
        + t('ftpPage.secret.password') + ': ' + el('secretPassword').textContent + '\n';
    try {
        await navigator.clipboard.writeText(text);
        panelSay('success', t('ftpPage.secret.copied'));
    } catch (e) {
        panelSay('warning', t('ftpPage.secret.notCopied'));
    }
}

load();
