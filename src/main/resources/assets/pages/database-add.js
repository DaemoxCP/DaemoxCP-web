


    function randomSuffix() { return Math.random().toString(36).substring(2, 9); }
    function regenerateDbName() { document.getElementById('databaseName').value = 'db_' + randomSuffix(); }
    function regenerateUsername() { document.getElementById('username').value = 'user_' + randomSuffix(); }
    panelActions({ regenerateDbName: regenerateDbName, regenerateUsername: regenerateUsername });
    document.getElementById('generatePassword').addEventListener('click', () => { document.getElementById('password').value = databasePassword(); });
    document.getElementById('createMySQLForm').addEventListener('submit', function(e) {
        e.preventDefault();
        panelPost('/insert_mysql_user_db', {
            databaseName: document.getElementById('databaseName').value,
            username: document.getElementById('username').value,
            password: document.getElementById('password').value,
            description: document.getElementById('description').value,
            site: document.getElementById('site').value,
            remote: document.getElementById('whereOpen').checked
        })
        .then(r => r.json())
        .then(data => {
            if (data.success) { panelSayNext('success', t('dbAdd.created')); window.location.href = '/list_mysql_user_db'; }
            else { panelSay('danger', t('common.error', { message: panelError(data, t('common.unknown')) })); }
        })
        .catch(() => panelSay('danger', t('common.error', { message: t('common.unknown') })));
    });
    window.addEventListener('load', () => {
        regenerateDbName();
        regenerateUsername();
        document.getElementById('password').value = databasePassword();
        databaseSiteOptions(document.getElementById('site'), '');
    });
