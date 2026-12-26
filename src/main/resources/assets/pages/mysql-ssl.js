panelActions({
    toggleMysqlIp: function () { toggleMysqlIp(); },
    saveMysqlSslOptions: function () { saveMysqlSslOptions(); },
    generateSelfsignedSsl: function () { generateSelfsignedSsl(); },
    downloadMysqlCa: function () { downloadMysqlCa(); },
    generateClientCert: function () { generateClientCert(); },
    verifyClientCert: function () { verifyClientCert(); },
    revokeClientCert: function (event, button) { revokeClientCert(button); },
    loadSslDiagnostics: function () { loadSslDiagnostics(); },
    toggleJdbc: function () { toggleJdbc(); },
    copyMysqlIp: function (event, button) { copyMysqlIp(button); },
    copyJdbc: function (event, button) { copyJdbc(button); },
    bindAccount: function (event, button) { bindAccount(button); },
    unbindAccount: function (event, button) { unbindAccount(button); }
});
// A colored badge with text inside, never HTML. text-bg-* picks by itself a text color
// readable on that background (on the yellow, white was not readable).
function setBadge(id, color, text) {
    const badge = document.createElement('span');
    badge.className = 'badge text-bg-' + color;
    badge.textContent = text == null || text === '' ? '-' : String(text);
    document.getElementById(id).replaceChildren(badge);
}

function setCode(id, text) {
    const code = document.createElement('code');
    code.style.fontSize = '0.8em';
    code.textContent = text == null || text === '' ? '-' : String(text);
    document.getElementById(id).replaceChildren(code);
}

// The panel's answer on /kafka_api (PAGES-SHAPE.md): the status decides; a refusal is {"success": false, "error": text},
// with the steps as "output" when some ran; an answer that is not JSON is said by its status, never by its body.
async function sslAsk(action, params) {
    try {
        const r = await panelPost('/kafka_api', Object.assign({ action: action }, params || {}));
        const contentType = r.headers.get('content-type') || '';
        const d = contentType.includes('application/json') ? await r.json().catch(() => null) : null;
        // The status kept with a refusal, so that a follower can tell nothing answered from a refusal (panelNoAnswer).
        if (d === null || typeof d !== 'object') return { success: false, status: r.status, error: t('kafka.serverError', { status: r.status }) };
        // A status that is not 2xx is never a success, whatever its body says, and its reason is only a refusal's "error":
        // a "message" there is a success's words (a 502 with {"message": "Saved"} was said as "✗ Saved").
        if (!r.ok) return Object.assign({}, d, { success: false, status: r.status, error: typeof d.error === 'string' && d.error ? d.error : t('kafka.serverError', { status: r.status }) });
        return d;
    } catch (e) {
        return { success: false, status: 0, error: t('common.networkError', { message: e.message }) };
    }
}

// The MySQL TLS status, from /stats.
function loadMysqlTls() {
    panelAnswer(fetch('/stats'))
    .then(data => {
        if (!panelRefused(data)) {
            const services = data.services || {};
            // MySQL SSL info (only if MySQL installed). The color comes from the state
            // (sslState, panelConnectionEncrypted), never from the text, which is only for
            // display: the comparison with an accented `'Si'` failed because the server sent `"Si"`, and
            // TLS on showed yellow. The values go in as text, not as HTML.
            if (data.mysqlSsl && services.mysql) {
                const ssl = data.mysqlSsl;
                const tlsColor = { enabled: 'success', broken: 'danger', disabled: 'warning', unknown: 'secondary' };
                setBadge('mysqlSslEnabled', tlsColor[ssl.sslState] || 'secondary', ssl.sslEnabled);
                // MySQL's own socket, checked to be MySQL's, is green as TLS is: nothing goes over the network.
                setBadge('mysqlPanelConnection', ssl.panelConnectionEncrypted === true || ssl.panelConnectionLocal === true ? 'success'
                    : ssl.panelConnectionEncrypted === false ? 'warning' : 'secondary', ssl.panelConnection);
                setCode('mysqlCaCert', ssl.caCert);
                setCode('mysqlServerCert', ssl.serverCert);
                setCode('mysqlCipher', ssl.cipher);
            }
        }
    })
    .catch(err => console.error('Error loading stats:', err));
}

