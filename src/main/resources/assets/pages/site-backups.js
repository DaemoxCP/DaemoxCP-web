panelActions({
    createBackup: function () { createBackup(); },
    loadBackups: function () { loadBackups(); },
    downloadBackup: function (event, node) { downloadBackup(node.dataset.name); },
    deleteBackup: function (event, node) { deleteBackup(node.dataset.name); }
});
let csrfToken = document.getElementById('csrf_token').value;



    // The sites: {success: true, sites: [names]} (the pages' shape); a refusal or no answer said, never an empty list.
    async function loadDomains() {
        const d = await panelAnswer(fetch('/get_vhosts'));
        const select = document.getElementById('domainSelect');
        select.innerHTML = '<option value="">' + t('backups.selectDomainOption') + '</option>';
        if (d.success !== true || !Array.isArray(d.sites)) {
            panelSay('danger', t('common.error', { message: panelError(d, t('common.unknownErrorDot')) }));
            return;
        }
        d.sites.filter(x => typeof x === 'string').forEach(name => {
            const opt = document.createElement('option');
            opt.value = name;
            opt.textContent = name;
            select.appendChild(opt);
        });
    }

    async function loadBackups() {
        const container = document.getElementById('backupsList');
        container.innerHTML = '<div class="text-center text-muted py-4"><i class="fas fa-spinner fa-spin fa-2x mb-2" aria-hidden="true"></i><p>' + t('common.loading') + '</p></div>';

        try {
            const data = await panelAnswer(fetch('/api/website_backups/list'));
            if (panelRefused(data, container)) return;

            if (!data.backups || data.backups.length === 0) {
                container.innerHTML = '<div class="text-center text-muted py-4"><i class="fas fa-folder-open fa-2x mb-2" aria-hidden="true"></i><p>' + t('backups.none') + '</p></div>';
                return;
            }

            // Server text (backup name, date, size): escaped, in attributes too (security review 01/12/2026).
            // Each backup with its download and its deletion: both ask who you are, as the server wants.
            let html = '';
            data.backups.forEach(b => {
                html += `
                    <div class="backup-item card mb-2">
                        <div class="card-body py-2 px-3 backup-row">
                            <div class="backup-name">
                                <strong><i class="fas fa-file-archive me-1 text-success" aria-hidden="true"></i>${escHtml(b.name)}</strong>
                                <br><small class="text-muted">${escHtml(b.date)} - <span class="backup-size">${escHtml(b.size)}</span></small>
                            </div>
                            <div class="backup-actions">
                                <button type="button" class="btn btn-outline-primary" data-action="downloadBackup" data-name="${escHtml(b.name)}"
                                        aria-label="${escHtml(t('backups.downloadOne', { name: b.name }))}">
                                    <i class="fas fa-download me-1" aria-hidden="true"></i>${escHtml(t('backups.download'))}
                                </button>
                                <button type="button" class="btn btn-outline-danger" data-action="deleteBackup" data-name="${escHtml(b.name)}"
                                        aria-label="${escHtml(t('backups.deleteOne', { name: b.name }))}">
                                    <i class="fas fa-trash-alt me-1" aria-hidden="true"></i>${escHtml(t('backups.delete'))}
                                </button>
                            </div>
                        </div>
                    </div>
                `;
            });
            container.innerHTML = html;
        } catch (e) {
            container.innerHTML = '<div class="alert alert-danger">' + escHtml(t('common.error', { message: e.message })) + '</div>';
        }
    }

    async function createBackup() {
        const domain = document.getElementById('domainSelect').value;
        if (!domain) {
            panelSay('warning', t('backups.selectOne'));
            return;
        }

        const btn = document.getElementById('createBackupBtn');
        const progressContainer = document.getElementById('progressContainer');
        const resultDiv = document.getElementById('backupResult');

        btn.disabled = true;
        btn.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + t('backups.creatingShort');
        progressContainer.classList.add('active');
        resultDiv.style.display = 'none';

        try {
            let data = await panelAnswer(fetch('/api/website_backups/create', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': csrfToken },
                body: JSON.stringify({ domain: domain })
            }));
            // A large site: the panel goes on by itself, and the page asks how it goes.
            if (data.running) {
                document.getElementById('progressLabel').textContent = t('common.stillWorking');
                data = await panelFollow(() => fetch('/api/website_backups/list?' + new URLSearchParams({ site: domain, job: data.running })));
            }

            resultDiv.style.display = 'block';
            if (data.success) {
                resultDiv.innerHTML = '<div class="alert alert-success"><i class="fas fa-check-circle me-2" aria-hidden="true"></i>' + escHtml(t('backups.created')) + ' <strong>' + escHtml(data.filename) + '</strong><br><small>' + escHtml(t('backups.size', { size: data.size })) + '</small>'
                    + (data.warning ? '<br><small>' + escHtml(data.warning) + '</small>' : '') + '</div>';
                loadBackups();
            } else {
                // The error can carry zip's words, with the site's file names: text, never markup.
                resultDiv.innerHTML = '<div class="alert alert-danger"><i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(data.error || t('common.unknownErrorCap')) + '</div>';
            }
        } catch (e) {
            resultDiv.style.display = 'block';
            resultDiv.innerHTML = '<div class="alert alert-danger"><i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: e.message })) + '</div>';
        }

        btn.disabled = false;
        btn.innerHTML = '<i class="fas fa-archive me-1" aria-hidden="true"></i>' + t('backups.createZip');
        progressContainer.classList.remove('active');
        document.getElementById('progressLabel').textContent = t('backups.creating');
    }

    // A backup taken: first only whether it can be (the panel asks who you are there, when the server wants it), then
    // the browser goes to the file itself, inside the confirmation's time.
    async function downloadBackup(name) {
        const url = '/api/website_backups/download?file=' + encodeURIComponent(name);
        try {
            const r = await fetch(url + '&check=1');
            const data = await r.json();
            if (!data.success) {
                panelSay('danger', data.error || t('common.unknownErrorCap'));
                return;
            }
            window.location.href = url;
        } catch (e) {
            panelSay('danger', t('common.error', { message: e.message }));
        }
    }

    // A backup deleted, after a question: it cannot be undone.
    async function deleteBackup(name) {
        if (!await panelConfirmDanger(t('backups.deleteConfirm', { name: name }))) return;
        try {
            const r = await fetch('/api/website_backups/delete', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': csrfToken },
                body: JSON.stringify({ filename: name })
            });
            const data = await r.json();
            if (!data.success) {
                panelSay('danger', data.error || t('common.unknownErrorCap'));
                return;
            }
            panelSay('success', t('backups.deleted', { name: name }));
            loadBackups();
        } catch (e) {
            panelSay('danger', t('common.error', { message: e.message }));
        }
    }

    loadDomains();
    loadBackups();
