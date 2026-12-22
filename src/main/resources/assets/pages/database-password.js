function generatePassword() {
    document.getElementById('newPassword').value = databasePassword();
}
panelActions({ generatePassword: generatePassword });
function fetchUserData() {
    const params = new URLSearchParams(window.location.search);
    const username = params.get('user');
    const database = params.get('db');
    panelList(fetch('/get_mysql_user_db_list')).then(data => {
        if (panelRefused(data)) return;
        const user = data.find(i => i.user === username && i.database === database);
        if (user) {
            document.getElementById('username').value = user.user;
            document.getElementById('database').value = user.database;
        }
    });
}
document.getElementById('changePasswordForm').addEventListener('submit', function(e) {
    e.preventDefault();
    panelPost('/change_mysql_user', {
        username: document.getElementById('username').value,
        database: document.getElementById('database').value,
        newPassword: document.getElementById('newPassword').value
    })
    .then(r => r.json())
    .then(data => {
        if (data.success) { panelSayNext('success', t('dbPassword.changed')); window.location.href = '/list_mysql_user_db'; }
        else { panelSay('danger', t('common.error', { message: panelError(data, t('common.unknown')) })); }
    })
    .catch(() => panelSay('danger', t('common.error', { message: t('common.unknown') })));
});
fetchUserData();