let mysqlIpAddress = '';

async function loadMysqlHost() {
    const data = await sslAsk('get_mysql_host');
    if (panelRefused(data)) return;
    if (data.host) {
        mysqlIpAddress = data.host;
        document.getElementById('mysql-ip-value').textContent = data.host;
    }
}

function toggleMysqlIp() {
    const masked = document.getElementById('mysql-ip-masked');
    const value = document.getElementById('mysql-ip-value');
    const icon = document.getElementById('toggle-mysql-ip-icon');
    if (value.hidden) {
        masked.hidden = true;
        value.hidden = false;
        icon.classList.replace('fa-eye', 'fa-eye-slash');
    } else {
        value.hidden = true;
        masked.hidden = false;
        icon.classList.replace('fa-eye-slash', 'fa-eye');
    }
}

// The button pressed, not event.currentTarget: in the promise the event is over and currentTarget is null (the
// "copied" mark never showed until 28/11/2026).
function copyMysqlIp(btn) {
    if (!mysqlIpAddress) return;
    navigator.clipboard.writeText(mysqlIpAddress).then(() => {
        const icon = btn.querySelector('i');
        icon.classList.replace('fa-copy', 'fa-check');
        btn.classList.replace('btn-outline-primary', 'btn-success');
        setTimeout(() => {
            icon.classList.replace('fa-check', 'fa-copy');
            btn.classList.replace('btn-success', 'btn-outline-primary');
        }, 1500);
    });
}

// ---- MySQL SSL management ----
let mysqlSslCfg = {};

async function loadMysqlSslConfig() {
    try {
        const d = await sslAsk('get_mysql_ssl_config');
        if (!d.success) { sslFail(d); return; }
        mysqlSslCfg = d;
        document.getElementById('ssl-opt-mode').value = d.sslMode || 'required';
        document.getElementById('ssl-opt-verify').value = String(d.verifyServer || 0);
        document.getElementById('ssl-opt-client').value = String(d.requireClient || 0);
        document.getElementById('ssl-opt-port').value = d.port || '3306';
        document.getElementById('ssl-opt-host').value = d.publicHost || '';
        document.getElementById('ssl-ca-download').disabled = !d.caPem;
        document.getElementById('ssl-ca-info').innerHTML = '<code class="cert-path">' + escHtml(d.caCertPath || '-') + '</code>';
        document.getElementById('ssl-ca-expiry').textContent = t('sslPage.expires', { date: d.caExpiry ? panelDate(d.caExpiry) : '—' });
        document.getElementById('ssl-server-info').innerHTML = '<code class="cert-path">' + escHtml(d.serverCertPath || '-') + '</code>';
        document.getElementById('ssl-server-expiry').textContent = t('sslPage.expires', { date: d.serverExpiry ? panelDate(d.serverExpiry) : '—' });
        updateSslBadges(d);
        updateJdbcInfo(d);
    } catch (e) { console.error('loadMysqlSslConfig error:', e); }
}

function updateSslBadges(d) {
    const modeEl = document.getElementById('ssl-badge-mode');
    const verifyEl = document.getElementById('ssl-badge-verify');
    const clientEl = document.getElementById('ssl-badge-client');
    const portEl = document.getElementById('ssl-badge-port');
    modeEl.textContent = t('sslPage.badgeSsl', { value: t(d.sslMode === 'required' ? 'sslPage.required' : 'sslPage.optional') });
    modeEl.className = 'badge ' + (d.sslMode === 'required' ? 'bg-success' : 'bg-warning text-dark');
    verifyEl.textContent = t('sslPage.badgeVerify', { value: t(d.verifyServer == 1 ? 'sslPage.verifyRequired' : 'sslPage.verifyOptional') });
    verifyEl.className = 'badge ' + (d.verifyServer == 1 ? 'bg-success' : 'bg-secondary');
    clientEl.textContent = t('sslPage.badgeClient', { value: t(d.requireClient == 1 ? 'sslPage.requiredPl' : 'sslPage.notRequired') });
    clientEl.className = 'badge ' + (d.requireClient == 1 ? 'bg-success' : 'bg-secondary');
    portEl.textContent = t('sslPage.badgePort', { value: d.port || '3306' });
}

