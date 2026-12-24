    const csrfToken = document.querySelector('meta[name="csrf-token"]').getAttribute('content');
panelActions({
    cleanupFailedConnectors: function () { cleanupFailedConnectors(); },
    clearLogs: function () { clearLogs(); },
    copyConnectorAgain: function (event, button) { copyConnectorAgain(button.dataset.name); },
    createConnector: function () { createConnector(); },
    createTopic: function () { createTopic(); },
    executeFullCleanup: function () { executeFullCleanup(); },
    exportPresets: function () { exportPresets(); },
    fullCleanup: function () { fullCleanup(); },
    kafkaUninstall: function () { kafkaUninstall(); },
    kafkaUpgrade4x: function () { kafkaUpgrade4x(); },
    loadBrokerConfig: function () { loadBrokerConfig(); },
    loadConnectors: function () { loadConnectors(); },
    loadKafkaSslDiag: function () { loadKafkaSslDiag(); },
    loadMemoryConfig: function () { loadMemoryConfig(); },
    loadPresets: function () { loadPresets(); },
    loadTopics: function () { loadTopics(); },
    migBackup: function () { migBackup(); },
    migPreflight: function () { migPreflight(); },
    migRestore: function () { migRestore(); },
    migSetCompression: function () { migSetCompression(); },
    migSizing: function () { migSizing(); },
    migStart: function () { migStart(); },
    migVerify: function () { migVerify(); },
    onConnectionChange: function () { onConnectionChange(); },
    openPresetModal: function () { openPresetModal(); },
    orphanScan: function () { orphanScan(); },
    refreshStatus: function () { refreshStatus(); },
    runHealthCheck: function () { runHealthCheck(); },
    runRepair: function () { runRepair(); },
    saveBrokerConfig: function () { saveBrokerConfig(); },
    saveMemoryConfig: function () { saveMemoryConfig(); },
    savePreset: function () { savePreset(); },
    savePresetFromForm: function () { savePresetFromForm(); },
    showDiagnostics: function () { showDiagnostics(); },
    snapProgress: function () { snapProgress(); },
    snapToggleAuto: function () { snapToggleAuto(); },
    startAll: function () { startAll(); },
    stopAll: function () { stopAll(); },
    toggleConnType: function () { toggleConnType(); },
    triggerImportPresets: function () { triggerImportPresets(); },
    updateMemoryTotal: function () { updateMemoryTotal(); },
    confirmDeleteConnector: function (event, button) { confirmDeleteConnector(button.dataset.withTopics === 'true'); },
    migLock: function (event, button) { migLock(button.dataset.lock === 'true'); },
    handlePresetImport: function (event, input) { handlePresetImport(input); },
    // Built as HTML below: the names and the presets' places in data- attributes.
    orphanDelete: function () { orphanDelete(); },
    snapPhase: function (event, button) { snapPhase(button.dataset.name); },
    deleteTopic: function (event, button) { deleteTopic(button.dataset.topic); },
    resumeConnector: function (event, button) { resumeConnector(button.dataset.name); },
    restartConnector: function (event, button) { restartConnector(button.dataset.name); },
    deleteConnector: function (event, button) { deleteConnector(button.dataset.name); },
    createFromPreset: function (event, button) { createFromPreset(Number(button.dataset.index)); },
    editPreset: function (event, button) { editPreset(Number(button.dataset.index)); },
    deletePreset: function (event, button) { deletePreset(Number(button.dataset.index)); }
});


function log(msg) { document.getElementById('activity-log').textContent = '[' + panelTime() + '] ' + msg + '\n' + document.getElementById('activity-log').textContent; }
function logBlock(title, text) {
    const el = document.getElementById('activity-log');
    const header = '[' + panelTime() + '] ' + title + '\n';
    el.textContent = header + (text || t('kafka.empty')) + '\n' + '-'.repeat(50) + '\n' + el.textContent;
    el.scrollTop = 0;
}

async function loadKafkaSslDiag() {
    const box = document.getElementById('kafka-ssl-diag');
    box.hidden = false;
    box.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.ssl.running') + '</span>';
    try {
        const res = await fetch('/kafka_api', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': csrfToken },
            body: JSON.stringify({ action: 'mysql_ssl_diagnostics' })
        });
        const d = await res.json();
        if (!d.success || !d.diagnostics) { box.innerHTML = '<div class="alert alert-danger py-2 mb-0">' + escHtml(d.error || t('common.errorShort')) + '</div>'; return; }
        const g = d.diagnostics;
        const items = g.items || [];
        const rows = items.map(function(c) {
            const badge = !c.exists ? '<span class="badge bg-danger">' + t('kafka.ssl.missing') + '</span>'
                : c.ok ? '<span class="badge bg-success">OK</span>'
                : '<span class="badge bg-warning text-dark">' + t('kafka.ssl.problem') + '</span>';
            return '<tr><th scope="row">' + escHtml(c.label) + '</th>'
                + '<td class="small">' + escHtml(c.expiresAt || '-') + '</td>'
                + '<td>' + badge + ' <span class="text-muted small">' + escHtml(c.detail || '') + '</span></td></tr>';
        }).join('');
        const dbz = items.find(function(c){ return (c.label || '').indexOf('Debezium') >= 0; }) || {};
        box.innerHTML =
            (dbz.ok === false ? '<div class="alert alert-warning py-2 mb-2"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>' + t('kafka.ssl.dbzProblem.html', { detail: escHtml(dbz.detail || '') }) + '</div>'
                : (dbz.ok === true ? '<div class="alert alert-success py-2 mb-2"><i class="fas fa-check-circle me-1" aria-hidden="true"></i>' + t('kafka.ssl.dbzOk') + '</div>' : ''))
            + '<div class="table-responsive"><table class="table table-sm table-striped align-middle mb-2"><caption class="visually-hidden">' + t('kafka.ssl.diag') + '</caption><thead class="table-light"><tr><th scope="col">' + t('kafka.ssl.col.cert') + '</th><th scope="col">' + t('kafka.ssl.col.expires') + '</th><th scope="col">' + t('kafka.ssl.col.status') + '</th></tr></thead><tbody>' + rows + '</tbody></table></div>'
            + '<div class="small text-muted">JKS Debezium: keystore ' + (g.debeziumKeystore ? '✅' : '❌') + ' · truststore ' + (g.debeziumTruststore ? '✅' : '❌') + ' · server require_secure_transport=<code>' + escHtml((g.server || {}).require_secure_transport || '?') + '</code></div>';
    } catch (e) {
        box.innerHTML = '<div class="alert alert-danger py-2 mb-0">' + escHtml(t('common.error', { message: e.message })) + '</div>';
    }
}

// The panel's answer (PAGES-SHAPE.md): the status decides, a refusal is {"success": false, "error": text} and its text
// reaches the page; an answer that is not JSON is said by its status, never by its body. _silent stays in the page: it
// only keeps a network error out of the log during the automatic refreshes, and never goes to the server.
async function apiCall(action, params = {}) {
    const { _silent, ...rest } = params;
    try {
        const r = await fetch('/kafka_api', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': csrfToken },
            body: JSON.stringify({ action, ...rest })
        });
        const contentType = r.headers.get('content-type') || '';
        const d = contentType.includes('application/json') ? await r.json().catch(() => null) : null;
        if (d === null || typeof d !== 'object') {
            if (r.status === 401) {
                log(t('kafka.sessionExpiredReload'));
                return { success: false, error: t('kafka.sessionExpired') };
            }
            log(t('kafka.serverError', { status: r.status }));
            return { success: false, error: t('kafka.serverError', { status: r.status }) };
        }
        // A status that is not 2xx is never a success, whatever its body says (a proxy's answer is not the panel's), and its
        // reason is only a refusal's "error": a "message" there is a success's words, never said as the reason.
        if (!r.ok) return Object.assign({}, d, { success: false, error: typeof d.error === 'string' && d.error ? d.error : t('kafka.serverError', { status: r.status }) });
        return d;
    } catch (e) {
        // Don't log network errors during auto-refresh to avoid spam
        if (!_silent) {
            log(t('common.error', { message: e.message }));
        }
        return { success: false, error: e.message };
    }
}

async function refreshStatus(silent = false) {
    // Three requests one after the other: a refresh's mark (panelRepeat) goes to all three, not only the first.
    const ask = panelKeepMark(apiCall);
    if (!silent) log(t('kafka.refreshing'));
    const zk = await ask('status', { service: 'controller', _silent: silent }); updateBadge('controller-status', zk.running);
    const kf = await ask('status', { service: 'kafka', _silent: silent }); updateBadge('kafka-status', kf.running);
    const cn = await ask('status', { service: 'connect', _silent: silent }); updateBadge('connect-status', cn.running);
    // A refused reading leaves its badge "unknown"; asked by the administrator, the first refusal says why (the page's
    // own refreshes, every 20 seconds, do not pile up notices).
    const refused = [zk, kf, cn].find(r => r.success === false);
    if (refused && !silent) panelRefused(refused);
}

function updateBadge(id, running) {
    const b = document.getElementById(id);
    b.textContent = running === true ? t('kafka.running') : running === false ? t('kafka.stopped') : t('kafka.unknown');
    b.className = 'badge ' + (running === true ? 'bg-success' : running === false ? 'bg-danger' : 'bg-secondary');
}

// Kafka's services (PAGES-SHAPE.md): the server's reason said whenever it refuses or a service is not as asked, in a
// red notice (the activity log is no live region) and in the log, then the steps it ran. Until 06/12/2026 a refusal
// (another operation on Kafka running, the session ended) was said as "Start failed: " with nothing after it, and a
// failed emptying of the logs as if it were the logs.
function servicesSaid(r, doneTitle, notDoneTitle) {
    if (!r.success) {
        const said = t('common.error', { message: r.error || t('common.unknown') });
        log(said);
        panelSay('danger', said);
    }
    if (r.output) logBlock(r.success ? doneTitle : notDoneTitle, r.output);
}

async function startAll() {
    log(t('kafka.starting'));
    const r = await apiCall('start_all');
    servicesSaid(r, t('kafka.startDone'), t('kafka.startErrors'));
    panelLater(refreshStatus, 2000);
}
async function stopAll() {
    log(t('kafka.stopping'));
    const r = await apiCall('stop_all');
    servicesSaid(r, t('kafka.stopOk'), t('kafka.stopWarnings'));
    panelLater(refreshStatus, 2000);
}
async function showDiagnostics() {
    log(t('kafka.readingDiag'));
    const r = await apiCall('diagnostics');
    if (r.success) logBlock(t('kafka.diagTitle'), r.output || t('kafka.noOutput'));
    else servicesSaid(r);
}

async function clearLogs() {
    if (!await panelConfirmDanger(t('kafka.clearLogsConfirm'))) return;
    log(t('kafka.clearingLogs'));
    const r = await apiCall('clear_logs');
    if (!r.success) { servicesSaid(r); return; }
    document.getElementById('activity-log').textContent = t('kafka.ready');
    logBlock(t('kafka.clearLogsTitle'), r.output || t('kafka.done'));
}

