#!/bin/sh
# DaemoxCP Web: the update of the Java the panel runs on.
# Created by Pietro Giuseppe D'Amico.
#
# Java cannot be replaced under the programs that run on it: a panel whose Java was replaced can no longer start any
# command, not even the one that protects the packages again. So this program does it, outside the panel, as the last
# step of "Update everything": it stops the panel (and Kafka, Kafka Connect and the sites' FTP, when they run on the
# same Java), changes the package, and starts them again. The sites, their PHP and MySQL are not touched.
#
# It is carried in the panel's jar (upgrade/daemoxcp-web-java.sh) and installed at every start of the panel as
# /usr/local/sbin/daemoxcp-web-java. The panel starts it detached with daemon(8), once it has written what the
# administrator approved (DIR/plan) and downloaded the packages.
#
# Usage, as root:
#   daemoxcp-web-java update          what DIR/plan says (the panel writes it)
#   daemoxcp-web-java finish          an update that was cut in the middle put in order: whole again, and started again
#   daemoxcp-web-java finish --boot   the same while the server starts, before Kafka and the panel: it starts nothing
#   daemoxcp-web-java status          the last update: where it is, or how it ended
#   daemoxcp-web-java others JAVA JAR the users of the programs on the Java in the folder JAVA that are not the panel's
#
# The round:
#   1. the turn of the package jobs, the same one the panel's jobs take (it waits for the job that asked for this);
#   2. checks: pkg would do exactly what was approved, the space, who else runs on this Java;
#   3. the package of now kept as a file, and a step for the server's next start (FINISHER) that puts everything in
#      order if the power goes away from here on;
#   4. the panel, the FTP, Kafka Connect and Kafka stopped, until no program runs on this Java;
#   5. the package changed, the new Java tried, the package protected again;
#   6. Kafka, Kafka Connect, the FTP and the panel started, each waited for until it answers as it did before.
# If the new Java does not work, or one of them does not answer on it, the Java from before is put back by itself and
# they are started again on that one. Nothing here goes to the network.
#
# How it ends (state in DIR/status): done; unchanged (stopped before touching Java); back (the Java from before is in
# its place again); failed (a person must look: the log says at what).

set -u
# For the tests only: everything under their folder, their programs before the system's.
T=${DAEMOXCP_WEB_JAVA_TEST:-}
PATH=${T:+$T/bin:}/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin
LC_ALL=C
export PATH LC_ALL
# What is started and installed here needs the usual one; this program's own files are in a folder of root's alone.
umask 022

DIR=$T/var/db/daemoxcp-web/java-update
STATUS=$DIR/status
TURN=$T/var/db/daemoxcp-web/package-turn.lock
UPDATE_LOCK=$T/var/run/daemoxcp-web-update.lock
# Held while a service is being stopped, by the stop itself: it goes on even when the program that asked for it is killed.
STOPPING=$DIR/stopping.lock
FINISHER=$T/usr/local/etc/rc.d/daemoxcp_web_java
JAVAVMS=$T/usr/local/etc/javavms
INSTALLED=/usr/local/sbin/daemoxcp-web-java

# The services that can run on the panel's Java, in the order they start (they stop in the contrary one), and their
# users. The panel is the last to start: what it reads of Kafka is there by then.
SERVICES="kafka kafka_connect daemoxcp_ftp daemoxcp_web"
WEB_USER=daemoxcp_web
WORK_USER=daemoxcp_work
FTP_USER=daemoxcp_ftp
KAFKA_USER=kafka
KAFKA_PORT=9092
CONNECT_PORT=8083
# The supervisors of the panel's two parts and the parts themselves (PanelSeparation, WorkPart).
WEB_SUPERVISOR=$T/var/run/daemoxcp-web/web/web-supervisor.pid
WEB_CHILD=$T/var/run/daemoxcp-web/web/web.pid
WORK_SUPERVISOR=$T/var/run/daemoxcp-web-work/work-supervisor.pid
WORK_CHILD=$T/var/run/daemoxcp-web-work/work.pid
# The root part's pid, written once the whole panel has started (StartedMark).
STARTED=$T/var/run/daemoxcp-web/started

TURN_WAIT=${DAEMOXCP_WEB_JAVA_WAIT:-900}     # seconds: the job that asked ends, and may take a boot environment away
STOP_WAIT=${DAEMOXCP_WEB_JAVA_STOP:-60}
START_WAIT=${DAEMOXCP_WEB_JAVA_START:-240}

BEGUN=$(date +%s)
BOOT=no
RAN=
PANEL_PORT=
HEALTH=
MARKED=
BAD=
PACKAGE=; HOME_DIR=; FROM=; TO=; JAR=; LOG=

say() { echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) $*"; }

usage() { sed -n '14,19s/^# \{0,3\}//p' "$0" >&2; exit 2; }

# ------------------------------------------------------------------------------------------------------------------
# What was approved, and where this is
# ------------------------------------------------------------------------------------------------------------------

plan_value() { sed -n "s/^$1=//p" "$DIR/plan" 2>/dev/null | head -1; }

# A package's name or version, nothing else: they become words of commands.
word() { case $1 in ''|-*|*[!A-Za-z0-9._,+~-]*) return 1 ;; esac; }

# A path of the plan: from the root, plain characters, never upwards.
path() { case $1 in *[!A-Za-z0-9._/+-]*|*..*) return 1 ;; /?*) return 0 ;; esac; return 1; }

# The plan the panel wrote: root's file. 1 if it is not there or something in it is not what it should be.
read_plan() {
    [ -f "$DIR/plan" ] && [ ! -L "$DIR/plan" ] || return 1
    PACKAGE=$(plan_value package); HOME_DIR=$(plan_value home); FROM=$(plan_value from); TO=$(plan_value to)
    JAR=$(plan_value jar); LOG=$(plan_value log)
    word "$PACKAGE" && word "$FROM" && word "$TO" && path "$HOME_DIR" && path "$JAR" && [ "$FROM" != "$TO" ] || return 1
    [ -z "$LOG" ] || path "$LOG" || return 1
    UNLOCK=$(sed -n 's/^unlock=//p' "$DIR/plan")
    for n in $UNLOCK; do word "$n" || return 1; done
    sed -n 's/^change=//p' "$DIR/plan" | sort > "$DIR/approved"
    [ -s "$DIR/approved" ]
}

# The last state, written whole and renamed into place: the panel never reads half of it.
#   $1 state, $2 step, $3 reason (one of a closed list, the page has the words), $4 detail (names only)
status() {
    f=$(mktemp "$DIR/.status.XXXXXX") || return 0
    (
        printf 'state=%s\nstep=%s\nreason=%s\ndetail=%s\n' "$1" "$2" "${3:-}" \
            "$(printf '%s' "${4:-}" | tr -cd '[:print:]' | cut -c1-200)"
        printf 'package=%s\nfrom=%s\nto=%s\n' "$PACKAGE" "$FROM" "$TO"
        printf 'pid=%s\nstarted=%s\nupdated=%s\nlog=%s\n' "${JAVA_UPDATE_PID:-$$}" \
            "$(date -u -r "${JAVA_UPDATE_BEGUN:-$BEGUN}" +%Y-%m-%dT%H:%M:%SZ)" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$LOG"
    ) > "$f" && chmod 600 "$f" && mv -f "$f" "$STATUS" || rm -f "$f"
}
state_value() { sed -n "s/^$1=//p" "$STATUS" 2>/dev/null | head -1; }

# The end: the state, the step of the server's next start taken away, the line the panel's list of jobs reads.
finished() {
    trap : INT TERM HUP
    status "$1" end "${2:-}" "${3:-}"
    rm -f "$FINISHER" "$DIR/dry.txt" "$STOPPING" "$DIR/.finisher."*
    # Nothing to go back from: no copy of the package needed. Otherwise the last one stays, until the next update.
    [ "$1" != unchanged ] || rm -rf "${DIR:?}/old"
    seconds=$(($(date +%s) - ${JAVA_UPDATE_BEGUN:-$BEGUN}))
    case $1 in
        done) say "=== end: completed after $seconds s; outcome: $4 ===" ;;
        *) say "=== end: error after $seconds s; error: $4 ===" ;;
    esac
    case $1 in done) exit 0 ;; unchanged|back) exit 3 ;; *) exit 1 ;; esac
}

# Stopped before Java was touched: what had been stopped starts again.
#   $1 the reason, $2 its detail, $3 the words for the log
nothing_done() {
    say "$3"
    if [ -n "$RAN" ] && ! start_all; then
        finished failed not_started "$BAD" "Java was not touched, but these do not answer: $BAD"
    fi
    finished unchanged "$1" "$2" "Java was not touched: $3"
}

# ------------------------------------------------------------------------------------------------------------------
# The locks
# ------------------------------------------------------------------------------------------------------------------

# The turn of the package jobs (PackageQueue), on descriptor 9, and the panel's own update, on 8. The services started
# here never inherit them.
take_turn() {
    # An exec that cannot open its file ends the whole program: tried apart first.
    ( : >> "$TURN" ) 2>/dev/null || return 1
    exec 9>> "$TURN"
    lockf -s -t "$1" 9 || { exec 9>&-; return 1; }
    chmod 600 "$TURN"
    echo "pid $$, the update of the panel's Java ($(date -u +%Y-%m-%dT%H:%M:%SZ))" > "$TURN"
}
leave_turn() { exec 9>&-; }
take_update_lock() {
    ( : >> "$UPDATE_LOCK" ) 2>/dev/null || return 1
    exec 8>> "$UPDATE_LOCK"
    lockf -s -t "$1" 8
}

