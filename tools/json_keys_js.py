"""The JSON keys in the JavaScript of a slice of the panel (r26), with the rules of DaemoxCP Mail's jsonkeys.py.

The Java side is renamed with the compiler (tools/JsonKeys.java); here the JavaScript that reads and writes the same
keys: the page scripts inside PanelContent's text blocks, between two markers, and the browser tests.

Changed:  .key and ?.key not followed by "(";  ['key'] and ["key"];  key: and 'key': in an object literal.
Left:     the keys in the placeholder objects of t(), tn(), tNodes() (they are the texts' placeholders), and the
          translation keys ('cronPage.when', {{t:...}}), masked before the rules.
Listed for a look by hand: loose strings 'key' and shorthand properties { key }.

With --values the map holds code values instead (r26: levels, phases, verdicts): the loose strings 'value' are changed
too, and the keys of the object literals that map a value to something ({ wait: 'danger' }); .value is left, since a
value is never read as a property.

Usage: python3 tools/json_keys_js.py <map.txt> <file>[:<start marker>:<end marker or EOF>] ... [--dry] [--values]
"""
import re, sys, json, collections

args = [a for a in sys.argv[1:] if a not in ("--dry", "--values")]
dry = "--dry" in sys.argv
values = "--values" in sys.argv
mp = dict(l.split() for l in open(args[0], encoding="utf-8") if l.strip() and not l.startswith("#"))
alt = "|".join(sorted(map(re.escape, mp), key=len, reverse=True))
JS_PROP = re.compile(r'((?:\?\.|(?<![\w$.])\.|(?<=[\w$\])"\'])\.))(' + alt + r')\b(?![\w-]|\s*\()')
JS_BRACKET = re.compile(r"(\[\s*)(['\"])(" + alt + r")\2(\s*\])")
JS_OBJKEY = re.compile(r"([{,]\s*)(" + alt + r")(\s*:)(?!:)")
JS_QUOTED_OBJKEY = re.compile(r"([{,]\s*)(['\"])(" + alt + r")\2(\s*:)")
JS_LOOSE = re.compile(r"(?<![\w$\[])(['\"])(" + alt + r")\1(?!\s*[\]:])")
JS_SHORT = re.compile(r"[{,]\s*(" + alt + r")\s*(?=[,}])")
I18N_KEYS = set(json.load(open("src/main/resources/lang/it.json", encoding="utf-8")))
MASKABLE = re.compile(r"""(\\?['"])([A-Za-z][\w-]*(?:\.[\w-]+)+)\1|\{\{t:[^}]+\}\}""")
I18N_CALL = re.compile(r"""\b(?:t|tn|tNodes)\(\s*\\?['"][^'"]+\\?['"]\s*,\s*(?:[^,{}()'"]+,\s*)?\{""")
counts = collections.Counter()
review = []


def protected_ranges(text):
    out = []
    for m in I18N_CALL.finditer(text):
        i, depth = m.end() - 1, 0
        while i < len(text):
            if text[i] == "{": depth += 1
            elif text[i] == "}":
                depth -= 1
                if depth == 0: break
            i += 1
        out.append((m.end() - 1, i))
    return out


def rename(text):
    saved = []
    def mask(mo):
        if mo.group(2) is None or mo.group(2) in I18N_KEYS:
            saved.append(mo.group(0)); return f"\x00{len(saved) - 1}\x00"
        return mo.group(0)
    text = MASKABLE.sub(mask, text)
    def prop(m): counts[".key"] += 1; return m.group(1) + mp[m.group(2)]
    if not values: text = JS_PROP.sub(prop, text)
    def br(m): counts["['key']"] += 1; return m.group(1) + m.group(2) + mp[m.group(3)] + m.group(2) + m.group(4)
    text = JS_BRACKET.sub(br, text)
    def qobj(m): counts["'key':"] += 1; return m.group(1) + m.group(2) + mp[m.group(3)] + m.group(2) + m.group(4)
    text = JS_QUOTED_OBJKEY.sub(qobj, text)
    prot = protected_ranges(text)
    def obj(m):
        if any(a <= m.start(2) < b for a, b in prot):
            counts["key: left (a placeholder of t())"] += 1; return m.group(0)
        counts["key:"] += 1; return m.group(1) + mp[m.group(2)] + m.group(3)
    text = JS_OBJKEY.sub(obj, text)
    if values:
        def loose(m): counts["'value'"] += 1; return m.group(1) + mp[m.group(2)] + m.group(1)
        text = JS_LOOSE.sub(loose, text)
    return re.sub(r"\x00(\d+)\x00", lambda mo: saved[int(mo.group(1))], text)


for spec in args[1:]:
    parts = spec.split(":", 2)
    path = parts[0]
    whole = open(path, encoding="utf-8").read()
    if len(parts) == 3:
        if not parts[1] or not parts[2]:
            sys.exit(f"empty marker in {spec!r}: an empty end marker would select nothing")
        a = whole.index(parts[1]); b = len(whole) if parts[2] == "EOF" else whole.index(parts[2], a)
    else:
        a, b = 0, len(whole)
    seg = whole[a:b]
    new = rename(seg)
    first_line = whole.count("\n", 0, a) + 1
    for m in ([] if values else JS_LOOSE.finditer(new)):
        review.append(f"{path}:{first_line + new.count(chr(10), 0, m.start())}\tloose string\t{m.group(0)}")
    for m in JS_SHORT.finditer(new):
        review.append(f"{path}:{first_line + new.count(chr(10), 0, m.start())}\tshorthand\t{m.group(0).strip()}")
    if new != seg and not dry:
        open(path, "w", encoding="utf-8").write(whole[:a] + new + whole[b:])
for k, v in sorted(counts.items()): print(f"  {k}: {v}")
print(f"to look at by hand: {len(review)}")
for r in review: print("  " + r)