async function runHealthCheck() {
    const el = document.getElementById('health-result');
    el.innerHTML = '<div class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.health.running') + '</div>';
    const r = await apiCall('health_check');
    if (!r.success || !Array.isArray(r.checks)) {
        el.innerHTML = '<div class="text-danger" role="alert">' + escHtml(t('common.error', { message: r.error || t('kafka.noData') })) + '</div>';
        return;
    }
    const table = checksTable(r.checks, t('kafka.health.title'));
    const { ok, warn, fail } = table;
    el.innerHTML =
        '<div class="mb-2">'
        + '<span class="badge bg-success me-1">' + ok + ' OK</span>'
        + '<span class="badge bg-warning text-dark me-1">' + tn('kafka.mig.warnings', warn) + '</span>'
        + '<span class="badge bg-danger">' + tn('kafka.mig.problems', fail) + '</span>'
        + (fail > 0 ? '<span class="ms-2 small text-danger">' + t('kafka.health.pressRepair') + '</span>' : '')
        + '</div>'
        + table.html;
    log(t('kafka.health.log', { ok: ok, warnings: tn('kafka.mig.warnings', warn), problems: tn('kafka.mig.problems', fail) }));
}

// ---------- Kafka maintenance and upgrade ----------
/**
 * A list of checks (the health check's, the move's) as a table: each row's outcome said in words as well as by its
 * icon's colour (rule r9), its headers and caption for screen readers. Until 06/12/2026 the outcome was only the colour
 * of an icon hidden from them. Returns {html, ok, warn, fail}.
 */
function checksTable(checks, caption) {
    let ok = 0, warn = 0, fail = 0, rows = '';
    checks.forEach(ch => {
        const kind = ch.status === 'ok' ? 'ok' : ch.status === 'warn' ? 'warn' : 'fail';
        if (kind === 'ok') ok++; else if (kind === 'warn') warn++; else fail++;
        const color = kind === 'ok' ? 'success' : kind === 'warn' ? 'warning' : 'danger';
        const icon = kind === 'ok' ? 'check-circle' : kind === 'warn' ? 'exclamation-triangle' : 'times-circle';
        rows += '<tr><td class="col-tight"><i class="fas fa-' + icon + ' text-' + color + '" aria-hidden="true"></i>'
              + '<span class="visually-hidden">' + escHtml(t('kafka.check.' + kind)) + '</span></td>'
              + '<th scope="row" class="col-30 fw-normal">' + escHtml(ch.name) + '</th>'
              + '<td class="small text-muted break-all">' + escHtml(ch.detail || '') + '</td></tr>';
    });
    const html = '<table class="table table-sm align-middle mb-0"><caption class="visually-hidden">' + escHtml(caption) + '</caption>'
        + '<thead class="visually-hidden"><tr><th scope="col">' + escHtml(t('kafka.check.colOutcome')) + '</th><th scope="col">'
        + escHtml(t('kafka.check.colCheck')) + '</th><th scope="col">' + escHtml(t('kafka.check.colDetail')) + '</th></tr></thead>'
        + '<tbody>' + rows + '</tbody></table>';
    return { html, ok, warn, fail };
}

function migRenderChecks(el, checks, caption) {
    const table = checksTable(checks, caption);
    el.innerHTML = '<div class="mb-2">'
        + '<span class="badge bg-success me-1">' + table.ok + ' OK</span>'
        + '<span class="badge bg-warning text-dark me-1">' + tn('kafka.mig.warnings', table.warn) + '</span>'
        + '<span class="badge bg-danger">' + tn('kafka.mig.blocking', table.fail) + '</span></div>'
        + table.html;
    return table.fail;
}

// ---------- Snapshot progress ----------
let snapTimer = null;
let snapBusy = false;

function snapToggleAuto() {
    const on = document.getElementById('snapAuto').checked;
    if (snapTimer) { clearInterval(snapTimer); snapTimer = null; }
    if (on) { snapProgress(); snapTimer = panelRepeat(() => snapProgress(true), 30000); }
}

// Stop the timer if the tab is closed or hidden: an interval forgotten
// in a background tab would keep querying the server forever.
window.addEventListener('beforeunload', () => { if (snapTimer) clearInterval(snapTimer); });
document.addEventListener('visibilitychange', () => {
    if (document.hidden && snapTimer) { clearInterval(snapTimer); snapTimer = null;
        const cb = document.getElementById('snapAuto'); if (cb) cb.checked = false; }
});

async function orphanScan() {
    const el = document.getElementById('orphan-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.orphan.scanning');
    const r = await apiCall('orphan_topics', { _silent: true });
    if (!r.success) { el.innerHTML = '<div class="text-danger" role="alert">' + escHtml(r.error || t('kafka.error')) + '</div>'; return; }
    if (r.noConnector) {
        el.innerHTML = '<div class="alert alert-info py-2 small mb-0"><i class="fas fa-info-circle me-1" aria-hidden="true"></i>'
            + escHtml(t('kafka.orphan.noConnector')) + '</div>';
        return;
    }
    if (!r.orphans.length) {
        el.innerHTML = '<div class="alert alert-success py-2 small mb-0"><i class="fas fa-check me-1" aria-hidden="true"></i>'
            + escHtml(t('kafka.orphan.none', { n: r.live })) + '</div>';
        return;
    }
    let li = '';
    r.orphans.forEach(orphan => { li += '<li><code>' + escHtml(orphan) + '</code></li>'; });
    el.innerHTML = '<div class="alert alert-warning py-2 small">'
        + '<strong>' + escHtml(tn('kafka.orphan.count', r.orphans.length)) + '</strong> — ' + escHtml(t('kafka.orphan.explain', { n: r.live })) + '</div>'
        + '<ul class="small scroll-240">' + li + '</ul>'
        + '<button class="btn btn-sm btn-danger" data-action="orphanDelete"><i class="fas fa-trash me-1" aria-hidden="true"></i>' + t('kafka.orphan.delete') + '</button>';
}

async function orphanDelete() {
    if (!await panelConfirmDanger(t('kafka.orphan.confirm'))) return;
    const el = document.getElementById('snap-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.orphan.deleting');
    const r = await apiCall('orphan_topics_delete', { confirm: 'DELETE', _silent: true });
    // The list shown before is no longer the server's: it goes, whatever the outcome. Refused or not all deleted: the
    // server's reason (role=alert) and its steps.
    document.getElementById('orphan-result').innerHTML = '';
    el.innerHTML = (r.success
            ? '<div class="alert alert-success py-2 small" role="status">' + escHtml(t('kafka.orphan.result', { ok: r.deleted })) + '</div>'
            : '<div class="alert alert-danger py-2 small" role="alert">' + escHtml(t('common.error', { message: r.error || t('common.unknown') })) + '</div>')
        + (r.output ? '<pre class="bg-dark text-light p-2 small mb-2 log-240">' + escHtml(r.output) + '</pre>' : '')
        + '<button class="btn btn-sm btn-outline-primary" data-action="snapProgress"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>' + t('kafka.snap.reread') + '</button>';
}

async function snapPhase(name) {
    const el = document.getElementById('phase-' + name);
    if (!el) return;
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.snap.readingOffsets');
    const r = await apiCall('snapshot_phase', { connector: name, _silent: true });
    if (!r.success) { el.innerHTML = '<span class="text-danger small" role="alert">' + escHtml(r.error || t('kafka.error')) + '</span>'; return; }
    const ok = r.phaseCode === 'streaming';
    el.innerHTML = '<span class="badge bg-' + (ok ? 'success' : (r.phaseCode === 'snapshot' ? 'info' : 'secondary')) + '">'
        + '<i class="fas fa-flag me-1" aria-hidden="true"></i>' + escHtml(t('kafka.snap.phase', { phase: r.phase })) + '</span>'
        + (r.cached ? '<span class="small text-muted ms-2">' + t('kafka.snap.cached') + '</span>' : '');
}

async function snapProgress(silent) {
    if (snapBusy) return;   // never queue one request on top of another
    snapBusy = true;
    const el = document.getElementById('snap-result');
    if (!silent) el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.snap.reading');
    let r;
    try { r = await apiCall('snapshot_progress', { _silent: true }); }
    finally { snapBusy = false; }
    if (!r.success) { el.innerHTML = '<div class="text-danger" role="alert">' + escHtml(r.error || t('kafka.error')) + '</div>'; return; }

    // A size the server could not measure is not there: said as unknown, never as 0.
    const gb = m => typeof m === 'number' && m >= 0 ? (m / 1024).toFixed(1) + ' GB' : '?';
    let html = '';

    (r.connectors || []).forEach(c => {
        const pct = c.percent;
        const done = pct >= 100;
        // Server numbers: escaped (security review 01/12/2026).
        const bar = pct < 0 ? '' :
            '<div class="progress progress-20 mb-1">'
            + '<div class="progress-bar ' + (done ? 'bg-success' : 'progress-bar-striped progress-bar-animated')
            + '" data-width="' + escHtml(String(pct)) + '">' + escHtml(String(pct)) + '%</div></div>';
        const stCls = c.connectorState === 'RUNNING' ? 'success' : (c.connectorState === 'FAILED' ? 'danger' : 'secondary');
        html += '<div class="mb-3">'
            + '<div class="d-flex justify-content-between align-items-center mb-1">'
            + '<strong class="small">' + escHtml(c.name) + '</strong>'
            + '<span><span class="badge bg-' + stCls + ' me-1">' + escHtml(c.connectorState || '?') + '</span>'
            + '<span class="badge bg-secondary">task ' + escHtml(c.taskState || '?') + '</span></span></div>'
            + bar
            + '<div class="small text-muted">' + t('kafka.snap.topicsOf.html', { created: escHtml(String(c.topicsCreated)),
                expected: escHtml(String(c.tablesExpected)), prefix: escHtml(c.topicPrefix || '?') }) + '</div>'
            + '<div class="mt-1" id="phase-' + escHtml(c.name) + '">'
            + '<button class="btn btn-sm btn-outline-primary" data-action="snapPhase" data-name="' + escHtml(c.name) + '">'
            + '<i class="fas fa-flag me-1" aria-hidden="true"></i>' + t('kafka.snap.detectPhase') + '</button></div>'
            + (c.trace ? '<div class="alert alert-danger small py-1 mt-1 mb-0">' + escHtml(c.trace.substring(0, 400)) + '</div>' : '')
            + '</div>';
    });

    if (!(r.connectors || []).length) html += '<div class="text-muted small mb-2">' + t('kafka.snap.noConnectors') + '</div>';

    html += '<table class="table table-sm mb-2"><caption class="visually-hidden">' + escHtml(t('kafka.snap.spaceCaption')) + '</caption><tbody>'
        + '<tr><th scope="row" class="col-40 fw-normal">' + t('kafka.snap.diskData') + '</th><td>' + gb(r.kafkaDataMb) + '</td></tr>'
        + '<tr><th scope="row" class="fw-normal">' + t('kafka.snap.free') + '</th><td>' + gb(r.freeMb) + ' <span class="text-muted small">'
        + escHtml(t('kafka.snap.fsUsed', { pct: typeof r.usedPercent === 'number' ? r.usedPercent + '%' : '?' })) + '</span></td></tr>'
        + '</tbody></table>';

    if (r.cached) {
        html += '<div class="small text-muted mb-1"><i class="fas fa-clock me-1" aria-hidden="true"></i>' + escHtml(t('kafka.snap.cacheAge', { s: r.ageSeconds })) + '</div>';
    }
    if (r.phaseLog) {
        html += '<div class="small text-muted mb-1">' + t('kafka.snap.lastLines') + '</div>'
            + '<pre class="bg-dark text-light p-2 small mb-0 log-180">'
            + escHtml(r.phaseLog) + '</pre>';
    }
    el.innerHTML = html;
}