# ------------------------------------------------------------------------------------------------------------------
# pkg
# ------------------------------------------------------------------------------------------------------------------

# What pkg would do now, one change a line, on a copy of its database: nothing is unlocked for it.
planned() {
    t=$(mktemp -d "$T/var/tmp/daemoxcp-web-java.XXXXXX") || return 1
    db=$(pkg config PKG_DBDIR 2>/dev/null)
    if [ -n "$db" ] && cp -Rp "$db"/. "$t"/; then
        for n in $UNLOCK; do pkg -o PKG_DBDIR="$t" unlock -qy "$n" > /dev/null 2>&1; done
        timeout -f 600 pkg -o PKG_DBDIR="$t" upgrade -n -U "$PACKAGE" > "$DIR/dry.txt" 2>&1
        awk '/^New packages to be INSTALLED:/ {k = "install"; next}
            /^Installed packages to be UPGRADED:/ {k = "upgrade"; next}
            /^Installed packages to be REINSTALLED:/ {k = "reinstall"; next}
            /^Installed packages to be REMOVED:/ {k = "remove"; next}
            /^Installed packages to be DOWNGRADED:/ {k = "downgrade"; next}
            /^[^\t]/ || /^$/ {k = ""}
            k != "" && /^\t/ {
                n = $1
                if (k == "reinstall") { i = match(n, /-[^-]*$/); print k, substr(n, 1, i - 1), substr(n, i + 1); next }
                sub(/:$/, "", n)
                if ($3 == "->") print k, n, $2, $4; else print k, n, $2
            }' "$DIR/dry.txt" | sort
    fi
    rm -rf "${t:?}"
}

version_now() { pkg query %v "$PACKAGE" 2>/dev/null; }

unprotect() { for n in $UNLOCK; do pkg unlock -qy "$n" > /dev/null 2>&1; done; }

# The packages protected again; those that could not be stay in UNPROTECTED.
protect() {
    UNPROTECTED=
    for n in $UNLOCK; do
        pkg lock -qy "$n" > /dev/null 2>&1
        [ "$(pkg query %k "$n" 2>/dev/null)" = 1 ] || UNPROTECTED="${UNPROTECTED:+$UNPROTECTED }$n"
    done
    if [ -z "$UNPROTECTED" ]; then say "    protected again: $(echo $UNLOCK)"
    else say "    NOT protected again: $UNPROTECTED (the panel does it at its next start)"; fi
}

# The Java in its place runs.
works() { timeout -f 60 "$HOME_DIR/bin/java" -version > "$DIR/version.txt" 2>&1; }
# It runs, and each of its files is the one its package installed.
sound() { works && timeout -f 600 pkg check -sq "$PACKAGE" > "$DIR/check.txt" 2>&1; }

# The list Kafka's java comes from (/usr/local/bin/java takes its first line): a package installed again puts itself at
# its end, and Kafka would then run on another Java. As it was before, if it was kept.
javavms_back() {
    [ -f "$DIR/javavms" ] && ! cmp -s "$DIR/javavms" "$JAVAVMS" || return 0
    cat "$DIR/javavms" > "$JAVAVMS" && say "    the server's list of Javas as before"
}

# What a pkg that was killed had unpacked beside the real files, and not yet put in their place: files and links.
unpacked_away() { find "$HOME_DIR" ! -type d -name '.pkgtemp.*' -delete 2>/dev/null; }

# The Java from before in its place again, from the file kept at the start.
put_back() {
    f=$DIR/old/$PACKAGE-$FROM.pkg
    if [ ! -f "$f" ]; then say "    the package from before is not there ($f)"; return 1; fi
    unpacked_away
    timeout -f -k 60 1800 pkg add -f "$f" > "$DIR/pkg.txt" 2>&1 || tail -5 "$DIR/pkg.txt"
    javavms_back
    [ "$(version_now)" = "$FROM" ] && works
}

# ------------------------------------------------------------------------------------------------------------------
# The programs that run on this Java
# ------------------------------------------------------------------------------------------------------------------

