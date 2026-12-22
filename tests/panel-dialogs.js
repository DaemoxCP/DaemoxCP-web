// The panel's windows (Layout.DIALOGS) answered in the browser tests, as page.on('dialog') answered the browser's.
//
// Since 24/11/2026 the pages ask with panelConfirm, panelConfirmDanger and panelPrompt (#panelAskModal) and tell
// with panelSay (#panelNotices): the browser's confirm(), prompt() and alert() are gone, and a test that waits for
// them waits forever. Here every question is passed to answer({ type, message }) once the window is fully open,
// and its reply clicks the button that goes ahead ({ accept: true }, with value for a field) or Cancel. Every notice
// is passed to answer({ type: 'notice', kind, message }) too, with no reply expected. Any browser window that still
// opens is answered with dismiss and recorded as type 'browser', so a test can fail on it.
// The confirmation of who you are before a dangerous operation (Access.CONFIRMED, #panelConfirmModal) is passed as
// type 'identity': { accept: true } confirms with the passkey (the test's virtual authenticator), anything else
// closes it, and the page gets the refusal.
//
// Usage: const { answerPanelDialogs } = require('./panel-dialogs');
//        await answerPanelDialogs(context, page, d => { seen.push(d.message); return { accept: true }; });

async function answerPanelDialogs(context, page, answer) {
    await context.exposeBinding('__panelDialog', async (source, d) => answer(d) || { accept: false });
    await context.addInitScript(() => {
        document.addEventListener('shown.bs.modal', e => {
            if (e.target && e.target.id === 'panelConfirmModal') {
                const intro = [...e.target.querySelectorAll('.modal-body > p')].filter(p => !p.hidden).map(p => p.textContent).join(' ');
                window.__panelDialog({ type: 'identity', message: intro.trim() }).then(reply => {
                    if (reply && reply.accept) e.target.querySelector('[data-confirm="passkey"]').click();
                    else e.target.querySelector('.modal-footer [data-bs-dismiss]').click();
                });
                return;
            }
            if (!e.target || e.target.id !== 'panelAskModal') return;
            const field = document.getElementById('panelAskField');
            const input = !!field && !field.hidden;
            const text = (document.getElementById('panelAskText') || {}).innerText || '';
            const label = input ? (document.getElementById('panelAskLabel') || {}).textContent || '' : '';
            window.__panelDialog({ type: input ? 'prompt' : 'confirm', message: (text + (label ? '\n' + label : '')).trim() })
                .then(reply => {
                    if (input && reply && reply.accept) document.getElementById('panelAskInput').value = reply.value || '';
                    document.getElementById(reply && reply.accept ? 'panelAskGo' : 'panelAskCancel').click();
                });
        });
        new MutationObserver(changes => {
            for (const c of changes) for (const n of c.addedNodes) {
                if (n.nodeType !== 1 || !n.classList.contains('alert') || !n.parentElement || n.parentElement.id !== 'panelNotices') continue;
                const kind = (n.className.match(/alert-(success|danger|warning|info)/) || [])[1] || 'info';
                const words = [...n.querySelectorAll('p')].map(p => p.textContent).join('\n');
                window.__panelDialog({ type: 'notice', kind: kind, message: words });
            }
        }).observe(document, { childList: true, subtree: true });
    });
    page.on('dialog', d => { answer({ type: 'browser', message: d.message() }); d.dismiss(); });
}

module.exports = { answerPanelDialogs };
