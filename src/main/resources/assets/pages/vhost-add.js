panelActions({
    cfToggleAuto: function () { cfToggleAuto(); },
    cfToggleSameIp: function () { cfToggleSameIp(); },
    sourceChanged: function () { sourceChosen = true; sourceChanged(); },
    installAcme: function () { installAcme(); }
});

    // ===== What the form offers: the PHP choices, whether acme.sh is installed (VHOST-OVERHAUL.md stage 5) =====
    let acmeInstalled = false;
    // Let's Encrypt is chosen by itself while the administrator has not chosen: when acme.sh is there and the name's zone
    // is at one of the panel's Cloudflare accounts.
    let sourceChosen = false;
    async function loadForm() {
        // Not given (a refusal, no answer): the server's default only, acme.sh taken as missing.
        const d = await panelAnswer(fetch('/insert_vhost?form=1'));
        const sel = document.getElementById('phpChoice');
        sel.replaceChildren();
        ((d.success && d.php) || [{ value: 'default', version: '', ready: true }]).forEach(function (o) {
            const opt = document.createElement('option');
            opt.value = o.value;
            opt.textContent = panelPhpOptionLabel(o);
            opt.disabled = !o.ready;
            if (o.value === 'default') opt.selected = true;
            sel.appendChild(opt);
        });
        // "Default (PHP x.y)" first; chosen when its PHP is there, otherwise the first that is (a disabled option is no
        // choice: the form would send it and be refused).
        const def = sel.querySelector('option[value="default"]');
        if (def) sel.prepend(def);
        if (!def || def.disabled) {
            const ready = Array.from(sel.options).find(function (o) { return !o.disabled; });
            if (ready) ready.selected = true;
        }
        acmeInstalled = d.success === true && d.acmeInstalled === true;
        sourceChanged();
    }
    function letsEncrypt() { return document.getElementById('sourceLe').checked; }
    function sourceChanged() {
        const le = letsEncrypt();
        document.getElementById('pasteFields').hidden = le;
        document.getElementById('acmeMissing').hidden = !le || acmeInstalled;
        document.getElementById('certificate').required = !le;
        document.getElementById('certificateKey').required = !le && !parentKeyFrom;
    }
    function chooseSourceForZone(cf) {
        if (sourceChosen) return;
        document.getElementById(cf && cf.managed && acmeInstalled ? 'sourceLe' : 'sourcePaste').checked = true;
        sourceChanged();
    }
    async function installAcme() {
        if (!await panelConfirm(t('vhostMod.cert.installConfirm'))) return;
        const btn = document.getElementById('installAcme');
        const out = document.getElementById('acmeInstallLog');
        btn.disabled = true;
        const start = await panelAnswer(panelPost('/api/vhost_certificate', { action: 'install_acme' }));
        const end = await followJob('/api/vhost_certificate', start, out, 'vhostMod.cert.installing');
        btn.disabled = false;
        if (end && end.success) {
            acmeInstalled = true;
            sourceChanged();
        }
    }

    /**
     * A job followed into an element: its log while it runs, its outcome at the end. The outcome ({success, message}),
     * or null when it could not be followed to its end.
     */
    async function followJob(url, start, out, runningKey) {
        if (!start.success || !start.jobId) {
            // Done without a job (acme.sh already there) said as done; a refusal with its own words.
            const done = start.success === true;
            out.innerHTML = '<div class="alert alert-' + (done ? 'success' : 'danger') + ' py-2 mb-0" role="' + (done ? 'status' : 'alert') + '">'
                + escHtml(done ? (start.message || '') : panelError(start, t('common.errorShort'))) + '</div>';
            return done ? start : null;
        }
        const startedAt = Date.now();
        let j = null, refused = null;
        for (let i = 0; i < 600; i++) {
            await new Promise(function (r) { setTimeout(r, 1500); });
            const s = await panelQuietly(() => panelAnswer(fetch(url + '?jobId=' + encodeURIComponent(start.jobId))));
            // A moment without the network is not the job's end: asked again at the next turn.
            if (panelNoAnswer(s)) continue;
            j = s.job;
            // Refused (the job not known, the session gone): said with the server's words, never "still running".
            if (!j) { refused = s; break; }
            out.innerHTML = '<div class="small text-muted mb-1"><i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>'
                + escHtml(t(runningKey, { s: Math.round((Date.now() - startedAt) / 1000) })) + '</div>'
                + '<pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>';
            if (j.status === 'completed' || j.status === 'error') break;
        }
        if (refused) {
            out.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">'
                + escHtml(t('common.error', { message: panelError(refused, t('common.unknown')) })) + '</div>';
            return null;
        }
        if (!j || (j.status !== 'completed' && j.status !== 'error')) {
            out.innerHTML = '<div class="alert alert-warning py-2 mb-0" role="alert">' + escHtml(t('vhostAdd.stillRunning')) + '</div>';
            return null;
        }
        const ok = j.status === 'completed';
        const res = j.result || {};
        out.innerHTML = '<div class="alert alert-' + (ok ? 'success' : 'danger') + ' py-2 mb-2" role="' + (ok ? 'status' : 'alert') + '">'
            + escHtml(res.message || j.errorMessage || '') + '</div><pre class="log-viewer log-160">' + escHtml(j.consoleLog || '') + '</pre>';
        return Object.assign({ success: ok }, res);
    }



    const domainRegex = /^[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?(\.[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?)+$/;
    document.getElementById('domain').addEventListener('input', function() {
        if (domainRegex.test(this.value)) { this.classList.remove('is-invalid'); }
        else { this.classList.add('is-invalid'); }
        scheduleParentCheck(this.value);
    });

    // ===== Subdomain detection + certificate prefill from the parent domain =====
    let parentCheckTimer = null;
    let parentCerts = null;
    // The parent site whose private key the server copies: the key never comes to the page (28/11/2026).
    let parentKeyFrom = '';
    function forgetParentKey() {
        if (!parentKeyFrom) return;
        parentKeyFrom = '';
        const key = document.getElementById('certificateKey');
        key.disabled = false;
        key.removeAttribute('aria-describedby');
        sourceChanged();
        document.getElementById('certificateKeyParent').classList.add('d-none');
        const btn = document.getElementById('useParentCertsBtn');
        btn.disabled = false;
        btn.classList.remove('btn-success');
        btn.classList.add('btn-primary');
    }
    function scheduleParentCheck(domain) {
        clearTimeout(parentCheckTimer);
        forgetParentKey();
        const banner = document.getElementById('subdomainBanner');
        // At least 3 labels are needed to be a subdomain (sub.domain.tld)
        if (!domainRegex.test(domain) || domain.split('.').length < 3) {
            banner.classList.add('d-none');
            parentCerts = null;
            return;
        }
        parentCheckTimer = setTimeout(() => checkParentCerts(domain), 500);
    }

    let cfInfo = null;
    function checkParentCerts(domain) {
        panelAnswer(fetch('/vhost_parent_certs?domain=' + encodeURIComponent(domain)))
            .then(data => {
                const banner = document.getElementById('subdomainBanner');
                if (data && data.found) {
                    parentCerts = data;
                    document.getElementById('subdomainParent').textContent = data.parentDomain;
                    document.getElementById('subdomainParent2').textContent = data.parentDomain;
                    banner.classList.remove('d-none');
                } else {
                    parentCerts = null;
                    banner.classList.add('d-none');
                }
                renderCfBanner(data && data.cloudflare ? data.cloudflare : null);
                chooseSourceForZone(data && data.cloudflare ? data.cloudflare : null);
            })
            .catch(() => {
                document.getElementById('subdomainBanner').classList.add('d-none');
                renderCfBanner(null);
            });
    }

    function renderCfBanner(cf) {
        const banner = document.getElementById('cfDnsBanner');
        // Cloudflare that could not be asked is said, never drawn as a domain that is not there (MAIL-PARITY.md stage 6).
        const unknown = document.getElementById('cfUnknownBanner');
        if (cf && !cf.managed && typeof cf.unknown === 'string') {
            document.getElementById('cfUnknownText').textContent = t('vhostAdd.cfUnknown', { why: cf.unknown });
            unknown.classList.remove('d-none');
        } else unknown.classList.add('d-none');
        if (!cf || !cf.managed) { cfInfo = null; banner.classList.add('d-none'); return; }
        cfInfo = cf;
        document.getElementById('cfAccLabel').textContent = cf.accountLabel || '';
        document.getElementById('cfZoneName').textContent = cf.zoneName || '';
        // Every address record of the parent (A and AAAA, or its CNAME): the subdomain gets them all.
        const recs = cf.parentRecords || [];
        const sameIpChk = document.getElementById('cfSameIp');
        if (recs.length) {
            document.getElementById('cfParentIp').textContent = recs.map(r => r.type + ' ' + r.content).join(', ');
            document.getElementById('cfProxyNote').textContent = t(recs.every(r => r.proxied) ? 'vhostAdd.cfInheritProxied'
                : recs.every(r => !r.proxied) ? 'vhostAdd.cfInheritDnsOnly' : 'vhostAdd.cfInheritEach');
            sameIpChk.checked = true; sameIpChk.disabled = false;
            document.getElementById('cfCustomIpWrap').classList.add('d-none');
        } else {
            // No record on the parent, or its records not read: a manual IP is needed, and which of the two is said.
            document.getElementById('cfParentIp').textContent = t(cf.parentNotRead ? 'vhostAdd.cfParentNotRead' : 'vhostAdd.cfNoParentRecord');
            document.getElementById('cfProxyNote').textContent = t(cf.parentNotRead ? 'vhostAdd.cfParentNotReadHint' : 'vhostAdd.cfNoParentHint');
            sameIpChk.checked = false; sameIpChk.disabled = true;
            document.getElementById('cfCustomIpWrap').classList.remove('d-none');
        }
        // record already existing for the subdomain
        const existsWarn = document.getElementById('cfExistsWarn');
        const autoChk = document.getElementById('cfAutoDns');
        if (cf.alreadyExists) {
            existsWarn.classList.remove('d-none');
            autoChk.checked = false;
        } else {
            existsWarn.classList.add('d-none');
            autoChk.checked = true;
        }
        cfToggleAuto();
        banner.classList.remove('d-none');
    }

    function cfToggleAuto() {
        const on = document.getElementById('cfAutoDns').checked;
        document.getElementById('cfDnsOptions').style.display = on ? '' : 'none';
    }
    function cfToggleSameIp() {
        const same = document.getElementById('cfSameIp').checked;
        document.getElementById('cfCustomIpWrap').classList.toggle('d-none', same);
    }

    document.getElementById('useParentCertsBtn').addEventListener('click', function() {
        if (!parentCerts) return;
        document.getElementById('certificate').value = parentCerts.certificate || '';
        // The parent's private key stays on the server, which copies it into the new site.
        const key = document.getElementById('certificateKey');
        key.value = '';
        key.required = false;
        key.disabled = true;
        key.setAttribute('aria-describedby', 'certificateKeyParent');
        document.getElementById('certificateKeyParent').classList.remove('d-none');
        parentKeyFrom = parentCerts.parentDomain;
        document.getElementById('caCertificate').value = parentCerts.caCertificate || '';
        // The parent's certificate is a certificate given: that source.
        document.getElementById('sourcePaste').checked = true;
        sourceChosen = true;
        sourceChanged();
        this.innerHTML = '<i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('vhostAdd.parentCertsIn', { domain: parentCerts.parentDomain }));
        this.classList.remove('btn-primary');
        this.classList.add('btn-success');
        this.disabled = true;
    });
    document.getElementById('createVirtualHostForm').addEventListener('submit', async function(e) {
        e.preventDefault();
        // As typed: the server refuses what is not a name, never cleans it (rule r4).
        const domain = document.getElementById('domain').value;
        const aliases = document.getElementById('aliases').value;
        if (!domainRegex.test(domain)) { document.getElementById('domain').classList.add('is-invalid'); return; }
        const le = letsEncrypt();
        const payload = {
            domain: domain,
            aliases: aliases,
            source: le ? 'letsencrypt' : 'certificate',
            phpChoice: document.getElementById('phpChoice').value
        };
        if (!le) {
            payload.certificate = document.getElementById('certificate').value;
            payload.certificateKey = parentKeyFrom ? '' : document.getElementById('certificateKey').value;
            payload.caCertificate = document.getElementById('caCertificate').value;
            if (parentKeyFrom) payload.parentKeyFrom = parentKeyFrom;
        }
        // Cloudflare auto-DNS (only if the domain is managed and the checkbox is ticked)
        const autoChk = document.getElementById('cfAutoDns');
        if (cfInfo && cfInfo.managed && autoChk && autoChk.checked) {
            payload.cfAutoDns = true;
            payload.cfAccountId = cfInfo.accountId;
            payload.cfSameIp = document.getElementById('cfSameIp').checked;
            payload.cfCustomContent = document.getElementById('cfCustomContent').value;
        }
        const submit = this.querySelector('button[type="submit"]');
        const out = document.getElementById('makeStatus');
        submit.disabled = true;
        const start = await panelAnswer(panelPost('/insert_vhost', payload));
        const end = await followJob('/insert_vhost', start, out, 'vhostAdd.making');
        submit.disabled = false;
        if (end && end.success) {
            // The outcome stays on the page, with the way to the site and to the list.
            const links = document.createElement('p');
            links.className = 'mb-0';
            const site = document.createElement('a');
            site.href = '/mod_vhost?vhostname=' + encodeURIComponent(end.site || domain);
            site.className = 'btn btn-primary me-2';
            site.textContent = t('vhostAdd.openSite');
            const list = document.createElement('a');
            list.href = '/virtualhosts';
            list.className = 'btn btn-outline-secondary';
            list.textContent = t('vhostAdd.toList');
            links.append(site, list);
            if (end.cfDnsMessage) {
                const cf = document.createElement('p');
                cf.className = 'small';
                cf.textContent = end.cfDnsMessage;
                out.append(cf);
            }
            out.append(links);
            submit.disabled = true;
            site.focus();
        }
    });
    loadForm();
