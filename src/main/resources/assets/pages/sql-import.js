panelActions({
    loadFiles: function () { loadFiles(); },
    startImport: function () { startImport(); },
    cancelImport: function () { cancelImport(); },
    clearConsole: function () { clearConsole(); }
});
        let selectedFile = null;
        let currentJobId = null;
        let pollInterval = null;

        // Load files on page load
        document.addEventListener('DOMContentLoaded', () => {
            loadFiles();
            loadDatabases();
            loadJobHistory();
        });

        function loadFiles() {
            fetch('/api/sql/files')
                .then(r => r.json())
                .then(data => {
                    if (data.success) {
                        document.getElementById('sqlDir').textContent = data.directory;
                        renderFiles(data.files);
                    } else {
                        logConsole(t('sqlImport.filesError', { error: data.error }), 'error');
                    }
                })
                .catch(err => logConsole(t('common.error', { message: err.message }), 'error'));
        }

        function renderFiles(files) {
            const container = document.getElementById('filesList');
            if (files.length === 0) {
                container.innerHTML = `
                    <div class="col-12 no-files">
                        <i class="fas fa-folder-open fa-3x mb-3" aria-hidden="true"></i>
                        <p>${escHtml(t('sqlImport.noFiles'))}</p>
                        <small>${escHtml(t('sqlImport.noFilesHint'))}</small>
                    </div>`;
                return;
            }

            // A file is a button (it is chosen with the keyboard too), and its name is text: a name is whatever was
            // put in the folder, and written as HTML it could carry markup or close the attribute it was in.
            container.innerHTML = files.map(f => `
                <div class="col-12">
                    <button type="button" class="card file-card w-100 p-0 text-start" data-name="${escHtml(f.name)}" aria-pressed="false">
                        <span class="card-body d-flex align-items-center w-100">
                            <i class="fas fa-file-code file-icon me-3" aria-hidden="true"></i>
                            <span class="flex-grow-1">
                                <span class="h6 d-block mb-0">${escHtml(f.name)}</span>
                                <span class="file-size">${escHtml(f.sizeHuman)}</span>
                                <span class="file-date ms-2"><i class="fas fa-clock me-1" aria-hidden="true"></i>${escHtml(panelDateTime(f.lastModified))}</span>
                            </span>
                            <i class="fas fa-check-circle text-success d-none selected-icon" aria-hidden="true"></i>
                        </span>
                    </button>
                </div>
            `).join('');
            container.querySelectorAll('.file-card').forEach(card => card.addEventListener('click', () => selectFile(card.dataset.name, card)));
        }

        function selectFile(name, element) {
            document.querySelectorAll('.file-card').forEach(c => {
                c.classList.remove('selected');
                c.setAttribute('aria-pressed', 'false');
                c.querySelector('.selected-icon').classList.add('d-none');
            });
            element.classList.add('selected');
            element.setAttribute('aria-pressed', 'true');
            element.querySelector('.selected-icon').classList.remove('d-none');
            selectedFile = name;
            updateStartButton();
            logConsole(t('sqlImport.fileSelected', { path: name }), 'info');
        }


function loadDatabases() {
    panelAnswer(fetch('/api/sql/databases'))
        .then(data => {
            if (!panelRefused(data, document.getElementById('databaseSelect'))) {
                const select = document.getElementById('databaseSelect');
                select.innerHTML = '<option value="">' + t('sqlImport.selectDbOption') + '</option>';

                // Show databases with user and description
                if (data.users && data.users.length > 0) {
                    data.users.forEach(u => {
                        if (u.database) select.add(databaseOption(u));
                    });
                } else {
                    select.innerHTML += '<option value="" disabled>' + t('sqlImport.noDb') + '</option>';
                }
            }
        })
        .catch(err => logConsole(t('sqlImport.dbError', { error: err.message }), 'error'));
}

document.getElementById('databaseSelect').addEventListener('change', updateStartButton);

function updateStartButton() {
    const db = document.getElementById('databaseSelect').value;
    document.getElementById('btnStartImport').disabled = !(selectedFile && db);
}

