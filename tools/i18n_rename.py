"""Translation keys and placeholders (r26): language files, code that uses the keys, JavaScript.

Ported from DaemoxCP Mail (tools/i18n_rename.py).

  - the language files: the keys renamed, and the {placeholders} renamed inside the texts; if in the same text two
    placeholders end up with the same name, or two keys on the same new key, it stops;
  - the keys quoted in the code: exact strings in quotes and {{t:key}}, in the Java (with the page scripts inside
    PanelContent's text blocks), in the Java tests and in the browser tests; for a plural, also its base without
    .one/.other, as trn() and tn() take it;
  - the placeholders in the JavaScript: the keys of the objects passed to t()/tn()/tNodes(), and the shorthand
    properties { name } (which become { newName: name }).
The Java of the placeholders (the Map.of passed to I18n.tr/trn/t) is done by PlaceholderRename.java, with the compiler.

Both maps are "old new" lines; a line starting with # is a comment.

Usage, from the project root: python3 tools/i18n_rename.py <keys.txt> <placeholders.txt> [--dry]
"""
import re, sys, json, glob, collections

args = [a for a in sys.argv[1:] if a != "--dry"]
dry = "--dry" in sys.argv


def read_map(path):
    return dict(l.split() for l in open(path, encoding="utf-8") if l.strip() and not l.startswith("#"))


keys, ph = read_map(args[0]), read_map(args[1])
counts = collections.Counter()
problems = []

# 1. language files
PH = re.compile(r"\{([A-Za-z_][A-Za-z0-9_]*)\}")
for lang in ("it", "en"):
    p = f"src/main/resources/lang/{lang}.json"
    raw = open(p, encoding="utf-8").read()
    d = json.loads(raw, object_pairs_hook=collections.OrderedDict)
    out = collections.OrderedDict()
    for k, v in d.items():
        nk = keys.get(k, k)
        if nk != k: counts[f"keys {lang}"] += 1
        if isinstance(v, str):
            names = PH.findall(v)
            finals = [ph.get(n, n) for n in names]
            if len(set(finals)) < len(set(names)):
                problems.append(f"{lang}:{k}: two placeholders on the same name {names}")

            def r(m):
                n = m.group(1)
                if n in ph:
                    counts[f"placeholders {lang}"] += 1
                    return "{" + ph[n] + "}"
                return m.group(0)
            v = PH.sub(r, v)
        if nk in out: problems.append(f"{lang}: duplicate key {nk}")
        out[nk] = v
    if not dry and not problems:
        # the same layout as the file had: two spaces, the characters as they are, a newline at the end
        with open(p, "w", encoding="utf-8") as f:
            f.write(json.dumps(out, ensure_ascii=False, indent=2) + ("\n" if raw.endswith("\n") else ""))

# 2. the keys quoted in the code. A plural is written there without its ending: I18n.trn("key", n, ...) and
# tn('key', n) add .one or .other, so the base of every renamed key.one/key.other pair is renamed too.
code_keys = dict(keys)
for k, nk in keys.items():
    for end in (".one", ".other"):
        if k.endswith(end) and nk.endswith(end):
            base, nbase = k[: -len(end)], nk[: -len(end)]
            if code_keys.get(base, nbase) != nbase: problems.append(f"plural base {base}: two new names")
            code_keys[base] = nbase
keys = code_keys
alt = "|".join(sorted(map(re.escape, keys), key=len, reverse=True))
QK = re.compile(r"""(\\?['"])(""" + alt + r""")(\\?['"])""")
TK = re.compile(r"""\{\{t:(""" + alt + r""")\}\}""")
# 3. the placeholders in the objects of t()/tn()/tNodes()
I18N_CALL = re.compile(r"""\b(?:t|tn|tNodes)\(\s*\\?['"][^'"]+\\?['"]\s*,\s*(?:[^,{}()'"]+,\s*)?\{""")
phalt = "|".join(sorted(map(re.escape, ph), key=len, reverse=True))
OBJKEY = re.compile(r"([{,]\s*)(" + phalt + r")(\s*:)(?!:)")
SHORT = re.compile(r"([{,]\s*)(" + phalt + r")(\s*(?=[,}]))")


def js_placeholders(text, where):
    out, last = [], 0
    for m in I18N_CALL.finditer(text):
        i, depth = m.end() - 1, 0
        while i < len(text):
            if text[i] == "{": depth += 1
            elif text[i] == "}":
                depth -= 1
                if depth == 0: break
            i += 1
        obj = text[m.end() - 1:i + 1]

        # only the first level: the objects nested inside the values stay
        def r_key(mm):
            counts["placeholders js " + where] += 1
            return mm.group(1) + ph[mm.group(2)] + mm.group(3)

        def r_short(mm):
            counts["placeholders js abbreviated " + where] += 1
            return mm.group(1) + ph[mm.group(2)] + ": " + mm.group(2) + mm.group(3)
        new = OBJKEY.sub(r_key, obj)
        new = SHORT.sub(r_short, new)
        out.append(text[last:m.end() - 1]); out.append(new); last = i + 1
    out.append(text[last:])
    return "".join(out)


files = glob.glob("src/main/java/**/*.java", recursive=True) + glob.glob("tests/**/*.java", recursive=True) \
      + glob.glob("tests/*.js")
changed = 0
for f in sorted(files):
    t = open(f, encoding="utf-8").read()

    def r_q(m):
        if m.group(1).lstrip("\\") != m.group(3).lstrip("\\"): return m.group(0)
        counts["keys in the code"] += 1
        return m.group(1) + keys[m.group(2)] + m.group(3)
    # with an empty map the alternation is empty and would match the empty string
    t2 = QK.sub(r_q, t) if keys else t
    t2 = TK.sub(lambda m: (counts.update(["keys {{t:}}"]) or "{{t:" + keys[m.group(1)] + "}}"), t2) if keys else t2
    if ph:
        t2 = js_placeholders(t2, "in the java" if f.endswith(".java") else "browser tests")
    if t2 != t:
        changed += 1
        if not dry and not problems: open(f, "w", encoding="utf-8").write(t2)
print(f"code files changed: {changed}{' (dry run)' if dry else ''}")
for k, v in sorted(counts.items()): print(f"  {k}: {v}")
for p in problems: print("  PROBLEM", p)
sys.exit(1 if problems else 0)
