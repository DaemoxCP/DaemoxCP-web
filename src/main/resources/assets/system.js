// ---------- a row of a measured table ----------
// The name opens the row: it is the row's header, read by a screen reader with the value (th scope="row").
function sysRow(caption, cellContent) {
    return '<tr><th scope="row" class="w-17rem">' + caption + '</th><td>' + cellContent + '</td></tr>';
}

// ---------- upgrading to a new release ----------
// Three levels and three colors: `ok` green, `wait` gray (something to know, or a
// check that did not answer), `block` red. A check that could not
// measure is never green and never blocks: it only says it does not know.
const OS_LEVELS = { ok: 'success', wait: 'secondary', block: 'danger' };

// The newer releases in the guide's list: the one chosen stays chosen when the list is read again, otherwise the
// newest is chosen (the "Update the server" card reads it when the page opens).
async function osVersions() {
    const sel = document.getElementById('os-target');
    const before = sel.value;
    const r = await sysApi('os_versions');
    sel.innerHTML = '<option value="">' + escHtml(t('sysPage.targetVersion')) + '</option>';
    if (!r.success) { sel.innerHTML = '<option value="">' + escHtml(r.error) + '</option>'; return r; }
    (r.versions || []).forEach(x => {
        const o = document.createElement('option');
        o.value = x.version;
        o.textContent = x.version + (x.endOfSupport ? t('sysPage.supportUntil', { date: x.endOfSupport }) : '');
        sel.appendChild(o);
    });
    const kept = before && [...sel.options].some(o => o.value === before);
    sel.value = kept ? before : (sel.options.length > 1 ? sel.options[1].value : '');
    return r;
}

async function osPreflight() {
    const el = document.getElementById('os-result');
    const sel = document.getElementById('os-target');
    if (!sel.options.length || sel.options.length === 1) {
        el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.findingTargets'));
        const vr = await osVersions();
        if (vr && vr.success && (vr.versions || []).length === 0) {
            el.innerHTML = '<div class="alert alert-secondary py-2 mb-0">' + escHtml(vr.note) + '</div>';
            return;
        }
        if (sel.options.length > 1) sel.selectedIndex = 1;
    }
    const targetVersion = sel.value;
    if (!targetVersion) { el.innerHTML = '<div class="alert alert-secondary py-2 mb-0">' + escHtml(t('sysPage.chooseTarget')) + '</div>'; return; }

    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.preflightTo', { target: targetVersion }));
    const r = await sysApi('os_preflight', { target: targetVersion });
    if (panelRefused(r, el)) return;

    let h = '<div class="mb-2"><strong>' + escHtml(r.currentValue) + '</strong> &rarr; <strong>'
          + escHtml(r.target) + '</strong>'
          + (r.direction ? ' <span class="badge bg-secondary">' + escHtml(t('sysPage.jump', { direction: ({ minor: t('sysPage.dir.minor'), major: t('sysPage.dir.major'), backward: t('sysPage.dir.backward'), same: t('sysPage.dir.same'), unreadable: t('sysPage.dir.unreadable') })[r.direction] || r.direction })) + '</span>' : '')
          + (r.abi ? ' <span class="small text-muted">ABI <code>' + escHtml(r.abi) + '</code></span>' : '')
          + '</div>';

    (r.checkList || []).forEach(c => {
        h += '<div class="border rounded p-2 mb-2">'
           + '<div><span class="badge bg-' + (OS_LEVELS[c.level] || 'secondary') + ' me-2">'
           + escHtml(c.level === 'block' ? t('sysPage.block') : c.level === 'ok' ? 'OK' : t('sysPage.goodToKnow'))
           + '</span><strong>' + escHtml(c.title) + '</strong></div>'
           + '<div class="small text-muted mt-1">' + escHtml(c.detail) + '</div>'
           + (c.output ? '<pre class="bg-dark text-light p-2 small mt-1 mb-0 mh-200 overflow-auto pre-wrap">'
              + escHtml(c.output) + '</pre>' : '')
           + '</div>';
    });

    // The services recorded NOW: without this snapshot, "all running" at the end would
    // mean nothing.
    if ((r.services || []).length) {
        h += '<div class="small fw-semibold mb-1">' + escHtml(t('sysPage.servicesNow')) + '</div><div class="mb-2">'
           + r.services.map(s => '<span class="badge bg-' + (s.active ? 'success' : 'secondary')
             + ' me-1 mb-1">' + escHtml(s.name) + (s.active ? '' : escHtml(t('sysPage.stopped'))) + '</span>').join('')
           + '</div>';
    }

    h += r.blocked
        ? '<div class="alert alert-danger py-2 mb-0"><i class="fas fa-hand me-1" aria-hidden="true"></i><strong>' + escHtml(t('sysPage.cannotStart')) + '</strong> '
          + escHtml(t('sysPage.cannotStartText')) + '</div>'
        : '<div class="alert alert-success py-2 mb-2"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
          + t('sysPage.noObstacle.html') + '</div>'
          + '<button class="btn btn-warning" data-action="osPrepare" data-target="' + escHtml(r.target) + '">'
          + '<i class="fas fa-box-archive me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.prepareJump', { target: r.target })) + '</button>'
          + '<div class="small text-muted mt-1">' + escHtml(t('sysPage.prepareHint')) + '</div>';

    el.innerHTML = h;
}

/* Where the jump stands, and what can be pressed now. */
async function jumpStatus() {
    const el = document.getElementById('os-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readingJump'));
    const r = await sysApi('jump_status');
    if (panelRefused(r, el)) return;
    const v = r.version || {};
    const phase = r.phase || '';

    let h = '<div class="table-responsive"><table class="table table-sm align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('updates.release.title')) + '</caption><tbody>'
          + sysRow(escHtml(t('sysPage.kernelInstalled')), '<code>' + escHtml(v.kernelInstalled) + '</code>')
          + sysRow(escHtml(t('sysPage.kernelRunning')), '<code>' + escHtml(v.kernelRunning) + '</code>'
              + (r.restartNeeded ? ' <span class="badge bg-warning text-dark">' + escHtml(t('sysPage.rebootMissing')) + '</span>' : ''))
          + sysRow('Userland', '<code>' + escHtml(v.userland) + '</code>')
          + sysRow(escHtml(t('sysPage.phase')), phase
              ? '<code>' + escHtml(phase) + '</code> <span class="small text-muted">(' + escHtml(r.file) + ')</span>'
              : '<span class="text-muted">' + escHtml(t('sysPage.noPhase')) + '</span>')
          + '</tbody></table></div>';
    if (r.setAside) {
        h += '<div class="alert alert-warning py-2 mb-2"><i class="fas fa-triangle-exclamation me-1" aria-hidden="true"></i>'
           + escHtml(t('sysPage.jumpStateSetAside', { file: r.setAside })) + '</div>';
    }

    if (phase === 'finished') {
        h += '<div class="alert alert-success py-2 mb-0"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
           + t('sysPage.jumpDone.html') + '</div>';
    } else if (phase === 'needs-rebuild') {
        h += '<div class="alert alert-danger py-2 mb-0"><i class="fas fa-hand me-1" aria-hidden="true"></i>'
           + t('sysPage.stopHere.html') + '</div>'
           + '<button class="btn btn-warning" data-action="jumpLibraries">'
           + '<i class="fas fa-magnifying-glass me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.checkLibs')) + '</button>'
           + '<div class="small text-muted mt-1 mb-2">' + t('sysPage.checkLibsHint.html') + '</div>'
           + '<button class="btn btn-warning" data-action="jumpProceed"><i class="fas fa-forward-step me-1" aria-hidden="true"></i>'
           + escHtml(t('sysPage.goOn')) + '</button>';
    } else if (r.restartNeeded) {
        h += '<div class="alert alert-warning py-2 mb-2"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>'
           + t('sysPage.rebootFirst.html') + '</div>'
           + '<div class="small text-muted mb-2">' + t('sysPage.rebootWhere.html') + '</div>';
    } else if (r.notNow) {
        // Not prepared yet, or its release not downloaded yet: what comes first, and no button that would do nothing.
        h += '<div class="alert alert-secondary py-2 mb-0"><i class="fas fa-circle-info me-1" aria-hidden="true"></i>'
           + escHtml(r.notNow) + '</div>';
    } else {
        h += '<div class="alert alert-info py-2 mb-2"><i class="fas fa-circle-info me-1" aria-hidden="true"></i>'
           + t('sysPage.installLoop.html') + '</div>'
           // After its restart, or an interruption, the server goes on without anybody pressing.
           + (phase === 'installing' || phase === 'awaiting-reboot' ? '<div class="small mb-2">' + escHtml(t('sysPage.goesOnByItself')) + '</div>' : '')
           + '<button class="btn btn-warning" data-action="jumpProceed"><i class="fas fa-forward-step me-1" aria-hidden="true"></i>'
           + escHtml(t('sysPage.goOn')) + '</button>';
    }
    el.innerHTML = h;
}

