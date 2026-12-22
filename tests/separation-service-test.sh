#!/bin/sh
# The panel in two processes, on the real service (PanelSeparation, 27/11/2026). Run as root on a test machine with
# the panel installed as a service, from any folder, with the tests compiled (tests/README.md) in CLASSES (the socket's
# probe and the console's secrets writer run from there; until 28/11/2026 they were read from /root/sp/classes,
# a folder nobody knew the test needed):
#   CLASSES=/path/to/compiled/tests sh tests/separation-service-test.sh
# With the panel's name, the sign-in page is asked too (it is behind the Host check; /health is not):
#   CLASSES=... HOST=panel.example.com sh tests/separation-service-test.sh
# It restarts the service several times and plants faults; every change it makes is put back before it ends
# (the service's options, the user's comment, the jar's mode). Never on a production server.

PANEL=/home/panel
CLASSES=${CLASSES:-}
for c in org/daemoxcp/web/webserver/SocketProbe.class org/daemoxcp/web/security/ConsoleSecretsWrite.class; do
    if [ -z "$CLASSES" ] || [ ! -f "$CLASSES/$c" ]; then
        echo "The compiled tests are needed: CLASSES=<folder> (with $c). Nothing was changed."
        exit 2
    fi
done
LOG=/var/db/daemoxcp-web/panel.log
WLOG=/var/db/daemoxcp-web/panel-web.log
USER=daemoxcp_web
PORT=$(sockstat -46l | awk '/:2096 /{print "2096"; exit}')
[ -n "$PORT" ] || PORT=2096
failed=0
check() { if eval "$2"; then echo "  OK     $1"; else echo "  FAILED $1"; failed=$((failed + 1)); fi; }

