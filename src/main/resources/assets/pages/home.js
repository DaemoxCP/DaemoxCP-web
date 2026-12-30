// A service's action (/services_action, ServiceAction): the token in the header (panelPost), the two numbers as the
// button has them; the answer's status decides (panelAnswer), what failed said as the server says it. The row's
// buttons wait for the answer: a second click is not a second restart.
async function serviceAction(service, action, button) {
    const row = button ? button.closest('tr') : null;
    const buttons = row ? Array.from(row.querySelectorAll('button')) : [];
    buttons.forEach(b => { b.disabled = true; });
    try {
        const d = await panelAnswer(panelPost('/services_action', { service: service, action: action }));
        panelSayResult(d.success === true, t('home.action.done'), t('common.error', { message: d.error || t('common.unknownErrorDot') }));
    } finally {
        buttons.forEach(b => { b.disabled = false; });
    }
    checkStatus();
    loadVersions(true);
}

// The status of each service: a read with a GET (/services_status), not a POST to /services_action, which
// changes services and asks for a recent confirmation. "Running" or "Stopped" only when the panel said so: a
// refusal (a session gone) or no answer is "Not known", never "Stopped".
function checkStatus() {
    [['1', 'nginx-status'], ['2', 'php-status'], ['3', 'mysql-status']].forEach(async function (pair) {
        const d = await panelAnswer(fetch('/services_status?service=' + pair[0]));
        const known = d.success === true && typeof d.running === 'boolean';
        const badge = document.getElementById(pair[1]);
        badge.textContent = !known ? t('home.status.unknown') : d.running ? t('home.status.running') : t('home.status.stopped');
        badge.className = 'badge ' + (!known ? 'bg-secondary' : d.running ? 'bg-success' : 'bg-danger');
        if (!known) panelRefusedOnce(d);
    });
}

// The connectors stopped for some minutes: how many, with a link to the page that says why. A count that did not come
// leaves the notice as it is.
function showConnectorsAlert(n) {
    if (typeof n !== 'number' || !panelHas('kafka')) return;
    if (n > 0) document.getElementById('connectorsAlertTitle').textContent = tn('home.connectors.title', n);
    document.getElementById('connectorsAlert').classList.toggle('start-hidden', n === 0);
}

// What somebody changed by hand in the server's files (HandPlaces): for who may see the Server page.
async function showByHand() {
    const r = await sysApi('hand_status'), open = r && r.success && r.items ? r.items.filter(e => !e.kept).length : 0;
    if (open) document.getElementById('byHandAlertTitle').textContent = tn('home.byHand', open);
    document.getElementById('byHandAlert').classList.toggle('start-hidden', !open);
}

// The panel opened with a name that is not its own: said here, put right on the Server page.
function showNameAlert(name) {
    if (typeof name !== 'string') return;
    if (name) document.getElementById('nameAlertTitle').textContent = t('home.panelName.title', { name: name });
    document.getElementById('nameAlert').classList.toggle('start-hidden', !name);
}

// The counts (/stats): read in the pages' shape; an answer that is not one leaves them "Not known", never a number.
async function loadStats() {
    const data = await panelAnswer(fetch('/stats'));
    if (data.success !== true) {
        ['dbCount', 'userCount', 'vhostCount'].forEach(id => { document.getElementById(id).textContent = t('home.status.unknown'); });
        panelRefusedOnce(data);
        return;
    }
    showConnectorsAlert(data.connectorsStopped);
    showNameAlert(data.openedAs);
    // Services installation status
    const services = data.services || {};
    const notInstalled = [];

    // Show/hide MySQL section based on installation. A count the server could not read comes as null: "-", never 0.
    if (services.mysql) {
        document.getElementById('dbCount').textContent = t('home.total', { n: shownCount(data.mysqlDatabases) });
        document.getElementById('userCount').textContent = t('home.total', { n: shownCount(data.mysqlUsers) });
    } else {
        document.getElementById('dbCount').textContent = t('home.notInstalled');
        document.getElementById('userCount').textContent = t('home.notInstalled');
        notInstalled.push('<li>MySQL</li>');
    }

    // NGINX check
    if (!services.nginx) {
        notInstalled.push('<li>Nginx, PHP</li>');
        document.getElementById('vhostCount').textContent = t('home.notInstalled');
    } else {
        document.getElementById('vhostCount').textContent = t('home.total', { n: shownCount(data.vhosts) });
    }

    // Show not installed section if needed
    if (notInstalled.length > 0) {
        document.getElementById('notInstalledSection').style.display = 'block';
        document.getElementById('notInstalledList').innerHTML = notInstalled.join('');
    } else {
        document.getElementById('notInstalledSection').style.display = 'none';
    }
}

