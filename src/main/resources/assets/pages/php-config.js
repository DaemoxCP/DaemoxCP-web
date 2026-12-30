let phpIniEditor, wwwConfEditor;
let currentRestoreFile = null, currentRestoreType = null;
// The PHP the controls act on (PHP-JAILS.md stage 4): "host" or a version whose jail is there; "" until the list is read.
let phpTarget = '';
// Whether each editor holds the file as the server read it: a refused reading leaves it unread, so nothing in it is ever
// checked or saved over the file (until 18/12/2026 a refusal put "; empty, or error while loading" in the editor, and
// Save wrote that line as the whole php.ini).
let iniRead = false, wwwRead = false;

    // The page's calls in the pages' shape (PAGES-SHAPE.md): a reading a GET, a change a POST with the session's token in
    // its header (panelPost); the answer read by its status (panelAnswer), a refusal's sentence in "error" (panelError).
    async function apiCall(endpoint, method = 'GET', body = null) {
        // Every call of this page says which PHP it is about; the server ignores it where no PHP is meant.
        if (phpTarget && endpoint.indexOf('/php_config_api') === 0) {
            if (body) body.phpTarget = phpTarget;
            else endpoint += (endpoint.indexOf('?') < 0 ? '?' : '&') + 'phpTarget=' + encodeURIComponent(phpTarget);
        }
        const d = await panelAnswer(method === 'POST' ? panelPost(endpoint, body) : fetch(endpoint, { credentials: 'same-origin' }));
        if (d.success === false && d.status !== undefined) console.error('API Error:', d.status, endpoint);
        return d;
    }

    // Initialize CodeMirror editors
    function initEditors() {
        // screenReaderLabel: the name a screen reader says for each editor's own field, the one that takes the keys: the
        // file's, as the page writes it above the editor.
        phpIniEditor = CodeMirror.fromTextArea(document.getElementById('phpIniEditor'), {
            mode: 'properties', theme: 'dracula', lineNumbers: true, lineWrapping: true,
            screenReaderLabel: document.getElementById('phpIniTitle').textContent.trim()
        });
        wwwConfEditor = CodeMirror.fromTextArea(document.getElementById('wwwConfEditor'), {
            mode: 'properties', theme: 'dracula', lineNumbers: true, lineWrapping: true,
            screenReaderLabel: document.getElementById('wwwConfTitle').textContent.trim()
        });
    }

    // Load PHP Info
    async function loadPhpInfo() {
        const [info, fpmStatus] = await Promise.all([
            apiCall('/php_config_api?action=info'),
            apiCall('/php_config_api?action=fpm_status')
        ]);
        if (panelRefused(info)) return;
        document.getElementById('phpVersion').textContent = info.version || '-';
        document.getElementById('phpFpmStatus').textContent = info.fpm_running ? t('php.fpmRunning') : t('php.fpmStopped');
        document.getElementById('phpFpmStatus').className = 'badge ' + (info.fpm_running ? 'bg-success' : 'bg-danger');
        if (!panelRefused(fpmStatus) && fpmStatus.status) {
            // Not read (ps could not be asked): "-", never 0 (MAIL-PARITY.md stage 6).
            const st = fpmStatus.status;
            document.getElementById('fpmProcessCount').textContent = shownCount(st.process_count);
            document.getElementById('fpmMemory').textContent = typeof st.memory_mb === 'number' ? st.memory_mb.toFixed(1) + ' MB' : '-';
        }
    }

    // Load Quick Params
    async function loadQuickParams() {
        const data = await apiCall('/php_config_api?action=get_params');
        if (panelRefused(data)) return;
        if (data.params) {
            document.querySelectorAll('.php-param').forEach(el => {
                const param = el.dataset.param;
                if (data.params[param] !== undefined) {
                    el.value = data.params[param];
                }
            });
        }
    }

    // Load php.ini content
    async function loadPhpIni() {
        iniRead = false;
        const data = await apiCall('/php_config_api?action=get_ini');
        if (panelRefused(data) || !phpIniEditor) return;
        phpIniEditor.setValue(typeof data.content === 'string' ? data.content : '');
        phpIniEditor.refresh();
        iniRead = true;
    }

    // Load www.conf content
    async function loadWwwConf() {
        wwwRead = false;
        const data = await apiCall('/php_config_api?action=get_www_conf');
        if (panelRefused(data) || !wwwConfEditor) return;
        wwwConfEditor.setValue(typeof data.content === 'string' ? data.content : '');
        wwwConfEditor.refresh();
        wwwRead = true;
    }

    // Load OPcache status
    async function loadOpcache() {
        const data = await apiCall('/php_config_api?action=opcache');
        const container = document.getElementById('opcacheContent');
        if (panelRefused(data, container)) return;
        if (!data.opcache || !data.opcache.enabled) {
            container.innerHTML = '<div class="alert alert-warning"><i class="fas fa-exclamation-triangle me-2" aria-hidden="true"></i>' + escHtml(t('php.opcache.off', { reason: data.opcache?.reason || t('common.unknown') })) + '</div>';
            return;
        }
        // The settings of php.ini, which PHP-FPM reads too, each a number, a yes or no or a word, or "-". The cache's
        // statistics are not shown: the cache lives in PHP-FPM's processes, and the panel's own php command has another,
        // born and gone with it. Until 18/12/2026 this card showed that one's (0 scripts, 0 hits) as PHP-FPM's.
        const c = data.opcache.config || {};
        const mb = v => typeof v === 'number' ? escHtml(v + ' MB') : '-';
        const row = (key, value) => '<tr><th scope="row" class="fw-normal">' + escHtml(t(key)) + '</th><td>' + value + '</td></tr>';
        container.innerHTML = '<div class="alert alert-info small"><i class="fas fa-info-circle me-1" aria-hidden="true"></i>'
            + escHtml(t('php.opcache.statsNote')) + '</div>'
            + '<div class="table-responsive"><table class="table table-sm mb-0"><caption class="visually-hidden">'
            + escHtml(t('php.opcache.settings')) + '</caption><tbody>'
            + row('php.opcache.memoryLimit', mb(c.memoryMb))
            + row('php.opcache.internedStrings', mb(c.internedStringsMb))
            + row('php.opcache.maxFiles', typeof c.maxFiles === 'number' ? escHtml(String(c.maxFiles)) : '-')
            + row('php.opcache.validateTimestamps', typeof c.validateTimestamps === 'boolean' ? escHtml(t(c.validateTimestamps ? 'common.yes' : 'common.no')) : '-')
            + row('php.opcache.revalidate', typeof c.revalidateSeconds === 'number' ? escHtml(t('php.opcache.seconds', { n: c.revalidateSeconds })) : '-')
            + row('php.opcache.jit', typeof c.jit === 'string' ? escHtml(c.jit) : '-')
            + row('php.opcache.jitBuffer', mb(c.jitBufferMb))
            + '</tbody></table></div>';
    }

    // Load Error Log
    async function loadErrorLog() {
        const lines = document.getElementById('logLines').value;
        const data = await apiCall('/php_config_api?action=error_log&lines=' + lines);
        const container = document.getElementById('errorLogContent');
        if (panelRefused(data, container)) return;
        if (!data.log || data.log.length === 0) {
            container.innerHTML = '<div class="text-success">' + t('php.log.empty') + '</div>';
            return;
        }
        container.innerHTML = data.log.map(line => '<div class="log-line">' + escHtml(line) + '</div>').join('');
        container.scrollTop = container.scrollHeight;
    }

    // Load Security Check
    async function loadSecurityCheck() {
        const data = await apiCall('/php_config_api?action=security_check');
        const container = document.getElementById('securityContent');
        if (panelRefused(data, container)) return;
        if (!data.checks || data.checks.length === 0) {
            container.innerHTML = '<div class="alert alert-success"><i class="fas fa-check-circle me-2" aria-hidden="true"></i>' + t('php.sec.none') + '</div>';
            return;
        }
        let html = '<div class="list-group">';
        data.checks.forEach(check => {
            html += `<div class="list-group-item">
                <div class="d-flex justify-content-between align-items-start">
                    <div>
                        <span class="badge severity-${escHtml(check.severity)} me-2">${escHtml(String(check.severity).toUpperCase())}</span>
                        <strong>${escHtml(check.setting)}</strong> = <code>${escHtml(check.current_value)}</code>
                    </div>
                </div>
                <p class="mb-0 mt-2 text-muted">${escHtml(check.message)}</p>
            </div>`;
        });
        html += '</div>';
        container.innerHTML = html;
    }

    // Load Backups
    async function loadBackups() {
        const data = await apiCall('/php_config_api?action=backups');
        const container = document.getElementById('backupsContent');
        if (panelRefused(data, container)) return;
        if (!data.backups || data.backups.length === 0) {
            container.innerHTML = '<div class="alert alert-secondary">' + t('mysqlConf.noBackups') + '</div>';
            return;
        }
        // Sort by modified date descending
        const backups = data.backups.sort((a, b) => b.modified - a.modified);
        let html = '<div class="row"><div class="col-md-6"><h3 class="h5"><i class="fas fa-file-code me-2" aria-hidden="true"></i>php.ini</h3>';
        const iniBackups = backups.filter(b => b.type === 'ini');
        const wwwBackups = backups.filter(b => b.type === 'www_conf');

        if (iniBackups.length === 0) {
            html += '<p class="text-muted">' + t('php.noBackup') + '</p>';
        } else {
            iniBackups.forEach(b => {
                const date = panelDateTime(b.modified);
                html += `<div class="backup-item">
                    <div><i class="fas fa-file-code me-2" aria-hidden="true"></i><small>${escHtml(b.file)}</small><br><small class="text-muted">${date} - ${(b.size/1024).toFixed(1)} KB</small></div>
                    <button class="btn btn-sm btn-outline-warning" data-file="${escHtml(b.file)}" data-type="ini" data-action="confirmRestore" title="${escHtml(t('mysqlConf.restore'))}" aria-label="${escHtml(t('mysqlConf.restore'))}"><i class="fas fa-undo" aria-hidden="true"></i></button>
                </div>`;
            });
        }
        html += '</div><div class="col-md-6"><h3 class="h5"><i class="fas fa-cogs me-2" aria-hidden="true"></i>www.conf</h3>';
        if (wwwBackups.length === 0) {
            html += '<p class="text-muted">' + t('php.noBackup') + '</p>';
        } else {
            wwwBackups.forEach(b => {
                const date = panelDateTime(b.modified);
                html += `<div class="backup-item">
                    <div><i class="fas fa-cogs me-2" aria-hidden="true"></i><small>${escHtml(b.file)}</small><br><small class="text-muted">${date} - ${(b.size/1024).toFixed(1)} KB</small></div>
                    <button class="btn btn-sm btn-outline-warning" data-file="${escHtml(b.file)}" data-type="www_conf" data-action="confirmRestore" title="${escHtml(t('mysqlConf.restore'))}" aria-label="${escHtml(t('mysqlConf.restore'))}"><i class="fas fa-undo" aria-hidden="true"></i></button>
                </div>`;
            });
        }
        html += '</div></div>';
        container.innerHTML = html;
    }

    // Load Extensions (status + installation management)
    async function loadExtensions() {
        const data = await apiCall('/php_config_api?action=extensions');
        const c = document.getElementById('extensionsList');
        if (panelRefused(data, c)) return;
        const managed = data.managed || [];
        const prefix = data.phpPrefix || '';
        const catLabel = { essential: t('php.ext.cat.essential'), recommended: t('php.ext.cat.recommended'), kafka: 'Kafka', daemon: 'Daemon', optional: t('php.ext.cat.optional') };
        let missing = 0;
        const rows = managed.map(function(e) {
            if (!e.loaded && e.category === 'essential') missing++;
            const badge = e.loaded ? '<span class="badge bg-success">' + t('php.ext.loaded') + '</span>'
                : e.installed ? '<span class="badge bg-warning text-dark">' + t('php.ext.notLoaded') + '</span>'
                : '<span class="badge bg-danger">' + t('php.ext.missing') + '</span>';
            const btn = e.loaded ? '' : '<button class="btn btn-sm btn-outline-primary" data-action="installExt" data-ext="' + escHtml(e.ext) + '"><i class="fas fa-download me-1" aria-hidden="true"></i>' + t('php.ext.install') + '</button>';
            return '<tr><td><code>' + escHtml(e.ext) + '</code></td>'
                + '<td class="small text-muted">' + escHtml(catLabel[e.category] || e.category) + '</td>'
                + '<td><code class="small">' + escHtml(e.pkg || '') + '</code></td>'
                + '<td>' + badge + '</td>'
                + '<td class="text-end">' + btn + '</td></tr>';
        }).join('');
        // The outcome of an installation stays: the list is drawn again right after it, and its log went with it.
        const log = document.getElementById('extInstallLog');
        c.innerHTML = '<div class="col-12">'
            + '<div class="mb-2 d-flex flex-wrap align-items-center gap-2">'
            + '<span class="text-muted small">' + t('php.ext.pkgVersion') + ' <code>' + escHtml(prefix || '?') + '</code></span>'
            + (missing > 0 ? '<button class="btn btn-sm btn-primary" data-action="installMissingEssential"><i class="fas fa-bolt me-1" aria-hidden="true"></i>' + t('php.ext.installMissing', { n: missing }) + '</button>' : '<span class="badge bg-success">' + t('php.ext.essentialOk') + '</span>')
            + '<button class="btn btn-sm btn-outline-secondary" data-action="loadExtensions"><i class="fas fa-sync-alt me-1" aria-hidden="true"></i>' + t('common.refresh') + '</button>'
            + '</div>'
            + '<div class="table-responsive"><table class="table table-cards table-sm table-striped align-middle mb-2"><caption class="visually-hidden">' + t('php.extensionsInstalled') + '</caption>'
            + '<thead class="table-light"><tr><th scope="col">' + t('php.ext.col.extension') + '</th><th scope="col">' + t('php.ext.col.category') + '</th><th scope="col">' + t('php.ext.col.package') + '</th><th scope="col">' + t('php.ext.col.status') + '</th><th scope="col"><span class="visually-hidden">' + t('common.actions') + '</span></th></tr></thead>'
            + '<tbody>' + rows + '</tbody></table></div>'
            + '<div id="extInstallLog" class="small mb-2" hidden></div>'
            + '<div class="text-muted small">' + t('php.ext.restartHint') + '</div>'
            + '</div>';
        if (log) document.getElementById('extInstallLog').replaceWith(log);
    }

    /**
     * Starts the installation and follows its log.
     *
     * A "pkg install" can last minutes, and in front there is Cloudflare, which stops
     * waiting for the origin after 125 seconds: a request held open would be closed
     * by the edge while pkg goes on, and the page would no longer know how it ended.
     * Here the request returns at once with an identifier and the status is polled.
     */
    async function extRun(ext, logDiv) {
        const startResult = await apiCall('/php_config_api', 'POST', { action: 'install_extension', ext: ext });
        if (!startResult.success || !startResult.jobId) return { success: false, message: panelError(startResult, t('common.errorShort')) };
        const startedAt = Date.now();
        // 15 minutes of watching. When they are over, a failure is NOT declared: the job
        // goes on on the server and the page says so, instead of inventing a verdict.
        for (let i = 0; i < 600; i++) {
            await new Promise(r => setTimeout(r, 1500));
            const s = await panelQuietly(() => apiCall('/php_config_api', 'POST',
                    { action: 'install_extension_status', jobId: startResult.jobId }));
            if (panelNoAnswer(s)) continue;       // nothing answered: asked again, the job goes on
            const j = s.job;
            // Refused (the job not known, the session gone): the server's words, then what to do.
            if (!j) return { success: false, message: t('common.error', { message: panelError(s, t('common.unknown')) })
                + ' ' + t('php.ext.lostJob', { job: startResult.jobId }) };
            if (logDiv) {
                logDiv.innerHTML = '<div class="small text-muted mb-1"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>'
                    + escHtml(t('php.ext.installingFor', { ext: ext, s: Math.round((Date.now() - startedAt) / 1000) })) + '</div>'
                    + '<pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>';
            }
            if (j.status === 'completed' || j.status === 'error') {
                const res = j.result || {};
                return { success: j.status === 'completed',
                         message: res.message || j.errorMessage || (j.status === 'completed' ? 'OK' : t('common.errorShort')),
                         log: j.consoleLog || res.log || '' };
            }
        }
        return { success: false, stillRunning: true,
                 message: t('php.ext.stillRunning') };
    }

    async function installExt(ext) {
        const logDiv = document.getElementById('extInstallLog');
        if (logDiv) { logDiv.hidden = false; logDiv.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('php.ext.installing', { ext: ext })) + '</span>'; }
        const r = await extRun(ext, logDiv);
        if (logDiv) {
            logDiv.innerHTML = '<div class="alert alert-' + (r.success ? 'success' : 'danger') + ' py-2 mb-2" role="' + (r.success ? 'status' : 'alert') + '">'
                + escHtml(r.message || (r.success ? 'OK' : t('common.errorShort'))) + '</div>'
                + (r.success ? '<button class="btn btn-sm btn-primary mb-2" data-action="restartFpmNow"><i class="fas fa-sync me-1" aria-hidden="true"></i>' + t('php.restartNow') + '</button>' : '')
                + (r.log ? '<pre class="log-viewer log-160">' + escHtml(r.log) + '</pre>' : '');
        }
        loadExtensions();
    }

    // ---------- The versions, each in a jail of its own (PHP-JAILS.md stage 1) ----------
    const VERSION_STATES = { absent: 'secondary', ready: 'success', stopped: 'warning text-dark' };
    async function loadVersions() {
        const box = document.getElementById('phpVersionsList');
        const d = await apiCall('/php_config_api?action=versions');
        if (!d.success) {
            box.innerHTML = '<div class="alert alert-danger py-2 mb-0">' + escHtml(panelError(d, t('common.errorShort'))) + '</div>';
            return;
        }
        renderTargets(d.targets || [], d.preferred || '');
        const list = d.versions || [];
        if (!list.length) { box.innerHTML = '<div class="text-muted small">' + escHtml(t('php.versions.none')) + '</div>'; return; }
        const rows = list.map(function (v) {
            const state = VERSION_STATES[v.state] ? v.state : 'absent';
            const isDefault = v.version === d['default'];
            const sites = v.sites || [];
            let action = '';
            if (state === 'absent') {
                action = '<button type="button" class="btn btn-sm btn-outline-primary" data-action="installPhpVersion" data-version="' + escHtml(v.version) + '"><i class="fas fa-download me-1" aria-hidden="true"></i>' + escHtml(t('php.versions.install')) + '</button>';
            } else {
                // A version with a jail that runs can become the default (stage 4); one no site uses can go.
                if (!isDefault && state === 'ready') action += '<button type="button" class="btn btn-sm btn-outline-primary me-1" data-action="setDefaultVersion" data-version="' + escHtml(v.version) + '"><i class="fas fa-star me-1" aria-hidden="true"></i>' + escHtml(t('php.versions.makeDefault')) + '</button>';
                if (!isDefault && !sites.length) action += '<button type="button" class="btn btn-sm btn-outline-danger" data-action="removePhpVersion" data-version="' + escHtml(v.version) + '"><i class="fas fa-trash me-1" aria-hidden="true"></i>' + escHtml(t('php.versions.remove')) + '</button>';
            }
            return '<tr>'
                + '<td><strong>PHP ' + escHtml(v.version) + '</strong>' + (isDefault ? ' <span class="badge bg-primary"><i class="fas fa-star me-1" aria-hidden="true"></i>' + escHtml(t('php.versions.default')) + '</span>' : '') + '</td>'
                + '<td><span class="badge bg-' + VERSION_STATES[state] + '">' + escHtml(t('php.versions.state.' + state)) + '</span></td>'
                + '<td class="small">' + escHtml(v.freebsd || '-') + '</td>'
                + '<td class="small">' + escHtml(v.php || '-') + '</td>'
                + '<td class="small">' + escHtml(String(sites.length)) + '</td>'
                + '<td class="text-end">' + action + '</td></tr>';
        }).join('');
        box.innerHTML = '<div class="table-responsive"><table class="table table-cards table-sm table-striped align-middle mb-0">'
            + '<caption class="visually-hidden">' + escHtml(t('php.versions.title')) + '</caption><thead class="table-light"><tr>'
            + '<th scope="col">' + escHtml(t('php.versions.col.version')) + '</th><th scope="col">' + escHtml(t('php.versions.col.state')) + '</th>'
            + '<th scope="col">FreeBSD</th><th scope="col">PHP</th><th scope="col">' + escHtml(t('php.versions.col.sites')) + '</th>'
            + '<th scope="col"><span class="visually-hidden">' + escHtml(t('php.versions.col.actions')) + '</span></th></tr></thead><tbody>' + rows + '</tbody></table></div>'
            + sitesStep(d);
    }

    // ---------- Which PHP the controls act on (PHP-JAILS.md stage 4) ----------

    // One line of the chooser: the server's PHP or a version's jail, Default, how many sites it serves.
    function targetLabel(x) {
        return (x.host ? t('php.target.host', { v: x.version }) : t('php.target.jail', { v: x.version }))
            + (x['default'] ? ' · ' + t('php.target.default') : '') + ' · ' + t('php.target.sites', { n: shownCount(x.sites) });
    }

    // The chooser filled from the server's list; the PHP chosen kept if it is still there, otherwise the one this
    // viewer chose last (this browser only), otherwise the one the sites use.
    function renderTargets(targets, preferred) {
        const sel = document.getElementById('phpTargetSelect');
        const ids = targets.map(function (x) { return x.id; });
        if (!phpTarget || ids.indexOf(phpTarget) < 0) {
            let saved = '';
            try { saved = localStorage.getItem('php.target') || ''; } catch (e) { saved = ''; }
            const next = ids.indexOf(saved) >= 0 ? saved : (preferred || ids[0] || '');
            const changed = phpTarget !== '' && next !== phpTarget;
            phpTarget = next;
            if (changed) reloadForTarget();
        }
        sel.innerHTML = targets.map(function (x) {
            return '<option value="' + escHtml(x.id) + '"' + (x.id === phpTarget ? ' selected' : '') + '>' + escHtml(targetLabel(x)) + '</option>';
        }).join('');
        sel.disabled = targets.length < 2;
        document.getElementById('phpTargetBox').hidden = !targets.length;
        wwwTabFor();
    }

    // The shared pool (www.conf) is the server's only: a jail's sites each have their own, which the panel writes.
    function wwwTabFor() {
        const btn = document.querySelector('#phpTabs [data-bs-target="#wwwconf"]');
        if (!btn) return;
        const onHost = phpTarget === 'host';
        btn.closest('li').hidden = !onHost;
        if (!onHost && btn.classList.contains('active')) bootstrap.Tab.getOrCreateInstance(document.querySelector('#phpTabs [data-bs-target="#quick"]')).show();
    }

    // Everything the page shows read again for the PHP chosen.
    function reloadForTarget() {
        wwwTabFor();
        if (phpIniEditor) phpIniEditor.setValue('');
        if (wwwConfEditor) wwwConfEditor.setValue('');
        iniRead = wwwRead = false;
        loadPhpInfo(); loadQuickParams(); loadExtensions();
        const active = document.querySelector('#phpTabs button.active');
        loadTab(active ? active.dataset.bsTarget : '');
    }

    async function setDefaultVersion(v) {
        if (!await panelConfirm(t('php.versions.makeDefaultConfirm', { v: v }))) return;
        document.querySelectorAll('#phpVersionsList button').forEach(function (b) { b.disabled = true; });
        followVersionsJob(await apiCall('/php_config_api', 'POST', { action: 'set_default', phpVersion: v }), function (s) { return t('php.versions.changingDefault', { v: v, s: s }); });
    }

    // The guided step of PHP-JAILS.md stage 3: every site to the jails, and its way back. With no site left on this
    // server's PHP but the step not finished (sites moved one by one, no site yet, or its PHP-FPM still on), the same
    // step finishes it.
    function sitesStep(d) {
        const onHost = d.sitesOnHost || [];
        const toJails = function (action) { return '<button type="button" class="btn btn-primary btn-sm" data-action="' + action + '"><i class="fas fa-share-square me-1" aria-hidden="true"></i>'; };
        let h = '<div class="border-top mt-3 pt-3" id="phpSitesStep">';
        // The sites' folder not read (null): where their PHP runs is not known, so no step is offered.
        if (d.sitesOnHost === null || d.sitesInJails === null) {
            h += '<div class="alert alert-warning mb-0" role="alert"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>'
                + escHtml(t('php.sites.notRead')) + '</div>';
        } else if (onHost.length && d['default']) {
            h += '<p class="mb-2">' + escHtml(t('php.sites.onHost', { n: onHost.length, v: d.hostPhp || '' })) + ' <span class="text-muted small">' + escHtml(onHost.join(', ')) + '</span></p>'
                + '<p class="text-muted small mb-2">' + escHtml(t('php.sites.toJailsHint', { v: d['default'] })) + '</p>'
                + toJails('sitesToJails') + escHtml(t('php.sites.toJails', { v: d['default'] })) + '</button>';
        } else if (d['default'] && d.hostPhp && (!d.moved || d.hostFpmOn)) {
            h += '<p class="mb-2">' + escHtml(t('php.sites.finishHint', { n: d.sitesInJails, v: d.hostPhp, d: d['default'] })) + '</p>'
                + toJails('sitesFinish') + escHtml(t('php.sites.finish', { v: d['default'] })) + '</button>';
        } else if (d.moved) {
            h += '<p class="mb-2"><i class="fas fa-check-circle text-success me-1" aria-hidden="true"></i>' + escHtml(t('php.sites.allInJails', { n: d.sitesInJails })) + '</p>';
            if (d.hostPhp) h += '<button type="button" class="btn btn-outline-danger btn-sm" data-action="sitesToHost"><i class="fas fa-undo me-1" aria-hidden="true"></i>'
                + escHtml(t('php.sites.toHost', { v: d.hostPhp })) + '</button>';
            h += hostStep(d);
        } else {
            h += '<p class="text-muted small mb-0">' + escHtml(t('php.sites.none')) + '</p>';
        }
        return h + '</div>';
    }

    // PHP-JAILS.md stage 7: once every site runs in a jail, this server's own PHP removed, and its way back.
    function hostStep(d) {
        const h = d.hostPhpState || {};
        if (d.hostPhp && h.removable) {
            return '<div class="mt-3"><p class="mb-2">' + escHtml(t('php.host.unused', { v: d.hostPhp, n: h.packages })) + '</p>'
                + '<p class="text-muted small mb-2">' + escHtml(t('php.host.removeHint')) + '</p>'
                + '<button type="button" class="btn btn-outline-danger btn-sm" data-action="hostPhpRemove" data-version="' + escHtml(d.hostPhp) + '" data-count="' + escHtml(String(h.packages)) + '">'
                + '<i class="fas fa-trash-alt me-1" aria-hidden="true"></i>' + escHtml(t('php.host.remove', { v: d.hostPhp })) + '</button></div>';
        }
        if (d.hostPhp && h.notRemovable) return '<p class="text-muted small mt-3 mb-0">' + escHtml(t('php.host.notRemovable', { v: d.hostPhp, why: h.notRemovable })) + '</p>';
        if (h.removed) {
            return '<div class="mt-3"><p class="mb-2">' + escHtml(t('php.host.none')) + '</p>'
                + '<button type="button" class="btn btn-outline-secondary btn-sm" data-action="hostPhpReinstall" data-version="' + escHtml(h.removed) + '" data-count="' + escHtml(String(h.removedPackages)) + '">'
                + '<i class="fas fa-undo me-1" aria-hidden="true"></i>' + escHtml(t('php.host.reinstall', { v: h.removed })) + '</button></div>';
        }
        return '';
    }

    async function hostPhp(remove, btn) {
        const v = btn.dataset.version, n = btn.dataset.count;
        const ok = remove ? await panelConfirmDanger(t('php.host.removeConfirm', { v: v, n: n })) : await panelConfirm(t('php.host.reinstallConfirm', { v: v, n: n }));
        if (!ok) return;
        document.querySelectorAll('#phpVersionsList button').forEach(function (b) { b.disabled = true; });
        followVersionsJob(await apiCall('/php_config_api', 'POST', remove ? { action: 'host_php_remove', confirm: 'REMOVE' } : { action: 'host_php_reinstall' }), function (s) { return t('php.host.working', { s: s }); });
    }

    // A job of this card followed in its log, then its outcome; label(s) says what runs, s seconds in.
    async function followVersionsJob(start, label) {
        if (!start.success || !start.jobId) {
            versionsLog('<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(panelError(start, t('common.errorShort'))) + '</div>');
            loadVersions();
            return;
        }
        const startedAt = Date.now();
        let j = null, refused = null;
        // 30 minutes of watching: a jail's base and packages come from the network.
        for (let i = 0; i < 1200; i++) {
            await new Promise(function (r) { setTimeout(r, 1500); });
            const s = await panelQuietly(() => apiCall('/php_config_api', 'POST', { action: 'jail_job_status', jobId: start.jobId }));
            if (panelNoAnswer(s)) continue;       // nothing answered: asked again, the job goes on
            j = s.job;
            // Refused (the job not known, the session gone): said with the server's words, never "still running".
            if (!j) { refused = s; break; }
            versionsLog('<div class="small text-muted mb-1"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>'
                + escHtml(label(Math.round((Date.now() - startedAt) / 1000))) + '</div>'
                + '<pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>');
            if (j.status === 'completed' || j.status === 'error') break;
        }
        if (j && (j.status === 'completed' || j.status === 'error')) {
            const res = j.result || {};
            const ok = j.status === 'completed';
            versionsLog('<div class="alert alert-' + (ok ? 'success' : 'danger') + ' py-2 mb-2" role="' + (ok ? 'status' : 'alert') + '">'
                + escHtml(res.message || j.errorMessage || '') + '</div><pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>');
        } else if (refused) {
            versionsLog('<div class="alert alert-danger py-2 mb-0" role="alert">'
                + escHtml(t('common.error', { message: panelError(refused, t('common.unknown')) })) + '</div>');
        } else {
            versionsLog('<div class="alert alert-warning py-2 mb-0" role="alert">' + escHtml(t('php.versions.stillRunning')) + '</div>');
        }
        loadVersions();
    }

    async function sitesToJails(finish) {
        if (!await panelConfirm(t(finish ? 'php.sites.finishConfirm' : 'php.sites.toJailsConfirm'))) return;
        document.querySelectorAll('#phpVersionsList button').forEach(function (b) { b.disabled = true; });
        followVersionsJob(await apiCall('/php_config_api', 'POST', { action: 'sites_to_jails' }), function (s) { return t('php.sites.moving', { s: s }); });
    }

    async function sitesToHost() {
        if (!await panelConfirmDanger(t('php.sites.toHostConfirm'))) return;
        document.querySelectorAll('#phpVersionsList button').forEach(function (b) { b.disabled = true; });
        followVersionsJob(await apiCall('/php_config_api', 'POST', { action: 'sites_to_host' }), function (s) { return t('php.sites.moving', { s: s }); });
    }

    function versionsLog(html) {
        const el = document.getElementById('phpVersionsLog');
        el.hidden = !html;
        el.innerHTML = html || '';
    }

    async function installPhpVersion(v) {
        if (!await panelConfirm(t('php.versions.installConfirm', { v: v }))) return;
        document.querySelectorAll('#phpVersionsList button').forEach(function (b) { b.disabled = true; });
        followVersionsJob(await apiCall('/php_config_api', 'POST', { action: 'jail_install', phpVersion: v }), function (s) { return t('php.versions.installing', { v: v, s: s }); });
    }

    async function removePhpVersion(v) {
        if (!await panelConfirmDanger(t('php.versions.removeConfirm', { v: v }))) return;
        const r = await apiCall('/php_config_api', 'POST', { action: 'jail_remove', phpVersion: v });
        panelSayResult(r.success, r.message, panelError(r, t('common.errorShort')));
        versionsLog(r.log ? '<pre class="log-viewer log-160">' + escHtml(r.log) + '</pre>' : '');
        loadVersions();
    }

    async function restartFpmNow() {
        const r = await apiCall('/php_config_api', 'POST', { action: 'restart_fpm' });
        panelSayResult(r.success, t('php.restartedReload'), t('php.restartError', { message: panelError(r, '') }));
        if (typeof loadPhpInfo === 'function') loadPhpInfo();
        loadExtensions();
    }

    async function installMissingEssential() {
        const data = await apiCall('/php_config_api?action=extensions');
        if (panelRefused(data)) return;
        const missing = (data.managed || []).filter(function(e){ return !e.loaded && e.category === 'essential'; });
        const logDiv = document.getElementById('extInstallLog');
        if (logDiv) { logDiv.hidden = false; logDiv.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + tn('php.ext.installingN', missing.length) + '</span>'; }
        // One by one, following each: before, they were N synchronous requests in a row, that is
        // N chances to exceed the proxy limit. And it said "completed"
        // whatever had happened: no outcome was looked at.
        const outcomes = [];
        for (const e of missing) {
            const r = await extRun(e.ext, logDiv);
            outcomes.push({ ext: e.ext, ok: r.success, stillRunning: !!r.stillRunning, msg: r.message || '' });
        }
        const failedOnes = outcomes.filter(x => !x.ok);
        if (logDiv) {
            logDiv.innerHTML = (failedOnes.length === 0
                    ? '<div class="alert alert-success py-2 mb-2">' + tn('php.ext.allInstalled', outcomes.length) + '</div>'
                    : '<div class="alert alert-warning py-2 mb-2">' + escHtml(t('php.ext.someInstalled', { ok: outcomes.length - failedOnes.length,
                      n: outcomes.length, failed: failedOnes.map(x => x.ext + ' (' + x.msg + ')').join('; ') })) + '</div>')
                + '<button class="btn btn-sm btn-primary mb-2" data-action="restartFpmNow"><i class="fas fa-sync me-1" aria-hidden="true"></i>' + t('php.restartNow') + '</button>';
        }
        loadExtensions();
    }


    // Restore backup
    function confirmRestore(file, type) {
        currentRestoreFile = file;
        currentRestoreType = type;
        document.getElementById('restoreFileName').textContent = file;
        new bootstrap.Modal(document.getElementById('restoreModal')).show();
    }

    // Event Listeners
    document.getElementById('btnRestartPhp').addEventListener('click', async () => {
        if (!await panelConfirmDanger(t('php.confirmRestart'))) return;
        const r = await apiCall('/php_config_api', 'POST', { action: 'restart_fpm' });
        panelSayResult(r.success, t('php.restarted'), t('common.error', { message: panelError(r, '') }));
        loadPhpInfo();
    });

    document.getElementById('btnReloadPhp').addEventListener('click', async () => {
        const r = await apiCall('/php_config_api', 'POST', { action: 'reload_fpm' });
        panelSayResult(r.success, t('php.reloaded'), t('common.error', { message: panelError(r, '') }));
        loadPhpInfo();
    });

    document.getElementById('btnSaveQuick').addEventListener('click', async () => {
        const params = {};
        document.querySelectorAll('.php-param').forEach(i => { if (i.value) params[i.dataset.param] = i.value; });
        const r = await apiCall('/php_config_api', 'POST', { action: 'save_params', params });
        panelSayResult(r.success, t('php.savedRestarted'), t('common.error', { message: panelError(r, '') }));
    });

    // An editor not read from the server has nothing to check or save.
    function editorNotRead(read, key) {
        if (read) return false;
        panelSay('warning', t(key));
        return true;
    }

    document.getElementById('btnValidateIni').addEventListener('click', async () => {
        if (editorNotRead(iniRead, 'php.iniNotRead')) return;
        const content = phpIniEditor.getValue();
        const r = await apiCall('/php_config_api', 'POST', { action: 'validate', content });
        // A check that could not be made is said as such, not as a syntax error.
        if (panelRefused(r, document.getElementById('iniValidationResult'))) return;
        document.getElementById('iniValidationResult').innerHTML = r.valid ?
            '<div class="alert alert-success"><i class="fas fa-check me-2" aria-hidden="true"></i>' + t('php.syntaxOk') + '</div>' :
            '<div class="alert alert-danger"><i class="fas fa-times me-2" aria-hidden="true"></i>' + escHtml(t('php.syntaxError', { error: r.error || t('common.unknown') })) + '</div>';
    });

    document.getElementById('btnSecurityCheckIni').addEventListener('click', async () => {
        if (editorNotRead(iniRead, 'php.iniNotRead')) return;
        const content = phpIniEditor.getValue();
        const r = await apiCall('/php_config_api', 'POST', { action: 'validate_security', content });
        if (panelRefused(r, document.getElementById('iniValidationResult'))) return;
        let html = '';
        if (!r.warnings || r.warnings.length === 0) {
            html = '<div class="alert alert-success"><i class="fas fa-shield-alt me-2" aria-hidden="true"></i>' + t('php.sec.noneShort') + '</div>';
        } else {
            html = '<div class="alert alert-warning"><i class="fas fa-exclamation-triangle me-2" aria-hidden="true"></i><strong>' + t('php.sec.warning') + '</strong> ' + tn('php.sec.found', r.warnings.length) + '<ul class="mb-0 mt-2">';
            r.warnings.forEach(w => { html += '<li><strong>' + escHtml(w.setting) + '</strong>: ' + escHtml(w.message) + '</li>'; });
            html += '</ul></div>';
        }
        document.getElementById('iniValidationResult').innerHTML = html;
    });

    document.getElementById('btnSaveIni').addEventListener('click', async () => {
        if (editorNotRead(iniRead, 'php.iniNotRead')) return;
        if (!await panelConfirm(t('php.confirmSaveIni'))) return;
        const content = phpIniEditor.getValue();
        // First validate
        const v = await apiCall('/php_config_api', 'POST', { action: 'validate', content });
        // A check that could not be made is said as such, not as a syntax error.
        if (v.success === false) { panelSay('danger', t('common.error', { message: panelError(v, '') })); return; }
        if (!v.valid) { panelSay('warning', t('php.syntaxErrorFix')); return; }
        const r = await apiCall('/php_config_api', 'POST', { action: 'save_ini', content });
        panelSayResult(r.success, t('php.savedRestarted'), t('common.error', { message: panelError(r, '') }));
        if (r.success) loadBackups();
    });

    document.getElementById('btnSaveWwwConf').addEventListener('click', async () => {
        if (editorNotRead(wwwRead, 'php.wwwNotRead')) return;
        if (!await panelConfirm(t('php.confirmSaveWww'))) return;
        const content = wwwConfEditor.getValue();
        const r = await apiCall('/php_config_api', 'POST', { action: 'save_www_conf', content });
        panelSayResult(r.success, t('php.savedRestarted'), t('common.error', { message: panelError(r, '') }));
        if (r.success) loadBackups();
    });

    document.getElementById('btnRefreshOpcache').addEventListener('click', loadOpcache);
    document.getElementById('btnResetOpcache').addEventListener('click', async () => {
        if (!await panelConfirmDanger(t('php.confirmResetOpcache'))) return;
        const r = await apiCall('/php_config_api', 'POST', { action: 'reset_opcache' });
        panelSayResult(r.success, t('php.opcacheReset'), t('common.error', { message: panelError(r, '') }));
        loadOpcache();
    });

    document.getElementById('btnRefreshLog').addEventListener('click', loadErrorLog);
    document.getElementById('logLines').addEventListener('change', loadErrorLog);
    document.getElementById('btnClearLog').addEventListener('click', async () => {
        if (!await panelConfirmDanger(t('php.confirmClearLog'))) return;
        const r = await apiCall('/php_config_api', 'POST', { action: 'clear_error_log' });
        panelSayResult(r.success, t('mysqlConf.logCleared'), t('common.error', { message: panelError(r, '') }));
        loadErrorLog();
    });

    document.getElementById('btnRefreshSecurity').addEventListener('click', loadSecurityCheck);
    document.getElementById('btnRefreshBackups').addEventListener('click', loadBackups);

    document.getElementById('confirmRestore').addEventListener('click', async () => {
        if (!currentRestoreFile) return;
        const r = await apiCall('/php_config_api', 'POST', { action: 'restore_backup', backup_file: currentRestoreFile, file_type: currentRestoreType });
        bootstrap.Modal.getInstance(document.getElementById('restoreModal')).hide();
        panelSayResult(r.success, t('php.restoredRestarted'), t('common.error', { message: panelError(r, '') }));
        if (r.success) {
            if (currentRestoreType === 'ini') loadPhpIni();
            else loadWwwConf();
            loadBackups();
        }
    });


    // Wait for all external scripts (including CodeMirror) to load
    window.addEventListener('load', function() {
        console.log('PHP Config page initializing...');

        // Check if CodeMirror loaded
        if (typeof CodeMirror === 'undefined') {
            // CodeMirror no longer comes from a CDN: it is inside the jar and the
            // panel serves it on /cm/. If it is missing, the internet connection has nothing to do with it —
            // sending people to check that would make them look in the wrong place.
            console.error('CodeMirror did not load from /cm/lib/codemirror.js');
            const cmError = '<div class="alert alert-danger mb-0">' + t('php.cmMissing.html') + '</div>';
            document.getElementById('phpini').innerHTML = cmError;
            document.getElementById('wwwconf').innerHTML = cmError;
        } else {
            try {
                initEditors();
                console.log('Editors initialized');
            } catch(e) {
                console.error('initEditors failed:', e);
            }
        }

        // Tab change handlers - load content on demand
        document.querySelectorAll('#phpTabs button').forEach(btn => {
            btn.addEventListener('shown.bs.tab', e => loadTab(e.target.dataset.bsTarget));
        });
        document.getElementById('phpTargetSelect').addEventListener('change', e => {
            phpTarget = e.target.value;
            try { localStorage.setItem('php.target', phpTarget); } catch (x) { /* this browser keeps nothing: the choice lasts the page */ }
            reloadForTarget();
        });

        // The PHPs there are first, so that every card shows the PHP chosen.
        loadVersions().catch(e => console.error('loadVersions failed:', e)).finally(() => {
            loadPhpInfo().catch(e => console.error('loadPhpInfo failed:', e));
            loadQuickParams().catch(e => console.error('loadQuickParams failed:', e));
            loadExtensions().catch(e => console.error('loadExtensions failed:', e));
        });
    });

    // A tab's content, read when it is shown (or again for another PHP).
    function loadTab(target) {
        if (target === '#phpini') { if (!iniRead) loadPhpIni(); }
        else if (target === '#wwwconf') { if (!wwwRead) loadWwwConf(); }
        else if (target === '#opcache') loadOpcache();
        else if (target === '#errorlog') loadErrorLog();
        else if (target === '#security') loadSecurityCheck();
        else if (target === '#backups') loadBackups();
    }

// The buttons (data-action, panel.js): the functions they call, with what their data- attributes carry.
panelActions({
    confirmRestore: function (event, el) { confirmRestore(el.dataset.file, el.dataset.type); },
    installExt: function (event, el) { installExt(el.dataset.ext); },
    installMissingEssential: function () { installMissingEssential(); },
    loadExtensions: function () { loadExtensions(); },
    loadVersions: function () { loadVersions(); },
    installPhpVersion: function (event, el) { installPhpVersion(el.dataset.version); },
    removePhpVersion: function (event, el) { removePhpVersion(el.dataset.version); },
    setDefaultVersion: function (event, el) { setDefaultVersion(el.dataset.version); },
    sitesToJails: function () { sitesToJails(false); },
    sitesFinish: function () { sitesToJails(true); },
    sitesToHost: function () { sitesToHost(); },
    hostPhpRemove: function (event, el) { hostPhp(true, el); },
    hostPhpReinstall: function (event, el) { hostPhp(false, el); },
    restartFpmNow: function () { restartFpmNow(); }
});