/* What disappears and who still needs it: the question freebsd-update does not answer. */
function libHtml(l) {
    if (!l) return '';
    if (!l.measured) {
        return '<div class="alert alert-secondary py-2 mb-2"><i class="fas fa-circle-question me-1" aria-hidden="true"></i>'
             + '<strong>' + escHtml(t('sysPage.libNotChecked')) + '</strong> ' + escHtml(l.why || '')
             + '<div class="small mt-1">' + escHtml(t('sysPage.libNotCheckedHint')) + '</div></div>'
             + '<div class="small text-muted mb-1">' + escHtml(t('sysPage.libSameFromSsh')) + '</div>'
             + '<pre class="bg-dark text-light p-2 small mb-0 pre-wrap">'
             + escHtml(l.manual || '') + '</pre>';
    }
    let h = '<div class="table-responsive"><table class="table table-sm mb-2"><caption class="visually-hidden">' + escHtml(t('sysPage.libTitle')) + '</caption><tbody>'
          + sysRow(escHtml(t('sysPage.libFolder')), '<code class="small">' + escHtml(l.folder) + '</code>')
          + sysRow('INDEX-OLD', escHtml(t('sysPage.libRows', { rows: l.linesOld, libs: l.librariesOld })))
          + sysRow('INDEX-NEW', escHtml(t('sysPage.libRows', { rows: l.linesNew, libs: l.librariesNew })))
          + sysRow(escHtml(t('sysPage.libRemoved')), '<strong>' + escHtml(l.removedCount) + '</strong>')
          + sysRow(escHtml(t('sysPage.libPackages')), escHtml(t('sysPage.libPackagesDetail', { n: l.packages, libs: l.requests })))
          + sysRow(escHtml(t('sysPage.libConflicts')), '<strong>' + escHtml(l.conflictCount) + '</strong>')
          + '</tbody></table></div>';
    const removed = l.removed || [];
    if (removed.length) h += '<pre class="bg-dark text-light p-2 small mb-2 pre-wrap">'
                      + escHtml(removed.join('\n')) + '</pre>';
    if (l.safe) {
        h += '<div class="alert alert-success py-2 mb-2"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
           + t('sysPage.libSafe.html') + '</div>';
    } else {
        h += '<div class="alert alert-danger py-2 mb-2"><i class="fas fa-triangle-exclamation me-1" aria-hidden="true"></i>'
           + '<strong>' + escHtml(t('sysPage.libUnsafe')) + '</strong></div>';
        (l.hasConflicts || []).forEach(c => {
            h += '<div class="small mb-1"><code>' + escHtml(c.library) + '</code> &rarr; '
               + escHtml((c.packages || []).join(', ')) + '</div>';
        });
        if (l.command) h += '<div class="small text-muted mt-2">' + escHtml(t('sysPage.libReinstall')) + '</div>'
           + '<pre class="bg-dark text-light p-2 small mb-2 pre-wrap">'
           + escHtml(l.command) + '</pre>';
    }
    return h + '<div class="small text-muted">' + escHtml(l.limit || '') + '</div>';
}

async function jumpLibraries() {
    const el = document.getElementById('os-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readingIndexes'));
    const l = await sysApi('jump_libraries');
    const back = '<button class="btn btn-sm btn-outline-secondary mt-2" data-action="jumpStatus">'
        + '<i class="fas fa-arrow-left me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.backToJump')) + '</button>';
    // A refused reading is said as such, not as libraries left unchecked with no reason.
    if (panelRefused(l, el)) { el.insertAdjacentHTML('beforeend', back); return; }
    el.innerHTML = libHtml(l) + back;
}

// A job's state refused (the job not known after a restart, the session gone): the server's words in red, as an alert,
// then what to do (MAIL-PARITY.md stage 6); before, the words were dropped and only "lost track" was said.
function sysLost(el, s, adviceHtml) {
    el.innerHTML = '<div class="alert alert-warning py-2 mb-0" role="alert">'
        + escHtml(t('common.error', { message: panelError(s, t('common.unknown')) })) + ' ' + adviceHtml + '</div>';
}

async function jumpProceed() {
    if (!await panelConfirm(t('sysPage.confirmGoOn'))) return;
    const el = document.getElementById('os-result');
    const pre = document.getElementById('os-log');
    pre.style.display = 'block'; pre.textContent = '';
    const sel = document.getElementById('os-target');
    const startResult = await sysApi('jump_continue', { confirm: 'CONTINUE', target: sel ? sel.value : '' });
    if (!startResult.success || !startResult.jobId) {
        el.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(startResult.error || t('sysPage.notStarted')) + '</div>';
        return;
    }
    let alreadySeen = '';
    for (let i = 0; i < 2400; i++) {          // up to an hour
        await new Promise(r => setTimeout(r, 1500));
        const s = await panelQuietly(() => sysApi('update_job_status', { jobId: startResult.jobId }));
        if (panelNoAnswer(s)) continue;           // nothing answered: asked again, the job goes on
        const j = s.job;
        if (!j) { sysLost(el, s, escHtml(t('sysPage.lostJobResume'))); return; }
        const reg = j.consoleLog || '';
        if (reg.startsWith(alreadySeen)) pre.textContent += reg.slice(alreadySeen.length);
        else pre.textContent = reg;
        alreadySeen = reg; pre.scrollTop = pre.scrollHeight;
        el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.installRound', { i: j.currentStep || 1 }));
        if (j.status === 'completed' || j.status === 'error') {
            const res = j.result || {};
            const phase = res.phase || '';
            if (phase === 'awaiting-reboot') {
                el.innerHTML = '<div class="alert alert-warning py-2 mb-0"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>'
                    + t('sysPage.needReboot.html', { note: escHtml(res.note || '') }) + '</div>';
            } else if (phase === 'finished') {
                el.innerHTML = '<div class="alert alert-success py-2 mb-0"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
                    + t('sysPage.nothingMore.html', { n: escHtml(res.rounds || '?') }) + '</div>';
            } else {
                el.innerHTML = '<div class="alert alert-danger py-2 mb-2"><strong>' + escHtml(t('sysPage.stoppedLabel')) + '</strong> '
                    + escHtml(j.errorMessage || res.error || t('sysPage.noReason')) + '</div>'
                    + libHtml(res.libraries);
            }
            return;
        }
    }
    el.innerHTML = '<div class="alert alert-secondary py-2 mb-0">' + escHtml(t('sysPage.anHourPassed')) + '</div>';
}

/* The eight steps, written with the real values of this server. */
async function osInstructions() {
    const el = document.getElementById('os-result');
    const sel = document.getElementById('os-target');
    if (sel.options.length <= 1) { await osVersions(); if (sel.options.length > 1) sel.selectedIndex = 1; }
    const targetVersion = sel.value;
    if (!targetVersion) { el.innerHTML = '<div class="alert alert-secondary py-2 mb-0">' + escHtml(t('sysPage.chooseTarget')) + '</div>'; return; }
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.buildingSteps'));
    const r = await sysApi('os_instructions', { target: targetVersion });
    if (panelRefused(r, el)) return;

    let h = '<div class="alert alert-' + (r.environment ? 'info' : 'danger') + ' py-2 mb-2">'
          + '<i class="fas fa-life-ring me-1" aria-hidden="true"></i>' + escHtml(r.back) + '</div>'
          + '<p class="small text-muted mb-2">' + t('sysPage.byPerson.html') + '</p>';
    // Server step number: escaped (security review 01/12/2026).
    (r.steps || []).forEach(p => {
        h += '<div class="border rounded p-2 mb-2">'
           + '<div><span class="badge bg-secondary me-2">' + escHtml(p.n) + '</span><strong>' + escHtml(p.title) + '</strong></div>'
           + '<pre class="bg-dark text-light p-2 small mt-1 mb-1 pre-wrap">' + escHtml(p.cmd) + '</pre>'
           + '<div class="small text-muted">' + escHtml(p.note) + '</div>'
           + '</div>';
    });
    h += '<div class="small text-muted">' + escHtml(t('sysPage.source', { source: r.source })) + '</div>';
    el.innerHTML = h;
}

/* The comparison with the inventory taken BEFORE. Without an inventory it does not fake a check. */
/*
 * Boot environments as an explained table: "bectl list" is unreadable for anyone who does not
 * already know what they are looking at, and this is the moment you decide what to delete.
 */
function beTable(be) {
    if (!be) return '';
    if (!be.success) {
        return '<div class="alert alert-secondary py-2 mt-3 mb-0"><i class="fas fa-circle-question me-1" aria-hidden="true"></i>'
             + '<strong>' + escHtml(t('sysPage.beNotListed')) + '</strong> ' + escHtml(be.error || '')
             + (be.output ? '<pre class="bg-dark text-light p-2 small mt-1 mb-0 pre-wrap">'
                + escHtml(be.output) + '</pre>' : '') + '</div>';
    }
    let h = '<h3 class="h6 mt-4 mb-1"><i class="fas fa-clock-rotate-left me-2" aria-hidden="true"></i>' + escHtml(t('sysPage.beTitle')) + '</h3>'
          + '<p class="small text-muted mb-2">' + escHtml(be.whatTheyAre) + '</p>'
          + '<div class="table-responsive"><table class="table table-cards table-sm align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('sysPage.beTitle')) + '</caption><thead class="table-light"><tr>'
          + '<th scope="col">' + escHtml(t('sysPage.beEnv')) + '</th><th scope="col">' + escHtml(t('sysPage.beWhat')) + '</th><th scope="col">' + escHtml(t('sysPage.state')) + '</th>'
          + '<th scope="col" class="text-end">' + escHtml(t('sysPage.beSpace')) + '</th><th scope="col">' + escHtml(t('sysPage.beCreated')) + '</th></tr></thead><tbody>';
    (be.environments || []).forEach(x => {
        const badge = x.inUse
            ? '<span class="badge bg-success">' + escHtml(t('sysPage.beInUse')) + '</span>'
            : (x.atReboot
               ? '<span class="badge bg-warning text-dark">' + escHtml(t('sysPage.beAtReboot')) + '</span>'
               : '<span class="badge bg-info text-dark">' + escHtml(t('sysPage.beSpare')) + '</span>');
        h += '<tr><td><code>' + escHtml(x.name) + '</code><br>'
           + '<span class="small text-muted">' + escHtml(x.origin) + '</span></td>'
           + '<td class="small">' + escHtml(x.explanation) + '</td>'
           + '<td>' + badge + '<br><span class="small text-muted">' + escHtml(x.why) + '</span></td>'
           + '<td class="text-end">' + escHtml(x.space) + '</td>'
           + '<td class="small">' + escHtml(x.created)
           + (x.deletable
              ? '<br><button class="btn btn-sm btn-outline-danger mt-1" data-action="beDelete" data-name="'
                + escHtml(x.name) + '"><i class="fas fa-trash me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.delete')) + '</button>'
              : '')
           + '</td></tr>';
    });
    return h + '</tbody></table></div>'
         + '<div class="alert alert-secondary py-2 small mb-0"><strong>' + escHtml(t('sysPage.beHowBack')) + '</strong> '
         + escHtml(be.howBack) + '<br><strong>' + escHtml(t('sysPage.beWhenDelete')) + '</strong> ' + escHtml(be.whenToDelete)
         + '</div>';
}

/*
 * The table on its own, without first having to run the final check: that one requires an
 * inventory, and the ways back are needed even when there is no inventory.
 */
async function beShow() {
    const el = document.getElementById('os-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readingBe'));
    el.innerHTML = beTable(await sysApi('be_list'));
}

