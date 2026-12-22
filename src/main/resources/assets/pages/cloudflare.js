// The Cloudflare accounts (/cloudflare_api, CloudflareApi): the list read with a GET, a token tested, an account added,
// changed or deleted with panelPost (the token in the header); every answer read by panelAnswer, so its status decides
// and a refusal is said with the server's words. The values go as typed: the server refuses what is not one (rule r4).
panelActions({
    cfLoad: function () { cfLoad(); },
    cfResetForm: function () { cfResetForm(); },
    cfToggleToken: function () { cfToggleToken(); },
    cfTest: function () { cfTest(); },
    cfSave: function () { cfSave(); },
    cfEdit: function (event, button) { cfEdit(Number(button.dataset.id)); },
    cfDelete: function (event, button) { cfDelete(Number(button.dataset.id)); }
});

let cfAccounts = [];

function cfAlert(kind, text) {
    const a = document.createElement('div');
    a.className = 'alert alert-' + kind + ' py-2 mb-0';
    if (kind === 'danger') a.setAttribute('role', 'alert');
    a.textContent = text;
    return a;
}

// A cell of the list. Its column's name for the narrow screen (data-label) is the shared template's (panel.js, the card
// tables), read from the header: a planted fault that dropped the page's own copy of it changed nothing (06/12/2026).
function cfCell(content) {
    const td = document.createElement('td');
    if (content instanceof Node) td.appendChild(content); else td.textContent = content;
    return td;
}

function cfMuted(text) {
    const s = document.createElement('span');
    s.className = 'text-muted';
    s.textContent = text;
    return s;
}

// The list: read again after every change. A refusal or no answer is said, never "no account".
async function cfLoad() {
    const box = document.getElementById('cfAccountsBox');
    const d = await panelAnswer(fetch('/cloudflare_api'));
    box.textContent = '';
    if (d.success !== true || !Array.isArray(d.accounts)) {
        box.appendChild(cfAlert('danger', t('cf.loadError') + (d.error ? ' ' + d.error : '')));
        return;
    }
    cfAccounts = d.accounts;
    if (!cfAccounts.length) {
        const p = cfMuted(t('cf.noAccounts'));
        p.classList.add('mb-0');
        box.appendChild(p);
        return;
    }
    const wrap = document.createElement('div');
    wrap.className = 'table-responsive';
    const table = document.createElement('table');
    table.className = 'table table-cards table-striped align-middle mb-0';
    const caption = document.createElement('caption');
    caption.className = 'visually-hidden';
    caption.textContent = t('cf.accounts');
    const head = document.createElement('thead');
    const hr = document.createElement('tr');
    const cols = [t('dbList.col.description'), t('cf.col.email'), t('cf.col.token'), t('cf.col.verified'), t('common.actions')];
    cols.forEach((c, i) => {
        const th = document.createElement('th');
        th.scope = 'col';
        th.textContent = c;
        if (i === cols.length - 1) th.className = 'text-end';
        hr.appendChild(th);
    });
    head.appendChild(hr);
    const body = document.createElement('tbody');
    cfAccounts.forEach(a => {
        const name = a.label || t('cf.unnamed');
        const tr = document.createElement('tr');
        const strong = document.createElement('strong');
        strong.textContent = name;
        const verified = a.verified_at ? document.createElement('span') : cfMuted('-');
        if (a.verified_at) {
            verified.className = 'text-success';
            verified.innerHTML = '<i class="fas fa-check-circle me-1" aria-hidden="true"></i>';
            verified.appendChild(document.createTextNode(panelDateTime(a.verified_at)));
        }
        const actions = document.createElement('td');
        actions.className = 'text-end';
        [['cfEdit', 'btn-outline-primary me-1', 'fa-pen', 'cf.editOne'], ['cfDelete', 'btn-outline-danger', 'fa-trash', 'cf.deleteOne']].forEach(b => {
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'btn btn-sm ' + b[1];
            button.dataset.action = b[0];
            button.dataset.id = String(a.id);
            button.setAttribute('aria-label', t(b[3], { name: name }));
            button.innerHTML = '<i class="fas ' + b[2] + '" aria-hidden="true"></i>';
            actions.appendChild(button);
        });
        const token = cfCell(a.token_masked || '****');
        token.className = 'cf-token-cell';
        tr.append(cfCell(strong), cfCell(a.email ? a.email : cfMuted('-')), token, cfCell(verified), actions);
        body.appendChild(tr);
    });
    table.append(caption, head, body);
    wrap.appendChild(table);
    box.appendChild(wrap);
}