# "pid user" of every program that runs from this Java's folder; one whose file cannot be told counts too.
java_here() {
    for p in $(pgrep -x java); do
        u=$(ps -o user= -p "$p" 2>/dev/null | tr -d ' ')
        [ -n "$u" ] || continue
        case $(procstat -h binary "$p" 2>/dev/null | awk '{print $NF}') in
            "$HOME_DIR"/*|''|-) echo "$p $u" ;;
        esac
    done
}

# Who runs on this Java and is not of the services this program stops: they would lose it. The panel's helpers on a
# site's files run as the site's user, for a moment, from the panel's jar: they are the panel's.
strangers() {
    java_here | while read -r p u; do
        case $u in "$WEB_USER"|"$WORK_USER"|"$FTP_USER"|"$KAFKA_USER") continue ;; esac
        case " $(ps -ww -o command= -p "$p" 2>/dev/null) " in *" $JAR "*) ;; *) echo "$u" ;; esac
    done | sort -u
}

running() { timeout -f 60 service "$1" onestatus > /dev/null 2>&1; }
listens() { sockstat -46lq -P tcp -p "$1" 2>/dev/null | grep -q .; }
# The HTTP code a page of this server answers with, 000 if it does not: $1 scheme, $2 name, $3 port, $4 path. With
# FreeBSD's own programs only: until 28/12/2026 it was curl's work, and on a server without curl every answer was
# empty, before and after alike, so nothing had changed.
http_code() {
    host=$2
    case $1:$3 in https:443|http:80) ;; *) host=$2:$3 ;; esac
    sni="-servername $2"
    [ "$2" != 127.0.0.1 ] || sni=-noservername
    answer=$(printf 'GET %s HTTP/1.1\r\nHost: %s\r\nUser-Agent: daemoxcp\r\nAccept: */*\r\nConnection: close\r\n\r\n' "$4" "$host" | {
        if [ "$1" = https ]; then
            # shellcheck disable=SC2086  # two words, and the name is a plain host name
            timeout -f 15 openssl s_client -quiet $sni -connect "127.0.0.1:$3" 2>/dev/null
        else
            timeout -f 15 nc -w 15 127.0.0.1 "$3" 2>/dev/null
        fi
    } | head -1)
    case $answer in
        HTTP/[0-9]*' '[1-5][0-9][0-9]*) answer=${answer#* }; printf '%.3s' "$answer" ;;
        *) printf 000 ;;
    esac
}

health() { http_code https 127.0.0.1 "$PANEL_PORT" /health; }

# Its start is complete: the web part answers /health seconds before the parts that do the work are there.
started() {
    p=$(timeout -f 5 head -c 12 "$STARTED" 2>/dev/null | tr -d '\n ')
    case $p in ''|*[!0-9]*) return 1 ;; esac
    java_here | awk -v p="$p" '$1 == p {found = 1} END {exit !found}'
}

# What runs now on this Java, and where it answers, into DIR/services: it is what will be started again.
write_services() {
    PANEL_PORT=$(sockstat -46lq -P tcp 2>/dev/null \
        | awk -v u="$WEB_USER" '$1 == u && $2 == "java" {n = split($6, a, ":"); print a[n]; exit}')
    [ -n "$PANEL_PORT" ] || return 1
    HEALTH=$(health)
    MARKED=; if started; then MARKED=started; fi
    users=" $(java_here | awk '{print $2}' | sort -u | tr '\n' ' ') "
    : > "$DIR/services"
    for s in $SERVICES; do
        case $s in
            kafka) u=$KAFKA_USER; q=$KAFKA_PORT ;;
            kafka_connect) u=$KAFKA_USER; q=$CONNECT_PORT ;;
            daemoxcp_ftp) u=$FTP_USER; q= ;;
            *) u=$WEB_USER; q=$PANEL_PORT ;;
        esac
        case $users in *" $u "*) ;; *) continue ;; esac
        [ "$s" = daemoxcp_web ] || running "$s" || continue
        # A port that did not answer before is not waited for afterwards.
        if [ -n "$q" ] && ! listens "$q"; then q=; fi
        echo "$s $q" >> "$DIR/services"
    done
    echo "health $HEALTH $MARKED" >> "$DIR/services"
}
read_services() {
    [ -f "$DIR/services" ] || return 1
    RAN=$(awk '$1 != "health" {print $1}' "$DIR/services" | tr '\n' ' ')
    PANEL_PORT=$(awk '$1 == "daemoxcp_web" {print $2}' "$DIR/services")
    HEALTH=$(awk '$1 == "health" {print $2}' "$DIR/services")
    MARKED=$(awk '$1 == "health" {print $3}' "$DIR/services")
}