async function beDelete(itemName) {
    if (!await panelConfirmDanger(t('sysPage.confirmBeDelete', { name: itemName }))) return;
    const el = document.getElementById('os-result');
    const r = await sysApi('be_delete', { confirm: 'DELETE', name: itemName });
    const box = document.createElement('div');
    box.className = 'alert alert-' + (r.success ? 'success' : 'danger') + ' py-2 mt-2';
    box.textContent = r.note || r.error || t('sysPage.unknownOutcome');
    el.appendChild(box);
    // The table is redrawn: after a deletion the old list is a lie.
    if (r.success) panelLater(beShow, 1200);
}

async function osVerify() {
    const el = document.getElementById('os-result');
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.comparing'));
    const r = await sysApi('os_verify');
    if (!r.success) {
        el.innerHTML = '<div class="alert alert-secondary py-2 mb-0"><i class="fas fa-circle-question me-1" aria-hidden="true"></i>'
            + escHtml(r.error) + '</div>';
        return;
    }
    let h = '<div class="alert alert-' + (r.allGood ? 'success' : 'danger') + ' py-2 mb-2">'
          + (r.allGood
             ? '<i class="fas fa-circle-check me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.allStillThere'))
             : '<i class="fas fa-triangle-exclamation me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.somethingChanged')))
          + ' <span class="small">' + escHtml(t('sysPage.comparedWith')) + ' <code>' + escHtml(r.inventory) + '</code></span></div>';
    (r.checkList || []).forEach(c => {
        h += '<div class="border rounded p-2 mb-2">'
           + '<div><span class="badge bg-' + (OS_LEVELS[c.level] || 'secondary') + ' me-2">'
           + escHtml(c.level === 'block' ? t('sysPage.badgeMissing') : c.level === 'ok' ? 'OK' : t('sysPage.badgeNote'))
           + '</span><strong>' + escHtml(c.title) + '</strong></div>'
           + '<div class="small text-muted mt-1">' + escHtml(c.detail) + '</div>'
           + (c.output ? '<pre class="bg-dark text-light p-2 small mt-1 mb-0 mh-200 overflow-auto pre-wrap">'
              + escHtml(c.output) + '</pre>' : '')
           + '</div>';
    });
    el.innerHTML = h + beTable(r.environments);
}

/*
 * The preparation: the only part that writes, and it writes only reversible things.
 * Background job followed here: freebsd-update fetch downloads and can last much
 * longer than the 125 seconds Cloudflare waits for the origin.
 */
