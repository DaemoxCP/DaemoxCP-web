// What the system pages (Home, Updates, Server, Settings) share: the calls to /system_api, in the pages' shape
// (PAGES-SHAPE.md): the session's token in the X-CSRF-Token header (panelPost reads it from the page's field), never in
// the body; an answer that is not a 2xx comes back as {success: false, status, error} (panelAnswer).

// ---------- Package protection and updates ----------
let sysBusy = false;

// Actions on pkg touch the network and last tens of seconds, keeping an HTTP thread
// of the panel busy: two clicks or two tabs are enough to saturate it. The guard is HERE, in one
// single place, instead of inside every function: it cannot get unbalanced and none gets forgotten.
const SYS_SLOW = ['packages_status', 'packages_lock', 'updates_status',
                  'remove_leftover', 'package_preflight',
                  'mysql84_preflight', 'mysql84_backups', 'mysql84_backup_delete'];

// The server runs one slow read at a time for each session and refuses another while it runs (SlowReads, security
// review 01/12/2026, F58). The page queues its own instead: a click on "Check now" while the jails' rows are still being
// read waits for them and is answered, never refused. The list is SlowReads.ACTIONS (SlowReadsTest compares them).
const SYS_SLOW_READS = ['updates_status', 'package_preflight',
                        'jails_updates_status', 'panel_release_check', 'os_preflight', 'mysql84_preflight',
                        'install_check', 'panel_door_check'];
let sysSlowReadQueue = Promise.resolve();

function sysLock(on) {
    sysBusy = on;
    ['pkg-result', 'upd-result', 'my84-result'].forEach(id => {
        const el = document.getElementById(id);
        if (!el) return;
        el.style.opacity = on ? '0.6' : '1';
        const card = el.closest('.card');
        if (card) card.querySelectorAll('button').forEach(b => b.disabled = on);
    });
}

async function sysApi(action, extra) {
    // A page's own read (panelRepeat, panelLater) keeps its mark when asked, before the queue: it leaves after an await,
    // and the mark lasts only while the task runs (panel.js). An administrator's read queued behind it stays theirs.
    const now = panelKeepMark(sysApiNow);
    if (SYS_SLOW_READS.indexOf(action) < 0) return now(action, extra);
    const turn = sysSlowReadQueue.then(() => now(action, extra));
    sysSlowReadQueue = turn.catch(() => {});
    return turn;
}

async function sysApiNow(action, extra) {
    const slow = SYS_SLOW.indexOf(action) >= 0;
    if (slow) {
        if (sysBusy) return { success: false, error: t('sysPage.busy') };
        sysLock(true);
    }
    try {
        return await panelAnswer(panelPost('/system_api', Object.assign({ action: action }, extra || {})));
    } finally {
        if (slow) sysLock(false);
    }
}

// Where the package catalog stood when the server read it (CatalogRefresh: "refreshed", "running", "busy", "failed"):
// nothing when it was refreshed, otherwise a notice that what follows comes from the previous catalog. The Updates
// page's reads and each PHP jail's row say it the same way.
function sysCatalogNote(word) {
    if (!word || word === 'refreshed') return '';
    const key = word === 'running' ? 'sysPage.catalog.running' : word === 'busy' ? 'sysPage.catalog.busy' : 'sysPage.catalog.failed';
    return '<div class="alert alert-' + (word === 'failed' ? 'warning' : 'info') + ' py-2 small mb-2" role="status">'
        + '<i class="fas fa-circle-info me-1" aria-hidden="true"></i>' + escHtml(t(key)) + '</div>';
}

