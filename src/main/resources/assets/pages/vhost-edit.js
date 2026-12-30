panelActions({
    selectPreset: function (event, card) { selectPreset(card.dataset.preset); },
    toggleCaching: function () { toggleCaching(); },
    saveCachingSettings: function () { saveCachingSettings(); },
    saveHttpsSettings: function () { saveHttpsSettings(); },
    regenerateConfig: function () { regenerateConfig(); },
    issueCertificate: function () { issueCertificate(); },
    stopCertificate: function () { stopCertificate(); },
    installAcme: function () { installAcme(); },
    applyPhpVersion: function () { applyPhpVersion(); }
});
const domain = document.getElementById('domain').value;
// Whether the HTTPS switches hold the site's settings as the server read them (declared before the first reading).
let httpsRead = false;
let currentPreset = 'production';



    // ---------- The site's PHP version (PHP-JAILS.md stage 2) ----------
    async function loadPhpVersion() {
        const where = document.getElementById('phpVersionWhere');
        const sel = document.getElementById('phpVersionChoice');
        const d = await panelAnswer(fetch('/api/vhost_users?action=php&site=' + encodeURIComponent(domain)));
        if (!d.success) { where.textContent = panelError(d, t('common.errorShort')); return; }
        sel.replaceChildren();
        (d.options || []).forEach(function (o) {
            const opt = document.createElement('option');
            opt.value = o.value;
            opt.textContent = panelPhpOptionLabel(o);
            opt.disabled = !o.ready;
            if (o.value === d.choice) opt.selected = true;
            sel.appendChild(opt);
        });
        where.textContent = d.placement === 'host' ? t('vhostMod.phpVersion.onHost')
            : d.placement === 'unknown' ? t('vhostMod.phpVersion.unknown') : t('vhostMod.phpVersion.inJail', { v: d.placement });
    }
    function phpVersionLog(html) {
        const el = document.getElementById('phpVersionLog');
        el.hidden = !html;
        el.innerHTML = html || '';
    }
    async function applyPhpVersion() {
        const sel = document.getElementById('phpVersionChoice');
        const choice = sel.value;
        const label = sel.options[sel.selectedIndex] ? sel.options[sel.selectedIndex].textContent : choice;
        if (!await panelConfirm(t('vhostMod.phpVersion.confirm', { choice: label }))) return;
        const send = body => panelAnswer(panelPost('/api/vhost_users', body));
        const start = await send({ action: 'php_version', vhost: domain, phpChoice: choice });
        if (!start.success || !start.jobId) {
            phpVersionLog('<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(panelError(start, t('common.errorShort'))) + '</div>');
            return;
        }
        const startedAt = Date.now();
        let j = null, refused = null;
        for (let i = 0; i < 400; i++) {
            await new Promise(function (r) { setTimeout(r, 1500); });
            const s = await panelQuietly(() => send({ action: 'php_version_status', jobId: start.jobId }));
            // A moment without the network is not the job's end: asked again at the next turn.
            if (panelNoAnswer(s)) continue;
            j = s.job;
            // Refused (the job not known, the session gone): said with the server's words, never "still running".
            if (!j) { refused = s; break; }
            phpVersionLog('<div class="small text-muted mb-1"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>'
                + escHtml(t('vhostMod.phpVersion.moving', { s: Math.round((Date.now() - startedAt) / 1000) })) + '</div>'
                + '<pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>');
            if (j.status === 'completed' || j.status === 'error') break;
        }
        if (j && (j.status === 'completed' || j.status === 'error')) {
            const ok = j.status === 'completed';
            const res = j.result || {};
            phpVersionLog('<div class="alert alert-' + (ok ? 'success' : 'danger') + ' py-2 mb-2" role="' + (ok ? 'status' : 'alert') + '">'
                + escHtml(res.message || j.errorMessage || '') + '</div><pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>');
        } else if (refused) {
            phpVersionLog('<div class="alert alert-danger py-2 mb-0" role="alert">'
                + escHtml(t('common.error', { message: panelError(refused, t('common.unknown')) })) + '</div>');
        } else {
            phpVersionLog('<div class="alert alert-warning py-2 mb-0" role="alert">' + escHtml(t('vhostMod.phpVersion.stillRunning')) + '</div>');
        }
        loadPhpVersion();
    }

    // What the site's nginx file says by hand where a card has a choice of the panel's: shown as it is written there.
    function ownLines(id, lines) {
        const box = document.getElementById(id), own = lines || [];
        box.hidden = !own.length;
        if (!own.length) return;
        const said = document.createElement('p'), text = document.createElement('pre');
        said.className = 'small mb-1';
        said.textContent = t('vhostMod.own');
        text.className = 'small border rounded p-2 mb-0';
        text.tabIndex = 0;
        text.setAttribute('aria-label', t('vhostMod.own'));
        text.textContent = own.join('\n');
        box.replaceChildren(said, text);
    }

    // Load current PHP settings
    async function loadPhpSettings() {
        const data = await panelAnswer(fetch('/vhost_php_api?domain=' + encodeURIComponent(domain)));
        if (data.success && data.settings) {
            currentPreset = data.settings.preset || 'production';
            updatePresetUI(currentPreset, (data.own || []).length > 0);
            ownLines('phpOwn', data.own);
        } else {
            const badge = document.getElementById('currentPresetBadge');
            badge.textContent = t('common.errorShort');
            badge.className = 'badge bg-danger ms-2';
            panelRefused(data);
        }
    }

    function updatePresetUI(preset, own) {
        // Remove active from all
        document.querySelectorAll('.preset-card').forEach(c => c.classList.remove('active'));
        // Add active to selected
        const card = document.querySelector('.preset-card[data-preset="' + preset + '"]');
        if (card && !own) card.classList.add('active');
        // The profile in use said to assistive technology too, on its button (never by the colour alone).
        document.querySelectorAll('button[data-action="selectPreset"]').forEach(b => b.setAttribute('aria-pressed', String(!own && b.dataset.preset === preset)));
        // Update badge
        const badge = document.getElementById('currentPresetBadge');
        const labels = { production: t('vhostMod.php.production'), development: t('vhostMod.php.development'), debug: 'Debug' };
        const colors = { production: 'bg-success', development: 'bg-warning text-dark', debug: 'bg-danger' };
        badge.textContent = own ? t('vhostMod.ownBadge') : labels[preset] || preset;
        badge.className = 'badge ms-2 ' + (own ? 'bg-secondary' : colors[preset] || 'bg-secondary');
    }

    async function selectPreset(preset) {
        const msgDiv = document.getElementById('phpSettingsMessage');
        msgDiv.className = 'alert alert-info';
        msgDiv.classList.remove('d-none');
        msgDiv.innerHTML = '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + t('vhostMod.php.applying');

        const data = await panelAnswer(panelPost('/vhost_php_api', { action: 'set_preset', domain: domain, preset: preset }));
        // Server text: escaped (security review 01/12/2026).
        if (data.success) {
            msgDiv.className = 'alert alert-success';
            msgDiv.innerHTML = '<i class="fas fa-check me-2" aria-hidden="true"></i>' + escHtml(data.message || '');
            loadPhpSettings();
            setTimeout(() => msgDiv.classList.add('d-none'), 3000);
        } else {
            msgDiv.className = 'alert alert-danger';
            msgDiv.innerHTML = '<i class="fas fa-times me-2" aria-hidden="true"></i>' + escHtml(panelError(data, t('common.errorShort')));
        }
    }

    document.getElementById('editVirtualHostForm').addEventListener('submit', function(e) {
        e.preventDefault();
        panelAnswer(panelPost('/modify_virtualhost', {
            domain: document.getElementById('domain').value,
            aliases: document.getElementById('aliases').value,
            certificate: document.getElementById('certificate').value,
            certificateKey: document.getElementById('certificateKey').value,
            caCertificate: document.getElementById('caCertificate').value
        }))
        .then(data => {
            // A new alias on a site Let's Encrypt renews: the certificate for it is asked first, followed on the
            // certificate card, where the outcome stays (the aliases change only once it is installed).
            if (data.success && data.jobId) {
                document.getElementById('certificateSection').scrollIntoView();
                followCertJob(data, 'vhostMod.cert.ordering', data.message);
                return;
            }
            if (data.success) { panelSayNext('success', t('vhostMod.saved')); window.location.href = '/virtualhosts'; }
            else { panelSay('danger', t('common.error', { message: panelError(data, t('common.unknown')) })); }
        });
    });

    // The site's key only on request, after confirming who you are (SITES-OUT-OF-ROOT.md stage 6a): put in its field, so
    // that saving sends it back as it is. An empty field keeps the site's key.
    document.getElementById('showKeyBtn').addEventListener('click', async function () {
        const status = document.getElementById('showKeyStatus');
        status.textContent = '';
        const d = await panelAnswer(fetch('/api/vhost_key?vhostname=' + encodeURIComponent(document.getElementById('domain').value)));
        if (d.success && d.key) {
            document.getElementById('certificateKey').value = d.key;
            status.textContent = t('vhostMod.key.shown');
        } else {
            panelSay('danger', t('common.error', { message: panelError(d, t('common.unknown')) }));
        }
    });

    // Without PHP the PHP settings section is not needed (the menu already arrives right from the server)
    panelAnswer(fetch('/stats')).then(d=>{
        if(d.success===true&&d.services&&!d.services.php) document.getElementById('phpSettingsSection').style.display='none';
    });

    // Initialize
    loadPhpSettings();
    loadCachingSettings();
    loadHttpsSettings();
    loadCertificate();
    loadPhpVersion();

    // Regenerate config function
    async function regenerateConfig() {
        if (!await panelConfirm(t('vhostMod.regen.confirm'))) {
            return;
        }

        const msgDiv = document.getElementById('regenerateMessage');
        msgDiv.className = 'alert alert-info';
        msgDiv.classList.remove('d-none');
        msgDiv.innerHTML = '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + t('vhostMod.regen.running');

        const data = await panelAnswer(panelPost('/api/vhost_regenerate', { domain: domain }));
        // Server text: escaped (security review 01/12/2026). The status decides (panelAnswer).
        if (data.success) {
            msgDiv.className = 'alert alert-success';
            msgDiv.innerHTML = '<i class="fas fa-check me-2" aria-hidden="true"></i>' + escHtml(data.message);
            // Reload settings
            setTimeout(() => {
                loadPhpSettings();
                loadCachingSettings();
                loadHttpsSettings();
                loadCertificate();
                document.getElementById('siteByHand').hidden = true;
            }, 1000);
        } else {
            msgDiv.className = 'alert alert-danger';
            msgDiv.innerHTML = '<i class="fas fa-times me-2" aria-hidden="true"></i>' + escHtml(panelError(data, t('common.errorShort')));
        }
    }

    // Caching functions
    function toggleCaching() {
        const enabled = document.getElementById('cachingEnabled').checked;
        document.getElementById('cachingDaysContainer').hidden = !enabled;
        document.getElementById('cachingSaveContainer').hidden = !enabled;
        if (!enabled) {
            saveCachingSettings();
        }
    }

    // The caching as the site's settings have it; a refusal or no answer said on its badge, never "disabled".
    async function loadCachingSettings() {
        const data = await panelAnswer(fetch('/api/vhost_caching?domain=' + encodeURIComponent(domain)));
        if (data.success !== true || typeof data.enabled !== 'boolean') {
            document.getElementById('cachingStatusBadge').textContent = t('common.errorShort');
            document.getElementById('cachingStatusBadge').className = 'badge bg-danger ms-2';
            panelRefused(data);
            return;
        }
        const enabled = data.enabled;
        const days = data.days || 30;
        document.getElementById('cachingEnabled').checked = enabled;
        document.getElementById('cachingDays').value = days;
        document.getElementById('cachingDaysContainer').hidden = !enabled;
        document.getElementById('cachingSaveContainer').hidden = !enabled;
        updateCachingBadge(enabled, days, (data.own || []).length > 0);
        ownLines('cachingOwn', data.own);
    }

    function updateCachingBadge(enabled, days, own) {
        const badge = document.getElementById('cachingStatusBadge');
        if (own) {
            badge.textContent = t('vhostMod.ownBadge');
            badge.className = 'badge bg-secondary ms-2';
        } else if (enabled) {
            badge.textContent = t('vhostMod.cache.daysValue', { n: days });
            badge.className = 'badge bg-success ms-2';
        } else {
            badge.textContent = t('vhostMod.cache.disabled');
            badge.className = 'badge bg-secondary ms-2';
        }
    }

    async function saveCachingSettings() {
        const msgDiv = document.getElementById('cachingMessage');
        const enabled = document.getElementById('cachingEnabled').checked;
        // The days as typed: a whole number from 1 to 365, said otherwise, never made into another (rule r4).
        const typed = document.getElementById('cachingDays').value;
        const days = Number(typed);
        if (enabled && (!/^[0-9]{1,3}$/.test(typed) || days < 1 || days > 365)) {
            msgDiv.className = 'alert alert-danger';
            msgDiv.classList.remove('d-none');
            msgDiv.setAttribute('role', 'alert');
            msgDiv.textContent = t('vhostMod.cache.daysInvalid');
            return;
        }

        msgDiv.className = 'alert alert-info';
        msgDiv.classList.remove('d-none');
        msgDiv.innerHTML = '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + t('common.saving');

        const data = await panelAnswer(panelPost('/api/vhost_caching', enabled ? { domain: domain, enabled: true, days: days } : { domain: domain, enabled: false }));
        // Server text: escaped (security review 01/12/2026). The status decides (panelAnswer).
        if (data.success) {
            msgDiv.className = 'alert alert-success';
            msgDiv.innerHTML = '<i class="fas fa-check me-2" aria-hidden="true"></i>' + escHtml(data.message);
            loadCachingSettings();
            setTimeout(() => msgDiv.classList.add('d-none'), 3000);
        } else {
            msgDiv.className = 'alert alert-danger';
            msgDiv.innerHTML = '<i class="fas fa-times me-2" aria-hidden="true"></i>' + escHtml(panelError(data, t('common.errorShort')));
        }
    }

    // HTTPS headers (VHOST-OVERHAUL.md stage 3): HSTS always; nosniff, Referrer-Policy, X-Frame-Options each switchable;
    // preload only when asked for, after a confirmation that says what it means.
    const HTTPS_SWITCHES = { noSniff: 'httpsNoSniff', referrerPolicy: 'httpsReferrer', frameOptions: 'httpsFrames', hstsPreload: 'httpsPreload' };

    function updateHttpsBadge(data) {
        const badge = document.getElementById('httpsStatusBadge');
        const all = data.noSniff && data.referrerPolicy && data.frameOptions;
        badge.textContent = all ? t('vhostMod.https.badgeAll') : t('vhostMod.https.badgeSome');
        badge.className = 'badge ms-2 ' + (all ? 'bg-success' : 'bg-warning text-dark');
    }

    async function loadHttpsSettings() {
        httpsRead = false;
        const data = await panelAnswer(fetch('/api/vhost_https?domain=' + encodeURIComponent(domain)));
        if (!data.success) {
            const badge = document.getElementById('httpsStatusBadge');
            badge.textContent = t('common.errorShort');
            badge.className = 'badge bg-danger ms-2';
            panelRefused(data);
            return;
        }
        Object.keys(HTTPS_SWITCHES).forEach(function (k) { document.getElementById(HTTPS_SWITCHES[k]).checked = data[k] === true; });
        updateHttpsBadge(data);
        ownLines('httpsOwn', data.own);
        httpsRead = true;
    }

    async function saveHttpsSettings() {
        // Switches never read from the server are all off: saving them would turn the site's settings off (r9: said).
        if (!httpsRead) { panelSay('warning', t('vhostMod.https.notRead')); return; }
        const msgDiv = document.getElementById('httpsMessage');
        const body = { domain: domain };
        Object.keys(HTTPS_SWITCHES).forEach(function (k) { body[k] = document.getElementById(HTTPS_SWITCHES[k]).checked; });
        if (body.hstsPreload && !(await panelConfirm(t('vhostMod.https.preloadConfirm')))) {
            document.getElementById('httpsPreload').checked = false;
            return;
        }
        msgDiv.className = 'alert alert-info mt-3';
        msgDiv.innerHTML = '<i class="fas fa-spinner fa-spin me-2" aria-hidden="true"></i>' + t('common.saving');
        const data = await panelAnswer(panelPost('/api/vhost_https', body));
        // Server text: escaped (security review 01/12/2026).
        if (data.success) {
            msgDiv.className = 'alert alert-success mt-3';
            msgDiv.innerHTML = '<i class="fas fa-check me-2" aria-hidden="true"></i>' + escHtml(data.message || '');
            updateHttpsBadge(data);
        } else {
            msgDiv.className = 'alert alert-danger mt-3';
            msgDiv.innerHTML = '<i class="fas fa-times me-2" aria-hidden="true"></i>' + escHtml(panelError(data, t('common.errorShort')));
            loadHttpsSettings();
        }
    }

    // The certificate in use, and Let's Encrypt renewed by the panel (VHOST-OVERHAUL.md stage 4): an order is a job
    // followed here, its log shown as it goes.
    function certDate(iso) {
        return panelDateTime(iso);
    }
    function certLog(html) {
        const el = document.getElementById('certLog');
        el.hidden = !html;
        el.innerHTML = html || '';
    }
    async function loadCertificate() {
        const badge = document.getElementById('certSourceBadge');
        const d = await panelAnswer(fetch('/api/vhost_certificate?domain=' + encodeURIComponent(domain)));
        if (!d.success) { badge.textContent = t('common.errorShort'); badge.className = 'badge bg-danger ms-2'; panelRefused(d); return; }
        const c = d.certificate;
        const until = document.getElementById('certUntil');
        if (c) {
            const days = c.daysLeft;
            const state = days < 0 ? t('vhostMod.cert.expired') : days < 14 ? t('vhostMod.cert.soon', { n: days }) : t('vhostMod.cert.daysLeft', { n: days });
            until.replaceChildren();
            if (days < 14) {
                const i = document.createElement('i');
                i.className = 'fas fa-exclamation-triangle text-warning me-1';
                i.setAttribute('aria-hidden', 'true');
                until.appendChild(i);
            }
            until.appendChild(document.createTextNode(certDate(c.notAfter) + ' (' + state + ')'));
            document.getElementById('certIssuer').textContent = c.issuer;
            document.getElementById('certNames').textContent = (c.names || []).join(', ');
        } else {
            until.textContent = t('vhostMod.cert.none');
        }
        badge.textContent = d.letsEncrypt ? t('vhostMod.cert.sourceLe') : t('vhostMod.cert.notRenewed');
        badge.className = 'badge ms-2 ' + (d.letsEncrypt ? 'bg-success' : 'bg-secondary');
        const last = document.getElementById('certLast');
        if (d.last && d.last.at) {
            last.hidden = false;
            last.replaceChildren();
            const i = document.createElement('i');
            i.className = 'fas ' + (d.last.ok ? 'fa-check text-success' : 'fa-times text-danger') + ' me-1';
            i.setAttribute('aria-hidden', 'true');
            last.appendChild(i);
            last.appendChild(document.createTextNode(d.last.ok ? t('vhostMod.cert.lastOk', { at: certDate(d.last.at) })
                : t('vhostMod.cert.lastFailed', { at: certDate(d.last.at), why: d.last.why })));
        } else {
            last.hidden = true;
        }
        document.getElementById('certLeHelp').textContent = d.another ? t('vhostMod.cert.another', { path: d.another })
            : d.letsEncrypt ? t('vhostMod.cert.leOn', { n: d.renewDays }) : t('vhostMod.cert.leHelp');
        document.getElementById('certNoAcme').hidden = d.acmeInstalled || !!d.another;
        const issue = document.getElementById('certIssue');
        issue.hidden = !d.acmeInstalled || !!d.another;
        issue.disabled = !!d.running;
        document.getElementById('certIssueText').textContent = d.letsEncrypt ? t('vhostMod.cert.renewNow') : t('vhostMod.cert.getLe');
        document.getElementById('certStop').hidden = !d.letsEncrypt;
    }
    // A refusal (acme.sh not there, another order running: 409) is said with its own words.
    function certPost(body) {
        return panelAnswer(panelPost('/api/vhost_certificate', body));
    }
    // lead: why the order started, when it was not asked from this card (a new alias): it stays above the log until
    // the outcome, not in a notice that goes away after a few seconds while the order takes minutes.
    async function followCertJob(start, runningKey, lead) {
        const leadHtml = lead ? '<p class="mb-2">' + escHtml(lead) + '</p>' : '';
        if (!start.success || !start.jobId) {
            certLog('<div class="alert alert-' + (start.success ? 'success' : 'danger') + ' py-2 mb-0" role="' + (start.success ? 'status' : 'alert') + '">'
                + escHtml(start.success ? (start.message || '') : panelError(start, t('common.errorShort'))) + '</div>');
            loadCertificate();
            return;
        }
        document.getElementById('certIssue').disabled = true;
        const startedAt = Date.now();
        let j = null, refused = null;
        for (let i = 0; i < 600; i++) {
            await new Promise(function (r) { setTimeout(r, 1500); });
            const s = await panelQuietly(() => panelAnswer(fetch('/api/vhost_certificate?jobId=' + encodeURIComponent(start.jobId))));
            // A moment without the network is not the job's end: asked again at the next turn.
            if (panelNoAnswer(s)) continue;
            j = s.job;
            // Refused (the job not known, the session gone): said with the server's words, never "still running".
            if (!j) { refused = s; break; }
            certLog(leadHtml + '<div class="small text-muted mb-1"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>'
                + escHtml(t(runningKey, { s: Math.round((Date.now() - startedAt) / 1000) })) + '</div>'
                + '<pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>');
            if (j.status === 'completed' || j.status === 'error') break;
        }
        if (j && (j.status === 'completed' || j.status === 'error')) {
            const ok = j.status === 'completed';
            const res = j.result || {};
            certLog(leadHtml + '<div class="alert alert-' + (ok ? 'success' : 'danger') + ' py-2 mb-2" role="' + (ok ? 'status' : 'alert') + '">'
                + escHtml(res.message || j.errorMessage || '') + '</div><pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>');
        } else if (refused) {
            certLog(leadHtml + '<div class="alert alert-danger py-2 mb-0" role="alert">'
                + escHtml(t('common.error', { message: panelError(refused, t('common.unknown')) })) + '</div>');
        } else {
            certLog(leadHtml + '<div class="alert alert-warning py-2 mb-0" role="alert">' + escHtml(t('vhostMod.cert.stillRunning')) + '</div>');
        }
        loadCertificate();
    }
    async function issueCertificate() {
        const renewing = document.getElementById('certStop').hidden === false;
        if (!renewing && !await panelConfirm(t('vhostMod.cert.getLeConfirm'))) return;
        followCertJob(await certPost({ action: 'issue', domain: domain }), 'vhostMod.cert.ordering');
    }
    async function stopCertificate() {
        if (!await panelConfirm(t('vhostMod.cert.stopConfirm'))) return;
        const d = await certPost({ action: 'stop', domain: domain });
        certLog('<div class="alert alert-' + (d.success ? 'success' : 'danger') + ' py-2 mb-0" role="' + (d.success ? 'status' : 'alert') + '">'
            + escHtml(d.success ? (d.message || '') : panelError(d, t('common.errorShort'))) + '</div>');
        loadCertificate();
    }
    async function installAcme() {
        if (!await panelConfirm(t('vhostMod.cert.installConfirm'))) return;
        followCertJob(await certPost({ action: 'install_acme' }), 'vhostMod.cert.installing');
    }