# A process of a part left running, recognised as the panel recognises it (daemoxcp-web-update's stop_part): the pid
# in its pidfile, its owner, and its title or the end of its command line. Never a pattern.
#   $1 the pidfile, $2 its owner, $3 the start of its title, or the part's last word
stop_part() {
    [ -f "$1" ] && [ ! -L "$1" ] || return 0
    p=$(timeout -f 5 head -c 12 "$1" 2>/dev/null | tr -d '\n ')
    case $p in ''|*[!0-9]*) return 0 ;; esac
    [ "$p" -gt 1 ] || return 0
    line=$(ps -ww -o user= -o command= -p "$p" 2>/dev/null) || return 0
    u=${line%%[[:space:]]*}
    c=${line#"$u"}
    c=${c#"${c%%[![:space:]]*}"}
    [ "$u" = "$2" ] || return 0
    case $3 in
        --*) case $c in *" -jar $JAR $3") ;; *) return 0 ;; esac ;;
        *) case $c in "$3"*) ;; *) return 0 ;; esac ;;
    esac
    kill -TERM "$p" 2>/dev/null && say "    a part of the stopped panel was still running (pid $p): stopped"
}

panel_there() { java_here | awk '{print $2}' | grep -qxE "root|$WEB_USER|$WORK_USER"; }

# After its stop, the panel's parts: each has a supervisor that would start it again.
panel_gone() {
    i=0
    while [ $i -lt "$STOP_WAIT" ] && panel_there; do
        if [ $i -eq 10 ]; then
            stop_part "$WEB_SUPERVISOR" "$WEB_USER" "daemon: daemoxcp-web-part["
            stop_part "$WORK_SUPERVISOR" "$WORK_USER" "daemon: daemoxcp-web-work["
        elif [ $i -eq 25 ]; then
            stop_part "$WEB_CHILD" "$WEB_USER" --web-part
            stop_part "$WORK_CHILD" "$WORK_USER" --work-part
        fi
        sleep 1; i=$((i + 1))
    done
    ! panel_there
}

# Kafka Connect can hang in its own stop (KafkaConnectStop, measured on 19/12/2026): what is left of it ended by force,
# by exact pid, first its Java, then the daemon(8) that watches it. It keeps where it is in Kafka.
connect_left() {
    ps -ww -x -U "$KAFKA_USER" -o pid= -o command= 2>/dev/null | awk -v what="$1" '
        what == "java" && $2 ~ /(^|\/)java$/ {
            for (i = 3; i <= NF; i++) if ($i == "org.apache.kafka.connect.cli.ConnectDistributed") { print $1; next } }
        what == "daemon" && $2 == "daemon:" && index($3, "kafka_connect[") == 1 { print $1 }'
}
connect_gone() {
    for what in java daemon; do
        left=$(connect_left "$what")
        [ -n "$left" ] || continue
        say "    Kafka Connect did not end by itself: ended by force ($what, pid $(echo $left))"
        kill -KILL $left 2>/dev/null
        i=0
        while [ $i -lt 10 ] && [ -n "$(connect_left "$what")" ]; do sleep 1; i=$((i + 1)); done
    done
}

stop_one() {
    lockf -k -s "$STOPPING" timeout -f -k 10 130 service "$1" onestop < /dev/null >> "$DIR/service.txt" 2>&1 8>&- 9>&-
    case $1 in
        kafka_connect) connect_gone ;;
        daemoxcp_web) panel_gone || return 1 ;;
    esac
    i=0
    while running "$1"; do
        [ $i -lt "$STOP_WAIT" ] || return 1
        sleep 1; i=$((i + 1))
    done
}

# Everything that ran, stopped, until no program is left on this Java. 1, with BAD, if something stays.
stop_all() {
    BAD=
    for s in daemoxcp_web daemoxcp_ftp kafka_connect kafka; do
        case " $RAN " in *" $s "*) ;; *) continue ;; esac
        if ! stop_one "$s"; then BAD=$s; return 1; fi
        say "    $s stopped"
    done
    i=0
    while [ -n "$(java_here)" ]; do
        [ $i -lt "$STOP_WAIT" ] || { BAD=$(java_here | awk '{print $2}' | sort -u | tr '\n' ' '); return 1; }
        sleep 1; i=$((i + 1))
    done
}

# One service started and waited for until it answers as before; 1 if it does not.
start_one() {
    q=$(awk -v s="$1" '$1 == s {print $2}' "$DIR/services")
    running "$1" || timeout -f 120 service "$1" onestart < /dev/null >> "$DIR/service.txt" 2>&1 8>&- 9>&-
    i=0
    while :; do
        if running "$1" && { [ -z "$q" ] || listens "$q"; }; then
            [ "$1" = daemoxcp_web ] || break
            [ "$(health)" = "$HEALTH" ] && { [ -z "$MARKED" ] || started; } && break
        fi
        [ $i -lt "$START_WAIT" ] || return 1
        sleep 1; i=$((i + 1))
    done
    say "    $1 answers (after $i s)"
}