// The token shown or hidden; the button says which to screen readers too (aria-pressed), its icon only to the eye.
function cfToggleToken() {
    const i = document.getElementById('cfToken'), e = document.getElementById('cfEye'), shown = i.type === 'password';
    i.type = shown ? 'text' : 'password';
    e.className = shown ? 'fas fa-eye-slash' : 'fas fa-eye';
    e.closest('button').setAttribute('aria-pressed', shown ? 'true' : 'false');
}

// The token asked of Cloudflare as typed: valid, refused by Cloudflare (its words), or refused by the panel (its reason).
async function cfTest() {
    const out = document.getElementById('cfTestResult');
    out.textContent = t('cf.testing');
    const d = await panelAnswer(panelPost('/cloudflare_api', { action: 'test', token: document.getElementById('cfToken').value }));
    out.textContent = '';
    if (d.success !== true) out.appendChild(cfAlert('danger', t('common.error', { message: d.error || t('common.unknownErrorDot') })));
    else out.appendChild(cfAlert(d.valid === true ? 'success' : 'danger', d.message || ''));
}

function cfForm(editing) {
    document.getElementById('cfCancelEdit').hidden = !editing;
    document.getElementById('cfTokenHint').hidden = !editing;
    // Editing: no token keeps the account's own, so the field is not required.
    document.getElementById('cfToken').required = !editing;
    document.getElementById('cfTokenStar').hidden = editing;
    document.getElementById('cfTokenRequired').hidden = editing;
    document.getElementById('cfTestResult').textContent = '';
}

function cfEdit(id) {
    const a = cfAccounts.find(x => x.id === id);
    if (!a) return;
    document.getElementById('cfEditingId').value = String(id);
    document.getElementById('cfLabel').value = a.label || '';
    document.getElementById('cfEmail').value = a.email || '';
    document.getElementById('cfToken').value = '';
    document.getElementById('cfFormTitle').textContent = t('cf.editAccount', { name: a.label || ('#' + id) });
    document.getElementById('cfSaveLabel').textContent = t('cf.saveChanges');
    cfForm(true);
    document.getElementById('cfLabel').focus();
}

function cfResetForm() {
    document.getElementById('cfEditingId').value = '0';
    ['cfLabel', 'cfEmail', 'cfToken'].forEach(f => { document.getElementById(f).value = ''; });
    document.getElementById('cfFormTitle').textContent = t('cf.addAccount');
    document.getElementById('cfSaveLabel').textContent = t('cf.save');
    cfForm(false);
}

// Added (the token verified by Cloudflare first) or changed; an empty token while editing keeps the account's own.
async function cfSave() {
    const id = Number(document.getElementById('cfEditingId').value) || 0;
    const payload = { action: id > 0 ? 'update' : 'add', label: document.getElementById('cfLabel').value,
        email: document.getElementById('cfEmail').value, token: document.getElementById('cfToken').value };
    if (id > 0) payload.account_id = id;
    const d = await panelAnswer(panelPost('/cloudflare_api', payload));
    if (d.success === true) {
        cfResetForm();
        cfLoad();
        panelSay('success', d.message);
    } else {
        panelSay('danger', t('common.error', { message: d.error || t('common.unknownErrorDot') }));
    }
}

async function cfDelete(id) {
    const a = cfAccounts.find(x => x.id === id);
    if (!await panelConfirmDanger(t('cf.confirmDelete', { name: a ? (a.label || ('#' + id)) : ('#' + id) }))) return;
    const d = await panelAnswer(panelPost('/cloudflare_api', { action: 'delete', account_id: id }));
    panelSayResult(d.success === true, d.message, t('common.error', { message: d.error || t('common.unknownErrorDot') }));
    cfLoad();
}

cfLoad();