async function migLock(lock) {
    const el = document.getElementById('mig-sizing');
    if (!lock && !await panelConfirm(t('kafka.mig.unlockConfirm'))) return;
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + (lock ? t('kafka.mig.locking') : t('kafka.mig.unlocking'));
    const r = await apiCall('migration_lock_packages', { lock: lock, _silent: true });
    // Refused or not done: the server's reason (role=alert) and the step's output; the lock's state only when it is the one asked.
    const steps = r.output ? '<pre class="bg-dark text-light p-2 small mb-0 log-180">' + escHtml(r.output) + '</pre>' : '';
    if (!r.success) {
        el.innerHTML = '<div class="text-danger mb-1" role="alert"><i class="fas fa-times me-1" aria-hidden="true"></i>'
            + escHtml(t('common.error', { message: r.error || t('common.unknown') })) + '</div>' + steps;
        log('pkg lock: ' + (r.error || t('common.unknown')));
        return;
    }
    el.innerHTML = '<div class="text-success mb-1" role="status"><i class="fas fa-' + (r.locked ? 'lock' : 'lock-open') + ' me-1" aria-hidden="true"></i>'
        + (r.locked ? t('kafka.mig.locked') : t('kafka.mig.unlocked')) + '</div>' + steps;
    log('pkg lock: ' + (r.locked ? t('kafka.mig.lockOn') : t('kafka.mig.lockOff')));
}

async function migSetCompression() {
    const algo = document.getElementById('mig-compression').value;
    const el = document.getElementById('mig-sizing');
    if (algo && !await panelConfirm(t('kafka.mig.compressionConfirm', { algo: algo }))) {
        document.getElementById('mig-compression').value = '';
        return;
    }
    const r = await apiCall('migration_set_compression', { type: algo, _silent: true });
    if (!r.success) {
        el.innerHTML = '<div class="text-danger" role="alert">' + escHtml(t('common.error', { message: r.error || t('common.unknown') })) + '</div>';
        log(t('common.error', { message: r.error || t('common.unknown') }));
        return;
    }
    el.innerHTML = '<div class="text-success" role="status">' + escHtml(r.output || '') + '</div>';
    log(t('kafka.mig.compressionLog', { algo: algo || t('kafka.mig.noCompression') }));
}

async function migSizing() {
    const el = document.getElementById('mig-sizing');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.mig.measuring');
    const r = await apiCall('migration_sizing');
    if (!r.success) { el.innerHTML = '<span class="text-danger" role="alert">' + escHtml(t('common.error', { message: r.error || t('common.unknown') })) + '</span>'; return; }
    const gb = m => (m / 1024).toFixed(1) + ' GB';
    const cls = r.verdict === 'ok' ? 'success' : (r.verdict === 'tight' ? 'warning' : 'danger');
    const msg = r.verdict === 'ok' ? t('kafka.mig.sizeOk')
              : (r.verdict === 'tight' ? t('kafka.mig.sizeTight') : t('kafka.mig.sizeNo'));
    document.getElementById('mig-compression').value = r.compression || '';
    el.innerHTML = '<div class="alert alert-' + cls + ' py-2 mb-1 small"><strong>' + msg + '</strong></div>'
        + '<table class="table table-sm mb-0"><caption class="visually-hidden">' + t('kafka.mig.title') + '</caption><tbody>'
        + '<tr><td>' + t('kafka.mig.dbMeasured') + '</td><td><code>' + escHtml(r.database) + '</code></td></tr>'
        + '<tr><td>' + t('kafka.mig.currentSize') + '</td><td>' + gb(r.dbMb) + '</td></tr>'
        + '<tr><td>' + t('kafka.mig.estimate') + '</td><td>' + gb(r.estLowMb) + ' – ' + gb(r.estHighMb)
        + (r.compression ? ' <span class="badge bg-success">' + escHtml(t('kafka.mig.compressionBadge', { algo: r.compression })) + '</span>' : ' <span class="badge bg-secondary">' + t('kafka.mig.noCompressionBadge') + '</span>') + '</td></tr>'
        + '<tr><td>' + t('kafka.mig.freeVarDb') + '</td><td>' + gb(r.freeMb) + '</td></tr>'
        + '</tbody></table>'
        + '<div class="small text-muted mt-1">' + t('kafka.mig.estimateNote') + '</div>';
    log(t('kafka.mig.sizingLog', { db: gb(r.dbMb), free: gb(r.freeMb), verdict: r.verdict }));
}

async function migPreflight() {
    const el = document.getElementById('mig-preflight');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.mig.checking');
    const r = await apiCall('migration_preflight');
    if (!r.success || !Array.isArray(r.checks)) { el.innerHTML = '<span class="text-danger" role="alert">' + escHtml(t('common.error', { message: r.error || t('kafka.noData') })) + '</span>'; return; }
    const fail = migRenderChecks(el, r.checks, t('kafka.mig.step1'));
    log(t('kafka.mig.preflightLog', { result: fail === 0 ? t('kafka.mig.noBlock') : tn('kafka.mig.blockingProblems', fail) }));
}

async function migBackup() {
    const el = document.getElementById('mig-backup');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.mig.backingUp');
    const r = await apiCall('migration_backup', { _silent: true });
    if (!r.success) { el.innerHTML = '<span class="text-danger" role="alert">' + escHtml(t('common.error', { message: r.error || t('common.unknown') })) + '</span>'; return; }
    el.innerHTML = '<div class="text-success mb-1"><i class="fas fa-check me-1" aria-hidden="true"></i>' + t('kafka.mig.backupDone.html', { dir: escHtml(r.dir) }) + ' — '
        + escHtml(tn('kafka.mig.connectorsSaved', r.connectorsSaved)) + '</div>'
        + '<pre class="bg-dark text-light p-2 small mb-0 log-200">' + escHtml(r.output || '') + '</pre>';
    log(t('kafka.mig.backupLog', { dir: r.dir }));
}

async function migStart() {
    if (!await panelConfirmDanger(t('kafka.mig.startConfirm'))) return;
    const el = document.getElementById('mig-run');
    const pre = document.getElementById('mig-log');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.mig.starting');
    const r = await apiCall('migration_start', { confirm: 'MIGRATE', _silent: true });
    if (!r.success) {
        el.innerHTML = '<div class="alert alert-danger small py-2 mb-0" role="alert"><strong>' + t('kafka.mig.notStarted') + '</strong><br>' + escHtml(r.error || t('common.unknown')).replace(/\n/g, '<br>') + '</div>';
        return;
    }
    el.innerHTML = '<span class="text-info"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('kafka.mig.running', { job: r.jobId })) + '</span>';
    pre.style.display = 'block';
    log(t('kafka.mig.startedLog', { dir: r.backupDir }));
    migPollJob(r.jobId, el, pre);
}

// A job's state asked every two seconds until it ends; a refusal (a job no longer known: the panel restarted) ends the
// asking, said where the job's state goes (until 06/12/2026 the page asked again for ever).
function jobNotFollowed(s, el) {
    if (s.success) return false;
    el.innerHTML = '<span class="text-danger" role="alert"><i class="fas fa-times me-1" aria-hidden="true"></i>'
        + escHtml(t('common.error', { message: s.error || t('common.unknown') })) + '</span>';
    return true;
}

async function migPollJob(jobId, el, pre) {
    const s = await apiCall('kafka_job_status', { jobId: jobId, _silent: true });
    if (jobNotFollowed(s, el)) return;
    if (s.job) {
        pre.textContent = s.job.consoleLog || '';
        pre.scrollTop = pre.scrollHeight;
        if (s.job.status === 'completed') {
            el.innerHTML = '<span class="text-success"><i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('kafka.mig.completed', { s: (s.job.elapsedSeconds || 0) })) + '</span>';
            log(t('kafka.mig.completedLog'));
            return;
        }
        if (s.job.status === 'error') {
            el.innerHTML = '<span class="text-danger"><i class="fas fa-times me-1" aria-hidden="true"></i>' + escHtml(t('kafka.mig.failed', { error: s.job.errorMessage || '?' })) + '</span>';
            log(t('kafka.mig.failedLog'));
            return;
        }
    }
    panelLater(() => migPollJob(jobId, el, pre), 2000);
}

// A connector's deletion with its topics runs as a job of its own (delete_connector answers its id): asked every two
// seconds until it ends, its end said in the activity log, the lists read again. Until 18/12/2026 the page called a
// function no script declared: the deletion stopped there with an error, never followed, the lists not read again.
async function pollKafkaJob(jobId) {
    const s = await apiCall('kafka_job_status', { jobId: jobId, _silent: true });
    if (!s.success) {
        log(t('common.error', { message: s.error || t('common.unknown') }));
        loadConnectors();
        loadTopics();
        return;
    }
    const j = s.job;
    if (j && (j.status === 'completed' || j.status === 'error')) {
        log(j.status === 'completed' ? t('kafka.conn.jobDone', { job: jobId })
            : t('kafka.conn.jobFailed', { job: jobId, error: j.errorMessage || t('common.unknown') }));
        loadConnectors();
        loadTopics();
        return;
    }
    panelLater(() => pollKafkaJob(jobId), 2000);
}

async function kafkaUpgrade4x() {
    if (!await panelConfirmDanger(t('kafka.up.confirm'))) return;
    const el = document.getElementById('mig-upgrade');
    const pre = document.getElementById('mig-upgrade-log');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.mig.starting');
    const r = await apiCall('kafka_upgrade_4x', { confirm: 'UPGRADE-KAFKA', _silent: true });
    if (!r.success) {
        el.innerHTML = '<div class="alert alert-danger small py-2 mb-0" role="alert"><strong>' + t('kafka.up.notStarted') + '</strong><br>' + escHtml(r.error || t('common.unknown')).replace(/\n/g, '<br>') + '</div>';
        return;
    }
    el.innerHTML = '<span class="text-info"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.up.running') + '</span>';
    pre.style.display = 'block';
    migPollJob(r.jobId, el, pre);
}

async function migVerify() {
    const el = document.getElementById('mig-verify');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.mig.verifying');
    const r = await apiCall('migration_verify');
    if (!r.success || !Array.isArray(r.checks)) { el.innerHTML = '<span class="text-danger" role="alert">' + escHtml(t('common.error', { message: r.error || t('kafka.noData') })) + '</span>'; return; }
    const fail = migRenderChecks(el, r.checks, t('kafka.mig.step4'));
    log(t('kafka.mig.verifyLog', { result: fail === 0 ? t('kafka.mig.allGood') : tn('kafka.mig.problems', fail) }));
    refreshStatus(true);
}

