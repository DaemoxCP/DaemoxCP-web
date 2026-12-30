panelActions({
    checkVhosts: function () { checkVhosts(); },
    runSSLDiagnostics: function () { runSSLDiagnostics(); },
    fixAllSSLPermissions: function () { fixAllSSLPermissions(); },
    checkNginxHealth: function () { checkNginxHealth(); },
    runNginxAutofix: function () { runNginxAutofix(); }
});



    // The list's one row: "no sites" in grey; a refusal or no answer red, as an alert (r9), never mistaken for "none".
    function vhMessageRow(textValue, refused) {
        const tb = document.getElementById('vhostsTableBody');
        const row = document.createElement('tr');
        const td = document.createElement('td');
        td.colSpan = 7;
        td.className = 'text-muted text-center';
        if (refused) {
            const a = document.createElement('div');
            a.className = 'alert alert-danger mb-0';
            a.setAttribute('role', 'alert');
            a.textContent = textValue;
            td.appendChild(a);
        } else td.textContent = textValue;
        row.appendChild(td);
        tb.replaceChildren(row);
    }
    function vhButton(cssClasses, titleText, iconName, handler) {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = cssClasses;
        b.title = titleText;
        b.setAttribute('aria-label', titleText);
        b.innerHTML = '<i class="fas ' + iconName + '" aria-hidden="true"></i>';
        b.addEventListener('click', handler);
        return b;
    }
    // Rows built with the DOM: the site name ends up in textContent and in the handlers,
    // never inside an HTML string.
    // The "sync the deletion with Cloudflare" switch of a site. If the server does not
    // save, it goes back to how it was: a switch that shows a state other than the real one is
    // worse than no switch at all.
    async function vhSaveSync(vhost, enabledNow, input) {
        input.disabled = true;
        const data = await panelAnswer(panelPost('/vhost_cf_sync', { vhost: vhost, enabled: enabledNow }));
        input.disabled = false;
        if (!data.success) {
            input.checked = !enabledNow;
            panelSay('danger', t('vhosts.syncNotSaved', { message: panelError(data, t('common.unknownError')) }));
            return false;
        }
        const caption = document.querySelector('label[for="' + input.id + '"]');
        if (caption && caption.dataset.short) caption.textContent = enabledNow ? t('common.yes') : t('common.no');
        return true;
    }
    // A site's switch for the sync with Cloudflare; unknown (its reading refused): off limits, said "-", never "Yes".
    function vhSwitch(vhost, rowIndex, isOn, unknown) {
        const box = document.createElement('div');
        box.className = 'form-check form-switch mb-0';
        const input = document.createElement('input');
        input.type = 'checkbox';
        input.className = 'form-check-input';
        input.setAttribute('role', 'switch');
        input.id = 'vhSync' + rowIndex;
        input.dataset.vhost = vhost;
        input.checked = isOn && !unknown;
        input.disabled = !!unknown;
        input.setAttribute('aria-label', t('vhosts.syncAria', { name: vhost }));
        input.addEventListener('change', () => vhSaveSync(vhost, input.checked, input));
        const caption = document.createElement('label');
        caption.className = 'form-check-label small';
        caption.htmlFor = input.id;
        caption.dataset.short = '1';
        caption.textContent = unknown ? '-' : isOn ? t('common.yes') : t('common.no');
        box.append(input, caption);
        return box;
    }
    // Which user the site's PHP runs as: its own (isolated) or www, shared with everyone.
    function vhUserCell(v, u) {
        const cellEl = document.createElement('td');
        cellEl.className = 'vh-nowrap';
        cellEl.dataset.label = t('vhosts.col.runsAs');
        if (!u) { cellEl.textContent = '-'; return cellEl; }
        const badge = document.createElement('span');
        if (u.isolated) {
            badge.className = 'badge bg-success';
            badge.innerHTML = '<i class="fas fa-user-shield me-1" aria-hidden="true"></i>';
            badge.append(u.user);
            cellEl.appendChild(badge);
            return cellEl;
        }
        if (u.noPhp) { badge.className = 'badge bg-secondary'; panelIconText(badge, 'fa-ban', t('vhosts.users.noPhp')); cellEl.appendChild(badge); }
        else { badge.className = 'badge bg-warning text-dark'; badge.textContent = t('vhosts.users.shared'); cellEl.appendChild(badge); }
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'btn btn-sm btn-outline-success ms-1';
        panelIconText(b, 'fa-user-lock', t('vhosts.users.isolate'));
        b.setAttribute('aria-label', t('vhosts.users.isolateOf', { name: v }));
        b.addEventListener('click', () => vhIsolate(v, b));
        cellEl.appendChild(b);
        return cellEl;
    }
    // Where the site's PHP runs: the server's, or a version's jail (VHOST-OVERHAUL.md stage 5).
    function vhPhpCell(u) {
        const cellEl = document.createElement('td');
        cellEl.dataset.label = t('vhosts.col.php');
        cellEl.textContent = !u || u.noPhp ? '-' : u.php === 'host' ? t('vhosts.php.host') : 'PHP ' + u.php;
        if (u && !u.noPhp && u.php !== 'host') cellEl.className = 'vh-nowrap';   // "PHP 8.4" whole; the server's PHP may wrap
        return cellEl;
    }
    // HSTS, on every site (two years, with the subdomains), and whether the site asked to be preloaded.
    function vhHttpsCell(h) {
        const cellEl = document.createElement('td');
        cellEl.className = 'vh-nowrap';
        cellEl.dataset.label = t('vhosts.col.https');
        if (!h) { cellEl.textContent = '-'; return cellEl; }
        cellEl.textContent = t('vhosts.https.hsts');
        if (h.hstsPreload) {
            const badge = document.createElement('span');
            badge.className = 'badge bg-info text-dark ms-1';
            panelIconText(badge, 'fa-list-check', t('vhosts.https.preload'));
            cellEl.appendChild(badge);
        }
        return cellEl;
    }
    function vhUsersNotice(st) {
        const box = document.getElementById('vhUsers');
        if (!st || !st.success) { box.classList.add('d-none'); return; }
        const da = (st.sites || []).filter(x => !x.isolated && !x.noPhp).length;
        box.classList.toggle('d-none', da === 0);
        if (!da) return;
        box.replaceChildren();
        const textValue = document.createElement('span');
        textValue.textContent = tn('vhosts.users.notIsolated', da) + ' ';
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'btn btn-sm btn-success ms-1';
        panelIconText(b, 'fa-user-lock', t('vhosts.users.isolateAll'));
        b.addEventListener('click', () => vhIsolate('', b));
        box.append(textValue, b);
    }
    /* Isolates a site (or, with an empty vhost, all the non-isolated ones) and shows the steps. */
    async function vhIsolate(vhost, btn) {
        if (!await panelConfirm(vhost ? t('vhosts.users.confirm', { name: vhost }) : t('vhosts.users.confirmAll'))) return;
        btn.disabled = true;
        const outcome = document.getElementById('vhUsersResult');
        outcome.replaceChildren();
        const waitBox = document.createElement('div');
        waitBox.className = 'small text-muted';
        waitBox.textContent = t('vhosts.users.working');
        outcome.appendChild(waitBox);
        // A site that did not finish is a refusal carrying its steps (500), every site's the same with each one's.
        const data = await panelAnswer(panelPost('/api/vhost_users', vhost ? { action: 'isolate', vhost: vhost } : { action: 'isolate_all' }));
        btn.disabled = false;
        outcome.replaceChildren();
        const results = vhost ? [data] : (data.results || []);
        if (!vhost && !results.length && data.success) {
            const p = document.createElement('div'); p.className = 'alert alert-success py-2 small'; p.textContent = t('vhosts.users.nothing'); outcome.appendChild(p);
        }
        if (!vhost && results.length && !data.success) {
            const p = document.createElement('div'); p.className = 'alert alert-warning py-2 small'; p.setAttribute('role', 'alert');
            p.textContent = panelError(data, t('common.unknownError')); outcome.appendChild(p);
        }
        if (!results.length && !data.success) results.push(data);
        results.forEach(x => {
            const box = document.createElement('div');
            box.className = 'alert py-2 small ' + (x.success ? 'alert-success' : 'alert-danger');
            const titleText = document.createElement('div');
            titleText.className = 'fw-bold';
            titleText.textContent = x.success ? t('vhosts.users.done', { name: x.site || vhost, user: x.user || '' })
                                           : t('vhosts.users.failed', { name: x.site || vhost, error: panelError(x, t('common.unknownError')) });
            box.appendChild(titleText);
            const ul = document.createElement('ul');
            ul.className = 'mb-0';
            (x.steps || []).forEach(p => {
                const li = document.createElement('li');
                li.textContent = (p.ok ? '✓ ' : '✗ ') + p.text;
                ul.appendChild(li);
            });
            if (ul.children.length) box.appendChild(ul);
            outcome.appendChild(box);
        });
        fetchVhosts();
    }
    // The certificate's end and whether Let's Encrypt renews it (VHOST-OVERHAUL.md stage 4): said in words, the icon
    // only beside them.
    // A site's certificate; unknown (the reading refused): "-", never "no certificate".
    function vhCertCell(c, unknown) {
        const cellEl = document.createElement('td');
        if (unknown) { cellEl.textContent = '-'; return cellEl; }
        if (!c) { cellEl.textContent = t('vhosts.cert.none'); return cellEl; }
        const days = c.daysLeft;
        if (days < 14) {
            const i = document.createElement('i');
            i.className = 'fas fa-exclamation-triangle ' + (days < 0 ? 'text-danger' : 'text-warning') + ' me-1';
            i.setAttribute('aria-hidden', 'true');
            cellEl.appendChild(i);
        }
        const d = new Date(c.notAfter);
        cellEl.appendChild(document.createTextNode((c.letsEncrypt ? t('vhosts.cert.le') : t('vhosts.cert.notRenewed')) + ' · '
            + (days < 0 ? t('vhosts.cert.expired') : t('vhosts.cert.until', { date: panelDate(isNaN(d) ? c.notAfter : d), n: days }))));
        return cellEl;
    }
    function fetchVhosts() {
        Promise.all([
            panelAnswer(fetch('/get_vhosts')),
            panelAnswer(fetch('/vhost_cf_sync')),
            panelAnswer(fetch('/api/vhost_users')),
            panelAnswer(fetch('/api/vhost_certificate?all=1')),
            panelAnswer(fetch('/api/vhost_https?all=1'))
        ]).then(([data, sync, users, certs, https]) => {
            const certOf = (certs && certs.success && certs.sites) || {};
            const httpsOf = (https && https.success && https.sites) || {};
            vhUsersNotice(users);
            const bySite = {};
            ((users && users.sites) || []).forEach(x => { bySite[x.site] = x; });
            // {success: true, sites: [names]}; a refusal said with its own words, no answer at all as the network's.
            if (!data.success || !Array.isArray(data.sites)) {
                vhMessageRow(data.status === 0 ? t('vhosts.listNetworkError') : panelError(data, t('vhosts.listUnavailable')), true);
                return;
            }
            const nameList = data.sites.filter(v => typeof v === 'string');
            if (!nameList.length) { vhMessageRow(t('vhosts.none')); return; }
            // A side reading refused leaves its column unknown, and the first refusal is said with the server's words.
            const syncUnknown = !(sync && sync.success), certsUnknown = !(certs && certs.success);
            const refused = [sync, users, certs, https].find(r => !r || r.success === false);
            if (refused) panelRefused(refused);
            const states = (sync && sync.success && sync.cloudflareSync) || {};
            const tb = document.getElementById('vhostsTableBody');
            tb.replaceChildren();
            nameList.forEach((v, rowIndex) => {
                const row = document.createElement('tr');
                const itemName = document.createElement('td');
                itemName.className = 'text-long';
                itemName.textContent = v;
                const userCell = vhUserCell(v, bySite[v]);
                const cellEl = document.createElement('td');
                cellEl.appendChild(vhSwitch(v, rowIndex, states[v] !== false, syncUnknown));
                const actionsBox = document.createElement('td');
                actionsBox.className = 'vh-nowrap';
                const mod = document.createElement('a');
                mod.href = '/mod_vhost?vhostname=' + encodeURIComponent(v);
                mod.className = 'btn btn-sm btn-primary me-1';
                mod.title = t('common.edit');
                mod.setAttribute('aria-label', t('vhosts.editOf', { name: v }));
                mod.innerHTML = '<i class="fas fa-edit" aria-hidden="true"></i>';
                actionsBox.append(mod,
                    vhButton('btn btn-sm btn-warning me-1', t('vhosts.fixPermsOf', { name: v }), 'fa-shield-alt', () => openFixPermissionsModal(v)),
                    vhButton('btn btn-sm btn-danger', t('vhosts.deleteOf', { name: v }), 'fa-trash', () => openDeleteModal(v)));
                row.append(itemName, userCell, vhPhpCell(bySite[v]), vhCertCell(certOf[v], certsUnknown), vhHttpsCell(httpsOf[v]), cellEl, actionsBox);
                tb.appendChild(row);
            });
        }).catch(() => vhMessageRow(t('vhosts.listNetworkError'), true));
    }

    // ---- Deletion: preview, sync with Cloudflare, outcome ----
    let delVhost = '';
    let delRequest = 0;
    function delEl(tag, cssClasses, textValue) {
        const e = document.createElement(tag);
        if (cssClasses) e.className = cssClasses;
        if (textValue !== undefined) e.textContent = textValue;
        return e;
    }
    function delList(cssClasses, entries) {
        const ul = delEl('ul', cssClasses);
        entries.forEach(v => ul.appendChild(delEl('li', '', v)));
        return ul;
    }
    function openDeleteModal(domain) {
        delVhost = domain;
        const myRequest = ++delRequest;
        document.getElementById('domainToDelete').textContent = domain;
        document.getElementById('delLoading').classList.remove('d-none');
        document.getElementById('delPreview').classList.add('d-none');
        const outcome = document.getElementById('delResult');
        outcome.classList.add('d-none');
        outcome.replaceChildren();
        document.getElementById('delDns').replaceChildren();
        const branchConfirm = document.getElementById('confirmDelete');
        branchConfirm.classList.remove('d-none');
        branchConfirm.disabled = true;
        branchConfirm.innerHTML = '<i class="fas fa-trash me-1" aria-hidden="true"></i>' + t('vhosts.del.confirm');
        panelIconText(document.getElementById('delClose'), 'fa-xmark', t('common.cancel'));
        bootstrap.Modal.getOrCreateInstance(document.getElementById('deleteModal')).show();

        panelAnswer(fetch('/delete_vhost?vhostname=' + encodeURIComponent(domain)))
            .then(data => {
                if (myRequest !== delRequest) return;   // in the meantime another site was opened
                document.getElementById('delLoading').classList.add('d-none');
                if (!data.success) { delShowResult(data); return; }
                document.getElementById('delConf').textContent = data.conf;
                document.getElementById('delArchive').textContent = data.archive + '/';
                document.getElementById('delFolder').textContent = data.folder;
                document.getElementById('delFolderNo').classList.toggle('d-none', !!data.folderExists);
                const userName = document.getElementById('delUser');
                userName.textContent = data.siteUser ? t('vhosts.del.userRemoved', { user: data.siteUser }) : '';
                userName.classList.toggle('d-none', !data.siteUser);
                const ftpUsers = document.getElementById('delFtp'), ftpNames = data.ftpUsers || [];
                ftpUsers.textContent = ftpNames.length ? t('vhosts.del.ftpUsers', { names: ftpNames.join(', ') }) : '';
                ftpUsers.classList.toggle('d-none', !ftpNames.length);
                document.getElementById('delSync').checked = !!data.cloudflareSync;
                document.getElementById('delDnsItem').textContent = data.cloudflareSync
                    ? t('vhosts.del.dnsItem')
                    : t('vhosts.del.dnsOff');
                delShowDns(data.dns, !!data.cloudflareSync);
                document.getElementById('delPreview').classList.remove('d-none');
                branchConfirm.disabled = false;
            });
    }
    function delRecordItem(r, reason) {
        const entry = delEl('li', 'list-group-item text-long');
        entry.appendChild(delEl('strong', '', r.type + ' ' + r.name));
        entry.appendChild(document.createTextNode(' → ' + r.content));
        entry.appendChild(delEl('div', 'small text-muted',
            t(r.proxied ? 'vhosts.del.recordProxied' : 'vhosts.del.recordDnsOnly', { zone: r.zone, account: r.account })));
        entry.appendChild(delEl('div', 'small ' + (reason ? 'text-caution' : (r.pointsHere === true ? 'text-ok' : 'text-muted')),
            reason ? t('vhosts.del.stays', { reason: reason }) : r.note));
        return entry;
    }
    function delShowDns(dns, withSync) {
        const box = document.getElementById('delDns');
        box.replaceChildren();
        if (!withSync) {
            box.appendChild(delEl('p', 'text-muted mb-0', t('vhosts.del.syncOff')));
            return;
        }
        if (!dns || !dns.account) {
            box.appendChild(delEl('p', 'text-muted mb-0', t('vhosts.del.noAccount')));
            return;
        }
        if (dns.errors.length) {
            const a = delEl('div', 'alert alert-warning py-2');
            a.appendChild(delEl('div', 'fw-semibold', t('vhosts.del.cfPartial')));
            a.appendChild(delList('mb-0 small', dns.errors));
            a.appendChild(delEl('div', 'small mt-1', t('vhosts.del.cfRetry')));
            box.appendChild(a);
        }
        const removedRecords = dns.record.filter(r => r.remove), kept = dns.record.filter(r => !r.remove);
        if (removedRecords.length) {
            box.appendChild(delEl('div', 'small fw-semibold text-risk', t('vhosts.del.cfRemoved')));
            const listEl = delEl('ul', 'list-group mb-2');
            removedRecords.forEach(r => listEl.appendChild(delRecordItem(r, '')));
            box.appendChild(listEl);
        } else if (!dns.errors.length) {
            box.appendChild(delEl('p', 'text-muted mb-2', t('vhosts.del.cfNothing')));
        }
        if (kept.length) {
            box.appendChild(delEl('div', 'small fw-semibold', t('vhosts.del.cfKept')));
            const listEl = delEl('ul', 'list-group mb-2');
            kept.forEach(r => listEl.appendChild(delRecordItem(r, r.reason)));
            box.appendChild(listEl);
        }
        if (dns.skipped.length) {
            box.appendChild(delEl('div', 'small fw-semibold mt-2', t('vhosts.del.cfSkipped')));
            box.appendChild(delList('small mb-2', dns.skipped.map(s => s.name + ': ' + s.reason)));
        }
        if (dns.others.length) {
            box.appendChild(delList('small text-muted mb-2', dns.others.map(a =>
                t('vhosts.del.otherRecords', { name: a.name, types: a.types.join(', ') }))));
        }
        if (dns.unmanaged.length) {
            box.appendChild(delEl('p', 'small text-muted mb-2', t('vhosts.del.notOnCf', { names: dns.unmanaged.join(', ') })));
        }
        if (dns.addresses.length) {
            box.appendChild(delEl('p', 'small text-muted mb-0', t('vhosts.del.serverAddresses', { addresses: dns.addresses.join(', ') })));
        }
    }
    document.getElementById('delSync').addEventListener('change', async function() {
        const input = this;
        if (await vhSaveSync(delVhost, input.checked, input)) {
            // The switch in the table follows, and the preview is redone with the new state.
            const rowEl = [...document.querySelectorAll('#vhostsTableBody input[role="switch"]')]
                .find(x => x.dataset.vhost === delVhost);
            if (rowEl) { rowEl.checked = input.checked; const e = document.querySelector('label[for="' + rowEl.id + '"]'); if (e) e.textContent = input.checked ? t('common.yes') : t('common.no'); }
            openDeleteModal(delVhost);
        }
    });
    // If the outcome arrives while the dialog is still opening, Bootstrap at the end of the animation
    // moves the focus to the dialog: it is put back on Close.
    document.getElementById('deleteModal').addEventListener('shown.bs.modal', () => {
        if (!document.getElementById('delResult').classList.contains('d-none')) document.getElementById('delClose').focus();
    });
    function delShowResult(data) {
        document.getElementById('delPreview').classList.add('d-none');
        document.getElementById('confirmDelete').classList.add('d-none');
        panelIconText(document.getElementById('delClose'), 'fa-xmark', t('common.close'));
        const outcome = document.getElementById('delResult');
        outcome.replaceChildren();
        if (!data.success) {
            const a = delEl('div', 'alert alert-danger mb-0');
            a.appendChild(delEl('div', '', panelError(data, t('common.unknownErrorDot'))));
            if (data.output) a.appendChild(delEl('pre', 'small mt-2 mb-0', data.output));
            outcome.appendChild(a);
        } else {
            const a = delEl('div', 'alert alert-success');
            a.appendChild(delEl('div', 'fw-semibold', t('vhosts.del.done', { name: data.vhost })));
            const entries = [t('vhosts.del.archived', { path: data.archive })];
            if (data.reload.ok) entries.push(t('vhosts.del.nginxReloaded'));
            if (data.userRemoved) entries.push(t('vhosts.del.userGone', { user: data.userRemoved }));
            entries.push(t('vhosts.del.folderStays', { path: data.folder }));
            a.appendChild(delList('mb-0 small text-long', entries));
            outcome.appendChild(a);
            if (!data.reload.ok) {
                const w = delEl('div', 'alert alert-warning');
                w.appendChild(delEl('div', '', t('vhosts.del.nginxNotReloaded')));
                if (data.reload.output) w.appendChild(delEl('pre', 'small mt-2 mb-0', data.reload.output));
                outcome.appendChild(w);
            }
            if (data.dns.length) {
                const ok = data.dns.filter(r => r.ok);
                const d = delEl('div', 'alert ' + (ok.length === data.dns.length ? 'alert-success' : 'alert-warning'));
                d.appendChild(delEl('div', 'fw-semibold', t('vhosts.del.dnsTitle')));
                d.appendChild(delList('mb-0 small text-long', data.dns.map(r =>
                    t(r.ok ? 'vhosts.del.recordDeleted' : 'vhosts.del.recordNotDeleted', { record: r.type + ' ' + r.name + ' → ' + r.content, reason: r.message || '' }))));
                if (ok.length) d.appendChild(delEl('div', 'small mt-2 text-long', t('vhosts.del.restoreHint', { path: data.archive + '/dns-deleted.json' })));
                outcome.appendChild(d);
            }
            if (data.remaining && data.remaining.length) {
                outcome.appendChild(delEl('div', 'small fw-semibold', t('vhosts.del.cfLeft')));
                outcome.appendChild(delList('small text-long', data.remaining.map(r =>
                    r.type + ' ' + r.name + ' → ' + r.content + ': ' + r.reason)));
            }
            if (!data.cloudflareSync) {
                outcome.appendChild(delEl('p', 'small text-muted', t('vhosts.del.syncWasOff')));
            }
            if (data.dnsNote) outcome.appendChild(delEl('p', 'small text-caution', data.dnsNote));
            if (data.poolNote) outcome.appendChild(delEl('p', 'small', data.poolNote));
            if (data.userNote) outcome.appendChild(delEl('p', 'small text-caution', data.userNote));
        }
        outcome.classList.remove('d-none');
        document.getElementById('delClose').focus();
    }
    function openFixPermissionsModal(domain) {
        document.getElementById('domainToFix').textContent = domain;
        document.getElementById('fixPermissionsResult').style.display = 'none';
        document.getElementById('confirmFixPermissions').disabled = false;
        new bootstrap.Modal(document.getElementById('fixPermissionsModal')).show();
    }
    document.getElementById('confirmFixPermissions').addEventListener('click', async function() {
        const domain = document.getElementById('domainToFix').textContent;
        const btn = this;
        btn.disabled = true;
        btn.innerHTML = '<span class="spinner-border spinner-border-sm me-1"></span>' + t('vhosts.perms.fixing');

        try {
            const data = await panelAnswer(panelPost('/api/fix_permissions', { domain: domain }));
            const resultDiv = document.getElementById('fixPermissionsResult');
            const alertDiv = document.getElementById('fixPermissionsAlert');
            resultDiv.style.display = 'block';

            if (data.success) {
                alertDiv.className = 'alert alert-success';
                // The server's texts may carry names of the site's own files (security review 01/12/2026, F70).
                alertDiv.innerHTML = '<i class="fas fa-check-circle me-2" aria-hidden="true"></i>' + escHtml(data.message || '') +
                    (data.isolated ? '' : '<br><small>' + t('vhosts.perms.counts', { files: data.files_fixed, dirs: data.dirs_fixed }) + '</small>');
            } else {
                alertDiv.className = 'alert alert-danger';
                alertDiv.innerHTML = '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(panelError(data, t('common.unknownErrorCap')));
            }
        } catch (e) {
            const resultDiv = document.getElementById('fixPermissionsResult');
            const alertDiv = document.getElementById('fixPermissionsAlert');
            resultDiv.style.display = 'block';
            alertDiv.className = 'alert alert-danger';
            alertDiv.innerHTML = '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: e.message }));
        }

        btn.disabled = false;
        btn.innerHTML = '<i class="fas fa-wrench me-1" aria-hidden="true"></i>' + t('vhosts.perms.title');
    });
    document.getElementById('confirmDelete').addEventListener('click', async function() {
        const btn = this;
        btn.disabled = true;
        btn.innerHTML = '<span class="spinner-border spinner-border-sm me-1" aria-hidden="true"></span>' + t('vhosts.del.deleting');
        const data = await panelAnswer(panelPost('/delete_vhost', { vhost: delVhost }));
        // No answer at all: said as the deletion's own (whether it happened is not known), never as a refusal.
        if (data.status === 0) data.error = t('vhosts.del.networkError', { message: data.error });
        delShowResult(data);
        if (data.success) fetchVhosts();
    });

    // VHost Checker Functions
    async function checkVhosts() {
        const modal = new bootstrap.Modal(document.getElementById('vhostCheckerModal'));
        modal.show();

        document.getElementById('vhostCheckerStatus').style.display = 'block';
        document.getElementById('vhostCheckerDetails').style.display = 'none';
        document.getElementById('confirmVhostFix').hidden = true;
        document.getElementById('vhostFixResult').style.display = 'none';

        try {
            const data = await panelAnswer(fetch('/api/vhost_checker'));

            document.getElementById('vhostCheckerStatus').style.display = 'none';
            document.getElementById('vhostCheckerDetails').style.display = 'block';

            if (data.success) {
                const summary = document.getElementById('vhostCheckerSummary');
                const issuesList = document.getElementById('vhostIssuesList');

                if (data.issues_count === 0) {
                    summary.innerHTML = '<span class="text-success"><i class="fas fa-check-circle me-1" aria-hidden="true"></i>' + t('vhosts.checker.noIssues') + '</span>';
                    issuesList.innerHTML = '';
                    updateVhostBadge(true);
                } else {
                    summary.innerHTML = '<span class="text-warning"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>' + escHtml(tn('vhosts.checker.found', data.issues_count)) + '</span>';

                    // Group issues by domain
                    const byDomain = {};
                    data.issues.forEach(issue => {
                        if (!byDomain[issue.domain]) byDomain[issue.domain] = [];
                        byDomain[issue.domain].push(issue);
                    });

                    // Server text (site names, alias names, paths, messages): escaped (security review 01/12/2026).
                    let html = '<div class="accordion" id="issuesAccordion">';
                    let idx = 0;
                    for (const domain in byDomain) {
                        const domainIssues = byDomain[domain];
                        html += '<div class="accordion-item">';
                        html += '<h3 class="accordion-header"><button class="accordion-button collapsed" type="button" data-bs-toggle="collapse" data-bs-target="#collapse' + idx + '">';
                        html += '<i class="fas fa-globe me-2" aria-hidden="true"></i><strong>' + escHtml(domain) + '</strong> <span class="badge bg-warning text-dark ms-2">' + domainIssues.length + '</span>';
                        html += '</button></h3>';
                        html += '<div id="collapse' + idx + '" class="accordion-collapse collapse" data-bs-parent="#issuesAccordion">';
                        html += '<div class="accordion-body"><ul class="list-unstyled mb-0">';
                        domainIssues.forEach(issue => {
                            const icon = issue.fix === 'requires_manual' ? 'fa-hand-paper text-danger' : 'fa-wrench text-warning';
                            html += '<li class="mb-2"><i class="fas ' + icon + ' me-2" aria-hidden="true"></i>' + escHtml(issue.message);
                            if (issue.value) html += ' <code>' + escHtml(issue.value) + '</code>';
                            html += '</li>';
                        });
                        html += '</ul></div></div></div>';
                        idx++;
                    }
                    html += '</div>';
                    issuesList.innerHTML = html;

                    // Show fix button if there are fixable issues
                    const fixable = data.issues.filter(i => i.fix !== 'requires_manual').length;
                    if (fixable > 0) {
                        document.getElementById('confirmVhostFix').hidden = false;
                    }
                    updateVhostBadge(false);
                }

                // Nginx status
                if (!data.nginx_config_valid) {
                    summary.innerHTML += '<br><span class="text-danger"><i class="fas fa-times-circle me-1" aria-hidden="true"></i>' + t('vhosts.checker.nginxInvalid') + '</span>';
                }
            } else {
                document.getElementById('vhostCheckerSummary').innerHTML = '<span class="text-danger"><i class="fas fa-times-circle me-1" aria-hidden="true"></i>' + escHtml(panelError(data, t('common.unknownErrorCap'))) + '</span>';
            }
        } catch (e) {
            document.getElementById('vhostCheckerStatus').style.display = 'none';
            document.getElementById('vhostCheckerDetails').style.display = 'block';
            document.getElementById('vhostCheckerSummary').innerHTML = '<span class="text-danger"><i class="fas fa-times-circle me-1" aria-hidden="true"></i>' + escHtml(t('common.error', { message: e.message })) + '</span>';
        }
    }

    function updateVhostBadge(isOk) {
        const badge = document.getElementById('vhostStatusBadge');
        if (isOk) {
            badge.innerHTML = '<span class="badge bg-success"><i class="fas fa-check" aria-hidden="true"></i> ' + t('vhosts.badgeOk') + '</span>';
        } else {
            badge.innerHTML = '<span class="badge bg-warning text-dark"><i class="fas fa-exclamation-triangle" aria-hidden="true"></i> ' + t('vhosts.badgeIssues') + '</span>';
        }
    }

    document.getElementById('confirmVhostFix').addEventListener('click', async function() {
        const btn = this;
        btn.disabled = true;
        btn.innerHTML = '<span class="spinner-border spinner-border-sm me-1"></span>' + t('vhosts.checker.fixing');

        try {
            const data = await panelAnswer(panelPost('/api/vhost_checker', {}));

            const resultDiv = document.getElementById('vhostFixResult');
            const alertDiv = document.getElementById('vhostFixAlert');
            resultDiv.style.display = 'block';

            if (data.success) {
                let msg = '<i class="fas fa-check-circle me-2" aria-hidden="true"></i>';
                msg += '<strong>' + escHtml(t('vhosts.checker.fixedCount', { n: data.fixed_count })) + '</strong>';
                if (data.failed_count > 0) {
                    msg += ' | <span class="text-warning">' + escHtml(t('vhosts.checker.unfixableCount', { n: data.failed_count })) + '</span>';
                }
                if (data.nginx_reloaded) {
                    msg += '<br><small class="text-success">' + t('vhosts.nginxReloaded') + '</small>';
                }
                if (data.fixed_count > 0) {
                    msg += '<br><small>' + t('vhosts.checker.details') + '<ul class="mb-0 mt-1">';
                    // Server text (site name, action): escaped (security review 01/12/2026).
                    data.fixed.forEach(f => {
                        msg += '<li>' + escHtml(f.domain) + ': ' + escHtml(f.action) + '</li>';
                    });
                    msg += '</ul></small>';
                }
                alertDiv.className = 'alert alert-success';
                alertDiv.innerHTML = msg;

                if (data.failed_count === 0) {
                    btn.hidden = true;
                    updateVhostBadge(true);
                }
            } else {
                alertDiv.className = 'alert alert-danger';
                alertDiv.innerHTML = '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(panelError(data, t('common.unknownErrorCap')));
                btn.disabled = false;
                btn.innerHTML = '<i class="fas fa-wrench me-1" aria-hidden="true"></i>' + t('vhosts.checker.fix');
            }
        } catch (e) {
            const resultDiv = document.getElementById('vhostFixResult');
            const alertDiv = document.getElementById('vhostFixAlert');
            resultDiv.style.display = 'block';
            alertDiv.className = 'alert alert-danger';
            alertDiv.innerHTML = '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: e.message }));
            btn.disabled = false;
            btn.innerHTML = '<i class="fas fa-wrench me-1" aria-hidden="true"></i>' + t('vhosts.checker.fix');
        }
    });

    // SSL Diagnostics Function
    async function runSSLDiagnostics() {
        const modal = new bootstrap.Modal(document.getElementById('sslDiagModal'));
        modal.show();

        document.getElementById('sslDiagLoading').style.display = 'block';
        document.getElementById('sslDiagResults').style.display = 'none';

        try {
            const data = await panelAnswer(fetch('/api/ssl_diagnostics'));

            document.getElementById('sslDiagLoading').style.display = 'none';
            document.getElementById('sslDiagResults').style.display = 'block';

            if (data.success) {
                // System status
                const sys = data.system;
                let sysHtml = '<div class="row">';
                sysHtml += '<div class="col-md-3"><strong>Nginx:</strong> ' +
                    (sys.nginx_running ? '<span class="badge bg-success">' + t('vhosts.diag.running') + '</span>' : '<span class="badge bg-danger">' + t('vhosts.diag.notRunning') + '</span>') + '</div>';
                sysHtml += '<div class="col-md-3"><strong>Config:</strong> ' +
                    (sys.nginx_config_valid ? '<span class="badge bg-success">' + t('vhosts.diag.validConfig') + '</span>' : '<span class="badge bg-danger">' + t('vhosts.diag.configErrors') + '</span>') + '</div>';
                // Both families, or which one only: IPv4 alone refuses whoever comes over IPv6 (Cloudflare's 521).
                const port443 = !sys.port_443_listening ? ['bg-danger', t('vhosts.diag.notListening')]
                    : sys.port_443_ipv4 && sys.port_443_ipv6 ? ['bg-success', t('vhosts.diag.listeningBoth')]
                    : sys.port_443_ipv4 ? ['bg-warning text-dark', t('vhosts.diag.listeningIpv4Only')]
                    : ['bg-warning text-dark', t('vhosts.diag.listeningIpv6Only')];
                sysHtml += '<div class="col-md-3"><strong>' + t('vhosts.diag.port443') + '</strong> ' +
                    '<span class="badge ' + port443[0] + '">' + escHtml(port443[1]) + '</span></div>';
                // Server text (nginx -v output): escaped (security review 01/12/2026).
                sysHtml += '<div class="col-md-3"><strong>' + t('vhosts.diag.version') + '</strong> <code>' + escHtml(sys.nginx_version || 'N/A') + '</code></div>';
                sysHtml += '</div>';
                document.getElementById('sslDiagSystem').innerHTML = sysHtml;

                // Summary
                const sum = data.summary;
                const summaryHeader = document.getElementById('sslDiagSummaryHeader');
                if (sum.overall_status === 'OK') {
                    summaryHeader.className = 'card-header bg-success text-white';
                    summaryHeader.innerHTML = '<h3 class="card-heading"><i class="fas fa-check-circle me-2" aria-hidden="true"></i>' + t('vhosts.allOk') + '</h3>';
                } else {
                    summaryHeader.className = 'card-header bg-danger text-white';
                    summaryHeader.innerHTML = '<h3 class="card-heading"><i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + t('vhosts.badgeIssues') + '</h3>';
                }
                document.getElementById('sslDiagSummary').innerHTML =
                    '<div class="row text-center">' +
                    '<div class="col-md-4"><p class="h3">' + escHtml(sum.total_domains) + '</p><small>' + t('vhosts.diag.totalDomains') + '</small></div>' +
                    '<div class="col-md-4"><p class="h3 text-success">' + escHtml(sum.domains_ok) + '</p><small>OK</small></div>' +
                    '<div class="col-md-4"><p class="h3 text-danger">' + escHtml(sum.domains_with_issues) + '</p><small>' + t('vhosts.diag.withIssues') + '</small></div>' +
                    '</div>';

                // Domains. Server text (site names, paths, certificate fields, openssl output, issues):
                // escaped (security review 01/12/2026).
                let domainsHtml = '';
                data.domains.forEach((d, idx) => {
                    const statusClass = d.all_ok ? 'bg-success' : 'bg-danger';
                    const statusIcon = d.all_ok ? 'fa-check-circle' : 'fa-times-circle';

                    domainsHtml += '<div class="accordion-item">';
                    domainsHtml += '<h4 class="accordion-header"><button class="accordion-button collapsed" type="button" data-bs-toggle="collapse" data-bs-target="#domain' + idx + '">';
                    domainsHtml += '<span class="badge ' + statusClass + ' me-2"><i class="fas ' + statusIcon + '" aria-hidden="true"></i></span>';
                    domainsHtml += '<strong>' + escHtml(d.domain) + '</strong>';
                    if (d.issues_count > 0) domainsHtml += ' <span class="badge bg-warning text-dark ms-2">' + escHtml(tn('vhosts.diag.issueCount', d.issues_count)) + '</span>';
                    domainsHtml += '</button></h4>';
                    domainsHtml += '<div id="domain' + idx + '" class="accordion-collapse collapse" data-bs-parent="#sslDiagDomains">';
                    domainsHtml += '<div class="accordion-body">';

                    // Certificate info
                    if (d.certificate) {
                        const cert = d.certificate;
                        domainsHtml += '<h5 class="h6"><i class="fas fa-certificate me-1" aria-hidden="true"></i>' + t('vhosts.diag.certificate') + '</h5>';
                        domainsHtml += '<table class="table table-sm table-bordered"><caption class="visually-hidden">' + t('vhosts.diag.certificate') + '</caption>';
                        domainsHtml += '<tr><th scope="row" width="30%">' + t('vhosts.diag.file') + '</th><td><code>' + escHtml(cert.path) + '</code></td></tr>';
                        domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.exists') + '</th><td>' + (cert.exists ? '<i class="fas fa-check text-success" aria-hidden="true"></i> ' + t('vhosts.diag.yes') : '<i class="fas fa-times text-danger" aria-hidden="true"></i> ' + t('vhosts.diag.no')) + '</td></tr>';
                        if (cert.exists) {
                            domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.pem') + '</th><td>' + (cert.valid_pem ? '<i class="fas fa-check text-success" aria-hidden="true"></i> ' + t('vhosts.diag.valid') : '<i class="fas fa-times text-danger" aria-hidden="true"></i> ' + t('vhosts.diag.invalid')) + '</td></tr>';
                            domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.size') + '</th><td>' + escHtml(cert.size) + ' bytes</td></tr>';
                            if (cert.details) {
                                const det = cert.details;
                                if (det.cn) domainsHtml += '<tr><th scope="row">Common Name (CN)</th><td><code>' + escHtml(det.cn) + '</code></td></tr>';
                                if (det.san && det.san.length > 0) domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.san') + '</th><td><code>' + escHtml(det.san.join(', ')) + '</code></td></tr>';
                                if (det.subject) domainsHtml += '<tr><th scope="row">Subject</th><td><code>' + escHtml(det.subject) + '</code></td></tr>';
                                if (det.issuer) domainsHtml += '<tr><th scope="row">Issuer</th><td>' + escHtml(det.issuer) + '</td></tr>';
                                if (det.valid_from) domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.validFrom') + '</th><td>' + escHtml(panelDateTime(det.valid_from)) + '</td></tr>';
                                if (det.valid_until) domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.expires') + '</th><td>' + escHtml(panelDateTime(det.valid_until)) + '</td></tr>';
                                if (det.expired !== undefined) domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.expired') + '</th><td>' + (det.expired ? '<span class="badge bg-danger">' + t('vhosts.diag.yesAlarm') + '</span>' : '<span class="badge bg-success">' + t('vhosts.diag.no') + '</span>') + '</td></tr>';
                            }
                            // Domain validation check
                            if (cert.domain_check) {
                                const dc = cert.domain_check;
                                domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.validForDomain') + '</th><td>';
                                if (dc.valid_for_domain) {
                                    domainsHtml += '<span class="badge bg-success"><i class="fas fa-check me-1" aria-hidden="true"></i>' + t('vhosts.diag.yesCaps') + '</span>';
                                    if (dc.cn_matches) domainsHtml += ' <small class="text-muted">(CN match)</small>';
                                    if (dc.san_matches) domainsHtml += ' <small class="text-muted">(SAN match)</small>';
                                } else {
                                    domainsHtml += '<span class="badge bg-danger"><i class="fas fa-times me-1" aria-hidden="true"></i>NO!</span>';
                                    domainsHtml += '<br><small class="text-danger">' + escHtml(t('vhosts.diag.certNotFor', { domain: d.domain })) + '</small>';
                                }
                                domainsHtml += '</td></tr>';
                            }
                        }
                        domainsHtml += '</table>';
                    }

                    // Key info
                    if (d.key) {
                        const key = d.key;
                        domainsHtml += '<h5 class="h6 mt-3"><i class="fas fa-key me-1" aria-hidden="true"></i>' + t('vhosts.diag.privateKey') + '</h5>';
                        domainsHtml += '<table class="table table-sm table-bordered"><caption class="visually-hidden">' + t('vhosts.diag.privateKey') + '</caption>';
                        domainsHtml += '<tr><th scope="row" width="30%">' + t('vhosts.diag.file') + '</th><td><code>' + escHtml(key.path) + '</code></td></tr>';
                        domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.exists') + '</th><td>' + (key.exists ? '<i class="fas fa-check text-success" aria-hidden="true"></i> ' + t('vhosts.diag.yes') : '<i class="fas fa-times text-danger" aria-hidden="true"></i> ' + t('vhosts.diag.no')) + '</td></tr>';
                        if (key.exists) {
                            domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.pem') + '</th><td>' + (key.valid_pem ? '<i class="fas fa-check text-success" aria-hidden="true"></i> ' + t('vhosts.diag.valid') : '<i class="fas fa-times text-danger" aria-hidden="true"></i> ' + t('vhosts.diag.invalid')) + '</td></tr>';
                            domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.size') + '</th><td>' + escHtml(key.size) + ' bytes</td></tr>';
                        }
                        domainsHtml += '</table>';
                    }

                    // CA Bundle info
                    if (d.ca_bundle) {
                        const ca = d.ca_bundle;
                        domainsHtml += '<h5 class="h6 mt-3"><i class="fas fa-link me-1" aria-hidden="true"></i>' + t('vhosts.diag.caBundle') + '</h5>';
                        domainsHtml += '<table class="table table-sm table-bordered"><caption class="visually-hidden">' + t('vhosts.diag.caBundle') + '</caption>';
                        domainsHtml += '<tr><th scope="row" width="30%">' + t('vhosts.diag.file') + '</th><td><code>' + escHtml(ca.path) + '</code></td></tr>';
                        domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.exists') + '</th><td>' + (ca.exists ? '<i class="fas fa-check text-success" aria-hidden="true"></i> ' + t('vhosts.diag.yes') : '<i class="fas fa-minus text-muted" aria-hidden="true"></i> ' + t('vhosts.diag.noOptional')) + '</td></tr>';
                        if (ca.exists) {
                            domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.pem') + '</th><td>' + (ca.valid_pem ? '<i class="fas fa-check text-success" aria-hidden="true"></i> ' + t('vhosts.diag.valid') : '<i class="fas fa-times text-danger" aria-hidden="true"></i> ' + t('vhosts.diag.invalid')) + '</td></tr>';
                            domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.size') + '</th><td>' + escHtml(ca.size) + ' bytes</td></tr>';
                            if (ca.certificates_in_bundle !== undefined) {
                                domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.inBundle') + '</th><td>' + escHtml(ca.certificates_in_bundle) + '</td></tr>';
                            }
                            // Chain verification
                            if (ca.chain_verification) {
                                const cv = ca.chain_verification;
                                domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.chainValid') + '</th><td>';
                                if (cv.chain_valid) {
                                    domainsHtml += '<span class="badge bg-success"><i class="fas fa-check me-1" aria-hidden="true"></i>' + t('vhosts.diag.chainVerified') + '</span>';
                                } else if (cv.self_signed) {
                                    domainsHtml += '<span class="badge bg-warning text-dark"><i class="fas fa-info me-1" aria-hidden="true"></i>Self-signed</span>';
                                } else {
                                    domainsHtml += '<span class="badge bg-danger"><i class="fas fa-times me-1" aria-hidden="true"></i>NO</span>';
                                    if (cv.error) domainsHtml += '<br><small class="text-danger">' + escHtml(cv.error) + '</small>';
                                }
                                domainsHtml += '</td></tr>';
                            }
                            if (ca.chain_status) {
                                domainsHtml += '<tr><th scope="row">' + t('vhosts.diag.status') + '</th><td><span class="badge bg-success">' + escHtml(ca.chain_status) + '</span></td></tr>';
                            }
                        }
                        domainsHtml += '</table>';
                    }

                    // Cert/Key match
                    if (d.cert_key_match !== undefined) {
                        domainsHtml += '<h5 class="h6 mt-3"><i class="fas fa-link me-1" aria-hidden="true"></i>' + t('vhosts.diag.match') + '</h5>';
                        domainsHtml += d.cert_key_match ?
                            '<div class="alert alert-success py-2"><i class="fas fa-check-circle me-1" aria-hidden="true"></i>' + t('vhosts.diag.matchOk') + '</div>' :
                            '<div class="alert alert-danger py-2"><i class="fas fa-times-circle me-1" aria-hidden="true"></i>' + t('vhosts.diag.mismatch.html') + '</div>';
                    }

                    // SSL Handshake test
                    if (d.ssl_handshake) {
                        const ssl = d.ssl_handshake;
                        domainsHtml += '<h5 class="h6 mt-3"><i class="fas fa-handshake me-1" aria-hidden="true"></i>' + t('vhosts.diag.handshake') + '</h5>';
                        domainsHtml += ssl.success ?
                            '<div class="alert alert-success py-2"><i class="fas fa-check-circle me-1" aria-hidden="true"></i>' + t('vhosts.diag.handshakeOk') + '</div>' :
                            '<div class="alert alert-danger py-2"><i class="fas fa-times-circle me-1" aria-hidden="true"></i>' + escHtml(t('vhosts.diag.handshakeFailed', { error: ssl.error || t('common.unknownError') })) + '</div>';
                        if (ssl.output) {
                            domainsHtml += '<details><summary class="small">' + t('vhosts.diag.output') + '</summary><pre class="small mt-2 ssl-output">' + escHtml(ssl.output) + '</pre></details>';
                        }
                    }

                    // VHost config
                    if (d.vhost_config) {
                        const vh = d.vhost_config;
                        domainsHtml += '<h5 class="h6 mt-3"><i class="fas fa-cog me-1" aria-hidden="true"></i>' + t('vhosts.diag.vhostConfig') + '</h5>';
                        domainsHtml += '<table class="table table-sm table-bordered"><caption class="visually-hidden">' + t('vhosts.diag.vhostConfig') + '</caption>';
                        if (vh.server_name) domainsHtml += '<tr><th scope="row" width="30%">server_name</th><td><code>' + escHtml(vh.server_name) + '</code></td></tr>';
                        if (vh.ssl_certificate_path) {
                            domainsHtml += '<tr><th scope="row">ssl_certificate</th><td><code>' + escHtml(vh.ssl_certificate_path) + '</code> ' +
                                (vh.ssl_certificate_exists === undefined ? '' : vh.ssl_certificate_exists ? '<i class="fas fa-check text-success" aria-hidden="true"></i>' : '<i class="fas fa-times text-danger" aria-hidden="true"></i>') + '</td></tr>';
                        }
                        if (vh.ssl_certificate_key_path) {
                            domainsHtml += '<tr><td>ssl_certificate_key</td><td><code>' + escHtml(vh.ssl_certificate_key_path) + '</code> ' +
                                (vh.ssl_certificate_key_exists === undefined ? '' : vh.ssl_certificate_key_exists ? '<i class="fas fa-check text-success" aria-hidden="true"></i>' : '<i class="fas fa-times text-danger" aria-hidden="true"></i>') + '</td></tr>';
                        }
                        domainsHtml += '</table>';
                    }

                    // Issues
                    if (d.issues && d.issues.length > 0) {
                        domainsHtml += '<h5 class="h6 mt-3 text-danger"><i class="fas fa-exclamation-triangle me-1" aria-hidden="true"></i>' + t('vhosts.badgeIssues') + '</h5>';
                        domainsHtml += '<ul class="list-group">';
                        d.issues.forEach(issue => {
                            domainsHtml += '<li class="list-group-item list-group-item-danger"><i class="fas fa-times-circle me-1" aria-hidden="true"></i>' + escHtml(issue) + '</li>';
                        });
                        domainsHtml += '</ul>';
                    }

                    domainsHtml += '</div></div></div>';
                });
                document.getElementById('sslDiagDomains').innerHTML = domainsHtml;

                // Nginx errors
                if (data.nginx_errors && data.nginx_errors.length > 0) {
                    document.getElementById('sslDiagErrors').textContent = data.nginx_errors.join('\n');
                } else {
                    document.getElementById('sslDiagErrors').textContent = t('vhosts.diag.noErrors');
                }
            } else {
                document.getElementById('sslDiagSystem').innerHTML = '<div class="alert alert-danger">' + escHtml(panelError(data, t('common.unknownErrorCap'))) + '</div>';
            }
        } catch (e) {
            document.getElementById('sslDiagLoading').style.display = 'none';
            document.getElementById('sslDiagResults').style.display = 'block';
            document.getElementById('sslDiagSystem').innerHTML = '<div class="alert alert-danger">' + escHtml(t('common.error', { message: e.message })) + '</div>';
        }
    }

    // Fix ALL SSL Permissions Function - CRITICAL for Error 525
    // ── Nginx Health ─────────────────────────────────────────
    // Global listener to clean up orphan backdrops
    document.addEventListener('hidden.bs.modal', function(e) {
        if (e.target && e.target.id === 'nginxHealthModal') {
            // If there are no open modals, remove all leftover backdrops
            if (!document.querySelector('.modal.show')) {
                document.querySelectorAll('.modal-backdrop').forEach(b => b.remove());
                document.body.classList.remove('modal-open');
                document.body.style.overflow = '';
                document.body.style.paddingRight = '';
            }
        }
    });

    async function checkNginxHealth() {
        const modalEl = document.getElementById('nginxHealthModal');
        const modal = bootstrap.Modal.getOrCreateInstance(modalEl);
        // Safety cleanup: removes duplicate backdrops before showing
        const backdrops = document.querySelectorAll('.modal-backdrop');
        if (backdrops.length > 1) {
            backdrops.forEach((b, i) => { if (i > 0) b.remove(); });
        }
        modal.show();
        document.getElementById('nginxHealthLoading').style.display = 'block';
        document.getElementById('nginxHealthResults').style.display = 'none';
        document.getElementById('nginxAutofixResults').style.display = 'none';
        document.getElementById('btnNginxHealthRefresh').hidden = true;

        try {
            const data = await panelAnswer(fetch('/api/nginx_health'));
            document.getElementById('nginxHealthLoading').style.display = 'none';
            document.getElementById('nginxHealthResults').style.display = 'block';
            document.getElementById('btnNginxHealthRefresh').hidden = false;

            const statusEl = document.getElementById('nginxHealthStatus');
            // "success": the diagnosis was made (a refusal said with its reason, no checks drawn); "healthy": what it found.
            if (!data.success) {
                statusEl.className = 'alert alert-danger';
                statusEl.innerHTML = '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: panelError(data, t('common.unknownErrorDot')) }));
                document.getElementById('nginxHealthIssuesBox').style.display = 'none';
                document.getElementById('nginxHealthChecks').replaceChildren();
                return;
            }
            if (data.healthy) {
                statusEl.className = 'alert alert-success';
                statusEl.innerHTML = '<i class="fas fa-check-circle me-2" aria-hidden="true"></i><strong>' + t('vhosts.allOk') + '</strong> ' + t('vhosts.health.ok');
                document.getElementById('nginxHealthIssuesBox').style.display = 'none';
            } else {
                statusEl.className = 'alert alert-danger';
                statusEl.innerHTML = '<i class="fas fa-exclamation-circle me-2" aria-hidden="true"></i><strong>' + escHtml(tn('vhosts.health.issuesFound', data.issues_count || 0)) + '</strong>';
                document.getElementById('nginxHealthIssuesBox').style.display = 'block';
                const ul = document.getElementById('nginxHealthIssues');
                ul.innerHTML = '';
                // Server text (issues, check names and states): escaped (security review 01/12/2026).
                (data.issues || []).forEach(issue => {
                    ul.innerHTML += '<li class="text-danger">' + escHtml(issue) + '</li>';
                });
            }

            // Checks table
            let checksHtml = '<div class="table-responsive"><table class="table table-sm table-bordered mb-0"><caption class="visually-hidden">' + t('vhosts.health.title') + '</caption><thead class="table-light"><tr><th scope="col">' + t('vhosts.health.check') + '</th><th scope="col" class="status-col">' + t('vhosts.diag.status') + '</th></tr></thead><tbody>';
            (data.checks || []).forEach(c => {
                let badge;
                if (c.info_only) {
                    badge = '<span class="badge bg-info text-dark"><i class="fas fa-info-circle me-1" aria-hidden="true"></i>' + escHtml(c.status || 'Info') + '</span>';
                } else if (c.ok) {
                    badge = '<span class="badge bg-success"><i class="fas fa-check me-1" aria-hidden="true"></i>OK</span>';
                } else {
                    badge = '<span class="badge bg-danger"><i class="fas fa-times me-1" aria-hidden="true"></i>' + t('vhosts.health.error') + '</span>';
                }
                checksHtml += '<tr><td>' + escHtml(c.check) + '</td><td>' + badge + '</td></tr>';
            });
            checksHtml += '</tbody></table></div>';
            document.getElementById('nginxHealthChecks').innerHTML = checksHtml;

        } catch (e) {
            document.getElementById('nginxHealthLoading').style.display = 'none';
            document.getElementById('nginxHealthResults').style.display = 'block';
            document.getElementById('nginxHealthStatus').className = 'alert alert-danger';
            document.getElementById('nginxHealthStatus').innerHTML = '<i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: e.message }));
        }
    }

    async function runNginxAutofix() {
        const btn = document.getElementById('btnNginxAutofix');
        btn.disabled = true;
        btn.innerHTML = '<span class="spinner-border spinner-border-sm me-1"></span> ' + t('vhosts.health.fixing');

        try {
            // No body: the repair takes nothing but the token in its header.
            const data = await panelAnswer(fetch('/api/nginx_health', { method: 'POST', headers: { 'X-CSRF-Token': panelToken() } }));

            document.getElementById('nginxAutofixResults').style.display = 'block';
            // Refused before anything was done (no diagnosis after): said with its reason, nothing else drawn.
            if (!data.success && !data.diagnosis_after) {
                document.getElementById('nginxAutofixFixed').replaceChildren();
                document.getElementById('nginxAutofixFailed').replaceChildren();
                document.getElementById('nginxAutofixDiag').innerHTML = '<div class="alert alert-danger"><i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: panelError(data, t('common.unknownErrorDot')) })) + '</div>';
                return;
            }

            // Fixed list. Server text (what was fixed or failed): escaped (security review 01/12/2026).
            const fixedEl = document.getElementById('nginxAutofixFixed');
            if (data.fixed && data.fixed.length > 0) {
                let html = '<ul class="mb-0">';
                for (let i = 0; i < data.fixed.length; i++) {
                    html += '<li class="text-success"><i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(data.fixed[i]) + '</li>';
                }
                html += '</ul>';
                fixedEl.innerHTML = html;
            } else {
                fixedEl.innerHTML = '<span class="text-muted">' + t('vhosts.health.noFix') + '</span>';
            }

            // Failed list
            const failedEl = document.getElementById('nginxAutofixFailed');
            if (data.failed && data.failed.length > 0) {
                let html = '<ul class="mb-0">';
                for (let i = 0; i < data.failed.length; i++) {
                    html += '<li class="text-danger"><i class="fas fa-times me-1" aria-hidden="true"></i>' + escHtml(data.failed[i]) + '</li>';
                }
                html += '</ul>';
                failedEl.innerHTML = html;
            } else {
                failedEl.innerHTML = '';
            }

            // Post-fix diagnosis
            const diag = data.diagnosis_after;
            if (diag) {
                const diagEl = document.getElementById('nginxAutofixDiag');
                if (diag.issues_count === 0) {
                    diagEl.innerHTML = '<div class="alert alert-success mt-2"><i class="fas fa-check-circle me-2" aria-hidden="true"></i><strong>' + t('vhosts.health.nowOk') + '</strong> ' + t('vhosts.health.allPass') + '</div>';
                } else {
                    diagEl.innerHTML = '<div class="alert alert-warning mt-2"><i class="fas fa-exclamation-triangle me-2" aria-hidden="true"></i><strong>' + escHtml(tn('vhosts.health.issuesLeft', diag.issues_count)) + '</strong> ' + t('vhosts.health.manual') + '</div>';
                }
                // Update the check panel above
                const statusEl = document.getElementById('nginxHealthStatus');
                if (data.success) {
                    statusEl.className = 'alert alert-success';
                    statusEl.innerHTML = '<i class="fas fa-check-circle me-2" aria-hidden="true"></i><strong>' + t('vhosts.health.okAfterFix') + '</strong>';
                    document.getElementById('nginxHealthIssuesBox').style.display = 'none';
                }
            }

        } catch (e) {
            document.getElementById('nginxAutofixResults').style.display = 'block';
            document.getElementById('nginxAutofixDiag').innerHTML = '<div class="alert alert-danger"><i class="fas fa-times-circle me-2" aria-hidden="true"></i>' + escHtml(t('common.error', { message: e.message })) + '</div>';
        } finally {
            btn.disabled = false;
            btn.innerHTML = '<i class="fas fa-magic me-1" aria-hidden="true"></i> ' + t('vhosts.health.autofix');
        }
    }

    async function fixAllSSLPermissions() {
        const btn = document.getElementById('btnFixPerms');
        const originalHtml = btn.innerHTML;
        btn.disabled = true;
        btn.innerHTML = '<span class="spinner-border spinner-border-sm me-1"></span> ' + t('vhosts.fixingShort');

        try {
            // No body: the work takes nothing but the token in its header.
            const data = await panelAnswer(fetch('/api/fix_all_ssl_permissions', { method: 'POST', headers: { 'X-CSRF-Token': panelToken() } }));

            if (data.success) {
                let msg = tn('vhosts.sslPerms.fixed', data.fixed_count);
                if (data.failed_count > 0) {
                    msg += '\n\n' + tn('vhosts.sslPerms.failed', data.failed_count);
                }
                if (data.nginx_reloaded) {
                    msg += '\n\n' + t('vhosts.nginxReloaded') + '.';
                }
                panelSay(data.failed_count > 0 ? 'warning' : 'success', msg);

                // Show details
                if (data.fixed && data.fixed.length > 0) {
                    console.log('Sites fixed:', data.fixed);
                }
                if (data.failed && data.failed.length > 0) {
                    console.log('Sites not fixed:', data.failed);
                }
            } else {
                panelSay('danger', t('common.error', { message: panelError(data, t('common.unknownErrorCap')) }));
            }
        } catch (e) {
            panelSay('danger', t('vhosts.sslPerms.error', { message: e.message }));
        } finally {
            btn.disabled = false;
            btn.innerHTML = originalHtml;
        }
    }

    // Check vhosts on page load
    panelAnswer(fetch('/api/vhost_checker')).then(data => {
        if (data.success) { updateVhostBadge(data.issues_count === 0); }
    });

    fetchVhosts();
