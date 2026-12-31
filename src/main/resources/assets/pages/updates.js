// ---------- MySQL 8.0 -> 8.4 migration ----------
let my84CanProceed = false;

function my84Badge(level) {
    if (level === 'ok')    return '<span class="badge bg-success">OK</span>';
    if (level === 'warn')  return '<span class="badge bg-warning text-dark">' + escHtml(t('my84.badgeWarn')) + '</span>';
    return '<span class="badge bg-danger">' + escHtml(t('my84.badgeBlock')) + '</span>';
}

async function my84Preflight() {
    const el = document.getElementById('my84-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('my84.checking'));
    const r = await sysApi('mysql84_preflight');
    if (panelRefused(r, el)) return;
    my84CanProceed = !!r.canProceed;

    let html = '<div class="table-responsive"><table class="table table-sm align-middle mb-3"><caption class="visually-hidden">' + escHtml(t('updates.mysql84.title')) + '</caption>'
             + '<thead class="table-light"><tr><th scope="col" class="w-8rem">' + escHtml(t('my84.colResult')) + '</th><th scope="col" class="w-16rem">' + escHtml(t('my84.colCheck')) + '</th><th scope="col">' + escHtml(t('my84.colDetail')) + '</th></tr></thead><tbody>';
    (r.checks || []).forEach(c => {
        html += '<tr><td>' + my84Badge(c.level) + '</td>'
              + '<td class="small"><strong>' + escHtml(c.label) + '</strong></td>'
              + '<td class="small">' + escHtml(c.detail) + '</td></tr>';
    });
    html += '</tbody></table></div>';

    if (r.alreadyDone) {
        html += '<div class="alert alert-success py-2 mb-0">'
              + '<i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('my84.alreadyDone')) + '</div>';
    } else if (r.blocked) {
        html += '<div class="alert alert-danger py-2 mb-0">'
              + '<strong>' + escHtml(t('my84.blockedTitle')) + '</strong> ' + escHtml(t('my84.blockedText')) + '</div>';
    } else {
        html += '<div class="alert alert-warning py-2">'
              + '<strong>' + escHtml(t('my84.allPassed')) + '</strong> ' + escHtml(t('my84.whatHappens'))
              + '<ol class="mb-2 mt-2 small">'
              + (panelHas('kafka') ? '<li>' + escHtml(t('my84.step1')) + '</li>' : '')
              + '<li>' + escHtml(t('my84.step2')) + '</li>'
              + '<li>' + t('my84.step3.html', { dir: escHtml(r.dataDir), mb: escHtml(shownCount(r.dataDirMb)) }) + '</li>'
              + '<li>' + t('my84.step4.html') + '</li>'
              + '<li>' + escHtml(t('my84.step5')) + '</li>'
              + '<li>' + t('my84.step6.html') + '</li>'
              + '<li>' + escHtml(t('my84.step7')) + '</li>'
              + '</ol>'
              + escHtml(t('my84.downtime'))
              + '</div>'
              + '<button class="btn btn-danger" data-action="my84Run"><i class="fas fa-play me-1" aria-hidden="true"></i>' + escHtml(t('my84.start')) + '</button>';
    }
    el.innerHTML = html;
}

async function my84Run() {
    if (!my84CanProceed) { panelSay('warning', t('my84.runCheckFirst')); return; }
    if (!await panelConfirmDanger(t('my84.confirm'))) return;
    const el = document.getElementById('my84-result');
    const pre = document.getElementById('my84-log');
    const r = await sysApi('mysql84_upgrade', { confirm: 'MIGRATE TO 8.4' });
    if (panelRefused(r, el)) return;
    el.innerHTML = '<span class="text-info"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('my84.running')) + '</span>';
    pre.style.display = 'block';
    my84Poll(r.jobId, el, pre);
}

async function my84Poll(id, el, pre) {
    const s = await panelQuietly(() => sysApi('update_job_status', { jobId: id }));
    // Refused (the job not known, the session gone): said, and the following stops; before, asked for ever.
    if (!panelNoAnswer(s) && panelRefused(s, el)) { my84Backups(); return; }
    if (s.success && s.job) {
        pre.textContent = s.job.consoleLog || '';
        pre.scrollTop = pre.scrollHeight;
        if (s.job.status === 'completed') {
            el.innerHTML = '<span class="text-success"><i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('my84.done')) + '</span>';
            my84Backups();
            return;
        }
        if (s.job.status === 'error') {
            el.innerHTML = '<div class="alert alert-danger py-2 mb-0"><strong>' + escHtml(t('my84.failedTitle')) + '</strong> '
                         + escHtml(s.job.errorMessage) + '<br>' + escHtml(t('my84.failedHint')) + '</div>';
            my84Backups();
            return;
        }
    }
    panelLater(() => my84Poll(id, el, pre), 3000);
}

async function my84Backups() {
    const el = document.getElementById('my84-backups');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('my84.readingCopies'));
    const r = await sysApi('mysql84_backups');
    if (panelRefused(r, el)) return;
    if (!r.backups || !r.backups.length) {
        el.innerHTML = '<span class="text-muted small">' + escHtml(t('my84.noCopies', { root: r.root })) + '</span>';
        return;
    }
    let html = '<table class="table table-cards table-sm align-middle mb-0"><caption class="visually-hidden">' + escHtml(t('updates.mysql84.backupsTitle')) + '</caption><thead class="table-light"><tr>'
             + '<th scope="col">' + escHtml(t('my84.colCopy')) + '</th><th scope="col">' + escHtml(t('my84.colSize')) + '</th><th scope="col">' + escHtml(t('my84.colState')) + '</th><th scope="col" class="text-end">' + escHtml(t('my84.colActions')) + '</th></tr></thead><tbody>';
    r.backups.forEach(b => {
        html += '<tr><td class="small"><code>' + escHtml(b.id) + '</code></td>'
              + '<td class="small">' + (typeof b.sizeMb === 'number' ? escHtml(b.sizeMb + ' MB') : '-') + '</td>'
              + '<td class="small">' + (b.usable
                  ? '<span class="text-success">' + escHtml(t('my84.usable', { n: b.pkgFiles })) + '</span>'
                  : '<span class="text-danger">' + escHtml(t('my84.incomplete')) + '</span>') + '</td>'
              + '<td class="text-end">'
              + (b.usable ? '<button class="btn btn-sm btn-outline-warning me-1" data-action="my84Rollback" data-id="' + escHtml(b.id) + '">'
                            + '<i class="fas fa-rotate-left me-1" aria-hidden="true"></i>' + escHtml(t('my84.back')) + '</button>' : '')
              + '<button class="btn btn-sm btn-outline-danger" data-action="my84Delete" data-id="' + escHtml(b.id) + '">'
              + '<i class="fas fa-trash me-1" aria-hidden="true"></i>' + escHtml(t('my84.delete')) + '</button></td></tr>';
    });
    html += '</tbody></table>';
    el.innerHTML = html;
}