async function migRestore() {
    if (!await panelConfirmDanger(t('kafka.mig.restoreConfirm'))) return;
    const el = document.getElementById('mig-verify');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.mig.restoring');
    const r = await apiCall('migration_restore_connectors', { _silent: true });
    const steps = r.output ? '<pre class="bg-dark text-light p-2 small mb-0 log-200">' + escHtml(r.output) + '</pre>' : '';
    if (!r.success) {
        el.innerHTML = '<div class="text-danger mb-1" role="alert"><i class="fas fa-times me-1" aria-hidden="true"></i>'
            + escHtml(t('common.error', { message: r.error || t('common.unknown') })) + '</div>' + steps;
        log(t('common.error', { message: r.error || t('common.unknown') }));
        return;
    }
    el.innerHTML = '<div class="text-success mb-1" role="status"><i class="fas fa-check me-1" aria-hidden="true"></i>'
        + escHtml(t('kafka.mig.restoreResult', { ok: r.restored, already: r.already })) + '</div>' + steps;
    log(t('kafka.mig.restoreLog', { ok: r.restored, already: r.already }));
}
        // ---------- Kafka uninstalled (KafkaUninstall) ----------
        async function kafkaUninstall() {
            const el = document.getElementById('kafka-uninstall-run');
            const pre = document.getElementById('kafka-uninstall-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('kafka.un.reading'));
            const p = await apiCall('kafka_uninstall_preview');
            el.innerHTML = '';
            if (!p.success) { el.innerHTML = '<span class="text-danger" role="alert">' + escHtml(t('common.error', { message: p.error || t('common.unknown') })) + '</span>'; return; }
            const lines = [
                t('kafka.un.intro'),
                p.connectors === null ? t('kafka.un.connectorsUnknown') : t('kafka.un.connectors', { n: p.connectors.length }),
                t('kafka.un.packages', { list: p.packages.length ? p.packages.join(', ') : t('kafka.un.none') }),
                t('kafka.un.paths', { list: p.paths.length ? p.paths.join(', ') : t('kafka.un.none') }),
                p.hostsLines.length ? t('kafka.un.hosts', { list: p.hostsLines.join(', ') }) : t('kafka.un.hostsNone'),
                t('kafka.un.keeps') + (p.backups ? ' ' + t('kafka.un.backups') : '')
            ];
            const word = 'UNINSTALL-KAFKA';
            const typed = await panelAsk({ title: t('kafka.un.title'), text: lines.join('\n'), danger: true, confirm: t('kafka.un.go'),
                                           input: { label: t('kafka.un.type', { word: word }), value: '' } });
            if (typed !== word) { if (typed) el.innerHTML = '<span class="text-danger" role="alert">' + escHtml(t('kafka.un.wrongWord', { word: word })) + '</span>'; return; }
            const r = await apiCall('kafka_uninstall', { confirm: typed, _silent: true });
            if (!r.success) { el.innerHTML = '<div class="alert alert-danger small py-2 mb-0" role="alert">' + escHtml(t('kafka.un.notStarted', { error: r.error || t('common.unknown') })) + '</div>'; return; }
            el.innerHTML = '<span class="text-info"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('kafka.un.running')) + '</span>';
            pre.style.display = 'block';
            kafkaUninstallPoll(r.jobId, el, pre);
        }

        async function kafkaUninstallPoll(jobId, el, pre) {
            const s = await apiCall('kafka_job_status', { jobId: jobId, _silent: true });
            if (jobNotFollowed(s, el)) return;
            if (s.job) {
                pre.textContent = s.job.consoleLog || '';
                pre.scrollTop = pre.scrollHeight;
                if (s.job.status === 'completed') {
                    el.innerHTML = '<span class="text-success"><i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('kafka.un.done')) + '</span>';
                    return;
                }
                if (s.job.status === 'error') {
                    el.innerHTML = '<span class="text-danger"><i class="fas fa-times me-1" aria-hidden="true"></i>' + escHtml(t('kafka.un.failed', { error: s.job.errorMessage || '?' })) + '</span>';
                    return;
                }
            }
            panelLater(() => kafkaUninstallPoll(jobId, el, pre), 2000);
        }

async function runRepair() {
    if (!await panelConfirm(t('kafka.repairConfirm'))) return;
    log(t('kafka.repairing'));
    const r = await apiCall('repair');
    servicesSaid(r, t('kafka.repairTitle'), t('kafka.repairTitle'));
    panelLater(() => { runHealthCheck(); refreshStatus(); }, 2000);
}

// Kafka's settings (PAGES-SHAPE.md): the values the server reads, or its reason when it cannot; the values sent as they
// are written in the fields, which the server refuses with its reason when they are not whole numbers in range (rule
// r4). Until 06/12/2026 a failed reading put default values in the fields, and an empty field sent 20 MB or 1024 MB.
function settingsSaid(resultDiv, r, savedText) {
    if (r.success) {
        resultDiv.innerHTML = '<div class="alert alert-success" role="status"><i class="fas fa-check me-1" aria-hidden="true"></i>'
            + escHtml(r.unchanged ? r.message : savedText) + '</div>';
    } else {
        resultDiv.innerHTML = '<div class="alert alert-danger" role="alert"><i class="fas fa-times me-1" aria-hidden="true"></i>'
            + escHtml(t('common.error', { message: r.error || t('common.unknown') })) + '</div>';
        log(t('common.error', { message: r.error || t('common.unknown') }));
    }
}

function settingsNotRead(resultDiv, r, ids) {
    ids.forEach(id => { document.getElementById(id).value = ''; });
    resultDiv.innerHTML = '<div class="text-danger small" role="alert"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>'
        + escHtml(r.error || t('common.unknown')) + '</div>';
}

// Broker Configuration
async function loadBrokerConfig() {
    const resultDiv = document.getElementById('brokerConfigResult');
    resultDiv.innerHTML = '<div class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.cfg.loading') + '</div>';
    const r = await apiCall('get_broker_config');
    if (r.success) {
        document.getElementById('brokerMessageMaxBytes').value = r.messageMaxBytes;
        document.getElementById('brokerReplicaFetchMaxBytes').value = r.replicaFetchMaxBytes;
        resultDiv.innerHTML = '<div class="text-success small"><i class="fas fa-check me-1" aria-hidden="true"></i>' + t('kafka.cfg.loaded') + '</div>';
        setTimeout(() => resultDiv.innerHTML = '', 3000);
    } else {
        settingsNotRead(resultDiv, r, ['brokerMessageMaxBytes', 'brokerReplicaFetchMaxBytes']);
    }
}

async function saveBrokerConfig() {
    const msgMax = document.getElementById('brokerMessageMaxBytes').value;
    const repMax = document.getElementById('brokerReplicaFetchMaxBytes').value;

    if (/^[0-9]+$/.test(msgMax) && /^[0-9]+$/.test(repMax) && Number(repMax) < Number(msgMax)) {
        panelSay('warning', t('kafka.cfg.replicaTooSmall'));
        return;
    }

    if (!await panelConfirmDanger(t('kafka.cfg.brokerConfirm'))) {
        return;
    }

    const resultDiv = document.getElementById('brokerConfigResult');
    resultDiv.innerHTML = '<div class="text-info"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.cfg.saving') + '</div>';
    log(t('kafka.cfg.brokerSaving'));

    const r = await apiCall('update_broker_config', { messageMaxBytes: msgMax, replicaFetchMaxBytes: repMax });
    settingsSaid(resultDiv, r, t('kafka.cfg.brokerSaved'));
    if (r.success && !r.unchanged) {
        log(t('kafka.cfg.brokerSavedLog'));
        panelLater(refreshStatus, 3000);
    }
}

// Memory Configuration
// The most the two heaps may take together on this machine, as the server said it (null when it did not).
let memoryMostMb = null;

/** Each reading of the memory: the "loaded" word goes 3 seconds later only if no later reading said something else. */
let memoryReadings = 0;

/**
 * The heaps of the panel's record, or, when the panel has not set them (Kafka installed by FreeBSD Web Panel), the ones
 * its installation gives this machine, offered with the words why; heaps in the record that Kafka does not start with
 * are said as such (both until 20/12/2026 a red error saying Kafka was not installed by the panel, or nothing said).
 */
async function loadMemoryConfig() {
    const resultDiv = document.getElementById('memoryConfigResult');
    const reading = ++memoryReadings;
    resultDiv.innerHTML = '<div class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('common.loading') + '</div>';
    const r = await apiCall('get_memory_config');
    if (r.success) {
        const offered = Number.isInteger(r.connectHeapMb) && Number.isInteger(r.brokerHeapMb);
        document.getElementById('connectHeapMb').value = offered ? r.connectHeapMb : '';
        document.getElementById('brokerHeapMb').value = offered ? r.brokerHeapMb : '';
        memoryMostMb = Number.isInteger(r.maxTotalMb) ? r.maxTotalMb : null;
        if (r.set === false || r.inUse === false) {
            const said = r.set === false ? t('kafka.memory.notSet') + (offered ? ' ' + t('kafka.memory.notSetOffered') : '') : t('kafka.memory.notInUse');
            resultDiv.innerHTML = '<div class="alert alert-info py-2 small mb-0" role="status"><i class="fas fa-info-circle me-1" aria-hidden="true"></i>'
                + escHtml(said) + '</div>';
        } else {
            resultDiv.innerHTML = '<div class="text-success small"><i class="fas fa-check me-1" aria-hidden="true"></i>' + t('kafka.cfg.loaded') + '</div>';
            setTimeout(() => { if (reading === memoryReadings) resultDiv.innerHTML = ''; }, 3000);
        }
    } else {
        memoryMostMb = null;
        settingsNotRead(resultDiv, r, ['connectHeapMb', 'brokerHeapMb']);
    }
    updateMemoryTotal();
}

/**
 * The two heaps added up while they are typed, with the most this machine allows (in words, red when over it: the
 * server refuses it); nothing shown while one of them is not a whole number.
 */
function updateMemoryTotal() {
    const connect = document.getElementById('connectHeapMb').value;
    const broker = document.getElementById('brokerHeapMb').value;
    const totalDiv = document.getElementById('memoryTotalDisplay');
    if (!/^[0-9]+$/.test(connect) || !/^[0-9]+$/.test(broker)) {
        totalDiv.textContent = '';
        return;
    }
    const total = Number(connect) + Number(broker);
    const over = memoryMostMb !== null && total > memoryMostMb;
    totalDiv.innerHTML = '<i class="fas fa-calculator me-1" aria-hidden="true"></i>' + t('kafka.memory.total.html', { mb: total, gb: (total / 1024).toFixed(1) })
        + (memoryMostMb === null ? '' : ' ' + escHtml(t(over ? 'kafka.memory.overMost' : 'kafka.memory.most', { max: memoryMostMb })));
    totalDiv.className = over ? 'text-danger mt-2' : 'text-info mt-2';
}

async function saveMemoryConfig() {
    const connect = document.getElementById('connectHeapMb').value;
    const broker = document.getElementById('brokerHeapMb').value;

    if (!await panelConfirm(t('kafka.memory.confirm'))) {
        return;
    }

    const resultDiv = document.getElementById('memoryConfigResult');
    resultDiv.innerHTML = '<div class="text-info"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('kafka.cfg.saving') + '</div>';
    log(t('kafka.memory.saving'));

    const r = await apiCall('update_memory_config', { connectHeapMb: connect, brokerHeapMb: broker });
    settingsSaid(resultDiv, r, t('kafka.memory.saved'));
    if (r.success && !r.unchanged) {
        log(t('kafka.memory.savedLog'));
        panelLater(refreshStatus, 5000);
    }
}

// Derive topic prefix from connector name if not stored in SQLite
// e.g. "mysql-db_shop-connector-1774299711886" -> "db_shop"
function deriveTopicPrefix(c) {
    if (c.topicPrefix) return c.topicPrefix;
    const m = c.name.match(/^mysql-(.+)-connector(?:-[0-9]+)?$/);
    return m ? m[1] : '';
}

