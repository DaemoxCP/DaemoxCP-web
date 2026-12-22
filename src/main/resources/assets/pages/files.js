panelActions({
    fmChangeSite: function () { fmChangeSite(); },
    fmNewFile: function () { fmNewFile(); },
    fmNewFolder: function () { fmNewFolder(); },
    fmReload: function () { fmReload(); },
    fmToggleWrap: function () { fmToggleWrap(); },
    fmSave: function () { fmSave(); },
    fmCloseEditor: function () { fmCloseEditor(); }
});
let csrfToken = document.getElementById('csrf_token').value;

    let fmSite = '', fmEditFile = '', fmSelDir = '', fmSelRow = null;
    let fmNodes = {};
    let fmCm = null, fmDirty = false;
    function fmJoin(a,b){ if(!a) return b; if(!b) return a; return a.replace(/\/+$/,'') + '/' + b; }
    function fmHuman(n){ if(n<1024) return n+' B'; if(n<1048576) return (n/1024).toFixed(1)+' KB'; return (n/1048576).toFixed(1)+' MB'; }

    function fmApi(payload, cb){
        fetch('/files_api',{method:'POST',headers:{'Content-Type':'application/json','X-CSRF-Token':csrfToken},body:JSON.stringify(payload)})
            .then(r=>r.json()).then(cb).catch(e=>panelSay('danger', t('common.networkError', { message: e.message })));
    }

    function fmLoadSites(){
        // {success: true, sites: [names]} (the pages' shape); anything else is "could not be read", never "no sites".
        panelAnswer(fetch('/get_vhosts')).then(d=>{
            const sel=document.getElementById('fmSite');
            // A refusal with the server's own words (as text: never markup), no answer at all as the network's.
            if(d.success!==true||!Array.isArray(d.sites)){ const o=document.createElement('option'); o.value=''; o.textContent=panelError(d, t('files.sitesError')); sel.replaceChildren(o); panelRefused(d); return; }
            const sites=d.sites.filter(x=>typeof x==='string');
            if(!sites.length){ sel.innerHTML='<option value="">' + t('files.noSites') + '</option>'; return; }
            sel.innerHTML='<option value="">' + t('files.chooseSite') + '</option>'+sites.map(s=>'<option value="'+escHtml(s)+'">'+escHtml(s)+'</option>').join('');
        });
    }

    function fmParent(p){ const i=p.lastIndexOf('/'); return i<0?'':p.substring(0,i); }
    function fmBaseName(p){ const i=p.lastIndexOf('/'); return i<0?p:p.substring(i+1); }

    function fmChangeSite(){
        fmSite=document.getElementById('fmSite').value;
        fmSelDir=''; fmSelRow=null; fmNodes={};
        fmCloseEditor(true);
        document.getElementById('fmSiteLabel').textContent = fmSite || t('files.noSite');
        const tree=document.getElementById('fmTree');
        if(!fmSite){ tree.innerHTML='<p class="text-muted small p-3 mb-0">' + t('files.selectSite') + '</p>'; return; }
        tree.innerHTML='';
        fmAddNode(tree, '', fmSite, true, 0, true);
        fmExpand('');
    }
    function fmReload(){ if(fmSite) fmReloadFolder(''); }

    function fmFileIcon(name){
        const ext=(name.indexOf('.')>=0?name.split('.').pop():'').toLowerCase();
        let cls='fa-file text-secondary';
        if(['php','phtml'].includes(ext)) cls='fa-file-code text-info';
        else if(['html','htm','tpl'].includes(ext)) cls='fa-file-code text-danger';
        else if(['css','scss','less'].includes(ext)) cls='fa-file-code text-primary';
        else if(['js','mjs','json'].includes(ext)) cls='fa-file-code text-warning';
        else if(['png','jpg','jpeg','gif','svg','webp','ico'].includes(ext)) cls='fa-file-image text-success';
        else if(['md','markdown','txt','log'].includes(ext)) cls='fa-file-lines text-secondary';
        return '<i class="fas '+cls+'" aria-hidden="true"></i>';
    }

    // Creates and registers a tree node, appends it to the container.
    function fmAddNode(container, path, name, isDir, depth, isRoot, meta){
        // A symbolic link is shown, never followed: the server refuses to open it or to cross it.
        const isLink=!!(meta && meta.link);
        const node={ path, name, isDir, isLink, depth, isRoot:!!isRoot, loaded:false, expanded:false, rowEl:null, chevEl:null, childrenEl:null };
        const row=document.createElement('div');
        row.className='fm-tree-node';
        row.style.paddingLeft=(8+depth*14)+'px';
        const chev=document.createElement('span'); chev.className='chev'; chev.innerHTML=isDir?'<i class="fas fa-chevron-right" aria-hidden="true"></i>':'';
        const ic=document.createElement('span'); ic.innerHTML=isDir?'<i class="fas fa-folder text-warning" aria-hidden="true"></i>':(isLink?'<i class="fas fa-link text-secondary" aria-hidden="true"></i>':fmFileIcon(name));
        const nm=document.createElement('span'); nm.className='nm'; nm.textContent=name;
        row.appendChild(chev); row.appendChild(ic); row.appendChild(nm);
        if(meta && meta.octal){
            const pr=document.createElement('span'); pr.className='fm-perms'; pr.textContent=meta.octal;
            row.appendChild(pr);
            const own=(meta.owner||'?')+':'+(meta.group||'?');
            const sz=isDir?'':(' · '+fmHuman(meta.size||0));
            const dt=meta.modified?(' · '+panelDateTime(meta.modified)):'';
            row.title=(isLink?t('files.linkTitle')+'  ':'')+(meta.perms||'')+'  ('+meta.octal+')  '+own+sz+dt;
        }
        row.addEventListener('click', ()=>{ if(isDir){ fmSelect(node); fmToggle(path); } else if(isLink){ fmSelect(node, true); panelSay('info', t('files.isLink', { name: name })); } else { fmSelect(node, true); fmOpen(path, name); } });
        row.addEventListener('contextmenu', (e)=>{ e.preventDefault(); e.stopPropagation(); fmShowCtx(e, node); });
        node.rowEl=row; node.chevEl=chev;
        container.appendChild(row);
        if(isDir){ const ch=document.createElement('div'); ch.style.display='none'; container.appendChild(ch); node.childrenEl=ch; }
        fmNodes[path]=node;
        return node;
    }

    function fmSelect(node, isFile){ if(fmSelRow) fmSelRow.classList.remove('sel'); fmSelRow=node.rowEl; fmSelRow.classList.add('sel'); fmSelDir = isFile ? fmParent(node.path) : node.path; }
    function fmChev(node,open){ if(node.chevEl) node.chevEl.innerHTML = node.isDir ? ('<i class="fas fa-chevron-'+(open?'down':'right')+'" aria-hidden="true"></i>') : ''; }

    function fmToggle(path){
        const node=fmNodes[path]; if(!node||!node.isDir) return;
        if(node.expanded){ node.childrenEl.style.display='none'; node.expanded=false; fmChev(node,false); }
        else { node.expanded=true; fmChev(node,true); if(!node.loaded) fmLoadChildren(path); else node.childrenEl.style.display=''; }
    }
    function fmExpand(path){ const node=fmNodes[path]; if(node && !node.expanded) fmToggle(path); }

    function fmLoadChildren(path){
        const node=fmNodes[path]; if(!node) return;
        node.childrenEl.style.display='';
        node.childrenEl.innerHTML='<div class="text-muted small"><i class="fas fa-spinner fa-spin" aria-hidden="true"></i></div>';
        node.childrenEl.firstChild.style.padding='2px 8px '+(8+(node.depth+1)*14)+'px';
        fetch('/files_api?action=list&site='+encodeURIComponent(fmSite)+'&path='+encodeURIComponent(path))
            .then(r=>r.json()).then(data=>{
                node.childrenEl.innerHTML='';
                if(!data.success){ node.childrenEl.innerHTML='<div class="text-danger small px-3 py-1">'+escHtml(data.error||t('common.errorShort'))+'</div>'; return; }
                const e=data.entries||[];
                if(!e.length){ node.childrenEl.innerHTML='<div class="text-muted small fst-italic">' + t('files.emptyFolder') + '</div>'; node.childrenEl.firstChild.style.paddingLeft=(8+(node.depth+1)*14)+'px'; }
                e.forEach(it=>{ const cp = path ? path+'/'+it.name : it.name; fmAddNode(node.childrenEl, cp, it.name, it.dir, node.depth+1, false, it); });
                node.loaded=true;
            }).catch(()=>{ node.childrenEl.innerHTML='<div class="text-danger small px-3 py-1">' + t('files.networkError') + '</div>'; });
    }

    function fmReloadFolder(path){
        const node=fmNodes[path]; if(!node){ return; }
        node.loaded=false; node.expanded=true; fmChev(node,true);
        fmLoadChildren(path);
    }

    // ===== Context menu (right click) =====
    function fmCtxBtn(label, icon, fn){ const b=document.createElement('button'); b.innerHTML='<i class="fas '+icon+' me-2" aria-hidden="true"></i>'+escHtml(label); b.addEventListener('click', ()=>{ fmHideCtx(); fn(); }); return b; }
    function fmShowCtx(e, node){
        const ctx=document.getElementById('fmCtx'); ctx.innerHTML='';
        if(node.isDir){
            ctx.appendChild(fmCtxBtn(t('files.newFile'),'fa-file-circle-plus',()=>fmCreateIn(node.path,'newfile')));
            ctx.appendChild(fmCtxBtn(t('files.newFolder'),'fa-folder-plus',()=>fmCreateIn(node.path,'mkdir')));
            if(!node.isRoot){ const s=document.createElement('div'); s.className='sep'; ctx.appendChild(s);
                ctx.appendChild(fmCtxBtn(t('files.rename'),'fa-i-cursor',()=>fmRenameNode(node)));
                ctx.appendChild(fmCtxBtn(t('common.delete'),'fa-trash',()=>fmDeleteNode(node))); }
        } else {
            if(!node.isLink) ctx.appendChild(fmCtxBtn(t('files.open'),'fa-pen',()=>fmOpen(node.path,node.name)));
            ctx.appendChild(fmCtxBtn(t('files.rename'),'fa-i-cursor',()=>fmRenameNode(node)));
            ctx.appendChild(fmCtxBtn(t('common.delete'),'fa-trash',()=>fmDeleteNode(node)));
        }
        ctx.style.display='block';
        const w=ctx.offsetWidth, h=ctx.offsetHeight;
        ctx.style.left=Math.min(e.clientX, window.innerWidth-w-6)+'px';
        ctx.style.top=Math.min(e.clientY, window.innerHeight-h-6)+'px';
    }
    function fmHideCtx(){ document.getElementById('fmCtx').style.display='none'; }
    document.addEventListener('click', fmHideCtx);
    document.addEventListener('scroll', fmHideCtx, true);

    async function fmCreateIn(dirPath, type){
        const isDir = (type==='mkdir');
        const n=await panelPrompt(isDir?t('files.newFolderName'):t('files.newFileName'), '', 255); if(!n) return;
        fmApi({action:type, site:fmSite, path:dirPath, name:n}, d=>{ if(d.success) fmReloadFolder(dirPath); else panelSay('danger', t('common.error', { message: d.error||'' })); });
    }
    async function fmRenameNode(node){
        const nn=await panelPrompt(t('files.renamePrompt', { name: node.name }), node.name, 255); if(!nn||nn===node.name) return;
        fmApi({action:'rename', site:fmSite, path:node.path, newName:nn}, d=>{
            if(d.success){ if(fmEditFile===node.path) fmCloseEditor(true); fmReloadFolder(fmParent(node.path)); }
            else panelSay('danger', t('common.error', { message: d.error||'' }));
        });
    }
    async function fmDeleteNode(node){
        if(!await panelConfirmDanger(t(node.isDir ? 'files.confirmDeleteFolder' : 'files.confirmDeleteFile', { name: node.name }))) return;
        fmApi({action:'delete', site:fmSite, path:node.path}, d=>{
            if(d.success){ if(fmEditFile===node.path || (node.isDir && fmEditFile.startsWith(node.path+'/'))) fmCloseEditor(true); fmReloadFolder(fmParent(node.path)); }
            else panelSay('danger', t('common.error', { message: d.error||'' }));
        });
    }

    function fmCmTheme(){ return (document.documentElement.getAttribute('data-theme')==='dark') ? 'material-darker' : 'default'; }
    function fmModeFor(name){
        const n=name.toLowerCase(); const ext=n.indexOf('.')>=0?n.split('.').pop():'';
        switch(ext){
            case 'php': case 'phtml': return 'application/x-httpd-php';
            case 'html': case 'htm': case 'tpl': return 'htmlmixed';
            case 'js': case 'mjs': case 'json': return 'application/javascript';
            case 'css': case 'scss': case 'less': return 'css';
            case 'xml': case 'svg': return 'xml';
            case 'md': case 'markdown': return 'markdown';
            case 'yml': case 'yaml': return 'yaml';
            case 'sql': return 'sql';
            case 'sh': case 'bash': case 'conf': case 'env': return 'shell';
            case 'c': case 'h': case 'cpp': case 'java': return 'text/x-csrc';
            default: return 'text/plain';
        }
    }
    function fmEnsureCm(){
        if(fmCm) return fmCm;
        fmCm = CodeMirror.fromTextArea(document.getElementById('fmContent'), {
            lineNumbers: true, theme: fmCmTheme(), matchBrackets: true, autoCloseBrackets: true,
            styleActiveLine: true, indentUnit: 4, tabSize: 4, lineWrapping: false
        });
        fmCm.on('change', ()=>{ fmDirty=true; document.getElementById('fmDirty').hidden=false; });
        fmCm.on('cursorActivity', ()=>{ const c=fmCm.getCursor(); document.getElementById('fmStatusPos').textContent=t('files.position', { line: c.line+1, col: c.ch+1 }); });
        // Ctrl/Cmd+S
        fmCm.setOption('extraKeys', { 'Ctrl-S': fmSave, 'Cmd-S': fmSave });
        return fmCm;
    }
    function fmOpen(fp, name){
        panelAnswer(fetch('/files_api?action=read&site='+encodeURIComponent(fmSite)+'&path='+encodeURIComponent(fp)))
            .then(data=>{
                if(panelRefused(data)) return;
                fmEditFile=fp;
                document.getElementById('fmEditName').textContent=fp;
                document.getElementById('fmEditMsg').textContent='';
                document.getElementById('fmPlaceholder').style.display='none';
                document.getElementById('fmEditorPane').style.display='flex';
                const cm=fmEnsureCm();
                // The name a screen reader says for the editor's own field (the one that takes the keys): the file's.
                cm.setOption('screenReaderLabel', fp);
                cm.setOption('theme', fmCmTheme());
                cm.setOption('mode', fmModeFor(name));
                cm.setValue(data.content||'');
                cm.clearHistory();
                fmDirty=false; document.getElementById('fmDirty').hidden=true;
                const txt=data.content||''; const lines=txt?txt.split('\n').length:0;
                document.getElementById('fmStatusInfo').textContent=tn('files.lines', lines, { size: fmHuman(new Blob([txt]).size) });
                setTimeout(()=>{ cm.refresh(); cm.focus(); },30);
            });
    }
    async function fmCloseEditor(force){
        if(!force && fmDirty && !await panelConfirmDanger(t('files.confirmClose'))) return;
        document.getElementById('fmEditorPane').style.display='none';
        document.getElementById('fmPlaceholder').style.display='flex';
        fmEditFile=''; fmDirty=false;
    }
    function fmToggleWrap(){ if(fmCm) fmCm.setOption('lineWrapping', document.getElementById('fmWrap').checked); }
    function fmSave(){
        if(!fmEditFile) return;
        const content = fmCm ? fmCm.getValue() : document.getElementById('fmContent').value;
        fmApi({action:'save',site:fmSite,path:fmEditFile,content:content},d=>{
            const m=document.getElementById('fmEditMsg');
            if(d.success){ m.className='text-success'; m.textContent='✓ '+(d.message||t('cf.saved')); fmDirty=false; document.getElementById('fmDirty').hidden=true; }
            else { m.className='text-danger'; m.textContent='✗ '+(d.error||t('common.errorShort')); }
        });
    }
    function fmNewFile(){ if(!fmSite){panelSay('warning', t('files.chooseSiteFirst'));return;} fmCreateIn(fmSelDir,'newfile'); }
    function fmNewFolder(){ if(!fmSite){panelSay('warning', t('files.chooseSiteFirst'));return;} fmCreateIn(fmSelDir,'mkdir'); }

    fmLoadSites();
