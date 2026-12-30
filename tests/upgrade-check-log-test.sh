#!/bin/sh
# The rules with which the panel's update reads the log of a start (--check-log), on starts written the way the panel
# writes them: a quiet start, a start with the real migrations seen on the VM on 25/11/2026, a start with a warning.
# The first start may have migrations and no warning; the second must have neither. Runs anywhere with sh and grep.
# The rules are daemoxcp-web-update's (src/main/resources/upgrade) since the one-click update: they are read through
# tools/upgrade/upgrade-panel.sh, its wrapper, so that the old name keeps answering as before.
#
# Usage, from the project root: sh tests/upgrade-check-log-test.sh

set -u
SCRIPT=$(dirname "$0")/../tools/upgrade/upgrade-panel.sh
T=$(mktemp -d "${TMPDIR:-/tmp}/upgrade-check-log.XXXXXX")
trap 'rm -rf "$T"' EXIT
failed=0
check() {
    if [ "$2" = "$3" ]; then echo "  OK     $1"; else echo "  FAILED $1 (expected $2, got $3)"; failed=$((failed + 1)); fi
}
outcome() {
    sh "$SCRIPT" --check-log "$1" "$2" > "$T/out" 2>&1
    echo $?
}

# A quiet start, as on the VM after the second restart of 25/11/2026.
cat > "$T/quiet.log" <<'EOF'
=== upgrade-panel.sh 2026-11-26-080000: second-start ===
Panel pages written: 17 in /home/panel/admin_pages
Starting in web-only mode: no on-screen menu.
The menu can be opened beside it: the same line without --web, as root, in a terminal.
Nov 25, 2026 8:21:17 AM org.daemoxcp.web.webserver.SSLWebServer createSSLContext
INFO: TLS: 1 certificate(s), RSA key
Nov 25, 2026 8:21:18 AM org.daemoxcp.web.webserver.SSLWebServer start
INFO: Server started on port 2096
[Report] Scheduler started (checks every 15 minutes whether it is time)
DaemoxCP Web server started on port 2096
Open your browser and navigate to https://panel.rehearsal.test:2096
EOF

# The migrations of 25/11/2026, as the panel wrote them on the VM.
{
    sed -n '1,4p' "$T/quiet.log"
    cat <<'EOF'
Nov 25, 2026 7:46:23 AM org.daemoxcp.web.system.MysqlSslDir fixDir
INFO: [MysqlSslDir] DONE: /home/panel/configurations_files/mysql/ssl was root:wheel rwxr-x---, where mysqld could not reach its certificates; now root:mysql rwxr-x---
Nov 25, 2026 7:46:24 AM org.daemoxcp.web.system.MysqlSslDir reloadTls
INFO: [MysqlSslDir] DONE: MySQL had TLS off and has it on now, without a restart
Nov 25, 2026 4:10:02 AM org.daemoxcp.web.system.EnglishComments translate
INFO: [EnglishComments] /usr/local/etc/nginx/nginx.conf: comments in English
INFO: [EnglishComments] 6 file(s) with their comments in English
INFO: Cron of root: disabled jobs moved to the mark #[off]
INFO: Renamed /home/panel/configurations_files/vhosts_eliminati to /home/panel/configurations_files/vhosts_deleted
fail2ban: jail [daemoxcp-web-auth] rewritten (/usr/local/etc/fail2ban/jail.local)
EOF
    sed -n '5,$p' "$T/quiet.log"
} > "$T/migrations.log"

# The panel in two processes (PRIVILEGE-SEPARATION.md, from build 256): the root part prints that the web part answers,
# never "server started on port". The first start after the upgrade sets up the web part, as on the VM on 27/11/2026.
cat > "$T/separated-quiet.log" <<'EOF'
=== upgrade-panel.sh 2026-11-27-100000: second-start ===
Panel pages written: 17 in /home/panel/admin_pages
Starting in web-only mode: no on-screen menu.
The menu can be opened beside it: the same line without --web, as root, in a terminal.
Nov 27, 2026 1:01:33 AM org.daemoxcp.web.system.PanelSeparation startOrReason
INFO: Panel web part started as daemoxcp_web (pid 30916) on port 2096; the root part answers only on /var/run/daemoxcp-web/root.sock
[Report] Scheduler started (checks every 15 minutes whether it is time)
DaemoxCP Web: the web part answers on port 2096 as daemoxcp_web; this process (root) has no port
Listening. To stop it: kill 938
EOF
{
    sed -n '1,4p' "$T/separated-quiet.log"
    cat <<'EOF'
Nov 27, 2026 12:21:40 AM org.daemoxcp.web.system.PanelSeparation prepare
INFO: [PanelSeparation] DONE: user and group daemoxcp_web created (no password, no shell, home /nonexistent): the panel's web part runs with it
Nov 27, 2026 12:21:41 AM org.daemoxcp.web.system.PanelSeparation prepareFiles
INFO: [PanelSeparation] DONE: 8 paths set for the web part (daemoxcp_web): /var/run/daemoxcp-web root:daemoxcp_web rwxr-x---, /home/panel/database root:daemoxcp_web rwx--x---
EOF
    sed -n '5,$p' "$T/separated-quiet.log"
} > "$T/separated-first.log"
# A separated start that fell back to one process: the old line, with the reason as a warning.
{
    sed -n '1,4p' "$T/quiet.log"
    echo "WARNING: [runAsRootPart] the panel runs as one process, as root: the web part did not answer within 90 seconds"
    sed -n '5,$p' "$T/quiet.log"
} > "$T/fell-back.log"
# A separated start that could not start (fail closed, 28/11/2026): nothing served, the reason as SEVERE. Its tag is
# the method that writes it (startWebServer) since 18/12/2026, before the class it is about (PanelSeparation).
{
    sed -n '1,4p' "$T/quiet.log"
    echo "SEVERE: [startWebServer] NOT STARTED: the panel does not serve port 2096 as root (fail closed): the web part did not answer within 90 seconds. Fix it and run: service daemoxcp_web restart. The terminal menu works as always."
} > "$T/not-started.log"
# A start that is not over: the migrations ran, the server has not said it started.
sed -n '1,6p' "$T/quiet.log" > "$T/unfinished.log"