async function loadTopics() {
    const r = await apiCall('list_topics');
    // Kafka not running, or its tool failing: said, never shown as "no topics".
    if (panelRefused(r, document.getElementById('topics-list'))) return;
    if (!r.topics?.length) {
        document.getElementById('topics-list').innerHTML = '<p class="text-muted">' + t('kafka.topics.none') + '</p>';
        return;
    }
    const topics = r.topics;
    const topicItem = (topic) => {
        const isSystem = topic.startsWith('__') || topic.startsWith('connect-');
        const deleteBtn = isSystem
            ? '<span class="badge bg-secondary ms-1" title="' + escHtml(t('kafka.topics.systemTitle')) + '"><i class="fas fa-gear me-1" aria-hidden="true"></i>' + t('kafka.topics.system') + '</span>'
            : '<button class="btn btn-danger btn-sm ms-1" data-topic="' + escHtml(topic) + '" data-action="deleteTopic" title="' + escHtml(t('common.delete')) + '" aria-label="' + escHtml(t('kafka.topics.deleteOf', { name: topic })) + '"><i class="fas fa-trash" aria-hidden="true"></i></button>';
        return '<div class="d-flex align-items-center justify-content-between mb-1"><span class="badge topic-badge">' + escHtml(topic) + '</span>' + deleteBtn + '</div>';
    };

    // Build prefix map: prefix -> connector
    const prefixMap = [];
    for (const c of connectorMetadata) {
        const prefix = deriveTopicPrefix(c);
        if (prefix) prefixMap.push({ prefix, c });
    }

    const groups = {}; // connectorName -> []
    const internalTopics = [];
    const ungrouped = [];

    for (const topic of topics) {
        if (topic.startsWith('__') || topic.startsWith('connect-')) { internalTopics.push(topic); continue; }
        let matched = false;
        for (const { prefix, c } of prefixMap) {
            // Match data topics: prefix.database.table
            // Match schema changes: schema-changes.prefix
            if (topic.startsWith(prefix + '.') || topic === 'schema-changes.' + prefix) {
                if (!groups[c.name]) groups[c.name] = [];
                groups[c.name].push(topic);
                matched = true; break;
            }
        }
        if (!matched) ungrouped.push(topic);
    }

    let html = '';

    // Per-connector groups
    for (const c of connectorMetadata) {
        if (!groups[c.name]?.length) continue;
        const prefix = deriveTopicPrefix(c);
        const label = c.databaseName ? escHtml(c.databaseName) : escHtml(prefix || c.name);
        const descBadge = c.description ? ' <span class="text-muted small ms-1"><i class="fas fa-tag me-1" aria-hidden="true"></i>' + escHtml(c.description) + '</span>' : '';
        const dbBadge = '';
        const colId = 'grp-' + prefix.replace(/[^a-z0-9]/gi, '_');
        html += '<div class="mb-3 border rounded p-2">';
        html += '<button class="btn btn-link text-start fw-semibold p-0 w-100 text-decoration-none" data-bs-toggle="collapse" data-bs-target="#' + colId + '">' +
            '<i class="fas fa-plug me-1 text-success" aria-hidden="true"></i>' + label + descBadge +
            ' <i class="fas fa-chevron-down ms-1 icon-small" aria-hidden="true"></i></button>';
        html += '<div class="collapse show mt-2" id="' + colId + '">';
        html += groups[c.name].map(topicItem).join('');
        html += '</div></div>';
    }

    // Ungrouped data topics
    if (ungrouped.length) {
        html += '<div class="mb-3"><div class="fw-semibold mb-1 text-muted">' + t('kafka.topics.ungrouped') + '</div>';
        html += ungrouped.map(topicItem).join('') + '</div>';
    }

    // Internal topics (collapsible)
    if (internalTopics.length) {
        html += '<div class="mb-2">' +
            '<button class="btn btn-sm btn-outline-secondary w-100 text-start" data-bs-toggle="collapse" data-bs-target="#it-collapse">' +
            '<i class="fas fa-cogs me-1" aria-hidden="true"></i>' + t('kafka.topics.internal', { n: internalTopics.length }) +
            '</button><div class="collapse mt-1" id="it-collapse">' +
            internalTopics.map(topicItem).join('') + '</div></div>';
    }

    document.getElementById('topics-list').innerHTML = html || '<p class="text-muted">' + t('kafka.topics.none') + '</p>';
}

async function createTopic() {
    const name = document.getElementById('newTopicName').value.trim();
    if (!name) { panelSay('warning', t('kafka.topics.nameRequired')); return; }
    if (!/^[a-zA-Z0-9._-]+$/.test(name)) { panelSay('warning', t('kafka.topics.nameInvalid')); return; }
    log(t('kafka.topics.creating', { name: name }));
    const r = await apiCall('create_topic', { topic: name });
    if (r.success) {
        log(t('kafka.topics.created', { name: name }));
        document.getElementById('newTopicName').value = '';
        loadTopics();
    } else {
        log(t('common.error', { message: r.error || t('common.unknown') }));
        panelSay('danger', t('common.error', { message: r.error || t('common.unknown') }));
    }
}

async function deleteTopic(name) {
    if (!await panelConfirmDanger(t('kafka.topics.deleteConfirm', { name: name }))) return;
    log(t('kafka.topics.deleting', { name: name }));
    const r = await apiCall('delete_topic', { topic: name });
    if (r.success) {
        log(t('kafka.topics.deleted', { name: name }));
        loadTopics();
    } else {
        log(t('common.error', { message: r.error || t('common.unknown') }));
        panelSay('danger', t('common.error', { message: r.error || t('common.unknown') }));
    }
}

let connectorMetadata = [];

// Why a connector does not run, and what to do: the server's reasons (ConnectorRecovery.reason), and "stopped" for one
// paused or stopped by hand, or whose new copy did not start.
const CONNECTOR_WHY = new Map([
    ['connection', 'kafka.conn.why.connection'],
    ['binlog', 'kafka.conn.why.binlog'],
    ['refused', 'kafka.conn.why.refused'],
    ['other', 'kafka.conn.why.error'],
    ['stopped', 'kafka.conn.why.stopped'],
]);

async function loadConnectors() {
    const r = await apiCall('list_connectors_with_status', { _silent: true });
    // Read again every 20 seconds: a refusal takes the list's place, so it is said once, not piled up.
    if (panelRefused(r, document.getElementById('connectors-list'))) return;
    if (r.connectors?.length) {
        connectorMetadata = r.connectors.map(c => ({
            name: c.name,
            description: c.mysqlDescription || '',
            mysqlDescription: c.mysqlDescription || '',
            topicPrefix: c.topicPrefix || '',
            databaseName: c.databaseName || ''
        }));
        let html = '';
        for (const c of r.connectors) {
            const taskState = c.taskState || 'UNKNOWN';
            let statusBadge = '';
            let statusIcon = '';
            if (taskState === 'RUNNING') {
                statusBadge = 'bg-success';
                statusIcon = '<i class="fas fa-check-circle text-success me-1" aria-hidden="true"></i>';
            } else if (taskState === 'FAILED') {
                statusBadge = 'bg-danger';
                statusIcon = '<i class="fas fa-exclamation-circle text-danger me-1" aria-hidden="true"></i>';
            } else {
                statusBadge = 'bg-warning';
                statusIcon = '<i class="fas fa-clock text-warning me-1" aria-hidden="true"></i>';
            }
            // Why it does not run and what to do, in words (ConnectorRecovery.reason): the panel's own names of the reasons only.
            const halted = c.connectorState === 'STOPPED' || c.connectorState === 'PAUSED';
            const why = CONNECTOR_WHY.get(halted ? 'stopped' : c.failure) || '';
            const newCopy = !halted && c.failure === 'binlog';
            const mysqlDesc = c.mysqlDescription || '';
            const descHtml = mysqlDesc ? '<small class="text-muted ms-2"><i class="fas fa-tag me-1" aria-hidden="true"></i>' + escHtml(mysqlDesc) + '</small>' : '';
            const dbHtml = c.databaseName ? '<small class="badge bg-secondary ms-1"><i class="fas fa-database me-1" aria-hidden="true"></i>' + escHtml(c.databaseName) + '</small>' : '';
            html += '<div class="d-flex align-items-center justify-content-between mb-2 p-2 border rounded">' +
                '<div>' +
                statusIcon +
                '<span class="fw-bold">' + escHtml(c.name) + '</span>' +
                '<span class="badge ' + statusBadge + ' ms-2">' + escHtml(taskState) + '</span>' +
                dbHtml + descHtml +
                (why ? '<div class="small mt-1">' + escHtml(t(why)) + '</div>' : '') +
                '</div>' +
                '<div class="btn-group btn-group-sm flex-shrink-0 ms-2 text-nowrap">' +
                (newCopy ? '<button class="btn btn-warning" data-name="' + escHtml(c.name) + '" data-action="copyConnectorAgain" title="' + escHtml(t('kafka.conn.newCopy')) + '" aria-label="' + escHtml(t('kafka.conn.newCopyOf', { name: c.name })) + '"><i class="fas fa-clone me-1" aria-hidden="true"></i>' + escHtml(t('kafka.conn.newCopy')) + '</button>' : '') +
                (halted ? '<button class="btn btn-warning" data-name="' + escHtml(c.name) + '" data-action="resumeConnector" title="' + escHtml(t('kafka.conn.start')) + '" aria-label="' + escHtml(t('kafka.conn.startOf', { name: c.name })) + '"><i class="fas fa-play me-1" aria-hidden="true"></i>' + escHtml(t('kafka.conn.start')) + '</button>' : '') +
                (taskState === 'FAILED' && !newCopy && !halted ? '<button class="btn btn-warning" data-name="' + escHtml(c.name) + '" data-action="restartConnector" title="' + escHtml(t('kafka.conn.restart')) + '" aria-label="' + escHtml(t('kafka.conn.restartOf', { name: c.name })) + '"><i class="fas fa-redo me-1" aria-hidden="true"></i>' + escHtml(t('kafka.conn.restart')) + '</button>' : '') +
                '<button class="btn btn-danger" data-name="' + escHtml(c.name) + '" data-action="deleteConnector" title="' + escHtml(t('common.delete')) + '" aria-label="' + escHtml(t('kafka.conn.deleteOf', { name: c.name })) + '"><i class="fas fa-trash" aria-hidden="true"></i></button>' +
                '</div>' +
                '</div>';
        }
        document.getElementById('connectors-list').innerHTML = html;
    } else if (r.success) {
        connectorMetadata = [];
        document.getElementById('connectors-list').innerHTML = '<p class="text-muted">' + t('kafka.conn.none') + '</p>';
    }
}


// A connector MySQL has left behind: started again with a new copy of its tables, once the administrator has read what
// that means for whoever reads its topics.
async function copyConnectorAgain(name) {
    if (!await panelConfirmDanger(t('kafka.conn.newCopyConfirm', { name: name }))) return;
    log(t('kafka.conn.newCopyStarting', { name: name }));
    const r = await apiCall('copy_connector_again', { name });
    if (panelRefused(r)) {
        loadConnectors();
        return;
    }
    log(t('kafka.conn.newCopyStarted', { name: name }));
    panelSay('success', t('kafka.conn.newCopyStarted', { name: name }));
    panelLater(loadConnectors, 3000);
}

// A connector paused or stopped: started again from where it is.
async function resumeConnector(name) {
    const r = await apiCall('resume_connector', { name });
    if (panelRefused(r)) return;
    log(t('kafka.conn.started', { name: name }));
    panelSay('success', t('kafka.conn.started', { name: name }));
    panelLater(loadConnectors, 3000);
}

