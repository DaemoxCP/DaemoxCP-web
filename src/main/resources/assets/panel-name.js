// The panel's name (Server page): the one it has and, when the page was opened with another one that works because a passkey was
// made for it, a button that makes that one the panel's. The name comes from the address of the page, never from a field.

function panelNameDraw(r) {
    const other = document.getElementById('name-other');
    document.getElementById('name-now').textContent = t('panelName.now', { name: r.name });
    other.replaceChildren();
    if (!r.other) return;
    const box = panelEl('div', 'alert alert-warning mb-0'), text = panelEl('p', 'mb-2');
    panelIconText(text, 'fa-triangle-exclamation', t('panelName.openedAs', { other: r.other, name: r.name }));
    const button = panelEl('button', 'btn btn-primary');
    button.type = 'button';
    button.id = 'name-change';
    button.dataset.action = 'panelNameChange';
    panelIconText(button, 'fa-check', t('panelName.use', { other: r.other }));
    box.append(text, panelEl('p', 'mb-3', t(r.oldStays ? 'panelName.oldStays' : 'panelName.oldCloses', { name: r.name })), button);
    other.replaceChildren(box);
}

async function panelNameLoad() {
    const now = document.getElementById('name-now');
    if (!now) return;
    const r = await sysApi('panel_name_status');
    if (!panelRefused(r, now)) panelNameDraw(r);
}

async function panelNameChange() {
    const box = document.getElementById('name-result'), button = document.getElementById('name-change');
    box.replaceChildren();
    if (button) button.disabled = true;
    const r = await sysApi('panel_name');
    if (button) button.disabled = false;
    if (panelRefused(r, box)) return;
    panelNameDraw(r);
    const done = panelEl('div', 'alert alert-success mb-0 mt-3'), text = panelEl('p', 'mb-0');
    panelIconText(text, 'fa-circle-check', t('panelName.done', { name: r.name }));
    done.append(text);
    box.replaceChildren(done);
}

document.addEventListener('DOMContentLoaded', panelNameLoad);

panelActions({ panelNameChange: function () { panelNameChange(); } });
