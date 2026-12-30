    let editDescData = { db: '', user: '' };




// The row's buttons (built above as HTML): one listener for the page, the names in data- attributes (panel.js).
panelActions({
    editDescription: function (event, element) { openEditDescModal(element.dataset); },
    deleteDatabase: function (event, element) { openDeleteModal(element.dataset.db, element.dataset.user); },
    toggleRemote: function (event, element) { toggleRemote(element.dataset); },
    changeSite: function (event, element) { openSiteModal(element.dataset); },
    showConnect: function (event, element) { openConnectModal(listItems[Number(element.dataset.index)]); },
    copyConnect: function (event, element) { copyConnect(element); },
    revealPassword: function (event, element) { revealPassword(element); },
    copyRevealed: function () { copyRevealed(); }
});

// The list as last read: the "How it connects" button names its row by index.
let listItems = [];

// Each account's certificate (MYSQL-ACCOUNT-CERTS.md 3.6): its state in words and with an icon, never by colour alone.
const CERT_LOOK = {
    own: ['bg-success', 'fa-certificate'], ending: ['bg-warning text-dark', 'fa-hourglass-half'],
    ended: ['bg-danger', 'fa-circle-xmark'], missing: ['bg-danger', 'fa-file-circle-xmark'],
    tls: ['bg-secondary', 'fa-lock'], any: ['bg-warning text-dark', 'fa-users'], none: ['bg-danger', 'fa-lock-open'],
    outside: ['bg-secondary', 'fa-gear'], unknown: ['bg-secondary', 'fa-circle-question']
};

function certState(item) {
    const c = item.cert || {};
    return CERT_LOOK[c.state] ? c.state : 'unknown';
}

function certCell(item, index) {
    const state = certState(item), look = CERT_LOOK[state];
    const words = t('dbList.cert.' + state, { date: panelDate((item.cert || {}).until || '') });
    return '<span class="badge ' + look[0] + ' text-long"><i class="fas ' + look[1] + ' me-1" aria-hidden="true"></i>' + escHtml(words) + '</span>'
        + '<button type="button" class="btn btn-link btn-sm p-0 d-block mt-1" data-action="showConnect" data-index="' + index + '" aria-label="'
        + escHtml(t('dbList.connect.of', { user: item.user })) + '"><i class="fas fa-plug me-1" aria-hidden="true"></i>' + escHtml(t('dbList.connect.button')) + '</button>';
}

