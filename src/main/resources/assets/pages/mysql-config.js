let csrfToken = document.getElementById('csrf_token').value;
let mycnfEditor;
let currentRestoreFile = null;
let kafkaProtectedParams = ['binlog_format', 'binlog_row_image', 'log_bin', 'server_id', 'sync_binlog'];
let kafkaConfig = {};
let selectedProcesses = new Set();


    // Whether my.cnf's editor and the quick settings hold what the server read: a refused reading leaves them unread, so
    // Save never writes an empty my.cnf or the page's example values over the real ones (until 18/12/2026 it could).
    let mycnfRead = false, paramsRead = false;

    // API Helper: a change goes with the session's token in the X-CSRF-Token header, never in the body
    // (PAGES-SHAPE.md); a refusal is {"success": false, "error": text}, said on the page as its message.
    async function apiCall(endpoint, method = 'GET', body = null) {
        try {
            const opts = { method, headers: { 'Content-Type': 'application/json' }, credentials: 'same-origin' };
            if (body) { opts.headers['X-CSRF-Token'] = csrfToken; opts.body = JSON.stringify(body); }
            const r = await fetch(endpoint, opts);
            if (!r.ok) {
                // The server's reason is in the body (a refused value, a missing permission): it reaches
                // the page, instead of a bare status.
                console.error('API Error:', r.status, endpoint);
                const err = await r.json().catch(() => ({}));
                return { success: false, message: err.error || err.message || ('HTTP ' + r.status), error: err.error || err.message || '' };
            }
            return await r.json();
        } catch (e) {
            console.error('API Exception:', e, endpoint);
            return { success: false, message: e.message };
        }
    }

    // Initialize CodeMirror editor
    function initEditor() {
        // screenReaderLabel: the name a screen reader says for the editor's own field, the one that takes the keys: the
        // file's, as the page writes it above the editor.
        mycnfEditor = CodeMirror.fromTextArea(document.getElementById('mycnfEditor'), {
            mode: 'properties', theme: 'dracula', lineNumbers: true, lineWrapping: true,
            screenReaderLabel: document.getElementById('mycnfTitle').textContent.trim()
        });
        // Highlight protected Kafka lines
        mycnfEditor.on('change', highlightProtectedLines);
    }

    function highlightProtectedLines() {
        const content = mycnfEditor.getValue();
        const lines = content.split('\n');
        mycnfEditor.getAllMarks().forEach(m => m.clear());
        lines.forEach((line, i) => {
            kafkaProtectedParams.forEach(param => {
                if (line.trim().startsWith(param + ' ') || line.trim().startsWith(param + '=')) {
                    if (kafkaConfig[param] && kafkaConfig[param].ok) {
                        mycnfEditor.markText({line: i, ch: 0}, {line: i, ch: line.length}, {className: 'protected-line'});
                    }
                }
            });
        });
    }

    // Load MySQL Info
    async function loadMysqlInfo() {
        const data = await apiCall('/mysql_config_api?action=info');
        if (panelRefused(data)) return;
        if (data.success) {
            document.getElementById('mysqlVersion').textContent = data.version || '-';
            document.getElementById('mysqlStatus').textContent = data.running ? t('mysqlConf.running') : t('mysqlConf.stopped');
            document.getElementById('mysqlStatus').className = 'badge ' + (data.running ? 'bg-success' : 'bg-danger');
            document.getElementById('mysqlUptime').textContent = data.uptime || '-';
            document.getElementById('mysqlConnections').textContent = (data.connections || '0') + '/' + (data.max_connections || '?');

            // Bind address / Remote connections
            const bindAddr = data.bind_address || '127.0.0.1';
            // Server text: escaped, here and below (security review 01/12/2026).
            // 0.0.0.0 (written until 26/11/2026) is IPv4 only: "Only this machine" and back writes "*", both families.
            document.getElementById('bindAddressInfo').innerHTML = 'bind-address: <code>' + escHtml(bindAddr) + '</code>'
                + (bindAddr === '0.0.0.0' ? ' ' + escHtml(t('mysqlConf.remote.ipv4Only')) : '');
        }
    }

    // Who reaches MySQL from outside: the three choices, as the panel says they are now.
    let remoteMode = null;
    function showRemoteMode(mode) {
        remoteMode = mode;
        for (const r of document.querySelectorAll('input[name="remoteAccess"]')) r.checked = r.value === mode;
    }

    // What protects a connection from outside (the MySQL TLS page's choices), with a warning where it is weak.
    function renderProtection(d) {
        const box = document.getElementById('remoteProtection');
        if (d.mode === 'local' || typeof d.tlsRequired !== 'boolean') { box.hidden = true; return; }
        const warnings = [];
        if (!d.tlsRequired) warnings.push(t('mysqlConf.remote.warnClearText'));
        if (d.mode === 'everyone' && !d.clientCertRequired) warnings.push(t('mysqlConf.remote.warnPasswordOnly'));
        box.className = 'alert py-2 small ' + (warnings.length ? 'alert-warning' : 'alert-info');
        const icon = document.createElement('i');
        icon.className = 'fas ' + (warnings.length ? 'fa-lock-open' : 'fa-lock') + ' me-1';
        icon.setAttribute('aria-hidden', 'true');
        const p = document.createElement('p');
        p.className = 'mb-1';
        p.append(icon, document.createTextNode(t('mysqlConf.remote.protection', {
            tls: t(d.tlsRequired ? 'mysqlConf.remote.tlsRequired' : 'mysqlConf.remote.tlsOptional'),
            cert: t(d.clientCertRequired ? 'mysqlConf.remote.certRequired' : 'mysqlConf.remote.certNotRequired') })));
        box.replaceChildren(p);
        for (const w of warnings) {
            const q = document.createElement('p');
            q.className = 'mb-1';
            q.textContent = w;
            box.appendChild(q);
        }
        const a = document.createElement('a');
        a.href = '/mysql_ssl';
        a.textContent = t('mysqlConf.remote.tlsPage');
        box.appendChild(a);
        box.hidden = false;
    }

    // The addresses MySQL accepts from outside (MysqlClients): the list, its status line, add and remove.
    function renderClients(d) {
        const body = document.getElementById('clientsBody');
        body.replaceChildren();
        const clients = d.clients || [];
        if (!clients.length) {
            const tr = document.createElement('tr'), td = document.createElement('td');
            td.colSpan = 3; td.className = 'text-muted'; td.textContent = t('mysqlConf.clients.empty');
            tr.appendChild(td); body.appendChild(tr);
        }
        for (const c of clients) {
            const tr = document.createElement('tr');
            const a = document.createElement('td'), code = document.createElement('code');
            code.textContent = c.address; a.appendChild(code);
            // A name: the addresses that get in for it now, or that its last check found none.
            if (c.name) {
                const n = document.createElement('div');
                n.className = 'small text-muted';
                const resolved = c.resolved || [];
                const said = c.failing ? (resolved.length ? t('mysqlConf.clients.notResolved', { addresses: resolved.join(', ') })
                        : t('mysqlConf.clients.noAddress'))
                    : resolved.length ? t('mysqlConf.clients.resolves', { addresses: resolved.join(', ') }) : t('mysqlConf.clients.noAddress');
                if (c.failing || !resolved.length) {
                    const w = document.createElement('i');
                    w.className = 'fas fa-triangle-exclamation me-1';
                    w.setAttribute('aria-hidden', 'true');
                    n.appendChild(w);
                }
                n.appendChild(document.createTextNode(said));
                a.appendChild(n);
            }
            const l = document.createElement('td'); l.textContent = c.label || '';
            const x = document.createElement('td'); x.className = 'text-end';
            const btn = document.createElement('button');
            btn.type = 'button'; btn.className = 'btn btn-sm btn-outline-danger';
            btn.dataset.address = c.address;
            btn.setAttribute('aria-label', t('mysqlConf.clients.removeOne', { address: c.address }));
            const icon = document.createElement('i'); icon.className = 'fas fa-trash me-1'; icon.setAttribute('aria-hidden', 'true');
            btn.append(icon, document.createTextNode(t('mysqlConf.clients.remove')));
            x.appendChild(btn);
            tr.append(a, l, x); body.appendChild(tr);
        }
        const st = document.getElementById('clientsStatus');
        const mode = d.mode || (d.remote ? 'list' : 'local');
        const open = mode === 'list' && clients.length > 0;
        st.className = 'alert py-2 small ' + (mode === 'local' ? 'alert-secondary' : mode === 'everyone' ? 'alert-warning'
            : open ? 'alert-info' : 'alert-warning');
        st.textContent = mode === 'local' ? t('mysqlConf.clients.statusOff')
            : mode === 'everyone' ? t('mysqlConf.clients.statusEveryone', { port: d.port })
            : open ? t('mysqlConf.clients.statusOpen', { n: clients.length, port: d.port }) : t('mysqlConf.clients.statusEmpty');
        showRemoteMode(mode);
        renderProtection(Object.assign({}, d, { mode }));
    }

    async function loadClients() {
        const d = await apiCall('/mysql_config_api?action=remote_clients');
        if (!panelRefused(d)) renderClients(d);
    }

    function clientError(msg) {
        const e = document.getElementById('clientError');
        e.textContent = msg || '';
        e.classList.toggle('d-none', !msg);
        document.getElementById('clientAddress').setAttribute('aria-invalid', msg ? 'true' : 'false');
    }

    async function addClient(ev) {
        ev.preventDefault();
        const address = document.getElementById('clientAddress').value, label = document.getElementById('clientLabel').value;
        if (!address) { clientError(t('mysqlConf.clients.err.empty')); return; }
        const d = await apiCall('/mysql_config_api', 'POST', { action: 'add_remote_client', address, label });
        if (d.success) {
            clientError('');
            document.getElementById('clientAddress').value = '';
            document.getElementById('clientLabel').value = '';
            panelSay('success', t('mysqlConf.clients.added', { address: d.address || address }));
        } else clientError(d.message || t('common.unknown'));
        if (d.clients) renderClients(d);
    }

    async function removeClient(address) {
        if (!await panelConfirmDanger(t('mysqlConf.clients.confirmRemove', { address }))) return;
        const d = await apiCall('/mysql_config_api', 'POST', { action: 'remove_remote_client', address });
        panelSayResult(d.success, t('mysqlConf.clients.removed', { address }), t('common.error', { message: d.message }));
        if (d.clients) renderClients(d);
    }

    // Load Kafka compatibility
    async function loadKafkaCompat() {
        const data = await apiCall('/mysql_config_api?action=kafka_check');
        if (panelRefused(data)) return;
        if (data.success) {
            kafkaConfig = data.params || {};
            const alert = document.getElementById('kafkaCompatAlert');
            const row = document.getElementById('kafkaParamsRow');
            const allOk = document.getElementById('kafkaAllOk');
            let allGood = true;
            let html = '';

            const paramLabels = {
                'binlog_format': { label: 'Binlog Format', required: 'ROW' },
                'binlog_row_image': { label: 'Binlog Row Image', required: 'FULL' },
                'log_bin': { label: 'Binary Logging', required: 'ON' },
                'server_id': { label: 'Server ID', required: '> 0' },
                'sync_binlog': { label: 'Sync Binlog', required: '1' }
            };

            for (const [param, info] of Object.entries(paramLabels)) {
                const status = kafkaConfig[param] || { ok: false, value: 'N/A' };
                if (!status.ok) allGood = false;
                html += '<div class="col-md-3 mb-3">';
                html += '<div class="card ' + (status.ok ? 'kafka-protected' : 'kafka-critical') + '">';
                html += '<div class="card-body text-center">';
                html += '<h3 class="h6"><i class="fas fa-sliders me-2" aria-hidden="true"></i>' + info.label + '</h3>';
                html += '<p class="mb-1"><code>' + escHtml(status.value) + '</code></p>';
                html += '<small class="text-muted">' + escHtml(t('mysqlConf.required', { value: info.required })) + '</small><br>';
                if (status.ok) {
                    html += '<span class="badge bg-success mt-2"><i class="fas fa-lock me-1" aria-hidden="true"></i>' + t('mysqlConf.protected') + '</span>';
                } else {
                    html += '<button class="btn btn-sm btn-danger mt-2 fix-kafka-btn" data-param="' + param + '"><i class="fas fa-wrench me-1" aria-hidden="true"></i>Fix</button>';
                }
                html += '</div></div></div>';
            }
            row.innerHTML = html;

            if (allGood) {
                allOk.classList.remove('d-none');
                alert.classList.add('d-none');
            } else {
                allOk.classList.add('d-none');
                alert.classList.remove('d-none');
                document.getElementById('kafkaCompatMessage').innerHTML = '<span class="text-danger">' + t('mysqlConf.kafka.someWrong') + '</span> <button class="btn btn-sm btn-success ms-2" id="btnFixAllKafka"><i class="fas fa-magic me-1" aria-hidden="true"></i>' + t('mysqlConf.kafka.fixAll') + '</button>';
            }

            // Attach fix button handlers
            document.querySelectorAll('.fix-kafka-btn').forEach(btn => {
                btn.addEventListener('click', () => showFixKafkaModal([btn.dataset.param]));
            });
            const fixAllBtn = document.getElementById('btnFixAllKafka');
            if (fixAllBtn) {
                fixAllBtn.addEventListener('click', () => {
                    const paramsToFix = Object.entries(kafkaConfig).filter(([k, v]) => !v.ok).map(([k]) => k);
                    showFixKafkaModal(paramsToFix);
                });
            }
        }
    }

    function showFixKafkaModal(params) {
        const list = document.getElementById('kafkaFixList');
        const fixes = {
            'binlog_format': 'binlog_format = ROW',
            'binlog_row_image': 'binlog_row_image = FULL',
            'log_bin': 'log_bin = ON',
            'server_id': 'server_id = 1'
        };
        list.innerHTML = params.map(p => '<li><code>' + fixes[p] + '</code></li>').join('');
        document.getElementById('confirmFixKafka').dataset.params = params.join(',');
        new bootstrap.Modal(document.getElementById('fixKafkaModal')).show();
    }

    // Load Quick Params
    async function loadQuickParams() {
        paramsRead = false;
        const data = await apiCall('/mysql_config_api?action=get_params');
        if (panelRefused(data)) return;
        if (data.params) {
            document.querySelectorAll('.mysql-param').forEach(el => {
                const param = el.dataset.param;
                if (data.params[param] !== undefined) {
                    el.value = data.params[param];
                }
            });
            paramsRead = true;
        }
    }

    // Load my.cnf content
    async function loadMycnf() {
        mycnfRead = false;
        const data = await apiCall('/mysql_config_api?action=get_mycnf');
        if (panelRefused(data) || !mycnfEditor) return;
        mycnfEditor.setValue(data.content || '');
        setTimeout(highlightProtectedLines, 100);
        mycnfRead = true;
    }

    // Load Variables
    async function loadVariables() {
        const data = await apiCall('/mysql_config_api?action=variables');
        if (panelRefused(data, document.getElementById('variablesContent'))) return;
        if (data.variables) {
            renderVariables(data.variables);
            document.getElementById('variablesCount').textContent = Object.keys(data.variables).length;
        }
    }

    function renderVariables(variables) {
        const filter = document.getElementById('variablesFilter').value.toLowerCase();
        const category = document.getElementById('variablesCategory').value;
        let html = '';
        for (const [name, value] of Object.entries(variables)) {
            if (filter && !name.toLowerCase().includes(filter) && !String(value).toLowerCase().includes(filter)) continue;
            if (category !== 'all') {
                if (category === 'innodb' && !name.startsWith('innodb')) continue;
                if (category === 'binlog' && !name.includes('binlog') && !name.includes('log_bin')) continue;
                if (category === 'max' && !name.startsWith('max_')) continue;
                if (category === 'character' && !name.includes('character') && !name.includes('collation')) continue;
            }
            const isKafkaProtected = kafkaProtectedParams.includes(name) && kafkaConfig[name] && kafkaConfig[name].ok;
            html += '<div class="variable-row' + (isKafkaProtected ? ' kafka-protected' : '') + '">';
            html += '<span class="variable-name">' + escHtml(name) + '</span>';
            if (isKafkaProtected) html += ' <i class="fas fa-lock text-success" aria-hidden="true" title="' + escHtml(t('mysqlConf.kafka.protectedTitle')) + '"></i>';
            html += '<span class="variable-value float-end">' + escHtml(value) + '</span>';
            html += '</div>';
        }
        document.getElementById('variablesContent').innerHTML = html || '<div class="text-center py-3">' + t('mysqlConf.noVars') + '</div>';
    }

    // Load Status
    async function loadStatus() {
        const data = await apiCall('/mysql_config_api?action=status');
        if (panelRefused(data, document.getElementById('statusContent'))) return;
        if (data.status) {
            renderStatusSummary(data.status);
            renderStatus(data.status);
        }
    }

    // A status value MySQL gave is its digits; one it did not give is "-", never 0 (MAIL-PARITY.md stage 6): until
    // 18/12/2026 a status not read showed 0 threads, 0 queries and 0 slow queries.
    function statusNumber(v) {
        return /^[0-9]{1,20}$/.test(String(v)) ? Number(v) : null;
    }

    function renderStatusSummary(status) {
        const summary = document.getElementById('statusSummary');
        const n = name => statusNumber(status[name]);
        const shown = v => v === null ? '-' : String(v);
        const queries = n('Queries'), uptime = n('Uptime');
        const qps = queries === null || uptime === null ? null : Math.round(queries / Math.max(1, uptime));
        const bytes = v => v === null ? '-' : formatBytes(v);
        summary.innerHTML = `
            <div class="col-md-2"><div class="stat-box"><p class="h3">${escHtml(shown(n('Threads_connected')))}</p><small>Threads Connected</small></div></div>
            <div class="col-md-2"><div class="stat-box"><p class="h3">${escHtml(shown(n('Threads_running')))}</p><small>Threads Running</small></div></div>
            <div class="col-md-2"><div class="stat-box"><p class="h3">${escHtml(shown(qps))}</p><small>Queries/sec</small></div></div>
            <div class="col-md-2"><div class="stat-box"><p class="h3">${escHtml(bytes(n('Bytes_received')))}</p><small>Bytes Received</small></div></div>
            <div class="col-md-2"><div class="stat-box"><p class="h3">${escHtml(bytes(n('Bytes_sent')))}</p><small>Bytes Sent</small></div></div>
            <div class="col-md-2"><div class="stat-box"><p class="h3">${escHtml(shown(n('Slow_queries')))}</p><small>Slow Queries</small></div></div>
        `;
    }

    function renderStatus(status) {
        const filter = document.getElementById('statusFilter').value.toLowerCase();
        let html = '';
        for (const [name, value] of Object.entries(status)) {
            if (filter && !name.toLowerCase().includes(filter)) continue;
            html += '<div class="variable-row">';
            html += '<span class="variable-name">' + escHtml(name) + '</span>';
            html += '<span class="variable-value float-end">' + escHtml(value) + '</span>';
            html += '</div>';
        }
        document.getElementById('statusContent').innerHTML = html || '<div class="text-center py-3">' + t('mysqlConf.noStatus') + '</div>';
    }

    function formatBytes(bytes) {
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024*1024) return (bytes/1024).toFixed(1) + ' KB';
        if (bytes < 1024*1024*1024) return (bytes/1024/1024).toFixed(1) + ' MB';
        return (bytes/1024/1024/1024).toFixed(2) + ' GB';
    }

    // Load Processes
    async function loadProcesses() {
        const data = await apiCall('/mysql_config_api?action=processlist');
        if (panelRefused(data, document.getElementById('processesTableBody'))) return;
        if (data.processes) {
            renderProcesses(data.processes);
        }
    }

    function renderProcesses(processes) {
        const tbody = document.getElementById('processesTableBody');
        if (!processes.length) {
            tbody.innerHTML = '<tr><td colspan="9" class="text-center">' + t('mysqlConf.noProcesses') + '</td></tr>';
            return;
        }
        // Every field is another MySQL session's, a site's included: its statement text, user, host and database are
        // whatever its client sent. Escaped like any text (security review 01/12/2026, F54).
        const text = v => escHtml(v == null || v === '' ? '-' : String(v));
        tbody.innerHTML = processes.map(p => {
            const info = p.Info == null ? '' : String(p.Info);
            return `
            <tr class="process-row">
                <td><input type="checkbox" class="process-check" data-id="${escHtml(String(p.Id))}" aria-label="${escHtml(String(p.Id))}"></td>
                <td>${text(p.Id)}</td>
                <td>${text(p.User)}</td>
                <td>${text(p.Host)}</td>
                <td>${text(p.db)}</td>
                <td>${text(p.Command)}</td>
                <td>${text(p.Time)}s</td>
                <td>${text(p.State)}</td>
                <td><small>${text(info.substring(0, 50))}${info.length > 50 ? '...' : ''}</small></td>
            </tr>`;
        }).join('');

        // Attach checkbox handlers
        document.querySelectorAll('.process-check').forEach(cb => {
            cb.addEventListener('change', () => {
                if (cb.checked) selectedProcesses.add(cb.dataset.id);
                else selectedProcesses.delete(cb.dataset.id);
                document.getElementById('btnKillSelected').disabled = selectedProcesses.size === 0;
            });
        });
    }

    // Load Slow Query Log
    async function loadSlowLog() {
        const lines = document.getElementById('slowLogLines').value;
        const data = await apiCall('/mysql_config_api?action=slow_log&lines=' + lines);
        document.getElementById('slowLogContent').textContent = data.success ? (data.content || t('mysqlConf.emptyLog')) : t('common.error', { message: data.message });
        if (data.path) document.getElementById('slowLogPath').textContent = data.path;
    }

    // Load Security Check
    async function loadSecurityCheck() {
        const data = await apiCall('/mysql_config_api?action=security_check');
        if (panelRefused(data, document.getElementById('securityContent'))) return;
        if (data.checks) {
            let html = '';
            data.checks.forEach(check => {
                const badgeClass = check.severity === 'critical' ? 'bg-danger' : check.severity === 'warning' ? 'bg-warning text-dark' : 'bg-info';
                html += '<div class="alert alert-' + (check.ok ? 'success' : (check.severity === 'critical' ? 'danger' : 'warning')) + ' d-flex align-items-center">';
                html += '<i class="fas ' + (check.ok ? 'fa-check-circle' : 'fa-exclamation-triangle') + ' me-3 fa-2x" aria-hidden="true"></i>';
                html += '<div><strong>' + escHtml(check.name) + '</strong><br>' + escHtml(check.message) + '</div>';
                if (!check.ok && check.fix) {
                    html += '<button class="btn btn-sm btn-outline-primary ms-auto security-fix-btn" data-fix="' + escHtml(check.fix) + '"><i class="fas fa-wrench me-1" aria-hidden="true"></i>Fix</button>';
                }
                html += '</div>';
            });
            document.getElementById('securityContent').innerHTML = html;
        }
    }

    // Load Backups
    async function loadBackups() {
        const data = await apiCall('/mysql_config_api?action=backups');
        if (panelRefused(data, document.getElementById('backupsContent'))) return;
        if (data.backups) {
            let html = '';
            if (data.backups.length === 0) {
                html = '<p class="text-muted">' + t('mysqlConf.noBackups') + '</p>';
            } else {
                data.backups.forEach(b => {
                    html += '<div class="backup-item">';
                    html += '<div><strong>' + escHtml(b.filename) + '</strong><br><small class="text-muted">' + escHtml(b.date) + ' - ' + escHtml(b.size) + '</small></div>';
                    html += '<button class="btn btn-sm btn-outline-warning restore-backup-btn" data-file="' + escHtml(b.filename) + '"><i class="fas fa-undo me-1" aria-hidden="true"></i>' + t('mysqlConf.restore') + '</button>';
                    html += '</div>';
                });
            }
            document.getElementById('backupsContent').innerHTML = html;

            // Attach restore handlers
            document.querySelectorAll('.restore-backup-btn').forEach(btn => {
                btn.addEventListener('click', () => {
                    currentRestoreFile = btn.dataset.file;
                    document.getElementById('restoreFileName').textContent = currentRestoreFile;
                    new bootstrap.Modal(document.getElementById('restoreModal')).show();
                });
            });
        }
    }

    // Save handlers
    async function saveQuickParams() {
        if (!paramsRead) { panelSay('warning', t('mysqlConf.paramsNotRead')); return; }
        const params = {};
        let needsRestart = false;
        document.querySelectorAll('.mysql-param').forEach(el => {
            const param = el.dataset.param;
            // Skip Kafka protected params that are already OK
            if (kafkaProtectedParams.includes(param) && kafkaConfig[param] && kafkaConfig[param].ok) return;
            params[param] = el.value;
            if (el.dataset.restart === 'true') needsRestart = true;
        });
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'save_params', params, restart: needsRestart });
        if (r.success) {
            panelSay('success', t(r.restarted ? 'mysqlConf.savedAndRestarted' : 'mysqlConf.saved'));
            loadMysqlInfo();
            loadQuickParams();
        } else {
            panelSay('danger', t('common.error', { message: r.message }));
        }
    }

    async function saveMycnf() {
        if (!mycnfRead) { panelSay('warning', t('mysqlConf.mycnfNotRead')); return; }
        const content = mycnfEditor.getValue();
        // Check for protected params being modified
        for (const param of kafkaProtectedParams) {
            if (kafkaConfig[param] && kafkaConfig[param].ok) {
                const regex = new RegExp('^\\s*' + param + '\\s*=', 'm');
                const match = content.match(regex);
                if (match) {
                    const line = content.split('\n').find(l => l.match(regex));
                    const expectedValue = kafkaConfig[param].value;
                    if (!line.includes(expectedValue)) {
                        panelSay('warning', t('mysqlConf.kafka.protectedParam', { param: param, value: expectedValue }));
                        return;
                    }
                }
            }
        }
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'save_mycnf', content });
        if (r.success) {
            panelSay('success', t('mysqlConf.savedRestarted'));
            loadMysqlInfo();
        } else {
            panelSay('danger', t('common.error', { message: r.message }));
        }
    }

    // Who reaches MySQL from outside: one of the three choices, confirmed; MySQL restarts only to or from "local".
    const REMOTE_CONFIRM = { local: 'mysqlConf.remote.confirmLocal', list: 'mysqlConf.remote.confirmList',
        everyone: 'mysqlConf.remote.confirmEveryone' };
    async function chooseRemoteAccess(ev) {
        const mode = ev.target.value, before = remoteMode;
        if (!REMOTE_CONFIRM[mode] || mode === before) return;
        const restarts = before !== null && (mode === 'local') !== (before === 'local');
        if (!await panelConfirmDanger(t(REMOTE_CONFIRM[mode]) + (restarts ? '\n\n' + t('mysqlConf.willRestart') : ''))) {
            showRemoteMode(before);
            return;
        }
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'set_remote_access', mode });
        if (r.success) {
            panelSay('success', t(restarts ? 'mysqlConf.updatedRestarted' : 'mysqlConf.remote.saved'));
            loadMysqlInfo();
            if (r.clients) renderClients(r); else loadClients();
        } else {
            panelSay('danger', t('common.error', { message: r.message }));
            showRemoteMode(before);
            loadClients();
        }
    }

    // Fix Kafka params
    async function fixKafkaParams() {
        const params = document.getElementById('confirmFixKafka').dataset.params.split(',');
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'fix_kafka', params });
        bootstrap.Modal.getInstance(document.getElementById('fixKafkaModal')).hide();
        if (r.success) {
            panelSay('success', t('mysqlConf.kafka.applied'));
            loadMysqlInfo();
            loadKafkaCompat();
            loadMycnf();
        } else {
            panelSay('danger', t('common.error', { message: r.message }));
        }
    }

    // Kill processes
    async function killProcesses() {
        const ids = Array.from(selectedProcesses);
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'kill_processes', ids });
        bootstrap.Modal.getInstance(document.getElementById('killProcessModal')).hide();
        if (r.success) {
            panelSay('success', t('mysqlConf.killed', { n: r.killed }));
            selectedProcesses.clear();
            document.getElementById('btnKillSelected').disabled = true;
            loadProcesses();
        } else {
            panelSay('danger', t('common.error', { message: r.message }));
        }
    }

    // Event listeners
    document.getElementById('btnRestartMysql').addEventListener('click', async () => {
        if (!await panelConfirmDanger(t('mysqlConf.confirmRestart'))) return;
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'restart' });
        panelSayResult(r.success, t('mysqlConf.restarted'), t('common.error', { message: r.message }));
        loadMysqlInfo();
    });

    document.getElementById('btnReloadMysql').addEventListener('click', async () => {
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'reload' });
        panelSayResult(r.success, t('mysqlConf.reloaded'), t('common.error', { message: r.message }));
    });

    document.getElementById('btnSaveQuickMysql').addEventListener('click', saveQuickParams);
    document.getElementById('btnSaveMycnf').addEventListener('click', saveMycnf);
    for (const r of document.querySelectorAll('input[name="remoteAccess"]')) r.addEventListener('change', chooseRemoteAccess);
    document.getElementById('clientAddForm').addEventListener('submit', addClient);
    document.getElementById('clientsBody').addEventListener('click', (e) => {
        const btn = e.target.closest('button[data-address]');
        if (btn) removeClient(btn.dataset.address);
    });
    document.getElementById('confirmFixKafka').addEventListener('click', fixKafkaParams);

    document.getElementById('btnRefreshVariables').addEventListener('click', loadVariables);
    document.getElementById('variablesFilter').addEventListener('input', () => loadVariables());
    document.getElementById('variablesCategory').addEventListener('change', () => loadVariables());

    document.getElementById('btnRefreshStatus').addEventListener('click', loadStatus);
    document.getElementById('statusFilter').addEventListener('input', () => loadStatus());

    document.getElementById('btnRefreshProcesses').addEventListener('click', loadProcesses);
    document.getElementById('selectAllProcesses').addEventListener('change', (e) => {
        document.querySelectorAll('.process-check').forEach(cb => {
            cb.checked = e.target.checked;
            if (e.target.checked) selectedProcesses.add(cb.dataset.id);
            else selectedProcesses.delete(cb.dataset.id);
        });
        document.getElementById('btnKillSelected').disabled = selectedProcesses.size === 0;
    });
    document.getElementById('btnKillSelected').addEventListener('click', () => {
        document.getElementById('killProcessIds').textContent = Array.from(selectedProcesses).join(', ');
        new bootstrap.Modal(document.getElementById('killProcessModal')).show();
    });
    document.getElementById('confirmKill').addEventListener('click', killProcesses);

    document.getElementById('btnRefreshSlowLog').addEventListener('click', loadSlowLog);
    document.getElementById('slowLogLines').addEventListener('change', loadSlowLog);
    document.getElementById('btnClearSlowLog').addEventListener('click', async () => {
        if (!await panelConfirmDanger(t('mysqlConf.confirmClearLog'))) return;
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'clear_slow_log' });
        panelSayResult(r.success, t('mysqlConf.logCleared'), t('common.error', { message: r.message }));
        loadSlowLog();
    });

    document.getElementById('btnRefreshSecurity').addEventListener('click', loadSecurityCheck);
    document.getElementById('btnRefreshBackups').addEventListener('click', loadBackups);

    document.getElementById('confirmRestore').addEventListener('click', async () => {
        if (!currentRestoreFile) return;
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'restore_backup', filename: currentRestoreFile });
        bootstrap.Modal.getInstance(document.getElementById('restoreModal')).hide();
        panelSayResult(r.success, t('mysqlConf.restoredRestarted'), t('common.error', { message: r.message }));
        if (r.success) {
            loadMycnf();
            loadBackups();
            loadMysqlInfo();
        }
    });

    document.getElementById('btnValidateMycnf').addEventListener('click', async () => {
        if (!mycnfRead) { panelSay('warning', t('mysqlConf.mycnfNotRead')); return; }
        const content = mycnfEditor.getValue();
        const r = await apiCall('/mysql_config_api', 'POST', { action: 'validate_mycnf', content });
        const result = document.getElementById('mycnfValidationResult');
        if (panelRefused(r, result)) return;
        if (r.valid) {
            result.innerHTML = '<div class="alert alert-success"><i class="fas fa-check me-2" aria-hidden="true"></i>' + t('mysqlConf.syntaxOk') + '</div>';
        } else {
            result.innerHTML = '<div class="alert alert-danger"><i class="fas fa-times me-2" aria-hidden="true"></i>' + escHtml(r.message || t('common.unknownError')) + '</div>';
        }
    });

    // Tab change handlers
    document.querySelectorAll('#mysqlTabs button').forEach(btn => {
        btn.addEventListener('shown.bs.tab', e => {
            const target = e.target.dataset.bsTarget;
            if (target === '#mycnf' && mycnfEditor && !mycnfRead) loadMycnf();
            else if (target === '#variables') loadVariables();
            else if (target === '#status') loadStatus();
            else if (target === '#processes') loadProcesses();
            else if (target === '#slowlog') loadSlowLog();
            else if (target === '#security') loadSecurityCheck();
            else if (target === '#backups') loadBackups();
        });
    });


    // Initialize on page load
    window.addEventListener('load', function() {
        if (typeof CodeMirror !== 'undefined') {
            initEditor();
        }
        loadMysqlInfo();
        loadClients();
        loadKafkaCompat();
        loadQuickParams();
    });
