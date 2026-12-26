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
    const saved = {
        username: document.getElementById('username').value,
        database: document.getElementById('database').value,
        newPassword: document.getElementById('newPassword').value
    };
    panelPost('/change_mysql_user', saved)
    .then(r => r.json())
    .then(data => {
        if (data.success) { newPasswordSaid(this, t('dbPassword.changed'), saved.database, saved.username, saved.newPassword); }
        else { panelSay('danger', t('common.error', { message: panelError(data, t('common.unknown')) })); }
    })
    .catch(() => panelSay('danger', t('common.error', { message: t('common.unknown') })));
});
fetchUserData();