function updateJdbcInfo(d) {
    // An IPv6 address in brackets: in a URL the colons would be taken for the port.
    const host = d.publicHost ? (d.publicHost.indexOf(':') >= 0 ? '[' + d.publicHost + ']' : d.publicHost) : 'SERVER';
    const port = d.port || '3306';
    document.getElementById('info-client').textContent = t(d.requireClient == 1 ? 'sslPage.requiredPl' : 'sslPage.notRequired');
    document.getElementById('info-mode').textContent = t(d.sslMode === 'required' ? 'sslPage.required' : 'sslPage.optional');
    document.getElementById('info-verify').textContent = t(d.verifyServer == 1 ? 'sslPage.verifyRequired' : 'sslPage.verifyOptional');
    document.getElementById('info-port').textContent = port;

    // Builds the real JDBC string
    let suffix = '/DATABASE?useSSL=true';
    if (d.sslMode === 'required') suffix += '&requireSSL=true';
    if (d.verifyServer == 1) suffix += '&verifyServerCertificate=true';
    if (d.requireClient == 1) suffix += '&clientCertificateKeyStoreUrl=file:/path/to/client-keystore.jks';

    const jdbcReal   = 'jdbc:mysql://' + host + ':' + port + suffix;
    const jdbcMasked = 'jdbc:mysql://••••••••••:' + port + suffix;

    document.getElementById('jdbc-str').textContent        = jdbcReal;
    document.getElementById('jdbc-str-masked').textContent = jdbcMasked;
}

function toggleJdbc() {
    const masked = document.getElementById('jdbc-str-masked');
    const real   = document.getElementById('jdbc-str');
    const icon   = document.getElementById('toggle-jdbc-icon');
    if (real.hidden) {
        masked.hidden = true;
        real.hidden   = false;
        icon.classList.replace('fa-eye', 'fa-eye-slash');
    } else {
        real.hidden   = true;
        masked.hidden = false;
        icon.classList.replace('fa-eye-slash', 'fa-eye');
    }
}

function copyJdbc(btn) {
    const text = document.getElementById('jdbc-str').textContent;
    if (!text) return;
    navigator.clipboard.writeText(text).then(() => {
        const icon = btn.querySelector('i');
        icon.classList.replace('fa-copy', 'fa-check');
        btn.classList.replace('btn-outline-primary', 'btn-success');
        setTimeout(() => {
            icon.classList.replace('fa-check', 'fa-copy');
            btn.classList.replace('btn-success', 'btn-outline-primary');
        }, 1500);
    });
}

// The operation's log under the cards: cleared when an operation starts. Its box is a live region (the page says each
// line); an error is also said as an alert (sslFail), the "✗" mark with it, never the colour alone (r9).
function sslLog(msg, clear) {
    const el = document.getElementById('mysql-ssl-log');
    const pre = document.getElementById('mysql-ssl-log-text');
    el.hidden = false;
    if (clear) {
        pre.textContent = '';
        document.getElementById('mysql-ssl-log-box').className = 'alert alert-info mb-0 py-2';
    }
    pre.textContent += msg + '\n';
    pre.scrollTop = pre.scrollHeight;
}

// A refusal: its reason in the log, then the steps that ran (its output), and as an alert.
function sslFail(d) {
    const why = (d && d.error) || t('sslPage.error');
    document.getElementById('mysql-ssl-log-box').className = 'alert alert-danger mb-0 py-2';
    sslLog('✗ ' + why + (d && typeof d.output === 'string' && d.output ? '\n' + d.output.replace(/\n+$/, '') : ''));
    panelSay('danger', why);
}