checkStatus();
loadStats();


    // ---------- software versions (SoftwareVersions on the server) ----------
    function versionCell(cellEl, v) {
        cellEl.textContent = '';
        if (!v || !v.installed) {
            const n = document.createElement('span');
            n.className = 'text-muted';
            n.textContent = t('home.ver.notInstalled');
            cellEl.appendChild(n);
            return;
        }
        const rowEl = document.createElement('div');
        const num = document.createElement('strong');
        num.textContent = v.version || t('home.ver.notRead');
        if (v.source) num.title = t('home.ver.readWith', { source: v.source });
        rowEl.appendChild(num);
        if (v.running) {
            const e = document.createElement('span');
            e.className = 'small text-muted ms-1';
            e.textContent = t('home.ver.running');
            rowEl.appendChild(e);
        }
        if (v.restart) {
            // Red and said in words, not by the colour alone: a restart is an emergency (18/12/2026).
            const b = document.createElement('span');
            b.className = 'badge bg-danger ms-1';
            const i = document.createElement('i');
            i.className = 'fas fa-triangle-exclamation me-1';
            i.setAttribute('aria-hidden', 'true');
            b.append(i, document.createTextNode(t('home.ver.restartNeeded')));
            rowEl.appendChild(b);
        }
        cellEl.appendChild(rowEl);
        [[v.detail, 'small text-muted'], [v.package ? t('home.ver.package', { pkg: v.package }) : '', 'small text-muted'],
         [v.restartNote, 'small text-risk fw-semibold'], [v.warning, 'small text-risk']].forEach(([textValue, cssClass]) => {
            if (!textValue) return;
            const d = document.createElement('div');
            d.className = cssClass;
            d.textContent = textValue;
            cellEl.appendChild(d);
        });
        if (v.restart) {
            const how = restartControl(v);
            if (how) { how.classList.add('mt-1'); cellEl.appendChild(how); }
        }
    }

    /**
     * The red button that restarts a program now (the Home's own service action, action 2), or the red link to the
     * page where it is done (the server's reboot); null for a program the panel cannot restart from here.
     */
    function restartControl(v) {
        if (Number.isInteger(v.restartWith)) {
            const b = document.createElement('button');
            b.type = 'button';
            b.className = 'btn btn-danger btn-sm restart-now';
            const i = document.createElement('i');
            i.className = 'fas fa-rotate-right me-1';
            i.setAttribute('aria-hidden', 'true');
            b.append(i, document.createTextNode(t('home.ver.restartNow', { name: v.name })));
            b.addEventListener('click', () => serviceAction(v.restartWith, 2, b));
            return b;
        }
        if (v.restartWhere) {
            const a = document.createElement('a');
            a.href = v.restartWhere;
            a.className = 'btn btn-danger btn-sm restart-now';
            const i = document.createElement('i');
            i.className = 'fas fa-power-off me-1';
            i.setAttribute('aria-hidden', 'true');
            a.append(i, document.createTextNode(t('home.ver.restartWhere')));
            return a;
        }
        return null;
    }

    /** The emergency at the top of the page: every program to restart, with its note and its red button. */
    function showRestartAlert(list) {
        const box = document.getElementById('restartAlert');
        const ul = document.getElementById('restartAlertList');
        if (!box || !ul) return;
        ul.textContent = '';
        list.forEach(v => {
            const li = document.createElement('li');
            li.className = 'mb-2';
            const name = document.createElement('strong');
            name.textContent = v.name;
            li.appendChild(name);
            if (v.restartNote) li.appendChild(document.createTextNode(': ' + v.restartNote));
            const how = restartControl(v);
            if (how) { li.appendChild(document.createElement('br')); how.classList.remove('btn-sm'); how.classList.add('mt-1'); li.appendChild(how); }
            ul.appendChild(li);
        });
        box.style.display = list.length ? 'block' : 'none';
    }

    async function loadVersions(fresh) {
        const stateValue = document.getElementById('versionsStatus');
        const btn = document.getElementById('versionsReload');
        btn.disabled = true;
        stateValue.textContent = t('home.services.reading');
        try {
            const d = await sysApi('versions', { fresh: !!fresh });
            if (!d.success) {
                // Red and as an alert (r9), in the status line: the next reading puts the line back.
                const said = document.createElement('span');
                said.className = 'text-danger';
                said.setAttribute('role', 'alert');
                said.textContent = t('home.ver.readError', { error: d.error || t('common.unknownError') });
                stateValue.replaceChildren(said);
                return;
            }
            Object.keys(d.services).forEach(k => {
                const cellEl = document.getElementById('ver-' + k);
                if (cellEl) versionCell(cellEl, d.services[k]);
            });
            const bodyPart = document.getElementById('otherSoftwareRows');
            bodyPart.textContent = '';
            d.other.forEach(v => {
                const tr = document.createElement('tr');
                const itemName = document.createElement('td');
                itemName.setAttribute('data-label', t('home.col.software'));
                const strongEl = document.createElement('strong');
                strongEl.textContent = v.name;
                itemName.appendChild(strongEl);
                const roleCell = document.createElement('td');
                roleCell.setAttribute('data-label', t('home.col.purpose'));
                roleCell.textContent = v.role;
                const ver = document.createElement('td');
                ver.setAttribute('data-label', t('home.col.version'));
                versionCell(ver, v);
                tr.append(itemName, roleCell, ver);
                bodyPart.appendChild(tr);
            });
            const restartList = Object.values(d.services).concat(d.other).filter(v => v.restart);
            const toRestart = restartList.length;
            showRestartAlert(restartList);
            stateValue.textContent = t('home.ver.readAt', { time: d.readAt.substring(11, 19) })
                + (toRestart > 0 ? ' ' + tn('home.ver.toRestart', toRestart) : '');
            if (d.branch) {
                stateValue.appendChild(document.createTextNode(' ' + t('home.ver.branch') + ' '));
                const a = document.createElement('a');
                a.href = '/updates#branch';
                a.textContent = d.branch === 'mixed' ? t('home.ver.branch.mixed') : d.branch === 'none' ? t('home.ver.branch.none') : d.branch;
                stateValue.appendChild(a);
                stateValue.appendChild(document.createTextNode('.'));
            }
        } catch (e) {
            stateValue.textContent = t('home.ver.noAnswer');
        } finally {
            btn.disabled = false;
        }
    }
    loadVersions(false);