# All that ran, started again, the panel last: before it the turn is left, the panel takes it at its start to look at
# the protected packages. 1, with BAD, if some do not answer: the others are started all the same.
start_all() {
    BAD=
    for s in $SERVICES; do
        case " $RAN " in *" $s "*) ;; *) continue ;; esac
        [ "$s" = daemoxcp_web ] && leave_turn
        if ! start_one "$s"; then
            say "    $s does NOT answer; its last lines:"
            tail -3 "$DIR/service.txt"
            BAD="${BAD:+$BAD }$s"
        fi
    done
    [ -z "$BAD" ]
}

# ------------------------------------------------------------------------------------------------------------------
# If the power goes away
# ------------------------------------------------------------------------------------------------------------------

# A step of the server's start, there only while an update is under way: it runs before Kafka and the panel, which need
# a Java that starts, and after sshd, which never waits for it. It takes itself away.
write_finisher() {
    f=$(mktemp "$DIR/.finisher.XXXXXX") || return 1
    cat > "$f" << END
#!/bin/sh
#
# PROVIDE: daemoxcp_web_java
# REQUIRE: LOGIN sshd
# BEFORE: kafka kafka_connect daemoxcp_ftp daemoxcp_web
#
# Written by DaemoxCP Web while it updates the Java it runs on, for a server that stops in the middle: at its next
# start the update is put in order before Kafka and the panel start. It is taken away when the update ends.

. /etc/rc.subr

name=daemoxcp_web_java
start_cmd="/usr/bin/timeout -f -k 30 900 /bin/sh $INSTALLED finish --boot"
stop_cmd=:

run_rc_command "\$1"
END
    # Written beside and then moved: the server's start never finds half of it.
    chmod 755 "$f" && mv -f "$f" "$FINISHER"
}

# ------------------------------------------------------------------------------------------------------------------
# The update
# ------------------------------------------------------------------------------------------------------------------

steps() {
    say "=== The Java of the panel: $PACKAGE $FROM -> $TO ==="
    # Of an older update: read after a cut, they would say what ran then.
    rm -f "$DIR/services" "$DIR/javavms"
    status running turn
    say "[1/6] The turn: this starts when the job that asked for it has ended"
    take_turn "$TURN_WAIT" || nothing_done busy "" "another job on the packages did not end"
    take_update_lock 0 || nothing_done busy "" "an update of the panel is running"
    trap signalled INT TERM HUP

    status running checks
    say "[2/6] Checks"
    [ "$(version_now)" = "$FROM" ] || nothing_done plan "" "the installed $PACKAGE is not $FROM any more"
    planned > "$DIR/now"
    if ! cmp -s "$DIR/approved" "$DIR/now"; then
        say "    approved:"; sed 's/^/      /' "$DIR/approved"
        say "    now:"; sed 's/^/      /' "$DIR/now"
        nothing_done plan "" "pkg would not do what was approved"
    fi
    say "    pkg will do what was approved"
    size=$(du -sk "$HOME_DIR" 2>/dev/null | awk '{print $1}')
    need=$((${size:-400000} * 2 + 524288))
    for d in "$DIR" "$HOME_DIR"; do
        free=$(df -k "$d" 2>/dev/null | awk 'NR == 2 {print $4}')
        [ "${free:-0}" -ge "$need" ] || nothing_done space "$((need / 1024)) MB" "less than $((need / 1024)) MB free for $d"
    done
    who=$(strangers | tr '\n' ' ')
    [ -z "$who" ] || nothing_done other_java "$who" "another program runs on this Java, of the user $who"
    write_services || nothing_done port "" "the panel does not answer on any port"
    say "    on this Java: $(awk '$1 != "health" {print $1}' "$DIR/services" | tr '\n' ' ')"

    status running keep
    say "[3/6] The package of now kept, for the way back"
    rm -rf "${DIR:?}/old"
    mkdir -m 700 "$DIR/old" && timeout -f 900 pkg create -l fast -o "$DIR/old" "$PACKAGE" > "$DIR/pkg.txt" 2>&1
    [ -s "$DIR/old/$PACKAGE-$FROM.pkg" ] || { tail -5 "$DIR/pkg.txt"; nothing_done copy "" "the package could not be kept"; }
    rm -f "$DIR/javavms"
    if [ -f "$JAVAVMS" ]; then cp -p "$JAVAVMS" "$DIR/javavms" || nothing_done copy "" "the list of Javas could not be kept"; fi
    write_finisher || nothing_done copy "" "the step for the server's next start could not be written"
    status running stop
    # On the disk before anything stops: what comes after a power cut reads all this.
    sync
    say "    $DIR/old/$PACKAGE-$FROM.pkg"

    say "[4/6] What runs on this Java stopped"
    : > "$DIR/service.txt"
    read_services
    stop_all || { tail -3 "$DIR/service.txt"; nothing_done not_stopped "$BAD" "still running on this Java: $BAD"; }

    status running install
    say "[5/6] Java"
    unprotect
    timeout -f -k 60 1800 pkg upgrade -y -U "$PACKAGE" > "$DIR/pkg.txt" 2>&1
    code=$?
    grep -vE '^\[|^Updating|^Checking|repository is up to date' "$DIR/pkg.txt" | sed 's/^/      /' | tail -40
    if [ $code -ne 0 ] || [ "$(version_now)" != "$TO" ]; then
        say "    pkg did not install it (exit $code): the Java from before again"
        go_back install ""
    fi
    status running test
    if ! works; then
        head -5 "$DIR/version.txt"
        say "    the new Java does not run: the Java from before again"
        go_back broken ""
    fi
    say "    $(head -1 "$DIR/version.txt")"
    javavms_back
    protect

    status running start
    say "[6/6] Started again"
    start_all || not_on_the_new
    if [ -n "$UNPROTECTED" ]; then finished done unprotected "$UNPROTECTED" "$PACKAGE $TO in its place; not protected again: $UNPROTECTED"; fi
    finished done "" "" "$PACKAGE $TO in its place, everything answers as before"
}