async function saveMysqlSslOptions() {
    const mode = document.getElementById('ssl-opt-mode').value;
    const verify = document.getElementById('ssl-opt-verify').value;
    const client = document.getElementById('ssl-opt-client').value;
    // As typed: the server refuses a value that is not one, and says what it takes (r4); never trimmed here.
    const port = document.getElementById('ssl-opt-port').value;
    const host = document.getElementById('ssl-opt-host').value;
    sslLog(t('sslPage.saving'), true);
    const d = await sslAsk('set_mysql_ssl_options', { sslMode: mode, verifyServer: Number(verify), requireClient: Number(client), port: port, publicHost: host });
    if (!d.success) { sslFail(d); return; }
    sslLog('✓ ' + (d.message || t('sslPage.saved')));
    await loadMysqlSslConfig();
    loadMysqlHost();
}

async function generateSelfsignedSsl() {
    if (!await panelConfirmDanger(t('sslPage.confirmSelf'))) return;
    sslLog(t('sslPage.generating'), true);
    const d = await sslAsk('mysql_ssl_generate_selfsigned');
    if (!d.success) { sslFail(d); return; }
    sslLog('✓ ' + t('sslPage.generated') + '\n' + (d.log || '').replace(/\n+$/, '') + '\n' + (d.message || ''));
    await loadMysqlSslConfig();
}

// The panel's CA, which clients from outside check MySQL's certificate with: a public certificate, never a key.
function downloadMysqlCa() {
    const pem = mysqlSslCfg.caPem;
    if (!pem) { panelSay('warning', t('sslPage.caMissing')); return; }
    const url = URL.createObjectURL(new Blob([pem], { type: 'application/x-pem-file' }));
    const a = document.createElement('a');
    a.href = url; a.download = 'mysql-ca.pem'; a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    sslLog('✓ ' + t('sslPage.caDownloaded'), true);
}

// The panel's accounts a certificate for outside can be made for (only those: the server refuses any other name).
async function loadClientAccounts() {
    const select = document.getElementById('client-cert-user');
    const d = await sslAsk('mysql_ssl_client_cert_info');
    const accounts = d.success && Array.isArray(d.accounts) ? d.accounts : [];
    select.replaceChildren();
    for (const a of accounts) {
        const o = document.createElement('option');
        o.value = a; o.textContent = a;
        select.appendChild(o);
    }
    // None: said in words, and nothing to choose nor to make (r9: not by colour alone).
    select.disabled = accounts.length === 0;
    document.getElementById('client-cert-make').disabled = accounts.length === 0;
    const none = d.success && accounts.length === 0;
    document.getElementById('client-cert-no-accounts').hidden = !none;
    // A hidden text named by aria-describedby is still read: named only while it shows.
    select.setAttribute('aria-describedby', none ? 'client-cert-no-accounts client-cert-key-once' : 'client-cert-key-once');
}