async function restartConnector(name) {
    log(t('kafka.conn.restarting', { name: name }));
    const r = await apiCall('restart_connector', { name });
    if (r.success) {
        log(t('kafka.conn.restarted', { name: name }));
        panelLater(loadConnectors, 3000); // Wait and refresh
    } else {
        log(t('kafka.conn.restartError', { error: r.error || t('common.unknown') }));
        panelSay('danger', t('common.error', { message: r.error || t('common.unknown') }));
    }
}

async function cleanupFailedConnectors() {
    if (!await panelConfirmDanger(t('kafka.conn.cleanFailedConfirm'))) return;
    log(t('kafka.conn.cleaningFailed'));
    const r = await apiCall('cleanup_failed_connectors');
    if (r.success) {
        log(tn('kafka.conn.cleanedFailed', r.deleted || 0));
        loadConnectors();
        loadTopics();
    } else {
        log(t('kafka.conn.cleanError', { error: r.error || t('common.unknown') }));
        panelRefused(r);
    }
}

function fullCleanup() {
    // Reset the modal state
    document.getElementById('confirmCleanupText').value = '';
    document.getElementById('confirmCleanupBtn').disabled = true;
    document.getElementById('cleanupProgress').style.display = 'none';
    // Show the modal
    new bootstrap.Modal(document.getElementById('fullCleanupModal')).show();
}

// Enable button only when text matches exactly
document.addEventListener('DOMContentLoaded', function() {
    const input = document.getElementById('confirmCleanupText');
    if (input) {
        input.addEventListener('input', function() {
            const btn = document.getElementById('confirmCleanupBtn');
            btn.disabled = (this.value !== t('kafka.reset.word'));
        });
    }
});

// EventSource only does GET: the parameters (passwords included) ended up in the URL and in the logs.
// They are handed over with a POST, with the CSRF token; the URL carries only a one-time identifier.
// { es } once the server took the job, otherwise { error }: what it said (its status read as apiCall reads every
// other answer), shown by the caller where the result goes. Until 06/12/2026 a refusal went only to the log.
async function openKafkaStream(action, params) {
    const d = await apiCall('stream_start', { streamAction: action, params: params });
    if (!d.success) return { error: typeof d.error === 'string' && d.error ? d.error : t('kafka.stream.failed') };
    if (typeof d.job !== 'string' || !/^[0-9a-f]{64}$/.test(d.job)) return { error: t('kafka.stream.failed') };
    return { es: new EventSource('/kafka_sse?job=' + d.job) };
}

// The reset's window back as it was before the run: the button to type the word again, Cancel usable.
function resetCleanupButtons() {
    const btn = document.getElementById('confirmCleanupBtn');
    btn.disabled = false;
    btn.innerHTML = '<i class="fas fa-skull-crossbones me-1" aria-hidden="true"></i>' + t('kafka.reset.deleteAll');
    document.querySelector('#fullCleanupModal .btn-secondary').disabled = false;
    cleanupInProgress = false; // the automatic refresh again
}

async function executeFullCleanup() {
    const btn = document.getElementById('confirmCleanupBtn');
    const progress = document.getElementById('cleanupProgress');
    const progressBar = document.getElementById('cleanupProgressBar');
    const stepText = document.getElementById('cleanupStepText');
    const percentText = document.getElementById('cleanupPercentText');
    const messageEl = document.getElementById('cleanupMessage');
    const detailEl = document.getElementById('cleanupDetail');
    const errorEl = document.getElementById('cleanupError');
    const cancelBtn = document.querySelector('#fullCleanupModal .btn-secondary');

    btn.disabled = true;
    btn.innerHTML = '<span class="spinner-border spinner-border-sm me-1" aria-hidden="true"></span>' + t('kafka.reset.deleting');
    cancelBtn.disabled = true; // Also lock Cancel during the operation
    progress.style.display = 'block';
    progressBar.className = 'progress-bar progress-bar-striped progress-bar-animated bg-danger';
    progressBar.style.width = '0%';
    errorEl.textContent = '';
    cleanupInProgress = true; // Disable automatic polling

    log('🔥 ' + t('kafka.reset.runningLog'));

    // Why the reset stopped, or that the page lost it: said in the window (role="alert") and in the log.
    const failed = function(why) {
        progressBar.className = 'progress-bar bg-danger';
        messageEl.textContent = '';
        errorEl.textContent = '❌ ' + why;
        log('❌ ' + why);
        resetCleanupButtons();
    };

    const opened = await openKafkaStream('fullCleanup', {});
    if (!opened.es) { failed(t('common.error', { message: opened.error })); return; }
    const eventSource = opened.es;

    eventSource.addEventListener('progress', function(e) {
        try {
            const data = JSON.parse(e.data);
            const pct = data.percent || 0;
            progressBar.style.width = pct + '%';
            stepText.textContent = t('kafka.reset.step', { step: data.step, total: data.total });
            percentText.textContent = pct + '%';
            messageEl.textContent = data.message || t('kafka.reset.inProgress');
            detailEl.textContent = data.detail || '';
            log(t('kafka.reset.step', { step: data.step, total: data.total || 8 }) + ': ' + data.message);
        } catch (err) { console.error('SSE parse error:', err); }
    });

    eventSource.addEventListener('complete', function(e) {
        eventSource.close();
        let data = {};
        try { data = JSON.parse(e.data); } catch (err) { console.error('SSE complete parse error:', err); }
        progressBar.style.width = '100%';
        progressBar.className = 'progress-bar bg-success';
        stepText.textContent = t('kafka.reset.completed');
        percentText.textContent = '100%';
        messageEl.textContent = '✅ ' + (data.message || t('kafka.reset.done'));
        detailEl.textContent = '';

        log('✅ ' + t('kafka.reset.done'));
        log('   - ' + t('kafka.reset.connectorsDeleted', { n: data.connectorsDeleted || 0 }));
        log('   - ' + t('kafka.reset.time', { s: data.elapsedSeconds || 0 }));

        // Wait 2 seconds then close
        setTimeout(() => {
            progress.style.display = 'none';
            progressBar.className = 'progress-bar progress-bar-striped progress-bar-animated bg-danger';
            progressBar.style.width = '0%';
            resetCleanupButtons();
            btn.disabled = true; // the word typed again for the next one
            document.getElementById('confirmCleanupText').value = '';
            const modal = bootstrap.Modal.getInstance(document.getElementById('fullCleanupModal'));
            if (modal) modal.hide();
            loadConnectors();
            loadTopics();
            refreshStatus();
        }, 2000);
    });

    eventSource.addEventListener('error_event', function(e) {
        eventSource.close();
        let why = t('kafka.reset.error');
        try { why = JSON.parse(e.data).error || why; } catch (err) { console.error('SSE error parse error:', err); }
        failed(t('common.error', { message: why }));
        loadConnectors();
        refreshStatus();
    });

    eventSource.onerror = function() {
        if (eventSource.readyState !== EventSource.CLOSED) {
            eventSource.close();
            failed(t('common.error', { message: t('kafka.reset.lost') }));
        }
    };
}