# Started on the new Java, some do not answer (BAD): the one from before again.
not_on_the_new() {
    why=$BAD
    say "    on the new Java these do not answer: $why. The Java from before again"
    take_turn 120 || say "    (the turn of the package jobs is not free: going on)"
    stop_all || finished failed not_stopped "$BAD" "the new Java is in its place, and these can be neither stopped nor started: $BAD"
    unprotect
    go_back services "$why"
}

# The Java from before in its place, with everything stopped, then started again.
#   $1 why (install, broken, services), $2 its detail
go_back() {
    status running back "$1" "$2"
    if put_back; then
        say "    $(head -1 "$DIR/version.txt")"
        protect
        start_all && finished back "$1" "$2" "the Java from before is in its place again ($FROM): $1${2:+, $2}"
        finished failed not_started "$BAD" "the Java from before is in its place ($FROM), but these do not answer: $BAD"
    fi
    protect
    # What starts all the same is better than nothing: Kafka, or the panel, on what is there.
    start_all
    finished failed no_java "$1" "the Java from before could not be put back: the package kept is in $DIR/old"
}

# ------------------------------------------------------------------------------------------------------------------
# An update cut in the middle
# ------------------------------------------------------------------------------------------------------------------

# Never "trap ''": what is started after it (Kafka, the panel) would ignore the signals that stop it, for good.
signalled() {
    trap : INT TERM HUP
    say "    a signal: put in order"
    repair signal
}

# From wherever it was cut: a whole Java, the package protected, and what ran started again. The new Java stays only if
# pkg had already registered it and everything answers on it. While the server starts nothing can be tried, and an update
# that was already on its way back has tried it: there the one from before comes back, which is known to work.
#   $1 the reason for the state: interrupted, or signal
repair() {
    back=no
    if [ "$(state_value step)" = back ]; then back=yes; status running back "$1"; else status running finish "$1"; fi
    [ "$BOOT" = no ] || back=yes
    # A pkg that lost whoever started it still works: it ends by itself.
    i=0
    while pgrep -U 0 -x 'pkg|pkg-static' > /dev/null && [ $i -lt 900 ]; do sleep 1; i=$((i + 1)); done
    # So does the stop of a service: started again meanwhile, that service would then be stopped by it.
    lockf -k -s -t 150 "$STOPPING" true
    read_services || RAN=
    now=$(version_now)
    UNPROTECTED=
    unpacked_away
    whole=no
    sound && whole=yes
    if [ $whole = no ] || { [ $back = yes ] && [ "$now" != "$FROM" ]; }; then
        if [ $whole = no ]; then say "    the Java in its place is not whole (registered: ${now:-none})"
        else say "    the new Java is in its place, and nothing has answered on it: the one from before again"; fi
        if [ "$BOOT" = no ]; then
            stop_all || finished failed not_stopped "$BAD" "Java has to be put in order, and these can be neither stopped nor started: $BAD"
        fi
        unprotect
        # Whole again from the package already downloaded, if it is the new one and it can be tried.
        again=no
        f=$(pkg config PKG_CACHEDIR 2>/dev/null)/$PACKAGE-$TO.pkg
        if [ $back = no ] && [ "$now" = "$TO" ] && [ -f "$f" ]; then
            timeout -f -k 60 1800 pkg add -f "$f" > "$DIR/pkg.txt" 2>&1
            sound && again=yes
        fi
        # Without the one from before, a new one that is whole is better than none.
        if [ $again = no ] && ! put_back && ! sound; then
            protect
            [ "$BOOT" = yes ] || start_all
            finished failed no_java "$1" "Java could not be put in order: the package kept is in $DIR/old"
        fi
    fi
    say "    $(head -1 "$DIR/version.txt")"
    javavms_back
    protect
    now=$(version_now)
    if [ "$BOOT" = no ] && ! start_all; then
        [ "$now" != "$TO" ] || [ ! -f "$DIR/old/$PACKAGE-$FROM.pkg" ] || not_on_the_new
        finished failed not_started "$BAD" "Java is whole ($now), but these do not answer: $BAD"
    fi
    if [ "$now" = "$TO" ]; then finished done "$1" "" "cut in the middle and completed: $PACKAGE $TO in its place"; fi
    finished back "$1" "" "cut in the middle: the Java from before is in its place ($now), nothing was updated"
}