# A start with a warning in it.
{ cat "$T/quiet.log"; echo "WARNING: [MysqlListen] ROLLED_BACK: MySQL does not answer after the restart; my.cnf put back"; } > "$T/warning.log"
{ cat "$T/quiet.log"; echo "java.lang.IllegalStateException: something broke"; } > "$T/exception.log"
{ cat "$T/quiet.log"; echo "WARNING: Both /var/db/webpanel/sistema and /var/db/webpanel/system exist: leaving the old one in place"; } > "$T/both.log"

echo "== A quiet start =="
check "first start: go" 0 "$(outcome "$T/quiet.log" first)"
check "second start: go" 0 "$(outcome "$T/quiet.log" second)"

echo "== The migrations of 25/11/2026 =="
check "first start: go, the migrations listed" 0 "$(outcome "$T/migrations.log" first)"
check "all seven migration lines are seen" 7 "$(sh "$SCRIPT" --check-log "$T/migrations.log" first | grep -cE '^[0-9]+:')"
check "second start: the same lines stop it" 1 "$(outcome "$T/migrations.log" second)"
check "the TLS certificate line and the started server are not migrations" 0 \
    "$(sh "$SCRIPT" --check-log "$T/quiet.log" first | grep -c '^[0-9]*:')"

echo "== When the start is over =="
check "one process: over at \"server started on port\"" 1 "$(sh "$SCRIPT" --check-log "$T/quiet.log" first | grep -c '^start finished: yes$')"
check "separated: over once the web part answers" 1 "$(sh "$SCRIPT" --check-log "$T/separated-quiet.log" first | grep -c '^start finished: yes$')"
check "the migrations ran, no line of a started server: not over" 1 "$(sh "$SCRIPT" --check-log "$T/unfinished.log" first | grep -c '^start finished: no$')"

echo "== The panel in two processes =="
check "the first start: go, the web part's user and files listed as migrations" 0 "$(outcome "$T/separated-first.log" first)"
check "  both lines seen" 2 "$(sh "$SCRIPT" --check-log "$T/separated-first.log" first | grep -cE '^[0-9]+:INFO: \[PanelSeparation\] DONE:')"
check "  the second start with them: stopped" 1 "$(outcome "$T/separated-first.log" second)"
check "a quiet second start: go (the web part's start line is not a migration)" 0 "$(outcome "$T/separated-quiet.log" second)"
check "the separation fell back to one process: stopped, even the first start" 1 "$(outcome "$T/fell-back.log" first)"
check "the separation could not start (fail closed): the start is over, and it stops the upgrade" 1 "$(outcome "$T/not-started.log" first)"

echo "== What stops even the first start =="
check "a warning (a migration that went back)" 1 "$(outcome "$T/warning.log" first)"
check "an exception" 1 "$(outcome "$T/exception.log" first)"
check "two names for the same thing" 1 "$(outcome "$T/both.log" first)"

echo "== What the panel of before said too =="
printf 'WARNING: [A] of an older start\nStarting in web-only mode: no on-screen menu.\nWARNING: [B] how this server is made\nINFO: [C] fine\nDaemoxCP Web: the work at start is over\nWARNING: [D] weeks after its start\n' > "$T/before.log"
said() {
    printf 'Starting in web-only mode: no on-screen menu.\n%s\nINFO: DaemoxCP Web server started on port 2096\n' "$1" > "$T/after.log"
    sh "$SCRIPT" --check-log "$T/after.log" "$2" "$T/before.log" > "$T/out" 2>&1
    echo $?
}
check "the same words at its last start: a state of the server, go" 0 "$(said 'WARNING: [B] how this server is made' second)"
check "  at an older start only (one of a version that went back, say): stopped" 1 "$(said 'WARNING: [A] of an older start' first)"
check "  said after its start was over: stopped, it is not what a start says" 1 "$(said 'WARNING: [D] weeks after its start' first)"
check "  other words: stopped" 1 "$(said 'WARNING: [B] how this server is made now' first)"
# The web part's and the work part's logs have lines of their own for the same.
printf 'WARNING: [A] of an older start\nStarting the work part\nWARNING: [B] how this server is made\nDaemoxCP Web work part as daemoxcp_work, pid 7, routes [x], no system commands\nWARNING: [D] weeks after its start\n' > "$T/before.log"
check "the other parts' logs: the same words at the last start, go" 0 "$(said 'WARNING: [B] how this server is made' second)"
check "  after it: stopped" 1 "$(said 'WARNING: [D] weeks after its start' first)"
check "  before it: stopped" 1 "$(said 'WARNING: [A] of an older start' first)"
for part in Web:web Work:work; do
    java=$(dirname "$0")/../src/main/java/org/daemoxcp/web/${part%%:*}PartMain.java
    check "  the ${part##*:} part does write both lines" 2 "$(grep -c "System.out.println(\"Starting the ${part##*:} part\");\|Product.NAME + \" ${part##*:} part \(on port\|as\) \"" "$java")"
done
check "  an exception is never excused" 1 "$(said 'java.lang.IllegalStateException: x' first)"

echo
[ "$failed" -eq 0 ] && { echo "ALL GREEN"; exit 0; }
echo "$failed CHECKS FAILED"; exit 1
