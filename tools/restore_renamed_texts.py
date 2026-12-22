"""r26 cleanup, 25/11/2026. Put back the Italian words that the October r26 renames (#15, #16, #17, #20) replaced inside the it.json TEXTS.

For every key a rename commit changed: the value before the commit, the value after it, and the value today. The
words the commit replaced are put back only at the same places in today's text (today's text is aligned with the
one right after the commit), so a word written on purpose elsewhere stays. Placeholders, file names and constants
the commit renamed are right and stay.
Usage, from the project root: python3 tools/restore_renamed_texts.py <out-it.json> [--report]
(it was run once with src/main/resources/lang/it.json as <out>; kept to show how the texts were put back)"""
import json, re, subprocess, sys, difflib, collections

COMMITS = ['adfc2f7', 'c6d799b', '5d66dd6', 'a1b29ca']
P = 'src/main/resources/lang/it.json'
out = sys.argv[1]
kmap = {}
for f in ['tools/renames/2026-11-25-text-keys.txt', 'tools/renames/2026-11-25-text-key-prefixes.txt']:
    for l in open(f):
        if l.strip() and not l.startswith('#'):
            o, n = l.split(); kmap[o] = n
def follow(k):
    for _ in range(5):
        if k not in kmap: break
        k = kmap[k]
    return k
def show(rev):
    return json.loads(subprocess.run(['git', 'show', f'{rev}:{P}'], capture_output=True, text=True, check=True).stdout)
def tokens(s):  # words with the whitespace after them, so the text can be put back together exactly
    return re.findall(r'\S+\s*|\s+', s)
def legit(before, after):
    b, a = ''.join(before), ''.join(after)
    return '{' in b or '{' in a or '.java' in a or re.fullmatch(r'[A-Z_]+[.,;:)]?\s*', a.strip() + ' ') is not None

raw = open(P, encoding='utf-8').read()
cur = json.loads(raw, object_pairs_hook=collections.OrderedDict)
changed = collections.Counter(); report = []
for c in COMMITS:
    before_all, after_all = show(c + '^'), show(c)
    for k, after in after_all.items():
        before = before_all.get(k)
        if before is None or before == after: continue
        nk = follow(k)
        if nk not in cur: continue
        bt, at, ct = tokens(before), tokens(after), tokens(cur[nk])
        # what the commit replaced: positions in "after" -> the original tokens
        fix = {}
        for op, i1, i2, j1, j2 in difflib.SequenceMatcher(a=bt, b=at, autojunk=False).get_opcodes():
            if op == 'replace' and (i2 - i1) == (j2 - j1) and not legit(bt[i1:i2], at[j1:j2]):
                for d in range(j2 - j1): fix[j1 + d] = bt[i1 + d]
        if not fix: continue
        # the same places in today's text
        for op, i1, i2, j1, j2 in difflib.SequenceMatcher(a=at, b=ct, autojunk=False).get_opcodes():
            if op != 'equal': continue
            for d in range(i2 - i1):
                if i1 + d in fix:
                    old_tok, new_tok = ct[j1 + d], fix[i1 + d]
                    # keep today's trailing whitespace
                    ws = re.search(r'\s*$', old_tok).group(0)
                    ct[j1 + d] = new_tok.rstrip() + ws
                    report.append(f"{nk}\t{old_tok.strip()} -> {new_tok.strip()}")
        nv = ''.join(ct)
        if nv != cur[nk]:
            cur[nk] = nv; changed[nk] += 1
open(out, 'w', encoding='utf-8').write(json.dumps(cur, ensure_ascii=False, indent=2) + ('\n' if raw.endswith('\n') else ''))
print('texts changed:', len(changed), '| words put back:', len(report))
if '--report' in sys.argv:
    for r in report: print(r)
