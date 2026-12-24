/*
 * The file manager (/files): the folders of a site in a tree, what is in one of them in a table, a text file in an
 * editor. Everything is done by the site's own user (FilesApi, SiteFilesWorker): the page only asks.
 *
 * fmAt is the folder on the screen, fmItems what is in it (or what a search found); every item is {name, path, dir,
 * link, size, modified, octal, perms, owner, group, mine, open}. Names are written as text, never as markup.
 */
const fmById = id => document.getElementById(id);

let fmSite = '', fmAt = '', fmItems = [], fmShared = false, fmFound = null;
let fmSort = { by: 'name', up: true };
const fmPicked = new Set();
let fmCm = null, fmFile = null, fmChanged = false;

function fmParent(p) { const i = p.lastIndexOf('/'); return i < 0 ? '' : p.substring(0, i); }
function fmBase(p) { return p.substring(p.lastIndexOf('/') + 1); }
/** A name on the screen: a byte that is not UTF-8 (an old site's file; SiteFilesWorker.odd) is a mark, not a blank. */
function fmShown(name) { return name.replace(/[\uEF80-\uEFFF]/g, '\uFFFD'); }
/** The name such a file would have today: its bytes read as Latin-1, what an old site wrote them in. */
function fmReadable(name) { return name.replace(/[\uEF80-\uEFFF]/g, c => c < '\uEFA0' ? '_' : String.fromCharCode(c.charCodeAt(0) & 0xFF)); }
function fmJoin(a, b) { return a ? a + '/' + b : b; }
function fmSize(n) {
    if (n < 1024) return panelNumber(n) + ' B';
    const units = ['KB', 'MB', 'GB', 'TB'];
    let i = -1;
    do { n /= 1024; i++; } while (n >= 1024 && i < units.length - 1);
    return panelNumber(n, { maximumFractionDigits: 1 }) + ' ' + units[i];
}
function fmGet(action, path, more) {
    return panelAnswer(fetch('/files_api?' + new URLSearchParams(Object.assign({ action: action, site: fmSite, path: path }, more || {}))));
}
// This page's own changes not answered yet: a long one is already in the folder's list, and is followed by who asked it.
let fmAsked = 0;
async function fmPost(action, body) {
    const site = fmSite;
    let d;
    fmAsked++;
    try { d = await panelAnswer(panelPost('/files_api', Object.assign({ action: action, site: site }, body))); } finally { fmAsked--; }
    if (d.running) return fmFollow(body.site || site, d.running);
    if (fmAsked || fmJob || site !== fmSite) return d;
    // What a folder opened meanwhile said to be going was this one, and has ended. With no answer at all (the network, a
    // proxy tired of waiting) it may still be going: the panel is asked.
    const lost = d.status === 0 || d.status >= 502, l = lost ? await fmGet('list', fmAt) : {};
    if (site === fmSite) fmGoing(site, l.job);
    return d;
}
/** The work a folder's list says is going: said on the page, and followed if nobody here does, its outcome said when it ends. */
function fmGoing(site, job) {
    fmById('fmWorking').hidden = !job && !fmJob;
    if (job && job !== fmJob && !fmAsked) fmFollow(site, job).then(r => {
        if (!panelRefused(r)) panelSay(r.left ? 'warning' : 'success', r.message);
        if (site === fmSite) fmReload();
    });
}
let fmJob = null;
/** A long change goes on by itself in the panel: said, and asked for until it ends. Its answer is the one the change would have had. */
async function fmFollow(site, job) {
    fmJob = job;
    fmById('fmWorking').hidden = false;
    const d = await panelFollow(() => fetch('/files_api?' + new URLSearchParams({ action: 'job', site: site, job: job })));
    if (fmJob === job) { fmJob = null; fmById('fmWorking').hidden = true; }
    return d;
}
function fmButton(cls, icon, text, run) {
    const b = panelEl('button', cls);
    b.type = 'button';
    panelIconText(b, icon, text);
    b.addEventListener('click', run);
    return b;
}
function fmIconOf(it) {
    if (it.dir) return 'fa-folder fm-dir';
    if (it.link) return 'fa-link text-secondary';
    const ext = it.name.includes('.') ? it.name.split('.').pop().toLowerCase() : '';
    if (['php', 'phtml', 'html', 'htm', 'tpl', 'css', 'scss', 'less', 'js', 'mjs', 'json', 'xml', 'yml', 'yaml', 'sh', 'sql'].includes(ext)) return 'fa-file-code text-primary';
    if (['png', 'jpg', 'jpeg', 'gif', 'svg', 'webp', 'avif', 'ico'].includes(ext)) return 'fa-file-image text-success';
    if (['zip', 'gz', 'tgz', 'tar', 'bz2', 'xz', '7z', 'rar'].includes(ext)) return 'fa-file-zipper text-secondary';
    if (['md', 'markdown', 'txt', 'log', 'ini', 'conf'].includes(ext)) return 'fa-file-lines text-secondary';
    return 'fa-file text-secondary';
}

// ===================== The site =====================