// A ZIP from the server, as base64, saved under its name.
function saveZip(base64, name) {
    const bytes = atob(base64);
    const arr = new Uint8Array(bytes.length);
    for (let i = 0; i < bytes.length; i++) arr[i] = bytes.charCodeAt(i);
    const url = URL.createObjectURL(new Blob([arr], { type: 'application/zip' }));
    const a = document.createElement('a');
    a.href = url; a.download = name; a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function generateClientCert() {
    // As chosen: the server refuses a name that is not one of the panel's accounts.
    const username = document.getElementById('client-cert-user').value;
    if (!username) { panelSay('warning', t('sslPage.chooseAccount')); return; }
    sslLog(t('sslPage.generatingClient', { user: username }), true);
    const d = await sslAsk('mysql_ssl_generate_client_cert', { username: username });
    if (!d.success || !d.zip) { sslFail(d); return; }
    // The only time its key leaves the server: the panel keeps no copy.
    saveZip(d.zip, d.filename || 'mysql-client-certificate.zip');
    sslLog('✓ ' + t('sslPage.clientMade', { user: username }));
    // Made, but not kept in the database: it cannot be listed or revoked from here. Said as a warning.
    if (d.warning) { sslLog('⚠ ' + d.warning); panelSay('warning', d.warning); }
    verifyClientCert();
}


// A certificate's state as words and colour (the colour is never the only sign, r9).
const CERT_STATES = { valid: 'success', revoked: 'secondary', oldCa: 'secondary', expired: 'warning text-dark', unreadable: 'warning text-dark' };
function certState(s) {
    const cls = CERT_STATES[s] || 'secondary';
    return '<span class="badge bg-' + cls + '">' + escHtml(t('sslPage.state.' + (CERT_STATES[s] ? s : 'unreadable'))) + '</span>';
}
function revokeButton(attrs, subject) {
    return '<button type="button" class="btn btn-outline-danger btn-sm" data-action="revokeClientCert" ' + attrs +
        ' data-subject="' + escHtml(subject || '') + '"><i class="fas fa-ban me-1" aria-hidden="true"></i>' + escHtml(t('sslPage.revoke')) + '</button>';
}
// Under these days left a valid certificate for outside ends soon (the server's MysqlTlsClientCert.ENDING_DAYS): its row
// says it in words and with an icon, and a notice above the list says what to do, since the panel cannot renew it.
const ENDING_DAYS = 60;
function endingSoon(s) { return s.state === 'valid' && typeof s.daysLeft === 'number' && s.daysLeft < ENDING_DAYS; }
function stateCell(s) {
    if (!endingSoon(s)) return certState(s.state);
    return '<span class="badge bg-warning text-dark"><i class="fas fa-hourglass-half me-1" aria-hidden="true"></i>'
        + escHtml(tn('sslPage.state.ending', s.daysLeft, { n: s.daysLeft })) + '</span>';
}
function renderSavedCerts(list, canRevoke) {
    if (!list || !list.length) return '<div class="text-muted small mt-2">' + escHtml(t('sslPage.noSaved')) + '</div>';
    const ending = list.filter(endingSoon);
    let h = (ending.length ? '<div class="alert alert-warning py-2 mt-3 mb-0" role="alert"><i class="fas fa-hourglass-half me-1" aria-hidden="true"></i>'
            + escHtml(tn('sslPage.endingSoon', ending.length, { n: ending.length, users: [...new Set(ending.map(s => s.username || ''))].join(', ') })) + '</div>' : '')
            + '<div class="mt-3"><div class="fw-bold small mb-1"><i class="fas fa-database me-1" aria-hidden="true"></i>' + escHtml(t('sslPage.savedCerts', { n: list.length })) + '</div>' +
            '<div class="table-responsive"><table class="table table-cards table-sm table-striped align-middle mb-0"><caption class="visually-hidden">' + escHtml(t('sslPage.savedCerts', { n: list.length })) + '</caption><thead class="table-light"><tr>' +
            '<th scope="col">#</th><th scope="col">' + escHtml(t('sslPage.colName')) + '</th><th scope="col">' + escHtml(t('sslPage.colCreated')) + '</th><th scope="col">' + escHtml(t('sslPage.colExpires')) + '</th><th scope="col">' + escHtml(t('sslPage.colSaved')) + '</th>' +
            '<th scope="col">' + escHtml(t('sslPage.colState')) + '</th><th scope="col">' + escHtml(t('sslPage.colActions')) + '</th></tr></thead><tbody>';
    for (const s of list) {
        const revocable = canRevoke && s.state === 'valid';
        h += '<tr>' +
            '<td>' + escHtml(s.id) + '</td>' +
            '<td>' + escHtml(s.username || '') + (s.serial ? '<div class="text-muted small">' + escHtml(t('sslPage.serial')) + ' <code>' + escHtml(s.serial) + '</code></div>' : '') + '</td>' +
            '<td class="small">' + escHtml(s.createdAt ? panelDate(s.createdAt) : '') + '</td>' +
            '<td class="small">' + escHtml(s.expiresAt ? panelDate(s.expiresAt) : '') + '</td>' +
            '<td class="small">' + escHtml(s.generatedAt ? panelDateTime(s.generatedAt) : '') + '</td>' +
            '<td>' + stateCell(s) + '</td>' +
            '<td>' + (revocable ? revokeButton('data-certid="' + escHtml(s.id) + '"', s.username) : '') + '</td>' +
            '</tr>';
    }
    return h + '</tbody></table></div></div>';
}
async function revokeClientCert(btn) {
    const certId = btn.getAttribute('data-certid');
    if (!await panelConfirmDanger(t('sslPage.revokeConfirm', { subject: btn.getAttribute('data-subject') || '' }))) return;
    btn.disabled = true;
    sslLog(t('sslPage.revoking'), true);
    // A saved certificate's number, as text.
    const d = await sslAsk('mysql_ssl_revoke_client_cert', { certId: certId });
    if (d.success) {
        sslLog('✓ ' + (d.message || ''));
        panelSay('success', d.message || '');
    } else {
        sslFail(d);
    }
    btn.disabled = false;
    if (!document.getElementById('client-cert-info').hidden) verifyClientCert();
}
async function loadSslDiagnostics() {
    const box = document.getElementById('ssl-diagnostics');
    box.hidden = false;
    box.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sslPage.diagRunning')) + '</span>';
    try {
        const d = await sslAsk('mysql_ssl_diagnostics');
        if (!d.success || !d.diagnostics) { box.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(d.error || t('sslPage.error')) + '</div>'; return; }
        const g = d.diagnostics;
        const items = g.items || [];
        let anyBad = false;
        const rows = items.map(function(c) {
            if (!c.ok) anyBad = true;
            const badge = !c.exists ? '<span class="badge bg-danger">' + escHtml(t('sslPage.missing')) + '</span>'
                : c.ok ? '<span class="badge bg-success">OK</span>'
                : '<span class="badge bg-warning text-dark">' + escHtml(t('sslPage.problem')) + '</span>';
            return '<tr>'
                + '<td><strong>' + escHtml(c.label) + '</strong><div class="text-muted small">' + escHtml(c.usage || '') + '</div></td>'
                + '<td class="small"><code>' + escHtml(c.path || '') + '</code></td>'
                + '<td class="small">' + escHtml(c.expiresAt ? panelDate(c.expiresAt) : '-') + ((c.daysRemaining !== undefined && c.daysRemaining !== null) ? (' (' + escHtml(t('sslPage.days', { n: c.daysRemaining })) + ')') : '') + '</td>'
                + '<td>' + badge + '<div class="text-muted small">' + escHtml(c.detail || '') + '</div></td>'
                + '</tr>';
        }).join('');
        const srv = g.server || {};
        box.innerHTML =
            (anyBad ? '<div class="alert alert-warning py-2 mb-2"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>' + escHtml(t(panelHas('kafka') ? 'sslPage.certProblem' : 'sslPage.certProblemNoKafka')) + '</div>'
                    : '<div class="alert alert-success py-2 mb-2"><i class="fas fa-check-circle me-1" aria-hidden="true"></i>' + escHtml(t('sslPage.allValid')) + '</div>')
            + '<div class="table-responsive"><table class="table table-cards table-sm table-striped align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('sslPage.diag')) + '</caption>'
            + '<thead class="table-light"><tr><th scope="col">' + escHtml(t('sslPage.colCert')) + '</th><th scope="col">' + escHtml(t('sslPage.colFile')) + '</th><th scope="col">' + escHtml(t('sslPage.colExpiry')) + '</th><th scope="col">' + escHtml(t('sslPage.colState')) + '</th></tr></thead><tbody>' + rows + '</tbody></table></div>'
            + '<div class="mb-1"><strong>' + escHtml(t('sslPage.mysqlServer')) + '</strong> have_ssl=<code>' + escHtml(srv.have_ssl || '?') + '</code> · require_secure_transport=<code>' + escHtml(srv.require_secure_transport || '?') + '</code></div>'
            + '<div class="small text-muted">' + escHtml(t('sslPage.serverUses')) + ' CA=<code>' + escHtml(srv.ssl_ca || '?') + '</code> · cert=<code>' + escHtml(srv.ssl_cert || '?') + '</code></div>'
            + (!panelHas('kafka') ? '' : '<div class="small text-muted mt-1">' + escHtml(t('sslPage.debeziumJks', { keystore: t(g.debeziumKeystore ? 'sslPage.yes' : 'sslPage.no'),
                truststore: t(g.debeziumTruststore ? 'sslPage.yes' : 'sslPage.no') })) + '</div>');
    } catch (e) {
        box.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(t('sslPage.errorPrefix', { error: e.message })) + '</div>';
    }
}

async function verifyClientCert() {
    const box = document.getElementById('client-cert-info');
    box.hidden = false;
    box.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sslPage.checking')) + '</span>';
    const d = await sslAsk('mysql_ssl_client_cert_info');
    if (!d.success) {
        box.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(d.error || t('common.unknownError')) + '</div>';
        return;
    }
    // The saved certificates not read (the database did not answer): said, not taken for "none saved".
    const unread = d.savedUnread ? '<div class="alert alert-warning py-2 mb-0 mt-2" role="alert"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>'
        + escHtml(d.savedUnread) + '</div>' : '';
    box.innerHTML = unread + (d.savedUnread ? '' : renderSavedCerts(d.saved, d.canRevoke === true));
}

// MySQL's accounts made outside the panel (MYSQL-ACCOUNT-CERTS.md 3.1): each with its hosts and what they require, in
// words and with an icon (r9: never by colour alone); one that does not open only with its own certificate can be bound
// to one, made then and given once in a ZIP, and a bound one given back what it had. Why one cannot be bound is said in
// place of its button.
const HAND_LOOK = {
    own: ['bg-success', 'fa-certificate'], tls: ['bg-secondary', 'fa-lock'], any: ['bg-warning text-dark', 'fa-users'],
    none: ['bg-danger', 'fa-lock-open'], outside: ['bg-secondary', 'fa-gear'], mixed: ['bg-warning text-dark', 'fa-shuffle'],
    unknown: ['bg-secondary', 'fa-circle-question']
};
function handBadge(state) {
    const s = HAND_LOOK[state] ? state : 'unknown';
    return '<span class="badge ' + HAND_LOOK[s][0] + '"><i class="fas ' + HAND_LOOK[s][1] + ' me-1" aria-hidden="true"></i>'
        + escHtml(t('sslPage.hand.state.' + s)) + '</span>';
}
const HAND_WHY = ['name', 'host', 'connector', 'ca', 'outside'];
function handAction(a) {
    if (a.bound) {
        return '<button type="button" class="btn btn-outline-secondary btn-sm" data-action="unbindAccount" data-user="' + escHtml(a.user)
            + '" aria-label="' + escHtml(t('sslPage.hand.unbindOf', { user: a.user })) + '"><i class="fas fa-rotate-left me-1" aria-hidden="true"></i>'
            + escHtml(t('sslPage.hand.unbind')) + '</button>';
    }
    if (typeof a.why === 'string') {
        return '<span class="text-muted"><i class="fas fa-circle-info me-1" aria-hidden="true"></i>'
            + escHtml(t('sslPage.hand.why.' + (HAND_WHY.includes(a.why) ? a.why : 'name'))) + '</span>';
    }
    return '<button type="button" class="btn btn-outline-primary btn-sm" data-action="bindAccount" data-user="' + escHtml(a.user)
        + '" aria-label="' + escHtml(t('sslPage.hand.bindOf', { user: a.user })) + '"><i class="fas fa-link me-1" aria-hidden="true"></i>'
        + escHtml(t('sslPage.hand.bind')) + '</button>';
}
async function loadHandAccounts() {
    const box = document.getElementById('hand-accounts-box');
    const d = await sslAsk('mysql_hand_accounts');
    if (!d.success) {
        box.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>'
            + escHtml(d.error || t('common.unknownError')) + '</div>';
        return;
    }
    const list = Array.isArray(d.accounts) ? d.accounts : [];
    if (!list.length) {
        box.innerHTML = '<div class="text-muted">' + escHtml(t('sslPage.hand.none')) + '</div>';
        return;
    }
    const open = list.filter(a => !a.bound && a.state !== 'own');
    let h = open.length ? '<div class="alert alert-warning py-2 mb-2" role="alert"><i class="fas fa-triangle-exclamation me-1" aria-hidden="true"></i>'
        + escHtml(tn('sslPage.hand.notice', open.length, { n: open.length })) + '</div>' : '';
    h += '<div class="table-responsive"><table class="table table-cards table-sm table-striped align-middle mb-0"><caption class="visually-hidden">'
        + escHtml(t('sslPage.hand.title')) + '</caption><thead class="table-light"><tr><th scope="col">' + escHtml(t('sslPage.hand.colUser')) + '</th><th scope="col">'
        + escHtml(t('sslPage.hand.colHosts')) + '</th><th scope="col">' + escHtml(t('sslPage.hand.colState')) + '</th><th scope="col">'
        + escHtml(t('sslPage.colActions')) + '</th></tr></thead><tbody>';
    for (const a of list) {
        const hosts = Array.isArray(a.hosts) ? a.hosts : [];
        const hostList = hosts.map(x => '<code>' + escHtml(x.host) + '</code>' + (a.state === 'mixed' ? ' ' + handBadge(x.state) : '')).join('<br>');
        h += '<tr><td>' + escHtml(a.user)
            + (a.bound ? ' <span class="badge bg-success"><i class="fas fa-link me-1" aria-hidden="true"></i>' + escHtml(t('sslPage.hand.bound')) + '</span>' : '') + '</td>'
            + '<td>' + hostList + '</td><td>' + handBadge(a.state) + '</td><td>' + handAction(a) + '</td></tr>';
    }
    box.innerHTML = h + '</tbody></table></div>';
}
async function bindAccount(btn) {
    const user = btn.getAttribute('data-user');
    if (!await panelConfirmDanger(t('sslPage.hand.bindConfirm', { user: user }))) return;
    btn.disabled = true;
    sslLog(t('sslPage.hand.binding', { user: user }), true);
    const d = await sslAsk('mysql_bind_account', { username: user });
    if (d.success && d.zip) {
        // The only time its key leaves the server: the panel keeps no copy.
        saveZip(d.zip, d.filename || 'mysql-client-certificate.zip');
        sslLog('✓ ' + (d.message || ''));
        panelSay('success', d.message || '');
    } else {
        sslFail(d);
    }
    btn.disabled = false;
    loadHandAccounts();
    loadClientAccounts();
    if (!document.getElementById('client-cert-info').hidden) verifyClientCert();
}
async function unbindAccount(btn) {
    const user = btn.getAttribute('data-user');
    if (!await panelConfirmDanger(t('sslPage.hand.unbindConfirm', { user: user }))) return;
    btn.disabled = true;
    sslLog(t('sslPage.hand.unbinding', { user: user }), true);
    const d = await sslAsk('mysql_unbind_account', { username: user });
    if (d.success) {
        sslLog('✓ ' + (d.message || ''));
        panelSay('success', d.message || '');
    } else {
        sslFail(d);
    }
    btn.disabled = false;
    loadHandAccounts();
    loadClientAccounts();
    if (!document.getElementById('client-cert-info').hidden) verifyClientCert();
}

loadMysqlTls();
loadMysqlHost();
loadMysqlSslConfig();
loadClientAccounts();
loadHandAccounts();
