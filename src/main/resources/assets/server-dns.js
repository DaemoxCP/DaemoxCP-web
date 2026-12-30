// The server's DNS (Server page): whom it asks for the addresses of names, and the change, which the server does by
// itself and checks; the page asks it how far it is until it ends. The same in DaemoxCP Mail.

const SERVER_DNS_ICONS = { ok: 'fa-check text-success', note: 'fa-triangle-exclamation text-warning', bad: 'fa-xmark text-danger' };

function serverDnsOption(o, used) {
    const line = panelEl('div', 'form-check mb-2'), input = document.createElement('input'), label = panelEl('label', 'form-check-label');
    input.type = 'radio';
    input.name = 'dns-kind';
    input.className = 'form-check-input';
    input.id = 'dns-kind-' + o.kind;
    input.value = o.kind;
    input.checked = used;
    input.addEventListener('change', serverDnsTyped);
    label.htmlFor = input.id;
    label.append(panelEl('span', 'fw-semibold', o.name));
    if (o.servers.length) label.append(' (' + o.servers.join(', ') + ')');
    if (used) label.append(' ', panelEl('span', 'badge text-bg-success', t('dns.current')));
    else if (o.kind === 'own') label.append(' ', panelEl('span', 'badge text-bg-secondary', t('dns.recommended')));
    label.append(panelEl('span', 'd-block small text-muted', o.text));
    line.append(input, label);
    return line;
}

/** The field for the addresses only with the choice that wants them. */
function serverDnsTyped() {
    const chosen = document.querySelector('input[name="dns-kind"]:checked');
    document.getElementById('dns-own').hidden = !chosen || chosen.value !== 'custom';
}

function serverDnsDraw(r) {
    const now = document.getElementById('dns-now'), options = document.getElementById('dns-options'), servers = document.getElementById('dns-servers');
    now.textContent = t('serverDns.now', { dns: r.now.line }) + ' ' + t(r.signed ? 'serverDns.signed' : 'serverDns.signedNot');
    const custom = { kind: 'custom', name: t('serverDns.custom'), servers: [], text: r.customText, used: r.customUsed };
    options.replaceChildren(...r.options.concat(custom).map(o => serverDnsOption(o, o.used)));
    if (r.customUsed && !servers.value) servers.value = r.now.servers.join('\n');
    serverDnsTyped();
    document.getElementById('dns-form').hidden = !!r.not;
    document.getElementById('dns-change').hidden = !!r.not;
    const not = document.getElementById('dns-not');
    not.hidden = !r.not;
    not.textContent = r.not || '';
}

function serverDnsWorking(text) {
    const box = document.getElementById('dns-result'), p = panelEl('p', 'mb-0 mt-3');
    const turning = panelEl('span', 'spinner-border spinner-border-sm me-2');
    turning.setAttribute('aria-hidden', 'true');
    p.append(turning, text);
    box.replaceChildren(p);
}

function serverDnsEnded(last) {
    const box = panelEl('div', 'alert mb-0 mt-3 ' + (last.done ? 'alert-success' : 'alert-danger')), text = panelEl('p', 'mb-1');
    panelIconText(text, last.done ? 'fa-circle-check' : 'fa-circle-xmark', last.text);
    box.append(text);
    if (last.checks.length) {
        const list = panelEl('ul', 'list-unstyled mb-0');
        list.append(...last.checks.map(c => {
            const line = panelEl('li', ''), icon = panelEl('i', 'fas fa-fw me-1 ' + SERVER_DNS_ICONS[c.state]);
            icon.setAttribute('aria-hidden', 'true');
            line.append(icon, c.text);
            return line;
        }));
        box.append(list);
    }
    document.getElementById('dns-result').replaceChildren(box);
}

/** Not two at a time. */
function serverDnsButtons(working) { ['dns-change', 'dns-check'].forEach(id => { document.getElementById(id).disabled = working; }); }

/** Asked every second until the change ends. A server whose DNS is changing may leave a request without an answer: two minutes. */
async function serverDnsFollow() {
    serverDnsButtons(true);
    for (let silent = 0; silent < 60;) {
        await new Promise(resolve => setTimeout(resolve, 1000));
        const r = await sysApi('dns_status');
        if (!r || !r.success) { silent++; await new Promise(resolve => setTimeout(resolve, 1000)); continue; }
        silent = 0;
        if (r.step) { serverDnsWorking(r.step); continue; }
        serverDnsButtons(false);
        serverDnsDraw(r);
        if (r.last) serverDnsEnded(r.last);
        return;
    }
    serverDnsButtons(false);
    document.getElementById('dns-result').replaceChildren(panelEl('p', 'mb-0 mt-3', t('serverDns.lost')));
}

async function serverDnsLoad() {
    const now = document.getElementById('dns-now');
    const r = await sysApi('dns_status');
    if (panelRefused(r, now)) return;
    serverDnsDraw(r);
    if (r.step) { serverDnsWorking(r.step); serverDnsFollow(); }
    else if (r.last && r.last.recent) serverDnsEnded(r.last);
}

async function serverDnsAsk(action, extra) {
    const box = document.getElementById('dns-result');
    box.replaceChildren();
    serverDnsButtons(true);
    const r = await sysApi(action, extra);
    serverDnsButtons(false);
    if (panelRefused(r, box)) return;
    serverDnsWorking(r.step);
    await serverDnsFollow();
}

async function serverDnsChange() {
    const chosen = document.querySelector('input[name="dns-kind"]:checked');
    if (chosen) await serverDnsAsk('dns_change', { kind: chosen.value, servers: chosen.value === 'custom' ? document.getElementById('dns-servers').value : '' });
}

async function serverDnsCheck() { await serverDnsAsk('dns_check'); }

document.addEventListener('DOMContentLoaded', () => { if (document.getElementById('dns-now')) serverDnsLoad(); });

panelActions({ serverDnsChange: function () { serverDnsChange(); }, serverDnsCheck: function () { serverDnsCheck(); } });
