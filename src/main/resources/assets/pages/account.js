/* The account page: the passkeys and the sign-in email (each change confirmed with a code or the passkey). */

const el = id => document.getElementById(id);

    // The session's token in the X-CSRF-Token header (panelPost), the answer read by its status (panelAnswer)
    function postJson(url, body) {
        return panelAnswer(panelPost(url, body));
    }

    if (new URLSearchParams(location.search).get('setup') === 'passkey') el('setupNotice').classList.remove('d-none');

    // Name, email and passkeys: all as text, never HTML
    function loadAccount() {
        panelAnswer(fetch('/api/account', { credentials: 'same-origin' })).then(d => {
            if (panelRefused(d, el('passkeysList'))) return;
            el('currentEmail').textContent = d.email || t('account.email.none');
            el('passkeysUnavailable').classList.toggle('d-none', d.passkeysAvailable);
            el('btnAddPasskey').disabled = !d.passkeysAvailable;
            const list = el('passkeysList');
            list.replaceChildren();
            if (!d.passkeys.length) {
                const p = document.createElement('p');
                p.className = 'text-muted';
                p.textContent = t('account.passkey.none');
                list.appendChild(p);
                return;
            }
            d.passkeys.forEach(pk => {
                const row = document.createElement('div');
                row.className = 'passkey-item';
                const meta = document.createElement('div');
                meta.className = 'meta';
                const name = document.createElement('strong');
                name.textContent = pk.name || t('account.passkey.unnamed');
                const info = document.createElement('small');
                info.className = 'd-block text-muted';
                info.textContent = t('account.passkey.created', { date: panelDate(pk.created_at) })
                    + (pk.last_used_at ? ' - ' + t('account.passkey.lastUsed', { date: panelDateTime(pk.last_used_at) }) : '');
                // The address it was made for: it works only there (the panel of before did not record it)
                const where = document.createElement('small');
                where.className = 'd-block text-muted';
                where.textContent = pk.rp_id ? t('account.passkey.for', { address: pk.rp_id }) : t('account.passkey.forBefore');
                meta.append(name, info, where);
                const del = document.createElement('button');
                del.type = 'button';
                del.className = 'btn btn-sm btn-outline-danger';
                del.setAttribute('aria-label', t('account.passkey.delete', { name: name.textContent }));
                del.innerHTML = '<i class="fas fa-trash" aria-hidden="true"></i>';
                del.addEventListener('click', () => deletePasskey(pk.id, name.textContent));
                row.append(meta, del);
                list.appendChild(row);
            });
        });
    }

    // New passkey: the server prepares the request, the device creates the key, the server verifies it
    el('btnAddPasskey').addEventListener('click', () => {
        el('passkeyName').value = '';
        el('passkeyError').classList.add('d-none');
        el('passkeyProgress').classList.add('d-none');
        el('passkeyInstructions').classList.remove('d-none');
        el('registerPasskeyBtn').disabled = false;
        new bootstrap.Modal(el('addPasskeyModal')).show();
    });
    el('registerPasskeyBtn').addEventListener('click', async () => {
        // Exactly as typed (rule r4): nothing typed is "Passkey", a space at an edge is refused, never taken away; the
        // field's own rule (profile passkey_name, panelFits)
        const name = el('passkeyName').value || 'Passkey';
        const fail = msg => { el('passkeyProgress').classList.add('d-none'); el('passkeyInstructions').classList.remove('d-none');
            el('registerPasskeyBtn').disabled = false; el('passkeyError').textContent = msg; el('passkeyError').classList.remove('d-none'); };
        if (el('passkeyName').value && !panelFits(el('passkeyName'))) { fail(t('account.passkey.nameHint')); return; }
        if (!window.PublicKeyCredential || !navigator.credentials) { fail(t('login.passkey.unsupported')); return; }
        el('passkeyError').classList.add('d-none');
        el('passkeyInstructions').classList.add('d-none');
        el('passkeyProgress').classList.remove('d-none');
        el('registerPasskeyBtn').disabled = true;
        try {
            const o = await postJson('/api/passkeys/register-options', {});
            if (!o.success) { fail(o.error || t('common.unknown')); return; }
            let cred;
            try { cred = await navigator.credentials.create(webauthnCreateOptions(o.options)); }
            catch (err) { fail(err && err.name === 'NotAllowedError' ? t('login.cancelled') : t('common.error', { message: err.message })); return; }
            const r = await postJson('/api/passkeys/register', { request: o.request, credential: webauthnCredentialJson(cred), name: name });
            if (!r.success) { fail(r.error || t('common.unknown')); return; }
            bootstrap.Modal.getInstance(el('addPasskeyModal')).hide();
            el('setupNotice').classList.add('d-none');
            loadAccount();
        } catch (err) {
            fail(t('login.connectionError'));
        }
    });

    async function deletePasskey(id, name) {
        if (!await panelConfirmDanger(t('account.passkey.confirmDelete', { name: name }))) return;
        const r = await postJson('/api/passkeys/delete', { id: id });
        if (r.success) loadAccount(); else panelSay('danger', t('common.error', { message: r.error || t('common.unknown') }));
    }

    // Login email: it changes only when the code sent to the new address comes back
    function emailStatus(msg, ok) { el('emailStatus').textContent = msg; el('emailStatus').className = 'small mt-2 ' + (ok ? 'text-success' : 'text-danger'); }
    el('emailForm').addEventListener('submit', async e => {
        e.preventDefault();
        const email = el('newEmail').value;
        if (!panelFits(el('newEmail'))) { emailStatus(t('login.email.invalid'), false); return; }
        el('btnEmailCode').disabled = true;
        const r = await postJson('/api/account/email/request', { email: email });
        el('btnEmailCode').disabled = false;
        if (!r.success) { emailStatus(r.error || t('common.unknown'), false); return; }
        emailStatus(r.message, true);
        el('emailConfirmForm').classList.remove('d-none');
        el('emailCode').focus();
    });
    el('emailCode').addEventListener('input', function() { this.value = this.value.replace(/[^0-9]/g, ''); });
    el('emailConfirmForm').addEventListener('submit', async e => {
        e.preventDefault();
        const code = el('emailCode').value;
        if (!/^[0-9]{6}$/.test(code)) { emailStatus(t('login.code.enterValid'), false); return; }
        el('btnEmailConfirm').disabled = true;
        const r = await postJson('/api/account/email/confirm', { code: code });
        el('btnEmailConfirm').disabled = false;
        if (!r.success) { emailStatus(r.error || t('common.unknown'), false); return; }
        emailStatus(t('account.email.changed'), true);
        el('emailConfirmForm').classList.add('d-none');
        el('newEmail').value = '';
        el('emailCode').value = '';
        loadAccount();
    });

    loadAccount();
