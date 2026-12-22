// Ported from DaemoxCP Mail (tools/js-rename.js).
// Renames JavaScript identifiers with the TypeScript parser (r26).
//   NODE_PATH=<folder with typescript> node tools/js-rename.js <root> <map.txt> [--dry] [--lines=<file.java>:<from>-<to>]
// --lines: only the Java strings that start between those lines of that file, and no browser test. For a name that
// means two things in two functions (25/11: `via`, a button in one and the records to remove in the other): one pass each.
// Files: tests/*.js (the browser tests) and the Java strings that contain JavaScript, where the page
// scripts live (decoded from the escapes, parsed, mapped back onto the positions of the source).
// What is changed: the Identifier nodes with the name in the map, and inside the JavaScript strings
// the function names in the on*="..." attributes (the same name called by the generated HTML), and in the
// browser tests a string that starts with a call, page code run with window.eval: run(page, 'loadVersions()').
const ts = require('typescript');
const fs = require('fs'), path = require('path');
const [root, mapFile] = process.argv.slice(2, 4), dry = process.argv.includes('--dry');
const linesArg = (process.argv.find(a => a.startsWith('--lines=')) || '').slice('--lines='.length);
const only = linesArg ? (m => m && { file: path.resolve(root, m[1]), from: +m[2], to: +m[3] })(/^(.+):(\d+)-(\d+)$/.exec(linesArg)) : null;
if (linesArg && !only) { console.error('--lines=<file.java>:<from>-<to>'); process.exit(2); }
const map = new Map(fs.readFileSync(mapFile, 'utf8').trim().split('\n').filter(l => l.trim() && !l.startsWith('#')).map(l => l.trim().split(/\s+/)));
const names = [...map.keys()].sort((a, b) => b.length - a.length);
const wordRe = new RegExp('(?<![\\w$.])(' + names.map(n => n.replace(/[$]/g, '\\$')).join('|') + ')(?![\\w$])', 'g');
const counts = {};
function inc(k) { counts[k] = (counts[k] || 0) + 1; }

/** The changes (position in the JS text, length, new) for a piece of JavaScript. */
function jsEdits(code, where) {
  const sf = ts.createSourceFile('x.js', code, ts.ScriptTarget.Latest, true, ts.ScriptKind.JS);
  const out = [];
  const visit = node => {
    if (ts.isIdentifier(node) && map.has(node.text)) {
      // not a property key (obj.nome / { nome: ... }): those are data, phase 55
      const p = node.parent;
      const isPropName = (ts.isPropertyAccessExpression(p) && p.name === node)
        || (ts.isPropertyAssignment(p) && p.name === node)
        || (ts.isMethodDeclaration(p) && p.name === node);
      if (!isPropName) { out.push([node.getStart(sf), node.text.length, map.get(node.text)]); inc('identifiers ' + where); }
      else if (ts.isShorthandPropertyAssignment(p)) { /* handled below */ }
    }
    if (ts.isBindingElement(node) && !node.propertyName && ts.isIdentifier(node.name) && map.has(node.name.text)
        && ts.isObjectBindingPattern(node.parent)) {
      // const { nome } = x reads the property nome: it becomes { nome: name }, the property read stays the same
      out.push([node.name.getStart(sf), node.name.text.length, node.name.text + ': ' + map.get(node.name.text)]);
      inc('abbreviated binding ' + where);
      if (node.initializer) visit(node.initializer);
      return;
    }
    if (ts.isShorthandPropertyAssignment(node) && map.has(node.name.text)) {
      // { nome } = { nome: nome }: the key stays, the value changes
      out.push([node.name.getStart(sf), node.name.text.length, node.name.text + ': ' + map.get(node.name.text)]);
      inc('abbreviated ' + where);
      return;
    }
    if (where === 'file js' && ts.isStringLiteral(node)) {
      // a browser test that runs page code written as text: run(page, 'loadVersions()') goes through window.eval
      const m = /^([A-Za-z_$][\w$]*)\(/.exec(node.text);
      if (m && map.has(m[1]) && code.slice(node.getStart(sf) + 1, node.getStart(sf) + 1 + m[1].length) === m[1]) {
        out.push([node.getStart(sf) + 1, m[1].length, map.get(m[1])]); inc('in evaluated strings ' + where);
      }
    }
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node) || ts.isTemplateHead(node) || ts.isTemplateMiddle(node) || ts.isTemplateTail(node)) {
      const raw = code.slice(node.getStart(sf), node.getEnd());
      const re = /\bon[a-z]+=\\?["']([^"'\\]*)/g; let m;
      while ((m = re.exec(raw))) {
        const base = node.getStart(sf) + m.index + m[0].length - m[1].length;
        let w; wordRe.lastIndex = 0;
        while ((w = wordRe.exec(m[1]))) { out.push([base + w.index, w[1].length, map.get(w[1])]); inc('in on*= ' + where); }
      }
    }
    ts.forEachChild(node, visit);
  };
  visit(sf);
  return out;
}