function startImport() {
    const database = document.getElementById('databaseSelect').value;
    if (!selectedFile || !database) {
        panelSay('warning', t('sqlImport.selectBoth'));
        return;
    }

    logConsole('', 'clear');
    logConsole(t('sqlImport.starting'), 'info');
    logConsole(t('sqlImport.logFile', { file: selectedFile }), 'info');
    logConsole(t('sqlImport.logDb', { database: database }), 'info');

    document.getElementById('btnStartImport').disabled = true;

    // The session's token in the header (panelPost), the answer read by its status (panelAnswer): a refusal with the
    // server's words in the console and in red, an answer that is not JSON by its status, no answer as the network's.
    panelAnswer(panelPost('/api/sql/import/start', { sqlFile: selectedFile, database: database }))
    .then(data => {
        if (data.success && data.jobId) {
            currentJobId = data.jobId;
            logConsole(t('sqlImport.started', { id: data.jobId }), 'success');
            showImportStatus();
            startPolling();
        } else {
            logConsole(t('common.error', { message: panelError(data, t('common.unknown')) }), 'error');
            panelRefused(data.success === false ? data : { success: false, error: t('common.unknown') });
            document.getElementById('btnStartImport').disabled = false;
        }
    });
}

function showImportStatus() {
    const status = document.getElementById('importStatus');
    status.classList.remove('d-none', 'completed', 'error', 'warning');
    status.classList.add('running');
    document.getElementById('statusBadge').className = 'badge bg-primary';
    document.getElementById('statusBadge').textContent = t('vhosts.diag.running');
}

function startPolling() {
    if (pollInterval) clearInterval(pollInterval);
    // The following of the import is the page's, not the administrator's (panelRepeat, panel.js).
    pollInterval = panelRepeat(pollStatus, 500);
}

function stopPolling() {
    if (pollInterval) {
        clearInterval(pollInterval);
        pollInterval = null;
    }
}

function pollStatus() {
    if (!currentJobId) return;

    panelAnswer(fetch('/api/sql/import/status?jobId=' + currentJobId))
        .then(data => {
            // Nothing answered: asked again at the next turn. Refused (the job not known, the session gone): said
            // once, and the following stops; before, it was asked twice a second for ever, without a word.
            if (panelNoAnswer(data)) return;
            if (data.success === false) {
                stopPolling();
                logConsole(t('common.error', { message: panelError(data, t('common.unknown')) }), 'error');
                panelRefused(data);
                return;
            }
            if (data.job) {
                updateProgress(data.job);

                if (data.job.status !== 'running') {
                    stopPolling();
                    onImportComplete(data.job);
                }
            }
        });
}

/** The levels the console colours: a class of its own each. */
const CONSOLE_LEVELS = ['info', 'success', 'warning', 'error'];

function updateProgress(job) {
    // Progress bar
    const bar = document.getElementById('progressBar');
    bar.style.width = job.progressPercent + '%';
    bar.textContent = job.progressPercent + '%';

    // Stats
    document.getElementById('statProcessed').textContent = job.bytesProcessedHuman;
    document.getElementById('statTotal').textContent = job.fileSizeHuman;
    document.getElementById('statSpeed').textContent = job.speed || '--';
    document.getElementById('statEta').textContent = job.eta || '--';

    // Elapsed time
    const elapsed = Math.floor(job.elapsedSeconds || 0);
    const hours = Math.floor(elapsed / 3600);
    const mins = Math.floor((elapsed % 3600) / 60);
    const secs = elapsed % 60;
    document.getElementById('statElapsed').textContent =
        hours > 0 ? `${hours}h ${mins}m ${secs}s` :
        mins > 0 ? `${mins}m ${secs}s` : `${secs}s`;

    // Console output
    if (job.consoleLog) {
        const console = document.getElementById('consoleOutput');
        // The server gives the level of each line: the panel's lines are in the panel's language, so their
        // words say nothing; only the lines of mysql and pv ("output") are read, and those are in English.
        const levels = job.consoleLevels || [];
        let html = '';
        job.consoleLog.split('\n').forEach((line, i) => {
            if (!line.trim()) return;
            let level = levels[i] || '';
            // mysql writes "ERROR 1064", "[Warning]", "1 warning": the word, in any case, and not inside onerror
            if (level === 'output') level = /\berror\b/i.test(line) ? 'error' : /\bwarning\b/i.test(line) ? 'warning' : '';
            html += CONSOLE_LEVELS.includes(level)
                ? '<span class="' + level + '">' + escHtml(line) + '</span>\n'
                : escHtml(line) + '\n';
        });
        console.innerHTML = html;
        console.scrollTop = console.scrollHeight;
    }
}

