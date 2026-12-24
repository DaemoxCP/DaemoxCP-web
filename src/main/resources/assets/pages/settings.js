document.addEventListener('DOMContentLoaded', () => {
    document.querySelectorAll('input[name="addr-goal"]').forEach(i => i.addEventListener('change', () => { if (i.checked) addrLoad(i.value); }));
});

// ---------- the server's addresses (ServerAddressesApi): the state, the goal, one step at a time ----------
let addrGoal = '';
// Every text by its whole key: the language test reads the keys of the scripts as they are written.
function addrFamName(k) { return ({ both: t('addr.fam.both'), ipv4: t('addr.fam.ipv4'), ipv6: t('addr.fam.ipv6') })[k] || k; }
function addrStatusName(k) {
    return ({ done: t('addr.status.done'), now: t('addr.status.now'), next: t('addr.status.next'), blocked: t('addr.status.blocked') })[k] || k;
}
function addrWhoName(k) { return ({ you: t('addr.who.you'), panel: t('addr.who.panel') })[k] || k; }
function addrStepTitle(id) {
    return ({ v4Address: t('guide.step.v4Address'), v6Address: t('guide.step.v6Address'), v6Firewall: t('guide.step.v6Firewall'),
        familyBoth: t('guide.step.familyBoth'), familyV4: t('guide.step.familyV4'), familyV6: t('guide.step.familyV6'),
        namesV4: t('guide.step.namesV4'), namesV6: t('guide.step.namesV6'), v6AddressRemove: t('guide.step.v6AddressRemove'),
        v4Provider: t('guide.step.v4Provider'), v4Clean: t('guide.step.v4Clean') })[id] || id;
}
function addrStepHow(id, ip) {
    const p = { ip: ip };
    return ({ v4Address: t('guide.how.v4Address'), v6Address: t('guide.how.v6Address'), v6Firewall: t('guide.how.v6Firewall'),
        familyBoth: t('guide.how.familyBoth'), familyV4: t('guide.how.familyV4'), familyV6: t('guide.how.familyV6'),
        namesV4: t('guide.how.namesV4', p), namesV6: t('guide.how.namesV6', p), v6AddressRemove: t('guide.how.v6AddressRemove'),
        v4Provider: t('guide.how.v4Provider'), v4Clean: t('guide.how.v4Clean') })[id] || '';
}
function addrYesNo(b) {
    return b ? '<i class="fas fa-circle-check text-success me-1" aria-hidden="true"></i>' + escHtml(t('common.yes'))
             : '<i class="fas fa-circle-xmark text-secondary me-1" aria-hidden="true"></i>' + escHtml(t('common.no'));
}
async function addrLoad(goal) {
    const box = document.getElementById('addr-state');
    if (!box) return;
    if (goal) addrGoal = goal;
    box.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('addr.loading')) + '</span>';
    let r;
    try { r = await sysApi('addresses_status', { goal: addrGoal }); } catch (e) { r = { success: false, error: e.message }; }
    if (panelRefused(r || {}, box)) return;
    addrGoal = r.goal;
    document.querySelectorAll('input[name="addr-goal"]').forEach(i => { i.checked = i.value === r.goal; i.disabled = false; });
    addrRender(r);
}
function addrRender(r) {
    const s = r.state;
    const row = (name, f, extra) => '<tr><th scope="row">' + name + '</th><td>'
        + (f.addresses.length ? f.addresses.map(a => '<code>' + escHtml(a) + '</code>').join('<br>') : escHtml(t('addr.none'))) + (extra || '')
        + '</td><td>' + addrYesNo(f.route) + '</td><td>' + addrYesNo(f.internet) + '</td></tr>';
    const local = s.v6.local && s.v6.local.length ? '<div class="small text-muted">' + escHtml(t('addr.local', { list: s.v6.local.join(', ') })) + '</div>' : '';
    let h = '<div class="table-responsive"><table class="table table-sm align-middle mb-2"><caption class="small">' + escHtml(t('addr.caption'))
        + (s.iface ? ' (' + escHtml(s.iface) + ')' : '') + '</caption><thead class="table-light"><tr><th scope="col">' + escHtml(t('addr.col.family')) + '</th><th scope="col">'
        + escHtml(t('addr.col.addresses')) + '</th><th scope="col">' + escHtml(t('addr.col.route')) + '</th><th scope="col">' + escHtml(t('addr.col.internet'))
        + '</th></tr></thead><tbody>' + row('IPv4', s.v4) + row('IPv6', s.v6, local) + '</tbody></table></div>';
    h += '<p class="small mb-1">' + escHtml(r.family.chosen ? t('addr.familyNow', { family: addrFamName(r.family.chosen) }) : t('addr.familyNever')) + '</p>';
    if (r.via) h += '<p class="small text-muted mb-2">' + escHtml(t('addr.via', { family: r.via === 'ipv4' ? 'IPv4' : 'IPv6' })) + '</p>';
    document.getElementById('addr-state').innerHTML = h;
    const ol = document.getElementById('addr-steps');
    ol.innerHTML = r.reached
        ? '<li class="alert alert-success py-2"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>' + escHtml(t('addr.reached')) + '</li>'
        : r.steps.map(st => addrStep(st, r)).join('');
}
function addrStep(st, r) {
    const icon = { done: 'fa-circle-check text-success', now: 'fa-circle-play text-primary', next: 'fa-circle text-secondary',
                   blocked: 'fa-triangle-exclamation text-warning' }[st.status];
    const open = st.status === 'now' || st.status === 'blocked';
    let h = '<li class="mb-2 border rounded p-2' + (open ? ' border-primary' : '') + '"><div><i class="fas ' + icon + ' me-1" aria-hidden="true"></i>'
        + '<strong>' + escHtml(addrStepTitle(st.id)) + '</strong> <span class="badge text-bg-light">' + escHtml(addrStatusName(st.status))
        + '</span> <span class="badge text-bg-secondary"><i class="fas ' + (st.who === 'you' ? 'fa-user' : 'fa-gears') + ' me-1" aria-hidden="true"></i>'
        + escHtml(addrWhoName(st.who)) + '</span></div>';
    if (open) {
        h += '<p class="small mb-2 mt-1">' + escHtml(addrStepHow(st.id, r.state.v6.addresses[0] || '…')) + '</p>';
        h += st.status === 'blocked'
            ? '<div class="alert alert-warning py-2 small mb-2">' + escHtml(st.blocked) + '</div>' + addrButton('addrLoad', t('guide.do.recheck'), 'outline-secondary')
            : addrAction(st, r);
    }
    return h + '</li>';
}
// A step's button: the action (data-action, panel.js) and what it carries in data- attributes (step, goal, family, ask).
function addrButton(action, text, style, data) {
    const attrs = Object.keys(data || {}).map(k => ' data-' + k + '="' + escHtml(data[k]) + '"').join('');
    // The icon says what the step does: read the state again, add an address, or go ahead with the step.
    const icon = action === 'addrLoad' ? 'fa-rotate-right' : action === 'addrAddV6' ? 'fa-plus' : 'fa-play';
    return '<button type="button" class="btn btn-sm btn-' + (style || 'primary') + '" data-action="' + action + '"' + attrs + '>'
        + '<i class="fas ' + icon + ' me-1" aria-hidden="true"></i>' + escHtml(text) + '</button>';
}
function addrAction(st, r) {
    switch (st.id) {
        case 'v4Address': return addrButton('addrDo', t('guide.do.v4Address'), null, { step: 'add-ipv4' });
        case 'v6Address': {
            const sg = r.suggestion || {};
            return '<div class="row g-2 mb-2">'
                + '<div class="col-sm-6"><label class="form-label small mb-1" for="addr-v6-address">' + escHtml(t('addr.form.address')) + '</label>'
                + '<input id="addr-v6-address" class="form-control form-control-sm" maxlength="45" autocomplete="off" spellcheck="false" aria-describedby="addr-v6-hint" value="' + escHtml(sg.address || '') + '"></div>'
                + '<div class="col-sm-2"><label class="form-label small mb-1" for="addr-v6-prefix">' + escHtml(t('addr.form.prefix')) + '</label>'
                + '<input id="addr-v6-prefix" type="number" min="1" max="128" class="form-control form-control-sm" value="' + escHtml(sg.prefix || 64) + '"></div>'
                + '<div class="col-sm-4"><label class="form-label small mb-1" for="addr-v6-gateway">' + escHtml(t('addr.form.gateway')) + '</label>'
                + '<input id="addr-v6-gateway" class="form-control form-control-sm" maxlength="60" autocomplete="off" spellcheck="false" aria-describedby="addr-v6-hint" value="' + escHtml((sg.gateway || '').replace(/%.*$/, '')) + '"></div>'
                + '<small class="col-12 text-muted" id="addr-v6-hint">' + escHtml(sg.source ? t('addr.form.suggested', { source: sg.source }) : t('addr.form.hint')) + '</small></div>'
                + addrButton('addrAddV6', t('guide.do.v6Address'));
        }
        case 'v6Firewall': return addrButton('addrDo', t('guide.do.v6Firewall'), null, { step: 'confirm-firewall' });
        case 'namesV4': return addrButton('addrDo', t('guide.do.namesV4'), null, { step: 'confirm-names', goal: 'ipv4' });
        case 'namesV6': return addrButton('addrDo', t('guide.do.namesV6'), null, { step: 'confirm-names', goal: 'ipv6' });
        case 'familyBoth': return addrButton('addrFamily', t('guide.do.familyBoth'), null, { family: 'both' });
        case 'familyV4': return addrButton('addrFamily', t('guide.do.familyV4'), 'warning', { family: 'ipv4' });
        case 'familyV6': return addrButton('addrFamily', t('guide.do.familyV6'), 'warning', { family: 'ipv6' });
        case 'v6AddressRemove': return addrButton('addrDo', t('guide.do.v6AddressRemove'), 'danger', { step: 'remove-ipv6', ask: 'removeV6' });
        case 'v4Clean': return addrButton('addrDo', t('guide.do.v4Clean'), 'danger', { step: 'clean-ipv4', ask: 'clean' });
        default: return addrButton('addrLoad', t('guide.do.recheck'), 'outline-secondary');
    }
}
function addrBusy(on) {
    document.querySelectorAll('#addr-steps button, #addr-steps input, input[name="addr-goal"]').forEach(b => b.disabled = on);
    const res = document.getElementById('addr-result');
    if (on) res.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('addr.working')) + '</span>';
}
function addrOutcome(ok, text, journal) {
    document.getElementById('addr-result').innerHTML = '<div class="alert ' + (ok ? 'alert-success' : 'alert-danger') + ' py-2 mb-2">' + escHtml(text || '?')
        + (journal ? '<div class="small text-muted mt-1">' + escHtml(t('addr.journal', { name: journal })) + '</div>' : '') + '</div>';
}
async function addrDo(step, extra, confirm) {
    const ask = confirm === 'removeV6' ? t('addr.confirm.removeV6') : confirm === 'clean' ? t('addr.confirm.clean') : '';
    if (ask && !await panelConfirmDanger(ask)) return;
    addrBusy(true);
    let r;
    try { r = await sysApi('addresses_step', Object.assign({ step: step }, extra || {})); } catch (e) { r = { success: false, error: e.message }; }
    addrOutcome(r && r.success, r && (r.success ? r.message : r.error), r && r.journal);
    addrLoad();
}
function addrAddV6() {
    addrDo('add-ipv6', { address: document.getElementById('addr-v6-address').value.trim(),
        prefix: parseInt(document.getElementById('addr-v6-prefix').value, 10) || 0,
        gateway: document.getElementById('addr-v6-gateway').value.trim() });
}
async function addrFamily(fam) {
    addrBusy(true);
    let r;
    try {
        r = await sysApi('ip_family', { family: fam });
        if (r && r.confirm) {
            const yes = await panelAsk({ title: t('addr.confirm.familyTitle'), text: r.warnings.join('\n'),
                                         confirm: t('addr.confirm.familyGo'), danger: fam !== 'both' });
            if (!yes) { document.getElementById('addr-result').innerHTML = ''; addrBusy(false); return; }
            r = await sysApi('ip_family', { family: fam, confirmed: true });
        }
    } catch (e) { r = { success: false, error: e.message }; }
    addrOutcome(r && r.success, r && (r.success ? t('addr.familyNow', { family: addrFamName(r.effective) }) : r.error));
    addrLoad();
}
// A settings page shows the saved ones right away: they are only reads.
reportLoad();
proxyStatus();
httpRedirectLoad();
// Last: it tries both families towards the internet, a few seconds.
addrLoad();

// The buttons (data-action, panel.js): the functions they call, with what their data- attributes carry.
panelActions({
    addrAddV6: function () { addrAddV6(); },
    addrDo: function (event, el) { addrDo(el.dataset.step, el.dataset.goal ? { goal: el.dataset.goal } : {}, el.dataset.ask); },
    addrFamily: function (event, el) { addrFamily(el.dataset.family); },
    addrLoad: function () { addrLoad(); }
});