function fmLoadSites() {
    // {success: true, sites: [names]} (the pages' shape); anything else is "could not be read", never "no sites".
    return panelAnswer(fetch('/get_vhosts')).then(d => {
        const sel = fmById('fmSite');
        const only = text => { const o = panelEl('option', '', text); o.value = ''; sel.replaceChildren(o); };
        if (d.success !== true || !Array.isArray(d.sites)) { only(panelError(d, t('files.sitesError'))); panelRefused(d); return; }
        const sites = d.sites.filter(x => typeof x === 'string');
        if (!sites.length) { only(t('files.noSites')); return; }
        only(t('files.chooseSite'));
        sites.forEach(s => { const o = panelEl('option', '', s); o.value = s; sel.append(o); });
        // The place written in the address (a page loaded again, a link kept): the site only if it is one of these.
        const at = fmPlace();
        if (at && sites.includes(at.site)) { sel.value = at.site; fmUseSite(at.site, at.path); }
    });
}
function fmPlace() {
    try {
        const h = decodeURIComponent(location.hash.replace(/^#/, ''));
        const i = h.indexOf('/');
        return h ? { site: i < 0 ? h : h.substring(0, i), path: i < 0 ? '' : h.substring(i + 1) } : null;
    } catch (e) { return null; }
}
async function fmChangeSite() {
    const wanted = fmById('fmSite').value;
    if (!await fmMayLeave()) { fmById('fmSite').value = fmSite; return; }
    fmUseSite(wanted, '');
}
function fmUseSite(site, path) {
    fmSite = site;
    fmShut();
    fmPicked.clear();
    fmById('fmNoSite').hidden = !!site;
    fmById('fmWork').hidden = !site;
    if (!site) { history.replaceState(null, '', location.pathname); return; }
    const root = fmNode('', site);
    fmById('fmTree').replaceChildren(root);
    root.tabIndex = 0;
    fmGo(path);
}

// ===================== The folder on the screen =====================

/** Shows a folder: its items, where it is, its place in the tree. False when it could not be read. */
async function fmGo(path) {
    const site = fmSite;
    fmBusy(true);
    const d = await fmGet('list', path);
    if (site !== fmSite) return false;
    fmBusy(false);
    if (panelRefused(d)) {
        // A folder that is no longer there (an old address): the one it was in, up to the site's.
        if (path) return fmGo(d.code === 'noItem' || d.code === 'notDir' ? fmParent(path) : fmAt !== path ? fmAt : '');
        fmItems = []; fmDraw();
        return false;
    }
    fmAt = d.path || '';
    // One begun before the page was opened again is followed from here.
    fmGoing(site, d.job);
    fmShared = !!d.shared;
    if (!fmAt) fmNightlyShow(d.nightly);
    fmById('fmNightly').hidden = !!fmAt || !fmById('fmNightly').hasChildNodes();
    fmFound = null;
    fmById('fmFindText').value = '';
    fmItems = (d.entries || []).map(it => Object.assign({}, it, { path: fmJoin(fmAt, it.name) }));
    fmPicked.clear();
    history.replaceState(null, '', '#' + encodeURIComponent(site) + (fmAt ? '/' + fmAt.split('/').map(encodeURIComponent).join('/') : ''));
    fmCrumbs();
    fmDraw(d.more);
    fmTreeShow(fmAt, fmItems.filter(it => it.dir).map(it => it.name));
    return true;
}
/** What the last night's check of the permissions closed in this site, at the foot of its first folder. */
function fmNightlyShow(n) {
    const box = fmById('fmNightly');
    box.replaceChildren();
    if (!n) return;
    const date = panelDateTime(n.checkedAt);
    box.append(panelEl('p', 'mb-0', n.closed ? tn('files.nightly', n.closed, { date }) : t('files.nightly.none', { date })));
    if (n.some && n.some.length) {
        const more = panelEl('details'), list = panelEl('ul', 'mb-0');
        more.append(panelEl('summary', '', t('files.nightly.which')), list);
        n.some.forEach(line => list.append(panelEl('li', '', line)));
        if (n.closed > n.some.length) list.append(panelEl('li', '', '…'));
        box.append(more);
    }
    if (n.notTheirs) box.append(panelEl('p', 'mb-0', tn('files.nightly.notTheirs', n.notTheirs)));
    if (n.errors && n.errors.length) box.append(panelEl('p', 'mb-0', t('files.nightly.notLooked') + ' ' + n.errors.join('; ')));
}
function fmBusy(on) { fmById('fmRows').setAttribute('aria-busy', on ? 'true' : 'false'); fmById('fmTable').style.opacity = on ? '.6' : ''; }
async function fmReload() { if (fmFound) await fmLook(fmFound); else await fmGo(fmAt); }

function fmCrumbs() {
    const list = fmById('fmCrumbs');
    list.replaceChildren();
    const parts = fmAt ? fmAt.split('/') : [];
    ['public_html'].concat(parts).forEach((name, i) => {
        const li = panelEl('li', 'breadcrumb-item');
        if (i === parts.length) { li.textContent = fmShown(name); li.classList.add('active'); li.setAttribute('aria-current', 'page'); } else {
            const b = panelEl('button', '', fmShown(name));
            b.type = 'button';
            b.addEventListener('click', () => fmEnter(parts.slice(0, i).join('/')));
            li.append(b);
        }
        list.append(li);
    });
}
/** Goes to a folder from wherever one is, the editor included: what is not saved is asked about first. */
async function fmEnter(path) {
    if (!await fmMayLeave()) return;
    fmShut();
    await fmGo(path);
}

const fmKindOf = it => it.dir ? 0 : 1;
function fmSorted() {
    const sign = fmSort.up ? 1 : -1;
    const names = new Intl.Collator(panelLang(), { numeric: true, sensitivity: 'base' });
    return fmItems.slice().sort((a, b) => fmKindOf(a) - fmKindOf(b)
        || (fmSort.by === 'name' ? 0 : sign * ((a[fmSort.by] || 0) - (b[fmSort.by] || 0)))
        || (fmSort.by === 'name' ? sign : 1) * names.compare(a.path, b.path));
}
function fmDraw(more) {
    const rows = fmById('fmRows');
    rows.replaceChildren();
    fmSorted().forEach(it => rows.append(fmRow(it)));
    document.querySelectorAll('#fmTable th[data-sort]').forEach(th => {
        const mine = th.dataset.sort === fmSort.by;
        if (mine) th.setAttribute('aria-sort', fmSort.up ? 'ascending' : 'descending'); else th.removeAttribute('aria-sort');
        th.querySelector('i').className = 'fas ms-1 ' + (!mine ? 'fa-sort' : fmSort.up ? 'fa-sort-up' : 'fa-sort-down');
    });
    fmById('fmCaption').textContent = fmFound ? t('files.captionFound', { text: fmFound, folder: 'public_html' + (fmAt ? '/' + fmShown(fmAt) : '') })
        : t('files.captionOf', { folder: 'public_html' + (fmAt ? '/' + fmShown(fmAt) : '') });
    fmById('fmFindEnd').hidden = !fmFound;
    const empty = fmById('fmEmpty');
    empty.hidden = fmItems.length > 0;
    empty.textContent = fmFound ? t('files.foundNone', { text: fmFound }) : t('files.emptyFolder');
    const notes = fmById('fmNotes');
    notes.replaceChildren();
    if (more) notes.append(panelEl('div', 'alert alert-info mb-0', fmFound ? t('files.foundMore', { n: panelNumber(fmItems.length) }) : t('files.listMore', { n: panelNumber(fmItems.length) })));
    // Permissions wider than any the panel gives: said here, with the button that puts them right.
    const open = fmItems.filter(it => it.open);
    if (open.length) {
        const a = panelEl('div', 'alert alert-warning mb-0');
        a.append(panelEl('p', 'mb-2', tn('files.openItems', open.length, { list: open.slice(0, 5).map(it => fmShown(it.name)).join(', ') + (open.length > 5 ? '…' : '') })));
        a.append(fmButton('btn btn-primary btn-sm', 'fa-lock', t('files.closeThem'), () => fmCloseOpen(open)));
        notes.append(a);
    }
    fmPickedShow();
}
function fmRow(it) {
    const tr = panelEl('tr');
    const c = panelEl('td', 'fm-c-check'), box = panelEl('input', 'form-check-input');
    box.type = 'checkbox';
    box.checked = fmPicked.has(it.path);
    box.setAttribute('aria-label', t('files.selectOne', { name: fmShown(it.name) }));
    box.addEventListener('change', () => { if (box.checked) fmPicked.add(it.path); else fmPicked.delete(it.path); fmPickedShow(); });
    c.append(box);

    const n = panelEl('th', 'fw-normal');
    n.scope = 'row';
    const b = panelEl('button', 'fm-name');
    b.type = 'button';
    const icon = panelEl('i', 'fas ' + fmIconOf(it));
    icon.setAttribute('aria-hidden', 'true');
    b.append(icon, panelEl('span', 'visually-hidden', t(it.dir ? 'files.kindFolder' : it.link ? 'files.kindLink' : 'files.kindFile') + ' '), panelEl('span', 'fm-label', fmShown(it.name)));
    b.addEventListener('click', () => fmUse(it));
    n.append(b);
    if (fmFound) n.append(panelEl('div', 'fm-line fm-where', t('files.inFolder', { folder: 'public_html' + (fmParent(it.path) ? '/' + fmParent(it.path) : '') })));
    // On a narrow screen the other columns are one line under the name.
    n.append(panelEl('div', 'fm-line', [it.dir || it.link ? '' : fmSize(it.size), panelDateTime(it.modified), it.link ? '' : fmModeWord(it) + ' (' + it.octal + ')'].filter(Boolean).join(' · ')));

    const s = panelEl('td', 'fm-c-wide text-end', it.dir || it.link ? '' : fmSize(it.size));
    const m = panelEl('td', 'fm-c-wide', panelDateTime(it.modified));
    const p = panelEl('td', 'fm-c-wide');
    if (!it.link && !it.other) {
        const q = panelEl('button', 'fm-perms');
        q.type = 'button';
        q.title = it.perms + ' · ' + it.owner + ':' + it.group;
        q.append(document.createTextNode(fmModeWord(it) + ' '), panelEl('code', '', it.octal));
        q.setAttribute('aria-label', t('files.permsOf', { name: fmShown(it.name), value: fmModeWord(it) + ' ' + it.octal }));
        q.addEventListener('click', () => fmPerms(it));
        p.append(q);
    }
    const a = panelEl('td', 'fm-c-menu'), more = panelEl('button', 'btn btn-outline-secondary btn-sm fm-more');
    more.type = 'button';
    const dots = panelEl('i', 'fas fa-ellipsis-vertical');
    dots.setAttribute('aria-hidden', 'true');
    more.append(dots);
    more.setAttribute('aria-label', t('files.actionsOf', { name: fmShown(it.name) }));
    more.setAttribute('aria-haspopup', 'menu');
    more.setAttribute('aria-expanded', 'false');
    more.addEventListener('click', e => { e.stopPropagation(); const r = more.getBoundingClientRect(); fmMenuOpen(it, r.right, r.bottom, more); });
    a.append(more);
    tr.append(c, n, s, m, p, a);
    tr.addEventListener('contextmenu', e => { e.preventDefault(); fmMenuOpen(it, e.clientX, e.clientY, more); });
    return tr;
}
/** An item's name chosen: a folder entered, a text opened, a link only said. */
function fmUse(it) {
    if (it.dir) return fmEnter(it.path);
    if (it.link) return panelSay('info', t('files.isLink', { name: fmShown(it.name) }));
    if (it.other) return panelSay('info', t('files.isOther', { name: fmShown(it.name) }));
    return fmOpen(it.path);
}
function fmSortBy(e, el) {
    const by = el.closest('th').dataset.sort;
    fmSort = { by: by, up: fmSort.by === by ? !fmSort.up : by === 'name' };
    fmDraw();
}

// ===================== More than one item =====================

function fmPickedShow() {
    const n = fmPicked.size;
    fmById('fmSelected').hidden = !n;
    fmById('fmSelectedCount').textContent = n ? tn('files.selected', n) : '';
    const all = fmById('fmAll');
    all.checked = n > 0 && n === fmItems.length;
    all.indeterminate = n > 0 && n < fmItems.length;
    all.disabled = !fmItems.length;
}
function fmSelectAll() {
    if (fmById('fmAll').checked) fmItems.forEach(it => fmPicked.add(it.path)); else fmPicked.clear();
    document.querySelectorAll('#fmRows .form-check-input').forEach(b => { b.checked = fmById('fmAll').checked; });
    fmPickedShow();
}
const fmPickedItems = () => fmItems.filter(it => fmPicked.has(it.path));
/**
 * One request after the other, each with its own line in the audit log. Stopped at the first refusal, which is said with
 * the item it is about: how many were done before it is said too.
 */
async function fmEach(items, ask, doneKey) {
    // The site they are of: another one may be chosen before the last of them.
    const site = fmSite;
    let done = 0, last = null;
    for (const it of items) {
        const d = await ask(it, site);
        if (!d.success) {
            panelSay('danger', (items.length > 1 ? fmShown(it.name) + ': ' : '') + panelError(d, t('common.errorShort')) + (done ? '\n' + tn('files.doneBefore', done) : ''));
            last = null;
            break;
        }
        done++;
        last = d;
    }
    if (last) panelSay('success', items.length === 1 && last.message ? last.message : tn(doneKey, done));
    await fmReload();
    return done;
}
async function fmDelete(items) {
    if (!items.length) return;
    const text = items.length === 1 ? t(items[0].dir ? 'files.confirmDeleteFolder' : 'files.confirmDeleteFile', { name: fmShown(items[0].name) })
        : tn('files.confirmDeleteMany', items.length, { list: items.slice(0, 8).map(it => fmShown(it.name)).join(', ') + (items.length > 8 ? '…' : '') });
    if (!await panelConfirmDanger(text)) return;
    await fmEach(items, (it, site) => fmPost('delete', { site: site, path: it.path }), 'files.deletedMany');
}
async function fmMove(items) {
    if (!items.length) return;
    const to = await fmPick({ title: tn('files.moveTitle', items.length, { name: fmShown(items[0].name) }), go: t('files.moveHere'), icon: 'fa-arrow-right-to-bracket',
        start: fmParent(items[0].path), not: items.filter(it => it.dir).map(it => it.path), here: items.every(it => fmParent(it.path) === fmParent(items[0].path)) ? fmParent(items[0].path) : null });
    if (to) await fmEach(items, (it, site) => fmPost('move', { site: site, path: it.path, to: to.path }), 'files.movedMany');
}
async function fmCopy(items) {
    if (!items.length) return;
    const one = items.length === 1 ? items[0] : null;
    const to = await fmPick({ title: tn('files.copyTitle', items.length, { name: fmShown(items[0].name) }), go: t('files.copyHere'), icon: 'fa-copy',
        start: fmParent(items[0].path), not: items.filter(it => it.dir).map(it => it.path), name: one ? fmCopyName(one) : null });
    if (to) await fmEach(items, (it, site) => fmPost('copy', { site: site, path: it.path, to: to.path, name: one ? to.name : '' }), 'files.copiedMany');
}
/** "index.php" → "index-copy.php": the name a copy is offered, the next free one beside the original. */
function fmCopyName(it) {
    const name = fmReadable(it.name), dot = it.dir ? -1 : name.lastIndexOf('.');
    const stem = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : '';
    const taken = new Set(fmItems.map(x => x.name));
    for (let i = 1; ; i++) { const next = stem + '-copy' + (i > 1 ? '-' + i : '') + ext; if (!taken.has(next)) return next; }
}

// ===================== One item: its menu, and what it asks =====================

let fmMenuFrom = null, fmMenuTop = 0;
function fmMenuOpen(it, x, y, from) {
    fmMenuShut();
    const menu = fmById('fmMenu');
    menu.replaceChildren();
    menu.setAttribute('aria-label', t('files.actionsOf', { name: fmShown(it.name) }));
    const add = (icon, text, run) => {
        const b = fmButton('', icon, text, () => { fmMenuShut(true); run(); });
        b.setAttribute('role', 'menuitem');
        b.tabIndex = -1;
        menu.append(b);
    };
    const line = () => { const s = panelEl('div', 'sep'); s.setAttribute('role', 'separator'); menu.append(s); };
    const file = !it.dir && !it.link && !it.other;
    if (it.dir) add('fa-folder-open', t('files.open'), () => fmEnter(it.path));
    if (file) {
        add('fa-pen', t('files.edit'), () => fmOpen(it.path));
        add('fa-download', t('files.download'), () => fmDownload(it.path));
        if (/\.zip$/i.test(it.name)) add('fa-box-open', t('files.extract'), () => fmExtract(it));
        add('fa-clock-rotate-left', t('files.versions'), () => fmVersions(it));
    }
    if (it.dir || file) line();
    add('fa-i-cursor', t('files.rename'), () => fmRename(it));
    add('fa-arrow-right-to-bracket', t('files.move'), () => fmMove([it]));
    if (!it.link && !it.other) {
        add('fa-copy', t('files.copy'), () => fmCopy([it]));
        add('fa-user-lock', t('files.perms'), () => fmPerms(it));
    }
    line();
    add('fa-trash', t('common.delete'), () => fmDelete([it]));
    menu.hidden = false;
    menu.style.left = Math.max(6, Math.min(x, window.innerWidth - menu.offsetWidth - 6)) + 'px';
    menu.style.top = Math.max(6, Math.min(y, window.innerHeight - menu.offsetHeight - 6)) + 'px';
    fmMenuFrom = from;
    fmMenuTop = from.getBoundingClientRect().top;
    from.setAttribute('aria-expanded', 'true');
    menu.querySelector('[role="menuitem"]').focus({ preventScroll: true });
}
function fmMenuShut(back) {
    const menu = fmById('fmMenu');
    if (menu.hidden) return;
    menu.hidden = true;
    if (!fmMenuFrom) return;
    fmMenuFrom.setAttribute('aria-expanded', 'false');
    if (back && fmMenuFrom.isConnected) fmMenuFrom.focus({ preventScroll: true });
    fmMenuFrom = null;
}
fmById('fmMenu').addEventListener('keydown', e => {
    const items = Array.from(e.currentTarget.querySelectorAll('[role="menuitem"]')), i = items.indexOf(document.activeElement);
    const to = { ArrowDown: i + 1, ArrowUp: i - 1, Home: 0, End: items.length - 1 }[e.key];
    if (to !== undefined) { e.preventDefault(); items[(to + items.length) % items.length].focus(); }
    if (e.key === 'Escape' || e.key === 'Tab') { e.preventDefault(); fmMenuShut(true); }
});
document.addEventListener('click', e => { if (!fmById('fmMenu').contains(e.target)) fmMenuShut(); });
// The list scrolled under the menu: it closes once its item has really moved (the last event of a scroll that brought the
// item in sight comes after the click that opened the menu).
document.addEventListener('scroll', () => { if (fmMenuFrom && Math.abs(fmMenuFrom.getBoundingClientRect().top - fmMenuTop) > 4) fmMenuShut(); }, true);
window.addEventListener('resize', () => fmMenuShut());

async function fmCreate(action) {
    const name = await panelPrompt(t(action === 'mkdir' ? 'files.newFolderName' : 'files.newFileName'), '', 255);
    if (!name) return;
    const at = fmAt, d = await fmPost(action, { path: at, name: name });
    if (panelRefused(d)) return;
    await fmGo(at);
    if (action === 'newfile') await fmOpen(fmJoin(at, name.trim()));
}
async function fmRename(it) {
    const name = await panelPrompt(t('files.renamePrompt', { name: fmShown(it.name) }), fmReadable(it.name), 255);
    if (!name || name === it.name) return;
    if (panelRefused(await fmPost('rename', { path: it.path, newName: name }))) return;
    await fmReload();
}
async function fmExtract(it) {
    const into = await panelAsk({ title: t('files.extractTitle', { name: fmShown(it.name) }), text: t('files.extractText'), confirm: t('files.extractGo'),
        input: { label: t('files.extractInto'), value: fmReadable(it.name).replace(/\.zip$/i, ''), maxlength: 255 } });
    if (into === null || into === false) return;
    const d = await fmPost('extract', { path: it.path, to: fmParent(it.path), name: into });
    if (panelRefused(d)) return;
    panelSay('success', d.message);
    await fmReload();
}
/** A file taken away: asked first, so that a refusal is a sentence here and not a file with an error inside. */
async function fmDownload(path) {
    if (panelRefused(await fmGet('stat', path))) return;
    const a = panelEl('a');
    a.href = '/files_api?' + new URLSearchParams({ action: 'download', site: fmSite, path: path });
    a.download = fmReadable(fmBase(path));
    document.body.append(a);
    a.click();
    a.remove();
}

// ===================== Looking for a name =====================

async function fmLook(text) {
    const d = await fmGet('find', fmAt, { name: text });
    if (panelRefused(d)) return;
    fmFound = text;
    fmItems = d.entries || [];
    fmPicked.clear();
    fmDraw(d.more);
}
function fmFind(e) {
    e.preventDefault();
    const text = fmById('fmFindText').value.trim();
    if (text) fmLook(text); else if (fmFound) fmGo(fmAt);
}

// ===================== The folders' tree =====================
// One stop for the Tab key, the arrows inside it, as a tree is used (WAI-ARIA): right opens, left closes, Enter goes.

const fmTreeAt = path => Array.from(document.querySelectorAll('#fmTree [role="treeitem"]')).find(n => n.dataset.path === path);
function fmNode(path, name) {
    const li = panelEl('li');
    li.setAttribute('role', 'treeitem');
    li.dataset.path = path;
    li.tabIndex = -1;
    li.setAttribute('aria-expanded', 'false');
    li.setAttribute('aria-selected', 'false');
    name = fmShown(name);
    li.setAttribute('aria-label', name);
    const row = panelEl('div', 'fm-node'), open = panelEl('span', 'fm-open'), chev = panelEl('i', 'fas fa-chevron-right'), icon = panelEl('i', 'fas fa-folder fm-dir');
    row.style.paddingLeft = (path ? .5 + path.split('/').length * .9 : .5) + 'rem';
    chev.setAttribute('aria-hidden', 'true');
    icon.setAttribute('aria-hidden', 'true');
    open.append(chev);
    row.append(open, icon, panelEl('span', 'fm-node-name ms-1', name));
    row.title = name;
    open.addEventListener('click', e => { e.stopPropagation(); fmTreeToggle(li); });
    row.addEventListener('click', () => { fmTreeFocus(li, true); fmEnter(path); });
    li.append(row);
    return li;
}
function fmTreeOpen(li, on) {
    const list = li.querySelector(':scope > ul');
    if (list) list.hidden = !on;
    li.setAttribute('aria-expanded', on ? 'true' : 'false');
    li.querySelector('.fm-open i').className = 'fas fa-chevron-' + (on ? 'down' : 'right');
}
/** The folders inside one, those already shown kept as they were (open or closed). */
function fmTreeFill(li, names) {
    let list = li.querySelector(':scope > ul');
    if (!list) { list = panelEl('ul'); list.setAttribute('role', 'group'); li.append(list); }
    const kept = new Map(Array.from(list.children, n => [n.dataset.path, n]));
    list.replaceChildren(...names.map(n => { const p = fmJoin(li.dataset.path, n); return kept.get(p) || fmNode(p, n); }));
    li.classList.toggle('fm-leaf', !names.length);
}
async function fmTreeToggle(li) {
    if (li.getAttribute('aria-expanded') === 'true') { fmTreeOpen(li, false); return; }
    if (!li.querySelector(':scope > ul')) {
        const d = await fmGet('list', li.dataset.path);
        if (panelRefused(d)) return;
        fmTreeFill(li, (d.entries || []).filter(x => x.dir).map(x => x.name));
    }
    fmTreeOpen(li, true);
}
/** The tree opened down to the folder on the screen, with what was just read of it. */
async function fmTreeShow(path, names) {
    const site = fmSite;
    let li = fmTreeAt('');
    const parts = path ? path.split('/') : [];
    for (let i = 0; i < parts.length && li; i++) {
        if (!li.querySelector(':scope > ul')) {
            const d = await fmGet('list', li.dataset.path);
            if (site !== fmSite || fmAt !== path) return;
            if (!d.success) return;
            fmTreeFill(li, (d.entries || []).filter(x => x.dir).map(x => x.name));
        }
        fmTreeOpen(li, true);
        li = fmTreeAt(parts.slice(0, i + 1).join('/'));
    }
    if (!li) return;
    fmTreeFill(li, names);
    fmTreeOpen(li, true);
    document.querySelectorAll('#fmTree [aria-selected="true"]').forEach(n => n.setAttribute('aria-selected', 'false'));
    li.setAttribute('aria-selected', 'true');
    fmTreeFocus(li, false);
}
function fmTreeFocus(li, focus) {
    document.querySelectorAll('#fmTree [role="treeitem"][tabindex="0"]').forEach(n => { n.tabIndex = -1; });
    li.tabIndex = 0;
    if (focus) li.focus({ preventScroll: true });
}
fmById('fmTree').addEventListener('keydown', e => {
    const li = e.target.closest('[role="treeitem"]');
    if (!li) return;
    const shown = Array.from(document.querySelectorAll('#fmTree [role="treeitem"]')).filter(n => !n.closest('ul[hidden]')), i = shown.indexOf(li);
    const open = li.getAttribute('aria-expanded') === 'true';
    let to = null;
    if (e.key === 'ArrowDown') to = shown[i + 1];
    else if (e.key === 'ArrowUp') to = shown[i - 1];
    else if (e.key === 'Home') to = shown[0];
    else if (e.key === 'End') to = shown[shown.length - 1];
    else if (e.key === 'ArrowRight') { if (open) to = li.querySelector(':scope > ul > li'); else fmTreeToggle(li); }
    else if (e.key === 'ArrowLeft') { if (open) fmTreeToggle(li); else to = li.parentNode.closest('[role="treeitem"]'); }
    else if (e.key === 'Enter' || e.key === ' ') fmEnter(li.dataset.path);
    else return;
    e.preventDefault();
    if (to) { fmTreeFocus(to, true); to.scrollIntoView({ block: 'nearest' }); }
});

// ===================== A folder to choose (moving, copying) =====================

let fmPicking = null;
/** Resolves {path, name} or null. options: title, go, icon, start, not (folders that cannot be it), here (one that changes nothing), name. */
function fmPick(options) {
    const modal = fmById('fmPickModal');
    panelIconText(fmById('fmPickTitle'), options.icon, options.title);
    panelIconText(fmById('fmPickGo'), options.icon, options.go);
    fmById('fmPickNameBox').hidden = options.name == null;
    fmById('fmPickName').value = options.name || '';
    return new Promise(resolve => {
        fmPicking = { options: options, path: options.start, answer: null };
        modal.addEventListener('hidden.bs.modal', () => { const a = fmPicking.answer; fmPicking = null; resolve(a); }, { once: true });
        fmPickShow(options.start);
        bootstrap.Modal.getOrCreateInstance(modal).show();
    });
}
async function fmPickShow(path) {
    const p = fmPicking, d = await fmGet('list', path);
    if (fmPicking !== p) return;
    if (panelRefused(d)) return;
    p.path = path;
    fmById('fmPickWhere').textContent = t('files.pickWhere', { folder: 'public_html' + (path ? '/' + fmShown(path) : '') });
    fmById('fmPickGo').disabled = path === p.options.here;
    const list = fmById('fmPickList');
    list.replaceChildren();
    const add = (icon, text, to) => {
        const li = panelEl('li'), b = fmButton('fm-folder', icon, text, async () => { await fmPickShow(to); const first = list.querySelector('button'); if (first) first.focus(); });
        li.append(b);
        list.append(li);
    };
    if (path) add('fa-arrow-turn-up', t('files.pickUp'), fmParent(path));
    (d.entries || []).filter(x => x.dir && !p.options.not.includes(fmJoin(path, x.name))).forEach(x => add('fa-folder', fmShown(x.name), fmJoin(path, x.name)));
    if (!list.children.length) list.append(panelEl('li', 'text-muted', t('files.pickNone')));
}
function fmPickGo() {
    if (!fmPicking) return;
    fmPicking.answer = { path: fmPicking.path, name: fmById('fmPickName').value };
    bootstrap.Modal.getInstance(fmById('fmPickModal')).hide();
}

// ===================== Who can do what with an item =====================
// The choices in words first, each with its three digits; the grid only for who wants another one. What can be chosen is
// the server's rule (SiteFilesWorker.allowedMode): the web server never writes, the other sites get nothing.

/** The choices for a file or a folder: {mode, word, why}. A site without its own user is read by its PHP as "others". */
function fmModes(dir) {
    const o = (own, shared) => fmShared ? shared : own;
    return dir ? [
        { mode: o('750', '755'), key: 'normal' }, { mode: '700', key: 'private' }, { mode: o('550', '555'), key: 'locked' }
    ] : [
        { mode: o('640', '644'), key: 'normal' }, { mode: '600', key: 'private' }, { mode: o('440', '444'), key: 'readOnly' },
        { mode: '400', key: 'privateReadOnly' }, { mode: o('750', '755'), key: 'runs' }
    ];
}
function fmModeWord(it) {
    if (it.open) return t('files.mode.open');
    const m = fmModes(it.dir).find(x => x.mode === it.octal);
    return m ? t('files.mode.' + m.key) : t('files.mode.custom');
}
let fmPermsItem = null;
async function fmPerms(it) {
    const d = await fmGet('stat', it.path);
    if (panelRefused(d)) return;
    const e = d.entry;
    fmPermsItem = Object.assign({}, it, e, { path: it.path });
    fmShared = !!d.shared;
    panelIconText(fmById('fmPermsTitle'), 'fa-user-lock', t('files.permsTitle', { name: fmShown(it.name) }));
    fmById('fmPermsNow').textContent = t('files.permsNow', { value: e.perms + ' (' + e.octal + ')', owner: e.owner, group: e.group });
    fmById('fmPermsNotMine').hidden = e.mine;
    fmById('fmPermsSet').disabled = !e.mine;
    fmById('fmPermsSave').disabled = !e.mine;
    const box = fmById('fmPermsChoices');
    box.replaceChildren();
    const modes = fmModes(e.dir);
    const now = modes.some(m => m.mode === e.octal) ? e.octal : 'other';
    modes.concat([{ mode: 'other', key: 'custom' }]).forEach((m, i) => {
        const line = panelEl('div', 'form-check'), r = panelEl('input', 'form-check-input'), l = panelEl('label', 'form-check-label');
        r.type = 'radio'; r.name = 'fmMode'; r.id = 'fmMode' + i; r.value = m.mode;
        r.checked = m.mode === now;
        r.addEventListener('change', fmPermsGrid);
        l.htmlFor = r.id;
        l.append(panelEl('strong', '', t('files.mode.' + m.key)), document.createTextNode(m.mode === 'other' ? '' : ' (' + m.mode + ')'), panelEl('span', 'd-block small text-muted', t('files.why.' + (e.dir ? 'folder.' : 'file.') + m.key)));
        line.append(r, l);
        box.append(line);
    });
    fmById('fmPermsRun').textContent = t(e.dir ? 'files.permsEnter' : 'files.permsRun');
    const rows = fmById('fmPermsRows');
    rows.replaceChildren();
    [['site', 0, [1, 1, 1]], ['web', 1, [1, 0, 1]]].concat(fmShared ? [['others', 2, [1, 0, 1]]] : []).forEach(([who, digit, may]) => {
        const tr = panelEl('tr'), th = panelEl('th', '', t('files.who.' + who));
        th.scope = 'row';
        tr.append(th);
        [4, 2, 1].forEach((bit, k) => {
            const td = panelEl('td'), c = panelEl('input', 'form-check-input');
            c.type = 'checkbox';
            c.setAttribute('aria-label', t('files.who.' + who) + ': ' + t(['files.permsRead', 'files.permsWrite', e.dir ? 'files.permsEnter' : 'files.permsRun'][k]));
            c.checked = !!(Number(e.octal[digit]) & bit) && !!may[k];
            c.dataset.digit = digit; c.dataset.bit = bit;
            // The site always reads its own, and enters its folders; the web server never writes.
            if (digit === 0 && (bit === 4 || (e.dir && bit === 1))) { c.checked = true; c.disabled = true; }
            if (!may[k]) c.disabled = true;
            td.append(c);
            tr.append(td);
        });
        rows.append(tr);
    });
    fmById('fmPermsOthers').textContent = t(fmShared ? 'files.othersShared' : 'files.othersNever');
    fmById('fmPermsInsideBox').hidden = !e.dir;
    fmById('fmPermsInside').checked = false;
    const files = fmById('fmPermsFiles');
    files.replaceChildren();
    if (e.dir) fmModes(false).filter(m => m.key !== 'runs').forEach(m => { const o = panelEl('option', '', t('files.mode.' + m.key) + ' (' + m.mode + ')'); o.value = m.mode; files.append(o); });
    fmPermsGrid();
    fmPermsInside();
    bootstrap.Modal.getOrCreateInstance(fmById('fmPermsModal')).show();
}
const fmPermsChosen = () => { const r = document.querySelector('input[name="fmMode"]:checked'); return r ? r.value : 'other'; };
function fmPermsGrid() { fmById('fmPermsGrid').hidden = fmPermsChosen() !== 'other'; }
function fmPermsInside() { fmById('fmPermsFilesBox').hidden = !fmById('fmPermsInside').checked; }
async function fmPermsSave() {
    const it = fmPermsItem;
    let mode = fmPermsChosen();
    if (mode === 'other') {
        const digits = [0, 0, 0];
        document.querySelectorAll('#fmPermsRows input').forEach(c => { if (c.checked) digits[c.dataset.digit] += Number(c.dataset.bit); });
        mode = digits.join('');
    }
    const body = { path: it.path, mode: mode };
    if (it.dir && fmById('fmPermsInside').checked) Object.assign(body, { inside: true, folders: mode, files: fmById('fmPermsFiles').value });
    const go = fmById('fmPermsSave');
    go.disabled = true;
    const d = await fmPost('chmod', body);
    go.disabled = false;
    if (panelRefused(d)) return;
    bootstrap.Modal.getInstance(fmById('fmPermsModal')).hide();
    panelSay(d.left ? 'warning' : 'success', d.message);
    await fmReload();
}
/** What is open to more than the panel ever gives, put back to normal: only those items, not what is inside them. */
async function fmCloseOpen(items) {
    await fmEach(items, (it, site) => fmPost('chmod', { site: site, path: it.path, mode: fmModes(it.dir)[0].mode }), 'files.closedMany');
}
/** The site's files given back to the site's user, with the site's normal permissions ("Fix permissions" of the Sites page). */
async function fmGiveBack() {
    const d = await panelAnswer(panelPost('/api/fix_permissions', { domain: fmSite }));
    if (panelRefused(d)) return;
    bootstrap.Modal.getInstance(fmById('fmPermsModal')).hide();
    panelSay('success', d.message);
    await fmReload();
}

// ===================== The previous versions of a file =====================

async function fmVersions(it) {
    const d = await fmGet('versions', it.path);
    if (panelRefused(d)) return;
    panelIconText(fmById('fmVersionsTitle'), 'fa-clock-rotate-left', t('files.versionsOf', { name: fmShown(it.name) }));
    const list = fmById('fmVersionsList');
    list.replaceChildren();
    (d.versions || []).forEach(v => {
        const li = panelEl('li');
        li.append(panelEl('span', 'py-2', panelDateTime(v.time) + ' · ' + fmSize(v.size)));
        const b = fmButton('btn btn-outline-primary btn-sm', 'fa-eye', t('files.versionOpen'), () => fmVersionOpen(it, v.time));
        b.setAttribute('aria-label', t('files.versionOpenOf', { date: panelDateTime(v.time) }));
        li.append(b);
        list.append(li);
    });
    if (!list.children.length) list.append(panelEl('li', 'text-muted py-2', t('files.versionsNone')));
    bootstrap.Modal.getOrCreateInstance(fmById('fmVersionsModal')).show();
}
/** A previous version in the editor, as a change not saved yet: saving it puts it back, closing leaves everything as it is. */
async function fmVersionOpen(it, time) {
    const d = await fmGet('read_version', it.path, { time: time });
    if (panelRefused(d)) return;
    bootstrap.Modal.getInstance(fmById('fmVersionsModal')).hide();
    if (!await fmOpen(it.path)) return;
    fmCm.setValue(d.content || '');
    fmMessage('', t('files.versionShown', { date: panelDateTime(time) }));
}

// ===================== The editor =====================

function fmTheme() { return document.documentElement.getAttribute('data-theme') === 'dark' ? 'material-darker' : 'default'; }
function fmModeFor(name) {
    const n = name.toLowerCase(), ext = n.includes('.') ? n.split('.').pop() : '';
    const modes = { php: 'application/x-httpd-php', phtml: 'application/x-httpd-php', html: 'htmlmixed', htm: 'htmlmixed', tpl: 'htmlmixed',
        js: 'application/javascript', mjs: 'application/javascript', json: 'application/json', css: 'css', scss: 'text/x-scss', less: 'text/x-less',
        xml: 'xml', svg: 'xml', md: 'markdown', markdown: 'markdown', yml: 'yaml', yaml: 'yaml', sql: 'sql', sh: 'shell', bash: 'shell',
        conf: 'shell', env: 'shell', htaccess: 'shell', c: 'text/x-csrc', h: 'text/x-csrc', cpp: 'text/x-c++src', java: 'text/x-java' };
    return Object.prototype.hasOwnProperty.call(modes, ext) ? modes[ext] : 'text/plain';
}
function fmEditor() {
    if (fmCm) return fmCm;
    fmCm = CodeMirror.fromTextArea(fmById('fmContent'), {
        lineNumbers: true, theme: fmTheme(), matchBrackets: true, autoCloseBrackets: true,
        styleActiveLine: true, indentUnit: 4, tabSize: 4, lineWrapping: fmById('fmWrap').checked,
        // Esc, then Tab, leaves the editor with the keyboard: Tab alone writes a tab (no keyboard trap, r9).
        extraKeys: { 'Ctrl-S': fmSave, 'Cmd-S': fmSave, 'Ctrl-F': fmSeekOpen, 'Cmd-F': fmSeekOpen, 'Esc': () => { fmById('fmSeekBtn').focus(); } }
    });
    fmCm.on('change', () => fmDirtyIs(true));
    fmCm.on('cursorActivity', fmPosition);
    new MutationObserver(() => fmCm.setOption('theme', fmTheme())).observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
    return fmCm;
}
function fmPosition() { const c = fmCm.getCursor(); fmById('fmStatusPos').textContent = t('files.position', { line: c.line + 1, col: c.ch + 1 }); }
function fmDirtyIs(on) { fmChanged = on; fmById('fmDirty').hidden = !on; }
function fmMessage(kind, text) {
    const m = fmById('fmEditMsg');
    m.className = kind === 'ok' ? 'text-ok' : kind === 'bad' ? 'text-risk' : '';
    if (kind) panelIconText(m, kind === 'ok' ? 'fa-circle-check' : 'fa-circle-exclamation', text); else m.textContent = text;
}
/** Opens a text file; true once it is on the screen. What is not a text, or is too long for the editor, is offered as a download. */
async function fmOpen(path) {
    if (!await fmMayLeave()) return false;
    const d = await fmGet('read', path);
    if (d.success === false && (d.code === 'binary' || d.code === 'tooBig')) {
        if (await panelAsk({ title: fmShown(fmBase(path)), text: d.error + '\n' + t('files.downloadInstead'), confirm: t('files.download') })) await fmDownload(path);
        return false;
    }
    if (panelRefused(d)) return false;
    fmFile = { path: path, seen: d.version || '', charset: d.charset || 'utf-8' };
    fmById('fmEditName').textContent = fmShown(path);
    fmById('fmListPane').hidden = true;
    fmById('fmEditorPane').hidden = false;
    const cm = fmEditor();
    // The name a screen reader says for the editor's own field (the one that takes the keys): the file's.
    cm.setOption('screenReaderLabel', path);
    cm.setOption('theme', fmTheme());
    cm.setOption('mode', fmModeFor(fmBase(path)));
    cm.setValue(d.content || '');
    cm.clearHistory();
    fmDirtyIs(false);
    fmInfo();
    fmPosition();
    fmMessage(d.writable === false ? 'bad' : '', d.writable === false ? t('files.cannotWrite') : '');
    cm.refresh();
    cm.focus();
    return true;
}
function fmInfo() {
    const text = fmCm.getValue();
    fmById('fmStatusInfo').textContent = tn('files.lines', text ? fmCm.lineCount() : 0, { size: fmSize(new Blob([text]).size) }) + (fmFile.charset === 'iso-8859-1' ? ' · ISO-8859-1' : '');
}
/** Whether what is on the screen may go: true when nothing is unsaved, or when the administrator says so. */
async function fmMayLeave() {
    return !fmChanged || panelAsk({ text: t('files.confirmClose', { name: fmFile ? fmShown(fmBase(fmFile.path)) : '' }), danger: true, confirm: t('files.leaveIt'), cancel: t('files.stay') });
}
function fmShut() {
    if (fmById('fmEditorPane').classList.contains('fm-full')) fmFull();
    fmById('fmEditorPane').hidden = true;
    fmById('fmListPane').hidden = false;
    fmSeekShut();
    fmFile = null;
    fmDirtyIs(false);
}
async function fmCloseEditor() {
    const path = fmFile ? fmFile.path : '';
    if (!await fmMayLeave()) return;
    fmShut();
    await fmReload();
    // The focus back where it was: on the file's own line.
    const row = Array.from(document.querySelectorAll('.fm-name')).find(b => b.querySelector('.fm-label').textContent === fmShown(fmBase(path)));
    if (row) row.focus();
}
async function fmSave() {
    if (!fmFile) return;
    const file = fmFile, content = fmCm.getValue();
    const send = seen => fmPost('save', { path: file.path, content: content, seen: seen, charset: file.charset });
    let d = await send(file.seen);
    // Changed by someone else since it was opened (the site itself, another administrator): never written over in silence.
    if (d.success === false && d.code === 'stale') {
        if (!await panelAsk({ text: d.error, danger: true, confirm: t('files.saveAnyway') })) return;
        d = await send('');
    }
    if (d.success === false && d.code === 'charset') {
        if (!await panelAsk({ text: d.error, confirm: t('files.saveUtf8') })) return;
        file.charset = 'utf-8';
        d = await send(file.seen);
    }
    if (d.success === false) { fmMessage('bad', panelError(d, t('common.errorShort'))); return; }
    file.seen = d.version || '';
    fmMessage('ok', d.message);
    // What was typed while it was being saved is still a change.
    if (fmFile === file && fmCm.getValue() === content) fmDirtyIs(false);
    if (fmFile === file) fmInfo();
}
function fmToggleWrap() { if (fmCm) fmCm.setOption('lineWrapping', fmById('fmWrap').checked); }
function fmFull() {
    const pane = fmById('fmEditorPane'), on = pane.classList.toggle('fm-full'), b = fmById('fmFullBtn');
    b.setAttribute('aria-pressed', on ? 'true' : 'false');
    panelIconText(b, on ? 'fa-compress' : 'fa-expand', t(on ? 'files.fullEnd' : 'files.full'));
    document.body.style.overflow = on ? 'hidden' : '';
    if (fmCm) { fmCm.refresh(); fmCm.focus(); }
}

// Looking for a text in the file: the browser's own search sees only the lines the editor has drawn.
function fmSeekOpen() {
    fmById('fmSeekBar').hidden = false;
    fmById('fmSeekBtn').setAttribute('aria-expanded', 'true');
    const f = fmById('fmSeekText'), chosen = fmCm.getSelection();
    if (chosen && !chosen.includes('\n')) f.value = chosen;
    f.focus();
    f.select();
    fmCm.refresh();
}
function fmSeekShut() { fmById('fmSeekBar').hidden = true; fmById('fmSeekBtn').setAttribute('aria-expanded', 'false'); fmById('fmSeekCount').textContent = ''; }
function fmSeek() { if (fmById('fmSeekBar').hidden) fmSeekOpen(); else { fmSeekShut(); fmCm.refresh(); fmCm.focus(); } }
function fmSeekTo(back, again) {
    const text = fmById('fmSeekText').value, said = fmById('fmSeekCount');
    if (!text) { said.textContent = ''; return; }
    const all = fmCm.getValue().toLowerCase(), look = text.toLowerCase(), found = [];
    for (let i = all.indexOf(look); i >= 0 && found.length < 100000; i = all.indexOf(look, i + look.length)) found.push(i);
    if (!found.length) { said.textContent = t('files.seekNone'); return; }
    const from = fmCm.indexFromPos(fmCm.getCursor(back || !again ? 'from' : 'to'));
    let k = back ? found.length - 1 - found.slice().reverse().findIndex(i => i < from) : found.findIndex(i => i >= from);
    if (k < 0 || k >= found.length) k = back ? found.length - 1 : 0;
    const start = fmCm.posFromIndex(found[k]), end = fmCm.posFromIndex(found[k] + look.length);
    fmCm.setSelection(start, end);
    fmCm.scrollIntoView({ from: start, to: end }, 60);
    said.textContent = t('files.seekAt', { n: panelNumber(k + 1), of: panelNumber(found.length) });
}
fmById('fmSeekBar').addEventListener('keydown', e => { if (e.key === 'Escape') { e.preventDefault(); fmSeek(); } });

// ===================== Files brought in =====================

const fmUploads = panelUploads({
    site: () => fmSite,
    list: fmById('fmUploadList'),
    size: fmSize,
    done: (folder, site) => { if (site === fmSite && folder === fmAt && !fmFound && fmById('fmEditorPane').hidden) fmGo(fmAt); }
});
async function fmBring(files) {
    files = Array.from(files);
    if (!files.length || !fmSite) return;
    if (fmFound) await fmGo(fmAt);
    const at = fmAt, there = new Map(fmItems.map(it => [it.name, it]));
    const taken = files.filter(f => there.has(f.name));
    let replace = false;
    if (taken.length) {
        const names = taken.slice(0, 5).map(f => f.name).join(', ') + (taken.length > 5 ? '…' : '');
        replace = await panelAsk({ text: tn('files.upTaken', taken.length, { list: names }), danger: true, confirm: t('files.upReplace'), cancel: t('files.upKeep') });
    }
    fmUploads.add(files.filter(f => replace || !there.has(f.name)), at, replace);
}
const fmPane = fmById('fmListPane');
const fmHasFiles = e => e.dataTransfer && Array.from(e.dataTransfer.types).includes('Files');
fmPane.addEventListener('dragover', e => { if (!fmHasFiles(e)) return; e.preventDefault(); fmPane.classList.add('fm-over'); });
fmPane.addEventListener('dragleave', e => { if (!fmPane.contains(e.relatedTarget)) fmPane.classList.remove('fm-over'); });
fmPane.addEventListener('drop', e => {
    if (!fmHasFiles(e)) return;
    e.preventDefault();
    fmPane.classList.remove('fm-over');
    const items = Array.from(e.dataTransfer.items || []), folders = items.filter(i => i.webkitGetAsEntry && i.webkitGetAsEntry() && i.webkitGetAsEntry().isDirectory).map(i => i.webkitGetAsEntry().name);
    if (folders.length) panelSay('info', t('files.upFolder', { name: folders[0] }));
    fmBring(Array.from(e.dataTransfer.files).filter(f => !folders.includes(f.name)));
});
// A file dropped beside the list would open in place of the panel, with what is not saved.
window.addEventListener('dragover', e => { if (fmHasFiles(e)) e.preventDefault(); });
window.addEventListener('drop', e => { if (fmHasFiles(e)) e.preventDefault(); });
window.addEventListener('beforeunload', e => { if (fmChanged || fmUploads.busy()) e.preventDefault(); });

panelActions({
    fmChangeSite: fmChangeSite, fmReload: fmReload, fmSort: fmSortBy, fmSelectAll: fmSelectAll,
    fmNewFile: () => fmCreate('newfile'), fmNewFolder: () => fmCreate('mkdir'),
    fmUpload: () => fmById('fmFiles').click(),
    fmChosen: () => { const f = fmById('fmFiles'), files = Array.from(f.files); f.value = ''; fmBring(files); },
    fmFind: fmFind, fmFindEnd: () => fmGo(fmAt),
    fmMoveSelected: () => fmMove(fmPickedItems()), fmCopySelected: () => fmCopy(fmPickedItems()), fmDeleteSelected: () => fmDelete(fmPickedItems()),
    fmPickGo: fmPickGo, fmPermsInside: fmPermsInside, fmPermsSave: fmPermsSave, fmGiveBack: fmGiveBack,
    fmSave: fmSave, fmCloseEditor: fmCloseEditor, fmToggleWrap: fmToggleWrap, fmFull: fmFull,
    fmSeek: fmSeek, fmSeekType: () => fmSeekTo(false, false), fmSeekBack: () => fmSeekTo(true, true),
    fmSeekNext: e => { e.preventDefault(); fmSeekTo(false, true); }
});
fmLoadSites();