async function osPrepare(targetVersion) {
    if (!await panelConfirm(t('sysPage.confirmPrepare'))) return;
    const el = document.getElementById('os-result');
    const pre = document.getElementById('os-log');
    pre.style.display = 'block';
    pre.textContent = '';
    el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.prepareStarted'));

    const startResult = await sysApi('os_prepare', { target: targetVersion, confirm: 'PREPARE' });
    if (!startResult.success || !startResult.jobId) {
        el.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(startResult.error || t('sysPage.couldNotStart')) + '</div>';
        return;
    }

    let alreadySeen = '';
    for (let i = 0; i < 1200; i++) {           // 1200 x 1.5 s = 30 minutes
        await new Promise(r => setTimeout(r, 1500));
        const s = await panelQuietly(() => sysApi('update_job_status', { jobId: startResult.jobId }));
        if (panelNoAnswer(s)) continue;           // nothing answered: asked again, the job goes on
        const j = s.job;
        if (!j) { sysLost(el, s, t('sysPage.lostPrepare.html', { job: escHtml(startResult.jobId) })); return; }
        // The log accumulates in its own element, which nobody redraws.
        const reg = j.consoleLog || '';
        if (reg.startsWith(alreadySeen)) pre.textContent += reg.slice(alreadySeen.length);
        else pre.textContent = reg;
        alreadySeen = reg;
        pre.scrollTop = pre.scrollHeight;

        el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>'
            + escHtml(t('sysPage.prepareProgress', { step: j.currentStep || 0, total: j.totalSteps || 5,
                                                 secs: j.elapsedSeconds || 0 }));

        if (j.status === 'completed' || j.status === 'error') {
            const res = j.result || {};
            el.innerHTML = '<div class="alert alert-' + (j.status === 'completed' ? 'success' : 'danger') + ' py-2 mb-2">'
                + (j.status === 'completed'
                   ? t('sysPage.prepareDone.html')
                   : '<strong>' + escHtml(t('sysPage.prepareStopped')) + '</strong> ' + escHtml(j.errorMessage || t('sysPage.noReason')))
                + '</div>'
                + (res.backCommand
                   ? '<div class="border rounded p-2 mb-0"><div class="small fw-semibold mb-1">'
                     + '<i class="fas fa-life-ring me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.wayBackAnytime')) + '</div>'
                     + '<code>' + escHtml(res.backCommand) + '</code>'
                     + (res.folder ? '<div class="small text-muted mt-1">' + escHtml(t('sysPage.copiesIn')) + ' <code>' + escHtml(res.folder) + '</code></div>' : '')
                     + '</div>'
                   : '');
            return;
        }
    }
    el.innerHTML = '<div class="alert alert-secondary py-2 mb-0">' + escHtml(t('sysPage.prepareTimeout')) + '</div>';
}

        // ---------- trusted proxy ranges ----------
        function proxyList(titleText, entries, cssClass) {
            if (!entries || !entries.length) return '';
            return '<div class="mb-2"><div class="small fw-semibold mb-1">' + escHtml(titleText) + '</div>'
                 + entries.map(c => '<span class="badge bg-' + cssClass + ' me-1 mb-1">' + escHtml(c) + '</span>').join('')
                 + '</div>';
        }

        // An instant of the server (UTC, ISO 8601) in the page's language.
        function proxyWhen(iso) {
            return panelDateTime(iso || '');
        }

        // Where the list in use comes from: Cloudflare's official lists (and when), or the panel's own.
        function proxySource(r) {
            return r.source === 'cloudflare.com' && r.updatedAt
                ? t('sysPage.proxyFromCloudflare.html', { date: escHtml(proxyWhen(r.updatedAt)) })
                : t('sysPage.proxyBuiltIn.html', { date: escHtml(r.builtInOn) });
        }

        // Every text with its key written in full: that is how I18nTest finds them in both languages.
        function proxyRefusal(code) {
            const family = String(code || '').endsWith('v6') ? 'IPv6' : 'IPv4';
            switch (String(code || '').replace(/_v[46]$/, '')) {
                case 'too_few': return t('sysPage.proxyRefused.tooFew', { family: family });
                case 'invalid': return t('sysPage.proxyRefused.invalid', { family: family });
                case 'too_wide': return t('sysPage.proxyRefused.tooWide', { family: family });
                case 'half_gone': return t('sysPage.proxyRefused.halfGone', { family: family });
                default: return String(code || '');
            }
        }

        // The last check, in a line: when, and whether it changed the list, could not read it, or did not take it.
        function proxyLast(l) {
            if (!l) return '<p class="small text-muted mb-2">' + escHtml(t('sysPage.proxyNeverChecked')) + '</p>';
            const date = proxyWhen(l.checkedAt);
            if (l.refused) return '<div class="alert alert-warning py-2 mb-2"><i class="fas fa-hand me-1" aria-hidden="true"></i>'
                + escHtml(t('sysPage.proxyRefused', { date: date, reason: proxyRefusal(l.refused) })) + '</div>';
            if (l.ok === false) return '<div class="alert alert-secondary py-2 mb-2"><i class="fas fa-circle-question me-1" aria-hidden="true"></i>'
                + escHtml(t('sysPage.proxyUnread', { date: date, error: l.errorWords || l.error || '?' })) + '</div>';
            return '<p class="small text-muted mb-2">' + escHtml(t('sysPage.proxyChecked', { date: date })) + '</p>';
        }

        // What the last check added and removed, family by family.
        function proxyChanges(l) {
            if (!l || !l.v4 || !l.v6) return '';
            return proxyList(t('sysPage.proxyAdded', { family: 'IPv4' }), l.v4.added, 'success')
                 + proxyList(t('sysPage.proxyAdded', { family: 'IPv6' }), l.v6.added, 'success')
                 + proxyList(t('sysPage.proxyRemoved', { family: 'IPv4' }), l.v4.removed, 'warning text-dark')
                 + proxyList(t('sysPage.proxyRemoved', { family: 'IPv6' }), l.v6.removed, 'warning text-dark');
        }

        // Lists kept aside because more than half of a family would go: what they change, and the button to take them.
        function proxyPending(r) {
            if (!r.pending) return '';
            return proxyChanges(r.last)
                 + '<div class="alert alert-info py-2 mb-2"><p class="mb-2">' + escHtml(t('sysPage.proxyPending')) + '</p>'
                 + '<button type="button" class="btn btn-sm btn-warning" data-action="proxyAccept">'
                 + '<i class="fas fa-check me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.proxyTake')) + '</button></div>';
        }

        // The new list taken: whether pf and nginx go by it too.
        function proxyInForce(r) {
            return r.behind ? '' : ' ' + escHtml(t('sysPage.proxyInForce'));
        }

        // pf or nginx did not take the list: said until they have it.
        function proxyBehind(r) {
            return r.behind ? '<div class="alert alert-warning py-2 mb-2" role="alert"><i class="fas fa-triangle-exclamation me-1" aria-hidden="true"></i>'
                + escHtml(t('sysPage.proxyBehind', { what: r.behind })) + '</div>' : '';
        }

        // The lists kept aside, taken after a person has looked at them (a recent confirmation, the audit log).
        async function proxyAccept() {
            if (!await panelConfirmDanger(t('sysPage.proxyTakeConfirm'))) return;
            const el = document.getElementById('proxy-result');
            const r = await sysApi('proxy_accept');
            if (!r.success) {
                el.insertAdjacentHTML('afterbegin', '<div class="alert alert-danger py-2 mb-2" role="alert">' + escHtml(r.error || '?') + '</div>');
                return;
            }
            panelPortRender(r.panelPort);
            const l = r.last || {};
            el.innerHTML = '<div class="alert alert-success py-2 mb-2" role="status"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
                + escHtml(t('sysPage.proxyTaken', { added: l.v4.added.length + l.v6.added.length, removed: l.v4.removed.length + l.v6.removed.length })) + proxyInForce(r) + '</div>' + proxyBehind(r)
                + proxyChanges(l)
                + '<p class="small text-muted mb-2">' + proxySource(r) + '</p>'
                + proxyList('Cloudflare IPv4 (' + r.v4.length + ')', r.v4, 'secondary')
                + proxyList('Cloudflare IPv6 (' + r.v6.length + ')', r.v6, 'secondary');
        }

        // The panel's port: only from Cloudflare, open because its name does not go through Cloudflare, or open by choice.
        function panelPortRender(pp) {
            const state = document.getElementById('panel-port-state');
            const input = document.getElementById('panel-port-cloudflare');
            if (!state || !input || !pp) return;
            const v = { port: pp.port, name: pp.name || '?' };
            state.textContent = pp.from === 'everyone' ? t('sysPage.panelPort.everyone', v)
                : pp.cloudflareOnly ? t('sysPage.panelPort.cloudflare', v)
                : pp.resolved === false ? t('sysPage.panelPort.unresolved', v)
                : !pp.viaCloudflare ? t('sysPage.panelPort.notVia', v)
                : t('sysPage.panelPort.notWritten', v);
            state.className = 'small mb-2 ' + (pp.cloudflareOnly ? 'text-success' : pp.from === 'everyone' ? 'text-warning-emphasis' : 'text-muted');
            input.checked = pp.from !== 'everyone';
            input.disabled = false;
        }

        async function panelPortSet(input) {
            const wanted = input.checked ? 'cloudflare' : 'everyone';
            input.disabled = true;
            let r;
            try { r = await sysApi('panel_port_from', { from: wanted }); } catch (e) { r = { success: false, error: e.message }; }
            if (!r || !r.success) {
                input.checked = !input.checked;
                input.disabled = false;
                document.getElementById('panel-port-state').textContent = (r && r.error) || '?';
                return;
            }
            panelPortRender(r);
        }

        async function proxyStatus() {
            const el = document.getElementById('proxy-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readingList'));
            const r = await sysApi('proxy_status');
            if (panelRefused(r, el)) return;
            panelPortRender(r.panelPort);
            el.innerHTML =
                '<p class="small text-muted mb-2">' + proxySource(r) + '</p>'
              + proxyLast(r.last)
              + proxyBehind(r)
              + proxyPending(r)
              + proxyList('Cloudflare IPv4 (' + r.v4.length + ')', r.v4, 'secondary')
              + proxyList('Cloudflare IPv6 (' + r.v6.length + ')', r.v6, 'secondary')
              + '<p class="small text-muted mb-0">' + escHtml(t('sysPage.proxyOutside')) + '</p>';
        }

        async function proxyCheck() {
            const el = document.getElementById('proxy-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.downloadingLists'));
            const r = await sysApi('proxy_check');
            if (panelRefused(r, el)) return;
            panelPortRender(r.panelPort);
            const l = r.last || {};
            let head;
            if (r.justChecked) head = '<p class="small text-muted mb-2">' + escHtml(t('sysPage.proxyJustChecked')) + '</p>' + proxyLast(r.last);
            else if (l.ok === false || l.refused) head = proxyLast(l);
            else if (r.changed) head = '<div class="alert alert-success py-2 mb-2"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
                + escHtml(t('sysPage.proxyUpdated', { added: (l.v4.added.length + l.v6.added.length), removed: (l.v4.removed.length + l.v6.removed.length) })) + proxyInForce(r) + '</div>';
            else head = '<div class="alert alert-success py-2 mb-2"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
                + escHtml(t('sysPage.proxyUnchanged')) + '</div>';
            el.innerHTML = head + proxyBehind(r) + (r.pending ? proxyPending(r) : r.justChecked ? '' : proxyChanges(l))
              + '<p class="small text-muted mb-2">' + proxySource(r) + '</p>'
              + proxyList('Cloudflare IPv4 (' + r.v4.length + ')', r.v4, 'secondary')
              + proxyList('Cloudflare IPv6 (' + r.v6.length + ')', r.v6, 'secondary')
              + '<p class="small text-muted mb-0">' + t('sysPage.proxySources.html', { url4: escHtml(r.urlV4), url6: escHtml(r.urlV6) }) + '</p>';
        }

        document.addEventListener('DOMContentLoaded', () => {
            const input = document.getElementById('panel-port-cloudflare');
            if (input) input.addEventListener('change', () => panelPortSet(input));
            const http = document.getElementById('http-redirect');
            if (http) http.addEventListener('change', () => httpRedirectSet(http));
        });

        // Port 80: closed (the default), or open only to send http:// to https://. The switch, nginx and pf must agree.
        function httpRedirectRender(h) {
            const state = document.getElementById('http-redirect-state');
            const input = document.getElementById('http-redirect');
            if (!state || !input || !h || !h.success) return;
            const families = [h.ipv4 ? 'IPv4' : null, h.ipv6 ? 'IPv6' : null].filter(Boolean).join(' + ');
            const agrees = h.on ? (h.listening && h.pfOpen) : (!h.listening && !h.pfOpen);
            state.textContent = !agrees
                ? t('sysPage.http.mismatch', { listening: h.listening ? t('common.yes') : t('common.no'), pf: h.pfOpen ? t('common.yes') : t('common.no') })
                : h.on ? t('sysPage.http.on', { families: families }) : t('sysPage.http.off');
            state.className = 'small mb-2 ' + (!agrees ? 'text-warning-emphasis' : h.on ? 'text-success' : 'text-muted');
            input.checked = !!h.on;
            input.disabled = false;
        }

        async function httpRedirectLoad() {
            let r;
            try { r = await sysApi('http_redirect_status'); } catch (e) { return; }
            // Refused: said, and the switch stays off limits (it is drawn only from a state the server read).
            if (panelRefused(r)) return;
            httpRedirectRender(r);
        }

        async function httpRedirectSet(input) {
            input.disabled = true;
            let r;
            try { r = await sysApi('http_redirect', { on: input.checked }); } catch (e) { r = { success: false, error: e.message }; }
            if (!r || !r.success) {
                input.checked = !input.checked;
                input.disabled = false;
                document.getElementById('http-redirect-state').textContent = (r && r.error) || '?';
                return;
            }
            httpRedirectRender(r);
        }

        // ---------- the limits of each site (rctl): on, written and waiting for a restart, or not ready ----------
        async function limitsStatus() {
            const el = document.getElementById('limits-result');
            if (!el) return;
            let r;
            try { r = await sysApi('site_limits_status'); } catch (e) { r = { success: false, error: e.message }; }
            if (panelRefused(r || {}, el)) return;
            // A count not read is - (MAIL-PARITY.md stage 6): never 0 sites, 0 rules or half of one processor.
            const what = t('serverPage.limits.what', { processes: shownCount(r.maxProcesses), cpu: shownCount(r.cpuPercent), processors: shownCount(r.processors) });
            let h;
            if (r.accounting) {
                h = '<div class="alert alert-success py-2 mb-0"><i class="fas fa-circle-check me-1" aria-hidden="true"></i>'
                  + escHtml(t('serverPage.limits.on', { sites: shownCount(r.sites), rules: shownCount(r.rules) })) + ' ' + escHtml(what) + '</div>';
            } else if (r.waitingForRestart) {
                h = '<div class="alert alert-warning py-2 mb-2"><i class="fas fa-clock me-1" aria-hidden="true"></i>'
                  + escHtml(t('serverPage.limits.waiting', { file: r.loaderFile })) + ' ' + escHtml(what) + '</div>'
                  + '<button class="btn btn-sm btn-outline-danger" data-action="limitsRestart"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>'
                  + escHtml(t('serverPage.limits.restart')) + '</button>';
            } else {
                h = '<div class="alert alert-secondary py-2 mb-0"><i class="fas fa-circle-info me-1" aria-hidden="true"></i>'
                  + escHtml(t('serverPage.limits.notReady')) + '</div>';
            }
            el.innerHTML = h;
        }
        // The restart the limits wait for is the one above: its preview, with what stops and comes back.
        function limitsRestart() {
            const card = document.getElementById('reb-result');
            if (card) card.scrollIntoView({ behavior: panelScrollBehavior(), block: 'center' });
            rebootPreview();
        }
        document.addEventListener('DOMContentLoaded', () => { if (document.getElementById('limits-result')) limitsStatus(); });

        // ---------- server restart ----------
        async function rebootPreview() {
            const el = document.getElementById('reb-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.lookingWhatHappens'));
            const r = await sysApi('reboot_preview');
            if (panelRefused(r, el)) return;

            let h = '';
            if (r.reason) h += '<div class="alert alert-warning py-2 mb-2"><i class="fas fa-circle-info me-1" aria-hidden="true"></i>' + escHtml(r.reason) + '</div>';
            if (r.alreadyScheduled) {
                h += '<div class="alert alert-info py-2 mb-2"><i class="fas fa-clock me-1" aria-hidden="true"></i>'
                   + t('sysPage.rebootScheduled.html', { pid: escHtml(r.alreadyScheduled),
                         cmd: r.pendingCommand ? ': <code>' + escHtml(r.pendingCommand) + '</code>' : '' }) + '</div>';
            }
            h += '<div class="table-responsive"><table class="table table-sm align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('serverPage.reboot.title')) + '</caption><tbody>'
               + sysRow(escHtml(t('sysPage.panelAfterRebootRow')), r.rcActive
                    // No HTML entities inside `rcMark`: the text goes through escHtml() and would come out
                    // written literally.
                    ? rcMark(true, (r.rcTried ? t('sysPage.comesBackTested') : t('sysPage.comesBackUntested')))
                    : rcMark(false, t('sysPage.doesNotComeBack')))
               + sysRow(escHtml(t('sysPage.shutdownBlock')), r.noshutdown
                    ? rcMark(false, t('sysPage.noshutdownExists'))
                    : rcMark(true, t('sysPage.none')))
               + '</tbody></table></div>';
            if ((r.services || []).length) {
                h += '<div class="small fw-semibold mb-1">' + escHtml(t('sysPage.stopAndRestart')) + '</div><div class="mb-2">'
                   + r.services.map(s => '<span class="badge bg-secondary me-1 mb-1">' + escHtml(s.name) + '</span>').join('')
                   + '</div>';
            }
            h += '<div class="small text-muted mb-2">' + escHtml(r.effect) + '</div>';

            if (!r.rcActive) {
                h += '<div class="alert alert-danger py-2 mb-0"><i class="fas fa-hand me-1" aria-hidden="true"></i>'
                   + t('sysPage.noRebootButton.html') + '</div>';
            } else if (r.noshutdown) {
                h += '<div class="alert alert-danger py-2 mb-0"><i class="fas fa-hand me-1" aria-hidden="true"></i>'
                   + t('sysPage.noshutdown.html') + '</div>';
            } else if (r.busy) {
                // A job running: the restart would cut it off halfway, and the server refuses it anyway.
                h += '<div class="alert alert-danger py-2 mb-0"><i class="fas fa-hand me-1" aria-hidden="true"></i>'
                   + escHtml(r.busyNote) + '</div>';
            } else {
                h += '<div class="d-flex align-items-center gap-2">'
                   + '<select id="reb-minutes" class="form-select form-select-sm w-auto" aria-label="' + escHtml(t('sysPage.rebootWhen')) + '">'
                   + [1, 5, 15].map(m => '<option value="' + m + '">' + escHtml(tn('sysPage.inMinutes', m)) + '</option>').join('')
                   + '</select>'
                   + '<button class="btn btn-danger" data-action="rebootNow"><i class="fas fa-rotate-right me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.rebootServer')) + '</button>'
                   + '</div>'
                   + '<div class="small text-muted mt-2">' + escHtml(t('sysPage.rebootLocksPanel')) + '</div>';
            }
            el.innerHTML = h;
        }

        async function rebootNow() {
            if (!await panelConfirmDanger(t('sysPage.confirmReboot'))) return;
            const el = document.getElementById('reb-result');
            const m = parseInt(document.getElementById('reb-minutes').value, 10) || 1;
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.schedulingReboot'));
            const r = await sysApi('reboot_now', { confirm: 'REBOOT THE SERVER', minutes: m });
            el.innerHTML = '<div class="alert alert-' + (r.success ? 'warning' : 'danger') + ' py-2 mb-0">'
                + (r.success
                   ? '<i class="fas fa-clock me-1" aria-hidden="true"></i>' + escHtml(r.note)
                     + ' ' + escHtml(t('sysPage.rebootComesBack')) + ' ' + escHtml(t('sysPage.rebootLocksPanel'))
                   : '<strong>' + escHtml(t('sysPage.notRebooted')) + '</strong> ' + escHtml(r.error))
                + (r.output ? '<pre class="bg-dark text-light p-2 small mt-2 mb-0 pre-wrap">' + escHtml(r.output) + '</pre>' : '')
                + '</div>';
        }

        async function rebootCancel() {
            const el = document.getElementById('reb-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.lookingForReboot'));
            const r = await sysApi('reboot_cancel');
            el.innerHTML = '<div class="alert alert-' + (r.success ? (r.wasThere ? 'success' : 'secondary') : 'danger')
                + ' py-2 mb-0">' + escHtml(r.note || r.error) + '</div>';
        }

        // ---------- panel autostart (rc.d) ----------
        function rcMark(isTrue, textValue) {
            return '<span class="badge bg-' + (isTrue ? 'success' : 'secondary') + '">' + escHtml(textValue) + '</span>';
        }

        async function rcStatus() {
            const el = document.getElementById('rc-result'), pre = document.getElementById('rc-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readingService'));
            const r = await sysApi('rc_status');
            if (panelRefused(r, el)) return;
            pre.style.display = r.rcvar ? 'block' : 'none';
            pre.textContent = r.rcvar || '';
            el.innerHTML =
                '<div class="table-responsive"><table class="table table-sm align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('serverPage.rc.title')) + '</caption><tbody>'
              + '<tr><th scope="row" class="w-17rem">' + escHtml(t('sysPage.rcScript')) + '</th><td><code>' + escHtml(r.path) + '</code> '
              + rcMark(r.exists, (r.exists ? t('sysPage.present') : t('sysPage.absent'))) + '</td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.enabledAtBoot')) + '</th><td>'
              + rcMark(r.on, r.enabled ? (r.name + '_enable=' + r.enabled) : t('sysPage.notSet')) + '</td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.testedOnce')) + '</th><td>'
              // The text passed to `rcMark` ends up inside escHtml(): no HTML entities here,
              // they would come out written literally instead of becoming the accented letter.
              + rcMark(r.tried, r.tried ? ('pid ' + r.pid) : t('sysPage.neverStarted')) + '</td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.workDir')) + '</th><td><code>' + escHtml(r.dir) + '</code></td></tr>'
              + '<tr><th scope="row">Jar</th><td><code>' + escHtml(r.jar) + '</code></td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.version')) + '</th><td>' + (r.version ? '<code>' + escHtml(r.version) + '</code>' : escHtml(t('sysPage.versionUnknown'))) + '</td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.log')) + '</th><td><code>' + escHtml(r.log) + '</code></td></tr>'
              + '</tbody></table></div>'
              + '<div class="alert alert-' + (r.exists && r.on && r.tried ? 'success' : 'warning')
              + ' py-2 mb-0">' + escHtml(r.summary) + '</div>'
              + (r.warning ? '<div class="alert alert-danger py-2 mt-2 mb-0"><i class="fas fa-triangle-exclamation me-1" aria-hidden="true"></i>'
                            + escHtml(r.warning) + '</div>' : '');
        }

        async function rcPrev() {
            const el = document.getElementById('rc-result'), pre = document.getElementById('rc-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.preparingScript'));
            const r = await sysApi('rc_preview');
            if (panelRefused(r, el)) return;
            pre.style.display = 'block';
            pre.textContent = r.text;
            el.innerHTML =
                '<p class="small text-muted mb-2">' + t('sysPage.rcExact.html', { path: escHtml(r.path) }) + '</p>'
              + '<div class="table-responsive"><table class="table table-sm mb-2"><caption class="visually-hidden">' + escHtml(t('serverPage.rc.title')) + '</caption><tbody>'
              + '<tr><th scope="row" class="w-17rem">' + escHtml(t('sysPage.workDir')) + '</th><td><code>' + escHtml(r.dir) + '</code></td></tr>'
              + '<tr><th scope="row">Java</th><td><code>' + escHtml(r.java) + '</code></td></tr>'
              + '<tr><th scope="row">Jar</th><td><code>' + escHtml(r.jar) + '</code></td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.log')) + '</th><td><code>' + escHtml(r.log) + '</code></td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.alreadyInstalled')) + '</th><td>' + escHtml((r.exists ? t('common.yes') : t('common.no')))
              + (r.enabled ? ' &mdash; ' + escHtml(r.name) + '_enable=' + escHtml(r.enabled) : '') + '</td></tr>'
              + '</tbody></table></div>'
              + (r.warning ? '<div class="alert alert-danger py-2"><i class="fas fa-triangle-exclamation me-1" aria-hidden="true"></i>'
                            + escHtml(r.warning) + '</div>' : '')
              + '<div class="alert alert-info py-2">' + t('sysPage.rcNotStarted.html') + '</div>'
              + '<button class="btn btn-warning" data-action="rcGo"><i class="fas fa-power-off me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.installEnable')) + '</button>';
        }

        async function rcGo() {
            if (!await panelConfirm(t('sysPage.confirmRcInstall'))) return;
            const el = document.getElementById('rc-result'), pre = document.getElementById('rc-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.installing'));
            const r = await sysApi('rc_install', { confirm: 'INSTALL RC' });
            if (!r.success) { el.innerHTML = '<div class="alert alert-danger py-2 mb-0" role="alert">' + escHtml(r.error) + '</div>'; return; }
            pre.style.display = 'block';
            pre.textContent = 'service ' + r.name + ' rcvar:\n' + (r.rcvar || '');
            el.innerHTML = '<div class="alert alert-' + (r.loaded ? 'success' : 'warning') + ' py-2 mb-0">'
                + (r.loaded
                   ? t('sysPage.rcInstalled.html', { var: escHtml(r.name) + '_enable=' + escHtml(r.enabledNow) }) + ' '
                   : t('sysPage.rcInstalledOdd.html') + ' ')
                + escHtml(r.note) + '</div>';
        }

        async function rcRemovePreview() {
            const el = document.getElementById('rc-result'), pre = document.getElementById('rc-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.lookingWhatToRemove'));
            const r = await sysApi('rc_remove_preview');
            if (panelRefused(r, el)) return;
            pre.style.display = 'none';
            if (!r.todoList) {
                el.innerHTML = '<div class="alert alert-secondary py-2 mb-0">' + escHtml(r.note) + '</div>';
                return;
            }
            el.innerHTML =
                '<div class="table-responsive"><table class="table table-sm mb-2"><caption class="visually-hidden">' + escHtml(t('serverPage.rc.title')) + '</caption><tbody>'
              + '<tr><th scope="row" class="w-17rem">' + escHtml(t('sysPage.wouldDelete')) + '</th><td><code>' + escHtml(r.path) + '</code></td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.wouldUnset')) + '</th><td><code>' + escHtml(r.name) + '_enable</code> '
              + escHtml(r.enabled ? t('sysPage.nowIs', { value: r.enabled }) : t('sysPage.notSetFem')) + '</td></tr>'
              + '<tr><th scope="row">' + escHtml(t('sysPage.backupCopy')) + '</th><td><code>' + escHtml(r.copy) + '</code></td></tr>'
              + '</tbody></table></div>'
              + '<div class="alert alert-warning py-2">' + escHtml(r.effect) + '</div>'
              + '<button class="btn btn-danger" data-action="rcRemove"><i class="fas fa-trash-can me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.removeAutostart')) + '</button>';
        }

        async function rcRemove() {
            if (!await panelConfirmDanger(t('sysPage.confirmRcRemove'))) return;
            const el = document.getElementById('rc-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.removing'));
            const r = await sysApi('rc_remove', { confirm: 'REMOVE RC' });
            el.innerHTML = '<div class="alert alert-' + (r.success ? 'success' : 'danger') + ' py-2 mb-0">'
                + (r.success ? '' : '<strong>' + escHtml(r.error) + '</strong> ')
                + escHtml(r.note || r.error) + '</div>';
        }

        // ---------- the access guard (fail2ban) ----------
        // Eight conditions, each with its own sign: "installed" is not "protected", and the
        // row that counts is the last one. The sign always carries the word next to the color (r9).
        function f2bRow(itemName, ok, detailText) {
            return '<tr><th scope="row" class="w-17rem">' + escHtml(itemName) + '</th><td>'
                 + '<span class="badge bg-' + (ok ? 'success' : 'danger') + ' me-2">'
                 + escHtml(ok ? t('sysPage.present') : t('sysPage.absent')) + '</span>'
                 + (detailText ? '<code>' + escHtml(detailText) + '</code>' : '') + '</td></tr>';
        }

        function f2bTable(r) {
            return '<div class="table-responsive"><table class="table table-sm align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('serverPage.f2b.title')) + '</caption><tbody>'
              + f2bRow(t('sysPage.f2bPackage'), r.installed, r.package)
              + f2bRow(t('sysPage.f2bEnabled'), r.enabled, r.enabledValue)
              + f2bRow(t('sysPage.f2bRunning'), r.running, '')
              + f2bRow(t('sysPage.f2bFilter'), r.filter, r.filterPath)
              + f2bRow(t('sysPage.f2bJail'), r.jail, r.jailPath + ' [' + r.jailName + ']')
              + f2bRow(t('sysPage.f2bLog'), r.log, r.logPath)
              + f2bRow(t('sysPage.f2bPf'), r.pfRunning, r.pfConf)
              + f2bRow(t('sysPage.f2bAnchor'), r.pfAnchorLoaded, 'anchor "f2b/*"')
              + '</tbody></table></div>'
              + '<div class="alert alert-' + (r.protected ? 'success' : 'danger') + ' py-2 mb-0">'
              + '<i class="fas fa-' + (r.protected ? 'shield-halved' : 'triangle-exclamation')
              + ' me-1" aria-hidden="true"></i><strong>'
              + escHtml(r.protected ? t('sysPage.f2bProtected') : t('sysPage.f2bNotProtected')) + '</strong>'
              + (r.protected ? '' : ' ' + escHtml(t('sysPage.f2bMissing', { list: (r.missing || []).join(', ') })))
              + '</div>'
              + '<p class="small text-muted mb-0 mt-2">' + escHtml(t('sysPage.f2bBanned')) + ': '
              + (!Array.isArray(r.banned) ? escHtml(t('sysPage.f2bBannedNotRead'))
                 : r.banned.length ? r.banned.map(ip => '<code>' + escHtml(ip) + '</code>').join(' ')
                                   : escHtml(t('sysPage.f2bNobody'))) + '</p>';
        }

        async function f2bStatus() {
            const el = document.getElementById('f2b-result'), pre = document.getElementById('f2b-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bReading'));
            const r = await sysApi('f2b_status');
            if (panelRefused(r, el)) return;
            pre.style.display = r.jailStatus ? 'block' : 'none';
            pre.textContent = r.jailStatus || '';
            el.innerHTML = f2bTable(r);
        }

        async function f2bPrev() {
            const el = document.getElementById('f2b-result'), pre = document.getElementById('f2b-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bPreparing'));
            const r = await sysApi('f2b_preview');
            if (panelRefused(r, el)) return;
            pre.style.display = 'block';
            pre.textContent = r.filterText + '\n' + r.jailText;
            const steps = r.steps || [];
            el.innerHTML =
                (r.before ? f2bTable(r.before) : '')
              + '<h3 class="h6 mt-3"><i class="fas fa-list-check me-2" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bWouldDo')) + '</h3>'
              + (steps.length
                 ? '<ul class="small mb-2">' + steps.map(x => '<li><code>' + escHtml(x) + '</code></li>').join('') + '</ul>'
                 : '<div class="alert alert-secondary py-2">' + escHtml(t('sysPage.f2bNothingToDo')) + '</div>')
              + (steps.length
                 ? '<button class="btn btn-warning" data-action="f2bGo"><i class="fas fa-shield-halved me-1" aria-hidden="true"></i>'
                   + escHtml(t('sysPage.f2bInstallBtn')) + '</button>'
                 : '');
        }

        async function f2bGo() {
            if (!await panelConfirm(t('sysPage.confirmF2bInstall'))) return;
            const el = document.getElementById('f2b-result'), pre = document.getElementById('f2b-log');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bInstalling'));
            const r = await sysApi('f2b_install', { confirm: 'INSTALL FAIL2BAN' });
            // Refused before any step (another job, the session): said, not drawn as an installation half done.
            if (!(r.steps || []).length && panelRefused(r, el)) return;
            pre.style.display = 'block';
            pre.textContent = (r.steps || []).map(x => (x.ok ? '[ok]   ' : '[NO]   ') + x.step + ': ' + x.detail).join('\n');
            el.innerHTML = '<div class="alert alert-' + (r.success ? 'success' : 'warning') + ' py-2 mb-2">'
                + (r.success ? '<i class="fas fa-shield-halved me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.f2bDone'))
                             : '<strong>' + escHtml(t('sysPage.f2bHalfDone')) + '</strong> ' + escHtml(r.error))
                + '</div>'
                + (r.after ? f2bTable(r.after) : '');
        }

        // ================= the packages overview =================
        // One single table: installed and catalog version, vulnerabilities with the verdict on the fix, the lock and its
        // button. The updates are steps of "Update everything" (update-center.js), not buttons of a row. It loads by itself.

        /* The verdict on the vulnerabilities, in one word and one color. */
        function pkVulnBadge(v) {
            if (!v) return '<span class="text-muted small">' + escHtml(t('pkgs.noVuln')) + '</span>';
            const m = { 'fixed-by-upgrade': ['bg-warning text-dark', 'pkgs.v.fixable'],
                        'upgrade-not-enough': ['bg-danger', 'pkgs.v.notEnough'],
                        'fix-outside-branch': ['bg-danger', 'pkgs.v.outOfBranch'],
                        'fix-not-stated': ['bg-danger', 'pkgs.v.unknown'],
                        'no-fix': ['bg-danger', 'pkgs.v.noFix'] }[v.verdict] || ['bg-secondary', 'pkgs.v.unknown'];
            return '<span class="badge ' + m[0] + '"><i class="fas fa-bug me-1" aria-hidden="true"></i>' + escHtml(t(m[1])) + '</span>';
        }

        /* The detail of a row: the why of the vulnerabilities, the CVEs, the warning. */
        function pkDetail(p) {
            let h = '';
            if (p.vuln) {
                h += '<div class="small mb-1">' + escHtml(p.vuln.explanation || '') + '</div>';
                (p.vuln.issues || []).forEach(x => {
                    const url = String(x.url || '');
                    const cves = (x.cve || []).join(', ') || 'VuXML';
                    h += '<div class="small">' + (url.indexOf('https://') === 0
                            ? '<a href="' + escHtml(url) + '" target="_blank" rel="noopener noreferrer">' + escHtml(cves) + '</a>'
                            : '<code>' + escHtml(cves) + '</code>') + ' &mdash; ' + escHtml(x.description || '') + '</div>';
                });
            }
            if (p.advisory && p.advisory.text) h += '<div class="small mt-1"><i class="fas fa-circle-info me-1" aria-hidden="true"></i>' + escHtml(p.advisory.text) + '</div>';
            if (p.whyNot) h += '<div class="small mt-1 text-danger"><i class="fas fa-hand me-1" aria-hidden="true"></i>' + escHtml(p.whyNot) + '</div>';
            if (p.panelRestart) h += '<div class="small mt-1 text-warning"><i class="fas fa-rotate me-1" aria-hidden="true"></i>' + escHtml(p.panelRestart) + '</div>';
            return h;
        }

        async function pkOverview() {
            const el = document.getElementById('pk-body');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('pkgs.loading'));
            let r;
            try { r = await sysApi('packages_overview'); }
            catch (e) { r = { success: false, error: t('common.networkError', { message: e.message }) }; }
            // The "Update the server" card reads the same answer (update-center.js), refused or not.
            document.dispatchEvent(new CustomEvent('upd:packages', { detail: r }));
            if (panelRefused(r, el)) return;
            const s = r.summary || {};
            // A count not read (null) is "-" in grey, never 0 in green (MAIL-PARITY.md stage 6).
            const known = v => typeof v === 'number';
            let h = '<div class="d-flex flex-wrap gap-1 mb-2">'
                  + '<span class="badge ' + (!known(s.updates) ? 'bg-secondary' : s.updates ? 'bg-primary' : 'bg-success') + '">' + escHtml(tnShown('pkgs.sum.updates', s.updates)) + '</span>'
                  + '<span class="badge ' + (!known(s.vulnerable) ? 'bg-secondary' : s.vulnerable ? 'bg-danger' : 'bg-success') + '">' + escHtml(tnShown('pkgs.sum.vulnerable', s.vulnerable)) + '</span>'
                  + (s.fixable ? '<span class="badge bg-warning text-dark">' + escHtml(tn('pkgs.sum.fixable', s.fixable)) + '</span>' : '')
                  + '<span class="badge bg-secondary"><i class="fas fa-lock me-1" aria-hidden="true"></i>' + escHtml(tnShown('pkgs.sum.locked', s.locked)) + '</span></div>';
            if (s.panelRestart) h += '<div class="alert alert-warning py-2 small"><i class="fas fa-rotate me-1" aria-hidden="true"></i>' + escHtml(t('pkgs.panelRestart')) + '</div>';
            if (r.catalogError) h += '<div class="alert alert-danger py-2 small" role="alert">' + escHtml(t('pkgs.catalogError', { error: r.catalogError })) + '</div>';
            if (r.vulnError) h += '<div class="alert alert-secondary py-2 small" role="alert">' + escHtml(t('pkgs.vulnError', { error: r.vulnError })) + '</div>';
            if (s.stackUnlocked > 0) {
                h += '<div class="alert alert-warning py-2 small d-flex flex-wrap align-items-center gap-2"><span><i class="fas fa-lock-open me-1" aria-hidden="true"></i>'
                   + escHtml(tn('pkgs.stackUnlocked', s.stackUnlocked)) + '</span>'
                   + '<button type="button" class="btn btn-sm btn-success" data-action="pkgLockAll" data-lock="true"><i class="fas fa-lock me-1" aria-hidden="true"></i>' + escHtml(t('pkgs.bulk.lockAll')) + '</button></div>';
            }
            h += '<div class="table-responsive"><table class="table table-cards table-sm align-middle mb-2"><caption class="visually-hidden">' + escHtml(t('pkgs.title')) + '</caption><thead class="table-light"><tr>'
               + '<th scope="col">' + escHtml(t('pkgs.colPackage')) + '</th><th scope="col">' + escHtml(t('pkgs.colInstalled')) + '</th><th scope="col">' + escHtml(t('pkgs.colAvailable')) + '</th>'
               + '<th scope="col">' + escHtml(t('pkgs.colSecurity')) + '</th><th scope="col">' + escHtml(t('pkgs.colLock')) + '</th><th scope="col"><span class="visually-hidden">' + escHtml(t('common.actions')) + '</span></th></tr></thead><tbody>';
            (r.packages || []).forEach((p, i) => {
                const det = pkDetail(p);
                let actionsBox = '';
                if (p.leftover) {
                    actionsBox += '<button type="button" class="btn btn-sm btn-outline-danger me-1 mb-1 text-nowrap" data-pkg="' + escHtml(p.name) + '" data-action="pkgRemoveLeftover">'
                            + '<i class="fas fa-trash me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.removeLeftover')) + '</button>';
                } else if (p.update && !p.canUpdate) {
                    // Updated by "Update everything" (the card above); a package held back says so, its reason in the details.
                    actionsBox += '<span class="badge bg-secondary me-1 mb-1"><i class="fas fa-hand me-1" aria-hidden="true"></i>' + escHtml(t('pkgs.heldBack')) + '</span>';
                }
                if (!p.leftover) {
                    actionsBox += '<button type="button" class="btn btn-sm btn-outline-secondary mb-1 text-nowrap" data-pkg="' + escHtml(p.name) + '" data-lock="' + (p.locked ? '0' : '1') + '" data-action="pkLock">'
                            + '<i class="fas ' + (p.locked ? 'fa-lock-open' : 'fa-lock') + ' me-1" aria-hidden="true"></i>' + escHtml(p.locked ? t('pkgs.unlock') : t('pkgs.lock')) + '</button>';
                }
                h += '<tr' + (p.vuln ? ' class="table-danger"' : '') + '>'
                   + '<td data-label="' + escHtml(t('pkgs.colPackage')) + '"><code>' + escHtml(p.name) + '</code>'
                   + (p.role ? '<div class="small text-muted">' + escHtml(p.role) + '</div>' : '')
                   + (p.inUse ? '<span class="badge bg-info text-dark"><i class="fas fa-gear me-1" aria-hidden="true"></i>' + escHtml(p.inUse) + '</span>' : '') + '</td>'
                   + '<td data-label="' + escHtml(t('pkgs.colInstalled')) + '" class="small">' + escHtml(p.installed) + '</td>'
                   + '<td data-label="' + escHtml(t('pkgs.colAvailable')) + '" class="small">' + (p.update ? '<strong>' + escHtml(p.available) + '</strong>'
                        + (p.majorJump ? ' <span class="badge bg-danger">' + escHtml(t('sysPage.majorJump')) + '</span>' : '')
                        : '<span class="text-muted">' + escHtml(p.availableUnknown ? '-' : t('pkgs.upToDate')) + '</span>') + '</td>'
                   + '<td data-label="' + escHtml(t('pkgs.colSecurity')) + '">' + (p.vulnUnknown ? '<span class="text-muted small">-</span>' : pkVulnBadge(p.vuln))
                   + (det ? ' <button type="button" class="btn btn-link btn-sm p-0 ms-1 align-baseline" aria-expanded="false" aria-controls="pk-det-' + i + '" data-action="pkDet" data-index="' + i + '"><i class="fas fa-circle-info me-1" aria-hidden="true"></i>' + escHtml(t('pkgs.details')) + '</button>' : '') + '</td>'
                   + '<td data-label="' + escHtml(t('pkgs.colLock')) + '"><span class="badge ' + (p.locked ? 'bg-success' : 'bg-warning text-dark') + '"><i class="fas '
                   + (p.locked ? 'fa-lock' : 'fa-lock-open') + ' me-1" aria-hidden="true"></i>' + escHtml(p.locked ? t('pkgs.locked') : t('pkgs.unlocked')) + '</span></td>'
                   + '<td class="text-end">' + actionsBox + '</td></tr>';
                if (det) h += '<tr id="pk-det-' + i + '" hidden><td colspan="6" class="small">' + det + '</td></tr>';
            });
            h += '</tbody></table></div>';
            if ((r.others || []).length) {
                h += '<details class="small"><summary>' + escHtml(tn('pkgs.others', r.others.length)) + '</summary>'
                   + '<p class="text-muted mt-2 mb-1">' + escHtml(t('pkgs.othersHint')) + '</p><ul class="mb-0">'
                   + r.others.map(o => '<li><code>' + escHtml(o.name) + '</code> ' + escHtml(o.installed) + ' &rarr; ' + escHtml(o.available) + '</li>').join('')
                   + '</ul></details>';
            }
            el.innerHTML = h;
        }

        function pkDet(btn, i) {
            const row = document.getElementById('pk-det-' + i);
            if (!row) return;
            row.hidden = !row.hidden;
            btn.setAttribute('aria-expanded', String(!row.hidden));
        }

        async function pkLock(name, lock) {
            const el = document.getElementById('pkg-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(lock ? t('sysPage.locking') : t('sysPage.unlocking'));
            const r = await sysApi('packages_lock', { lock: lock, package: name });
            el.innerHTML = r.success
                ? '<div class="small text-success">' + escHtml((r.output || '').trim()) + '</div>'
                : '<div class="small text-danger">' + escHtml(r.error || t('common.unknownError')) + '</div>';
            pkOverview();
        }

        document.addEventListener('DOMContentLoaded', () => { if (document.getElementById('pk-body')) pkOverview(); });

        async function pkgLockAll(lock) {
            if (!lock && !await panelConfirm(t('sysPage.confirmUnlockAll'))) return;
            const el = document.getElementById('pkg-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml((lock ? t('sysPage.locking') : t('sysPage.unlocking')));
            const r = await sysApi('packages_lock', { lock: lock });
            // Refused: the server's words, never "0 packages changed"; pkg's own output under them if it ran.
            if (panelRefused(r, el)) {
                if (r.output) el.insertAdjacentHTML('beforeend', '<pre class="bg-dark text-light p-2 small mt-2">' + escHtml(r.output) + '</pre>');
            } else {
                el.innerHTML = '<div class="text-success mb-1">' + escHtml(tn('sysPage.packagesChanged', r.changed || 0)) + '</div>'
                    + '<pre class="bg-dark text-light p-2 small">' + escHtml(r.output || '') + '</pre>';
            }
            panelLater(pkOverview, 500);
        }

        async function pkgRemoveLeftover(name) {
            if (!await panelConfirmDanger(t('sysPage.confirmRemoveLeftover', { name: name }))) return;
            const el = document.getElementById('pkg-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.removingName', { name: name }));
            const r = await sysApi('remove_leftover', { package: name });
            el.innerHTML = '<div class="text-' + (r.success ? 'success' : 'danger') + ' mb-1">'
                + escHtml(r.success ? t('sysPage.removedName', { name: name }) : r.error) + '</div>'
                + '<pre class="bg-dark text-light p-2 small">' + escHtml(r.output || '') + '</pre>';
            panelLater(pkOverview, 800);
        }


        // ================= periodic report by email =================

        function reportValue(id) { const e = document.getElementById(id); return e ? e.value : ''; }

        /* The saved settings. The password never comes back: in its place a yes/no. */
        async function reportLoad() {
            const el = document.getElementById('report-result');
            el.innerHTML = '<i class="fas fa-spinner fa-spin me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.readingSettings'));
            const r = await sysApi('report_status');
            if (panelRefused(r, el)) return;
            const sel = (v, x) => v === x ? ' selected' : '';
            el.innerHTML =
                '<div class="alert alert-' + (r.active ? 'success' : 'secondary') + ' py-2 mb-3">'
              + '<i class="fas fa-' + (r.active ? 'circle-check' : 'circle-pause') + ' me-1" aria-hidden="true"></i>'
              + escHtml(r.next) + '</div>'

              + '<h3 class="h6 mb-2"><i class="fas fa-envelope me-2" aria-hidden="true"></i>' + escHtml(t('sysPage.reportSmtpTitle')) + '</h3>'
              + '<p class="small text-muted mb-2">' + escHtml(t('sysPage.reportSmtpHint')) + '</p>'
              + '<div class="row g-2 mb-3">'
              + '<div class="col-md-6"><label class="form-label small mb-0" for="report-host">' + escHtml(t('sysPage.reportServer')) + '</label>'
              + '<input id="report-host" class="form-control form-control-sm" placeholder="smtp.example.com" maxlength="253" value="' + escHtml(r.host) + '"></div>'
              + '<div class="col-md-2"><label class="form-label small mb-0" for="report-port">' + escHtml(t('sysPage.reportPort')) + '</label>'
              + '<input id="report-port" class="form-control form-control-sm" inputmode="numeric" maxlength="5" value="' + escHtml(r.port) + '"></div>'
              + '<div class="col-md-4"><label class="form-label small mb-0" for="report-security">' + escHtml(t('sysPage.reportSecurity')) + '</label>'
              + '<select id="report-security" class="form-select form-select-sm">'
              + '<option value="starttls"' + sel(r.security, 'starttls') + '>' + escHtml(t('sysPage.reportStarttls')) + '</option>'
              + '<option value="tls"' + sel(r.security, 'tls') + '>' + escHtml(t('sysPage.reportTls')) + '</option>'
              + '<option value="none"' + sel(r.security, 'none') + '>' + escHtml(t('sysPage.reportNone')) + '</option>'
              + '</select></div>'
              + '<div class="col-md-6"><label class="form-label small mb-0" for="report-user">' + escHtml(t('sysPage.reportUser')) + '</label>'
              + '<input id="report-user" class="form-control form-control-sm" value="' + escHtml(r.user) + '"></div>'
              + '<div class="col-md-6"><label class="form-label small mb-0" for="report-password">' + escHtml(t('sysPage.reportPassword'))
              + (r.passwordSet
                 ? ' <span class="badge bg-success">' + escHtml(t('sysPage.reportSaved')) + '</span>'
                 : ' <span class="badge bg-secondary"><i class="fas fa-circle-minus me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.reportNotSet')) + '</span>') + '</label>'
              + '<div class="input-group input-group-sm">'
              + '<input id="report-password" type="password" autocomplete="off" class="form-control" placeholder="'
              + escHtml(r.passwordSet ? t('sysPage.reportKeepEmpty') : t('sysPage.reportPasswordPh')) + '">'
              + (r.passwordSet
                 ? '<button class="btn btn-outline-danger" data-action="reportClear"><i class="fas fa-eraser me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.reportClear')) + '</button>' : '')
              + '</div></div>'
              + '<div class="col-md-6"><label class="form-label small mb-0" for="report-sender">' + escHtml(t('sysPage.reportSender')) + '</label>'
              + '<input id="report-sender" type="text" ' + panelInputAttrs('email', 'off') + ' class="form-control form-control-sm" placeholder="panel@example.com" value="' + escHtml(r.sender) + '"></div>'
              + '<div class="col-md-6"><label class="form-label small mb-0" for="report-name">' + escHtml(t('sysPage.reportSenderName')) + '</label>'
              + '<input id="report-name" class="form-control form-control-sm" placeholder="' + escHtml(r.senderNameDefault || '') + '" value="' + escHtml(r.senderName) + '"></div>'
              + '</div>'

              + '<h3 class="h6 mb-2"><i class="fas fa-calendar-days me-2" aria-hidden="true"></i>' + escHtml(t('sysPage.reportWhenWho')) + '</h3>'
              + '<div class="row g-2 mb-3">'
              + '<div class="col-md-5"><label class="form-label small mb-0" for="report-to">' + escHtml(t('sysPage.reportRecipient')) + '</label>'
              + '<input id="report-to" type="text" ' + panelInputAttrs('email') + ' class="form-control form-control-sm" placeholder="you@example.com" value="' + escHtml(r.recipient) + '"></div>'
              + '<div class="col-md-3"><label class="form-label small mb-0" for="report-freq">' + escHtml(t('sysPage.reportEvery')) + '</label>'
              + '<select id="report-freq" class="form-select form-select-sm">'
              + '<option value="daily"' + sel(r.frequency, 'daily') + '>' + escHtml(t('sysPage.reportDay')) + '</option>'
              + '<option value="weekly"' + sel(r.frequency, 'weekly') + '>' + escHtml(t('sysPage.reportWeek')) + '</option>'
              + '<option value="monthly"' + sel(r.frequency, 'monthly') + '>' + escHtml(t('sysPage.reportMonth')) + '</option>'
              + '</select></div>'
              + '<div class="col-md-2"><label class="form-label small mb-0" for="report-hour">' + escHtml(t('sysPage.reportNotBefore')) + '</label>'
              + '<select id="report-hour" class="form-select form-select-sm">'
              + Array.from({ length: 24 }, (x, h) => '<option value="' + h + '"' + sel(String(r.hour), String(h)) + '>'
                    + String(h).padStart(2, '0') + ':00</option>').join('')
              + '</select></div>'
              + '<div class="col-md-2 d-flex align-items-end"><div class="form-check">'
              + '<input class="form-check-input" type="checkbox" id="report-active"' + (r.active ? ' checked' : '') + '>'
              + '<label class="form-check-label small" for="report-active">' + escHtml(t('sysPage.reportAuto')) + '</label>'
              + '</div></div>'
              + '</div>'

              + '<button class="btn btn-primary btn-sm me-1" data-action="reportSave"><i class="fas fa-floppy-disk me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.reportSave')) + '</button>'
              + '<button class="btn btn-outline-secondary btn-sm me-1" data-action="reportTest"><i class="fas fa-plug me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.reportTest')) + '</button>'
              + '<button class="btn btn-outline-secondary btn-sm me-1" data-action="reportPreview"><i class="fas fa-eye me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.reportPreview')) + '</button>'
              + '<button class="btn btn-outline-warning btn-sm" data-action="reportSend"><i class="fas fa-paper-plane me-1" aria-hidden="true"></i>' + escHtml(t('sysPage.reportSendNow')) + '</button>'
              + '<div class="small text-muted mt-2">' + t('sysPage.reportTestHint.html') + '</div>';
        }

        function reportFormData() {
            return {
                host: reportValue('report-host'), port: reportValue('report-port'), security: reportValue('report-security'),
                user: reportValue('report-user'), password: reportValue('report-password'),
                sender: reportValue('report-sender'), senderName: reportValue('report-name'),
                recipient: reportValue('report-to'), frequency: reportValue('report-freq'), hour: reportValue('report-hour'),
                active: (document.getElementById('report-active') || {}).checked === true
            };
        }

        function reportNotice(textValue, ok) {
            const el = document.getElementById('report-result');
            const box = document.createElement('div');
            box.className = 'alert alert-' + (ok ? 'success' : 'danger') + ' py-2 mt-2 mb-0';
            box.textContent = textValue;
            el.appendChild(box);
        }

        /* fromTop: a message to read from its start (the preview), not a dialogue whose last line counts. */
        function reportDialog(d, fromTop) {
            const pre = document.getElementById('report-log');
            if (!d) { pre.style.display = 'none'; return; }
            pre.style.display = 'block';
            pre.textContent = d;
            pre.scrollTop = fromTop ? 0 : pre.scrollHeight;
        }

        async function reportSave() {
            const r = await sysApi('report_save', reportFormData());
            if (!r.success) { reportNotice(r.error || t('sysPage.reportNotSaved'), false); return; }
            await reportLoad();
            reportNotice(r.note || t('sysPage.reportSavedOk'), true);
        }

        async function reportClear() {
            if (!await panelConfirmDanger(t('sysPage.reportConfirmClear'))) return;
            const r = await sysApi('report_password_clear');
            await reportLoad();
            reportNotice(r.success ? (r.note || t('sysPage.reportCleared')) : (r.error || t('sysPage.reportNotCleared')), r.success);
        }

        async function reportTest() {
            reportDialog(t('sysPage.reportConnecting'));
            // Save first: the test uses what is in the database, not what is seen
            // on screen, and testing settings other than the saved ones would give a green
            // that does not hold for the automatic sending.
            const s = await sysApi('report_save', reportFormData());
            if (!s.success) { reportDialog(null); reportNotice(s.error || t('sysPage.reportNotSaved'), false); return; }
            const r = await sysApi('report_test');
            reportDialog(r.dialog || t('sysPage.reportNoDialogue'));
            reportNotice(r.success ? (r.note || t('sysPage.reportConnected')) : (r.error || t('sysPage.reportFailed')), r.success);
        }

        async function reportPreview() {
            reportDialog(t('sysPage.reportComposing'));
            const r = await sysApi('report_preview');
            if (!r.success) { reportDialog(null); reportNotice(r.error || t('sysPage.reportFailed'), false); return; }
            // Sender and subject as the recipient will see them: they are the first thing they read (as in DaemoxCP Mail).
            reportDialog(t('sysPage.reportPreviewNote') + '\n\n' + t('sysPage.reportFrom', { from: r.from }) + '\n'
                + t('sysPage.reportSubject', { subject: r.subject }) + '\n\n' + r.text, true);
            reportNotice(r.thingsToDo === 0
                ? t('sysPage.reportNothingToDo')
                : tn('sysPage.reportThingsToDo', r.thingsToDo),
                r.thingsToDo === 0);
        }

        async function reportSend() {
            const d = reportFormData();
            if (!d.recipient) { reportNotice(t('sysPage.reportNeedRecipient'), false); return; }
            if (!await panelConfirm(t('sysPage.reportConfirmSend', { to: d.recipient }))) return;
            const s = await sysApi('report_save', d);
            if (!s.success) { reportNotice(s.error || t('sysPage.reportNotSaved'), false); return; }
            reportDialog(t('sysPage.reportSending'));
            const r = await sysApi('report_send', { confirm: 'SEND', recipient: d.recipient });
            reportDialog((r.dialog || t('sysPage.reportNoDialogue'))
                + (r.body ? '\n\n' + t('sysPage.reportSentMessage') + '\n' + r.body : ''));
            reportNotice(r.success ? (r.note || t('sysPage.reportSent')) : (r.error || t('sysPage.reportSendFailed')), r.success);
        }

