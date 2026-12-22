let admList = [];

// The role name in the page's language; the code stays the server's.
function admRole(role) {
    return ({ superadmin: t('role.superadmin'), admin: t('role.admin'), operator: t('role.operator'), viewer: t('role.viewer') })[role] || role;
}
// Dates arrive in UTC (ISO with the Z): they are shown in the viewer's time zone.
function admDate(iso) {
    if (!iso) return '';
    return isNaN(new Date(iso)) ? '' : panelDateTime(iso);
}
function admMessage(kind, text) {
    document.getElementById('admMsg').innerHTML = text
        ? '<div class="alert alert-' + kind + ' py-2">' + escHtml(text) + '</div>' : '';
}

async function admLoad() {
    const tbody = document.getElementById('adminsBody');
    const d = await panelAnswer(fetch('/api/admins', { credentials: 'same-origin' }));
    if (panelRefused(d, tbody)) return;
    admList = d.admins || [];
    if (!admList.length) {
        tbody.innerHTML = '<tr><td colspan="7" class="text-center text-muted">' + escHtml(t('adminsPage.none')) + '</td></tr>';
        return;
    }
    // Names and emails come from the database: everything goes through escHtml, and the buttons carry only the id.
    tbody.innerHTML = admList.map(a => {
        const self = a.is_current;
        return '<tr>'
            + '<td><i class="fas fa-user me-1" aria-hidden="true"></i>' + escHtml(a.username)
            + (self ? ' <span class="badge text-bg-info ms-1"><i class="fas fa-user me-1" aria-hidden="true"></i>' + escHtml(t('adminsPage.you')) + '</span>' : '') + '</td>'
            + '<td><span class="badge role-badge role-' + escHtml(a.role) + '">' + escHtml(admRole(a.role)) + '</span></td>'
            + '<td class="small">' + (a.email ? escHtml(a.email) : '<span class="text-warning">' + escHtml(t('adminsPage.noEmail')) + '</span>') + '</td>'
            + '<td class="small">' + escHtml(shownCount(a.passkeys)) + '</td>'
            + '<td class="small">' + escHtml(admDate(a.last_login) || t('adminsPage.never')) + '</td>'
            + '<td class="small">' + escHtml(admDate(a.created_at)) + '</td>'
            + '<td class="text-nowrap">'
            + '<button type="button" class="btn btn-sm btn-outline-primary me-1" data-edit="' + Number(a.id) + '"'
            + ' title="' + escHtml(t('adminsPage.editOne', { name: a.username })) + '" aria-label="' + escHtml(t('adminsPage.editOne', { name: a.username })) + '"'
            + (self ? ' disabled' : '') + '><i class="fas fa-pen" aria-hidden="true"></i></button>'
            + '<button type="button" class="btn btn-sm btn-outline-danger" data-delete="' + Number(a.id) + '"'
            + ' title="' + escHtml(t('adminsPage.deleteOne', { name: a.username })) + '" aria-label="' + escHtml(t('adminsPage.deleteOne', { name: a.username })) + '"'
            + (self ? ' disabled' : '') + '><i class="fas fa-trash" aria-hidden="true"></i></button>'
            + '</td></tr>';
    }).join('');
}

// The session's token in the X-CSRF-Token header (panelPost), the answer read by its status (panelAnswer)
function admPost(body) {
    return panelAnswer(panelPost('/api/admins', body));
}
function admShowError(id, text) {
    const el = document.getElementById(id);
    el.textContent = text || '';
    el.classList.toggle('d-none', !text);
}

document.getElementById('addAdminForm').addEventListener('submit', async function (e) {
    e.preventDefault();
    // Exactly as typed (rule r4): a space at an edge is refused, never taken away; each field's own rule (panelFits)
    const username = document.getElementById('newUsername').value;
    const email = document.getElementById('newEmail').value;
    const role = document.getElementById('newRole').value;
    if (!panelFits(document.getElementById('newUsername'))) { admShowError('addAdminError', t('adminsPage.usernameHint')); return; }
    if (!panelFits(document.getElementById('newEmail'))) { admShowError('addAdminError', t('adminsPage.emailInvalid')); return; }
    const d = await admPost({ action: 'create', username: username, email: email, role: role });
    if (!d.success) { admShowError('addAdminError', d.error || t('adminsPage.failed')); return; }
    admShowError('addAdminError', '');
    bootstrap.Modal.getOrCreateInstance(document.getElementById('addAdminModal')).hide();
    this.reset();
    admMessage('success', t('adminsPage.createdOk', { name: username }));
    admLoad();
});

document.getElementById('adminsBody').addEventListener('click', async function (e) {
    const edit = e.target.closest('[data-edit]');
    const del = e.target.closest('[data-delete]');
    if (edit) {
        const a = admList.find(x => x.id === Number(edit.dataset.edit));
        if (!a) return;
        document.getElementById('editAdminId').value = a.id;
        document.getElementById('editUsername').value = a.username;
        document.getElementById('editEmail').value = a.email || '';
        document.getElementById('editRole').value = a.role;
        admShowError('editAdminError', '');
        bootstrap.Modal.getOrCreateInstance(document.getElementById('editAdminModal')).show();
    } else if (del) {
        const a = admList.find(x => x.id === Number(del.dataset.delete));
        if (!a || !await panelConfirmDanger(t('adminsPage.confirmDelete', { name: a.username }))) return;
        const d = await admPost({ action: 'delete', id: a.id });
        if (d.success) { admMessage('success', t('adminsPage.deletedOk', { name: a.username })); admLoad(); }
        else admMessage('danger', d.error || t('adminsPage.failed'));
    }
});

document.getElementById('editAdminForm').addEventListener('submit', async function (e) {
    e.preventDefault();
    const id = Number(document.getElementById('editAdminId').value);
    const email = document.getElementById('editEmail').value;
    const role = document.getElementById('editRole').value;
    if (email && !panelFits(document.getElementById('editEmail'))) { admShowError('editAdminError', t('adminsPage.emailInvalid')); return; }
    const d = await admPost({ action: 'update', id: id, email: email, role: role });
    if (!d.success) { admShowError('editAdminError', d.error || t('adminsPage.failed')); return; }
    bootstrap.Modal.getOrCreateInstance(document.getElementById('editAdminModal')).hide();
    admMessage('success', t('adminsPage.savedOk'));
    admLoad();
});

admLoad();
