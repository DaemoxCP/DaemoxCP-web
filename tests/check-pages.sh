#!/bin/sh
# Generates all the panel pages and checks their JavaScript with a real parser,
# then the structure of the HTML (at the bottom).
#
# Finds the class of error that the Java compiler does NOT see: inside a text block the
# backslash-n sequence is a Java escape, it becomes a real newline and breaks the
# JavaScript string. The browser stops there and the whole page is left without scripts — all
# the indicators spin and it looks like the calls never finish, while they never started.
#
# To be run from the project root, BEFORE delivering a jar.
set -e

# The jar is REBUILT before looking at it.
#
# Without this line, if the compilation fails the check runs on the OLD jar and
# announces "all valid" while the source is broken. It happened on 03/09/2026: the
# green message came from a jar built twenty minutes earlier. A check that measures a
# different thing from what it seems to measure is worse than no check at all.
mvn -o -q package -DskipTests

DIR=$(mktemp -d)
javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java
java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator "$DIR" >/dev/null
python3 - "$DIR" <<'PY'
import io, re, glob, sys
for f in sorted(glob.glob(sys.argv[1] + "/*.html")):
    s = io.open(f, encoding="utf-8").read()
    # In front, the language dictionary (/i18n/<language>.js, which the page loads in the head):
    # a page that also declared its own t or tn would give an error here, as in the browser.
    lang = "en" if f.endswith(".en.html") else "it"
    dictionary = io.open(sys.argv[1] + "/i18n/" + lang + ".js", encoding="utf-8").read()
    js = "\n;\n".join([dictionary] + [p for p in re.findall(r"<script\b[^>]*>(.*?)</script>", s, re.S) if p.strip()])
    io.open(f[:-5] + ".js", "w", encoding="utf-8").write(js)
PY
bad=0; total=0
for f in "$DIR"/*.js; do
    total=$((total+1)); n=$(basename "$f" .js)
    if node --check "$f" 2>/dev/null; then
        printf "  OK       %s\n" "$n"
    else
        printf "  ERROR    %s\n" "$n"; node --check "$f" 2>&1 | sed -n '2,4p' | sed 's/^/           /'
        bad=$((bad+1))
    fi
done
# The structure: every opened element must be closed, and the footer sits directly in the <body>.
#
# The JavaScript check above does not see it, and the browser does not report it either: it
# repairs broken HTML silently, in its own way. On 26/09/2026 the /firewall page did not close
# its container, and the footer ended up inside the 1200px wide box instead of spanning the page.
if python3 - "$DIR" <<'PY'
import sys, glob, os
from html.parser import HTMLParser

VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr"}

class Structure(HTMLParser):
    # script and style: HTMLParser passes their content as text, the tags inside JS strings do not count.
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.stack, self.problems = [], []
    def handle_starttag(self, tag, attrs):
        if tag == "footer" and [t for t, _ in self.stack] != ["html", "body"]:
            self.problems.append("footer inside " + " > ".join(e for _, e in self.stack))
        if tag not in VOID:
            a = dict(attrs)
            name = tag + ("." + a["class"].split()[0] if a.get("class") else "") + ("#" + a["id"] if a.get("id") else "")
            self.stack.append((tag, "%s (line %d)" % (name, self.getpos()[0])))
    def handle_endtag(self, tag):
        for i in range(len(self.stack) - 1, -1, -1):
            if self.stack[i][0] == tag:
                if i != len(self.stack) - 1:
                    self.problems.append("</%s> on line %d also closes %s"
                                         % (tag, self.getpos()[0], ", ".join(e for _, e in self.stack[i + 1:])))
                del self.stack[i:]
                return
        self.problems.append("</%s> on line %d without an opening tag" % (tag, self.getpos()[0]))

import re
broken = 0
pages = sorted(glob.glob(sys.argv[1] + "/*.html"))
for f in pages:
    text = open(f, encoding="utf-8").read()
    p = Structure()
    p.feed(text)
    p.close()
    problems = p.problems + (["left open: " + ", ".join(e for _, e in p.stack)] if p.stack else [])
    # What the server completes on every request (frame, texts, language) must not stay
    # written: a placeholder left over is a text missing from the real page.
    for left in sorted(set(re.findall(r"\{\{(?:t:[^}]*|LAYOUT:[^}]*|LANGUAGE_SWITCH|lang|i18nVersion)\}\}", text))):
        problems.append("placeholder left: " + left)
    # No browser window: alert(), confirm() and prompt() stop the page, ignore the panel's language and theme, and
    # confirm() has OK already selected. The panel's windows (panelConfirm, panelPrompt, panelSay, Layout.DIALOGS)
    # take their place; window.confirm and window.prompt stay only as panelAsk's fallback without Bootstrap.
    for script in re.findall(r"<script\b[^>]*>(.*?)</script>", text, re.S):
        for m in re.finditer(r"(?<![\w.$])(alert|confirm|prompt)\(", script):
            line = script[:m.start()].count("\n") + 1
            problems.append("browser window %s() in a script, line %d of the script" % (m.group(1), line))
    if problems:
        broken += 1
        print("  STRUCTURE %s" % os.path.basename(f)[:-5])
        for g in problems[:5]:
            print("           " + g)
print()
print("STRUCTURE IN ORDER IN ALL %d PAGES" % len(pages) if broken == 0
      else "%d PAGES OF %d WITH A BROKEN STRUCTURE" % (broken, len(pages)))
sys.exit(1 if broken else 0)
PY
then structureBroken=0; else structureBroken=1; fi

rm -rf "$DIR"
echo
if [ "$bad" -eq 0 ]; then echo "ALL $total PAGES HAVE VALID JAVASCRIPT"; else echo "$bad PAGES OF $total WITH BROKEN JAVASCRIPT"; fi
# Every notice of the kind its words are (green for done, red for refused): read in the sources.
notices=0; node "$(dirname "$0")/notice-kinds.js" || notices=1
node "$(dirname "$0")/silent-copies.js" || notices=1
# Every button and card that a text sends to is there, with that name: read in the sources too.
names=0; node "$(dirname "$0")/named-buttons.js" || names=1
if [ "$bad" -ne 0 ] || [ "$structureBroken" -ne 0 ] || [ "$notices" -ne 0 ] || [ "$names" -ne 0 ]; then exit 1; fi
