panelActions({
    startExport: function () { startExport(); },
    loadExportedFiles: function () { loadExportedFiles(); },
    clearConsole: function () { clearConsole(); }
});
    let csrfToken = document.getElementById('csrf_token').value;
    let currentJobId = null;
    let statusInterval = null;

    // Load databases

function loadDatabases() {
    panelAnswer(fetch('/api/sql/databases'))
        .then(data => {
            const select = document.getElementById('databaseSelect');
            if (panelRefused(data, select)) return;
            if (data.users && data.users.length > 0) {
                select.innerHTML = '<option value="">' + t('sqlExport.selectDbOption') + '</option>';
                data.users.forEach(u => {
                    if (u.database) select.add(databaseOption(u));
                });
            } else {
                select.innerHTML = '<option value="">' + t('sqlImport.noDb') + '</option>';
            }
        })
        .catch(e => {
            document.getElementById('databaseSelect').innerHTML = '<option value="">' + escHtml(t('common.error', { message: e.message })) + '</option>';
        });
}

// Update output filename preview
document.getElementById('databaseSelect').addEventListener('change', function() {
    const db = this.value;
    if (db) {
        const now = new Date();
        const pad = n => n.toString().padStart(2, '0');
        const day = pad(now.getDate());
        const month = pad(now.getMonth() + 1);
        const year = now.getFullYear();
        const hour = now.getHours();
        const hour12 = hour % 12 || 12;
        const min = pad(now.getMinutes());
        const ampm = hour < 12 ? 'am' : 'pm';
        document.getElementById('outputFileName').value = `${db}-${day}-${month}-${year}-h-${hour12}-${min}${ampm}.sql`;
    } else {
        document.getElementById('outputFileName').value = '';
    }
});

// Start export
function startExport() {
    const database = document.getElementById('databaseSelect').value;
    if (!database) {
        panelSay('warning', t('sqlExport.selectOne'));
        return;
    }

    document.getElementById('exportBtn').disabled = true;
    document.getElementById('exportStatus').classList.remove('d-none');
    document.getElementById('exportStatus').className = 'export-status running';
    document.getElementById('consoleOutput').innerHTML = '';
    document.getElementById('exportDatabase').textContent = database;
    document.getElementById('statusBadge').className = 'badge bg-primary';
    document.getElementById('statusBadge').textContent = 'running';

    fetch('/api/sql/export/start', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': csrfToken },
        body: JSON.stringify({
            database: database
        })
    })
    .then(r => r.json())
    .then(data => {
        if (data.success) {
            currentJobId = data.jobId;
            logConsole(t('sqlExport.started', { file: data.outputFile }), 'info');
            startStatusPolling();
        } else {
            logConsole(t('common.error', { message: data.error }), 'error');
            document.getElementById('exportBtn').disabled = false;
            document.getElementById('statusBadge').className = 'badge bg-danger';
            document.getElementById('statusBadge').textContent = t('common.errorShort');
        }
    })
    .catch(e => {
        logConsole(t('common.error', { message: e.message }), 'error');
        document.getElementById('exportBtn').disabled = false;
    });
}

// Poll status
function startStatusPolling() {
    // The following of the export is the page's, not the administrator's (panelRepeat, panel.js).
    statusInterval = panelRepeat(() => {
        panelAnswer(fetch('/api/sql/export/status?jobId=' + currentJobId))
            .then(data => {
                // Nothing answered: asked again at the next turn. Refused (the job not known, the session gone): said
                // once, and the following stops; before, an answer that was not JSON stopped nothing and was asked for ever.
                if (panelNoAnswer(data)) return;
                if (data.success === false) {
                    clearInterval(statusInterval);
                    document.getElementById('exportStatus').className = 'export-status error';
                    document.getElementById('statusBadge').className = 'badge bg-danger';
                    document.getElementById('statusBadge').textContent = t('common.errorShort');
                    document.getElementById('exportBtn').disabled = false;
                    logConsole(t('common.error', { message: panelError(data, t('common.unknown')) }), 'error');
                    panelRefused(data);
                    return;
                }
                if (data.job) {
                    const job = data.job;
                    document.getElementById('elapsedTime').textContent = job.elapsedTime;
                    document.getElementById('consoleOutput').innerHTML = escHtml(job.consoleLog);
                    document.getElementById('consoleOutput').scrollTop = document.getElementById('consoleOutput').scrollHeight;

                    if (job.status === 'completed') {
                        clearInterval(statusInterval);
                        document.getElementById('exportStatus').className = 'export-status completed';
                        document.getElementById('statusBadge').className = 'badge bg-success';
                        document.getElementById('statusBadge').textContent = t('sqlImport.completed');
                        document.getElementById('exportBtn').disabled = false;
                        logConsole(t('sqlExport.done', { size: job.fileSizeHuman }), 'success');
                        panelQuietly(loadExportedFiles);
                    } else if (job.status === 'error') {
                        clearInterval(statusInterval);
                        document.getElementById('exportStatus').className = 'export-status error';
                        document.getElementById('statusBadge').className = 'badge bg-danger';
                        document.getElementById('statusBadge').textContent = t('common.errorShort');
                        document.getElementById('exportBtn').disabled = false;
                    }
                }
            });
    }, 1000);
}

// Load exported files
function loadExportedFiles() {
    panelAnswer(fetch('/api/sql/export/files'))
        .then(data => {
            const container = document.getElementById('filesList');
            if (panelRefused(data, container)) return;
            document.getElementById('exportDir').textContent = data.directory || './sql_exports/';

            if (!data.files || data.files.length === 0) {
                container.innerHTML = `
                    <div class="no-files">
                        <i class="fas fa-folder-open fa-3x mb-3" aria-hidden="true"></i>
                        <p>${escHtml(t('sqlExport.noFiles'))}</p>
                        <small>${escHtml(t('sqlExport.noFilesHint'))}</small>
                    </div>`;
                return;
            }

            // The names are text: a name is whatever is in the folder, and written as HTML it could carry markup.
            container.innerHTML = data.files.map(f => `
                <div class="col-12">
                    <div class="card file-card">
                        <div class="card-body">
                            <h3 class="h6 mb-1 text-break"><i class="fas fa-file-code file-icon me-2" aria-hidden="true"></i>${escHtml(f.name)}</h3>
                            <span class="file-size">${escHtml(f.sizeHuman)}</span>
                            <span class="file-date ms-2"><i class="fas fa-clock me-1" aria-hidden="true"></i>${escHtml(panelDateTime(f.lastModified))}</span>
                        </div>
                    </div>
                </div>
            `).join('');
        });
}

function clearConsole() {
    document.getElementById('consoleOutput').innerHTML = '<span class="info">' + t('sqlImport.cleared') + '</span>\n';
}

function logConsole(msg, type) {
    const console = document.getElementById('consoleOutput');
    const timestamp = panelTime();
    const className = type || '';
    console.innerHTML += `<span class="${className}">[${timestamp}] ${escHtml(msg)}</span>\n`;
    console.scrollTop = console.scrollHeight;
}



// Init
loadDatabases();
loadExportedFiles();