# A restart that waits for the panel to say how it serves; the log's new lines in $NEW.
restart() {
    L=$(wc -l < "$LOG" | tr -d ' ')
    service daemoxcp_web restart > /dev/null 2>&1
    for i in $(seq 1 120); do
        sleep 1
        tail -n +"$L" "$LOG" | grep -qE "the web part answers on port|server started on port|\[startWebServer\] NOT STARTED" && break
    done
    NEW=$(tail -n +"$L" "$LOG")
}
# The service stopped within 20 seconds: after NOT STARTED the JVM still runs its shutdown hooks for a moment, and a
# status asked at once can still find it (closing run of 19/12/2026).
stopped() {
    for i in $(seq 1 20); do
        service daemoxcp_web status > /dev/null 2>&1 || return 0
        sleep 1
    done
    return 1
}
listener() { sockstat -46l -p "$PORT" | awk -v p=":$PORT" 'NR > 1 && $6 ~ p"$" {print $1; exit}'; }
rootpid() { ps -axo user,pid,command | awk '$1 == "root" && /[d]aemoxcp-web.jar --web$/ {print $2; exit}'; }
webpid() { ps -axo user,pid,command | awk -v u="$USER" '$1 == u && /[d]aemoxcp-web.jar --web-part/ {print $2; exit}'; }
# How many root parts run: a check that stops or kills "the" root part first makes sure there is one.
roots() { ps -axo user,command | awk '$1 == "root" && /[d]aemoxcp-web.jar --web$/' | wc -l | tr -d ' '; }
asuser() { chroot -u "$USER" -g "$USER" -G "$USER" / "$@" > /dev/null 2>&1; }
# A page answered with 200 within 3 seconds: /health at 127.0.0.1, any other path at the panel's name (HOST).
answers() {
    if [ "$1" = "/health" ]; then
        [ "$(curl -sk -m 3 -o /dev/null -w '%{http_code}' "https://127.0.0.1:$PORT/health")" = 200 ]
    else
        [ "$(curl -sk -m 3 --resolve "$HOST:$PORT:127.0.0.1" -o /dev/null -w '%{http_code}' "https://$HOST:$PORT$1")" = 200 ]
    fi
}
# The web part answering /health within 30 seconds. A web part just started on a busy machine took more than the 3
# seconds of answers() for its first TLS handshake (closing run of 21/12/2026: its TLS context alone took 3 to 8 s), so
# a check about what it does when the root part goes away first waits for it to be ready, or it measures its start.
ready() {
    for i in $(seq 1 30); do
        answers /health && return 0
        sleep 1
    done
    return 1
}

OPTS=$(sysrc -n daemoxcp_web_opts 2>/dev/null)

echo "== 1. Two processes =="
restart
check "the web part answers on the port as $USER" '[ "$(listener)" = "$USER" ]'
R=$(rootpid); W=$(webpid)
check "the root part runs as root, the web part as $USER (root $R, web $W)" '[ -n "$R" ] && [ -n "$W" ]'
check "the root part listens on no TCP port" '[ -z "$(sockstat -46l -P tcp | awk -v p="$R" "\$3 == p")" ]'
check "the web part's supervisor runs as $USER too" 'ps -axo user,command | grep -q "^$USER  *daemon: daemoxcp-web-part\["'
G=$(id -g "$USER")
check "the web part's groups: its own only (procstat: $(procstat -s "$W" | awk 'NR == 2 {print $NF}'))" '[ "$(procstat -s "$W" | awk "NR == 2 {print \$NF}")" = "$G,$G" ] || [ "$(procstat -s "$W" | awk "NR == 2 {print \$NF}")" = "$G" ]'
check "the web part runs no system command: its start line says so" 'grep "web part on port" "$WLOG" | tail -1 | grep -q ", pid $W, no system commands$"'
check "  it got IPv4 or IPv6 first from the root part, on its command line" 'ps -o command= -p "$W" | grep -q -- "-Ddaemoxcp.web.outbound="'
check "  and it has no child process" '[ -z "$(pgrep -P "$W")" ]'

echo
echo "== 2. The files =="
check "database/ root's alone, 0700: the web part opens no database (stage 6)" '[ "$(stat -f "%Sp %Su:%Sg" $PANEL/database)" = "drwx------ root:wheel" ]'
check "database/auth/ root's, 0700: the root part signs in" '[ "$(stat -f "%Sp %Su:%Sg" $PANEL/database/auth)" = "drwx------ root:wheel" ]'
check "  auth.db root's, 0600, and so is every file there" '[ "$(stat -f "%Sp %Su" $PANEL/database/auth/auth.db)" = "-rw------- root" ] && [ -z "$(find $PANEL/database/auth ! -user root)" ]'
check "the panel's database root's, 0600" '[ "$(stat -f "%Sp %Su" $PANEL/database/daemoxcp-web.db)" = "-rw------- root" ]'
check "config/ 0750 root:$USER, the root part's secrets 0600 root, the web part's 0640 root:$USER" \
    '[ "$(stat -f "%Sp %Su:%Sg" $PANEL/config)" = "drwxr-x--- root:$USER" ] && [ "$(stat -f "%Sp %Su" $PANEL/config/panel-secrets.properties)" = "-rw------- root" ] && [ "$(stat -f "%Sp %Su:%Sg" $PANEL/config/web-secrets.properties)" = "-rw-r----- root:$USER" ]'
check "the web part's secrets file has the TLS key only: no sign-in key, no SMTP password, no data key, no MySQL root password" \
    '[ -z "$(grep -vE "^(#|panel_tls_key=|$)" $PANEL/config/web-secrets.properties)" ]'
check "the socket 0660 root:$USER in a 0750 folder" '[ "$(stat -f "%Sp %Su:%Sg" /var/run/daemoxcp-web/root.sock)" = "srw-rw---- root:$USER" ] && [ "$(stat -f "%Sp" /var/run/daemoxcp-web)" = "drwxr-x---" ]'

echo
echo "== 3. What $USER reads, and what not =="
check "it reads its secrets, and not the sign-in's database (the root part's since stage 6)" '! asuser test -r $PANEL/database/auth/auth.db && asuser test -r $PANEL/config/web-secrets.properties'
check "it does not read the panel's database nor the root part's secrets" '! asuser test -r $PANEL/database/daemoxcp-web.db && ! asuser test -r $PANEL/config/panel-secrets.properties'
check "it does not list database/" '! asuser ls $PANEL/database'
SITE=$(ls -d $PANEL/*/public_html 2>/dev/null | head -1)
if [ -n "$SITE" ]; then
    check "it does not read a site's files ($SITE)" '! asuser ls "$SITE"'
fi
check "it does not read the banned addresses' file, the sign-in log, MySQL's data files" '! asuser test -r /var/db/daemoxcp-web/banned-addresses && ! asuser test -r /var/log/daemoxcp-web-auth.log && ! asuser test -r /var/db/mysql/ibdata1 && ! asuser test -r /var/db/mysql/mysql.ibd'
check "it cannot write the panel's folder nor the jar" '! asuser touch $PANEL/x && ! asuser test -w $PANEL/daemoxcp-web.jar'

echo
echo "== 4. The socket refuses whoever is not $USER =="
# A complete request, from a folder both users read: the class and the jar.
PROBE=$(mktemp -d /var/tmp/sepprobe.XXXXXX)
mkdir -p "$PROBE/org/daemoxcp/web/webserver"
cp "$CLASSES/org/daemoxcp/web/webserver/SocketProbe.class" "$PROBE/org/daemoxcp/web/webserver/"
chmod -R a+rX "$PROBE"
PCP="$PROBE:$PANEL/daemoxcp-web.jar"
check "a complete request from $USER: answered (the check's other side)" '[ "$(chroot -u $USER -g $USER -G $USER / /usr/local/openjdk25/bin/java -XX:-UsePerfData -cp "$PCP" org.daemoxcp.web.webserver.SocketProbe /var/run/daemoxcp-web/root.sock 2>/dev/null)" = "answered" ]'
check "the same request as root: no answer" '[ "$(/usr/local/openjdk25/bin/java -XX:-UsePerfData -cp "$PCP" org.daemoxcp.web.webserver.SocketProbe /var/run/daemoxcp-web/root.sock 2>/dev/null)" = "no answer" ]'
check "  the log says it was refused" 'sleep 1; tail -5 "$LOG" | grep -q "connection from user root refused"'
rm -rf "$PROBE"

echo
echo "== 5. A second start changes nothing =="
restart
check "separated again" '[ "$(listener)" = "$USER" ]'
check "no file set again, nothing moved, no user created" '! echo "$NEW" | grep -qE "PanelSeparation\] DONE|AuthDatabase\] DONE|re-encrypted"'

echo
echo "== 6. The console's access code while separated =="
CODE_ROWS=$(sqlite3 -readonly $PANEL/database/auth/auth.db "select count(*) from login_code_console")
check "the code printed" '(cd $PANEL && /usr/local/openjdk25/bin/java -jar daemoxcp-web.jar --access-code 2>&1 | grep -q "One-time access code")'
check "  database/ and config/ still as the separation wants them: the running web part reads its secrets" \
    '[ "$(stat -f %Sp $PANEL/database)" = "drwx------" ] && [ "$(stat -f %Sp $PANEL/config)" = "drwxr-x---" ] && asuser test -r $PANEL/config/web-secrets.properties'
check "  written in auth.db, which stays root's" '[ "$(sqlite3 -readonly $PANEL/database/auth/auth.db "select count(*) from login_code_console")" -gt "$CODE_ROWS" ] && [ "$(stat -f %Su $PANEL/database/auth/auth.db)" = "root" ] && [ -z "$(find $PANEL/database/auth ! -user root)" ]'

echo
echo "== 6b. A secret written by another process of root's (the console's menu) =="
CP="$PANEL/daemoxcp-web.jar:$CLASSES"
(cd $PANEL && /usr/local/openjdk25/bin/java -cp "$CP" org.daemoxcp.web.security.ConsoleSecretsWrite "Smtp-Test-Value" > /dev/null 2>&1)
check "the root part's file has it; the web part's is rewritten without it (stage 6: the root part sends the codes), still 0640 root:$USER" \
    'grep -q "^smtp_password=Smtp-Test-Value" $PANEL/config/panel-secrets.properties && ! grep -q "^smtp_password=" $PANEL/config/web-secrets.properties && [ "$(stat -f "%Sp %Su:%Sg" $PANEL/config/web-secrets.properties)" = "-rw-r----- root:$USER" ] && [ "$(stat -f %Sp $PANEL/config)" = "drwxr-x---" ]'
(cd $PANEL && /usr/local/openjdk25/bin/java -cp "$CP" org.daemoxcp.web.security.ConsoleSecretsWrite "" > /dev/null 2>&1)
check "  removed again: gone from both files" '! grep -q "^smtp_password=" $PANEL/config/web-secrets.properties && ! grep -q "^smtp_password=" $PANEL/config/panel-secrets.properties'

echo
echo "== 7. The web part killed: it comes back by itself =="
W=$(webpid)
kill -9 "$W"
for i in $(seq 1 60); do sleep 1; N=$(webpid); [ -n "$N" ] && [ "$N" != "$W" ] && [ "$(listener)" = "$USER" ] && break; done
check "a new web part on the port (was $W, now $(webpid))" '[ -n "$(webpid)" ] && [ "$(webpid)" != "$W" ] && [ "$(listener)" = "$USER" ]'
check "  it answers (/health)" 'ready'

echo
echo "== 8. The root part gone =="
R=$(rootpid); OLDWEB=$(webpid)
check "one root part, killed (pid $R)" '[ "$(roots)" -eq 1 ] && kill -9 "$R"'
sleep 2
check "the web part still answers its own pages (/health)" 'answers /health && [ "$(listener)" = "$USER" ]'
restart
check "the next start stops the web part left over (was $OLDWEB, now $(webpid)), and separates again" '[ "$(listener)" = "$USER" ] && [ -n "$(webpid)" ] && [ "$(webpid)" != "$OLDWEB" ] && [ "$(ps -axo user,command | grep -c "^$USER  *daemon: daemoxcp-web-part\[")" -eq 1 ]'
check "  the log says so" 'echo "$NEW" | grep -q "a web part of a previous start was still running: stopped"'
check "  the new web part answers (/health)" 'ready'

echo
echo "== 8b. The root part stuck, not gone: the web part keeps answering =="
# Stopped with SIGSTOP its socket still accepts: before 27/11/2026 every request of the web part waited for it.
R=$(rootpid); WL=$(wc -l < "$WLOG" | tr -d ' ')
kill -STOP "$R"
sleep 3
check "one root part, stopped (pid $R, state $(ps -o state= -p "$R"))" '[ "$(roots)" -eq 1 ] && ps -o state= -p "$R" | grep -q T'
check "the root part stopped: /health answers at once, twice (the banned addresses as they were)" 'answers /health && sleep 3 && answers /health'
if [ -n "${HOST:-}" ]; then
    check "  the sign-in page too (the configuration as it was)" 'answers / && sleep 3 && answers /'
else
    echo "  SKIPPED the sign-in page: give HOST=<the panel's name>"
fi
sleep 12
check "  past an operation's deadline (10 s): still answering" 'answers /health'
kill -CONT "$R"
for i in 1 2 3 4; do sleep 3; answers /health; [ -n "${HOST:-}" ] && answers /; done
if [ -n "${HOST:-}" ]; then
    check "  the web part's log says once when the root part stopped answering, and when it answered again" '[ "$(tail -n +"$WL" "$WLOG" | grep -c "\[WebConfig\] the root part does not answer")" -eq 1 ] && tail -n +"$WL" "$WLOG" | grep -q "\[WebConfig\] the root part answers again"'
fi
check "  the root part continued: separated as before (on the port $(listener), root part $(rootpid), was $R)" '[ "$(listener)" = "$USER" ] && [ "$(rootpid)" = "$R" ]'

echo
echo "== 9. Planted faults: switched off by hand one process; otherwise nothing served as root (fail closed) =="
sysrc daemoxcp_web_opts="-Ddaemoxcp.web.separation=off" > /dev/null
restart
check "switched off by hand: root on the port, an INFO line" '[ "$(listener)" = "root" ] && echo "$NEW" | grep -q "INFO: \[runAsRootPart\] the panel runs as one process, as root: switched off"'
check "  no web part left" '[ -z "$(webpid)" ]'
if [ -n "$OPTS" ]; then sysrc daemoxcp_web_opts="$OPTS" > /dev/null; else sysrc -x daemoxcp_web_opts > /dev/null 2>&1; fi

pw usermod "$USER" -c "Someone else" > /dev/null
restart
check "the user belongs to someone else (another comment): nothing on the port, NOT STARTED with the reason" '[ -z "$(listener)" ] && echo "$NEW" | grep -q "SEVERE: \[startWebServer\] NOT STARTED: the panel does not serve port $PORT as root (fail closed): the user $USER exists and is not the panel"'
check "  six attempts, then the service stopped" '[ "$(echo "$NEW" | grep -c "the user $USER exists and is not the panel")" -ge 6 ] && stopped'
pw usermod "$USER" -c "DaemoxCP Web web part" > /dev/null

chmod 600 $PANEL/daemoxcp-web.jar
restart
check "the jar unreadable by $USER: nothing on the port, NOT STARTED, said why" '[ -z "$(listener)" ] && echo "$NEW" | grep -q "NOT STARTED.*cannot read $PANEL/daemoxcp-web.jar"'
chmod 644 $PANEL/daemoxcp-web.jar

restart
check "everything put back: separated again" '[ "$(listener)" = "$USER" ] && [ "$(pw usershow $USER | cut -d: -f8)" = "DaemoxCP Web web part" ] && [ "$(stat -f %Sp $PANEL/daemoxcp-web.jar)" = "-rw-r--r--" ]'

echo
[ "$failed" -eq 0 ] && echo "ALL OK" || echo "$failed CHECKS FAILED"
exit "$failed"
