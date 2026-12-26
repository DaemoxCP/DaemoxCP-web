


    function randomSuffix() { return Math.random().toString(36).substring(2, 9); }
    function regenerateDbName() { document.getElementById('databaseName').value = 'db_' + randomSuffix(); }
    function regenerateUsername() { document.getElementById('username').value = 'user_' + randomSuffix(); }
    panelActions({ regenerateDbName: regenerateDbName, regenerateUsername: regenerateUsername });
    document.getElementById('createMySQLForm').addEventListener('submit', function(e) {
        e.preventDefault();
        const saved = {
            databaseName: document.getElementById('databaseName').value,
            username: document.getElementById('username').value,
            password: document.getElementById('password').value,
            description: document.getElementById('description').value,
            site: document.getElementById('site').value,
            remote: document.getElementById('whereOpen').checked
        };
        panelPost('/insert_mysql_user_db', saved)
        .then(r => r.json())
        .then(data => {
            if (data.success) { newPasswordSaid(this, t('dbAdd.created'), saved.databaseName, saved.username, saved.password); }
            else { panelSay('danger', t('common.error', { message: panelError(data, t('common.unknown')) })); }
        })
        .catch(() => panelSay('danger', t('common.error', { message: t('common.unknown') })));
    });
    window.addEventListener('load', () => {
        regenerateDbName();
        regenerateUsername();
        newPasswordGenerate(document.getElementById('password'));
        databaseSiteOptions(document.getElementById('site'), '');
    });