async function my84Rollback(id) {
    if (!await panelConfirmDanger(t('my84.confirmRollback', { id: id }))) return;
    const el = document.getElementById('my84-result');
    const pre = document.getElementById('my84-log');
    const r = await sysApi('mysql84_rollback', { confirm: 'BACK TO 8.0', backupId: id });
    if (panelRefused(r, el)) return;
    el.innerHTML = '<span class="text-info"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('my84.restoring')) + '</span>';
    pre.style.display = 'block';
    my84Poll(r.jobId, el, pre);
}

async function my84Delete(id) {
    if (!await panelConfirmDanger(t('my84.confirmDelete', { id: id }))) return;
    const r = await sysApi('mysql84_backup_delete', { confirm: 'DELETE', backupId: id });
    if (!r.success) { panelSay('danger', t('my84.notDeleted', { error: r.error || '' })); return; }
    my84Backups();
}

        // ---------- package branch: quarterly or latest (PkgBranch on the server) ----------
        let branchData = null, branchTarget = '';

        function branchEl(tag, cssClass, textValue) {
            const e = document.createElement(tag);
            if (cssClass) e.className = cssClass;
            if (textValue !== undefined && textValue !== null) e.textContent = textValue;
            return e;
        }

        async function branchStatus() {
            const box = document.getElementById('branch-body');
            box.textContent = t('updates.branch.reading');
            document.getElementById('branch-preview').textContent = '';
            const r = await sysApi('branch_status');
            box.textContent = '';
            if (panelRefused(r, box)) return;
            branchData = r;
            const headRow = branchEl('p', 'mb-1');
            if (r.branch === 'quarterly' || r.branch === 'latest') {
                headRow.append(...tNodes('updates.branch.from', {
                    branch: branchEl('span', 'badge ' + (r.branch === 'latest' ? 'bg-info text-dark' : 'bg-secondary') + ' fs-6', r.branch) }));
            } else if (r.branch === 'mixed') {
                headRow.appendChild(branchEl('span', 'badge bg-warning text-dark fs-6', t('updates.branch.mixed')));
            } else {
                const noBranch = branchEl('span', 'badge bg-secondary fs-6');
                panelIconText(noBranch, 'fa-code-branch', t('updates.branch.none'));
                headRow.appendChild(noBranch);
            }
            box.appendChild(headRow);
            box.appendChild(branchEl('p', 'small mb-2', r.explanation));

            const tab = branchEl('table', 'table table-sm align-middle mb-2 table-cards');
            tab.setAttribute('aria-label', t('updates.branch.table'));
            const th = tab.createTHead().insertRow();
            const columns = [t('updates.branch.col.repo'), t('home.col.purpose'), t('updates.branch.col.branch'), t('updates.branch.col.enabled'), t('updates.branch.col.url')];
            columns.forEach(itemName => {
                const c = branchEl('th', '', itemName);
                c.scope = 'col';
                th.appendChild(c);
            });
            const bodyPart = tab.createTBody();
            (r.repository || []).forEach(x => {
                const tr = bodyPart.insertRow();
                [[x.name, columns[0]], [x.role, columns[1]], [x.branch || '-', columns[2]], [x.enabled ? t('common.yes') : t('common.no'), columns[3]]].forEach(([textValue, caption]) => {
                    const td = branchEl('td', '', textValue);
                    td.setAttribute('data-label', caption);
                    tr.appendChild(td);
                });
                const urlCell = branchEl('td');
                urlCell.setAttribute('data-label', columns[4]);
                urlCell.style.overflowWrap = 'anywhere';
                urlCell.appendChild(branchEl('code', 'small', x.url));
                tr.appendChild(urlCell);
            });
            const panelBox = branchEl('div', 'table-responsive');
            panelBox.appendChild(tab);
            box.appendChild(panelBox);

            const file = branchEl('p', 'small text-muted mb-2');
            if (r.panelOwnedFile) {
                file.append(...tNodes('updates.branch.panelFile', { file: branchEl('code', '', r.file) }));
            } else {
                file.textContent = t('updates.branch.noPanelFile');
            }
            box.appendChild(file);
            if (r.base) box.appendChild(branchEl('p', 'small text-muted mb-2', r.base));

            if (!r.changeable) {
                box.appendChild(branchEl('div', 'alert alert-secondary py-2 small mb-0', r.reason));
                return;
            }
            const actionsBox = branchEl('div', 'd-flex flex-wrap gap-2');
            (r.to || []).forEach(v => {
                const b = branchEl('button', 'btn btn-sm btn-outline-warning');
                panelIconText(b, 'fa-code-branch', t('updates.branch.switchTo', { branch: v }));
                b.type = 'button';
                b.addEventListener('click', () => branchPreview(v));
                actionsBox.appendChild(b);
            });
            box.appendChild(actionsBox);
        }

        async function branchPreview(direction) {
            const box = document.getElementById('branch-preview');
            box.textContent = t('updates.branch.preparing');
            document.getElementById('branch-result').textContent = '';
            const r = await sysApi('branch_preview', { to: direction });
            box.textContent = '';
            if (!r.success) { box.appendChild(branchEl('div', 'alert alert-danger py-2 small', r.error)); return; }
            if (!r.possible) { box.appendChild(branchEl('div', 'alert alert-secondary py-2 small', r.reason)); return; }
            branchTarget = direction;
            branchData.fingerprint = r.fingerprint;
            const card = branchEl('div', 'border rounded p-3');
            const previewTitle = branchEl('h3', 'h6 mb-2');
            panelIconText(previewTitle, 'fa-list-check', t('updates.branch.previewTitle', { from: r.from, to: direction }));
            card.appendChild(previewTitle);
            const changes = branchEl('ul', 'small mb-2');
            (r.changes || []).forEach(c => {
                const li = branchEl('li');
                li.style.overflowWrap = 'anywhere';
                li.appendChild(branchEl('strong', '', c.name + ': '));
                li.append(...tNodes('updates.branch.change', { from: branchEl('code', '', c.from), to: branchEl('code', '', c.to) }));
                changes.appendChild(li);
            });
            card.appendChild(changes);
            const warningList = branchEl('ul', 'small text-caution mb-2');
            (r.warnings || []).forEach(a => warningList.appendChild(branchEl('li', '', a)));
            card.appendChild(warningList);
            const whereText = branchEl('p', 'small mb-1');
            whereText.append(...tNodes('updates.branch.fileWritten', { file: branchEl('code', '', r.file) }));
            card.appendChild(whereText);
            card.appendChild(branchEl('pre', 'small border rounded p-2 mb-1', r.content));
            if (r.howBack) card.appendChild(branchEl('p', 'small text-muted mb-2', r.howBack));
            const lab = branchEl('label', 'form-label small mb-1', t('updates.branch.confirmLabel', { branch: direction }));
            lab.htmlFor = 'branch-confirm';
            card.appendChild(lab);
            const rowEl = branchEl('div', 'd-flex flex-wrap gap-2 align-items-center');
            const inp = branchEl('input', 'form-control form-control-sm');
            inp.id = 'branch-confirm';
            inp.style.maxWidth = '14rem';
            inp.autocomplete = 'off';
            inp.spellcheck = false;
            const goButton = branchEl('button', 'btn btn-sm btn-danger');
            panelIconText(goButton, 'fa-code-branch', t('updates.branch.switch'));
            goButton.type = 'button';
            goButton.id = 'branch-go';
            goButton.disabled = true;
            inp.addEventListener('input', () => { goButton.disabled = inp.value.trim() !== direction; });
            goButton.addEventListener('click', branchChange);
            const cancelButton = branchEl('button', 'btn btn-sm btn-secondary');
            panelIconText(cancelButton, 'fa-xmark', t('common.cancel'));
            cancelButton.type = 'button';
            cancelButton.addEventListener('click', () => { box.textContent = ''; });
            rowEl.append(inp, goButton, cancelButton);
            card.appendChild(rowEl);
            box.appendChild(card);
            inp.focus();
        }

        async function branchChange() {
            const inp = document.getElementById('branch-confirm');
            const outcome = document.getElementById('branch-result');
            if (!inp || inp.value.trim() !== branchTarget) return;
            document.getElementById('branch-go').disabled = true;
            const r = await sysApi('branch_change', { to: branchTarget, fingerprint: branchData.fingerprint, confirm: inp.value.trim() });
            if (!r.success) {
                outcome.textContent = '';
                outcome.appendChild(branchEl('div', 'alert alert-danger py-2 small mb-0', r.error || t('updates.branch.notStarted')));
                document.getElementById('branch-go').disabled = false;
                return;
            }
            document.getElementById('branch-preview').textContent = '';
            outcome.textContent = t('updates.branch.running');
            const pre = document.getElementById('branch-log');
            pre.style.display = 'block';
            pre.textContent = '';
            branchFollow(r.jobId);
        }

        async function branchFollow(id) {
            const s = await panelQuietly(() => sysApi('update_job_status', { jobId: id }));
            const outcome = document.getElementById('branch-result');
            const pre = document.getElementById('branch-log');
            // Refused (the job not known, the session gone): said, and the following stops; before, asked for ever.
            if (!panelNoAnswer(s) && panelRefused(s, outcome)) { branchStatus(); return; }
            if (s.success && s.job) {
                pre.textContent = s.job.consoleLog || '';
                pre.scrollTop = pre.scrollHeight;
                if (s.job.status === 'completed' || s.job.status === 'error') {
                    outcome.textContent = '';
                    const ok = s.job.status === 'completed';
                    const textValue = ok ? ((s.job.result && s.job.result.message) || t('updates.branch.done'))
                                     : (s.job.errorMessage || t('updates.branch.failed'));
                    outcome.appendChild(branchEl('div', 'alert ' + (ok ? 'alert-success' : 'alert-danger') + ' py-2 small mb-0', textValue));
                    branchStatus();
                    return;
                }
            }
            panelLater(() => branchFollow(id), 2000);
        }

        branchStatus();
        function relDate(iso, withTime) {
            const d = new Date(iso);
            if (!iso || isNaN(d.getTime())) return '';
            const o = withTime ? { day: 'numeric', month: 'long', year: 'numeric', hour: '2-digit', minute: '2-digit', timeZoneName: 'short' }
                               : { day: 'numeric', month: 'long', year: 'numeric' };
            try {
                return new Intl.DateTimeFormat(panelLang(), o).format(d);
            } catch (e) {
                return panelDateTime(d);
            }
        }

        function relEl(tag, className, text) {
            const el = document.createElement(tag);
            if (className) el.className = className;
            if (text !== undefined) el.textContent = text;
            return el;
        }

        // The link to the release: only if it really is the page of a release of a GitHub repository.
        function relLink(release, text) {
            const url = String(release && release.url || '');
            if (!/^https:\/\/github\.com\/[A-Za-z0-9-]+\/[A-Za-z0-9._-]+\/releases\/tag\/[A-Za-z0-9._-]+$/.test(url)) return null;
            const a = relEl('a', 'alert-link', text);
            a.href = url;
            a.rel = 'noopener noreferrer';
            return a;
        }

        // Every text with its key written in full: that is how I18nTest finds them in both languages.
        function relReason(r) {
            const code = String(r.error || '');
            if (/^http_\d{3}$/.test(code)) return t('rel.err.http', { code: code.slice(5) });
            switch (code) {
                case 'network': return t('rel.err.network');
                case 'no_ipv4': return t('rel.err.no_ipv4');
                case 'not_found': return t('rel.err.not_found', { repository: r.repository || '' });
                case 'rate_limited': return t('rel.err.rate_limited');
                case 'invalid': return t('rel.err.invalid');
                case 'too_large': return t('rel.err.too_large');
                case 'unknown_version': return t('rel.err.unknown_version');
                default: return code;
            }
        }

        function relRender(r, note) {
            const out = document.getElementById('relOutcome');
            if (!out) return;
            document.getElementById('relRunning').textContent = /^\d+\.\d+\.\d+/.test(r.current || '')
                ? t('rel.running', { version: r.current }) : t('rel.runningUnknown');
            const auto = document.getElementById('relAuto');
            auto.checked = !!r.enabled;
            auto.disabled = false;
            document.getElementById('relAutoHint').textContent = t('rel.autoHint', { repository: r.repository || '' });
            document.getElementById('relAutoState').textContent = r.enabled ? t('rel.autoOn') : t('rel.autoOff');

            out.replaceChildren();
            if (r.newest) {
                const box = relEl('div', 'alert alert-info mb-2');
                const icon = relEl('i', 'fas fa-gift me-2');
                icon.setAttribute('aria-hidden', 'true');
                box.append(icon);
                const said = { version: r.newest.version, date: relDate(r.newest.publishedAt, false) || '?' };
                box.append(relEl('span', '', r.newest.preRelease ? t('rel.availablePre', said) : t('rel.available', said)));
                const a = relLink(r.newest, t('rel.link'));
                if (a) box.append(' ', a);
                out.append(box);
            }
            if (!r.checkedAt) {
                out.append(relEl('p', 'small text-muted mb-2', t('rel.never')));
            } else if (r.ok === false) {
                out.append(relEl('p', 'small text-danger mb-2', t('rel.failed', { date: relDate(r.checkedAt, true), reason: relReason(r) })));
            } else if (!r.newest) {
                out.append(relEl('p', 'small text-success mb-2', t('rel.upToDate', { date: relDate(r.checkedAt, true) })));
            } else {
                out.append(relEl('p', 'small text-muted mb-2', t('rel.lastCheck', { date: relDate(r.checkedAt, true) })));
            }
            if (note) out.append(relEl('p', 'small text-muted mb-2', note));
            if (r.update) relUpdateRender(r, r.update);
            else if (r.repository) relUpdateRefresh(r);
        }

        function relError(message) {
            const out = document.getElementById('relOutcome');
            if (!out) return;
            const said = relEl('p', 'small text-danger mb-2', t('rel.notRead', { error: message || '?' }));
            said.setAttribute('role', 'alert');
            out.replaceChildren(said);
        }

        async function relLoad() {
            let r;
            try { r = await sysApi('panel_release'); } catch (e) { relError(e.message); return; }
            if (!r || !r.success) { relError(r && r.error); return; }
            relRender(r);
        }

        async function relCheckNow() {
            const button = document.getElementById('relCheckButton');
            const icon = document.getElementById('relCheckIcon');
            button.disabled = true;
            icon.className = 'fas fa-spinner fa-spin me-1';
            document.getElementById('relOutcome').replaceChildren(relEl('p', 'small text-muted mb-2', t('rel.checking')));
            try {
                const r = await sysApi('panel_release_check');
                // Without a repository the response is not the check's (a missing permission, the page's network).
                if (!r || !r.repository) { relError(r && r.error); return; }
                relRender(r, r.justChecked ? t('rel.justChecked') : (!r.success ? relReason(r) : ''));
            } catch (e) {
                relError(e.message);
            } finally {
                button.disabled = false;
                icon.className = 'fas fa-magnifying-glass me-1';
            }
        }

        async function relSetAuto(input) {
            const wanted = !!input.checked;
            input.disabled = true;
            let r;
            try { r = await sysApi('panel_release_auto', { enabled: wanted }); } catch (e) { r = { success: false, error: e.message }; }
            if (!r || !r.success) {
                input.checked = !wanted;
                input.disabled = false;
                document.getElementById('relAutoState').textContent = r && r.error ? r.error : t('rel.notRead', { error: '?' });
                return;
            }
            relRender(r);
        }

        // ---------- the update with one click (PanelUpdate, ONE-CLICK-UPDATE.md stage 2) ----------
        // The server asks the work part to download the release, then starts daemoxcp-web-update detached, and answers
        // at once; the page asks where it is every three seconds. The program stops the panel: while it is down the
        // requests fail, and the page says it is restarting; when the panel answers again the session is gone (a restart
        // signs everyone out), so the page offers to sign in, back to this page, and the card then shows how it ended,
        // from the program's own state file. The release's files and their signature are one line: the program copies
        // and checks the description first, then the jar.
        const REL_STEPS = ['download', 'files', 'checks', 'snapshot', 'stop', 'boot_environment', 'copy', 'swap',
            'first_start', 'compare_first', 'second_start', 'compare_second'];
        let relPollTimer = null;
        let relPollBusy = false;
        let relShownStep = '';

        function relStep(step) { return step === 'signature' ? 'files' : String(step || ''); }

        // Every text with its key written in full: that is how I18nTest finds them in both languages.
        function relStepText(step) {
            switch (relStep(step)) {
                case 'download': return t('rel.upd.step.download');
                case 'files': return t('rel.upd.step.files');
                case 'checks': return t('rel.upd.step.checks');
                case 'snapshot': return t('rel.upd.step.snapshot');
                case 'stop': return t('rel.upd.step.stop');
                case 'boot_environment': return t('rel.upd.step.boot_environment');
                case 'copy': return t('rel.upd.step.copy');
                case 'swap': return t('rel.upd.step.swap');
                case 'first_start': return t('rel.upd.step.first_start');
                case 'compare_first': return t('rel.upd.step.compare_first');
                case 'second_start': return t('rel.upd.step.second_start');
                case 'compare_second': return t('rel.upd.step.compare_second');
                case 'rollback': return t('rel.upd.step.rollback');
                case 'done': return t('rel.upd.step.done');
                default: return String(step || '?');
            }
        }

        // Why the button is not there, or why the start was refused: a code of the server, or its own sentence.
        function relNotNow(code, detail) {
            const said = { detail: detail || '?', job: detail || '?' };
            switch (code) {
                case 'running': return t('rel.upd.no.running');
                case 'not_installed': return t('rel.upd.no.not_installed');
                case 'no_daemon': return t('rel.upd.no.no_daemon');
                case 'restart': return t('rel.upd.no.restart');
                case 'jump': return t('rel.upd.no.jump');
                case 'work_part': return t('rel.upd.no.work_part', said);
                case 'handoff': return t('rel.upd.no.handoff', said);
                case 'busy': return t('rel.upd.no.busy', said);
                case 'not_newest': return t('rel.upd.no.not_newest');
                case 'bad_version': return t('rel.upd.no.bad_version');
                case 'cannot_start': return t('rel.upd.no.cannot_start');
                case 'nothing_newer': return t('rel.upd.no.nothing_newer');
                default: return String(code || '?');
            }
        }

        // Why the release was not downloaded: a reason of the work part's closed list (ReleaseDownload.ERROR).
        function relDownloadReason(code, file) {
            const said = { file: file || '?' };
            if (/^http_\d{3}$/.test(code)) return t('rel.upd.dl.http', { code: code.slice(5), file: file || '?' });
            switch (code) {
                case 'network': return t('rel.upd.dl.network');
                case 'no_ipv4': return t('rel.upd.dl.no_ipv4');
                case 'not_found': return t('rel.upd.dl.not_found', said);
                case 'too_large': return t('rel.upd.dl.too_large', said);
                case 'wrong_size': return t('rel.upd.dl.wrong_size', said);
                case 'redirect': return t('rel.upd.dl.redirect', said);
                case 'timeout': return t('rel.upd.dl.timeout');
                case 'busy': return t('rel.upd.dl.busy');
                case 'no_folder': return t('rel.upd.dl.no_folder');
                case 'write': return t('rel.upd.dl.write');
                case 'work_part': return t('rel.upd.dl.work_part');
                default: return String(code || '?');
            }
        }

        // A command to type on the server, as code the reader can select.
        function relCommand(text) {
            const pre = relEl('pre', 'small p-2 border rounded mb-0');
            pre.append(relEl('code', '', text));
            return pre;
        }

        function relIcon(name) {
            const i = relEl('i', 'fas ' + name + ' me-2');
            i.setAttribute('aria-hidden', 'true');
            return i;
        }

        // How the last update ended, from the program's state file. The detail is the program's own English line, shown
        // as text.
        function relLastOutcome(last) {
            const said = { version: last.version || '?', from: last.from || '?', date: relDate(last.updated, true) || '?',
                step: relStepText(last.step), be: last.bootEnvironment || '?', work: last.work || '?' };
            let cls = 'alert-warning', icon = 'fa-triangle-exclamation', text, command = '', detail = true;
            switch (last.state) {
                case 'done':
                    cls = 'alert-success'; icon = 'fa-circle-check'; text = t('rel.upd.done', said); detail = false;
                    if (last.work) command = 'daemoxcp-web-update rollback';
                    break;
                case 'rolled_back':
                    if (last.command === 'rollback') {
                        cls = 'alert-info'; icon = 'fa-rotate-left'; text = t('rel.upd.rolledBackByHand', said); detail = false;
                        break;
                    }
                    text = t('rel.upd.rolledBack', said); command = 'daemoxcp-web-update rollback --full ' + (last.work || '');
                    break;
                case 'failed':
                    if (last.downloadError) {
                        text = t('rel.upd.downloadFailed', Object.assign({ reason: relDownloadReason(last.downloadError, last.downloadFile) }, said));
                        detail = false;
                    } else text = t('rel.upd.failed', said);
                    break;
                case 'rollback_failed':
                    cls = 'alert-danger'; icon = 'fa-circle-xmark'; text = t('rel.upd.rollbackFailed', said);
                    command = 'daemoxcp-web-update rollback --full ' + (last.work || '');
                    break;
                case 'interrupted':
                    // Interrupted while the panel downloaded the release (the panel restarted meanwhile): nothing changed.
                    if (last.step === 'download') { text = t('rel.upd.interruptedDownload', said); detail = false; break; }
                    cls = 'alert-danger'; icon = 'fa-circle-xmark'; text = t('rel.upd.interrupted', said);
                    command = 'daemoxcp-web-update status';
                    break;
                default: return null;
            }
            const box = relEl('div', 'alert ' + cls + ' mb-2');
            const p = relEl('p', 'mb-1');
            p.append(relIcon(icon), text);
            box.append(p);
            if (last.state === 'done' && last.work) box.append(relEl('p', 'small mb-1', t('rel.upd.keptForBack', said)));
            if (command) box.append(relCommand(command));
            if (detail && last.message) {
                box.append(relEl('p', 'small mb-1 mt-2', t('rel.upd.detail')));
                box.append(relCommand(last.message));
            }
            return box;
        }

        // The steps, the ones done, the one in progress and the ones to do, each said in words too (r9).
        function relProgress(last) {
            const box = document.getElementById('relUpdate');
            const step = relStep(last.step);
            if (!box || relShownStep === step + '|' + (last.version || '')) return;
            relShownStep = step + '|' + (last.version || '');
            box.replaceChildren();
            const wrap = relEl('div', 'border rounded p-3');
            wrap.append(relEl('p', 'fw-semibold mb-2', t('rel.upd.running', { version: last.version || '?', from: last.from || '?' })));
            const at = REL_STEPS.indexOf(step);
            const list = relEl('ol', 'list-unstyled mb-0');
            const steps = step === 'rollback' ? REL_STEPS.concat(['rollback']) : REL_STEPS;
            steps.forEach((s, i) => {
                const now = s === step, done = at >= 0 ? i < at : s !== 'rollback' && step === 'rollback';
                const li = relEl('li', 'mb-1' + (now ? ' fw-semibold' : done ? '' : ' text-muted'));
                li.append(relIcon(now ? 'fa-spinner fa-spin' : done ? 'fa-check text-success' : 'fa-circle fa-2xs'), relStepText(s),
                    relEl('span', 'visually-hidden', ' (' + (now ? t('rel.upd.stepNow') : done ? t('rel.upd.stepDone') : t('rel.upd.stepNext')) + ')'));
                list.append(li);
            });
            wrap.append(list);
            box.append(wrap);
        }

        function relUpdateNote(text, cls) {
            const box = document.getElementById('relUpdate');
            if (!box) return;
            relShownStep = '';
            box.replaceChildren(relEl('p', 'mb-0 ' + (cls || 'text-muted'), text));
        }

        // The update's part of the card: how the last one ended, then the button, or why it is not there.
        function relUpdateRender(release, u) {
            const box = document.getElementById('relUpdate');
            if (!box || !u || u.success === false) return;
            if (u.running && u.last) { relProgress(u.last); relPoll(); return; }
            relShownStep = '';
            box.replaceChildren();
            const last = u.last ? relLastOutcome(u.last) : null;
            if (last) box.append(last);
            if (!release || !release.newest) return;
            if (u.canInstall) {
                const button = relEl('button', 'btn btn-primary', '');
                button.type = 'button';
                button.id = 'relInstallButton';
                button.setAttribute('aria-describedby', 'relInstallWhat');
                button.append(relIcon('fa-download'), t('rel.upd.install', { version: release.newest.version }));
                button.addEventListener('click', () => relInstall(release.newest.version, release.current));
                const what = relEl('p', 'small text-muted mt-2 mb-0', t('rel.upd.what'));
                what.id = 'relInstallWhat';
                box.append(button, what);
            } else if (u.notNow && u.notNow !== 'nothing_newer') {
                box.append(relEl('p', 'small text-muted mb-0', relNotNow(u.notNow, u.notNowDetail)));
            }
        }

        // The answers of "Check now" and of the daily switch carry no update: asked apart.
        async function relUpdateRefresh(release) {
            let u;
            try { u = await sysApi('panel_update_status'); } catch (e) { return; }
            relUpdateRender(release, u);
        }

        async function relInstall(version, current) {
            if (!await panelConfirm(t('rel.upd.confirm', { version: version }))) return;
            const button = document.getElementById('relInstallButton');
            if (button) button.disabled = true;
            let r;
            try { r = await sysApi('panel_update_start', { release: version, confirm: 'INSTALL' }); } catch (e) { r = { success: false, error: e.message }; }
            if (!r || !r.success) {
                const why = relNotNow(r && r.error, r && r.detail);
                if (!button || !button.isConnected) { relUpdateNote(why, 'text-danger'); return; }
                // The button stays, the reason under it: "a job is running, the update can start when it has finished"
                // must leave something to press then. Until 19/12/2026 the reason took the button's place, and only a
                // reload of the page brought it back.
                button.disabled = false;
                let note = document.getElementById('relInstallRefused');
                if (!note) {
                    note = relEl('p', 'text-danger mt-2 mb-0');
                    note.id = 'relInstallRefused';
                    note.setAttribute('role', 'alert');
                    button.after(note);
                }
                note.replaceChildren(relIcon('fa-circle-exclamation'), why);
                return;
            }
            relProgress({ step: 'download', version: version, from: current });
            relPoll();
        }

        // While it runs the panel restarts and this session ends with it: the 401 is this page's to tell (panel.js
        // would otherwise go to the sign-in page at once, without saying the panel is back).
        function relPoll() {
            window.panelUpdatePending = true;
            if (!relPollTimer) relPollTimer = panelRepeat(relPollOnce, 3000);
        }

        function relPollStop() {
            if (relPollTimer) clearInterval(relPollTimer);
            relPollTimer = null;
            window.panelUpdatePending = false;
        }

        // Straight with fetch, not sysApi: a panel that is down, and one that is back without this session, are told
        // apart from the answer itself. The token in the X-CSRF-Token header, as every request of the panel's. One
        // request at a time: a slow answer is not asked again over itself.
        async function relPollOnce() {
            if (relPollBusy) return;
            relPollBusy = true;
            try {
                let res;
                try {
                    res = await fetch('/system_api', {
                        method: 'POST',
                        signal: AbortSignal.timeout(20000), // the panel stops while it answers: no answer ever comes on that connection
                        headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': panelToken() },
                        body: JSON.stringify({ action: 'panel_update_status' })
                    });
                } catch (e) {
                    relUpdateNote(t('rel.upd.restarting'));
                    return;
                }
                if (res.status === 401 || res.status === 403) {
                    relPollStop();
                    // The page stays as it is until the administrator signs in again: the other requests of this page,
                    // refused too now, must not take it to the sign-in page before the note below is read.
                    window.panelUpdatePending = true;
                    relShownStep = '';
                    const box = document.getElementById('relUpdate');
                    const a = relEl('a', 'btn btn-primary btn-sm ms-2', t('rel.upd.signInButton'));
                    // The sign-in page brings back here afterwards, to the update's outcome (sign-in.js, "then").
                    a.href = '/index?then=updates';
                    const p = relEl('p', 'mb-0', t('rel.upd.signIn'));
                    p.append(a);
                    box.replaceChildren(p);
                    return;
                }
                const u = res.ok ? await res.json().catch(() => null) : null;
                if (!u || !u.success) { relUpdateNote(t('rel.upd.restarting')); return; }
                if (u.running && u.last) { relProgress(u.last); return; }
                relPollStop();
                relLoad();
            } finally {
                relPollBusy = false;
            }
        }

        // ---------- The PHP versions' jails (PHP-JAILS.md stage 6) ----------

        // One row of the jails' table: its FreeBSD next to the server's, its packages, its way back, its update.
        function jailUpdRow(v, s) {
            const name = '<strong>PHP ' + escHtml(v) + '</strong>';
            if (!s.success) return '<tr><td>' + name + '</td><td colspan="4"><span class="text-danger">' + escHtml(s.error || t('common.errorShort')) + '</span></td></tr>';
            if (!s.running) return '<tr><td>' + name + '</td><td colspan="4"><span class="badge bg-warning text-dark">' + escHtml(t('jailUpd.notRunning')) + '</span></td></tr>';
            // What was not read is said, never drawn as "as the server", "up to date", "nothing vulnerable" or "none yet".
            const notRead = function (key) { return '<span class="badge bg-warning text-dark">' + escHtml(t(key)) + '</span>'; };
            const fb = typeof s.freebsd !== 'string' ? notRead('jailUpd.freebsdNotRead') : '<code>' + escHtml(s.freebsd) + '</code> ' + (s.newerRelease
                ? '<span class="badge bg-warning text-dark">' + escHtml(t('jailUpd.newerRelease', { host: s.hostFreebsd })) + '</span>'
                : s.behind ? '<span class="badge bg-warning text-dark">' + escHtml(t('jailUpd.behind', { host: s.hostFreebsd })) + '</span>'
                : '<span class="badge bg-success">' + escHtml(t('jailUpd.asServer')) + '</span>');
            const pkRead = Array.isArray(s.packages);
            const pk = sysCatalogNote(s.catalog) + (!pkRead ? notRead('jailUpd.packagesNotRead') : s.packages.length
                ? '<span class="badge bg-info text-dark"><i class="fas fa-download me-1" aria-hidden="true"></i>' + escHtml(t('jailUpd.toUpgrade', { n: s.packages.length })) + '</span><div class="small text-muted">' + escHtml(s.packages.join('; ')) + '</div>'
                : '<span class="badge bg-success">' + escHtml(t('jailUpd.upToDate')) + '</span>');
            const vul = (!Array.isArray(s.vulnerable) ? ' ' + notRead('jailUpd.vulnerableNotRead')
                : s.vulnerable.length ? ' <span class="badge bg-danger">' + escHtml(t('jailUpd.vulnerable', { n: s.vulnerable.length })) + '</span>' : '')
                + (s.vulnerableListWhy && Array.isArray(s.vulnerable) ? '<div class="small text-muted">' + escHtml(t('jailUpd.vulnerableOldList', { why: s.vulnerableListWhy })) + '</div>' : '');
            const snaps = !Array.isArray(s.snapshots) ? notRead('jailUpd.snapshotsNotRead') : s.snapshots.slice().reverse().map(function (x) {
                const when = panelDateTime(new Date(x.created * 1000));
                return '<div class="small">' + escHtml(when) + ' <button type="button" class="btn btn-sm btn-outline-secondary py-0" data-action="jailUpdRollback" data-version="' + escHtml(v)
                    + '" data-snapshot="' + escHtml(x.name) + '" data-when="' + escHtml(when) + '"' + (x.sitesSame ? '' : ' disabled title="' + escHtml(t('jailUpd.sitesChanged')) + '"') + '>'
                    + '<i class="fas fa-undo me-1" aria-hidden="true"></i>' + escHtml(t('jailUpd.goBack')) + '</button>' + (x.sitesSame ? '' : ' <span class="text-muted">' + escHtml(t('jailUpd.sitesChanged')) + '</span>') + '</div>';
            }).join('') || '<span class="text-muted small">' + escHtml(t('jailUpd.noSnapshots')) + '</span>';
            const can = s.sameRelease && (s.behind || (pkRead && s.packages.length));
            // The server on a newer release: the jail's release upgrade (stage 6b) before any other update. Its update
            // in its release is a step of "Update everything" (update-center.js), not a button of its own.
            const act = s.newerRelease ? '<button type="button" class="btn btn-sm btn-warning" data-action="jailUpdRelease" data-version="' + escHtml(v) + '" data-from="' + escHtml(s.freebsd)
                    + '" data-to="' + escHtml(s.hostFreebsd) + '"><i class="fas fa-forward me-1" aria-hidden="true"></i>' + escHtml(t('jailUpd.releaseUpgrade')) + '</button>'
                : can ? '<span class="small">' + escHtml(t('uc.jailInAll')) + '</span>'
                : pkRead && typeof s.freebsd === 'string' ? '<span class="text-muted small">' + escHtml(t('jailUpd.nothing')) + '</span>' : '';
            return '<tr><td>' + name + '</td><td>' + fb + '</td><td>' + pk + vul + '</td><td>' + snaps + '</td><td class="text-end">' + act + '</td></tr>';
        }

        async function jailUpdLoad() {
            const box = document.getElementById('jailUpdList');
            box.innerHTML = '<span class="text-muted"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('jailUpd.reading')) + '</span>';
            const list = await sysApi('jails_updates_status');
            // The "Update the server" card reads the same (update-center.js): each jail with its state, [] when none.
            const told = [];
            const tell = () => document.dispatchEvent(new CustomEvent('upd:jails', { detail: told }));
            if (panelRefused(list, box)) { told.push({ v: '', s: list }); tell(); return; }
            if (!(list.jails || []).length) { box.innerHTML = '<span class="text-muted">' + escHtml(t('jailUpd.none')) + '</span>'; tell(); return; }
            const rows = [];
            // One jail at a time: each asks its catalogue, well within the proxy's wait.
            for (const v of list.jails) {
                const s = await sysApi('jails_updates_status', { phpVersion: v });
                told.push({ v: v, s: s });
                rows.push(jailUpdRow(v, s));
            }
            tell();
            box.innerHTML = '<div class="table-responsive"><table class="table table-cards table-sm align-middle mb-0"><caption class="visually-hidden">' + escHtml(t('jailUpd.title')) + '</caption>'
                + '<thead class="table-light"><tr><th scope="col">PHP</th><th scope="col">FreeBSD</th><th scope="col">' + escHtml(t('jailUpd.col.packages')) + '</th><th scope="col">' + escHtml(t('jailUpd.col.wayBack'))
                + '</th><th scope="col"><span class="visually-hidden">' + escHtml(t('jailUpd.col.actions')) + '</span></th></tr></thead><tbody>' + rows.join('') + '</tbody></table></div>';
        }

        // A job of this card followed in its log, then its outcome, and the table read again.
        async function jailUpdFollow(start, label) {
            const res = document.getElementById('jailUpdResult'), pre = document.getElementById('jailUpdLog');
            if (!start.success || !start.jobId) { res.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(start.error || t('common.errorShort')) + '</div>'; return; }
            pre.classList.remove('start-hidden');
            const t0 = Date.now();
            let j = null, s = null;
            for (let i = 0; i < 2400; i++) {
                await new Promise(function (r) { setTimeout(r, 1500); });
                // The following of a job is the page's, not the administrator's (panelQuietly, panel.js).
                s = await panelQuietly(() => sysApi('update_job_status', { jobId: start.jobId }));
                if (panelNoAnswer(s)) continue;   // nothing answered: asked again, the job goes on
                j = s.job;
                if (!j) break;
                pre.textContent = j.consoleLog || '';
                pre.scrollTop = pre.scrollHeight;
                res.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(label(Math.round((Date.now() - t0) / 1000)));
                if (j.status === 'completed' || j.status === 'error') break;
            }
            const ok = j && j.status === 'completed';
            if (!j) {
                // Refused (the job not known, the session gone): the server's words, then what to do.
                res.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">'
                    + escHtml(t('common.error', { message: panelError(s || {}, t('common.unknown')) }) + ' ' + t('sysPage.lostJob')) + '</div>';
            } else if (!ok && j.status !== 'error') {
                // An hour of following, the job still running: it goes on on the server, never said as failed.
                res.innerHTML = '<div class="alert alert-warning py-2 mb-0" role="alert">' + escHtml(t('sysPage.anHourPassed')) + '</div>';
            } else {
                res.innerHTML = '<div class="alert alert-' + (ok ? 'success' : 'danger') + ' py-2 mb-0" role="' + (ok ? 'status' : 'alert') + '">'
                    + escHtml((j.result && j.result.message) || j.errorMessage || (ok ? '' : t('common.errorShort'))) + '</div>';
            }
            jailUpdLoad();
        }

        async function jailUpdRelease(v, from, to) {
            if (!await panelConfirm(t('jailUpd.releaseConfirm', { v: v, from: from, to: to }))) return;
            jailUpdFollow(await sysApi('jail_release_upgrade', { phpVersion: v, confirm: 'RELEASE' }), function (s) { return t('jailUpd.releaseUpgrading', { v: v, to: to, s: s }); });
        }

        async function jailUpdRollback(v, snapshot, when) {
            if (!await panelConfirmDanger(t('jailUpd.rollbackConfirm', { v: v, when: when }))) return;
            jailUpdFollow(await sysApi('jail_rollback', { phpVersion: v, snapshot: snapshot, confirm: 'ROLLBACK' }), function (s) { return t('jailUpd.rollingBack', { v: v, s: s }); });
        }

        document.addEventListener('DOMContentLoaded', () => {
            if (document.getElementById('jailUpdList')) jailUpdLoad();
        });

        document.addEventListener('DOMContentLoaded', () => {
            if (!document.getElementById('panelRelease')) return;
            document.getElementById('relCheckButton').addEventListener('click', relCheckNow);
            document.getElementById('relAuto').addEventListener('change', e => relSetAuto(e.target));
            relLoad();
        });

// The buttons (data-action, panel.js): the functions they call, with what their data- attributes carry.
panelActions({
    branchStatus: function () { branchStatus(); },
    jailUpdLoad: function () { jailUpdLoad(); },
    jailUpdRelease: function (event, el) { jailUpdRelease(el.dataset.version, el.dataset.from, el.dataset.to); },
    jailUpdRollback: function (event, el) { jailUpdRollback(el.dataset.version, el.dataset.snapshot, el.dataset.when); },
    my84Backups: function () { my84Backups(); },
    my84Delete: function (event, el) { my84Delete(el.dataset.id); },
    my84Preflight: function () { my84Preflight(); },
    my84Rollback: function (event, el) { my84Rollback(el.dataset.id); },
    my84Run: function () { my84Run(); }
});
