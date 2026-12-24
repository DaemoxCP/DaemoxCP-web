/*
 * DaemoxCP Web: files sent to a site, a piece at a time (the file manager, files.js).
 *
 * panelUploads(options) gives back {add(files, folder, replace), busy()}. Each file is read in pieces of 4 MB, sent one
 * after the other: the panel never holds a whole file in memory, a large one shows how far it is, and one stopped
 * half-way leaves nothing in the site (FilesApi, "upload"). One file at a time, in the order they were chosen.
 *
 *   options.site()       the site the files go to, asked when a file is added
 *   options.list         the <ul> where each file has its line: its name, its bar, what happened, a button to stop it
 *   options.done(folder) called when a file has arrived in a folder
 */
function panelUploads(options) {
    const PIECE = 4 * 1024 * 1024;
    const waiting = [];
    let running = null;

    function id() {
        return Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('');
    }
    // A piece as base64: in parts, since a call takes only so many arguments.
    function base64(buffer) {
        const bytes = new Uint8Array(buffer);
        let text = '';
        for (let i = 0; i < bytes.length; i += 0x8000) text += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
        return btoa(text);
    }
    function line(job) {
        const li = panelEl('li');
        const name = panelEl('span', 'fm-up-name', job.file.name);
        job.said = panelEl('span', 'small text-muted', t('files.upWaiting'));
        job.said.setAttribute('role', 'status');
        const side = panelEl('span', 'fm-up-side');
        job.stop = panelEl('button', 'btn btn-outline-secondary btn-sm');
        job.stop.type = 'button';
        panelIconText(job.stop, 'fa-xmark', t('files.upStop'));
        job.stop.setAttribute('aria-label', t('files.upStopName', { name: job.file.name }));
        job.stop.addEventListener('click', () => stop(job));
        side.append(job.said, job.stop);
        const track = panelEl('div', 'progress');
        track.setAttribute('role', 'progressbar');
        track.setAttribute('aria-label', job.file.name);
        track.setAttribute('aria-valuemin', '0');
        track.setAttribute('aria-valuemax', '100');
        job.bar = panelEl('div', 'progress-bar');
        track.append(job.bar);
        job.track = track;
        li.append(name, side, track);
        job.line = li;
        options.list.append(li);
        options.list.parentNode.hidden = false;
        show(job, 0);
    }
    function show(job, share) {
        const n = Math.floor(share * 100);
        job.bar.style.width = n + '%';
        job.track.setAttribute('aria-valuenow', String(n));
    }
    // How a file ended: its line stays, with a button that takes it away; one that went well leaves by itself.
    function end(job, ok, text) {
        job.ended = true;
        job.said.className = 'small ' + (ok ? 'text-ok' : 'text-risk');
        panelIconText(job.said, ok ? 'fa-circle-check' : 'fa-circle-exclamation', text);
        panelIconText(job.stop, 'fa-xmark', t('common.close'));
        job.stop.setAttribute('aria-label', t('files.upCloseName', { name: job.file.name }));
        if (ok) setTimeout(() => drop(job), 8000);
    }
    function drop(job) {
        job.line.remove();
        if (!options.list.children.length) options.list.parentNode.hidden = true;
    }
    function stop(job) {
        if (job.ended) { drop(job); return; }
        job.stopped = true;
        const i = waiting.indexOf(job);
        if (i >= 0) { waiting.splice(i, 1); end(job, false, t('files.upStopped')); }
    }
    async function send(job) {
        const file = job.file, total = file.size;
        const key = id();
        let sent = 0;
        do {
            if (job.stopped) {
                if (sent > 0) await panelAnswer(panelPost('/files_api', { action: 'upload_stop', site: job.site, id: key }));
                return end(job, false, t('files.upStopped'));
            }
            let piece;
            try {
                piece = await file.slice(sent, sent + PIECE).arrayBuffer();
            } catch (e) {
                // A folder dropped as if it were a file, or a file moved or changed on this computer meanwhile.
                if (sent > 0) await panelAnswer(panelPost('/files_api', { action: 'upload_stop', site: job.site, id: key }));
                return end(job, false, t('files.upUnreadable'));
            }
            const d = await panelAnswer(panelPost('/files_api', { action: 'upload', site: job.site, path: job.folder, name: file.name, id: key,
                offset: sent, total: total, replace: job.replace, content: base64(piece) }));
            if (!d.success) {
                if (sent > 0) await panelAnswer(panelPost('/files_api', { action: 'upload_stop', site: job.site, id: key }));
                return end(job, false, panelError(d, t('common.errorShort')));
            }
            sent += piece.byteLength;
            show(job, total ? sent / total : 1);
            job.said.textContent = t('files.upSent', { sent: options.size(sent), total: options.size(total) });
            if (d.done) {
                end(job, true, d.message || t('files.upDone'));
                options.done(job.folder, job.site);
                return undefined;
            }
        } while (sent < total);
        return end(job, false, t('common.errorShort'));
    }
    async function next() {
        if (running) return;
        while ((running = waiting.shift())) {
            try { await send(running); } catch (e) { end(running, false, t('common.networkError', { message: e.message })); }
        }
        running = null;
    }
    return {
        add: function (files, folder, replace) {
            Array.from(files).forEach(file => {
                const job = { file: file, folder: folder, site: options.site(), replace: !!replace };
                line(job);
                waiting.push(job);
            });
            next();
        },
        busy: function () { return !!running || waiting.length > 0; }
    };
}