function apply(text, edits) {
  edits.sort((a, b) => b[0] - a[0]);
  let t = text, last = Infinity;
  for (const [p, l, n] of edits) { if (p + l > last) continue; t = t.slice(0, p) + n + t.slice(p + l); last = p; }
  return t;
}

/** The Java strings (normal ones and text blocks) with their decoded content and the map of the positions. */
function javaStrings(src) {
  const out = []; let i = 0, n = src.length;
  while (i < n) {
    if (src.startsWith('"""', i)) {
      let j = src.indexOf('"""', i + 3); if (j < 0) j = n;
      const start = src.indexOf('\n', i) + 1; out.push(decode(src, start, j)); i = j + 3;
    } else if (src[i] === '"') {
      let j = i + 1; while (j < n && src[j] !== '"' && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      out.push(decode(src, i + 1, j)); i = j + 1;
    } else if (src[i] === "'") { let j = i + 1; while (j < n && src[j] !== "'" && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1; i = j + 1; }
    else if (src.startsWith('//', i)) { const j = src.indexOf('\n', i); i = j < 0 ? n : j; }
    else if (src.startsWith('/*', i)) { const j = src.indexOf('*/', i + 2); i = j < 0 ? n : j + 2; }
    else i++;
  }
  return out;
}
function decode(src, a, b) {
  let text = '', pos = [];
  for (let i = a; i < b; i++) {
    if (src[i] === '\\' && i + 1 < b) {
      const c = src[i + 1]; const d = { n: '\n', t: '\t', '"': '"', "'": "'", '\\': '\\', r: '\r' }[c];
      if (d !== undefined) { text += d; pos.push(i); i++; continue; }
    }
    text += src[i]; pos.push(i);
  }
  return { text, pos };
}
/**
 * A fragment that mixes HTML and script (the text blocks of the page): JavaScript only between
 * <script> and </script>, and elsewhere only the names inside the on*="..." attributes. Parsed entirely
 * as JavaScript, TypeScript would read the HTML as JSX and the code that follows as text.
 * The fragment starts in JavaScript, unless it starts with '<'.
 */
function mixedEdits(text, where) {
  const out = [];
  let mode = /^\s*</.test(text) ? 'html' : 'js', i = 0;
  while (i < text.length) {
    if (mode === 'js') {
      const r = /<\/script/ig; r.lastIndex = i; const m = r.exec(text);
      const stop = m ? m.index : text.length;
      for (const [p, l, n] of jsEdits(text.slice(i, stop), where)) out.push([i + p, l, n]);
      i = stop; mode = 'html';
      if (!m) break;
    } else {
      const r = /<script(?![^>]*\bsrc=)[^>]*>/ig; r.lastIndex = i; const m = r.exec(text);
      const stop = m ? m.index + m[0].length : text.length;
      const chunk = text.slice(i, stop);
      const ra = /\bon[a-z]+=\\?["']([^"'\\]*)/g; let a;
      while ((a = ra.exec(chunk))) { const base = i + a.index + a[0].length - a[1].length; let w; wordRe.lastIndex = 0;
        while ((w = wordRe.exec(a[1]))) { out.push([base + w.index, w[1].length, map.get(w[1])]); inc('in on*= markup ' + where); } }
      i = stop; mode = 'js';
      if (!m) break;
    }
  }
  return out;
}
// also the piece that closes a <script> opened in another piece: "loadMailboxes();\n</script>"
function looksJs(t) { return /\bfunction\b|=>|\bconst\b|\blet\b|document\.|\bon[a-z]+=|<\/script/.test(t); }

let files = 0;
for (const f of only ? [] : fs.readdirSync(path.join(root, 'tests')).filter(f => f.endsWith('.js')).map(f => path.join(root, 'tests', f))) {
  const t = fs.readFileSync(f, 'utf8'); const e = jsEdits(t, 'file js');
  if (e.length) { files++; if (!dry) fs.writeFileSync(f, apply(t, e)); }
}
const walk = d => fs.readdirSync(d, { withFileTypes: true }).flatMap(x => x.isDirectory() ? walk(path.join(d, x.name)) : (x.name.endsWith('.java') ? [path.join(d, x.name)] : []));
for (const f of walk(path.join(root, 'src/main/java'))) {
  if (only && path.resolve(f) !== only.file) continue;
  const src = fs.readFileSync(f, 'utf8'); const e = [];
  const lineOf = at => src.slice(0, at).split('\n').length;
  for (const s of javaStrings(src)) {
    if (!looksJs(s.text)) continue;
    if (only && (!s.pos.length || lineOf(s.pos[0]) < only.from || lineOf(s.pos[0]) > only.to)) continue;
    for (const [p, l, n] of mixedEdits(s.text, 'in the java')) {
      const a = s.pos[p], b = s.pos[p + l - 1] + 1;
      if (src.slice(a, b) === s.text.slice(p, p + l)) e.push([a, b - a, n]);
    }
  }
  if (e.length) { files++; if (!dry) fs.writeFileSync(f, apply(src, e)); }
}
console.log('files changed: ' + files + (dry ? ' (dry run)' : ''), JSON.stringify(counts));
