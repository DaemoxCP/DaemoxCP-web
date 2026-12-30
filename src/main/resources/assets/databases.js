/* What the database pages share (CLASS-SPLIT.md, stage 2). */

/*
 * The item of a database menu (SQL import, SQL export, emptying a database, Kafka): name, user and description go in
 * as text. Before, every page wrote it with innerHTML, and the description, which the server did not check at
 * creation, could carry HTML.
 */
function databaseOption(u, value) {
    let label = u.database + ' (' + u.username + ')';
    if (u.description && u.description.trim() !== '') label += ' - ' + u.description;
    const option = new Option(label, value === undefined ? u.database : value);
    option.dataset.username = u.username || '';
    return option;
}

/*
 * The panel's sites in a "used by" select (MYSQL-ACCOUNT-CERTS.md stage 2): "no site" first, then each site as text,
 * the account's own chosen. A list that could not be read is said, and only "no site" is offered: never a guessed list.
 */
function databaseSiteOptions(select, current) {
    return panelAnswer(fetch('/mysql_user_site')).then(d => {
        select.replaceChildren(new Option(t('dbSite.none'), ''));
        if (d.success !== true || !Array.isArray(d.sites)) {
            panelSay('warning', panelError(d, t('dbSite.listError')));
            return false;
        }
        d.sites.filter(s => typeof s === 'string').forEach(s => select.appendChild(new Option(s, s)));
        select.value = current && d.sites.includes(current) ? current : '';
        return true;
    });
}

/*
 * A new password for a MySQL user, from the browser's cryptographic generator: 20 characters of 68. Math.random is
 * not enough for a password (the page of a new database used it until 28/11/2026).
 */
function databasePassword() {
    const charset = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!@?&%=';
    const rnd = new Uint32Array(20);
    crypto.getRandomValues(rnd);
    return Array.from(rnd, n => charset[n % charset.length]).join('');
}

/*
 * The field of a new password (Pages.newPassword): shown or hidden, generated and then shown, copied. After the saving
 * the card says the account and its password (Pages.newPasswordSaved); later, "Reveal" in the databases list does.
 */
function newPasswordVisible(input, visible) {
    const button = document.querySelector('[data-action="newPasswordShow"][data-field="' + input.id + '"]');
    input.type = visible ? 'text' : 'password';
    button.setAttribute('aria-pressed', visible ? 'true' : 'false');
    button.firstElementChild.className = visible ? 'fas fa-eye-slash' : 'fas fa-eye';
}

function newPasswordGenerate(input) {
    input.value = databasePassword();
    newPasswordVisible(input, true);
}

// Copied by the browser; where it does not let the panel, what there is to copy is left selected and said.
async function newPasswordCopied(text, said, select) {
    try {
        await navigator.clipboard.writeText(text);
        panelSay('success', said);
    } catch (e) {
        select();
        panelSay('warning', t('newPassword.notCopied'));
    }
}

// What was done is said in the card, not in a notice: on a phone a notice covers the password.
function newPasswordSaid(form, done, database, user, password) {
    const card = document.getElementById('newPasswordSaved');
    document.getElementById('savedDone').textContent = done;
    document.getElementById('savedDatabase').textContent = database;
    document.getElementById('savedUser').textContent = user;
    document.getElementById('savedPassword').textContent = password;
    form.reset();
    form.hidden = true;
    card.hidden = false;
    card.scrollIntoView({ block: 'center', behavior: panelScrollBehavior() });
    card.focus();
}

panelActions({
    newPasswordShow: (event, button) => {
        const input = document.getElementById(button.dataset.field);
        newPasswordVisible(input, input.type === 'password');
    },
    newPasswordGenerate: (event, button) => newPasswordGenerate(document.getElementById(button.dataset.field)),
    newPasswordCopy: (event, button) => {
        const input = document.getElementById(button.dataset.field);
        if (!input.value) { panelSay('warning', t('newPassword.empty')); input.focus(); return; }
        newPasswordCopied(input.value, t('newPassword.copied'), () => { newPasswordVisible(input, true); input.select(); });
    },
    newPasswordCopyAll: () => {
        const value = id => document.getElementById(id).textContent;
        newPasswordCopied(t('dbList.col.database') + ': ' + value('savedDatabase') + '\n' + t('dbAdd.username') + ': ' + value('savedUser') + '\n'
            + t('dbList.col.password') + ': ' + value('savedPassword') + '\n', t('newPassword.saved.copied'),
            () => window.getSelection().selectAllChildren(document.getElementById('savedPassword')));
    }
});