// Store users data with passwords and databases
let mysqlUsers = [];


        async function loadMysqlData() {
            const connSelect = document.getElementById('dbConnection');
            connSelect.innerHTML = '<option value="">-- ' + t('kafka.conn.pickUser') + ' --</option>';

            const userResult = await apiCall('get_mysql_users');
            if (panelRefused(userResult, connSelect)) return;
            if (userResult.users) {
                mysqlUsers = userResult.users;
                mysqlUsers.forEach((u, idx) => connSelect.add(databaseOption(u, idx)));
            }
        }

        function toggleConnType() {
            const isLocal = document.getElementById('connTypeLocal').checked;
            document.getElementById('localSection').style.display = isLocal ? 'block' : 'none';
            document.getElementById('remoteSection').style.display = isLocal ? 'none' : 'block';
            // Reset fields
            clearConnectorFields();
            if (isLocal) {
                document.getElementById('dbHost').value = 'localhost';
                document.getElementById('dbPort').value = '3306';
            }
        }

        function clearConnectorFields() {
            document.getElementById('dbUser').value = '';
            document.getElementById('dbName').value = '';
            document.getElementById('dbPassword').value = '';
            document.getElementById('connectorName').value = '';
            document.getElementById('topicPrefix').value = '';
            document.getElementById('sslMode').value = 'disabled';
        }

        function onConnectionChange() {
            const idx = document.getElementById('dbConnection').value;
            if (idx === '' || !mysqlUsers[idx]) { clearConnectorFields(); return; }

            const user = mysqlUsers[idx];
            document.getElementById('dbUser').value = user.username;
            document.getElementById('dbName').value = user.database;
            // The password of a panel user stays on the server: the server adds it to the connector itself
            document.getElementById('dbPassword').value = '';
            document.getElementById('dbHost').value = 'localhost';
            document.getElementById('dbPort').value = '3306';
            document.getElementById('connectorName').value = 'mysql-' + user.database + '-connector';
            document.getElementById('topicPrefix').value = user.database;
            document.getElementById('sslMode').value = user.ssl_type === 'disabled' ? 'disabled' : 'required';
            document.getElementById('conn-description').value = user.description || '';
        }

        function syncRemoteFields() {
            const db = document.getElementById('remoteDatabase').value;
            document.getElementById('dbHost').value = document.getElementById('remoteHost').value;
            document.getElementById('dbPort').value = document.getElementById('remotePort').value;
            document.getElementById('dbUser').value = document.getElementById('remoteUser').value;
            document.getElementById('dbPassword').value = document.getElementById('remotePassword').value;
            document.getElementById('dbName').value = db;
            document.getElementById('sslMode').value = document.getElementById('remoteSslMode').value;
            if (db) {
                document.getElementById('connectorName').value = 'mysql-' + db + '-connector';
                document.getElementById('topicPrefix').value = db;
            }
        }

        async function createConnector() {
            const isLocal = document.getElementById('connTypeLocal').checked;

            // Sync remote fields if in remote mode
            if (!isLocal) { syncRemoteFields(); }

            const dbName = document.getElementById('dbName').value;
            const dbUser = document.getElementById('dbUser').value;
            const dbPassword = document.getElementById('dbPassword').value;
            const dbHost = document.getElementById('dbHost').value;

            if (!dbName || !dbUser) {
                document.getElementById('connectorResult').innerHTML = '<div class="alert alert-warning" role="alert">' + (isLocal ? t('kafka.conn.pickConnection') : t('kafka.conn.fillAll')) + '</div>';
                return;
            }
            if (!isLocal && !dbPassword) {
                document.getElementById('connectorResult').innerHTML = '<div class="alert alert-danger" role="alert">' + t('kafka.conn.passwordRequired') + '</div>';
                return;
            }
            if (!isLocal && !dbHost) {
                document.getElementById('connectorResult').innerHTML = '<div class="alert alert-warning" role="alert">' + t('kafka.conn.hostRequired') + '</div>';
                return;
            }

            // The table lists as written (rule r4: refused, never cleaned): the presets' rule, KafkaPresets.TABLES.
            const tableIncludeInput = document.getElementById('tableIncludeList');
            const tableExcludeInput = document.getElementById('tableExcludeList');
            const tableEntry = /^([A-Za-z0-9_$]{1,64}\.)?[A-Za-z0-9_$]{1,64}$/;

            function validateTableList(input, validationDivId) {
                const value = input.value;
                const invalid = value === '' ? [] : value.split(',').filter(entry => !tableEntry.test(entry));
                if (invalid.length > 0) {
                    input.classList.add('is-invalid');
                    input.setAttribute('aria-invalid', 'true');
                    document.getElementById(validationDivId).textContent = t('kafka.conn.badTables', { list: invalid.map(entry => '"' + entry + '"').join(', ') });
                    return false;
                }
                input.classList.remove('is-invalid');
                input.removeAttribute('aria-invalid');
                return true;
            }

            if (!validateTableList(tableIncludeInput, 'tableIncludeValidation') ||
                !validateTableList(tableExcludeInput, 'tableExcludeValidation')) {
                document.getElementById('connectorResult').innerHTML = '<div class="alert alert-danger" role="alert">' + t('kafka.conn.fixTables') + '</div>';
                return;
            }

            const resultDiv = document.getElementById('connectorResult');

            // msg and detail are HTML: callers escape the server's text in them. step can be the server's percent: escaped.
            // An error is said as one (role="alert"); the steps go through the area's own polite live region.
            const showProgress = (step, total, msg, isError = false, detail = '') => {
                const pct = Math.round((step / total) * 100);
                const barClass = isError ? 'bg-danger' : (step === total ? 'bg-success' : 'bg-primary');
                const alertClass = isError ? 'alert-danger' : 'alert-info';
                resultDiv.innerHTML = '<div class="alert ' + alertClass + '"' + (isError ? ' role="alert"' : '') + '>' +
                    '<div class="d-flex justify-content-between mb-1"><span>' + msg + '</span><span>' + escHtml(String(step)) + '/' + total + '</span></div>' +
                    '<div class="progress progress-8"><div class="progress-bar progress-bar-striped progress-bar-animated ' + barClass + '" data-width="' + pct + '"></div></div>' +
                    (detail ? '<small class="text-muted d-block mt-1">' + detail + '</small>' : '') +
                    '</div>';
            };

            showProgress(1, 100, '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + t('kafka.conn.connecting'));
            log(t('kafka.conn.creatingLog'));

            // The fields as written (rule r4): the server checks them as it checks a preset's (KafkaPresets.connectorError).
            // The connector's name is the base name with the creation's time after it: the server says the real one.
            const params = {
                baseName: document.getElementById('connectorName').value,
                dbHost: dbHost,
                dbPort: document.getElementById('dbPort').value,
                dbUser: dbUser,
                // This machine's MySQL needs none: its connector logs in with a user of its own (DebeziumUser).
                dbPassword: isLocal ? '' : dbPassword,
                dbName: dbName,
                topicPrefix: document.getElementById('topicPrefix').value,
                sslMode: document.getElementById('sslMode').value,
                // The description written in the form, kept with the connector (until 28/11/2026 it never left the page)
                description: document.getElementById('conn-description').value,
                tableIncludeList: document.getElementById('tableIncludeList').value,
                tableExcludeList: document.getElementById('tableExcludeList').value
            };

            const failed = function(why) {
                showProgress(0, 100, '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(why), true);
                log('❌ ' + why);
            };

            const opened = await openKafkaStream('createConnector', params);
            if (!opened.es) { failed(t('common.error', { message: opened.error })); return; }
            const eventSource = opened.es;

            eventSource.addEventListener('progress', function(e) {
                try {
                    const data = JSON.parse(e.data);
                    const pct = data.percent || 0;
                    showProgress(pct, 100, '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + escHtml(data.message || t('kafka.reset.inProgress')), false, data.phase ? escHtml(t('kafka.snap.phase', { phase: data.phase })) : '');
                    log(data.message || t('kafka.conn.updating'));
                } catch (err) { console.error('SSE parse error:', err); }
            });

            eventSource.addEventListener('complete', function(e) {
                eventSource.close();
                let data = {};
                try { data = JSON.parse(e.data); } catch (err) { console.error('SSE complete parse error:', err); }
                const name = typeof data.connectorName === 'string' ? data.connectorName : '';
                log('✅ ' + t('kafka.conn.createdLog', { name: name }));
                if (data.message) log(data.message);
                if (data.timeout) {
                    // Made and running, its first copy still going: said as it is, the window left open to read it.
                    resultDiv.innerHTML = '<div class="alert alert-warning"><i class="fas fa-hourglass-half me-2" aria-hidden="true"></i>'
                        + escHtml(data.message || t('kafka.conn.createdSynced')) + '</div>';
                    loadConnectors();
                    loadTopics();
                    return;
                }
                showProgress(100, 100, '<i class="fas fa-check-circle me-2" aria-hidden="true"></i>' + t('kafka.conn.createdSynced'));

                // The connector's state, under the name the server gave it, then the window closed
                panelLater(async () => {
                    if (name) {
                        const status = await apiCall('connector_status', { name: name });
                        if (status.taskState === 'RUNNING') {
                            resultDiv.innerHTML = '<div class="alert alert-success">' +
                                '<i class="fas fa-check-circle me-2" aria-hidden="true"></i><strong>' + t('kafka.conn.active') + '</strong><br>' +
                                '<small>' + t('kafka.conn.activeDetail') + '</small></div>';
                        }
                    }
                    loadConnectors();
                    loadTopics();
                }, 2000);

                setTimeout(() => {
                    // The window may have been closed meanwhile: then there is nothing to hide.
                    const modal = bootstrap.Modal.getInstance(document.getElementById('addConnectorModal'));
                    if (modal) modal.hide();
                }, 4000);
            });

            eventSource.addEventListener('error_event', function(e) {
                eventSource.close();
                let why = t('kafka.conn.createError');
                try { why = JSON.parse(e.data).error || why; } catch (err) { console.error('SSE error parse error:', err); }
                failed(t('common.error', { message: why }));
                loadConnectors();
            });

            eventSource.onerror = function() {
                // Only close if not already closed
                if (eventSource.readyState !== EventSource.CLOSED) {
                    eventSource.close();
                    failed(t('common.error', { message: t('kafka.reset.lost') }));
                }
            };
        }

        // ============ KAFKA PRESETS (prefilled connectors) ============
        let _presetsCache = [];

        async function loadPresets() {
            const el = document.getElementById('presets-list');
            const r = await apiCall('list_presets', { _silent: true });
            if (!r.success) { el.innerHTML = '<div class="text-danger small" role="alert">' + escHtml(r.error || t('kafka.preset.loadError')) + '</div>'; return; }
            _presetsCache = r.presets || [];
            if (_presetsCache.length === 0) {
                el.innerHTML = '<p class="text-muted small mb-0">' + t('kafka.preset.none') + '</p>';
                return;
            }
            el.innerHTML = '<div class="table-responsive"><table class="table table-cards table-sm align-middle mb-0"><caption class="visually-hidden">' + t('kafka.preset.title') + '</caption>' +
                '<thead class="table-light"><tr><th scope="col">Preset</th><th scope="col">Database</th><th scope="col">' + t('kafka.preset.col.tables') + '</th><th scope="col" class="text-end">' + t('common.actions') + '</th></tr></thead><tbody>' +
                _presetsCache.map(function(p, i) {
                    const inc = (p.tableIncludeList || '').trim();
                    const tablesInfo = inc ? escHtml(tn('kafka.preset.included', inc.split(',').filter(Boolean).length)) : '<span class="text-muted">' + t('kafka.preset.all') + '</span>';
                    const desc = p.description ? '<div class="text-muted small">' + escHtml(p.description) + '</div>' : '';
                    const noPw = p.hasPassword || p.local ? '' : ' <span class="badge bg-warning text-dark" title="' + escHtml(t('kafka.preset.noPwTitle')) + '">' + t('kafka.preset.noPw') + '</span>';
                    return '<tr>' +
                        '<td><span class="fw-bold">' + escHtml(p.presetName) + '</span>' + desc + '</td>' +
                        '<td><code>' + escHtml(p.dbName || '') + '</code>' + noPw + '</td>' +
                        '<td class="small">' + tablesInfo + '</td>' +
                        '<td class="text-end"><div class="btn-group btn-group-sm">' +
                        '<button class="btn btn-success" data-action="createFromPreset" data-index="' + i + '" title="' + escHtml(t('kafka.preset.createNowTitle')) + '"><i class="fas fa-play me-1" aria-hidden="true"></i>' + t('kafka.topics.create') + '</button>' +
                        '<button class="btn btn-outline-primary" data-action="editPreset" data-index="' + i + '" title="' + escHtml(t('kafka.preset.edit')) + '" aria-label="' + escHtml(t('kafka.preset.editOf', { name: p.presetName })) + '"><i class="fas fa-pen" aria-hidden="true"></i></button>' +
                        '<button class="btn btn-outline-danger" data-action="deletePreset" data-index="' + i + '" title="' + escHtml(t('common.delete')) + '" aria-label="' + escHtml(t('kafka.preset.deleteOf', { name: p.presetName })) + '"><i class="fas fa-trash" aria-hidden="true"></i></button>' +
                        '</div></td></tr>';
                }).join('') +
                '</tbody></table></div>';
        }

        function openPresetModal() {
            document.getElementById('presetForm').reset();
            document.getElementById('preset-presetName').readOnly = false;
            document.getElementById('preset-pw-hint').textContent = '';
            document.getElementById('presetModalResult').innerHTML = '';
            new bootstrap.Modal(document.getElementById('presetModal')).show();
        }

        function editPreset(i) {
            const p = _presetsCache[i];
            if (!p) return;
            document.getElementById('presetForm').reset();
            document.getElementById('preset-presetName').value = p.presetName;
            document.getElementById('preset-presetName').readOnly = true;
            document.getElementById('preset-description').value = p.description || '';
            document.getElementById('preset-dbHost').value = p.dbHost || '127.0.0.1';
            document.getElementById('preset-dbPort').value = p.dbPort || '3306';
            document.getElementById('preset-dbUser').value = p.dbUser || '';
            document.getElementById('preset-dbPassword').value = '';
            document.getElementById('preset-dbName').value = p.dbName || '';
            document.getElementById('preset-sslMode').value = p.sslMode || 'disabled';
            document.getElementById('preset-topicPrefix').value = p.topicPrefix || '';
            document.getElementById('preset-tableIncludeList').value = p.tableIncludeList || '';
            document.getElementById('preset-tableExcludeList').value = p.tableExcludeList || '';
            document.getElementById('preset-baseName').value = p.baseName || '';
            // This machine's MySQL needs no password: the panel reads it as root through its socket (05/12/2026).
            document.getElementById('preset-pw-hint').textContent = p.local ? t('kafka.preset.pwLocal')
                : p.hasPassword ? t('kafka.preset.pwSaved') : t('kafka.preset.pwMissing');
            document.getElementById('presetModalResult').innerHTML = '';
            new bootstrap.Modal(document.getElementById('presetModal')).show();
        }

        function collectPresetPayload(prefix) {
            // The values as written, never trimmed or filled in (rule r4): the server refuses one that is not one, and
            // says why. Description and base name are not in the "New Connector" form (other ids): set by the caller.
            const g = function(id) { return document.getElementById(prefix + id) || { value: '' }; };
            return {
                description: g('description').value,
                dbHost: g('dbHost').value,
                dbPort: g('dbPort').value,
                dbUser: g('dbUser').value,
                dbPassword: g('dbPassword').value,
                dbName: g('dbName').value,
                topicPrefix: g('topicPrefix').value,
                sslMode: g('sslMode').value,
                tableIncludeList: g('tableIncludeList').value,
                tableExcludeList: g('tableExcludeList').value,
                baseName: g('baseName').value
            };
        }

        async function savePreset() {
            const name = document.getElementById('preset-presetName').value;
            const resEl = document.getElementById('presetModalResult');
            if (!name) { resEl.innerHTML = '<div class="alert alert-warning py-2 mb-0" role="alert">' + t('kafka.preset.nameRequired') + '</div>'; return; }
            const payload = collectPresetPayload('preset-');
            payload.presetName = name;
            const r = await apiCall('save_preset', payload);
            if (r.success) {
                bootstrap.Modal.getInstance(document.getElementById('presetModal')).hide();
                log(t('kafka.preset.saved', { name: name }));
                loadPresets();
            } else {
                resEl.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(r.error || t('kafka.preset.saveError')) + '</div>';
            }
        }

        async function deletePreset(i) {
            const p = _presetsCache[i];
            if (!p) return;
            if (!await panelConfirmDanger(t('kafka.preset.deleteConfirm', { name: p.presetName }))) return;
            const r = await apiCall('delete_preset', { presetName: p.presetName });
            if (r.success) { log(t('kafka.preset.deleted', { name: p.presetName })); loadPresets(); }
            else { panelSay('danger', r.error || t('kafka.preset.deleteError')); }
        }

        async function createFromPreset(i) {
            const p = _presetsCache[i];
            if (!p) return;
            if (!p.hasPassword && !p.local) {
                if (await panelConfirm(t('kafka.preset.noPwConfirm', { name: p.presetName }))) editPreset(i);
                return;
            }
            if (!await panelConfirm(t('kafka.preset.createConfirm', { name: p.presetName }))) return;
            const resultDiv = document.getElementById('presetResult');
            // msg is HTML: callers escape the server's text in it. pct can be the server's percent: escaped. An error is
            // said as one (role="alert"); the steps go through the area's own polite live region.
            const showProgress = function(pct, msg, isError) {
                const barClass = isError ? 'bg-danger' : (pct >= 100 ? 'bg-success' : 'bg-primary');
                const alertClass = isError ? 'alert-danger' : 'alert-info';
                resultDiv.innerHTML = '<div class="alert ' + alertClass + ' py-2 mb-0"' + (isError ? ' role="alert"' : '') + '><div class="mb-1">' + msg + '</div>' +
                    '<div class="progress progress-6"><div class="progress-bar progress-bar-striped progress-bar-animated ' + barClass + '" data-width="' + escHtml(String(pct)) + '"></div></div></div>';
            };
            const failed = function(why) {
                showProgress(0, '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: why })), true);
                log(t('kafka.preset.createError', { error: why }));
            };
            showProgress(2, '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + escHtml(t('kafka.preset.creating', { name: p.presetName })), false);
            log(t('kafka.preset.creating', { name: p.presetName }));
            const opened = await openKafkaStream('createFromPreset', { preset: p.presetName });
            if (!opened.es) { failed(opened.error); return; }
            const es = opened.es;
            es.addEventListener('progress', function(e) {
                try { const d = JSON.parse(e.data); showProgress(d.percent || 0, '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + escHtml(d.message || t('kafka.reset.inProgress')), false); log(d.message || '...'); } catch (_) {}
            });
            es.addEventListener('complete', function(e) {
                es.close();
                let d = {};
                try { d = JSON.parse(e.data); } catch (_) {}
                if (d.timeout) {
                    // Made and running, its first copy still going: said as it is.
                    resultDiv.innerHTML = '<div class="alert alert-warning py-2 mb-0"><i class="fas fa-hourglass-half me-2" aria-hidden="true"></i>'
                        + escHtml(d.message || t('kafka.preset.created')) + '</div>';
                } else {
                    showProgress(100, '<i class="fas fa-check-circle me-2" aria-hidden="true"></i>' + t('kafka.preset.created'), false);
                }
                log(t('kafka.preset.createdLog', { name: p.presetName }));
                if (d.message) log(d.message);
                panelLater(function() { loadConnectors(); loadTopics(); }, 1500);
            });
            es.addEventListener('error_event', function(e) {
                es.close();
                let msg = t('common.unknown');
                try { msg = JSON.parse(e.data).error || msg; } catch (_) {}
                failed(msg);
                loadConnectors();
            });
            es.onerror = function() {
                if (es.readyState !== EventSource.CLOSED) { es.close(); failed(t('kafka.reset.lost')); }
            };
        }

        // Save the current configuration of the "New Connector" form as a preset
        async function savePresetFromForm() {
            const isLocal = document.getElementById('connTypeLocal').checked;
            if (!isLocal) { syncRemoteFields(); }
            const name = document.getElementById('presetSaveName').value;
            const resEl = document.getElementById('connectorResult');
            if (!name) { resEl.innerHTML = '<div class="alert alert-warning" role="alert">' + t('kafka.preset.nameRequired') + '</div>'; return; }
            const payload = collectPresetPayload('');
            payload.presetName = name;
            payload.baseName = document.getElementById('connectorName').value;
            payload.description = document.getElementById('conn-description').value;
            const r = await apiCall('save_preset', payload);
            if (r.success) {
                resEl.innerHTML = '<div class="alert alert-success">' + escHtml(t('kafka.preset.saved', { name: name })) + '</div>';
                document.getElementById('presetSaveName').value = '';
                loadPresets();
            } else {
                resEl.innerHTML = '<div class="alert alert-danger" role="alert">' + escHtml(r.error || t('kafka.preset.saveError')) + '</div>';
            }
        }

        // ---- Export / Import preset in JSON ----
        function downloadJson(filename, obj) {
            const blob = new Blob([JSON.stringify(obj, null, 2)], { type: 'application/json' });
            const url = URL.createObjectURL(blob);
            const a = document.createElement('a');
            a.href = url; a.download = filename;
            document.body.appendChild(a); a.click();
            document.body.removeChild(a); URL.revokeObjectURL(url);
        }

        async function exportPresets() {
            // Never with the passwords: a remote MySQL's password is typed again after the import.
            const r = await apiCall('export_presets', {});
            if (!r.success) { panelSay('danger', t('kafka.preset.exportError', { error: r.error || t('common.unknown') })); return; }
            const presets = r.presets || [];
            if (presets.length === 0) { panelSay('warning', t('kafka.preset.nothingToExport')); return; }
            const payload = { type: 'kafka_presets', version: 1, exported_at: new Date().toISOString(), withPasswords: false, presets: presets };
            const ts = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-');
            downloadJson('kafka-presets-' + ts + '.json', payload);
            log(tn('kafka.preset.exportedNoPw', presets.length));
        }

        function triggerImportPresets() {
            document.getElementById('presetImportFile').click();
        }

        async function handlePresetImport(input) {
            const file = input.files && input.files[0];
            input.value = '';
            if (!file) return;
            let data;
            try { data = JSON.parse(await file.text()); }
            catch (e) { panelSay('danger', t('kafka.preset.badJson', { error: e.message })); return; }
            const presets = Array.isArray(data) ? data : (data && Array.isArray(data.presets) ? data.presets : null);
            if (!presets || presets.length === 0) { panelSay('warning', t('kafka.preset.noneInFile')); return; }
            // Ask about overwriting ONLY if some names are already present; otherwise
            // a simple confirm where Cancel really cancels the import.
            const existingNames = new Set(_presetsCache.map(function(p) { return (p.presetName || '').toLowerCase(); }));
            const collisions = presets.filter(function(p) { return existingNames.has((p.presetName || '').toLowerCase()); });
            let overwrite = false;
            if (collisions.length > 0) {
                const names = collisions.map(function(p) { return p.presetName; }).join(', ');
                overwrite = await panelAsk({ text: t('kafka.preset.overwriteConfirm', { n: collisions.length, names: names }), confirm: t('kafka.preset.overwrite'), cancel: t('kafka.preset.keepExisting'), danger: true });
            } else {
                if (!await panelConfirm(tn('kafka.preset.importConfirm', presets.length))) return;
            }
            const r = await apiCall('import_presets', { presets: presets, overwrite: overwrite });
            if (!r.success) { panelSay('danger', t('kafka.preset.importError', { error: r.error || t('common.unknown') })); return; }
            const summary = t('kafka.preset.importSummary', { added: r.imported || 0, updated: r.updated || 0, skipped: r.skipped || 0 }) + (r.failed ? ', ' + t('kafka.preset.importFailed', { n: r.failed }) : '');
            // Each preset refused, with its place in the file and the server's reason.
            const refused = (r.refused || []).map(function(x) { return '<li>' + escHtml(t('kafka.preset.importRefused', { place: x.place, error: x.error })) + '</li>'; }).join('');
            document.getElementById('presetResult').innerHTML = '<div class="alert ' + (refused ? 'alert-warning' : 'alert-success') + ' py-2 mb-0" role="status"><i class="fas '
                + (refused ? 'fa-exclamation-triangle' : 'fa-check-circle') + ' me-2" aria-hidden="true"></i>' + escHtml(t('kafka.preset.importDone', { summary: summary }))
                + (refused ? '<ul class="mb-0 mt-1">' + refused + '</ul>' : '') + '</div>';
            log(t('kafka.preset.importLog', { summary: summary }));
            loadPresets();
        }

        let _deleteConnectorPending = null;
        function deleteConnector(name) {
            _deleteConnectorPending = name;
            document.getElementById('deleteConnectorName').textContent = name;
            new bootstrap.Modal(document.getElementById('deleteConnectorModal')).show();
        }
        async function confirmDeleteConnector(withTopics) {
            const name = _deleteConnectorPending;
            bootstrap.Modal.getInstance(document.getElementById('deleteConnectorModal')).hide();
            if (!name) return;
            log(withTopics ? t('kafka.conn.deletingWithTopics', { name: name }) : t('kafka.conn.deleting', { name: name }));
            const r = await apiCall('delete_connector', { name, deleteTopics: withTopics });
            if (r.success) {
                log(withTopics ? t('kafka.conn.deletedWithTopics', { name: name }) : t('kafka.conn.deletedKeptTopics', { name: name }));
                if (r.topicsDeleted?.length) {
                    log(t('kafka.conn.topicsDeleted', { list: r.topicsDeleted.join(', ') }));
                }
                if (r.jobId) {
                    log(t('kafka.conn.backgroundJob', { job: r.jobId }));
                    pollKafkaJob(r.jobId);
                }
                loadConnectors();
                loadTopics();
            } else {
                log(t('kafka.conn.deleteError', { error: r.error || t('common.unknown') }));
                panelSay('danger', t('common.error', { message: r.error || t('common.unknown') }));
            }
        }


        // Initial load
        refreshStatus(); loadMysqlData(); loadBrokerConfig(); loadMemoryConfig(); loadPresets();
        (async () => { await loadConnectors(); loadTopics(); })();

        // Flag to disable polling during long operations
        let cleanupInProgress = false;

        // Auto-refresh every 20 seconds (silent mode - no log spam), not the administrator's activity (panelRepeat)
        panelRepeat(() => {
            if (!cleanupInProgress) {
                refreshStatus(true);
                loadConnectors();
            }
        }, 20000);

        // Refresh topics every 45 seconds
        panelRepeat(() => {
            if (!cleanupInProgress) loadTopics();
        }, 45000);
