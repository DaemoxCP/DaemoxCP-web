panelActions({
    updateConfirmText: function () { updateConfirmText(); },
    checkConfirmation: function () { checkConfirmation(); },
    truncateDatabase: function () { truncateDatabase(); },
    clearConsole: function () { clearConsole(); }
});
    let selectedDatabase = null;
    let selectedUsername = null;
    let confirmText = '';

    // Load databases

function loadDatabases() {
    panelAnswer(fetch('/api/sql/databases'))
        .then(data => {
            const select = document.getElementById('databaseSelect');
            if (panelRefused(data, select)) return;
            if (data.users && data.users.length > 0) {
                select.innerHTML = '<option value="">' + t('sqlImport.selectDbOption') + '</option>';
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

function updateConfirmText() {
    const select = document.getElementById('databaseSelect');
    const selectedOption = select.options[select.selectedIndex];
    const confirmZone = document.getElementById('confirmZone');
    const confirmInput = document.getElementById('confirmInput');

    if (select.value) {
        selectedDatabase = select.value;
        selectedUsername = selectedOption.dataset.username || 'unknown';
        confirmText = 'EMPTY DATABASE ' + selectedDatabase + ' OF USER ' + selectedUsername;

        document.getElementById('confirmTextDisplay').textContent = confirmText;
        confirmZone.classList.remove('d-none');
        confirmInput.value = '';
        document.getElementById('truncateBtn').disabled = true;
        document.getElementById('confirmFeedback').innerHTML = '<i class="fas fa-keyboard me-1" aria-hidden="true"></i>' + t('truncate.confirmHint');
        document.getElementById('confirmFeedback').className = 'form-text text-muted';

        logConsole(t('truncate.selected', { database: selectedDatabase, user: selectedUsername }), 'info');
        logConsole(t('truncate.typeToConfirm', { text: confirmText }), 'warning');
    } else {
        confirmZone.classList.add('d-none');
        selectedDatabase = null;
        selectedUsername = null;
        confirmText = '';
    }
}

function checkConfirmation() {
    const input = document.getElementById('confirmInput').value;
    const btn = document.getElementById('truncateBtn');
    const feedback = document.getElementById('confirmFeedback');

    if (input === confirmText) {
        btn.disabled = false;
        feedback.innerHTML = '<i class="fas fa-check-circle me-1" aria-hidden="true"></i>' + t('truncate.confirmOk');
        feedback.className = 'form-text text-success';
    } else {
        btn.disabled = true;
        if (input.length > 0) {
            feedback.innerHTML = '<i class="fas fa-times-circle me-1" aria-hidden="true"></i>' + t('truncate.confirmWrong');
            feedback.className = 'form-text text-danger';
        } else {
            feedback.innerHTML = '<i class="fas fa-keyboard me-1" aria-hidden="true"></i>' + t('truncate.confirmHint');
            feedback.className = 'form-text text-muted';
        }
    }
}

function truncateDatabase() {
    if (!selectedDatabase || document.getElementById('confirmInput').value !== confirmText) {
        panelSay('warning', t('truncate.confirmInvalid'));
        return;
    }

    document.getElementById('truncateBtn').disabled = true;
    document.getElementById('truncateBtn').innerHTML = '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + t('truncate.running');

    logConsole(t('truncate.starting', { database: selectedDatabase }), 'warning');

    panelPost('/api/truncate_database', {
        database: selectedDatabase,
        confirm_text: document.getElementById('confirmInput').value
    })
    .then(r => r.json())
    .then(data => {
        if (data.success) {
            logConsole('════════════════════════════════════', 'success');
            logConsole(t('truncate.done'), 'success');
            logConsole('════════════════════════════════════', 'success');
            logDropped(data, 'success');

            // Reset form
            document.getElementById('databaseSelect').value = '';
            document.getElementById('confirmZone').classList.add('d-none');
            document.getElementById('confirmInput').value = '';
            selectedDatabase = null;
            selectedUsername = null;
            confirmText = '';
        } else {
            logConsole(t('truncate.error', { message: panelError(data, t('common.unknownErrorCap')) }), 'error');
            // Emptied only in part: what went away anyway.
            if (data.total_dropped > 0) logDropped(data, 'warning');
        }

        document.getElementById('truncateBtn').disabled = false;
        document.getElementById('truncateBtn').innerHTML = '<i class="fas fa-trash-alt me-2" aria-hidden="true"></i>' + t('truncate.button');
    })
    .catch(e => {
        logConsole(t('truncate.error', { message: e.message }), 'error');
        document.getElementById('truncateBtn').disabled = false;
        document.getElementById('truncateBtn').innerHTML = '<i class="fas fa-trash-alt me-2" aria-hidden="true"></i>' + t('truncate.button');
    });
}

function clearConsole() {
    document.getElementById('consoleOutput').innerHTML = '<span class="info">' + t('sqlImport.cleared') + '</span>\n';
}

// How many objects the server deleted, in total and by type.
function logDropped(data, type) {
    logConsole(t('truncate.dropped', { n: data.total_dropped || 0 }), type);
    if (data.events_dropped > 0) logConsole('  - ' + t('truncate.count.events', { n: data.events_dropped }), 'info');
    if (data.triggers_dropped > 0) logConsole('  - ' + t('truncate.count.triggers', { n: data.triggers_dropped }), 'info');
    if (data.views_dropped > 0) logConsole('  - ' + t('truncate.count.views', { n: data.views_dropped }), 'info');
    if (data.procedures_dropped > 0) logConsole('  - ' + t('truncate.count.procedures', { n: data.procedures_dropped }), 'info');
    if (data.functions_dropped > 0) logConsole('  - ' + t('truncate.count.functions', { n: data.functions_dropped }), 'info');
    if (data.tables_dropped > 0) logConsole('  - ' + t('truncate.count.tables', { n: data.tables_dropped }), 'info');
}

function logConsole(msg, type) {
    const cons = document.getElementById('consoleOutput');
    const timestamp = panelTime();
    const className = type || '';
    cons.innerHTML += `<span class="${className}">[${timestamp}] ${escHtml(msg)}</span>\n`;
    cons.scrollTop = cons.scrollHeight;
}



loadDatabases();
