// The installation looked at from beginning to end (Server page): the server's own list (InstallCheck), one line for each
// thing, with what to do under what is not right. The same list the terminal gives with --check. The same in DaemoxCP Mail.

const CHECK_COLOURS = { ok: 'bg-success', look: 'bg-warning text-dark', wrong: 'bg-danger' };
// Every text by its whole key: the language test reads the keys of the scripts as they are written.
function checkStateName(state) {
    return ({ ok: t('installCheck.state.ok'), look: t('installCheck.state.look'), wrong: t('installCheck.state.wrong') })[state]
        || t('installCheck.state.unknown');
}

// What a stranger gets, or one thing looked at: a notice with its text and what to do (also "Who can open this panel").
function checkNotice(state, text, fix) {
    const kind = { ok: 'success', look: 'warning', wrong: 'danger' }[state] || 'secondary';
    const box = panelEl('div', 'alert alert-' + kind + ' mb-3');
    const first = panelEl('p', fix ? 'mb-1 fw-semibold' : 'mb-0 fw-semibold');
    panelIconText(first, { ok: 'fa-circle-check', look: 'fa-triangle-exclamation', wrong: 'fa-circle-xmark' }[state] || 'fa-circle-question', text);
    box.append(first);
    if (fix) box.append(panelEl('p', 'mb-0', fix));
    return box;
}

function checkItem(item) {
    const li = panelEl('li', 'list-group-item d-flex flex-wrap flex-sm-nowrap gap-2');
    const mark = panelEl('div', 'install-check-mark');
    mark.append(panelEl('span', 'badge ' + (CHECK_COLOURS[item.state] || 'bg-secondary'), checkStateName(item.state)));
    const body = panelEl('div', 'install-check-body flex-grow-1 text-break');
    const line = panelEl('p', 'mb-0');
    line.append(panelEl('strong', '', item.title), document.createTextNode(': ' + item.text));
    body.append(line);
    if (item.fix && item.state !== 'ok') {
        const fix = panelEl('p', 'mb-0 mt-1 small');
        fix.append(panelEl('strong', '', t('installCheck.fix')), document.createTextNode(' ' + item.fix));
        body.append(fix);
    }
    li.append(mark, body);
    return li;
}

async function installCheck() {
    const box = document.getElementById('install-check-summary'), under = document.getElementById('install-check-list');
    if (!box) return;
    const wait = panelEl('p', 'mb-0');
    const spin = panelEl('i', 'fas fa-spinner fa-spin me-1');
    spin.setAttribute('aria-hidden', 'true');
    wait.append(spin, document.createTextNode(t('installCheck.reading')));
    box.replaceChildren(wait);
    under.replaceChildren();
    const r = await sysApi('install_check');
    if (panelRefused(r, box)) return;
    const list = panelEl('ul', 'list-group list-group-flush');
    list.setAttribute('aria-label', t('installCheck.title'));
    r.items.forEach(i => list.append(checkItem(i)));
    // Only the summary is read aloud by itself; the list is there to be gone through.
    box.replaceChildren(checkNotice(r.wrong ? 'wrong' : r.look ? 'look' : 'ok', r.summary, ''));
    under.replaceChildren(list);
}

panelActions({ installCheck: function () { installCheck(); } });