# ------------------------------------------------------------------------------------------------------------------

COMMAND=${1:-}
[ $# -gt 0 ] && shift
case $COMMAND in
    update|steps|status) [ $# -eq 0 ] || usage ;;
    finish) case $# in 0) ;; 1) [ "$1" = --boot ] || usage; BOOT=yes ;; *) usage ;; esac ;;
    others) [ $# -eq 2 ] && path "$1" && path "$2" || usage; HOME_DIR=$1; JAR=$2 ;;
    *) usage ;;
esac
[ "$(id -u)" = 0 ] || { echo "As root." >&2; exit 1; }
if [ "$COMMAND" = status ]; then
    [ -f "$STATUS" ] || { echo "No update of the panel's Java yet."; exit 0; }
    exec cat "$STATUS"
fi
if [ "$COMMAND" = others ]; then strangers; exit 0; fi
[ -d "$DIR" ] && [ ! -L "$DIR" ] && [ "$(stat -f '%Su %Lp' "$DIR")" = "$(id -un) 700" ] \
    || { echo "$DIR is not a folder of root's alone" >&2; exit 1; }
if ! read_plan; then
    echo "$DIR/plan is not there, or it is not a plan of the panel's" >&2
    rm -f "$FINISHER"
    exit 1
fi

case $COMMAND in
    update)
        # The work in a process of its own: if it is killed, this one puts everything in order. The state names this one.
        # Not in the background: sh makes what it starts there, and so Kafka and the panel, ignore two signals.
        trap : INT TERM HUP
        JAVA_UPDATE_PID=$$ JAVA_UPDATE_BEGUN=$BEGUN
        export JAVA_UPDATE_PID JAVA_UPDATE_BEGUN
        /bin/sh "$0" steps
        code=$?
        if [ "$(state_value state)" = running ]; then
            say "The update was cut in the middle: put in order now"
            exec /bin/sh "$0" finish
        fi
        exit $code ;;
    steps)
        steps ;;
    finish)
        if [ "$(state_value state)" != running ]; then
            rm -f "$FINISHER"
            echo "No update of Java to finish."
            exit 0
        fi
        # While the server starts nobody reads what this says: it goes at the end of the update's own log.
        if [ $BOOT = yes ] && [ -n "$LOG" ] && [ -f "$LOG" ] && [ ! -L "$LOG" ]; then exec >> "$LOG" 2>&1; fi
        # Another one at work on it (its process is there): left to it.
        pid=$(state_value pid)
        if [ "$BOOT" = no ] && [ -n "$pid" ] && [ "$pid" != "$$" ] \
            && ps -ww -o command= -p "$pid" 2>/dev/null | grep -q 'daemoxcp-web-java'; then
            echo "The update is still at work (pid $pid)." >&2
            exit 1
        fi
        say "=== The update of $PACKAGE $FROM -> $TO was cut in the middle (at: $(state_value step)): put in order ==="
        trap : INT TERM HUP
        # What is left of the update that was cut (its own steps, a pkg) holds these while it works. While the server
        # starts there is nobody.
        if [ $BOOT = yes ]; then take_update_lock 5; take_turn 5
        elif ! take_update_lock 600 || ! take_turn 600; then
            say "Another job on the packages, or an update of the panel, is at work: not now"
            exit 1
        elif [ "$(state_value state)" != running ]; then
            # Its steps were still alive, and wrote how it ended meanwhile.
            say "It has ended by itself: nothing to put in order"
            exit 0
        fi
        repair interrupted ;;
esac
