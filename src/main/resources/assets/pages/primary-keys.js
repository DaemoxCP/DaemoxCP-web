const csrfToken = document.querySelector('meta[name="csrf-token"]').getAttribute('content');
let allTables = [];
let currentFilter = 'all';
panelActions({
    analyzeTables: function () { analyzeTables(); },
    loadDatabases: function () { loadDatabases(); },
    exportReport: function () { exportReport(); },
    filterTables: function (event, element) { filterTables(element.dataset.filter); },
    searchTables: function () { filterTables(currentFilter); },
    copySqlSuggestions: function () { copySqlSuggestions(); }
});
let currentDatabase = '';


    // Every call a POST with the session's token in its header (panelPost), its answer read by its status (panelAnswer):
    // a refusal, a status that is not JSON and the network all {success: false, error}.
    function apiCall(action, params = {}) {
        return panelAnswer(panelPost('/primary_keys_api', { action, ...params }));
    }

    async function loadDatabases() {
        const select = document.getElementById('database-select');
        select.innerHTML = '<option value="">' + t('common.loading') + '</option>';
        const result = await apiCall('list_databases');
        if (panelRefused(result, select)) return;
        if (result.databases) {
            select.innerHTML = '<option value="">' + t('sqlImport.selectDbOption') + '</option>';
            result.databases.forEach(db => {
                const option = document.createElement('option');
                // Supports both the old format (string) and the new one (object {name, description})
                if (typeof db === 'string') {
                    option.value = db;
                    option.textContent = db;
                } else {
                    option.value = db.name;
                    option.textContent = db.description && db.description.trim() !== ''
                        ? db.name + '  —  ' + db.description
                        : db.name;
                }
                select.appendChild(option);
            });
        } else {
            select.innerHTML = '<option value="">' + t('pk.loadError') + '</option>';
        }
    }

    async function analyzeTables() {
        const database = document.getElementById('database-select').value;
        if (!database) { panelSay('warning', t('sqlExport.selectOne')); return; }
        currentDatabase = database;
        const btn = document.querySelector('button[data-action="analyzeTables"]');
        const spinner = btn.querySelector('.loading-spinner');
        spinner.style.display = 'inline-block';
        btn.disabled = true;

        const result = await apiCall('analyze_tables', { database });
        spinner.style.display = 'none';
        btn.disabled = false;

        if (result.success && result.tables) {
            allTables = result.tables;
            updateStats();
            renderTables();
            document.getElementById('stats-row').style.display = 'flex';
            document.getElementById('filter-row').style.display = 'block';
            generateSqlSuggestions();
        } else {
            panelSay('danger', t('common.error', { message: result.error || t('common.unknownErrorCap') }));
        }
    }

    function updateStats() {
        const total = allTables.length;
        const withPK = allTables.filter(tab => tab.hasPrimaryKey).length;
        const withoutPK = total - withPK;
        const percentage = total > 0 ? Math.round((withPK / total) * 100) : 0;
        document.getElementById('stat-total').textContent = total;
        document.getElementById('stat-with-pk').textContent = withPK;
        document.getElementById('stat-without-pk').textContent = withoutPK;
        document.getElementById('stat-percentage').textContent = percentage + '%';
    }

    function filterTables(filter) {
        currentFilter = filter;
        document.querySelectorAll('.filter-btn').forEach(btn => {
            btn.classList.remove('active');
            if (btn.dataset.filter === filter) btn.classList.add('active');
        });
        renderTables();
    }

    function renderTables() {
        const tbody = document.getElementById('tables-body');
        const searchTerm = document.getElementById('search-input').value.toLowerCase();
        let filtered = allTables;
        if (currentFilter === 'with-pk') filtered = filtered.filter(tab => tab.hasPrimaryKey);
        else if (currentFilter === 'without-pk') filtered = filtered.filter(tab => !tab.hasPrimaryKey);
        if (searchTerm) filtered = filtered.filter(tab => tab.name.toLowerCase().includes(searchTerm));
        document.getElementById('table-count').textContent = tn('pk.tableCount', filtered.length);
        if (filtered.length === 0) {
            tbody.innerHTML = '<tr><td colspan="' + (panelHas('kafka') ? 7 : 6) + '" class="text-center text-muted py-4"><i class="fas fa-search" aria-hidden="true"></i> ' + t('pk.noTables') + '</td></tr>';
            return;
        }
        // Table, column and engine names are the site's own (its MySQL user has every right on its database, and a
        // quoted name may hold <, >, " and =): escaped like any text (security review 01/12/2026, F30).
        tbody.innerHTML = filtered.map((table, index) => `
            <tr class="${table.hasPrimaryKey ? 'table-row-ok' : 'table-row-error'}">
                <td class="text-muted">${index + 1}</td>
                <td><code>${escHtml(table.name)}</code></td>
                <td>${table.hasPrimaryKey ? '<span class="badge bg-success"><i class="fas fa-check-circle" aria-hidden="true"></i> ' + t('vhosts.diag.yesCaps') + '</span>' : '<span class="badge bg-danger"><i class="fas fa-times-circle" aria-hidden="true"></i> NO</span>'}</td>
                <td>${table.primaryKeyColumns && table.primaryKeyColumns.length > 0 ? table.primaryKeyColumns.map(c => '<code class="me-1">' + escHtml(c) + '</code>').join('') : '<span class="text-muted">-</span>'}</td>
                <td>${Number.isFinite(table.rowCount) ? panelNumber(table.rowCount) : '-'}</td>
                <td><small class="text-muted">${escHtml(table.engine || '-')}</small></td>
                ${!panelHas('kafka') ? '' : '<td>' + (table.hasPrimaryKey ? '<span class="status-ok"><i class="fas fa-check" aria-hidden="true"></i> ' + t('pk.compatible') + '</span>' : '<span class="status-error"><i class="fas fa-exclamation-triangle" aria-hidden="true"></i> ' + t('pk.notTrackable') + '</span>') + '</td>'}
            </tr>
        `).join('');
    }

    /** A name inside backticks in the SQL the page suggests: a backtick in the name is doubled, as MySQL reads it. */
    function quoted(name) {
        return '`' + String(name).replace(/`/g, '``') + '`';
    }

    function generateSqlSuggestions() {
        const tablesWithoutPK = allTables.filter(tab => !tab.hasPrimaryKey);
        if (tablesWithoutPK.length === 0) { document.getElementById('fix-suggestions').style.display = 'none'; return; }
        document.getElementById('fix-suggestions').style.display = 'block';
        const suggestions = tablesWithoutPK.map(tab => {
            if (!tab.hasIdColumn) {
                // No id column → create id as PRIMARY KEY
                return '-- ' + t('pk.sqlTable', { name: tab.name }) + '\n' +
                       'ALTER TABLE ' + quoted(tab.name) + ' ADD COLUMN `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY FIRST;\n';
            } else if (tab.idIsAutoIncrement) {
                // id is already AUTO_INCREMENT → only add PRIMARY KEY
                return '-- ' + t('pk.sqlTable', { name: tab.name }) + ' (' + t('pk.sqlIdAuto') + ')\n' +
                       'ALTER TABLE ' + quoted(tab.name) + ' ADD PRIMARY KEY (`id`);\n';
            } else if (tab.idIsIndexed) {
                // id is INDEX but NOT auto_increment → create _pk without AUTO_INCREMENT
                return '-- ' + t('pk.sqlTable', { name: tab.name }) + ' (' + t('pk.sqlIdIndex') + ')\n' +
                       'ALTER TABLE ' + quoted(tab.name) + ' ADD COLUMN `_pk` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY FIRST;\n';
            } else {
                // id exists, is not INDEX, is not AUTO_INCREMENT → use id as PRIMARY KEY
                return '-- ' + t('pk.sqlTable', { name: tab.name }) + '\n' +
                       'ALTER TABLE ' + quoted(tab.name) + ' ADD PRIMARY KEY (`id`);\n';
            }
        }).join('\n');
        document.getElementById('sql-suggestions').textContent = suggestions;
    }

    function copySqlSuggestions() {
        const sql = document.getElementById('sql-suggestions').textContent;
        navigator.clipboard.writeText(sql).then(() => panelSay('success', t('pk.copied')));
    }

    function exportReport() {
        if (allTables.length === 0) { panelSay('warning', t('pk.nothingToExport')); return; }
        const withPK = allTables.filter(tab => tab.hasPrimaryKey).length;
        let report = t('pk.reportTitle', { database: currentDatabase }) + '\n';
        report += '='.repeat(60) + '\n\n';
        report += t('pk.reportTotals', { total: allTables.length, with: withPK, without: allTables.length - withPK }) + '\n\n';
        report += t('pk.reportMissing') + '\n';
        allTables.filter(tab => !tab.hasPrimaryKey).forEach(tab => { report += '  - ' + tab.name + '\n'; });
        const blob = new Blob([report], { type: 'text/plain' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = 'pk_report_' + currentDatabase + '.txt';
        a.click();
        URL.revokeObjectURL(url);
    }

    document.addEventListener('DOMContentLoaded', loadDatabases);