// The buttons (data-action, panel.js): the functions they call, with what their data- attributes carry.
panelActions({
    beDelete: function (event, el) { beDelete(el.dataset.name); },
    beShow: function () { beShow(); },
    f2bGo: function () { f2bGo(); },
    f2bPrev: function () { f2bPrev(); },
    f2bStatus: function () { f2bStatus(); },
    jumpLibraries: function () { jumpLibraries(); },
    jumpProceed: function () { jumpProceed(); },
    jumpStatus: function () { jumpStatus(); },
    osInstructions: function () { osInstructions(); },
    osPreflight: function () { osPreflight(); },
    osPrepare: function (event, el) { osPrepare(el.dataset.target); },
    osVerify: function () { osVerify(); },
    pkDet: function (event, el) { pkDet(el, Number(el.dataset.index)); },
    pkLock: function (event, el) { pkLock(el.dataset.pkg, el.dataset.lock === '1'); },
    pkOverview: function () { pkOverview(); },
    pkgLockAll: function (event, el) { pkgLockAll(el.dataset.lock === 'true'); },
    pkgRemoveLeftover: function (event, el) { pkgRemoveLeftover(el.dataset.pkg); },
    proxyAccept: function () { proxyAccept(); },
    proxyCheck: function () { proxyCheck(); },
    proxyStatus: function () { proxyStatus(); },
    rcGo: function () { rcGo(); },
    rcPrev: function () { rcPrev(); },
    rcRemove: function () { rcRemove(); },
    rcRemovePreview: function () { rcRemovePreview(); },
    rcStatus: function () { rcStatus(); },
    rebootCancel: function () { rebootCancel(); },
    rebootNow: function () { rebootNow(); },
    rebootPreview: function () { rebootPreview(); },
    limitsStatus: function () { limitsStatus(); },
    limitsRestart: function () { limitsRestart(); },
    reportClear: function () { reportClear(); },
    reportLoad: function () { reportLoad(); },
    reportPreview: function () { reportPreview(); },
    reportSave: function () { reportSave(); },
    reportSend: function () { reportSend(); },
    reportTest: function () { reportTest(); }
});
