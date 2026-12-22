// What a screen reader cannot name, watched in the pages as the browser tests drive them (MAIL-PARITY.md stage 7, from
// DaemoxCP Mail's pull request 287). PageAccessibilityTest reads the sources; this panel builds most of its tables and
// many buttons in its scripts, so here every table, table header, field and button that appears in a page, at load or
// drawn later by a script, is looked at as it is:
//   a table without a name (a caption with words, aria-label or aria-labelledby);
//   a table header without a scope (col or row, or their groups);
//   a field shown without a label with words, aria-label or aria-labelledby (CodeMirror's own: its screenReaderLabel);
//   a button shown without words, aria-label or aria-labelledby (an icon alone, its title alone: not said by them all);
//   a heading out of its place in the outline (from DaemoxCP Mail's pull request 286, as PageHeadingsTest reads the
//   pages): outside the dialogs one h1, first, then no level skipped on the way down; in a dialog the title an h2
//   (modal-title), the other headings h3 and below, without skipping either. Hidden headings count (a screen reader
//   reads them once shown); a page with no heading at all is not one of the panel's.
// Fields and buttons are looked at when shown: a dialog's field takes its label when the dialog opens (panelAsk).
// Tables always: one in a tab not open is still read by a screen reader that reaches it.
//
// Usage:
//   const { watchNames } = require('./screen-reader-watch');
//   const unnamed = await watchNames(page);          // before the first page.goto
//   check('every table, header, field and button a screen reader can name, every heading at its level'
//       + (unnamed.length ? ': ' + unnamed.join(' | ') : ''), unnamed.length === 0);

async function watchNames(page) {
    const unnamed = [];
    await page.exposeFunction('__panelUnnamed', text => { if (!unnamed.includes(text)) unnamed.push(text); });
    await page.addInitScript(() => {
        const said = new Set();
        const say = text => {
            const line = location.pathname + ': ' + text;
            if (said.has(line)) return;
            said.add(line);
            window.__panelUnnamed(line);
        };
        const words = el => (el && el.textContent || '').replace(/\s+/g, ' ').trim();
        const of = el => (el.id ? '#' + el.id : el.tagName.toLowerCase()
            + (typeof el.className === 'string' && el.className.trim() ? '.' + el.className.trim().split(/\s+/).slice(0, 2).join('.') : ''));
        const byIds = el => (el.getAttribute('aria-labelledby') || '').split(/\s+/).filter(Boolean)
            .map(id => words(document.getElementById(id))).join(' ').trim();
        // CodeMirror's own field sits in a 3 px box out of sight, and is what takes the focus: it counts as shown.
        const shown = el => el.checkVisibility() || (el.closest('.CodeMirror') && el.closest('.CodeMirror').checkVisibility());
        function look() {
            document.querySelectorAll('table').forEach(table => {
                if (table.getAttribute('role') === 'presentation') return;
                const named = words(table.caption) || (table.getAttribute('aria-label') || '').trim() || byIds(table);
                if (!named) say('a table without a name: ' + of(table) + ' "' + words(table).slice(0, 40) + '"');
                table.querySelectorAll('th').forEach(th => {
                    if (!['col', 'row', 'colgroup', 'rowgroup'].includes(th.getAttribute('scope')))
                        say('a header without a scope: "' + words(th).slice(0, 30) + '" in ' + of(table) + ' "' + words(table).slice(0, 30) + '"');
                });
            });
            document.querySelectorAll('input, select, textarea').forEach(field => {
                if (field.type === 'hidden' || field.closest('template') || !shown(field)) return;
                const labels = field.labels ? [...field.labels].map(words).join(' ').trim() : '';
                if (labels || (field.getAttribute('aria-label') || '').trim() || byIds(field)) return;
                say('a field without a label: ' + of(field) + (field.closest('.CodeMirror') ? ' (CodeMirror\'s, in '
                    + of(field.closest('.CodeMirror').parentElement) + ')' : ''));
            });
            document.querySelectorAll('button').forEach(button => {
                if (!shown(button) || words(button) || (button.getAttribute('aria-label') || '').trim() || byIds(button)) return;
                say('a button without a name: ' + of(button) + (button.title ? ' (title "' + button.title + '" only)' : ''));
            });
            const headings = [...document.querySelectorAll('h1, h2, h3, h4, h5, h6')];
            const level = h => Number(h.tagName[1]);
            const show = h => 'h' + level(h) + ' "' + words(h).slice(0, 30) + '"';
            const outline = headings.filter(h => !h.closest('.modal, .offcanvas'));
            if (outline.length) {
                const h1 = outline.filter(h => level(h) === 1).length;
                if (h1 !== 1 || level(outline[0]) !== 1) say('the outline: ' + h1 + ' h1, the first ' + show(outline[0]));
                for (let k = 1; k < outline.length; k++)
                    if (level(outline[k]) > level(outline[k - 1]) + 1)
                        say('a heading skips a level: ' + show(outline[k - 1]) + ' then ' + show(outline[k]));
            }
            document.querySelectorAll('.modal').forEach(modal => {
                const list = [...modal.querySelectorAll('h1, h2, h3, h4, h5, h6')];
                if (!list.length) return;
                if (level(list[0]) !== 2 || !list[0].classList.contains('modal-title'))
                    say('dialog ' + of(modal) + ': the title ' + show(list[0]) + ', not an h2 modal-title');
                for (let k = 1; k < list.length; k++)
                    if (level(list[k]) < 3 || level(list[k]) > level(list[k - 1]) + 1)
                        say('dialog ' + of(modal) + ': ' + show(list[k - 1]) + ' then ' + show(list[k]));
            });
        }
        let planned = false;
        const plan = () => {
            if (planned) return;
            planned = true;
            setTimeout(() => { planned = false; look(); }, 0);
        };
        document.addEventListener('DOMContentLoaded', () => {
            look();
            new MutationObserver(plan).observe(document.documentElement, { childList: true, subtree: true, characterData: true,
                attributes: true, attributeFilter: ['scope', 'aria-label', 'aria-labelledby', 'for', 'class', 'style', 'hidden'] });
        });
    });
    return unnamed;
}

module.exports = { watchNames };