// A value in a PHP string between single quotes: the backslash and the quote escaped (the panel's names have neither).
function phpString(s) {
    return "'" + String(s).replace(/\\/g, '\\\\').replace(/'/g, "\\'") + "'";
}

// The lines a site's PHP connects with, as they were tried in a site's jail: its own certificate and key (one file),
// the CA to check MySQL's certificate, and the check of MySQL's name on.
function connectLines(item) {
    const c = item.connect, cert = phpString(c.certFile), ca = phpString(c.caFile), user = phpString(item.user), port = String(c.port);
    const dsn = phpString('mysql:host=' + c.host + ';port=' + port + ';dbname=' + item.database);
    const pdo = prefix => ['$pdo = new PDO(' + dsn + ', ' + user + ', $password, [',
        '    ' + prefix + 'SSL_KEY => ' + cert + ',', '    ' + prefix + 'SSL_CERT => ' + cert + ',', '    ' + prefix + 'SSL_CA => ' + ca + ',',
        '    ' + prefix + 'SSL_VERIFY_SERVER_CERT => true,', ']);'].join('\n');
    return [
        { kind: 'mysqli', title: t('dbList.connect.mysqli'), code: ['$mysqli = mysqli_init();',
            '$mysqli->ssl_set(' + cert + ', ' + cert + ', ' + ca + ', null, null);',
            '$mysqli->options(MYSQLI_OPT_SSL_VERIFY_SERVER_CERT, true);',
            '$mysqli->real_connect(' + phpString(c.host) + ', ' + user + ', $password, ' + phpString(item.database) + ', ' + port + ', null, MYSQLI_CLIENT_SSL);'].join('\n') },
        { kind: 'pdo84', title: t('dbList.connect.pdo84'), code: pdo('Pdo\\Mysql::ATTR_') },
        { kind: 'pdo83', title: t('dbList.connect.pdo83'), code: pdo('PDO::MYSQL_ATTR_') }
    ];
}

/*
 * The password of one user, asked of the server when it is wanted: the confirmation (passkey or code) comes first, by
 * itself (panel.js), and the audit log says who looked. It stays on the page only while its window is open.
 */
async function revealPassword(button) {
    if (button.disabled) return;
    button.disabled = true;
    const d = await panelAnswer(panelPost('/mysql_user_password', { username: button.dataset.user, database: button.dataset.db }));
    button.disabled = false;
    if (d.success !== true) { panelSay('warning', panelError(d, t('common.unknown'))); return; }
    document.getElementById('revealDatabase').textContent = button.dataset.db;
    document.getElementById('revealUser').textContent = button.dataset.user;
    document.getElementById('revealPassword').textContent = d.password;
    const said = document.getElementById('revealSaid');
    said.textContent = '';
    bootstrap.Modal.getOrCreateInstance(document.getElementById('revealModal')).show();
}

function copyRevealed() {
    const code = document.getElementById('revealPassword'), said = document.getElementById('revealSaid');
    const byHand = () => {
        window.getSelection().selectAllChildren(code);
        said.className = 'small text-risk';
        said.textContent = t('newPassword.notCopied');
    };
    if (!navigator.clipboard || !window.isSecureContext) { byHand(); return; }
    navigator.clipboard.writeText(code.textContent).then(() => {
        said.className = 'small text-success';
        said.textContent = t('newPassword.copied');
    }, byHand);
}

document.getElementById('revealModal').addEventListener('hidden.bs.modal', () => {
    document.getElementById('revealPassword').textContent = '';
});

function openConnectModal(item) {
    if (!item) return;
    const state = certState(item), date = panelDate((item.cert || {}).until || '');
    document.getElementById('connectTitle').textContent = item.site
        ? t('dbList.connect.titleSite', { site: item.site, database: item.database }) : t('dbList.connect.titleNoSite', { user: item.user });
    document.getElementById('connectState').textContent = t('dbList.cert.long.' + state, { date: date });
    const site = !!(item.site && item.connect);
    document.getElementById('connectSite').classList.toggle('d-none', !site);
    document.getElementById('connectNoSite').classList.toggle('d-none', !!item.site);
    if (site) {
        document.getElementById('connectHost').textContent = item.connect.host;
        document.getElementById('connectPort').textContent = String(item.connect.port);
        document.getElementById('connectUser').textContent = item.user;
        document.getElementById('connectDatabase').textContent = item.database;
        document.getElementById('connectCertFile').textContent = item.connect.certFile;
        document.getElementById('connectCaFile').textContent = item.connect.caFile;
        const box = document.getElementById('connectCode');
        box.textContent = '';
        connectLines(item).forEach(block => {
            const head = panelEl('div', 'd-flex align-items-center flex-wrap gap-2 mt-3 mb-1');
            const title = panelEl('h4', 'h6 mb-0');
            panelIconText(title, 'fa-file-code', block.title);
            head.appendChild(title);
            const copy = panelEl('button', 'btn btn-outline-secondary btn-sm');
            copy.type = 'button';
            copy.dataset.action = 'copyConnect';
            copy.setAttribute('aria-label', t('dbList.connect.copyOf', { kind: block.title }));
            panelIconText(copy, 'fa-copy', t('dbList.connect.copy'));
            head.appendChild(copy);
            const said = panelEl('span', 'small');
            said.setAttribute('aria-live', 'polite');
            head.appendChild(said);
            const pre = panelEl('pre', 'connect-code mb-0');
            const code = panelEl('code', 'text-long', block.code);
            code.dataset.kind = block.kind;
            pre.appendChild(code);
            box.appendChild(head);
            box.appendChild(pre);
        });
    } else if (!item.site) {
        document.getElementById('connectNoSiteText').textContent = t(state === 'tls' ? 'dbList.connect.noSiteTls' : 'dbList.connect.noSite');
    }
    bootstrap.Modal.getOrCreateInstance(document.getElementById('connectModal')).show();
}

// The lines copied as they are shown; without the clipboard (refused, or an address that is not https) they are
// selected for a copy by hand, and that is said.
function copyConnect(button) {
    const head = button.parentElement, said = head.lastElementChild, code = head.nextElementSibling.firstElementChild;
    const title = head.firstElementChild.textContent;
    const byHand = () => {
        const range = document.createRange();
        range.selectNodeContents(code);
        const sel = window.getSelection();
        sel.removeAllRanges();
        sel.addRange(range);
        said.className = 'small text-risk';
        said.textContent = t('dbList.connect.copyFailed');
    };
    if (!navigator.clipboard || !window.isSecureContext) { byHand(); return; }
    navigator.clipboard.writeText(code.textContent).then(() => {
        said.className = 'small text-success';
        said.textContent = t('dbList.connect.copied', { kind: title });
    }, byHand);
}

// The site that uses the account (MYSQL-ACCOUNT-CERTS.md stage 2): its name, or "no site", and the button to change it.
function siteCell(item) {
    const shown = item.site ? escHtml(item.site) : '<span class="text-muted">' + escHtml(t('dbSite.none')) + '</span>';
    return '<span class="text-long">' + shown + '</span> <button type="button" class="btn btn-link btn-sm" data-action="changeSite" data-db="'
        + escHtml(item.database) + '" data-user="' + escHtml(item.user) + '" data-site="' + escHtml(item.site || '') + '" aria-label="'
        + escHtml(t('dbList.site.change', { user: item.user })) + '" title="' + escHtml(t('dbList.site.title')) + '"><i class="fas fa-pen" aria-hidden="true"></i></button>';
}

let siteData = { db: '', user: '', site: '' };

function openSiteModal(d) {
    siteData = { db: d.db, user: d.user, site: d.site || '' };
    document.getElementById('siteDb').textContent = d.db;
    document.getElementById('siteUser').textContent = d.user;
    databaseSiteOptions(document.getElementById('newSite'), siteData.site);
    new bootstrap.Modal(document.getElementById('siteModal')).show();
}

document.getElementById('confirmSite').addEventListener('click', async function () {
    const site = document.getElementById('newSite').value;
    const modal = bootstrap.Modal.getInstance(document.getElementById('siteModal'));
    if (site === siteData.site) { modal.hide(); return; }
    const r = await panelPost('/mysql_user_site', { username: siteData.user, database: siteData.db, site: site })
        .then(x => x.json()).catch(() => ({ success: false }));
    modal.hide();
    if (r.success) panelSay('success', r.message);
    else panelSay('danger', t('common.error', { message: panelError(r, t('common.unknown')) }));
    fetchData();
});

// From where a site's MySQL user may connect: this machine only, or from outside too (only the MySQL page's list).
function accessCell(item) {
    if (item.open === undefined) return '<span class="text-muted">' + escHtml(t('dbList.access.unknown')) + '</span>';
    const label = item.open ? t('dbList.access.open') : t('dbList.access.local');
    return '<button type="button" class="btn btn-sm ' + (item.open ? 'btn-outline-primary' : 'btn-outline-secondary') + '" role="switch" aria-checked="'
        + (item.open ? 'true' : 'false') + '" data-action="toggleRemote" data-db="' + escHtml(item.database) + '" data-user="' + escHtml(item.user)
        + '" data-open="' + (item.open ? '1' : '0') + '" aria-label="' + escHtml(t('dbList.access.switchLabel', { user: item.user })) + '">'
        + '<i class="fas ' + (item.open ? 'fa-globe' : 'fa-house') + ' me-1" aria-hidden="true"></i>' + escHtml(label) + '</button>';
}

async function toggleRemote(data) {
    const open = data.open !== '1';
    if (!await panelConfirmDanger(t(open ? 'dbList.access.confirmOpen' : 'dbList.access.confirmClose', { user: data.user }))) return;
    const r = await panelPost('/mysql_user_remote', { username: data.user, database: data.db, open: open })
        .then(x => x.json()).catch(() => ({ success: false }));
    if (r.success) panelSay('success', r.message);
    else panelSay('danger', panelError(r, t('common.unknown')));
    fetchData();
}

// MySQL's accounts made outside the panel that do not open only with a certificate of their own (MYSQL-ACCOUNT-CERTS.md
// 3.1): how many, said above the list with the way to the SSL page, where they are bound. Asked with the SSL page's own
// action (it needs the services' view): refused or not read, nothing is said.
async function loadHandNotice() {
    const box = document.getElementById('handNotice');
    const d = await panelAnswer(panelPost('/kafka_api', { action: 'mysql_hand_accounts' }));
    const list = d && d.success && Array.isArray(d.accounts) ? d.accounts : [];
    const open = list.filter(a => a && !a.bound && a.state !== 'own').length;
    if (open > 0) document.getElementById('handNoticeText').textContent = tn('dbList.hand.notice', open, { n: open });
    box.hidden = open === 0;
}

function fetchData() {
    panelList(fetch('/get_mysql_user_db_list')).then(data => {
        const tb = document.getElementById('mysqlUsersTable');
        if (panelRefused(data, tb)) return;
        tb.innerHTML = '';
        listItems = data;
        data.forEach((item, index) => {
            const row = document.createElement('tr');
            const descDisplay = item.description ? escHtml(item.description) : '<span class="text-muted">-</span>';
            row.innerHTML = '<td class="description-cell"><span class="description-text" title="' + escHtml(item.description || '') + '">' + descDisplay + '</span><button type="button" class="btn btn-link btn-sm edit-desc-btn" aria-label="' + escHtml(t('dbList.desc.title') + ': ' + item.database) + '" title="' + escHtml(t('dbList.desc.title')) + '" data-db="' + escHtml(item.database) + '" data-user="' + escHtml(item.user) + '" data-desc="' + escHtml(item.description || '') + '" data-action="editDescription"><i class="fas fa-pen" aria-hidden="true"></i></button></td><td class="text-long">' + escHtml(item.database) + '</td><td class="text-long">' + escHtml(item.user) + '</td><td>' + siteCell(item) + '</td><td>' + accessCell(item) + '</td><td>' + certCell(item, index) + '</td><td><a class="btn btn-sm btn-primary" href="' + escHtml('/change-mysql-password?user=' + encodeURIComponent(item.user) + '&db=' + encodeURIComponent(item.database)) + '" title="' + escHtml(t('dbList.changePassword')) + '" aria-label="' + escHtml(t('dbList.changePassword') + ': ' + item.user) + '"><i class="fas fa-key" aria-hidden="true"></i></a> <button type="button" class="btn btn-sm btn-outline-primary" data-action="revealPassword" data-db="' + escHtml(item.database) + '" data-user="' + escHtml(item.user) + '" title="' + escHtml(t('dbList.reveal')) + '" aria-label="' + escHtml(t('dbList.reveal') + ': ' + item.user) + '"><i class="fas fa-eye" aria-hidden="true"></i></button> <button type="button" class="btn btn-sm btn-danger" data-action="deleteDatabase" data-db="' + escHtml(item.database) + '" data-user="' + escHtml(item.user) + '" title="' + escHtml(t('common.delete')) + '" aria-label="' + escHtml(t('common.delete') + ': ' + item.database) + '"><i class="fas fa-trash" aria-hidden="true"></i></button></td>';
            tb.appendChild(row);
        });
    });
}

        // ---- Deletion of database and user: preview, confirmation, job ----
        let dbDel = null;
        let dbRequest = 0;
        let dbTimer = null;
        let dbWait = 0;
        function dbEl(id) { return document.getElementById(id); }
        function dbShow(id, si) { dbEl(id).classList.toggle('d-none', !si); }
        function dbStop() { if (dbTimer) { clearInterval(dbTimer); dbTimer = null; } }
        function dbError(msg) { dbEl('dbError').textContent = msg || ''; dbShow('dbError', !!msg); }
        function dbReady() {
            const b = dbEl('confirmDelete');
            const ready = !!(dbDel && dbDel.token) && dbWait <= 0
                && dbEl('dbTyped').value === dbDel.database;
            b.disabled = !ready;
            dbEl('dbButton').textContent = t('dbList.del.confirm')
                + (dbDel && dbDel.token && dbWait > 0 ? ' (' + dbWait + ')' : '');
        }
        function dbClock() {
            dbStop();
            const round = () => {
                const remaining = Math.max(0, Math.round((dbDel.expiresAt - Date.now()) / 1000));
                if (remaining <= 0) {
                    dbStop();
                    dbDel.token = '';
                    dbEl('dbExpiry').textContent = t('dbList.del.expired');
                } else {
                    dbEl('dbExpiry').textContent = t('dbList.del.validFor', { time: Math.floor(remaining / 60) + ':' + String(remaining % 60).padStart(2, '0') });
                }
                dbReady();
            };
            round();
            dbTimer = setInterval(() => { if (dbWait > 0) dbWait--; round(); }, 1000);
        }
        function dbAnswer(r) {
            return r.json().catch(() => ({ success: false, message: t('dbList.del.badResponse', { status: r.status }) }))
                .then(d => ({ statusCode: r.status, d: d }));
        }
        function openDeleteModal(db, user) {
            const myRequest = ++dbRequest;
            dbStop();
            dbDel = { database: db, user: user, token: '', passkey: null, expiresAt: 0 };
            dbWait = 5;
            dbEl('databaseToDelete').textContent = db;
            dbEl('dbTyped').value = '';
            dbEl('dbCopy').checked = true;
            dbEl('dbExpiry').textContent = '';
            dbError('');
            dbShow('dbLoading', true);
            dbShow('dbPreview', false);
            dbShow('dbResult', false);
            dbShow('confirmDelete', true);
            panelIconText(dbEl('dbClose'), 'fa-xmark', t('common.cancel'));
            dbReady();
            bootstrap.Modal.getOrCreateInstance(dbEl('deleteModal')).show();
            panelPost('/delete_mysql_user', { action: 'preview', database: db, username: user })
            .then(dbAnswer).then(({ statusCode: statusCode, d }) => {
                if (myRequest !== dbRequest) return;
                dbShow('dbLoading', false);
                if (!d.success) { dbError(panelError(d, t('dbList.del.errorCode', { code: statusCode }))); return; }
                dbDel.token = d.token;
                // With passkeys the deletion can also be confirmed with one of them
                dbDel.passkey = d.needsPasskey && d.passkey ? d.passkey : null;
                dbDel.expiresAt = Date.now() + d.expiresInSeconds * 1000;
                dbEl('dbNameToType').textContent = d.database;
                dbEl('dbItemDatabase').textContent = d.exists
                    ? tn('dbList.del.dbItem', d.tables, { name: d.database, size: d.size })
                    : t('dbList.del.dbGone', { name: d.database });
                const account = d.account || [];
                dbEl('dbItemUser').textContent = account.length
                    ? t('dbList.del.userItem', { name: account.join(', ') })
                    : t('dbList.del.userGone', { name: d.user });
                const otherDbs = d.otherDatabases || [];
                dbEl('dbOthers').textContent = otherDbs.length
                    ? t('dbList.del.otherGrants', { name: d.user, databases: otherDbs.join(', ') })
                    : '';
                dbShow('dbOthers', otherDbs.length > 0);
                dbShow('dbCopyBlock', !!d.exists);
                dbShow('dbPasskeyBlock', !!dbDel.passkey);
                dbShow('dbPreview', true);
                dbClock();
                dbEl('dbTyped').focus();
            }).catch(() => {
                if (myRequest !== dbRequest) return;
                dbShow('dbLoading', false);
                dbError(t('dbList.del.noAnswer'));
            });
        }
        dbEl('dbTyped').addEventListener('input', dbReady);
        dbEl('confirmDelete').addEventListener('click', async function() {
            if (this.disabled || !dbDel || !dbDel.token) return;
            const buttonEl = this;
            buttonEl.disabled = true;
            dbError('');
            const myRequest = dbRequest;
            let passkey = {};
            if (dbDel.passkey) {
                // The passkey signature: the server verifies it and binds it to this confirmation
                if (!window.PublicKeyCredential || !navigator.credentials) { dbError(t('login.passkey.unsupported')); dbReady(); return; }
                try {
                    const cred = await navigator.credentials.get(webauthnGetOptions(dbDel.passkey.options));
                    passkey = { passkeyRequest: dbDel.passkey.request, passkeyCredential: webauthnCredentialJson(cred) };
                } catch (err) {
                    dbError(err && err.name === 'NotAllowedError' ? t('login.cancelled') : t('common.error', { message: err.message }));
                    dbReady();
                    return;
                }
            }
            panelPost('/delete_mysql_user', Object.assign({ action: 'delete', database: dbDel.database, username: dbDel.user,
                token: dbDel.token, typed: dbEl('dbTyped').value, copy: dbEl('dbCopy').checked }, passkey))
            .then(dbAnswer).then(({ statusCode: statusCode, d }) => {
                // Started: it is followed even if in the meantime the dialog was closed.
                if (statusCode === 202 && d.job) { dbFollow(d, myRequest); return; }
                if (myRequest !== dbRequest) return;
                dbError(panelError(d, t('dbList.del.errorCode', { code: statusCode })));
                // The passkey request is valid once: after an error it starts again from the preview
                if (statusCode !== 400 || dbDel.passkey) {
                    // Confirmation consumed or rejected: start again from the preview.
                    dbDel.token = '';
                    dbStop();
                    dbEl('dbExpiry').textContent = t('dbList.del.restart');
                }
                dbReady();
            }).catch(() => {
                if (myRequest !== dbRequest) return;
                dbError(t('dbList.del.noAnswerReload'));
                dbDel.token = '';
                dbStop();
                dbReady();
            });
        });
        function dbFollow(jobInfo, myRequest) {
            // Is the dialog still the one of this deletion? If not, only the list is updated.
            const stillCurrent = () => myRequest === dbRequest;
            const outcome = dbEl('dbResult');
            if (stillCurrent()) {
                dbStop();
                dbShow('dbPreview', false);
                dbShow('confirmDelete', false);
                dbShow('dbResult', true);
                panelIconText(dbEl('dbClose'), 'fa-xmark', t('common.close'));
            }
            const showLine = l => {
                if (!stillCurrent()) return;
                outcome.className = 'alert text-long ' + (!l.finished ? 'alert-info' : l.succeeded ? 'alert-success' : 'alert-danger');
                outcome.textContent = '';
                if (l.finished) { outcome.textContent = l.message; return; }
                const round = document.createElement('span');
                round.className = 'spinner-border spinner-border-sm me-2';
                round.setAttribute('aria-hidden', 'true');
                outcome.appendChild(round);
                outcome.appendChild(document.createTextNode(t('dbList.del.running', { phase: l.phase })));
            };
            const askAgain = () => fetch('/delete_mysql_user?job=' + encodeURIComponent(jobInfo.job))
                .then(dbAnswer).then(({ d }) => {
                    if (!d.success) {
                        if (stillCurrent()) { outcome.className = 'alert alert-warning text-long'; outcome.textContent = panelError(d, t('dbList.del.cantFollow')); }
                        fetchData();
                        return;
                    }
                    showLine(d);
                    if (d.finished) fetchData(); else panelLater(askAgain, 1500);
                }).catch(() => panelLater(askAgain, 3000));
            showLine(jobInfo);
            // The following of the deletion is the page's, not the administrator's (panelLater, panel.js).
            if (jobInfo.finished) fetchData(); else panelLater(askAgain, 1000);
        }
        dbEl('deleteModal').addEventListener('hidden.bs.modal', () => {
            // Closed: the confirmation is no longer needed. A started job goes on and updates the list.
            dbStop();
            dbRequest++;
            if (dbDel) dbDel.token = '';
        });

        // The data come from the button's data-* attributes: inside an onclick the description
        // could close the JavaScript string.
        function openEditDescModal(d) {
            const db = d.db, user = d.user, currentDesc = d.desc || '';
            editDescData.db = db;
            editDescData.user = user;
            document.getElementById('editDescDb').textContent = db;
            document.getElementById('editDescUser').textContent = user;
            document.getElementById('newDescription').value = currentDesc;
            new bootstrap.Modal(document.getElementById('editDescModal')).show();
        }

        document.getElementById('confirmEditDesc').addEventListener('click', function() {
            const field = document.getElementById('newDescription'), newDesc = field.value;
            // The same rule as the server's, said by the browser by the field before anything is sent.
            if (!field.checkValidity()) { field.reportValidity(); return; }
            panelPost('/update_mysql_description', { database: editDescData.db, username: editDescData.user, description: newDesc })
            .then(r => r.json()).catch(() => ({ success: false })).then(data => {
                bootstrap.Modal.getInstance(document.getElementById('editDescModal')).hide();
                if (data.success) {
                    fetchData();
                } else {
                    panelSay('danger', t('common.error', { message: panelError(data, t('common.unknown')) }));
                }
            });
        });



        fetchData();
        loadHandNotice();
