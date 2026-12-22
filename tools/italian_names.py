"""Which parts of a name are Italian. Ported from DaemoxCP Mail (tools/italian_names.py), with the corpora of this
project.

English: the words of en.json's texts and the technical words, also as a plural or a verb form (-s, -es, -ies, -ed,
-ing, -er). Italian: a part that is not English and either is a word of it.json's texts or is not in the system
dictionary either. The big dictionary alone is not enough: it holds "lingua", "pagina", "porta". The comments are
not a corpus: they quote the old Italian names they explain. Every name listed is still decided by hand: the list is where to look, not a verdict.

Usage: python3 tools/italian_names.py <project root> <names.txt>   (one name per line, the rest of the line kept)
"""
import re, json, os, sys
ROOT = sys.argv[1]
# the placeholders ({nome}, {{t:key}}) are names, not words of the text
def words_of(s): return set(w.lower() for w in re.findall(r"[A-Za-z']+", re.sub(r"\{\{[^}]*\}\}|\{[^}]*\}", " ", s)) for w in w.split("'") if w)
en = json.load(open(f"{ROOT}/src/main/resources/lang/en.json", encoding="utf-8"))
it = json.load(open(f"{ROOT}/src/main/resources/lang/it.json", encoding="utf-8"))
EN_WORDS = set().union(*(words_of(v) for v in en.values() if isinstance(v, str)))
IT_WORDS = set().union(*(words_of(v) for v in it.values() if isinstance(v, str)))
DICT = set(w.strip().lower() for w in open("/usr/share/dict/words", encoding="utf-8", errors="ignore"))
TECH_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "technical-words.txt")
TECH = set(open(TECH_FILE).read().split()) if os.path.exists(TECH_FILE) else set()
def known(p, words):
    if p in words: return True
    for suffix, back in (("ies", "y"), ("es", ""), ("s", ""), ("ed", ""), ("ed", "e"), ("ing", ""), ("ing", "e"), ("er", ""), ("er", "e"), ("ly", "")):
        if p.endswith(suffix) and p[: -len(suffix)] + back in words: return True
    return False
ENGLISH = EN_WORDS | TECH
def italian(p):
    return len(p) >= 3 and not known(p, ENGLISH) and (p in IT_WORDS or not known(p, DICT | TECH))
def parts(name):
    s = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", name)
    s = re.sub(r"([A-Z]+)([A-Z][a-z])", r"\1 \2", s)
    return [re.sub(r"\d+$", "", p.lower()) for p in re.split(r"[\s_\-$]+", s) if p and not p.isdigit()]
def italian_parts(name):
    return [p for p in parts(name) if italian(p)]
if __name__ == "__main__":
    for l in open(sys.argv[2], encoding="utf-8"):
        n = l.split("\t")[0]
        ip = italian_parts(n)
        if ip: print(n + "\t" + ",".join(ip) + "\t" + "\t".join(l.rstrip("\n").split("\t")[1:]))