function onImportComplete(job) {
    const status = document.getElementById('importStatus');
    const badge = document.getElementById('statusBadge');
    const bar = document.getElementById('progressBar');

    status.classList.remove('running');
    bar.classList.remove('progress-bar-animated');

    if (job.status === 'completed') {
        status.classList.add('completed');
        badge.className = 'badge bg-success';
        badge.textContent = t('sqlImport.completed');
        logConsole(t('sqlImport.done'), 'success');
    } else if (job.status === 'completed_with_errors') {
        // mysql went past the statements it refused: what it could do is in, the rest is not
        status.classList.add('warning');
        badge.className = 'badge text-bg-warning';
        badge.textContent = t('sqlImport.completedWithErrors');
        logConsole(tn('sqlImport.doneWithErrors', job.sqlErrors || 0), 'warning');
    } else if (job.status === 'cancelled') {
        badge.className = 'badge text-bg-warning';
        badge.textContent = t('sqlImport.cancelled');
        logConsole(t('sqlImport.cancelledByUser'), 'warning');
    } else {
        status.classList.add('error');
        badge.className = 'badge bg-danger';
        badge.textContent = t('common.errorShort');
        logConsole(t('sqlImport.failed', { error: job.errorMessage }), 'error');
    }

    document.getElementById('btnStartImport').disabled = false;
    document.getElementById('btnCancelImport').classList.add('d-none');
    loadJobHistory();
}

async function cancelImport() {
    if (!currentJobId) return;
    if (!await panelConfirmDanger(t('sqlImport.confirmCancel'))) return;

    // The session's token in the header (panelPost), the answer read by its status: a refusal with the server's words,
    // an answer that is not JSON by its status, never a script error (panelAnswer).
    panelAnswer(panelPost('/api/sql/import/cancel', { jobId: currentJobId }))
    .then(data => {
        if (data.success) {
            logConsole(t('sqlImport.cancelSent'), 'warning');
        } else {
            logConsole(t('sqlImport.cancelError', { error: panelError(data, t('common.unknown')) }), 'error');
            panelRefused(data);
        }
    });
}

/** The state of an import in the history: its colour and its name in the page's language, never the code. */
const IMPORT_STATES = {
    pending: ['text-bg-secondary', 'sqlImport.waiting'],
    running: ['text-bg-primary', 'vhosts.diag.running'],
    completed: ['text-bg-success', 'sqlImport.completed'],
    completed_with_errors: ['text-bg-warning', 'sqlImport.completedWithErrors'],
    cancelled: ['text-bg-secondary', 'sqlImport.cancelled'],
    error: ['text-bg-danger', 'common.errorShort'],
};

function loadJobHistory() {
    panelAnswer(fetch('/api/sql/import/status'))
        .then(data => {
            if (panelRefused(data, document.getElementById('jobHistoryBody'))) return;
            if (data.jobs) {
                const tbody = document.getElementById('jobHistoryBody');
                if (data.jobs.length === 0) {
                    tbody.innerHTML = '<tr><td colspan="4" class="text-center text-muted">' + t('sqlImport.noRecent') + '</td></tr>';
                    return;
                }

                tbody.innerHTML = data.jobs.sort((a,b) => b.startTime - a.startTime).slice(0, 10).map(job => {
                    const fileName = job.sqlFile ? job.sqlFile.split('/').pop() : '—';
                    const duration = job.endTime ? formatDuration(job.endTime - job.startTime) : '--';
                    const state = IMPORT_STATES[job.status] || ['text-bg-secondary', null];
                    return `<tr>
                        <td><small>${escHtml(fileName)}</small></td>
                        <td><small>${escHtml(job.database || '—')}</small></td>
                        <td><span class="badge ${state[0]}">${escHtml(state[1] ? t(state[1]) : String(job.status))}</span></td>
                        <td><small>${duration}</small></td>
                    </tr>`;
                }).join('');
            }
        });
}

function formatDuration(ms) {
    const secs = Math.floor(ms / 1000);
    const mins = Math.floor(secs / 60);
    const hours = Math.floor(mins / 60);
    if (hours > 0) return `${hours}h ${mins % 60}m`;
    if (mins > 0) return `${mins}m ${secs % 60}s`;
    return `${secs}s`;
}

function logConsole(msg, type) {
    const console = document.getElementById('consoleOutput');
    if (type === 'clear') {
        console.innerHTML = '';
        return;
    }
    const timestamp = panelTime();
    const className = type || '';
    console.innerHTML += `<span class="${className}">[${timestamp}] ${escHtml(msg)}</span>\n`;
    console.scrollTop = console.scrollHeight;
}

function clearConsole() {
    document.getElementById('consoleOutput').innerHTML = '<span class="info">' + t('sqlImport.cleared') + '</span>\n';
}



