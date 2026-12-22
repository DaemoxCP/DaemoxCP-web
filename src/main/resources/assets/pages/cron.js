


    // ---- Cron: helpers, reading, drawing ----
    const cron = { data: null, clockOffset: 0, editing: null, explainTimer: null, variables: null,
                   text: null, versions: null, deleting: null, running: null, followTimer: null };
    function cId(id) { return document.getElementById(id); }
    function cShow(id, si) { cId(id).classList.toggle('d-none', !si); }
    function cEl(tag, cssClasses, textValue) {
        const e = document.createElement(tag);
        if (cssClasses) e.className = cssClasses;
        if (textValue !== undefined && textValue !== null) e.textContent = textValue;
        return e;
    }
    function cModal(id) { return bootstrap.Modal.getOrCreateInstance(cId(id)); }
    function cAscii(s) {
        for (let i = 0; i < s.length; i++) { const c = s.charCodeAt(i); if (c < 32 || c > 126) return false; }
        return true;
    }
    const C_DAYS = [t('cronPage.day.sun'), t('cronPage.day.mon'), t('cronPage.day.tue'), t('cronPage.day.wed'),
        t('cronPage.day.thu'), t('cronPage.day.fri'), t('cronPage.day.sat')];
    // Dates arrive in the server's time ("2026-10-02T10:15:00+02:00"): they are shown as they are,
    // without converting them to the browser's time, because cron follows the server's clock.
    function cData(iso) {
        if (!iso || iso.length < 16) return '';
        const a = +iso.substring(0, 4), m = +iso.substring(5, 7), g = +iso.substring(8, 10);
        return C_DAYS[new Date(Date.UTC(a, m - 1, g)).getUTCDay()] + ' ' + iso.substring(8, 10) + '/'
            + iso.substring(5, 7) + '/' + iso.substring(0, 4) + ' ' + iso.substring(11, 16);
    }
    function cRelative(iso) {
        const ms = Date.parse(iso) - (Date.now() + cron.clockOffset);
        const min = Math.round(Math.abs(ms) / 60000);
        const howLong = min < 1 ? t('cronPage.lessThanMinute') : min < 60 ? min + ' min' : min < 2880 ? Math.round(min / 60) + ' h' : t('cronPage.daysCount', { n: Math.round(min / 1440) });
        return t(ms >= 0 ? 'cronPage.inTime' : 'cronPage.ago', { time: howLong });
    }
    // In the pages' shape (PAGES-SHAPE.md): a change carries the session's token in its header (panelPost), and an
    // answer is read by its status (panelAnswer): a success as it is, a refusal {success: false, status, error} with
    // the server's sentence, status 0 when nothing answered.
    function cPost(bodyPart) { return panelAnswer(panelPost('/cron_api', bodyPart)); }
    function cGet(query) { return panelAnswer(fetch('/cron_api?' + new URLSearchParams(query).toString())); }
    function cError(msg) { cId('cronError').textContent = msg || ''; cShow('cronError', !!msg); }
    function cWarn(id, msg) { cId(id).textContent = msg || ''; cShow(id, !!msg); }
    function cNotice(msg) {
        cId('cronNotice').textContent = msg;
        cShow('cronNotice', true);
        clearTimeout(cron.noticeTimer);
        cron.noticeTimer = setTimeout(() => cShow('cronNotice', false), 6000);
    }

    async function cronLoad() {
        cShow('cronLoading', true);
        try {
            const d = await cGet({ action: 'list' });
            if (!d.success) { cError(d.error); return; }
            cError('');
            cron.data = d;
            cron.clockOffset = Date.parse(d.now) - Date.now();
            cronDraw();
        } catch (e) {
            cError(t('cronPage.noAnswerRetry'));
        } finally {
            cShow('cronLoading', false);
        }
    }

    function cronDraw() {
        const d = cron.data;
        cId('cronHour').textContent = t('cronPage.serverTime', { time: cData(d.now), zone: d.zone });
        cronBannerToMove(d.toMove || 0);
        const box = cId('cronUsers');
        box.textContent = '';
        if (!d.crontab.length) box.appendChild(cEl('p', 'text-muted', t('cronPage.noCrontabs')));
        d.crontab.forEach(c => box.appendChild(cronCard(c)));
        const systemBox = cId('cronSystem');
        systemBox.textContent = '';
        if (!d.system.length) systemBox.appendChild(cEl('p', 'text-muted', t('cronPage.noSystem')));
        d.system.forEach(f => systemBox.appendChild(cronSystemCard(f)));
    }

    /* How many site jobs run in someone else's crontab, with the button to move them. */
    function cronBannerToMove(howMany) {
        const box = cId('cronToMove');
        box.classList.toggle('d-none', !howMany);
        if (!howMany) return;
        box.replaceChildren();
        box.appendChild(cEl('span', '', tn('cronPage.toMove', howMany) + ' '));
        box.appendChild(cButton('btn-warning ms-1', 'fa-user-shield', t('cronPage.moveAll'),
                t('cronPage.moveAll'), () => cronMove(null, null)));
    }

    /* Moves a job into its site's crontab, or all the ones that can be moved. */
    async function cronMove(c, r) {
        const allUsers = !c || !r;
        if (!await panelConfirm(allUsers ? t('cronPage.moveAllConfirm', { n: cron.data.toMove || 0 })
                           : t('cronPage.moveConfirm', { site: r.site, user: r.siteUser }))) return;
        const bodyPart = allUsers ? { action: 'move_all' }
                            : { action: 'move', user: c.user, version: c.version, index: r.index };
        try {
            const d = await cPost(bodyPart);
            if (d.success) cNotice(d.message || t('cronPage.saved'));
            else cError(d.error);
        } catch (e) {
            cError(t('cronPage.noAnswer'));
        }
        cronLoad();
    }

    function cButton(cssClasses, iconName, textValue, caption, handler) {
        const b = cEl('button', 'btn btn-sm ' + cssClasses);
        b.type = 'button';
        const i = cEl('i', 'fas ' + iconName + (textValue ? ' me-1' : ''));
        i.setAttribute('aria-hidden', 'true');
        b.appendChild(i);
        if (textValue) b.appendChild(document.createTextNode(textValue));
        if (caption) { b.setAttribute('aria-label', caption); b.title = caption; }
        b.addEventListener('click', handler);
        return b;
    }

    function cronCard(c) {
        const card = cEl('section', 'card mb-4');
        card.setAttribute('aria-label', t('cronPage.crontabOf', { user: c.user }));
        const headRow = cEl('div', 'card-header d-flex flex-wrap justify-content-between align-items-center gap-2');
        const h = cEl('h2', 'h5 mb-0 text-long'); // each user's crontab: a section of the page, beside the system's
        const ic = cEl('i', 'fas fa-user me-2');
        ic.setAttribute('aria-hidden', 'true');
        h.appendChild(ic);
        h.append(...tNodes('cronPage.crontabOf', { user: cEl('code', '', c.user) }));
        headRow.appendChild(h);
        // A site's crontab lives and runs in the jail its PHP runs in (PHP-JAILS.md stage 5): said next to the title.
        if (c.jail) {
            const jb = cEl('span', 'badge bg-light text-dark border align-self-center');
            const ji = cEl('i', 'fas fa-cube me-1');
            ji.setAttribute('aria-hidden', 'true');
            jb.appendChild(ji);
            jb.append(t('cronPage.inJail', { v: c.jail }));
            headRow.appendChild(jb);
        }
        const commandsBox = cEl('div', 'd-flex flex-wrap gap-2');
        // Read-only in the panel (the server refuses every change): root's and every uid 0 account's, whose lines run
        // as root, and the web part's own user's, whose lines would run as the holder of the sign-in.
        if (c.readOnly) {
            const ro = cEl('span', 'badge text-bg-secondary align-self-center');
            const lock = cEl('i', 'fas fa-lock me-1');
            lock.setAttribute('aria-hidden', 'true');
            ro.appendChild(lock);
            ro.append(t(c.readOnlyKind === 'panel' ? 'cronPage.readOnlyPanel' : 'cronPage.readOnlyRoot'));
            commandsBox.appendChild(ro);
        }
        if (!c.orphan && !c.tooLarge && !c.readOnly) {
            commandsBox.appendChild(cButton('btn-outline-primary', 'fa-plus', t('cronPage.add'), t('cronPage.addFor', { user: c.user }), () => cronOpen(c, null)));
            commandsBox.appendChild(cButton('btn-outline-secondary', 'fa-sliders-h', t('cronPage.variables'), t('cronPage.variablesOf', { user: c.user }), () => cronOpenVariables(c)));
            commandsBox.appendChild(cButton('btn-outline-secondary', 'fa-file-alt', t('cronPage.textButton'), t('cronPage.textOf', { user: c.user }), () => cronOpenText(c)));
        }
        if (!c.orphan && !c.tooLarge) commandsBox.appendChild(cButton('btn-outline-secondary', 'fa-history', t('cronPage.versionsButton'), t('cronPage.versionsOf', { user: c.user }), () => cronOpenVersions(c)));
        commandsBox.appendChild(cButton('btn-outline-secondary', 'fa-list', t('cronPage.history'), t('cronPage.historyOf', { user: c.user }), () => cronOpenHistory(c.user)));
        headRow.appendChild(commandsBox);
        card.appendChild(headRow);
        const bodyPart = cEl('div', 'card-body');
        if (c.orphan || c.tooLarge) bodyPart.appendChild(cEl('div', 'alert alert-warning', c.warning));
        const variableLines = c.lines.filter(r => r.type === 'variable');
        if (variableLines.length) {
            const v = cEl('p', 'small text-muted text-long mb-2');
            v.appendChild(document.createTextNode(t('cronPage.variablesLabel') + ' '));
            variableLines.forEach((x, k) => {
                if (k) v.appendChild(document.createTextNode(', '));
                v.appendChild(cEl('code', '', x.name + '=' + (x.value === '' ? '""' : x.value)));
            });
            bodyPart.appendChild(v);
        }
        if (c.withErrors) bodyPart.appendChild(cEl('div', 'alert alert-danger',
            tn('cronPage.linesWithErrors', c.withErrors)));
        const jobs = c.lines.filter(r => r.type === 'job');
        if (!jobs.length) {
            bodyPart.appendChild(cEl('p', 'text-muted mb-0', t('cronPage.noJobs')));
        } else {
            const wrap = cEl('div', 'table-responsive');
            const tab = cEl('table', 'table table-cards table-hover align-middle mb-0');
            const tabName = tab.createCaption(); tabName.className = 'visually-hidden'; tabName.textContent = t('cronPage.crontabOf', { user: c.user });
            const th = cEl('thead', 'table-light');
            const tr = cEl('tr');
            [t('cronPage.active'), t('dbList.col.description'), t('cronPage.when'), t('cronPage.command'), t('cronPage.next'), t('cronPage.last'), t('common.actions')].forEach(x => { const h = cEl('th', '', x); h.scope = 'col'; tr.appendChild(h); });
            th.appendChild(tr);
            tab.appendChild(th);
            const tb = cEl('tbody');
            jobs.forEach(r => tb.appendChild(cronRow(c, r)));
            tab.appendChild(tb);
            wrap.appendChild(tab);
            bodyPart.appendChild(wrap);
        }
        card.appendChild(bodyPart);
        return card;
    }

    function cronWhen(r, td) {
        // A short schedule does not wrap halfway (non-breaking spaces).
        td.appendChild(cEl('code', 'cron-code', r.when.length <= 24 ? r.when.split(' ').join(String.fromCharCode(160)) : r.when));
        if (r.explanation) td.appendChild(cEl('div', 'small', r.explanation));
        // A job's states, each with its icon (panelIconText, panel.js): off, only errors mailed, nothing logged.
        const stateBadge = (cssClass, icon, text) => { const b = cEl('span', cssClass); panelIconText(b, icon, text); td.appendChild(b); };
        if (r.off) stateBadge('badge bg-secondary me-1', 'fa-ban', t('cronPage.disabled'));
        if (r.errorsOnly) stateBadge('badge bg-info text-dark me-1', 'fa-filter', t('cronPage.badge.onlyErrors'));
        if (r.noLog) stateBadge('badge bg-light text-dark border me-1', 'fa-file-circle-xmark', t('cronPage.badge.noLog'));
        (r.errors || []).forEach(x => td.appendChild(cEl('div', 'small text-risk', t('common.error', { message: x }))));
        (r.warnings || []).forEach(x => td.appendChild(cEl('div', 'small text-caution', t('cronPage.warning', { message: x }))));
    }

    function cronNext(r) {
        const td = cEl('td');
        if (r.off || (r.errors && r.errors.length)) { td.textContent = '-'; return td; }
        if (r.reboot) { td.textContent = t('cronPage.atBoot'); return td; }
        if (r.next && r.next.length) {
            td.appendChild(cEl('div', '', cData(r.next[0])));
            td.appendChild(cEl('div', 'small text-muted', cRelative(r.next[0])));
            return td;
        }
        td.textContent = r.continuous ? t('cronPage.continuously') : t('cronPage.never');
        return td;
    }

    function cronRow(c, r) {
        const tr = cEl('tr');
        const itemName = r.description || r.command;
        const td0 = cEl('td');
        const sw = cEl('div', 'form-check form-switch mb-0');
        const inp = cEl('input', 'form-check-input');
        inp.type = 'checkbox';
        inp.setAttribute('role', 'switch');
        inp.checked = !r.off;
        inp.disabled = !!c.orphan || !!c.readOnly || (r.errors && r.errors.length > 0);
        inp.setAttribute('aria-label', t('cronPage.activeOf', { name: itemName }));
        inp.addEventListener('change', () => cronSwitch(c, r, inp));
        sw.appendChild(inp);
        td0.appendChild(sw);
        tr.appendChild(td0);
        tr.appendChild(cEl('td', 'text-long', r.description || '-'));
        const td2 = cEl('td');
        cronWhen(r, td2);
        tr.appendChild(td2);
        const td3 = cEl('td');
        td3.appendChild(cEl('code', 'cron-code', r.command || t('cronPage.empty')));
        if (r.site) {
            const info = cEl('div', 'small mt-1');
            const bs = cEl('span', 'badge bg-light text-dark border me-1');
            panelIconText(bs, 'fa-globe', t('cronPage.siteOf', { site: r.site }));
            info.appendChild(bs);
            // Color is never enough on its own (r9): "out of place" is written in words.
            if (r.misplaced) info.appendChild(cEl('span', 'badge bg-warning text-dark me-1', t('cronPage.outOfPlace')));
            if (r.blocker) info.appendChild(cEl('span', 'text-muted text-long', r.blocker));
            // The warning does not stop the move: it says what to fix in the job.
            if (r.warning) info.appendChild(cEl('span', 'text-caution text-long', r.warning));
            td3.appendChild(info);
        }
        tr.appendChild(td3);
        tr.appendChild(cronNext(r));
        const td5 = cEl('td');
        if (r.last) {
            td5.appendChild(cEl('div', '', cData(r.last)));
            td5.appendChild(cEl('div', 'small text-muted', cRelative(r.last)));
        } else {
            td5.textContent = r.noLog ? t('cronPage.notLogged') : '-';
        }
        tr.appendChild(td5);
        const td6 = cEl('td', 'cron-actions');
        const hasErrors = r.errors && r.errors.length > 0;
        const runButton = cButton('btn-outline-success me-1', 'fa-play', '', t('cronPage.runOf', { name: itemName }), () => cronAskRun(c, r));
        runButton.disabled = !!c.orphan || !!c.readOnly || hasErrors;
        const editButton = cButton('btn-outline-primary me-1', 'fa-pen', '', t('cronPage.editOf', { name: itemName }), () => cronOpen(c, r));
        editButton.disabled = !!c.orphan || !!c.readOnly;
        const deleteButton = cButton('btn-outline-danger', 'fa-trash', '', t('cronPage.deleteOf', { name: itemName }), () => cronAskDelete(c, r));
        deleteButton.disabled = !!c.orphan || !!c.readOnly;
        td6.appendChild(runButton);
        if (r.misplaced && !r.blocker) {
            const moveButton = cButton('btn-outline-warning me-1', 'fa-user-shield', '',
                    t('cronPage.moveOf', { user: r.siteUser }), () => cronMove(c, r));
            moveButton.disabled = !!c.orphan;
            td6.appendChild(moveButton);
        }
        td6.appendChild(editButton);
        td6.appendChild(deleteButton);
        tr.appendChild(td6);
        return tr;
    }

    function cronSystemCard(f) {
        const card = cEl('section', 'card mb-3');
        card.setAttribute('aria-label', f.file);
        const headRow = cEl('div', 'card-header');
        const fileName = cEl('h3', 'card-heading'); // a system file under "The system's" (h2)
        const fileIcon = cEl('i', 'fas fa-file-lines me-2');
        fileIcon.setAttribute('aria-hidden', 'true');
        fileName.append(fileIcon, cEl('code', 'text-long', f.file));
        headRow.appendChild(fileName);
        card.appendChild(headRow);
        const bodyPart = cEl('div', 'card-body');
        const jobs = f.lines.filter(r => r.type === 'job');
        const variableLines = f.lines.filter(r => r.type === 'variable');
        if (variableLines.length) bodyPart.appendChild(cEl('p', 'small text-muted text-long mb-2',
            t('cronPage.variablesLabel') + ' ' + variableLines.map(x => x.name + '=' + x.value).join(', ')));
        if (!jobs.length) {
            bodyPart.appendChild(cEl('p', 'text-muted mb-0', t('cronPage.noJobsShort')));
        } else {
            const wrap = cEl('div', 'table-responsive');
            const tab = cEl('table', 'table table-cards table-sm align-middle mb-0');
            const tabName = tab.createCaption(); tabName.className = 'visually-hidden'; tabName.textContent = t('cronPage.system');
            const th = cEl('thead', 'table-light');
            const tr = cEl('tr');
            [t('cronPage.when'), t('dbList.col.user'), t('cronPage.command'), t('cronPage.next')].forEach(x => { const h = cEl('th', '', x); h.scope = 'col'; tr.appendChild(h); });
            th.appendChild(tr);
            tab.appendChild(th);
            const tb = cEl('tbody');
            jobs.forEach(r => {
                const rowEl = cEl('tr');
                const q = cEl('td');
                cronWhen(r, q);
                rowEl.appendChild(q);
                rowEl.appendChild(cEl('td', '', r.user || '-'));
                const cm = cEl('td');
                cm.appendChild(cEl('code', 'cron-code', r.command));
                rowEl.appendChild(cm);
                rowEl.appendChild(cronNext(r));
                tb.appendChild(rowEl);
            });
            tab.appendChild(tb);
            wrap.appendChild(tab);
            bodyPart.appendChild(wrap);
        }
        card.appendChild(bodyPart);
        return card;
    }

    cId('cronRefresh').addEventListener('click', cronLoad);

    // ---- Cron: new and edit ----
    function cronFrequencyFields() {
        const f = cId('cronFrequency').value;
        document.querySelectorAll('.cron-field').forEach(e => e.classList.toggle('d-none', !e.dataset.per.split(' ').includes(f)));
    }
    // The chosen days in short form: Mon-Fri becomes 1-5, Saturday and Sunday 6-7.
    function cronChosenDays() {
        const g = [...document.querySelectorAll('#cronDays input:checked')].map(x => +x.value).sort((a, b) => a - b);
        const parts = [];
        for (let i = 0; i < g.length; ) {
            let j = i;
            while (j + 1 < g.length && g[j + 1] === g[j] + 1) j++;
            parts.push(j - i >= 2 ? g[i] + '-' + g[j] : g.slice(i, j + 1).join(','));
            i = j + 1;
        }
        return parts.join(',');
    }
    function cronExpression() {
        const f = cId('cronFrequency').value;
        const o = (cId('cronTime').value || '').split(':');
        const hh = parseInt(o[0], 10), mm = parseInt(o[1], 10);
        const clockTime = isNaN(hh) || isNaN(mm) ? null : mm + ' ' + hh;
        switch (f) {
            case 'minute': return '* * * * *';
            case 'minutes': return '*/' + cId('cronEvery').value + ' * * * *';
            case 'hour': {
                const m = parseInt(cId('cronMinute').value, 10);
                return isNaN(m) ? '' : m + ' * * * *';
            }
            case 'day': return clockTime ? clockTime + ' * * *' : '';
            case 'weekdays': {
                const g = cronChosenDays();
                return clockTime && g ? clockTime + ' * * ' + g : '';
            }
            case 'month': {
                const g = parseInt(cId('cronDayOfMonth').value, 10);
                return clockTime && !isNaN(g) ? clockTime + ' ' + g + ' * *' : '';
            }
            case 'reboot': return '@reboot';
            // As written (r4): a space at its start or end is refused by the server, and said while it is written.
            default: return cId('cronExpression').value;
        }
    }
    function cronExplainLater() {
        clearTimeout(cron.explainTimer);
        const q = cronExpression();
        cId('cronResult').textContent = q || '-';
        cId('cronScheduleError').textContent = '';
        cId('cronScheduleWarning').textContent = '';
        if (!q) {
            cId('cronExplanation').textContent = '';
            cId('cronUpcoming').textContent = '';
            cId('cronScheduleError').textContent = cId('cronFrequency').value === 'weekdays'
                ? t('cronPage.pickDay') : t('cronPage.completeSchedule');
            return;
        }
        cron.explainTimer = setTimeout(async () => {
            try {
                const d = await cGet({ action: 'explain', when: q });
                if (cronExpression() !== q) return;
                if (!d.success) { cId('cronScheduleError').textContent = d.error; return; }
                if (!d.valid) {
                    cId('cronExplanation').textContent = '';
                    cId('cronUpcoming').textContent = '';
                    cId('cronScheduleError').textContent = t('cronPage.invalid', { errors: d.errors.join('; ') });
                    return;
                }
                cId('cronExplanation').textContent = d.explanation;
                cId('cronUpcoming').textContent = d.next.length ? t('cronPage.nextRuns', { list: d.next.map(cData).join(', ') }) : '';
                cId('cronScheduleWarning').textContent = (d.warnings || []).join(' ');
            } catch (e) {
                cId('cronScheduleError').textContent = t('cronPage.checkFailed');
            }
        }, 250);
    }
    // The % without the backslash, as cron reads it; with `protect`, it puts the backslash in front.
    function cronPercent(cmd, protect) {
        const BS = String.fromCharCode(92);
        let outside = '', isProtected = false, found = false;
        for (const ch of cmd) {
            if (isProtected) { outside += ch; isProtected = false; continue; }
            if (ch === BS) { outside += ch; isProtected = true; continue; }
            if (ch === '%') { found = true; outside += protect ? BS + '%' : ch; continue; }
            outside += ch;
        }
        return protect ? outside : found;
    }
    function cronCheckCommand() {
        const c = cId('cronCommand').value;
        cShow('cronPercent', cronPercent(c, false));
        let msg = '';
        if (!cAscii(c.split(String.fromCharCode(10)).join(' '))) msg = t('cronPage.asciiOnly');
        else if (c.indexOf(String.fromCharCode(10)) >= 0) msg = t('cronPage.oneLine');
        else if (c.startsWith('-')) msg = t('cronPage.commandDash');
        cId('cronCommandError').textContent = msg;
        return !msg;
    }
    // The form's presets, if the schedule is one of them; otherwise "Custom".
    function cronDaysFrom(fieldText) {
        const daySet = new Set();
        for (const piece of fieldText.split(',')) {
            const r = piece.split('-');
            if (r.length > 2 || !r.every(x => x.length === 1 && x >= '0' && x <= '7')) return null;
            const a = +r[0], b = +r[r.length - 1];
            if (a > b) return null;
            for (let i = a; i <= b; i++) daySet.add(i === 0 ? 7 : i);
        }
        return daySet;
    }
    function cronFromExpression(q) {
        const p = q.trim().split(' ').filter(x => x);
        const n = s => (s.length && s.length <= 2 && [...s].every(ch => ch >= '0' && ch <= '9')) ? +s : null;
        if (q.trim() === '@reboot') return { f: 'reboot' };
        if (p.length === 5) {
            const mi = p[0], h = p[1], dom = p[2], mo = p[3], dow = p[4];
            const restAny = mo === '*' && dom === '*' && dow === '*';
            if (p.every(x => x === '*')) return { f: 'minute' };
            if (mi.startsWith('*/') && h === '*' && restAny && [2, 3, 4, 5, 6, 10, 12, 15, 20, 30].includes(n(mi.substring(2)))) return { f: 'minutes', every: n(mi.substring(2)) };
            if (n(mi) !== null && n(mi) < 60 && h === '*' && restAny) return { f: 'hour', minute: n(mi) };
            if (n(mi) !== null && n(mi) < 60 && n(h) !== null && n(h) < 24 && mo === '*') {
                const clockTime = String(n(h)).padStart(2, '0') + ':' + String(n(mi)).padStart(2, '0');
                if (dom === '*' && dow === '*') return { f: 'day', time: clockTime };
                if (dom === '*') { const g = cronDaysFrom(dow); if (g) return { f: 'weekdays', time: clockTime, days: g }; }
                if (dow === '*' && n(dom) !== null && n(dom) >= 1 && n(dom) <= 31) return { f: 'month', time: clockTime, dayOfMonth: n(dom) };
            }
        }
        return { f: 'custom', expression: q.trim() };
    }
    function cronOpen(c, r) {
        cron.editing = { user: c ? c.user : null, version: c ? c.version : null, index: r ? r.index : -1 };
        panelIconText(cId('cronModalTitle'), r ? 'fa-pen' : 'fa-clock', r ? t('cronPage.editJob') : t('cronPage.newJob'));
        cWarn('cronModalError', '');
        const sel = cId('cronUser');
        sel.textContent = '';
        cron.data.users.filter(u => !u.readOnly).forEach(u => {
            const o = cEl('option', '', u.name + (u.site ? ' ' + t('cronPage.siteUser', { site: u.site }) : '') + (u.hasCrontab ? '' : ' ' + t('cronPage.noCrontabYet')));
            o.value = u.name;
            sel.appendChild(o);
        });
        const newForUser = !r && c;
        cShow('cronUserBlock', !r && !c);
        cShow('cronUserFixed', !!r || !!newForUser);
        cId('cronUserName').textContent = c ? c.user : '';
        if (!c) sel.value = sel.options[0] ? sel.options[0].value : '';
        document.querySelectorAll('#cronDays input').forEach(x => { x.checked = false; });
        cId('cronTime').value = '03:00';
        cId('cronMinute').value = '0';
        cId('cronDayOfMonth').value = '1';
        cId('cronEvery').value = '5';
        cId('cronExpression').value = '';
        if (r) {
            const f = cronFromExpression(r.when);
            cId('cronFrequency').value = f.f;
            if (f.every) cId('cronEvery').value = String(f.every);
            if (f.minute !== undefined) cId('cronMinute').value = String(f.minute);
            if (f.time) cId('cronTime').value = f.time;
            if (f.dayOfMonth) cId('cronDayOfMonth').value = String(f.dayOfMonth);
            if (f.days) f.days.forEach(g => { const x = cId('cronDay' + g); if (x) x.checked = true; });
            if (f.expression) cId('cronExpression').value = f.expression;
            cId('cronCommand').value = r.command;
            cId('cronDescription').value = r.description || '';
            cId('cronErrorsOnly').checked = !!r.errorsOnly;
            cId('cronNoLog').checked = !!r.noLog;
            cId('cronActive').checked = !r.off;
        } else {
            cId('cronFrequency').value = 'day';
            cId('cronCommand').value = '';
            cId('cronDescription').value = '';
            cId('cronErrorsOnly').checked = false;
            cId('cronNoLog').checked = false;
            cId('cronActive').checked = true;
        }
        cronFrequencyFields();
        cronExplainLater();
        cronCheckCommand();
        cModal('cronModal').show();
    }
    async function cronSave() {
        const m = cron.editing;
        const when = cronExpression();
        // As written (r4): never trimmed here; a space at the start or end is refused by the server, which says so.
        const command = cId('cronCommand').value;
        const description = cId('cronDescription').value;
        if (!when) { cWarn('cronModalError', t('cronPage.completeSchedule')); return; }
        if (!command) { cWarn('cronModalError', t('cronPage.writeCommand')); return; }
        if (!cronCheckCommand()) { cWarn('cronModalError', cId('cronCommandError').textContent); return; }
        if (!cAscii(description)) { cWarn('cronModalError', t('cronPage.descriptionAscii')); return; }
        let userName = m.user, version = m.version;
        if (!userName) {
            userName = cId('cronUser').value;
            const c = cron.data.crontab.find(x => x.user === userName);
            version = c ? c.version : cron.data.emptyVersion;
        }
        const bodyPart = { action: 'save', user: userName, version: version, job: {
            when: when, command: command, description: description,
            errorsOnly: cId('cronErrorsOnly').checked, noLog: cId('cronNoLog').checked, off: !cId('cronActive').checked } };
        if (m.index >= 0) bodyPart.index = m.index;
        const b = cId('cronSave');
        b.disabled = true;
        try {
            const d = await cPost(bodyPart);
            if (d.success) {
                cModal('cronModal').hide();
                cNotice(d.message || t('cronPage.saved'));
                cronLoad();
            } else {
                cWarn('cronModalError', d.error);
                if (d.status === 409) cronLoad();
            }
        } catch (e) {
            cWarn('cronModalError', t('cronPage.noAnswerReload'));
        } finally {
            b.disabled = false;
        }
    }
    async function cronSwitch(c, r, inp) {
        inp.disabled = true;
        try {
            const d = await cPost({ action: 'toggle', user: c.user, version: c.version, index: r.index, off: !inp.checked });
            if (d.success) cNotice(inp.checked ? t('cronPage.jobOn') : t('cronPage.jobOff'));
            else cError(d.error);
        } catch (e) {
            cError(t('cronPage.noAnswer'));
        }
        cronLoad();
    }
    function cronAskDelete(c, r) {
        cron.deleting = { c: c, r: r };
        cId('cronDeleteDescription').textContent = (r.description ? r.description + ' - ' : '') + t('cronPage.crontabOfColon', { user: c.user });
        cId('cronDeleteLine').textContent = r.text;
        cWarn('cronDeleteError', '');
        cModal('cronDelete').show();
    }
    async function cronDelete() {
        const x = cron.deleting;
        const b = cId('cronDeleteGo');
        b.disabled = true;
        try {
            const d = await cPost({ action: 'delete', user: x.c.user, version: x.c.version, index: x.r.index });
            if (d.success) {
                cModal('cronDelete').hide();
                cNotice(t('cronPage.jobDeleted'));
                cronLoad();
            } else {
                cWarn('cronDeleteError', d.error);
                if (d.status === 409) cronLoad();
            }
        } catch (e) {
            cWarn('cronDeleteError', t('cronPage.noAnswer'));
        } finally {
            b.disabled = false;
        }
    }
    cId('cronNew').addEventListener('click', () => { if (cron.data) cronOpen(null, null); });
    cId('cronFrequency').addEventListener('change', () => { cronFrequencyFields(); cronExplainLater(); });
    ['cronEvery', 'cronMinute', 'cronTime', 'cronDayOfMonth', 'cronExpression'].forEach(id => cId(id).addEventListener('input', cronExplainLater));
    document.querySelectorAll('#cronDays input').forEach(x => x.addEventListener('change', cronExplainLater));
    cId('cronCommand').addEventListener('input', cronCheckCommand);
    cId('cronProtect').addEventListener('click', () => {
        cId('cronCommand').value = cronPercent(cId('cronCommand').value, true);
        cronCheckCommand();
    });
    cId('cronSave').addEventListener('click', cronSave);
    cId('cronDeleteGo').addEventListener('click', cronDelete);

    // ---- Cron: variables ----
    function cronVariableRow(itemName, valueText) {
        const rowEl = cEl('div', 'row g-2 align-items-end mb-2 cron-var');
        const n = cEl('div', 'col-sm-4');
        const k = ++cron.varCount;
        const ln = cEl('label', 'form-label small mb-1', t('cronPage.var.name'));
        ln.htmlFor = 'cronVarName' + k;
        const inN = cEl('input', 'form-control cron-code');
        inN.id = 'cronVarName' + k;
        inN.maxLength = 64;
        inN.value = itemName;
        inN.autocomplete = 'off';
        inN.spellcheck = false;
        n.appendChild(ln);
        n.appendChild(inN);
        const v = cEl('div', 'col-sm-6');
        const lv = cEl('label', 'form-label small mb-1', t('cronPage.var.value'));
        lv.htmlFor = 'cronVarValue' + k;
        const inV = cEl('input', 'form-control cron-code');
        inV.id = 'cronVarValue' + k;
        inV.maxLength = 900;
        inV.value = valueText;
        inV.autocomplete = 'off';
        inV.spellcheck = false;
        v.appendChild(lv);
        v.appendChild(inV);
        const col = cEl('div', 'col-sm-2');
        col.appendChild(cButton('btn-outline-danger w-100', 'fa-times', t('cronPage.var.remove'), t('cronPage.var.removeTitle'), () => rowEl.remove()));
        rowEl.appendChild(n);
        rowEl.appendChild(v);
        rowEl.appendChild(col);
        cId('cronVarRows').appendChild(rowEl);
        return inN;
    }
    function cronOpenVariables(c) {
        cron.variables = { user: c.user, version: c.version };
        cron.varCount = 0;
        panelIconText(cId('cronVariablesTitle'), 'fa-sliders', t('cronPage.variablesOf', { user: c.user }));
        cId('cronVarRows').textContent = '';
        cWarn('cronVarError', '');
        const firstIndex = c.lines.findIndex(r => r.type === 'job');
        const fine = firstIndex < 0 ? c.lines.length : firstIndex;
        c.lines.slice(0, fine).filter(r => r.type === 'variable').forEach(r => cronVariableRow(r.name, r.value));
        const otherVariables = c.lines.slice(fine).filter(r => r.type === 'variable');
        cId('cronVarOthers').textContent = otherVariables.length
            ? t('cronPage.var.below', { list: otherVariables.map(r => r.name + '=' + r.value).join(', ') })
            : '';
        cModal('cronVariables').show();
    }
    async function cronSaveVariables() {
        const variableLines = [];
        let errorEntry = '';
        document.querySelectorAll('#cronVarRows .cron-var').forEach(rowEl => {
            const i = rowEl.querySelectorAll('input');
            const itemName = i[0].value, valueText = i[1].value;
            if (!itemName && !valueText) return;
            if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(itemName)) errorEntry = errorEntry || t('cronPage.var.badName', { name: itemName });
            else if (!cAscii(valueText)) errorEntry = errorEntry || t('cronPage.var.badValue', { name: itemName });
            variableLines.push({ name: itemName, value: valueText });
        });
        if (errorEntry) { cWarn('cronVarError', errorEntry); return; }
        const b = cId('cronVarSave');
        b.disabled = true;
        try {
            const d = await cPost({ action: 'variables', user: cron.variables.user, version: cron.variables.version, variables: variableLines });
            if (d.success) {
                cModal('cronVariables').hide();
                cNotice(d.message || t('cronPage.var.saved'));
                cronLoad();
            } else {
                cWarn('cronVarError', d.error);
                if (d.status === 409) cronLoad();
            }
        } catch (e) {
            cWarn('cronVarError', t('cronPage.noAnswer'));
        } finally {
            b.disabled = false;
        }
    }
    cId('cronVarAdd').addEventListener('click', () => cronVariableRow('', '').focus());
    document.querySelectorAll('#cronVariables [data-preset]').forEach(b => b.addEventListener('click', () => {
        const itemName = b.dataset.preset;
        const already = [...document.querySelectorAll('#cronVarRows .cron-var input:first-of-type')].some(x => x.value === itemName);
        if (already) return;
        cronVariableRow(itemName, itemName === 'PATH' ? '/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin' : '').focus();
    }));
    cId('cronVarSave').addEventListener('click', cronSaveVariables);

    // ---- Cron: text ----
    async function cronOpenText(c) {
        cron.text = { user: c.user, version: null };
        panelIconText(cId('cronTextTitle'), 'fa-file-lines', t('cronPage.crontabAsText', { user: c.user }));
        cId('cronTextArea').value = '';
        cWarn('cronTextError', '');
        cModal('cronText').show();
        try {
            const d = await cGet({ action: 'text', user: c.user });
            if (!d.success) { cWarn('cronTextError', d.error); return; }
            cron.text.version = d.version;
            cId('cronTextArea').value = d.text;
        } catch (e) {
            cWarn('cronTextError', t('cronPage.noAnswer'));
        }
    }
    async function cronSaveText() {
        if (!cron.text || !cron.text.version) return;
        const b = cId('cronTextSave');
        b.disabled = true;
        try {
            const d = await cPost({ action: 'text', user: cron.text.user, version: cron.text.version, text: cId('cronTextArea').value });
            if (d.success) {
                cModal('cronText').hide();
                cNotice(d.message || t('cronPage.installed'));
                cronLoad();
            } else {
                cWarn('cronTextError', d.error);
            }
        } catch (e) {
            cWarn('cronTextError', t('cronPage.noAnswer'));
        } finally {
            b.disabled = false;
        }
    }
    cId('cronTextSave').addEventListener('click', cronSaveText);

    // ---- Cron: previous versions ----
    async function cronOpenVersions(c) {
        cron.versions = { c: c, file: null };
        panelIconText(cId('cronVersionsTitle'), 'fa-clock-rotate-left', t('cronPage.versionsOf', { user: c.user }));
        const box = cId('cronVersionsList');
        box.textContent = '';
        cShow('cronVersionView', false);
        cWarn('cronVersionsError', '');
        cModal('cronVersions').show();
        try {
            const d = await cGet({ action: 'versions', user: c.user });
            if (!d.success) { cWarn('cronVersionsError', d.error); return; }
            if (!d.versions.length) { box.appendChild(cEl('p', 'text-muted mb-0', t('cronPage.ver.none'))); return; }
            const wrap = cEl('div', 'table-responsive');
            const tab = cEl('table', 'table table-cards table-sm align-middle mb-0');
            const tabName = tab.createCaption(); tabName.className = 'visually-hidden'; tabName.textContent = t('cronPage.versionsOf', { user: c.user });
            const th = cEl('thead', 'table-light');
            const tr = cEl('tr');
            [t('cronPage.ver.date'), t('cronPage.ver.jobs'), t('cronPage.ver.size'), t('common.actions')].forEach(x => { const h = cEl('th', '', x); h.scope = 'col'; tr.appendChild(h); });
            th.appendChild(tr);
            tab.appendChild(th);
            const tb = cEl('tbody');
            d.versions.forEach(v => {
                const rowEl = cEl('tr');
                rowEl.appendChild(cEl('td', '', cData(v.when)));
                rowEl.appendChild(cEl('td', '', String(v.jobs)));
                rowEl.appendChild(cEl('td', '', t('cronPage.ver.bytes', { n: v.byte })));
                const a = cEl('td');
                a.appendChild(cButton('btn-outline-primary', 'fa-eye', t('cronPage.ver.show'), t('cronPage.ver.showOf', { date: cData(v.when) }), () => cronShowVersion(v)));
                rowEl.appendChild(a);
                tb.appendChild(rowEl);
            });
            tab.appendChild(tb);
            wrap.appendChild(tab);
            box.appendChild(wrap);
        } catch (e) {
            cWarn('cronVersionsError', t('cronPage.noAnswer'));
        }
    }
    async function cronShowVersion(v) {
        try {
            const d = await cGet({ action: 'version', user: cron.versions.c.user, file: v.file });
            if (!d.success) { cWarn('cronVersionsError', d.error); return; }
            cron.versions.file = v.file;
            panelIconText(cId('cronVersionTitle'), 'fa-file-lines', t('cronPage.ver.of', { date: cData(v.when) }));
            cId('cronVersionText').textContent = d.text;
            cShow('cronVersionView', true);
            cShow('cronRestore', !cron.versions.c.readOnly);
        } catch (e) {
            cWarn('cronVersionsError', t('cronPage.noAnswer'));
        }
    }
    async function cronRestore() {
        const x = cron.versions;
        if (!x || !x.file) return;
        const b = cId('cronRestore');
        b.disabled = true;
        try {
            const d = await cPost({ action: 'restore', user: x.c.user, version: x.c.version, file: x.file });
            if (d.success) {
                cModal('cronVersions').hide();
                cNotice(t('cronPage.ver.restored'));
                cronLoad();
            } else {
                cWarn('cronVersionsError', d.error);
                if (d.status === 409) cronLoad();
            }
        } catch (e) {
            cWarn('cronVersionsError', t('cronPage.noAnswer'));
        } finally {
            b.disabled = false;
        }
    }
    cId('cronRestore').addEventListener('click', cronRestore);

    // ---- Cron: history ----
    async function cronOpenHistory(userName) {
        panelIconText(cId('cronHistoryTitle'), 'fa-list', t('cronPage.log.title', { user: userName }));
        const box = cId('cronHistoryList');
        box.textContent = '';
        box.appendChild(cEl('p', 'text-muted', t('cronPage.log.reading')));
        cModal('cronHistory').show();
        try {
            const d = await cGet({ action: 'history', user: userName });
            box.textContent = '';
            if (!d.success) { box.appendChild(cEl('div', 'alert alert-danger', d.error)); return; }
            if (!d.entries.length) { box.appendChild(cEl('p', 'text-muted mb-0', t('cronPage.log.none'))); return; }
            const wrap = cEl('div', 'table-responsive');
            const tab = cEl('table', 'table table-cards table-sm align-middle mb-0');
            const tabName = tab.createCaption(); tabName.className = 'visually-hidden'; tabName.textContent = t('cronPage.historyOf', { user: userName });
            const th = cEl('thead', 'table-light');
            const tr = cEl('tr');
            [t('cronPage.when'), t('cronPage.command')].forEach(x => { const h = cEl('th', '', x); h.scope = 'col'; tr.appendChild(h); });
            th.appendChild(tr);
            tab.appendChild(th);
            const tb = cEl('tbody');
            d.entries.forEach(v => {
                const rowEl = cEl('tr');
                rowEl.appendChild(cEl('td', 'text-nowrap', cData(v.when)));
                const cm = cEl('td');
                cm.appendChild(cEl('code', 'cron-code', v.command));
                rowEl.appendChild(cm);
                tb.appendChild(rowEl);
            });
            tab.appendChild(tb);
            wrap.appendChild(tab);
            box.appendChild(wrap);
        } catch (e) {
            box.textContent = '';
            box.appendChild(cEl('div', 'alert alert-danger', t('cronPage.noAnswer')));
        }
    }

    // ---- Cron: run now ----
    function cronAskRun(c, r) {
        clearTimeout(cron.followTimer);
        cron.running = { c: c, r: r, id: null };
        cId('cronRunUser').textContent = c.user;
        cId('cronRunCommand').textContent = r.command;
        cId('cronRunState').textContent = '';
        cId('cronRunOutput').textContent = '';
        cShow('cronRunOutput', false);
        cShow('cronRunGo', true);
        cShow('cronStop', false);
        panelIconText(cId('cronRunClose'), 'fa-xmark', t('common.cancel'));
        cModal('cronRun').show();
    }
    function cronRunState(e) {
        const box = cId('cronRunState');
        box.textContent = '';
        const sec = panelNumber(e.durationMs / 1000, { maximumFractionDigits: 1 });
        if (!e.finished) {
            const s = cEl('span', 'spinner-border spinner-border-sm me-2');
            s.setAttribute('aria-hidden', 'true');
            box.appendChild(s);
            box.appendChild(document.createTextNode(t('cronPage.run.running', { s: sec })));
        } else if (e.error) {
            box.appendChild(cEl('span', 'text-risk', e.error));
        } else if (e.expired) {
            box.appendChild(cEl('span', 'text-risk', t('cronPage.run.timeout')));
        } else if (e.stopped) {
            box.appendChild(cEl('span', 'text-caution', t('cronPage.run.stopped', { s: sec })));
        } else {
            box.appendChild(cEl('span', e.exitCode === 0 ? 'text-ok' : 'text-risk',
                e.exitCode === 0 ? t('cronPage.run.doneOk', { s: sec }) : t('cronPage.run.doneError', { s: sec, code: e.exitCode })));
        }
        const out = cId('cronRunOutput');
        out.textContent = e.output || (e.finished ? t('cronPage.run.noOutput') : '');
        if (e.truncated) out.textContent += ' ' + t('cronPage.run.truncated');
        cShow('cronRunOutput', true);
        cShow('cronStop', !e.finished);
        cShow('cronRunGo', false);
        panelIconText(cId('cronRunClose'), 'fa-xmark', t('common.close'));
    }
    async function cronRun() {
        const x = cron.running;
        const b = cId('cronRunGo');
        b.disabled = true;
        try {
            const d = await cPost({ action: 'run', user: x.c.user, version: x.c.version, index: x.r.index });
            if (!d.success) {
                cId('cronRunState').textContent = d.error;
                if (d.status === 409) cronLoad();
                return;
            }
            x.id = d.id;
            cronRunState(d);
            if (!d.finished) cron.followTimer = panelLater(() => cronFollow(x), 1000);
        } catch (e) {
            cId('cronRunState').textContent = t('cronPage.noAnswer');
        } finally {
            b.disabled = false;
        }
    }
    async function cronFollow(x) {
        if (cron.running !== x) return;
        try {
            const d = await cGet({ action: 'run_status', id: x.id });
            if (cron.running !== x) return;
            // Nothing answered (the network, a restart): asked again, as before; a refusal is said.
            if (!d.success && d.status === 0) { cron.followTimer = panelLater(() => cronFollow(x), 3000); return; }
            if (!d.success) { cId('cronRunState').textContent = d.error; return; }
            cronRunState(d);
            if (!d.finished) cron.followTimer = panelLater(() => cronFollow(x), 1500);
            else cronLoad();
        } catch (e) {
            cron.followTimer = panelLater(() => cronFollow(x), 3000);
        }
    }
    async function cronStop() {
        const x = cron.running;
        if (!x || !x.id) return;
        const d = await cPost({ action: 'stop', id: x.id });
        if (d.success) cronRunState(d);
        else cId('cronRunState').textContent = d.error;
    }
    cId('cronRunGo').addEventListener('click', cronRun);
    cId('cronStop').addEventListener('click', cronStop);
    cId('cronRun').addEventListener('hidden.bs.modal', () => { clearTimeout(cron.followTimer); cron.running = null; });


    cronLoad();
