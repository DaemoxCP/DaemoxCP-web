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