// The signed-in administrator's ways to sign in (/api/account): what keeps a way from working, each with the page where
// it is fixed. Only what the answer says: a refused or failed answer shows nothing (the other parts of the page say a
// session gone). The addresses are text, never HTML.
async function checkSignIn() {
    const d = await panelAnswer(fetch('/api/account'));
    if (d.success !== true || !Array.isArray(d.passkeys)) return;
    const items = [];
    if (!d.email) items.push(['home.signIn.noEmail', '/account', 'home.signIn.toAccount']);
    if (d.smtpConfigured === false && d.canSetSmtp) items.push(['home.signIn.noSmtp', '/settings', 'home.signIn.toSettings']);
    else if (d.smtpConfigured === false) items.push(['home.signIn.noSmtp', null, null]);
    if (!d.passkeys.length) items.push(['home.signIn.noPasskey', '/account', 'home.signIn.toAccount']);
    else if (d.address && !d.passkeys.some(p => p.rp_id === d.address)) {
        // Every passkey made for a known address: those addresses, each named once (two passkeys can share one). One
        // of before among them (its address not recorded): that one is said, as no address can be named for it.
        const others = [...new Set(d.passkeys.map(p => p.rp_id).filter(a => a))];
        items.push(d.passkeys.every(p => p.rp_id)
            ? [t('home.signIn.otherAddress', { addresses: others.join(', ') }), '/account', 'home.signIn.toAccount', true]
            : ['home.signIn.oldPasskeys', '/account', 'home.signIn.toAccount']);
    }
    const list = document.getElementById('signInAlertList');
    list.replaceChildren();
    items.forEach(([text, href, link, ready]) => {
        const li = document.createElement('li');
        li.appendChild(document.createTextNode((ready ? text : t(text)) + (href ? ' ' : '')));
        if (href) {
            const a = document.createElement('a');
            a.href = href;
            a.className = 'alert-link';
            a.textContent = t(link);
            li.appendChild(a);
        }
        list.appendChild(li);
    });
    document.getElementById('signInAlert').classList.toggle('start-hidden', items.length === 0);
}
checkSignIn();
showByHand();

// The buttons (data-action, panel.js): the functions they call, with what their data- attributes carry.
panelActions({
    loadVersions: function (event, el) { loadVersions(el.dataset.fresh === 'true'); },
    serviceAction: function (event, el) { serviceAction(Number(el.dataset.service), Number(el.dataset.op), el); }
});
