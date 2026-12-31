#!/bin/sh
# DaemoxCP Web: the panel's own update, its first installation and its two ways back.
# Created by Pietro Giuseppe D'Amico.
#
# One program, carried in the panel's jar (upgrade/daemoxcp-web-update.sh) and shipped with every release beside the
# jar, for a new server and for a panel that does not carry it yet; installed as /usr/local/sbin/daemoxcp-web-update.
# The Updates page starts it detached from the panel, which it stops and starts again (ONE-CLICK-UPDATE.md, stage 2);
# from the server's terminal it does the same. tools/upgrade/upgrade-panel.sh and rollback-panel.sh call it.
#
# Usage, as root:
#   daemoxcp-web-update check --source DIR [--version V] [--own-cert-after NAME]... [--account-after USER]...
#       the running panel, and the release in DIR: its signature, its jar, whether it is newer
#   daemoxcp-web-update upgrade --source DIR [--version V] [--own-cert-after NAME]... [--account-after USER]...
#       the release in DIR, checked, then installed with the round below
#   daemoxcp-web-update upgrade --jar FILE --sha256 HEX
#       a jar of your own (tools/build-jar.sh), with the fingerprint taken where it was built
#   daemoxcp-web-update install --source DIR [--version V]
#       a new server: the signed jar into /home/panel, this program into /usr/local/sbin
#   daemoxcp-web-update rollback [FOLDER]
#       the panel from before the last update (FOLDER: an older one): its data and its jar, started again
#   daemoxcp-web-update rollback --full [FOLDER]
#       the whole system from before, from its boot environment, at the next restart, which you choose
#   daemoxcp-web-update status
#       the last update: where it is, or how it ended
#
#   DIR  a folder with the files of the release page (daemoxcp-web.jar, daemoxcp-web-release.txt,
#        daemoxcp-web-release.txt.sig, daemoxcp-web-update.sh), downloaded by you; the panel's button uses
#        the folder the work part downloads into, /var/db/daemoxcp-web/update-files
#   NAME only from FreeBSD Web Panel: a folder of the panel's folder, outside its sites, whose files name its shared
#        client certificate (a program of yours). It no longer stops the update: you give it a certificate of its
#        own for its MySQL account from the SSL page after the update, and until then it does not reach MySQL
#   USER only from FreeBSD Web Panel: a MySQL account of the panel's that no site uses. It no longer stops the update:
#        what connects with it afterwards needs an encrypted connection, and on this machine its own certificate
#   V    the version DIR must hold
#
# Root never goes to the network for an update (ROOT-REDUCTION.md, 7a): nothing here downloads anything. Each file
# of DIR must be a regular file, never a link, within its size; it is copied into a folder of root's alone in
# /var/tmp, and checked there. daemoxcp-web-release.txt says product, version, build, commit and the jar's SHA-256;
# daemoxcp-web-release.txt.sig is its Ed25519 signature, made with the key of the owner of both DaemoxCP products,
# whose public half is written below. The jar is installed only if the signature is valid, the product is this one,
# the version is newer than the running one and the jar's fingerprint is the one signed. How the files arrived does
# not matter: a file changed on the way, or in DIR, is refused.
#
# The round, the one of tools/upgrade/upgrade-panel.sh since November 2026:
#   1. checks: root, the release, the panel running as a service, a boot environment with 1 GiB free, the panel's
#      folder outside the boot environment (it holds the sites), no pkg, no freebsd-update, no version jump half done;
#   2. the state before: services, MySQL, ports, nginx -t, php-fpm -t on the host and in each PHP jail, fail2ban, the
#      panel's /health, every site at each of its names, the locked packages; and the list of the PHP jails;
#   3. the panel stopped with its three parts (the sites stay up), a boot environment, a copy of the panel's own data
#      and of its jar: never the sites, nor sql_imports, sql_exports or websites_backups, which are the customers';
#   4. the new jar, its first start: its migrations listed, a warning in the log of any of its three parts stops;
#   5. the state, which must be the same (a site is asked again before its answer counts as a change);
#   6. a second start, which must find nothing left to do;
#   7. the state again; then only the three newest boot environments and folders of this program are kept.
# Until the jar is swapped, a wrong sign stops everything and the panel starts again as it was. After the swap, a
# wrong sign (a signal, or a start not over in 15 minutes, too) brings back by itself the panel from before - its
# data and its jar, never the sites - and starts it; the boot environment stays for the full way back.
#
# What it sees goes into a folder next to the panel's (daemoxcp-web-update-STAMP), the last state into
# /var/log/daemoxcp-web/panel-update.status: both outside the boot environment, so that a full way back does not
# take away the record of what happened (/var/db/daemoxcp-web, the panel's own, is inside it).
#
# Left to the panel, which starts this program (ONE-CLICK-UPDATE.md, stage 2):
#   - it installs this program at every start, among its boot repairs, so that a start that fails still has it;
#   - it starts it through Shell.start and daemon(8), which give children umask 022: this program sets 077 itself;
#   - it says "not now" while RunningWork names a job (an SQL import, a site being made, a certificate, a PHP move,
#     a package job) and while the work part does not answer, since then nobody downloads the release. What this
#     program can see by itself it checks again: a pkg or freebsd-update running, a version jump half done, another
#     update holding the lock;
#   - its page asks with the X-CSRF-Token header, keeps the person on Updates through the restart and signs in back
#     to it.
#
# For the tests only: --trust-key FILE trusts another public key. The panel never passes it.

set -u
PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin
LC_ALL=C
export PATH LC_ALL
umask 077

PRODUCT=daemoxcp-web
MANIFEST=daemoxcp-web-release.txt
JAR_NAME=daemoxcp-web.jar
SCRIPT_NAME=daemoxcp-web-update.sh
# The same program inside the jar, where the panel finds it: what the signature covers, through the jar's SHA-256.
CARRIED=upgrade/daemoxcp-web-update.sh
INSTALLED=/usr/local/sbin/daemoxcp-web-update
HANDOFF=/var/db/daemoxcp-web/update-files
# The tests give their own folder and lock (DAEMOXCP_WEB_UPDATE_STATE, DAEMOXCP_WEB_UPDATE_LOCK): the real ones are
# the panel's.
STATE_DIR=${DAEMOXCP_WEB_UPDATE_STATE:-/var/log/daemoxcp-web}
STATUS_FILE=$STATE_DIR/panel-update.status
LOCK=${DAEMOXCP_WEB_UPDATE_LOCK:-/var/run/daemoxcp-web-update.lock}
OPENSSL=/usr/bin/openssl
KEEP=3

# The release signing key of the owner of DaemoxCP Mail and DaemoxCP Web, public half (Ed25519): one key for both
# products' releases, the manifest names the product. The private half never leaves its owner's computer.
PUBLIC_KEY='-----BEGIN PUBLIC KEY-----
MCowBQYDK2VwAyEAqyVRBNQWvAPJCBsgKh47187HhHlOu/x0nLzqeFv0WDA=
-----END PUBLIC KEY-----'

# The largest each file of a release may be: what does not fit is not a release, and is not copied.
MAX_MANIFEST=4096
SIG_SIZE=64
MAX_SCRIPT=1048576       # 1 MiB
MAX_JAR=268435456        # 256 MiB: the jar is about 32 MB

SVC=daemoxcp_web
RC=/usr/local/etc/rc.d/$SVC
PIDFILE=/var/run/$SVC.pid
# The panel's data folder (RcService.DATA_DIR): the logs of the web part and of the work part are always here, the
# root part's where the rc settings say (daemoxcp_web_log).
DATA_DIR=/var/db/daemoxcp-web
WEB_LOG=$DATA_DIR/panel-web.log
WORK_LOG=$DATA_DIR/panel-work.log
# The two parts' users, their supervisors' pidfiles and titles, and their own pidfiles (PanelSeparation, WorkPart).
WEB_USER=daemoxcp_web
WORK_USER=daemoxcp_work
WEB_SUPERVISOR=/var/run/daemoxcp-web/web/web-supervisor.pid
WEB_CHILD=/var/run/daemoxcp-web/web/web.pid
WORK_SUPERVISOR=/var/run/daemoxcp-web-work/work-supervisor.pid
WORK_CHILD=/var/run/daemoxcp-web-work/work.pid
# A FreeBSD version jump's progress (VersionJump, SystemUpgrade.BACKUP_FOLDER).
JUMP_STATE=$DATA_DIR/system/version-jump.json
# The panel of before under its name of before: FreeBSD Web Panel until 17/11/2026, "webpanel" on disk (ProductRename,
# whose names these are), on a server that has never run DaemoxCP Web. The first start of a DaemoxCP Web jar gives it
# the new names by itself: its data folder with the log, its rc script with the rc.conf variables and the pidfile, then
# the jar's name. The update starts from the old names and follows them during that start (follow_names); a way back
# gives them back (old_names_back). The rest of a way back is the one of every update.
RC_DIR=/usr/local/etc/rc.d
RUN_DIR=/var/run
NEW_SVC=$SVC
NEW_DATA=$DATA_DIR
OLD_SVC=webpanel
OLD_DATA=/var/db/webpanel
OLD_JAR=freebsd_web_panel
OLD_NAMES=no
# The PHP jails' configuration (PhpJails): one daemoxcp_phpXY.conf per jail, its dataset <pool>/daemoxcp_php/phpXY.
JAILS_CONF=/etc/jail.conf.d
WORK_PREFIX=daemoxcp-web-update-
BE_PREFIX=before-daemoxcp-web-update-
# The panel's own data in its folder: what is copied, and what goes back. Everything else in that folder (the sites,
# sql_imports, sql_exports, websites_backups, the PHP sessions of admin/) belongs to the customers and is never
# touched. work/ and work-config/ are the work part's (ROOT-REDUCTION.md, 29/11/2026).
PANEL_DATA="database config configurations_files admin_pages install_scripts work work-config"
SITE_BANS=/usr/local/etc/nginx/daemoxcp-http.d/banned.conf

BOOT_TIMEOUT=900      # seconds: the start, then its work in threads of its own (StartWork; Kafka's may wait its turn)
STOP_TIMEOUT=60
MIN_FREE_KB=1048576   # 1 GiB free in the boot environment's pool

# The names this program speaks of: the service, its rc script, pidfile and data folder, and the parts' logs there.
use_names() {
    SVC=$1
    RC=$RC_DIR/$SVC
    PIDFILE=$RUN_DIR/$SVC.pid
    if [ "$SVC" = "$OLD_SVC" ]; then DATA_DIR=$OLD_DATA; else DATA_DIR=$NEW_DATA; fi
    WEB_LOG=$DATA_DIR/panel-web.log
    WORK_LOG=$DATA_DIR/panel-work.log
    JUMP_STATE=$DATA_DIR/system/version-jump.json
}

# The panel of before is here when its rc script is and DaemoxCP Web's is not.
detect_old_names() {
    if [ ! -f "$RC_DIR/$NEW_SVC" ] && [ -f "$RC_DIR/$OLD_SVC" ]; then
        OLD_NAMES=yes
        use_names "$OLD_SVC"
    fi
}

# What the panel of before calls itself: its jar has no build-info.properties, only Maven's pom.properties.
old_label() {
    v=$(unzip -p "$1" "META-INF/maven/org.web_panel/$OLD_JAR/pom.properties" 2>/dev/null | tr -d '\r' \
        | sed -n 's/^version=//p' | head -1)
    printf '%s' "FreeBSD Web Panel ${v:-(no version)}"
}

# During the first start of the panel of before: once its data folder has the new name the log is read there (the
# file moved, with the mark in it), and once its rc script has the new name the service is spoken of with it.
follow_names() {
    [ "$OLD_NAMES" = yes ] && [ "$SVC" = "$OLD_SVC" ] || return 0
    if [ ! -e "$OLD_DATA" ] && [ -d "$NEW_DATA" ] && [ "$LOG" != "$NEW_DATA/panel.log" ]; then
        DATA_DIR=$NEW_DATA
        WEB_LOG=$NEW_DATA/panel-web.log
        WORK_LOG=$NEW_DATA/panel-work.log
        LOG=$NEW_DATA/panel.log
    fi
    [ -f "$RC_DIR/$NEW_SVC" ] && [ ! -f "$RC_DIR/$OLD_SVC" ] || return 0
    use_names "$NEW_SVC"
    l=$(rc_setting log)
    LOG=${l:-$NEW_DATA/panel.log}
    say "The panel took its new names: service $SVC, its log $LOG"
}

# The names of before given back to the panel of before, on a way back from its first update: its rc script and its
# rc.conf variables as they were (copied before the swap), DaemoxCP Web's taken away, the data folder and its files
# under their old names, the jar's new name removed (the jar from before is back under its own). Then this program
# speaks of the old service again. Each step only where it is still to do: on a way back before the names changed
# there is nothing to give back. 1 when a step cannot be done.
old_names_back() {
    [ "$OLD_NAMES" = yes ] || return 0
    if [ ! -f "$RC_DIR/$OLD_SVC" ]; then
        cp -p "$WORK/old-rc-script" "$RC_DIR/$OLD_SVC" || return 1
    fi
    while read -r v val; do
        # Its new file beside rc.conf (util.LinkKept): in /tmp, a power cut could leave rc.conf empty
        TMPDIR=/etc timeout -f 30 sysrc "${OLD_SVC}_$v=$val" >/dev/null 2>&1 || return 1
    done < "$WORK/old-rc-vars.txt"
    for v in enable dir java jar opts log umask; do
        TMPDIR=/etc timeout -f 30 sysrc -x "${NEW_SVC}_$v" >/dev/null 2>&1
    done
    rm -f "$RC_DIR/$NEW_SVC" "$RUN_DIR/$NEW_SVC.pid"
    if [ -d "$NEW_DATA" ] && [ ! -L "$NEW_DATA" ] && [ ! -e "$OLD_DATA" ]; then
        mv "$NEW_DATA" "$OLD_DATA" || return 1
        for pair in "panel.log pannello.log" "panel.log.1 pannello.log.1" "system sistema" "reboot.log riavvio.log" \
            "$OLD_SVC.rc.previous $OLD_SVC.rc.precedente"; do
            from=${pair% *}; to=${pair#* }
            if [ -e "$OLD_DATA/$from" ] && [ ! -e "$OLD_DATA/$to" ]; then mv "$OLD_DATA/$from" "$OLD_DATA/$to"; fi
        done
    fi
    n=$PANEL_DIR/$JAR_NAME
    if [ "$n" != "$JAR" ] && [ -f "$n" ] && [ ! -L "$n" ]; then rm -f "$n" || return 1; fi
    use_names "$OLD_SVC"
    l=$(rc_setting log)
    LOG=${l:-$OLD_DATA/pannello.log}
    return 0
}

usage() {
    sed -n '/^# Usage, as root:/,/^#   V    the version/p' "$0" >&2 2>/dev/null \
        || echo "usage: $0 check|upgrade|install|rollback|status [options]" >&2
    exit 64
}

say() { printf '%s\n' "$*"; }

# One writer at a time: upgrade, rollback and install hold the lock for their whole run (lockf(1) of the base
# system); a second one ends at once with lockf's 75, and writes nothing.
case ${1:-} in
    upgrade|rollback|install)
        if [ "${DAEMOXCP_WEB_UPDATE_LOCKED:-}" != 1 ]; then
            DAEMOXCP_WEB_UPDATE_LOCKED=1 exec lockf -k -t 0 "$LOCK" /bin/sh "$0" "$@"
        fi ;;
esac
# Held: no process started from here (the panel, through service(8)) may believe it holds the lock too.
unset DAEMOXCP_WEB_UPDATE_LOCKED

# ------------------------------------------------------------------------------------------------------------------
# The rules that read a start (until 1.0 in tools/upgrade/upgrade-panel.sh, which still calls them with --check-log)
# ------------------------------------------------------------------------------------------------------------------

# The lines that stop: every warning or error, the exceptions, and the names found twice.
bad_lines() {
    grep -nE '^(WARNING|SEVERE):|Exception|Both .* exist|FAILED|failed:' "$1"
}

# The line that says the start is over: one process ("server started on port"), or separated, once the web part
# answers on the port ("the web part answers on port"). The panel prints it after the migrations of the startup. Since
# 28/11/2026 a separation that cannot start ends the start too, without serving ("NOT STARTED", a SEVERE line that
# stops the update).
start_finished() {
    grep -qE "DaemoxCP Web( server started on port|: the web part answers on port)" "$1" || not_started "$1" \
        || old_started "$1"
}

# The line with which the panel of before (FreeBSD Web Panel, its own Main) said its start was over, after its colour
# code: a way back from its first update starts it again.
old_started() {
    grep -qF "Web Panel Server started on port" "$1"
}

# A start that ended without serving (fail closed). Its tag names the method that writes it (startWebServer) since
# 18/12/2026; a panel from before, which the way back starts again (0.9.0 of 11/12/2026), wrote the class it is about
# (PanelSeparation), and its refusal went unseen until the service had stopped.
not_started() {
    grep -qE '\[(startWebServer|PanelSeparation)\] NOT STARTED' "$1"
}

# The line that says the start's work in threads of its own is over (StartWork): it comes after the line of the start,
# once the PHP jails' moves, the sites' MySQL users and Kafka's are done. Read up to it, a start's migrations and the
# state after it include that work too.
work_over() {
    grep -qF "DaemoxCP Web: the work at start is over" "$1"
}

# Whether the jar $1 writes that line: StartWork's, since 12/12/2026. A panel from before it (0.9.0 of 11/12/2026,
# which the way back starts again) never writes it: its start is over with the line of the started server, or the
# way back would wait BOOT_TIMEOUT and call a panel that runs a failure (measured on the test machine, 18/12/2026).
knows_work_over() {
    unzip -p "$1" org/daemoxcp/web/system/StartWork.class 2>/dev/null | grep -qaF 'the work at start is over'
}

# What the migrations did: at the first start they are read, at the second there must be none. One expression, kept
# in pieces only to fit the lines.
MIGRATIONS='^(INFO|WARNING|SEVERE): (\[[A-Za-z0-9]+\] [A-Z_]+: |\[EnglishComments\] |'
MIGRATIONS=$MIGRATIONS'\[ProductRename\] the jar.s name of before \(|Renamed |Role superadmin given|No superadmin|'
MIGRATIONS=$MIGRATIONS'Signature counter reset|Secret .* moved|Encrypted [0-9]+ stored|'
MIGRATIONS=$MIGRATIONS'Cron of .*: disabled jobs moved)|^fail2ban: (filter rewritten|jail \[)|^\[SettingsMigration\]'
migration_lines() {
    grep -nE "$MIGRATIONS" "$1"
}

# What the running panel wrote at its last start in the same words is a state of this server: the update did not make it,
# and going back would not take it away. Its last start begins and ends at the lines below (the root part's, or in their own
# logs the web part's and the work part's); without the first nothing counts as said.
said_before() {
    awk '/^Starting (in web-only mode|the (web|work) part)/ { split("", said); on = 1; next }
         /: the work at start is over/ || /^DaemoxCP Web (web part on port|work part as) / { on = 0 }
         on && /^(WARNING|SEVERE): \[[A-Za-z0-9]+\] / { said[$0] = 1 }
         END { for (l in said) print l }' "$1"
}

# The lines of a start (each after its number, and its log's name if there is one) that the file $1 of said_before lacks.
not_said() {
    awk -v f="$1" 'BEGIN { while ((getline l < f) > 0) said[l] = 1 }
                   { t = $0; sub(/^([a-z.-]+:)?[0-9]+:/, "", t) } !(t in said)'
}

# Only the reading of a piece of log, with the rules of the update: to read a start again by hand, and to test the
# rules on logs built on purpose (tests/upgrade-check-log-test.sh). "first": the migrations are listed, the warnings
# stop; "second": even a single migration stops. A fourth word is the log of the panel of before. Exits 1 if the log
# would stop the update.
if [ "${1:-}" = "--check-log" ]; then
    { [ $# -eq 3 ] || { [ $# -eq 4 ] && [ -f "$4" ]; }; } && [ -f "$2" ] || usage
    case $3 in first|second) ;; *) usage ;; esac
    m=$(migration_lines "$2"); b=$(bad_lines "$2")
    if [ $# -eq 4 ]; then
        known=$(mktemp /var/tmp/daemoxcp-web-check.XXXXXXXX) || exit 1
        said_before "$4" > "$known"
        m=$(migration_lines "$2" | not_said "$known"); b=$(bad_lines "$2" | not_said "$known")
        rm -f "$known"
    fi
    if start_finished "$2"; then echo "start finished: yes"; else echo "start finished: no"; fi
    [ -n "$m" ] && printf 'migrations:\n%s\n' "$m"
    [ -n "$b" ] && printf 'lines that stop:\n%s\n' "$b"
    [ -z "$b" ] && { [ "$3" = first ] || [ -z "$m" ]; } && { echo "outcome: go"; exit 0; }
    echo "outcome: STOPPED"; exit 1
fi

# ------------------------------------------------------------------------------------------------------------------
# The command line
# ------------------------------------------------------------------------------------------------------------------

[ $# -ge 1 ] || usage
COMMAND=$1
shift
case $COMMAND in check|upgrade|install|rollback|status) ;; *) usage ;; esac

WANTED=; OWN_JAR=; OWN_SHA=; SOURCE=; TRUST_KEY=; FULL=no; FOLDER=; AFTER_ARGS=; AFTER_NAMES=; ACCOUNT_NAMES=
while [ $# -gt 0 ]; do
    case $1 in
        # A folder's name only (SitesBeforeUpdate.FOLDER): never a path, never a word the shell would expand.
        --own-cert-after) [ $# -ge 2 ] && [ ${#2} -le 128 ] || usage
            case $2 in [A-Za-z0-9]*) ;; *) usage ;; esac
            case $2 in *[!A-Za-z0-9._-]*) usage ;; esac
            AFTER_ARGS="$AFTER_ARGS --own-cert-after $2"; AFTER_NAMES=${AFTER_NAMES:+$AFTER_NAMES, }$2; shift 2 ;;
        # An account's name only (SafeNames.mysqlUser's characters), for the same reason.
        --account-after) [ $# -ge 2 ] && [ ${#2} -le 32 ] || usage
            case $2 in [A-Za-z0-9_]*) ;; *) usage ;; esac
            case $2 in *[!A-Za-z0-9._-]*) usage ;; esac
            AFTER_ARGS="$AFTER_ARGS --account-after $2"; ACCOUNT_NAMES=${ACCOUNT_NAMES:+$ACCOUNT_NAMES, }$2; shift 2 ;;
        --version) [ $# -ge 2 ] || usage; WANTED=$2; shift 2 ;;
        --jar) [ $# -ge 2 ] || usage; OWN_JAR=$2; shift 2 ;;
        --sha256) [ $# -ge 2 ] || usage; OWN_SHA=$(printf '%s' "$2" | tr 'A-F' 'a-f'); shift 2 ;;
        --source) [ $# -ge 2 ] || usage; SOURCE=${2%/}; [ -n "$SOURCE" ] || SOURCE=/; shift 2 ;;
        --trust-key) [ $# -ge 2 ] || usage; TRUST_KEY=$2; shift 2 ;;
        --full) FULL=yes; shift ;;
        -*) usage ;;
        *) [ -z "$FOLDER" ] || usage; FOLDER=$1; shift ;;
    esac
done
[ "$COMMAND" = rollback ] || [ -z "$FOLDER" ] || usage
[ "$COMMAND" = rollback ] || [ "$FULL" = no ] || usage
[ "$COMMAND" = upgrade ] || [ -z "$OWN_JAR$OWN_SHA" ] || usage
case $COMMAND in check|upgrade|install) ;; *) [ -z "$WANTED$SOURCE$TRUST_KEY" ] || usage ;; esac
[ -z "$TRUST_KEY" ] || [ -n "$SOURCE" ] || usage
case $COMMAND in check|upgrade) ;; *) [ -z "$AFTER_NAMES$ACCOUNT_NAMES" ] || usage ;; esac
if [ -n "$OWN_JAR$OWN_SHA" ]; then
    [ -n "$OWN_JAR" ] && [ -n "$OWN_SHA" ] || usage
    [ -z "$WANTED$SOURCE$TRUST_KEY" ] || usage
fi

# The panel of before, still under its old names: this program starts from them.
detect_old_names
if [ -n "$AFTER_NAMES$ACCOUNT_NAMES" ] && [ "$OLD_NAMES" != yes ]; then
    say "STOPPED (checks): --own-cert-after and --account-after are only for the update from FreeBSD Web Panel, which is"\
" not installed here."\
" Nothing has changed"
    exit 1
fi

STAMP=$(date -u +%Y-%m-%d-%H%M%S)
BE=$BE_PREFIX$STAMP
STEP=checks
SWAPPED=no
STOPPED=no
WORK=
BE_MADE=
TARGET=
FROM=
DL=
MNT=
MOUNTED=
MARKED=
SAME_FS=no
NGINX_NOTE=
CHECK_TMP=

# ------------------------------------------------------------------------------------------------------------------
# The state for the panel's page
# ------------------------------------------------------------------------------------------------------------------

# A value for the status file: printable characters only, no line breaks, not too long.
clean() { printf '%s' "$1" | tr -cd '[:print:]' | cut -c1-"${2:-300}"; }

# The last state, written whole and renamed into place: the panel never reads half of it.
status() {
    [ "$COMMAND" = upgrade ] || [ "$COMMAND" = rollback ] || return 0
    mkdir -p "$STATE_DIR" 2>/dev/null && chmod 700 "$STATE_DIR" 2>/dev/null
    t=$(mktemp "$STATE_DIR/.panel-update.XXXXXX" 2>/dev/null) || return 0
    # A subshell, not a group: the redirection is the child's, so a signal that arrives meanwhile is never handled
    # with this file as the output ($$ is still the program's pid).
    (
        printf 'state=%s\n' "$1"
        printf 'step=%s\n' "$2"
        printf 'command=%s\n' "$COMMAND"
        printf 'version=%s\n' "$(clean "$TARGET" 60)"
        printf 'from=%s\n' "$(clean "$FROM" 60)"
        printf 'work=%s\n' "$(clean "$WORK")"
        printf 'boot_environment=%s\n' "$(clean "$BE_MADE" 80)"
        printf 'pid=%s\n' "$$"
        printf 'updated=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        printf 'message=%s\n' "$(clean "$3" 600)"
    ) > "$t" && mv -f "$t" "$STATUS_FILE" || rm -f "$t"
}

# ------------------------------------------------------------------------------------------------------------------
# The service, its settings, its stop and its starts
# ------------------------------------------------------------------------------------------------------------------

# A value the start script uses (jar, dir, log): rc.conf if it is there, otherwise the script's default.
rc_setting() {
    v=$(timeout -f 30 sysrc -n "${SVC}_$1" 2>/dev/null)
    [ -n "$v" ] || v=$(sed -n 's/^: \${'"${SVC}_$1"':="\(.*\)"}$/\1/p' "$RC" 2>/dev/null | head -1)
    printf '%s\n' "$v"
}

# The jar's name of before taken away, and said, once the service runs the jar's new name and it is the same file in
# the same folder. The first start of a panel of before links the new name to it (ProductRename) and the panel takes
# the old name away at its next start: in an update that is the second start, which must find nothing to do (the
# rehearsal of the real server's update, try 4, 19/12/2026). A link, another file or another folder: left. The way
# back puts the jar from before at that name again.
old_jar_name_away() {
    nj=$(rc_setting jar)
    [ -n "$nj" ] && [ "$nj" != "$JAR" ] && [ "$(dirname "$nj")" = "$(dirname "$JAR")" ] \
        && [ -f "$nj" ] && [ ! -L "$nj" ] && [ -f "$JAR" ] && [ ! -L "$JAR" ] \
        && [ "$(stat -f %d:%i "$nj")" = "$(stat -f %d:%i "$JAR")" ] || return 0
    rm -f "$JAR" || return 1
    say "The jar's name of before removed ($JAR): the panel runs from $nj, the same file"
}

# The version written in a jar (build-info.properties, from the pom), and its build number.
jar_value() { unzip -p "$1" build-info.properties 2>/dev/null | tr -d '\r' | sed -n "s/^$2=//p" | head -1; }

# Where the output of service(8) goes: the update's folder once it is there. (A redirection that cannot be opened
# skips its command: never "/dev/null/service.txt".)
svc_log() { if [ -n "$WORK" ] && [ -d "$WORK" ]; then echo "$WORK/service.txt"; else echo /dev/null; fi; }

# The ZFS dataset that holds a path.
dataset_of() { df "$1" 2>/dev/null | awk 'NR == 2 {print $1}'; }

# A process of a part left running, recognised as the panel recognises it (PanelSeparation.supervisorIn,
# WorkPart.supervisor): the pid in its pidfile, its owner, and its title (a supervisor) or the end of its command
# line (the part itself). Never a pattern: only a pid checked like this receives a signal.
#   $1 the pidfile, $2 its owner, $3 "supervisor" or "child", $4 the title, or the part's last word, $5 what it is
stop_part() {
    [ -f "$1" ] && [ ! -L "$1" ] || return 0
    p=$(timeout -f 5 head -c 12 "$1" 2>/dev/null | tr -d '\n ')
    case $p in ''|*[!0-9]*) return 0 ;; esac
    [ "$p" -gt 1 ] || return 0
    # -ww: without a terminal ps cuts the command line, and a part's ends with its jar and its word.
    line=$(ps -ww -o user= -o command= -p "$p" 2>/dev/null) || return 0
    u=${line%%[[:space:]]*}
    c=${line#"$u"}
    c=${c#"${c%%[![:space:]]*}"}
    [ -n "$u" ] && [ "$u" = "$2" ] || return 0
    if [ "$3" = supervisor ]; then
        case $c in "$4"*) ;; *) return 0 ;; esac
    else
        case $c in *" -jar $JAR $4") ;; *) return 0 ;; esac
    fi
    kill -TERM "$p" 2>/dev/null && say "$5 of the stopped panel was still running (pid $p): stopped."
}

# A panel stopped during its start could leave a part running alone, restarted by its daemon(8) -r (before 0.9.x
# stopped its parts in every case, PanelSeparation #208): its supervisor is stopped, which forwards the signal and does
# not start the part again; a part whose supervisor is gone is stopped itself.
stop_leftovers() {
    stop_part "$WEB_SUPERVISOR" "$WEB_USER" supervisor "daemon: daemoxcp-web-part[" "The web part's supervisor"
    stop_part "$WORK_SUPERVISOR" "$WORK_USER" supervisor "daemon: daemoxcp-web-work[" "The work part's supervisor"
    if [ "$1" = children ]; then
        stop_part "$WEB_CHILD" "$WEB_USER" child --web-part "The web part"
        stop_part "$WORK_CHILD" "$WORK_USER" child --work-part "The work part"
    fi
}

# A program of the panel's at work with the jar $1: root's or one of its two users', on the server itself. Whoever has a user here, or a
# jail, can start a program with these same words: it is not the panel's, and no update waits for it.
panel_runs() {
    for p in $(pgrep -j none -f -- "-jar $1" 2>/dev/null); do
        case $(ps -o user= -p "$p" 2>/dev/null | tr -d ' ') in root|"$WEB_USER"|"$WORK_USER") return 0 ;; esac
    done
    return 1
}

# A pkg that only reads (the panel's pages and periodic(8) ask it) is over in moments: it is waited for, two minutes at
# most. One that goes on is somebody's work, and no update starts beside it. Root's only: a user's can have any name.
PKG_WAIT=120
pkg_over() {
    waited=0
    while pgrep -qU 0 -x 'pkg|pkg-static' 2>/dev/null; do
        [ $waited -lt $PKG_WAIT ] || return 1
        [ $waited -gt 0 ] || say "A pkg is running: I wait for it to finish, two minutes at most."
        sleep 1; waited=$((waited + 1))
    done
}

# Stops the panel and waits for its java, the root part's and the two parts', to end ("-jar JAR" is in every one).
stop_panel() {
    if timeout -f 30 service "$SVC" status >/dev/null 2>&1; then
        timeout -f 120 service "$SVC" stop >> "$(svc_log)" 2>&1
    fi
    i=0
    # The jar of the service, and the jar's new name the first start of the panel of before gave it.
    rj=$(rc_setting jar)
    [ -n "$rj" ] && [ "$rj" != "$JAR" ] || rj=$JAR
    while [ $i -lt $STOP_TIMEOUT ] && { panel_runs "$JAR" || panel_runs "$rj"; }; do
        [ $i -eq 10 ] && stop_leftovers supervisors
        [ $i -eq 25 ] && stop_leftovers children
        sleep 1; i=$((i + 1))
    done
    # A supervisor whose part has just ended has no "-jar" in its line, and would start the part again: once more,
    # only those recognised by their pidfile, owner and title.
    stop_leftovers supervisors
    sleep 1
    ! panel_runs "$JAR"
}

# The mark a start's lines come after, at the end of each of the three logs that is there. A log that is not there
# yet is the start's own, and is read whole.
mark_logs() {
    MARKED=
    for f in "$LOG" "$WEB_LOG" "$WORK_LOG"; do
        # Root writes into the parts' logs: only a plain file with one name, never through a link.
        [ -f "$f" ] && [ ! -L "$f" ] && [ "$(stat -f %l "$f")" = 1 ] || continue
        printf '%s\n' "$1" >> "$f" && MARKED="$MARKED $f"
    done
}

# A log from the mark onwards. The start sets a log aside as NAME.1 when it is over 10 MB (the rc script for the root
# part's, PanelSeparation and WorkPart for theirs: a rename), and PanelLogRotation copies it into NAME.1 and empties
# it while the panel runs: either way the mark is then in NAME.1, and the rest in NAME.
segment() {
    for f in "$1" "$1.1"; do
        [ -f "$f" ] && [ ! -L "$f" ] && grep -qF "$2" "$f" || continue
        awk -v m="$2" 'found {print} index($0, m) {found = 1}' "$f"
        [ "$f" = "$1.1" ] && [ -f "$1" ] && [ ! -L "$1" ] && cat "$1"
        return 0
    done
    case " $MARKED " in
        *" $1 "*) ;;
        *) [ -f "$1" ] && [ ! -L "$1" ] && cat "$1" ;;
    esac
    return 0
}

# The start called $1 as the three logs wrote it: WORK/$1.log (the root part's, which says when the start is over),
# WORK/$1-web.log and WORK/$1-work.log. Each in a subshell (see the snapshot).
read_start() {
    ( segment "$LOG" "$2" ) > "$WORK/$1.log"
    ( segment "$WEB_LOG" "$2" ) > "$WORK/$1-web.log"
    ( segment "$WORK_LOG" "$2" ) > "$WORK/$1-work.log"
}

# A rule ($1: bad_lines or migration_lines) on the three logs of the start $2, each line after its log's name: a
# warning, an exception or a FAILED in any part counts as in the root part's (ONE-CLICK-UPDATE.md, decision 4).
start_lines() {
    for part in "" -web -work; do
        f=$WORK/$2$part.log
        [ -s "$f" ] || continue
        case $part in
            -web) label=panel-web.log ;;
            -work) label=panel-work.log ;;
            *) label=panel.log ;;
        esac
        "$1" "$f" | sed "s/^/$label:/"
    done
}

# Starts (or restarts) the panel and waits for the end of its start: the line of the started server arrives after the
# migrations of the startup (bootRepairs and the others before the server), the line of the start's work over after
# the work it does in threads of its own, for a jar that writes it (the service's, $JAR: the new one at the update's
# starts, the one from before at the way back's). Returns 0 when both are there, 1 if the panel stopped, 2 if the
# start did not finish within BOOT_TIMEOUT, 3 if it ended without serving (fail closed: "NOT STARTED", not_started).
boot() {
    mark="=== daemoxcp-web-update $STAMP: $1 ==="
    mark_logs "$mark"
    wait_work=yes
    # The jar the service starts: $JAR, or for the panel of before, once its first start renamed it, the rc setting's
    # (that start removes the jar's name of before).
    run_jar=$JAR
    [ -f "$run_jar" ] || run_jar=$(rc_setting jar)
    knows_work_over "$run_jar" || wait_work=no
    if [ "$OLD_NAMES" = yes ] && [ "$SVC" = "$OLD_SVC" ] && [ "$1" != back ]; then
        # The rc script of before sets no umask: the new panel's own files private from its first start, as its own
        # rc script makes them from the next (RcService, daemoxcp_web_umask 077). The panel of before, on a way back,
        # starts as it always did.
        ( umask 077; timeout -f 120 service "$SVC" "$2" ) >> "$(svc_log)" 2>&1
    else
        timeout -f 120 service "$SVC" "$2" >> "$(svc_log)" 2>&1
    fi
    i=0
    while [ $i -lt $BOOT_TIMEOUT ]; do
        follow_names
        read_start "$1" "$mark"
        if start_finished "$WORK/$1.log"; then
            if [ "$wait_work" = yes ]; then
                work_over "$WORK/$1.log" && return 0
            elif ! not_started "$WORK/$1.log"; then
                return 0
            fi
            not_started "$WORK/$1.log" && return 3
        fi
        if [ $i -ge 20 ] && ! timeout -f 30 service "$SVC" status >/dev/null 2>&1; then
            # The panel of before may have taken its new names in between: asked again under them.
            follow_names
            sleep 2
            timeout -f 30 service "$SVC" status >/dev/null 2>&1 || return 1
        fi
        sleep 5; i=$((i + 5))
    done
    return 2
}

# What a start that did not end well says, from boot's answer ($1) and its name ($2).
boot_failure() {
    case $1 in
        1) echo "the panel stopped during its start: $WORK/$2.log" ;;
        3) echo "the panel did not start, it ended without serving (NOT STARTED): $WORK/$2.log" ;;
        *) if start_finished "$WORK/$2.log"; then
               echo "the start's work in threads of its own did not end within $BOOT_TIMEOUT s: $WORK/$2.log"
           else
               echo "the start did not finish within $BOOT_TIMEOUT s: $WORK/$2.log"
           fi ;;
    esac
}

# ------------------------------------------------------------------------------------------------------------------
# The panel's data and jar put back, and the way back by itself
# ------------------------------------------------------------------------------------------------------------------

# How to go back by hand, with the real names of this update.
rollback_help() {
    [ "$SWAPPED" = no ] && return 0
    say ""
    say "Everything from before, with the boot environment $BE (MySQL's data of now carried into it), then a restart:"
    say "  daemoxcp-web-update rollback --full $WORK"
}

# The virtual hosts made after the update: their nginx file goes back with the panel's data (it is in
# configurations_files), their files stay. Said on every way back.
new_vhosts() {
    [ -f "$WORK/vhosts-before.txt" ] || return 0
    ls -1 "$PANEL_DIR/configurations_files/vhosts" 2>/dev/null | grep '\.conf$' | grep -vxF -f "$WORK/vhosts-before.txt"
}

# Where a folder of the panel's data of now goes aside ($1 its name, $2 the reason): into the update's folder when it
# is on the same file system as the panel's folder (a rename: nothing is copied, nothing of the work part's is read
# by root); otherwise beside it, in the panel's folder, as NAME.REASON-STAMP.
aside_path() {
    if [ "$SAME_FS" = yes ]; then echo "$WORK/panel-data-$2-$STAMP/$1"; else echo "$PANEL_DIR/$1.$2-$STAMP"; fi
}

# The panel's data and jar from this update's copies ($1: the reason, in the names of what is set aside). Never the
# panel's folder itself: it holds every site (ONE-CLICK-UPDATE.md, decision 3). Only the folders of PANEL_DATA move
# aside, one by one, and the copy is extracted in their place; the jar, which is in the panel's folder but not in the
# copy, is put back from previous.jar, its fingerprint checked. The jar is copied and checked first, so that nothing
# has moved if it cannot be; a copy that does not extract puts back what was moved. Sets BACK_ERROR, and BACK_UNDONE
# to no when the panel's folder is left half way (then nobody may start the panel before a person looks).
back_data() {
    BACK_ERROR=; BACK_UNDONE=yes; BACK_ASIDE=
    tag=$1
    rm -f "$JAR.back"
    if ! cp -p "$WORK/previous.jar" "$JAR.back"; then
        rm -f "$JAR.back"; BACK_ERROR="cannot copy the jar from before next to $JAR"; return 1
    fi
    if [ "$(sha256 -q "$JAR.back")" != "$OLD_SHA" ]; then
        rm -f "$JAR.back"; BACK_ERROR="the copy of the jar from before is not the one that ran before ($OLD_SHA)"
        return 1
    fi
    if [ "$SAME_FS" = yes ]; then
        BACK_ASIDE=$WORK/panel-data-$tag-$STAMP
        mkdir -m 700 "$BACK_ASIDE" || { rm -f "$JAR.back"; BACK_ERROR="cannot create $BACK_ASIDE"; return 1; }
    else
        BACK_ASIDE="$PANEL_DIR (each folder as NAME.$tag-$STAMP)"
    fi
    moved=; absent=
    for d in $PANEL_DATA; do
        if [ ! -e "$PANEL_DIR/$d" ] && [ ! -L "$PANEL_DIR/$d" ]; then absent="$absent $d"; continue; fi
        if mv "$PANEL_DIR/$d" "$(aside_path "$d" "$tag")"; then
            moved="$moved $d"
        else
            BACK_ERROR="cannot set aside $PANEL_DIR/$d"
            undo_data "$tag" "$moved" ""
            rm -f "$JAR.back"; return 1
        fi
    done
    if ! tar -xpf "$WORK/panel-data.tar" -C "$PANEL_DIR" 2>> "$(svc_log)"; then
        BACK_ERROR="the copy of the panel's data does not extract ($WORK/panel-data.tar)"
        undo_data "$tag" "$moved" "$absent"
        rm -f "$JAR.back"; return 1
    fi
    if ! mysql_certs_stay "$tag"; then
        undo_data "$tag" "$moved" "$absent"
        rm -f "$JAR.back"; return 1
    fi
    if ! mv -f "$JAR.back" "$JAR"; then
        BACK_ERROR="cannot put the jar from before in place of $JAR (the panel's data from before is back already)"
        BACK_UNDONE=no; return 1
    fi
    if [ "$(sha256 -q "$JAR")" != "$OLD_SHA" ]; then
        BACK_ERROR="$JAR is not the jar from before"; BACK_UNDONE=no; return 1
    fi
    return 0
}

# MySQL's certificates stay as they are now, with MySQL's users (MYSQL-ACCOUNT-CERTS.md, 20/12/2026). Every account
# opens only with the certificate of its own that the new panel keeps in that folder, and MySQL's configuration names
# its revocations there. The users stay with MySQL's data on both ways back, so the folder of the copy would leave
# them without the certificates they are bound to, and MySQL without TLS at its next start (measured on the rehearsal
# of the move from FreeBSD Web Panel: "Failed to set up TLS", every site without MySQL). So the newer folder ($1: the
# reason in the names set aside) takes the place of the copy's, which goes (panel-data.tar keeps it). Without a newer
# folder (the new panel never made it) the copy's stays. Sets BACK_ERROR on a failure, the copy's folder back in place.
MYSQL_CERTS=configurations_files/mysql/ssl
mysql_certs_stay() {
    newer=$(aside_path configurations_files "$1")/mysql/ssl
    [ -d "$newer" ] && [ ! -L "$newer" ] || return 0
    here=$PANEL_DIR/$MYSQL_CERTS
    old=$here.of-the-copy-$STAMP
    if [ -e "$here" ] || [ -L "$here" ]; then
        mv "$here" "$old" || { BACK_ERROR="cannot set aside the copy's $here"; return 1; }
    fi
    if ! mv "$newer" "$here"; then
        BACK_ERROR="cannot keep MySQL's certificates of now ($newer) in $here"
        if [ -e "$old" ] || [ -L "$old" ]; then mv "$old" "$here"; fi
        return 1
    fi
    if [ -e "$old" ] || [ -L "$old" ]; then rm -rf "${old:?}"; fi
    say "MySQL's certificates stay as they are now, with its users: each account keeps the certificate of its own"
    return 0
}

# On a way back to FreeBSD Web Panel, which runs every site's PHP as www: each site's copy of its account's
# certificate (mysql_tls/, root:<the site's group> 0750, its files 0640) gets the group www, so that the site's PHP
# reads it again (measured on the rehearsal, 20/12/2026: without it every site lost MySQL). Under that panel www reads
# every site's files, its database password included: the group gives www nothing it could not read. The owner and
# the modes stay, never through a link; the next start of DaemoxCP Web gives each folder its site's group again
# (SiteMysqlTls). Says how many sites, and the ones it could not change.
# The full way back's boot environment holds MySQL's configuration of before, whose TLS file (the one the SSL page
# writes, conf.d/panel-ssl.cnf: FreeBSD Web Panel wrote it too) names no revocation list: a certificate the new panel
# revoked (one renewed, the account's given back, the client certificates of before) would open MySQL again there,
# where an account still asks for its subject. Measured on the rehearsal of the move, 20/12/2026: after rollback
# --full MySQL ran with ssl_crl empty. The list stays with the certificates of now (mysql_certs_stay), valid for 20
# years (MysqlCrl.DAYS), so nobody has to renew it under the panel of before: the line goes after ssl-key, as the
# panel writes it (MysqlCrl.withCrl), only when that file names the panel's CA in MySQL's certificates of now, never
# through a link, its owner and mode kept. Nothing is changed when the list or the line is not there.
MYSQL_TLS_CNF=usr/local/etc/mysql/conf.d/panel-ssl.cnf
mysql_crl_in_be() {
    certs=$PANEL_DIR/$MYSQL_CERTS
    crl=$certs/ca-crl.pem
    cnf=$MNT/$MYSQL_TLS_CNF
    [ -d "$certs" ] && [ ! -L "$certs" ] && [ -f "$crl" ] && [ ! -L "$crl" ] || return 0
    if [ ! -f "$cnf" ] || [ -L "$cnf" ]; then
        say "/$MYSQL_TLS_CNF of before is not there, or not a plain file: there MySQL will not check the"\
" revocations of its certificates"
        return 0
    fi
    if ! grep -qxF "ssl-ca=$certs/ca-cert.pem" "$cnf"; then
        say "MySQL's configuration of before does not name the panel's CA in /$MYSQL_TLS_CNF: there MySQL will not"\
" check the revocations of its certificates"
        return 0
    fi
    grep -qE '^[[:space:]]*ssl[-_]crl[[:space:]]*=' "$cnf" && return 0
    if ! grep -qE '^[[:space:]]*ssl[-_]key[[:space:]]*=' "$cnf"; then
        say "/$MYSQL_TLS_CNF of before names no ssl-key: the revocation list not added, MySQL there will not check"\
" the revocations of its certificates"
        return 0
    fi
    t=$(mktemp "$cnf.XXXXXX") || { say "WARNING: cannot write in ${cnf%/*}: revocations not checked there"; return 0; }
    if awk -v line="ssl-crl=$crl" '{ print } !done && /^[[:space:]]*ssl[-_]key[[:space:]]*=/ { print line; done = 1 }' \
            "$cnf" > "$t" && chown "$(stat -f %u:%g "$cnf")" "$t" && chmod "$(stat -f %Lp "$cnf")" "$t" \
            && mv -f "$t" "$cnf"; then
        say "MySQL's configuration of before names the revocation list of its certificates of now (ssl-crl): a"\
" certificate the new panel revoked stays refused"
    else
        rm -f "$t"
        say "WARNING: /$MYSQL_TLS_CNF of before not written: there MySQL will not check the revocations of its"\
" certificates"
    fi
    return 0
}

sites_tls_for_www() {
    [ "$OLD_NAMES" = yes ] || return 0
    given=0; refused=
    for d in "$PANEL_DIR"/*/mysql_tls; do
        [ -d "$d" ] && [ ! -L "$d" ] && [ "$(stat -f %Su "$d")" = root ] || continue
        if find "$d" -maxdepth 1 \( -type d -o -type f \) -user root -exec chgrp www {} + 2>> "$(svc_log)"; then
            given=$((given + 1))
        else
            refused="$refused ${d%/mysql_tls}"
        fi
    done
    [ "$given" -gt 0 ] && say "The sites' certificates readable by their PHP of before (www): $given sites"
    [ -n "$refused" ] && say "NOT given to www (their PHP cannot read their certificate): chgrp www by hand in:$refused"
    return 0
}

# What back_data moved, put back ($2), and what the copy extracted in place of folders that were not there ($3)
# removed: rm does not follow links. If anything stays half way, BACK_UNDONE says no, and the error says where.
undo_data() {
    for d in $2; do
        if [ -e "$PANEL_DIR/$d" ] || [ -L "$PANEL_DIR/$d" ]; then
            rm -rf "${PANEL_DIR:?}/$d" || { BACK_UNDONE=no; continue; }
        fi
        mv "$(aside_path "$d" "$1")" "$PANEL_DIR/$d" || BACK_UNDONE=no
    done
    for d in $3; do
        rm -rf "${PANEL_DIR:?}/$d" || BACK_UNDONE=no
    done
    [ "$BACK_UNDONE" = yes ] || BACK_ERROR="$BACK_ERROR; and the panel's data could not all be put back as it was:"\
" look in $PANEL_DIR and $BACK_ASIDE before starting the panel"
}

# After configurations_files came back: nginx serves the sites' files it loaded, which may be the newer panel's. It
# is reloaded only if nginx -t accepts what is on the disk now, otherwise it keeps what it has and the person is
# told. MySQL is left running: its TLS files, in configurations_files too, stay the ones of now (mysql_certs_stay),
# which its next start reads. Sets NGINX_NOTE.
nginx_reload() {
    # The list of the banned addresses nginx refuses on the sites: a panel that did not write it before the update would
    # never take an address out of it.
    [ -f "$WORK/no-site-bans" ] && rm -f "$SITE_BANS"
    command -v nginx >/dev/null 2>&1 || { NGINX_NOTE=; return 0; }
    if ! timeout -f 30 service nginx status >/dev/null 2>&1; then
        NGINX_NOTE="nginx is not running: nothing reloaded"
    elif timeout -f 60 nginx -t >> "$(svc_log)" 2>&1; then
        if timeout -f 60 service nginx reload >> "$(svc_log)" 2>&1; then
            NGINX_NOTE="nginx -t accepts the sites' files from before: nginx reloaded"
        else
            NGINX_NOTE="nginx -t accepts the sites' files from before, but the reload FAILED: service nginx reload"
        fi
    else
        NGINX_NOTE="nginx -t REFUSES the sites' files from before: NOT reloaded, nginx keeps serving what it had"\
" loaded (why: $(svc_log)); fix it, then: service nginx reload"
    fi
    say "$NGINX_NOTE"
}

# The panel from before, by itself, after the jar was swapped: its data and its jar put back, nginx reloaded if it
# accepts them, the panel started. The boot environment stays for the full way back. Exits.
light_back() {
    why=$1
    # The way back must finish: a second signal does not start it again halfway.
    trap '' HUP INT TERM
    SWAPPED=back
    STEP=rollback
    status running rollback "$why"
    say ""
    say "Going back by myself to the panel from before ($FROM): its data and its jar, then its start."
    added=$(new_vhosts)
    if ! stop_panel; then
        status rollback_failed rollback "$why; then the new panel did not stop within $STOP_TIMEOUT s"
        say "The new panel does not stop: put the panel from before back by hand."; rollback_help; exit 1
    fi
    if ! back_data failed-update; then
        status rollback_failed rollback "$why; then: $BACK_ERROR"
        say "$BACK_ERROR"; rollback_help; exit 1
    fi
    say "The panel's data and jar from before are back; the newer data: $BACK_ASIDE"
    if ! old_names_back; then
        status rollback_failed rollback "$why; then the names of before could not be given back"
        say "The names of before ($OLD_SVC) could not all be given back: put them back by hand."; rollback_help; exit 1
    fi
    sites_tls_for_www
    nginx_reload
    boot back start; r=$?
    if [ $r -ne 0 ]; then
        status rollback_failed rollback "$why; then the panel from before did not start: $(boot_failure $r back)"
        say "The panel from before did not start: $(boot_failure $r back)"; rollback_help; exit 1
    fi
    status rolled_back "$STEP_FAILED" "$why${NGINX_NOTE:+; $NGINX_NOTE}"
    say "BACK: the panel from before ($FROM) runs again. What stopped the update: $why"
    say "${STEP_FAILED}: STOPPED: $why" >> "$WORK/summary.txt"
    if [ -n "$added" ]; then
        say "Sites made after the update, no longer served (their files are still there): add them again:"
        printf '%s\n' "$added" | sed 's/\.conf$//; s/^/  /'
    fi
    rollback_help
    exit 1
}

fail() {
    say ""
    say "STOPPED ($STEP): $*"
    if [ -n "$WORK" ] && [ -f "$WORK/summary.txt" ]; then
        say "STOPPED ($STEP): $*" >> "$WORK/summary.txt"
        say "What I saw: $WORK"
    fi
    if [ "$SWAPPED" = yes ]; then
        STEP_FAILED=$STEP
        light_back "$*"
    fi
    if [ "$STOPPED" = yes ]; then
        if timeout -f 120 service "$SVC" start >> "$(svc_log)" 2>&1; then
            say "The panel started again, as it was."
        else
            say "The panel does not start again: service $SVC start"
        fi
    fi
    status failed "$STEP" "$*"
    exit 1
}

# Ctrl-C or kill is a wrong sign like the others: the same way out. A terminal that closes (ssh dropped) is not: the
# update goes on by itself, and "daemoxcp-web-update status" follows it.
trap 'fail "interrupted by a signal"' INT TERM
trap '' HUP

# A boot environment mounted by the full way back is never left mounted.
umount_be() {
    [ -n "$MOUNTED" ] || return 0
    timeout -f 300 bectl umount "$MOUNTED" >/dev/null 2>&1 || return 1
    MOUNTED=
    rmdir "$MNT" 2>/dev/null
    return 0
}
cleanup() {
    [ -n "$DL" ] && rm -rf "$DL"
    [ -n "$CHECK_TMP" ] && rm -rf "$CHECK_TMP"
    [ -n "$MOUNTED" ] && umount_be
    return 0
}
trap cleanup EXIT

# ------------------------------------------------------------------------------------------------------------------
# The release: its files, and their checks
# ------------------------------------------------------------------------------------------------------------------

valid_version() {
    printf '%s' "$1" | grep -Eqx '[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}(-[0-9A-Za-z]{1,18}(\.[0-9A-Za-z]{1,18}){0,4})?'
}

# 0 if version $1 is newer than $2: the order of semver.org (rule 11), the same as the panel's ReleaseCheck. A
# pre-release comes before the same stable version; its parts are compared one by one, numbers as numbers (beta.11
# after beta.2, of any length), numbers before words, words in ASCII order, and more parts after fewer.
newer() {
    awk -v a="$1" -v b="$2" '
    function digits(x) { sub(/^0+/, "", x); return x }
    function cmp(x, y,   n, m, i, xn, yn, p, q, xa, ya) {
        n = split(x, xa, "."); m = split(y, ya, ".")
        for (i = 1; i <= n && i <= m; i++) {
            xn = (xa[i] ~ /^[0-9]+$/); yn = (ya[i] ~ /^[0-9]+$/)
            if (xn && yn) {
                p = digits(xa[i]); q = digits(ya[i])
                if (length(p) != length(q)) return length(p) > length(q) ? 1 : -1
                if (p != q) return p > q ? 1 : -1
            } else if (xn != yn) return xn ? -1 : 1
            else if (xa[i] != ya[i]) return xa[i] > ya[i] ? 1 : -1
        }
        return n > m ? 1 : (n < m ? -1 : 0)
    }
    BEGIN {
        split(a, x, "-"); split(b, y, "-"); split(x[1], p, "."); split(y[1], q, ".")
        for (i = 1; i <= 3; i++) { if (p[i] + 0 > q[i] + 0) exit 0; if (p[i] + 0 < q[i] + 0) exit 1 }
        pa = index(a, "-") ? substr(a, index(a, "-") + 1) : ""; pb = index(b, "-") ? substr(b, index(b, "-") + 1) : ""
        if (pa == pb) exit 1
        if (pa == "") exit 0
        if (pb == "") exit 1
        exit !(cmp(pa, pb) > 0)
    }'
}

# One file of the release, from SOURCE into DL. $1 its name, $2 and $3 the smallest and the largest size in bytes,
# $4 what is said when its size is not one of those. SOURCE may be a folder of another user's (the work part's
# hand-off folder): the file must be a regular file and not a link; it is copied by head(1) with its limit and a time
# limit, so that one changed meanwhile into something without an end (a link to /dev/zero, a fifo) still ends; then
# it must still be the same file (device, inode, size), and the copy whole. A file changed in between that still
# passes is only bytes in root's folder: the signature and the fingerprint decide. Sets TAKE_ERROR.
take_file() {
    TAKE_ERROR=
    src=$SOURCE/$1
    if [ ! -e "$src" ] && [ ! -L "$src" ]; then TAKE_ERROR="$1 is not in $SOURCE"; return 1; fi
    if [ -L "$src" ] || [ ! -f "$src" ]; then
        TAKE_ERROR="$1 in $SOURCE is not a regular file (a link, or something else): refused"; return 1
    fi
    before=$(stat -f '%HT|%d|%i|%z' "$src" 2>/dev/null)
    case $before in "Regular File|"*) ;; *) TAKE_ERROR="$1 in $SOURCE is not a regular file: refused"; return 1 ;; esac
    size=${before##*|}
    case $size in ''|*[!0-9]*) TAKE_ERROR="cannot read the size of $1 in $SOURCE"; return 1 ;; esac
    if [ "$size" -lt "$2" ] || [ "$size" -gt "$3" ]; then TAKE_ERROR=$4; return 1; fi
    if ! timeout -f 600 head -c "$(($3 + 1))" "$src" > "$DL/$1" 2>/dev/null; then
        TAKE_ERROR="cannot read $1 in $SOURCE"; return 1
    fi
    if [ "$(stat -f '%HT|%d|%i|%z' "$src" 2>/dev/null)" != "$before" ]; then
        TAKE_ERROR="$1 in $SOURCE changed while it was copied: refused"; return 1
    fi
    if [ "$(stat -f %z "$DL/$1" 2>/dev/null)" != "$size" ]; then
        TAKE_ERROR="the copy of $1 is not whole: refused"; return 1
    fi
    return 0
}

# The value of a key of the manifest, already checked by read_manifest.
manifest() { sed -n "s/^$1=//p" "$DL/$MANIFEST" | head -1; }

# The manifest, its signature and its values: everything checked before anything is used.
read_manifest() {
    [ -n "$SOURCE" ] || fail "name the release's folder: --source DIR (the files of the release page; the panel's"\
" button uses $HANDOFF)"
    [ -d "$SOURCE" ] || fail "the release's folder is not there: $SOURCE"
    DL=$(mktemp -d /var/tmp/daemoxcp-web-update.XXXXXX) || fail "cannot create a folder for the release in /var/tmp"
    STEP=files
    status running files "the release's description, from $SOURCE"
    take_file "$MANIFEST" 1 "$MAX_MANIFEST" "$MANIFEST is larger than 4 KB, or empty: it is not a release description" \
        || fail "$TAKE_ERROR"
    take_file "$MANIFEST.sig" "$SIG_SIZE" "$SIG_SIZE" "$MANIFEST.sig is not an Ed25519 signature (64 bytes)" \
        || fail "$TAKE_ERROR"
    STEP=signature
    key=$DL/release-signing-public.pem
    if [ -n "$TRUST_KEY" ]; then
        [ -f "$TRUST_KEY" ] && cp "$TRUST_KEY" "$key" || fail "cannot read $TRUST_KEY"
    else
        say "$PUBLIC_KEY" > "$key" || fail "cannot write the public key in $DL"
    fi
    [ -x "$OPENSSL" ] || fail "$OPENSSL is missing: the signature cannot be checked"
    timeout -f 60 "$OPENSSL" pkeyutl -verify -pubin -inkey "$key" -rawin -in "$DL/$MANIFEST" \
        -sigfile "$DL/$MANIFEST.sig" >/dev/null 2>&1 \
        || fail "the signature of $MANIFEST is not the project's: nothing was installed"
    # Signed, and still read strictly: every line a key and a plain value, the values with their exact shape.
    grep -vqE '^([a-z0-9_]{1,32}=[!-~]{0,200})?$' "$DL/$MANIFEST" && fail "$MANIFEST has a line that is not key=value"
    [ "$(manifest product)" = "$PRODUCT" ] \
        || fail "the release is not $PRODUCT's but $(clean "$(manifest product)" 40)'s"
    TARGET=$(manifest version)
    valid_version "$TARGET" || fail "the release's version is not a version: $(clean "$TARGET" 40)"
    [ -z "$WANTED" ] || [ "$TARGET" = "$WANTED" ] || fail "asked for $WANTED, the release says $TARGET"
    [ "$(manifest jar)" = "$JAR_NAME" ] || fail "the release's jar is not $JAR_NAME"
    manifest sha256 | grep -Eqx '[0-9a-f]{64}' || fail "the release's fingerprint is not a SHA-256"
    manifest build | grep -Eqx '[0-9]{1,9}' || fail "the release's build is not a number"
    manifest commit | grep -Eqx '[0-9a-f]{40}' || fail "the release's commit is not a commit"
}

# The jar of the release, from SOURCE into DL, with the fingerprint of the signed manifest; then the loose program.
take_jar() {
    STEP=files
    status running files "the jar of $TARGET"
    take_file "$JAR_NAME" 1 "$MAX_JAR" "$JAR_NAME is larger than 256 MiB, or empty: it is not the panel's jar" \
        || fail "$TAKE_ERROR"
    STEP=signature
    [ "$(sha256 -q "$DL/$JAR_NAME")" = "$(manifest sha256)" ] \
        || fail "the jar's fingerprint is not the one the release signed: nothing was installed"
    unzip -tq "$DL/$JAR_NAME" >/dev/null 2>&1 || fail "the release's jar is not an intact archive"
    [ "$(jar_value "$DL/$JAR_NAME" version)" = "$TARGET" ] || fail "the jar inside the release is not version $TARGET"
    NEW_JAR=$DL/$JAR_NAME
    EXPECTED=$(manifest sha256)
    loose_program
}

# The release's own copy of this program, beside the jar: for a new server and for a panel that does not carry it.
# It is not signed, so it is never installed nor run from here: what counts is the copy inside the signed jar, and
# the two are compared (tools/release-files.sh makes them the same).
loose_program() {
    if [ ! -e "$SOURCE/$SCRIPT_NAME" ] && [ ! -L "$SOURCE/$SCRIPT_NAME" ]; then
        say "No $SCRIPT_NAME in $SOURCE: the one inside the signed jar is the update program of $TARGET."
        return 0
    fi
    take_file "$SCRIPT_NAME" 1 "$MAX_SCRIPT" \
        "$SCRIPT_NAME is larger than 1 MiB, or empty: it is not the update program" || fail "$TAKE_ERROR"
    if unzip -p "$NEW_JAR" "$CARRIED" 2>/dev/null | cmp -s - "$DL/$SCRIPT_NAME"; then
        say "$SCRIPT_NAME: the same as the one inside the signed jar."
    else
        say "WARNING: $SCRIPT_NAME in $SOURCE is not the one inside the signed jar: it is not signed, so it is not"\
" used."
    fi
}

# This program, as the signed jar carries it, where the panel and the terminal find it (the panel writes it again at
# every start, from its own jar).
install_self() {
    t=$(mktemp "$INSTALLED.XXXXXX" 2>/dev/null) || { say "WARNING: cannot write in ${INSTALLED%/*}"; return 0; }
    if unzip -p "$NEW_JAR" "$CARRIED" > "$t" 2>/dev/null && [ -s "$t" ] && chown root:wheel "$t" && chmod 755 "$t" \
            && mv -f "$t" "$INSTALLED"; then
        say "This program, as the signed jar carries it: $INSTALLED"
    else
        rm -f "$t"
        say "WARNING: $INSTALLED not written (the jar does not carry $CARRIED, or ${INSTALLED%/*} is not writable)"
    fi
}

# ------------------------------------------------------------------------------------------------------------------
# The state, which must stay the same
# ------------------------------------------------------------------------------------------------------------------

# The services of the packages enabled in rc.conf: those of "service -e", with the same computation (name, rcvar,
# load_rc_config_var of rc.subr) but without checkyesno, which writes a warning in the system log for the scripts
# that give their default value only inside themselves (DaemoxCP Mail, measured on 2026-11-20).
# The scripts are the ones rc runs, chosen by rc.subr itself as "service -e" does (find_local_scripts_new: a
# "# PROVIDE:" line, executable, not *.sample or *.pkgsave; rcorder -s nostart), less the backup and scratch names
# that rc's run_rc_script ignores. Not every file of the folder: a package upgrade leaves the old script as
# NAME.pkgsave, with the same name= and rcvar as the new one; never run, it said DOWN and stopped the update of a
# server where nothing was wrong (a real server from FreeBSD Web Panel, kafka_connect.pkgsave, 20/12/2026).
enabled_local() (
    # rc.subr reads variables that are not set (_rc_subr_loaded): with set -u the subshell would stop there and list
    # no service at all (seen on the VM on 2026-11-25).
    set +u
    . /etc/rc.subr
    local_startup=$RC_DIR
    local_rc=
    find_local_scripts_new
    [ -n "$local_rc" ] || return 0
    for file in $(rcorder -s nostart $local_rc 2>/dev/null); do
        case ${file##*/} in *[~#]|*.OLD|*.bak|*.orig|*,v) continue ;; esac
        [ -f "$file" ] && grep -q '^rcvar' "$file" || continue
        name=; rcvar=
        eval "$(grep '^name=' "$file")"
        eval "$(grep '^rcvar' "$file")"
        [ -n "$rcvar" ] || continue
        load_rc_config_var "$name" "$rcvar"
        eval "v=\${$rcvar:-}"
        case "$v" in [Yy][Ee][Ss]|[Tt][Rr][Uu][Ee]|[Oo][Nn]|1) echo "${file##*/}" ;; esac
    done
)

# The port the panel listens on: its web part's, a process of daemoxcp_web started with --web-part (the root part, in
# the pidfile, listens on no port), or in one process the panel's own.
panel_port() {
    p=$(cat "$PIDFILE" 2>/dev/null)
    [ -n "$p" ] || return 0
    pids="$p $(pgrep -j none -U "$WEB_USER" -f -- ' --web-part$' 2>/dev/null | tr '\n' ' ')"
    sockstat -46l -P tcp 2>/dev/null | awk -v pids="$pids" '
        BEGIN {n = split(pids, a, " "); for (i = 1; i <= n; i++) want[a[i]] = 1}
        ($3 in want) {n = split($6, b, ":"); print b[n]; exit}'
}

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

# The HTTP code of one site's name on one port: $1 scheme, $2 name, $3 port, $4 its code in the state before, or
# empty. A code that is not the one of before is asked again, up to three times five seconds apart, before it counts
# as a change: a start can reload nginx or PHP-FPM, and a slow site must not undo an update (MAIL-PARITY.md). In the
# state before, a site that does not answer is asked again the same way before it counts as already wrong.
site_code() {
    n=0
    while :; do
        code=$(http_code "$1" "$2" "$3" /)
        n=$((n + 1))
        if [ -n "$4" ]; then [ "$code" = "$4" ] && break; else [ "$code" != 000 ] && break; fi
        [ $n -ge 3 ] && break
        sleep 5
    done
    printf '%s' "$code"
}

# Every site of the panel at each of its names, on each port it listens on: the HTTP code, which must not change. $1:
# the state before, for the codes to expect, or empty. A name that is not a plain host name (a wildcard, "_", a
# regular expression) is listed, not asked.
sites_state() {
    for c in "$PANEL_DIR"/configurations_files/vhosts/*.conf; do
        [ -f "$c" ] || continue
        names=$(awk '/^[[:space:]]*server_name/ {for (i = 2; i <= NF; i++) {gsub(";", "", $i); print $i}}' "$c" \
            | sort -u)
        ports=$(awk '/^[[:space:]]*listen/ {gsub(";", "", $2); s = ($0 ~ / ssl/) ? "https" : "http";
            n = split($2, a, ":"); print s " " a[n]}' "$c" | sort -u)
        [ -n "$names" ] && [ -n "$ports" ] || { say "site ${c##*/}: no server_name or listen"; continue; }
        printf '%s\n' "$ports" | while read -r scheme port; do
            printf '%s\n' "$names" | while read -r h; do
                case $h in
                    ''|-*|*[!A-Za-z0-9.-]*) printf 'site %s: %s not asked (not a plain name)\n' "${c##*/}" "$h"
                        continue ;;
                esac
                key="site $scheme://$h:$port: "
                was=
                [ -n "$1" ] && was=$(awk -v k="$key" 'index($0, k) == 1 {print substr($0, length(k) + 1); exit}' "$1")
                printf '%s%s\n' "$key" "$(site_code "$scheme" "$h" "$port" "$was")"
            done
        done
    done
}

# The PHP jails (PhpJails, PHP-JAILS.md): started by a service of their own, which is not in the list of the services. Each
# one running, and its PHP-FPM tested inside it when it runs (as JailUpdates does). A jail that is not running is
# already wrong: the panel starts the stopped ones at every start, so it would look like a change. A PHP-FPM that is
# off with no site in its jail is how a jail is made (php_fpm_enable=NO until a site's pool is there).
jails_state() {
    for c in "$JAILS_CONF"/daemoxcp_php*.conf; do
        [ -f "$c" ] || continue
        n=${c##*/}; n=${n%.conf}
        printf '%s\n' "$n" | grep -Eqx 'daemoxcp_php[0-9]{2,3}' || continue
        if ! timeout -f 15 jls -j "$n" jid >/dev/null 2>&1; then
            printf 'jail %s: DOWN\n' "$n"; continue
        fi
        printf 'jail %s: running\n' "$n"
        if timeout -f 20 jexec "$n" service php_fpm status >/dev/null 2>&1; then
            printf 'php-fpm -t in %s: %s\n' "$n" \
                "$(timeout -f 30 jexec "$n" /usr/local/sbin/php-fpm -t >/dev/null 2>&1 && echo ok || echo ERROR)"
        elif timeout -f 20 jexec "$n" service php_fpm enabled >/dev/null 2>&1; then
            printf 'php-fpm in %s: DOWN\n' "$n"
        else
            printf 'php-fpm in %s: off, no site in this jail\n' "$n"
        fi
    done
}

# The state that must stay the same after the update, one line per thing; no passwords and no contents. $1: the
# state before, when this one is compared with it (the sites' codes to expect).
state() {
    # In order of name: service -e follows rcorder, which changes when a package is added. Not the panel itself.
    # daemoxcp_php_jails is new in the version of 12/2026, so the state before cannot have it: jails_state looks at the
    # jails themselves.
    for s in $(enabled_local | grep -vxF -e "$SVC" -e daemoxcp_php_jails | sort); do
        printf 'service %s: %s\n' "$s" "$(timeout -f 30 service "$s" status >/dev/null 2>&1 && echo up || echo DOWN)"
    done
    printf 'mysqld: %s\n' "$(pgrep -qj none -x mysqld && echo up || echo DOWN)"
    # The MySQL ports: 33060 (X protocol) and the address of 3306 may be closed by the panel itself at its first
    # start (MysqlListen, which verifies it and puts it back if it does not work). They count as one line, so that
    # closing them does not look like a fault; that MySQL runs is said by the mysqld line.
    pp=$(panel_port)
    sockstat -46l -P tcp 2>/dev/null | awk -v pp="${pp:-none}" 'NR > 1 {a = $6; if (a ~ /:33060$/) next;
        if (a ~ /:3306$/) a = "MySQL 3306"; n = split($6, b, ":"); if (b[n] == pp) a = "panel " pp;
        print "listening port: " a}' | sort -u
    command -v nginx >/dev/null 2>&1 \
        && printf 'nginx -t: %s\n' "$(timeout -f 30 nginx -t >/dev/null 2>&1 && echo ok || echo ERROR)"
    command -v php-fpm >/dev/null 2>&1 \
        && printf 'php-fpm -t: %s\n' "$(timeout -f 30 php-fpm -t >/dev/null 2>&1 && echo ok || echo ERROR)"
    command -v fail2ban-client >/dev/null 2>&1 \
        && printf 'fail2ban: %s\n' \
            "$(timeout -f 20 fail2ban-client ping >/dev/null 2>&1 && echo answers || echo NOT ANSWERING)"
    printf 'panel /health on its port: %s\n' \
        "$(http_code https 127.0.0.1 "${pp:-0}" /health)"
    jails_state
    sites_state "${1:-}"
    return 0
}

# The locked packages, one per line. Compared on their own: at startup the panel may lock more of the hosting
# packages (applyLockPolicy) and unlocks none, so the list can grow; the ones from before must all stay.
locked() {
    timeout -f 60 pkg query -e '%k = 1' '%n' 2>/dev/null | sort
}

# The comparison with the snapshot: the state the same, and no locked package lost.
compare() {
    ( state "$WORK/state-before.txt" ) > "$WORK/state-after-$1.txt" 2>&1
    ( locked ) > "$WORK/locked-after-$1.txt"
    if ! diff -u "$WORK/state-before.txt" "$WORK/state-after-$1.txt" > "$WORK/state-diff-$1.txt"; then
        cat "$WORK/state-diff-$1.txt"
        fail "the state changed from the snapshot: $(grep -E '^[-+][^-+]' "$WORK/state-diff-$1.txt" | head -3 \
            | tr '\n' ' ')"
    fi
    comm -23 "$WORK/locked-before.txt" "$WORK/locked-after-$1.txt" > "$WORK/locked-lost-$1.txt"
    if [ -s "$WORK/locked-lost-$1.txt" ]; then
        cat "$WORK/locked-lost-$1.txt"
        fail "these packages were locked and are not any more: $(tr '\n' ' ' < "$WORK/locked-lost-$1.txt")"
    fi
    comm -13 "$WORK/locked-before.txt" "$WORK/locked-after-$1.txt" > "$WORK/locked-new-$1.txt"
    [ -s "$WORK/locked-new-$1.txt" ] && say "Newly locked: $(tr '\n' ' ' < "$WORK/locked-new-$1.txt")"
    return 0
}

# ------------------------------------------------------------------------------------------------------------------
# The PHP jails, for the full way back
# ------------------------------------------------------------------------------------------------------------------

# A jail's FreeBSD, read from its /bin/freebsd-version (the line freebsd-version -u prints) and never run: a file of
# the jail's, run by root on the host, would be the jail's root's code. "unknown" when it cannot be read.
jail_userland() {
    f=$1/bin/freebsd-version
    v=
    [ -n "$1" ] && [ -f "$f" ] && [ ! -L "$f" ] \
        && v=$(sed -n 's/^USERLAND_VERSION="\([^"]*\)"$/\1/p' "$f" 2>/dev/null | head -1)
    if printf '%s' "$v" | grep -Eqx '[0-9]{1,3}\.[0-9]{1,3}-[A-Z0-9]{1,16}(-p[0-9]{1,4})?'; then echo "$v"
    else echo unknown; fi
}

# The panel's PHP jails, one line each, sorted: its configuration there or not, its dataset and the dataset's guid
# (new when the jail was removed and made again), its FreeBSD, and its newest update snapshot (JailUpdates takes one
# before every update of the jail). The jails are not snapshotted by a panel update (ONE-CLICK-UPDATE.md, decision 7):
# the update does not change them, and a snapshot of this program's would be destroyed by a jail's own way back
# (zfs rollback -r) and listed among the jail's updates.
jails_list() {
    root_ds=$(mount -p | awk '$2 == "/" {print $1}')
    pool=${root_ds%%/*}
    [ -n "$pool" ] || return 0
    {
        for c in "$JAILS_CONF"/daemoxcp_php*.conf; do
            [ -f "$c" ] || continue
            n=${c##*/}; echo "${n%.conf}"
        done
        timeout -f 60 zfs list -H -o name -d 1 "$pool/daemoxcp_php" 2>/dev/null \
            | awk -v p="$pool/daemoxcp_php/" 'index($0, p) == 1 {print "daemoxcp_" substr($0, length(p) + 1)}'
    } | grep -Ex 'daemoxcp_php[0-9]{2,3}' | sort -u | while read -r n; do
        ds=$pool/daemoxcp_php/${n#daemoxcp_}
        conf=no
        [ -f "$JAILS_CONF/$n.conf" ] && conf=yes
        guid=$(timeout -f 60 zfs get -H -o value guid "$ds" 2>/dev/null)
        mp=$(timeout -f 60 zfs get -H -o value mountpoint "$ds" 2>/dev/null)
        snap=$(timeout -f 60 zfs list -H -t snapshot -o name -s creation -d 1 "$ds" 2>/dev/null \
            | grep -E '@before-update-[0-9]{8}T[0-9]{6}Z$' | tail -1)
        printf 'jail %s configuration %s dataset %s guid %s freebsd %s newest-update-snapshot %s\n' "$n" "$conf" \
            "$ds" "${guid:-none}" "$(jail_userland "$mp")" "${snap#*@}"
    done
}

# What changed between two lists of jails_list ($1 before, $2 now), in words; nothing when they are the same.
jails_changes() {
    awk 'FNR == NR {b[$2] = $0; next} {n[$2] = $0}
        END {
            for (k in b) if (!(k in n)) print "removed since the update: " k
            for (k in n) if (!(k in b)) print "made since the update: " k
            for (k in b) if ((k in n) && b[k] != n[k]) print "changed since the update (updated, or made again): " k
        }' "$1" "$2" | sort
}

# Before the full way back changes anything: the jails of now must be the jails of the update. Their configuration
# (/etc/jail.conf.d, their service) is in the boot environment, their datasets are not: after going back, a jail made
# since would have a dataset and no configuration, one removed since a configuration and no dataset, one updated
# since a FreeBSD newer than the system's of before, which blocks its updates (a jail's may not be newer than the
# host's, PhpJails). So any change stops here, and is named. Unchanged jails cannot be newer than the system of
# before: when the update ran, that system was the host, and no jail is ever newer than its host.
jails_check() {
    if [ ! -f "$WORK/jails-before.txt" ]; then
        say "WARNING: $WORK has no list of the PHP jails (made by upgrade-panel.sh before this program): the jails"
        say "  are not compared. If one was made, removed or updated since the update, do not go back this way."
        return 0
    fi
    ( jails_list ) > "$WORK/jails-now-$STAMP.txt"
    ( jails_changes "$WORK/jails-before.txt" "$WORK/jails-now-$STAMP.txt" ) > "$WORK/jails-changed-$STAMP.txt"
    if [ -s "$WORK/jails-changed-$STAMP.txt" ]; then
        cat "$WORK/jails-changed-$STAMP.txt"
        fail "the PHP jails changed since the update ($(tr '\n' ';' < "$WORK/jails-changed-$STAMP.txt")): their"\
" configuration is in the boot environment, their datasets are not, and the two would no longer match. Nothing"\
" was changed"
    fi
    say "The PHP jails are the same as at the update ($(wc -l < "$WORK/jails-now-$STAMP.txt" | tr -d ' '))."
}

# ------------------------------------------------------------------------------------------------------------------
# MySQL's data, for the full way back: copied by mysql, never by root
# ------------------------------------------------------------------------------------------------------------------

# The sites of FreeBSD Web Panel and its shared client certificate (MYSQL-ACCOUNT-CERTS.md 3.6). FreeBSD Web Panel left
# one client certificate in configurations_files/mysql/ssl/client/, readable by every user of the machine, its sites
# read it there, and it recorded no site for its MySQL accounts. The new panel revokes it at its first start and binds
# each account a site uses to the site's own certificate, mysql_tls/<user>.pem in the site's folder. So the new jar
# checks the sites first, read only, before anything changes (SitesBeforeUpdate): each site that names the shared
# certificate must name its own as well. It then writes which site uses which account; the first start gives each
# account of before its site from that file, which waits in the data folder of before (the first start renames it with
# what is in it). A site not ready, or a check that does not finish: nothing changes.
SITES_FLAG=--sites-before-update
SITES_HANDOFF=mysql-sites-before.txt
# What the move costs the sites, said before it (check and upgrade): the first start keeps MySQL on this machine
# without the X protocol and without SQL reading or writing files, as DaemoxCP Web installs it (MysqlListen), and
# those settings are read only when MySQL starts. Measured on the rehearsal's copy, 20/12/2026: 11 s.
MYSQL_RESTART_SAID="At its first start the panel restarts MySQL once if MySQL listens beyond this machine, has its X"\
" protocol on or lets SQL read and write files (tools/upgrade/README.md, \"From FreeBSD Web Panel\"): for those"\
" seconds, about ten on a test copy, the sites and every other MySQL client cannot reach their databases."
sites_before() {
    STEP=checks
    java=$(rc_setting java)
    [ -n "$java" ] && [ -x "$java" ] || java=$(command -v java)
    [ -n "$java" ] || fail "no java to run the new jar's check of the sites"
    : > "$WORK/sites-before.txt" && chmod 600 "$WORK/sites-before.txt" || fail "cannot write $WORK/sites-before.txt"
    mkdir -m 700 "$WORK/sites-before-tmp" || fail "cannot create $WORK/sites-before-tmp"
    # AFTER_ARGS unquoted: its names were checked at the command line, letters, digits, dot, dash and underscore only.
    # shellcheck disable=SC2086
    timeout -f 1500 "$java" -Djava.io.tmpdir="$WORK/sites-before-tmp" -jar "$NEW_JAR" "$SITES_FLAG" "$PANEL_DIR" \
        "$WORK/sites-before.txt" $AFTER_ARGS > "$WORK/sites-before-said.txt" 2>&1
    r=$?
    rm -rf "$WORK/sites-before-tmp"
    cat "$WORK/sites-before-said.txt"
    case $r in
        0) return 0 ;;
        3) fail "what is NOT READY above would stop reaching MySQL after the update: change it first. Nothing has changed" ;;
        *) fail "the new jar's check of the sites did not finish (exit $r, $WORK/sites-before-said.txt). Nothing"\
" has changed" ;;
    esac
}

# What the check of the sites found, for the first start, in the data folder of before ($1): one left by an earlier try
# goes first, so that only this one's is read.
sites_handoff() {
    rm -f "$1/$SITES_HANDOFF" || return 1
    [ -s "$WORK/sites-before.txt" ] || return 0
    install -S -o root -g wheel -m 600 "$WORK/sites-before.txt" "$1/$SITES_HANDOFF" || return 1
}

# MySQL's data folder as root reads it, without following any link (MysqlDataCopy.survey): "skipped PATH" for an
# entry at the top that is not mysql's (left out of the copy, and said), "foreign PATH" for one deeper inside a
# folder of mysql's (mysql could not copy it: the way back stops before anything is touched).
mysql_survey() {
    timeout -f 1800 find "$1" -mindepth 1 \
        \( -depth 1 \( ! -user mysql -o ! -group mysql \) -prune -exec echo skipped {} \; \) \
        -o \( ! -user mysql -o ! -group mysql \) -exec echo foreign {} \;
}

# A folder ($1, which must not exist) made by root for mysql with the mode $2, inside a folder of root's: nobody but
# root can put anything in its place before mysql writes in it.
mysql_folder() {
    mkdir -m 700 "$1" && chown mysql:mysql "$1" && chmod "$2" "$1"
}

# The top entries of $1 that are mysql's, copied into $2 by mysql itself (MysqlDataCopy.copy, #283), never by root:
# mysql owns every entry of its data folder and can put there a link to any file; copied as mysql, a link stays a
# link and a file mysql cannot read stops the copy, instead of root reading it for mysql. chroot(8) with root /, the
# user mysql and only its group: no shell, no PAM, the values as arguments. find says nothing and exits 0 when a cp
# fails, so anything written counts as a failure. Sets MYSQL_ERROR.
mysql_copy() {
    MYSQL_ERROR=
    out=$(timeout -f 7200 /usr/sbin/chroot -u mysql -g mysql -G mysql / \
        /usr/bin/find "$1" -mindepth 1 -maxdepth 1 -user mysql -group mysql -exec /bin/cp -Rp {} "$2/" \; 2>&1)
    s=$?
    [ $s -eq 0 ] && [ -z "$out" ] && return 0
    MYSQL_ERROR="exit $s: $(printf '%s' "$out" | head -3 | tr '\n' ' ')"
    return 1
}

mysql_back_up() { timeout -f 300 service mysql-server onestart >/dev/null 2>&1; }

# The room left in a pool, in KiB; nothing when zfs does not say (a shell's arithmetic on nothing would end it).
free_kb() {
    b=$(timeout -f 60 zfs get -Hp -o value available "$1" 2>/dev/null)
    case $b in ''|*[!0-9]*) return 0 ;; esac
    echo $((b / 1024))
}

# The same MySQL on both sides: data written by a newer MySQL (an upgrade of MySQL after the panel's) does not start
# with the older one of the boot environment from before, wherever the data lives.
mysql_same() {
    now_mysql=$(timeout -f 60 pkg query '%n %v' 2>/dev/null | grep -E '^mysql[0-9]+-server ')
    then_mysql=$(timeout -f 60 pkg -r "$MNT" query '%n %v' 2>/dev/null | grep -E '^mysql[0-9]+-server ')
    [ "$now_mysql" = "$then_mysql" ] && return 0
    umount_be
    fail "MySQL is \"$now_mysql\" now and \"$then_mysql\" in $BE: its data cannot go back with it. Nothing was changed"
}

# MySQL's data of now into the mounted boot environment from before, when the data is inside the boot environment
# (the default /var/db/mysql): the sites lose nothing they wrote since (ONE-CLICK-UPDATE.md, decision 8). The data of
# the update's moment stays beside it, <datadir>.before-rollback-<update> (ServiceDataFolders keeps that name closed
# to the other users). MySQL is stopped for the copy and stays stopped until the restart, so that nothing is written
# that the copy would miss. Until bectl activate nothing has changed: any failure puts MySQL back up.
mysql_carry() {
    [ "$MYSQL_IN_BE" = yes ] && [ -d "$DATADIR" ] || return 0
    [ ! -L "$DATADIR" ] && [ "$(stat -f %Su "$DATADIR")" = mysql ] \
        || { umount_be; fail "$DATADIR is not a folder of mysql's: nothing was changed"; }
    # The room for the copy: the boot environment shares the pool, and the copy is new blocks.
    need_kb=$(du -sk "$DATADIR" | awk '{print $1}')
    pool=$(mount -p | awk '$2 == "/" {print $1}'); pool=${pool%%/*}
    free_kb=$(free_kb "$pool")
    case $free_kb in
        ''|*[!0-9]*) umount_be; fail "cannot read the free room of the pool $pool: nothing was changed" ;;
    esac
    case $need_kb in ''|*[!0-9]*) umount_be; fail "cannot read the size of $DATADIR: nothing was changed" ;; esac
    [ "$free_kb" -gt $((need_kb + MIN_FREE_KB)) ] || { umount_be
        fail "MySQL's data is $need_kb KiB and the pool $pool has $free_kb KiB free: not enough for the copy plus"\
" 1 GiB. Nothing was changed"; }
    ( mysql_survey "$DATADIR" ) > "$WORK/mysql-survey-$STAMP.txt" 2>&1 \
        || { umount_be; fail "cannot read $DATADIR (find): nothing was changed"; }
    if grep -q '^foreign ' "$WORK/mysql-survey-$STAMP.txt"; then
        umount_be
        fail "inside $DATADIR, entries that are not mysql's: $(sed -n 's/^foreign //p' "$WORK/mysql-survey-$STAMP.txt" \
            | head -5 | tr '\n' ' ')- mysql cannot copy them. Nothing was changed"
    fi
    skipped=$(sed -n 's/^skipped //p' "$WORK/mysql-survey-$STAMP.txt" | head -5 | tr '\n' ' ')
    [ -n "$skipped" ] && say "Left out of the copy, not mysql's: $skipped"
    if timeout -f 60 service mysql-server onestatus >/dev/null 2>&1; then
        timeout -f 600 service mysql-server onestop >/dev/null 2>&1 \
            || { umount_be; mysql_back_up; fail "MySQL does not stop: nothing was changed"; }
    fi
    aside=$MNT$DATADIR.before-rollback-$upgraded
    parent=$MNT${DATADIR%/*}
    if [ -L "$parent" ] || [ ! -d "$parent" ] || [ "$(stat -f %Su "$parent")" != root ]; then
        umount_be; mysql_back_up
        fail "${DATADIR%/*} in the boot environment is not a folder of root's: nothing was changed"
    fi
    if [ -e "$aside" ] || [ -L "$aside" ]; then
        umount_be; mysql_back_up
        fail "${aside#"$MNT"} is already in the boot environment (a way back from this update was begun before):"\
" look at it, and remove it, before going back again. Nothing was changed"
    fi
    if [ -e "$MNT$DATADIR" ] || [ -L "$MNT$DATADIR" ]; then
        NEW_DATABASES=$(cd "$DATADIR" && for d in *; do [ -d "$d" ] && [ ! -e "$MNT$DATADIR/$d" ] && echo "$d"; done)
        mv "$MNT$DATADIR" "$aside" || { umount_be; mysql_back_up
            fail "cannot set aside MySQL's data in the boot environment: nothing was activated"; }
    fi
    if ! mysql_folder "$MNT$DATADIR" "$(stat -f %Lp "$DATADIR")" || ! mysql_copy "$DATADIR" "$MNT$DATADIR"; then
        # Put back as it was: the boot environment is not activated, so this only matters to a later attempt.
        rm -rf "$MNT$DATADIR" || say "WARNING: cannot remove the half copy ${MNT}$DATADIR"
        if [ -e "$aside" ]; then
            mv "$aside" "$MNT$DATADIR" || say "WARNING: MySQL's data of the update stays as ${aside#"$MNT"} in $BE"
        fi
        umount_be; mysql_back_up
        fail "copying MySQL's data into the boot environment failed (${MYSQL_ERROR:-the folder for mysql}):"\
" nothing was activated"
    fi
    say "MySQL's data of now copied by mysql into the boot environment from before (the data of the update:"\
" $DATADIR.before-rollback-$upgraded)"
}

# ------------------------------------------------------------------------------------------------------------------
# status, check, install
# ------------------------------------------------------------------------------------------------------------------

if [ "$COMMAND" = status ]; then
    [ -f "$STATUS_FILE" ] || { say "No update from this program yet."; exit 0; }
    state=$(sed -n 's/^state=//p' "$STATUS_FILE")
    pid=$(sed -n 's/^pid=//p' "$STATUS_FILE")
    if [ "$state" = running ] && ! { [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; }; then
        say "state=interrupted (it said running, and its process $pid is gone)"
    fi
    cat "$STATUS_FILE"
    exit 0
fi

[ "$(id -u)" = 0 ] || { say "STOPPED: it must be run as root"; exit 1; }
[ "$(uname -s)" = FreeBSD ] || { say "STOPPED: this is not FreeBSD"; exit 1; }

if [ "$COMMAND" = check ]; then
    JAR=$(rc_setting jar)
    if [ "$OLD_NAMES" = yes ] && [ -n "$JAR" ] && [ -f "$JAR" ]; then
        say "running: the panel of before, $(old_label "$JAR") ($JAR, service $SVC): upgrade gives it DaemoxCP Web's"\
" names at its first start"
    elif [ -n "$JAR" ] && [ -f "$JAR" ]; then
        FROM=$(jar_value "$JAR" version)
        say "running: $FROM (build $(jar_value "$JAR" build), $JAR)"
    else
        say "no panel installed as a service here"
    fi
    read_manifest
    say "release: $TARGET (build $(manifest build), commit $(manifest commit)), signature valid"
    take_jar
    say "jar: $JAR_NAME with the signed fingerprint, version $TARGET inside"
    # The panel of before: the sites that read its shared certificate, as upgrade checks them before it changes anything.
    if [ "$OLD_NAMES" = yes ]; then
        PANEL_DIR=$(rc_setting dir)
        [ -n "$PANEL_DIR" ] && [ -d "$PANEL_DIR" ] || fail "the panel folder ($PANEL_DIR) is not there"
        CHECK_TMP=$(mktemp -d /var/tmp/daemoxcp-web-check.XXXXXX) || fail "cannot create a folder in /var/tmp"
        WORK=$CHECK_TMP
        sites_before
        WORK=
        say "$MYSQL_RESTART_SAID"
    fi
    if [ -n "$FROM" ] && valid_version "$FROM" && ! newer "$TARGET" "$FROM"; then
        say "nothing newer to install"; exit 3
    fi
    say "to install it: daemoxcp-web-update upgrade --source $SOURCE${WANTED:+ --version $WANTED}$AFTER_ARGS"
    exit 0
fi

if [ "$COMMAND" = install ]; then
    DEST=/home/panel
    # The panel of before (FreeBSD Web Panel): a second panel beside it would start its renaming under the running one.
    [ "$OLD_NAMES" = yes ] && fail "the panel of before (FreeBSD Web Panel, service $OLD_SVC) is installed here:"\
" daemoxcp-web-update upgrade moves it to DaemoxCP Web"
    for f in "$DEST/$OLD_JAR"*.jar; do
        [ -e "$f" ] && fail "the panel of before (FreeBSD Web Panel) is in $DEST ($f): daemoxcp-web-update upgrade"\
" moves it to DaemoxCP Web, once it runs as a service"
    done
    [ -e "$DEST/$JAR_NAME" ] && fail "a panel is already in $DEST: to update it, daemoxcp-web-update upgrade"
    [ -f "$RC" ] && fail "the panel is already installed as a service: daemoxcp-web-update upgrade"
    read_manifest
    take_jar
    install -d -o root -g wheel -m 755 "$DEST" || fail "cannot create $DEST"
    install -o root -g wheel -m 644 "$NEW_JAR" "$DEST/$JAR_NAME" || fail "cannot write $DEST/$JAR_NAME"
    [ "$(sha256 -q "$DEST/$JAR_NAME")" = "$EXPECTED" ] || fail "the jar written in $DEST is not the one checked"
    install_self
    # The sites will live in this folder: on the root dataset an update would refuse to start, because its full way
    # back would take them back too.
    root_ds=$(mount -p | awk '$2 == "/" {print $1}')
    [ "$(dataset_of "$DEST")" = "$root_ds" ] && say "WARNING: $DEST is on the root dataset ($root_ds), inside the boot"\
" environment: the panel's updates refuse to run there. Give it a dataset of its own before the first site."
    say "DONE: DaemoxCP Web $TARGET (build $(manifest build)) in $DEST/$JAR_NAME, signature valid."
    say "Next, the terminal menu (README): cd $DEST && java -jar $JAR_NAME"
    exit 0
fi

# ------------------------------------------------------------------------------------------------------------------
# The full way back (until 1.0 tools/upgrade/rollback-panel.sh)
# ------------------------------------------------------------------------------------------------------------------

# The boot environment from before, the panel's data and jar as they were, and the customers' data as it is NOW. It
# does not restart: it says to, so that whoever runs it chooses the moment.
#   - goes back to the update's moment: the system (packages, configurations, users, crontabs, /var/db with the
#     panel's logs and acme's state), the panel's own data and its jar;
#   - does not go back: the sites' files (outside the boot environment, upgrade refuses otherwise), the PHP jails'
#     datasets (outside it: the jails must be the same as at the update, jails_check), and the sites' databases:
#     inside the boot environment MySQL's data of now is carried into the one from before (mysql_carry).
# What the PANEL recorded after the update goes back: a virtual host added since is no longer served (its files are
# still there), a database created since stays in MySQL but the panel no longer lists it. Both are said. MySQL's users
# and rights stay as the update left them, being in its data; said too.
full_back() {
    upgraded=${WORK##*/}; upgraded=${upgraded#"$WORK_PREFIX"}; upgraded=${upgraded#panel-upgrade-}
    [ -n "$BE" ] || fail "$WORK/summary.txt does not give the boot environment"
    jails_check
    timeout -f 60 bectl list -H 2>/dev/null | awk '{print $1}' | grep -qxF "$BE" \
        || fail "the boot environment $BE is no longer there: nothing was changed"
    active=$(timeout -f 60 bectl list -H 2>/dev/null | awk '$2 ~ /N/ {print $1}' | head -1)
    say "Going back to before the update $upgraded, with the boot environment $BE"
    added=$(new_vhosts)
    NEW_DATABASES=
    stop_panel || fail "the panel does not stop within $STOP_TIMEOUT s: nothing was changed"
    STOPPED=yes
    MNT=$(mktemp -d /var/tmp/daemoxcp-web-rollback.XXXXXX) || fail "cannot create a folder in /var/tmp"
    # Passable for mysql, which writes into the mounted boot environment (the mount's own root then covers it).
    chmod 711 "$MNT" || fail "cannot prepare $MNT"
    if ! timeout -f 300 bectl mount "$BE" "$MNT" >> "$(svc_log)" 2>&1; then
        rmdir "$MNT" 2>/dev/null; fail "bectl mount $BE failed: nothing was changed"
    fi
    MOUNTED=$BE
    mysql_same
    mysql_carry
    mysql_crl_in_be
    umount_be || { mysql_back_up; fail "bectl umount $BE failed: nothing was activated"; }
    timeout -f 300 bectl activate "$BE" >> "$(svc_log)" 2>&1 \
        || { mysql_back_up; fail "bectl activate $BE failed: nothing was activated"; }
    # From here the system of before waits for the restart: the panel is not started again on top of it.
    STOPPED=no
    say "Boot environment at the next start: $BE (to cancel before the restart: bectl activate ${active:-?})"
    if ! back_data after-update; then
        say "$BACK_ERROR"
        fail "the panel's data and jar from before were not put back, and $BE is already activated: put them"\
" back by hand from $WORK, or cancel with bectl activate ${active:-?}"
    fi
    say "The panel's data and jar as they were; the data from after: $BACK_ASIDE"
    # The panel of before: its names come back with the boot environment (rc.d, rc.conf and /var/db are in it), not
    # the jar's new name, in the panel folder.
    if [ "$OLD_NAMES" = yes ]; then
        n=$PANEL_DIR/$JAR_NAME
        if [ "$n" != "$JAR" ] && [ -f "$n" ] && [ ! -L "$n" ]; then rm -f "$n"; fi
    fi
    # The sites' folders are outside the boot environment: their PHP of before (www) is given their certificates now.
    sites_tls_for_www
    say ""
    if [ -n "$added" ]; then
        say "Sites added after the update, no longer served after the restart (their files are still there):"
        printf '%s\n' "$added" | sed 's/\.conf$//; s/^/  /'
        say "  add them again from the panel."
    fi
    if [ -n "$NEW_DATABASES" ]; then
        say "Databases created after the update: they are still in MySQL, but the panel no longer lists them:"
        printf '%s\n' "$NEW_DATABASES" | sed 's/^/  /'
    fi
    # MySQL's users are in its data, which stays (measured on the rehearsal of the move from FreeBSD Web Panel,
    # 19/12/2026: the connector of before, back with Kafka's data, logged in with a site's user without its rights).
    say "MySQL's users and their rights stay as they are now, with its data: what the new panel changed in"\
" them stays."
    [ "$OLD_NAMES" = yes ] && say "  A connector that logged in with a site's user before the update does not"\
" run after the restart (that user no longer has the replication rights): delete it and make it again on"\
" the Kafka page."
    [ "$MYSQL_IN_BE" = yes ] && say "MySQL stays stopped until the restart: the sites cannot reach their databases."
    say "Ready. At the restart $BE starts with the panel from before: shutdown -r now"
}

# ------------------------------------------------------------------------------------------------------------------
# rollback
# ------------------------------------------------------------------------------------------------------------------

# Does that folder hold everything an update is gone back from with? The jar is copied last, before anything changes.
whole_folder() {
    [ -d "$1" ] && [ -f "$1/summary.txt" ] && [ -f "$1/panel-data.tar" ] && [ -f "$1/previous.jar" ]
}

# The newest folder beside that one, older than it, to go back with; nothing if there is none.
whole_before() {
    ls -1d "${1%/*}/$WORK_PREFIX"* 2>/dev/null | grep -E "/$WORK_PREFIX[0-9]{4}-[0-9]{2}-[0-9]{2}-[0-9]{6}\$" | sort -r \
        | while read -r f; do
            [ "$(printf '%s\n%s\n' "$f" "$1" | sort | head -1)" = "$f" ] && [ "$f" != "$1" ] && [ ! -L "$f" ] && whole_folder "$f" \
                && { printf '%s' "$f"; break; }
        done
}

if [ "$COMMAND" = rollback ]; then
    STEP=rollback
    NAMED=yes
    if [ -z "$FOLDER" ]; then
        NAMED=no
        FOLDER=$(sed -n 's/^work=//p' "$STATUS_FILE" 2>/dev/null | head -1)
        [ -n "$FOLDER" ] || fail "no update to go back from: name its folder (${WORK_PREFIX}...)"
    fi
    # Named by whoever runs it: nothing is written into it (not even the STOPPED line) until it is an update's.
    folder=${FOLDER%/}
    if [ "$NAMED" = no ] && [ -d "$folder" ] && ! whole_folder "$folder"; then
        # An update cut in the middle, the power for example (23/12/2026): the one before it still has its way back.
        earlier=$(whole_before "$folder")
        # Nothing is done, and the state stays the update's: asked again, it says the same.
        say "STOPPED (rollback): the last update stopped before it changed the panel, or its copies are gone: there is nothing to go back from"\
" ($folder)${earlier:+. To go back from the update before it: daemoxcp-web-update rollback $earlier}"
        exit 1
    fi
    whole_folder "$folder" \
        || fail "$folder is not the folder of an update (summary.txt, panel-data.tar or previous.jar is missing)"
    WORK=$folder
    value() { sed -n "s/^$1: //p" "$WORK/summary.txt" | head -1; }
    PANEL_DIR=$(value "panel folder"); JAR=$(value jar); BE=$(value "boot environment"); OLD_SHA=$(value before)
    PANEL_DATA=$(value "panel data"); DATADIR=$(value "mysql datadir")
    MYSQL_IN_BE=$(value "mysql datadir in the boot environment")
    LOG=$(value "panel log")
    [ -n "$LOG" ] || LOG=$(rc_setting log)
    [ -n "$LOG" ] || LOG=$DATA_DIR/panel.log
    [ -n "$PANEL_DIR" ] && [ -n "$JAR" ] && [ -n "$OLD_SHA" ] && [ -n "$PANEL_DATA" ] \
        || fail "$WORK/summary.txt does not give the panel folder, its data and the jar"
    printf '%s' "$PANEL_DATA" | grep -Eqx '[A-Za-z0-9_ -]+' || fail "$WORK/summary.txt names the panel's data oddly"
    # The work part's folders go back too, even when an older upgrade-panel.sh did not list them: present in the copy
    # they come back as they were, absent from it they are set aside, and the next start makes them from clean.
    for d in work work-config; do
        case " $PANEL_DATA " in *" $d "*) ;; *) PANEL_DATA="$PANEL_DATA $d" ;; esac
    done
    [ -d "$PANEL_DIR" ] && [ ! -L "$PANEL_DIR" ] || fail "the panel folder $PANEL_DIR is not there"
    [ "$(sha256 -q "$WORK/previous.jar")" = "$OLD_SHA" ] \
        || fail "the jar from before ($WORK/previous.jar) is not the one that ran before the update ($OLD_SHA)"
    FROM=$(jar_value "$WORK/previous.jar" version)
    # An update of the panel of before: the way back gives it its names of before too.
    if [ "$(value "names of before")" = "$OLD_SVC" ]; then
        OLD_NAMES=yes
        FROM=$(old_label "$WORK/previous.jar")
        [ -f "$WORK/old-rc-script" ] && [ -f "$WORK/old-rc-vars.txt" ] \
            || fail "$WORK has no copy of the rc script of before: the names of before cannot be given back"
    fi
    TARGET=$FROM
    [ "$(stat -f %d "$PANEL_DIR")" = "$(stat -f %d "$WORK")" ] && SAME_FS=yes
    if [ "$FULL" = yes ]; then
        status running rollback "the full way back to $FROM, with the boot environment $BE"
        full_back
        status rolled_back rollback "the boot environment $BE is the next start: restart the server (shutdown -r now)"
        exit 0
    fi
    status running rollback "back to $FROM, its data and its jar"
    added=$(new_vhosts)
    stop_panel || fail "the panel does not stop within $STOP_TIMEOUT s"
    STOPPED=yes
    if ! back_data after-update; then
        # Half way, nobody starts the panel on top of it: the error says where things are.
        [ "$BACK_UNDONE" = yes ] || STOPPED=no
        fail "$BACK_ERROR"
    fi
    old_names_back || { STOPPED=no; fail "the names of before ($OLD_SVC) could not all be given back"; }
    sites_tls_for_www
    nginx_reload
    boot back start; r=$?
    if [ $r -ne 0 ]; then STOPPED=no; fail "the panel from before did not start: $(boot_failure $r back)"; fi
    status rolled_back rollback "back to $FROM by hand${NGINX_NOTE:+; $NGINX_NOTE}"
    say "DONE: the panel from before ($FROM) runs again; the newer data: $BACK_ASIDE"
    if [ -n "$added" ]; then
        say "Sites made after the update, no longer served (their files are still there): add them again:"
        printf '%s\n' "$added" | sed 's/\.conf$//; s/^/  /'
    fi
    exit 0
fi

# ------------------------------------------------------------------------------------------------------------------
# upgrade: 1. the checks
# ------------------------------------------------------------------------------------------------------------------

[ -f "$RC" ] || fail "the start script $RC is missing: the panel is not installed as a service (a new server: install)"
case $(timeout -f 30 sysrc -n "${SVC}_enable" 2>/dev/null) in
    [Yy][Ee][Ss]) ;;
    *) fail "${SVC}_enable is not YES in rc.conf" ;;
esac
timeout -f 30 service "$SVC" status >/dev/null 2>&1 \
    || fail "the panel is not running: this program starts from a running panel"
JAR=$(rc_setting jar)
PANEL_DIR=$(rc_setting dir)
LOG=$(rc_setting log)
[ -n "$JAR" ] && [ -f "$JAR" ] || fail "the running jar ($JAR, from $RC) is not there"
[ -n "$PANEL_DIR" ] && [ -d "$PANEL_DIR" ] || fail "the panel folder ($PANEL_DIR) is not there"
[ -d "$PANEL_DIR/database" ] || fail "the panel folder ($PANEL_DIR) has no database/: it is not the panel's"
[ -n "$LOG" ] || LOG=$DATA_DIR/panel.log
OLD_SHA=$(sha256 -q "$JAR")
FROM=$(jar_value "$JAR" version)
[ "$OLD_NAMES" = yes ] && FROM=$(old_label "$JAR")

if [ -n "$OWN_JAR" ]; then
    [ -f "$OWN_JAR" ] || fail "the new jar is not there: $OWN_JAR"
    printf '%s' "$OWN_SHA" | grep -Eqx '[0-9a-f]{64}' || fail "the expected fingerprint is not a SHA-256: $OWN_SHA"
    [ "$(sha256 -q "$OWN_JAR")" = "$OWN_SHA" ] \
        || fail "the new jar's fingerprint is $(sha256 -q "$OWN_JAR"), not $OWN_SHA"
    unzip -tq "$OWN_JAR" >/dev/null 2>&1 || fail "the new jar is not an intact archive"
    NEW_JAR=$OWN_JAR
    EXPECTED=$OWN_SHA
    TARGET=$(jar_value "$OWN_JAR" version)
else
    read_manifest
    # The panel of before has no version of DaemoxCP Web's: every release is newer.
    if [ "$OLD_NAMES" != yes ]; then
        valid_version "$FROM" || fail "the running jar does not say its version: update it with --jar and --sha256"
        newer "$TARGET" "$FROM" || fail "the release ($TARGET) is not newer than the running panel ($FROM): nothing to do"
    fi
    take_jar
fi
NEW_SHA=$EXPECTED
STEP=checks
status running checks "from $FROM to $TARGET"
[ "$OLD_SHA" = "$NEW_SHA" ] && fail "this jar is already running ($NEW_SHA)"

command -v bectl >/dev/null 2>&1 || fail "bectl is missing: without a boot environment there is no complete way back"
timeout -f 60 bectl check >/dev/null 2>&1 || fail "bectl check: the system is not on a ZFS boot environment"
timeout -f 60 bectl list -H | awk '{print $1}' | grep -qxF "$BE" && fail "the boot environment $BE already exists"
ROOT_DS=$(mount -p | awk '$2 == "/" {print $1}')
POOL=${ROOT_DS%%/*}
FREE_KB=$(free_kb "$POOL")
case $FREE_KB in ''|*[!0-9]*) fail "cannot read the free room of the pool $POOL (zfs get available)" ;; esac
[ "$FREE_KB" -ge "$MIN_FREE_KB" ] || fail "the pool $POOL has $FREE_KB KiB left, at least $MIN_FREE_KB are needed"
# The sites are in the panel's folder: inside the boot environment a full way back would take them back to this
# moment, and lose what they wrote since.
[ "$(dataset_of "$PANEL_DIR")" != "$ROOT_DS" ] || fail "the panel's folder $PANEL_DIR, with the sites, is inside the"\
" boot environment ($ROOT_DS): going back would lose what the sites wrote after the update"
# Not now: what this program can see by itself (the panel's page says the rest before starting it).
# Root's only, the jails' too: a user's program can have any name.
pkg_over || fail "a pkg is still running: wait for it to finish"
# Not its "updatesready", which only reads: a page of the panel left on the updates asks it.
pgrep -U 0 -lf -- '/usr/sbin/freebsd-update( |$)' 2>/dev/null | grep -qv ' updatesready' \
    && fail "freebsd-update is running (FreeBSD's patches, or a PHP jail's update): wait for it to finish"
# A version jump at work, or waiting for its restart or its packages: a boot environment made now would hold a system half way
# between two versions. (The state file of before 24/11/2026, under its old name, is not read: any round since
# writes the new one.)
HALF_WAY='"phase"[[:space:]]*:[[:space:]]*"(installing|awaiting-reboot|needs-rebuild|too-many-rounds)"'
if [ -f "$JUMP_STATE" ] && [ ! -L "$JUMP_STATE" ] && grep -Eq "$HALF_WAY" "$JUMP_STATE"; then
    fail "a FreeBSD version jump is half done ($JUMP_STATE): finish it from the Updates page first"
fi
# Root reads work/, daemoxcp_work's folder, to copy it, and writes it back on a way back. tar stores a symbolic
# link as a link and never follows it, and extracts with bsdtar's defaults (no "..", no absolute name, nothing through
# a link), into a place where the folder was moved away first. What is left is a hard link that daemoxcp_work gave
# to a file of someone else's: its content would go into the copy and come back as a file in its folder.
# HardLinks forbids making one since 28/11/2026 (hardlink_check_uid); one made before stops the update here.
if [ -d "$PANEL_DIR/work" ] && [ ! -L "$PANEL_DIR/work" ]; then
    links=$(timeout -f 300 find "$PANEL_DIR/work" -xdev -type f -links +1 ! -user "$WORK_USER" 2>/dev/null | head -3)
    [ -z "$links" ] || fail "in $PANEL_DIR/work, files of another user with a second name: $(printf '%s' "$links" \
        | tr '\n' ' ')- remove those names first"
fi

# MySQL's data: inside the boot environment (the default /var/db/mysql) the full way back copies it into the boot
# environment from before, so the sites' databases lose nothing.
DATADIR=$(timeout -f 30 sysrc -n mysql_dbdir 2>/dev/null)
[ -n "$DATADIR" ] || DATADIR=/var/db/mysql
MYSQL_IN_BE=no
[ -d "$DATADIR" ] && [ "$(dataset_of "$DATADIR")" = "$ROOT_DS" ] && MYSQL_IN_BE=yes

# The folder of the update next to the panel's: outside the boot environment, as the panel's folder must be.
WORK=${PANEL_DIR%/*}/$WORK_PREFIX$STAMP
mkdir -m 700 "$WORK" || fail "cannot create $WORK"
[ "$(stat -f %d "$PANEL_DIR")" = "$(stat -f %d "$WORK")" ] && SAME_FS=yes
(
    say "daemoxcp-web update $STAMP (UTC)"
    say "jar: $JAR"
    say "before: $OLD_SHA"
    say "new: $NEW_SHA"
    say "version before: $FROM"
    say "version new: $TARGET"
    say "boot environment: $BE"
    say "panel folder: $PANEL_DIR"
    say "panel data: $PANEL_DATA"
    say "mysql datadir: $DATADIR"
    say "mysql datadir in the boot environment: $MYSQL_IN_BE"
    say "panel log: $LOG"
    say "names of before: $([ "$OLD_NAMES" = yes ] && echo "$OLD_SVC" || echo none)"
) > "$WORK/summary.txt" || fail "cannot write $WORK/summary.txt"
: > "$WORK/said-before.txt"
( for before in "$LOG" "$WEB_LOG" "$WORK_LOG"; do [ ! -f "$before" ] || said_before "$before"; done ) > "$WORK/said-before.txt"
say "Panel update from $FROM to $TARGET: everything I see goes into $WORK"
# Still before anything changes: the sites of the panel of before and its shared certificate (sites_before).
if [ "$OLD_NAMES" = yes ]; then
    sites_before
    say "$MYSQL_RESTART_SAID"
fi

# ------------------------------------------------------------------------------------------------------------------
# 2. the snapshot
# ------------------------------------------------------------------------------------------------------------------

# A server just switched on: rc starts the services one after the other (clamd alone takes over a minute), and one not
# running yet is not down. rc is the /etc/rc that init started, the leader of its session (an "s" in the state): what a
# script of its leaves in the background keeps the same command and leads nothing. ps's lines on the standard input.
rc_at_work() {
    grep -Eq '^ *0 +root +1 +[A-Za-z][^ ]*s[^ ]* .* /etc/rc autoboot$'
}

wait_for_services() {
    ps -axww -o jid= -o user= -o ppid= -o stat= -o command= | rc_at_work || return 0
    say "The server is still starting its services: I wait for them, fifteen minutes at most"
    status running snapshot "the server is still starting its services"
    i=0
    while [ $i -lt 450 ] && ps -axww -o jid= -o user= -o ppid= -o stat= -o command= | rc_at_work; do sleep 2; i=$((i + 1)); done
}

STEP=snapshot
wait_for_services
status running snapshot "the state before"
# In subshells, like every function whose output goes to a file: the shell handles a signal (Ctrl-C, kill) once the
# command it waits for ends, and inside a function called with "> file" its own output would still be the file, so
# the way out ("STOPPED ...") would be written into the snapshot instead of where it is read (DaemoxCP Mail,
# 16/12/2026).
( state "" ) > "$WORK/state-before.txt" 2>&1
( locked ) > "$WORK/locked-before.txt"
( jails_list ) > "$WORK/jails-before.txt"
grep -E ': (DOWN|ERROR|NOT ANSWERING)$|^panel /health on its port: [^2]|^site .*: 000$' "$WORK/state-before.txt" \
    > "$WORK/already-wrong.txt"
if [ -s "$WORK/already-wrong.txt" ]; then
    cat "$WORK/already-wrong.txt"
    fail "something is already wrong before the update: $(head -3 "$WORK/already-wrong.txt" | tr '\n' ' ')"
fi
say "Snapshot: $(wc -l < "$WORK/state-before.txt" | tr -d ' ') lines, all fine;"\
" $(wc -l < "$WORK/locked-before.txt" | tr -d ' ') locked packages; $(wc -l < "$WORK/jails-before.txt" | tr -d ' ')"\
" PHP jails"

# ------------------------------------------------------------------------------------------------------------------
# 3. panel stopped, boot environment, copies
# ------------------------------------------------------------------------------------------------------------------

STEP=stop
status running stop "the panel stops, with its parts; the sites stay up"
STOPPED=yes
stop_panel || fail "the panel did not stop within $STOP_TIMEOUT s"

STEP=boot_environment
status running boot_environment "$BE"
timeout -f 600 bectl create "$BE" >> "$WORK/service.txt" 2>&1 || fail "bectl create $BE failed"
BE_MADE=$BE
say "Boot environment: $BE"

STEP=copy
status running copy "the panel's own data and its jar"
present=
for d in $PANEL_DATA; do { [ -e "$PANEL_DIR/$d" ] || [ -L "$PANEL_DIR/$d" ]; } && present="$present $d"; done
# shellcheck disable=SC2086
timeout -f 3600 tar -cpf "$WORK/panel-data.tar" -C "$PANEL_DIR" $present 2>> "$WORK/service.txt" \
    || fail "the copy of the panel's data failed"
# On the disk before the new one takes its place: a copy just made is empty after a power cut.
cp -p "$JAR" "$WORK/previous.jar" && fsync "$WORK/previous.jar" || fail "the copy of $JAR failed"
[ "$(sha256 -q "$WORK/previous.jar")" = "$OLD_SHA" ] || fail "the copy of $JAR is not the running jar"
# The panel of before: its rc script and its rc.conf variables, which its first start renames, for a way back.
if [ "$OLD_NAMES" = yes ]; then
    cp -p "$RC" "$WORK/old-rc-script" || fail "the copy of $RC failed"
    for v in enable dir java jar opts log; do
        val=$(timeout -f 30 sysrc -n "${OLD_SVC}_$v" 2>/dev/null)
        [ -n "$val" ] && printf '%s %s\n' "$v" "$val"
    done > "$WORK/old-rc-vars.txt"
    grep -q '^enable ' "$WORK/old-rc-vars.txt" || fail "${OLD_SVC}_enable cannot be read back: nothing changed"
fi
ls -1 "$PANEL_DIR/configurations_files/vhosts" 2>/dev/null | grep '\.conf$' > "$WORK/vhosts-before.txt"
[ -f "$SITE_BANS" ] || : > "$WORK/no-site-bans"
if [ "$OLD_NAMES" = yes ]; then
    sites_handoff "$OLD_DATA" || fail "cannot write $OLD_DATA/$SITES_HANDOFF, for the accounts' sites at the first start"
fi
say "Copy of the panel's data ($present ) and of its jar: $WORK"

# ------------------------------------------------------------------------------------------------------------------
# 4. the new jar and the first start
# ------------------------------------------------------------------------------------------------------------------

STEP=swap
status running swap "$TARGET in place of $FROM"
cp "$NEW_JAR" "$JAR.new" && [ "$(sha256 -q "$JAR.new")" = "$NEW_SHA" ] \
    || { rm -f "$JAR.new"; fail "the copy of the new jar does not match"; }
chown "$(stat -f %Su:%Sg "$JAR")" "$JAR.new" && chmod "$(stat -f %Lp "$JAR")" "$JAR.new" \
    || { rm -f "$JAR.new"; fail "cannot give the new jar the owner and the mode of the running one"; }
mv -f "$JAR.new" "$JAR" || { rm -f "$JAR.new"; fail "cannot put the new jar in place"; }
SWAPPED=yes
say "New jar in place: $NEW_SHA"

STEP=first_start
status running first_start "the new panel's first start, with its migrations"
boot first-start start; r=$?
[ $r -eq 0 ] || [ $r -eq 3 ] || fail "$(boot_failure $r first-start)"
( start_lines migration_lines first-start ) > "$WORK/first-start-migrations.txt"
say "First start finished. The migrations:"
if [ -s "$WORK/first-start-migrations.txt" ]; then
    sed 's/^/  /' "$WORK/first-start-migrations.txt"
else
    say "  none"
fi
( start_lines bad_lines first-start | not_said "$WORK/said-before.txt" ) > "$WORK/first-start-bad.txt"
if [ -s "$WORK/first-start-bad.txt" ]; then
    cat "$WORK/first-start-bad.txt"
    fail "the first start wrote warnings: $(head -2 "$WORK/first-start-bad.txt" | cut -c1-200 | tr '\n' ' ')"
fi
[ $r -eq 0 ] || fail "$(boot_failure $r first-start)"

# ------------------------------------------------------------------------------------------------------------------
# 5. the state after the first start
# ------------------------------------------------------------------------------------------------------------------

STEP=compare_first
status running compare_first "the state after the first start"
compare first-start
say "State after the first start: same as the snapshot"

# ------------------------------------------------------------------------------------------------------------------
# 6. the second start
# ------------------------------------------------------------------------------------------------------------------

STEP=second_start
status running second_start "a second start, which must find nothing to do"
old_jar_name_away || fail "cannot remove the jar's name of before ($JAR)"
boot second-start restart; r=$?
[ $r -eq 0 ] || [ $r -eq 3 ] || fail "$(boot_failure $r second-start)"
( start_lines migration_lines second-start | not_said "$WORK/said-before.txt" ) > "$WORK/second-start-migrations.txt"
( start_lines bad_lines second-start | not_said "$WORK/said-before.txt" ) > "$WORK/second-start-bad.txt"
if [ -s "$WORK/second-start-migrations.txt" ] || [ -s "$WORK/second-start-bad.txt" ]; then
    cat "$WORK/second-start-migrations.txt" "$WORK/second-start-bad.txt"
    fail "the second start had to be silent: $(cat "$WORK/second-start-migrations.txt" "$WORK/second-start-bad.txt" \
        | head -2 | cut -c1-200 | tr '\n' ' ')"
fi
[ $r -eq 0 ] || fail "$(boot_failure $r second-start)"

# ------------------------------------------------------------------------------------------------------------------
# 7. the state again
# ------------------------------------------------------------------------------------------------------------------

STEP=compare_second
status running compare_second "the state after the second start"
compare second-start

# The three newest folders and boot environments of this program stay, the older ones go: they keep old copies of
# the system and of the panel's data on the disk. Only the names this program gives (never upgrade-panel.sh's of
# before, FreeBSD patches', version jumps', DaemoxCP Mail's), never the active boot environment nor a mounted one.
pruned=
ls -1d "${PANEL_DIR%/*}/$WORK_PREFIX"* 2>/dev/null | grep -E "/$WORK_PREFIX[0-9]{4}-[0-9]{2}-[0-9]{2}-[0-9]{6}\$" \
    | sort | sed -e :a -e '$d;N;2,'"$KEEP"'ba' -e 'P;D' > "$WORK/prune-folders.txt"
while read -r old; do
    [ "$old" = "$WORK" ] && continue
    [ -d "$old" ] && [ ! -L "$old" ] || continue
    rm -rf "$old" && pruned="$pruned ${old##*/}"
done < "$WORK/prune-folders.txt"
timeout -f 60 bectl list -H 2>/dev/null | awk -v p="$BE_PREFIX" 'index($1, p) == 1 && $2 !~ /[NR]/ && $3 == "-" {
    print $1}' | grep -E "^$BE_PREFIX[0-9]{4}-[0-9]{2}-[0-9]{2}-[0-9]{6}\$" | sort \
    | sed -e :a -e '$d;N;2,'"$KEEP"'ba' -e 'P;D' > "$WORK/prune-boot-environments.txt"
while read -r old; do
    [ "$old" = "$BE" ] && continue
    timeout -f 600 bectl destroy -o "$old" >> "$WORK/service.txt" 2>&1 && pruned="$pruned $old"
done < "$WORK/prune-boot-environments.txt"
[ -n "$pruned" ] && say "Older copies removed (the newest $KEEP kept):$pruned"

AFTER_SAID=
[ -n "$AFTER_NAMES" ] && AFTER_SAID="Now, as you chose with --own-cert-after ($AFTER_NAMES): what is there reaches MySQL only"\
" with a certificate of its own for its MySQL account, from the SSL page (tools/upgrade/README.md, \"From FreeBSD Web Panel\")"
ACCOUNTS_SAID=
[ -n "$ACCOUNT_NAMES" ] && ACCOUNTS_SAID="As you chose with --account-after ($ACCOUNT_NAMES): these MySQL accounts have no site;"\
" what connects with one needs an encrypted connection, and on this machine its own certificate, from the SSL page"
(
    say "DONE: first start with the migrations below, silent second start, state same as the snapshot."
    cat "$WORK/first-start-migrations.txt"
    [ -z "$AFTER_SAID" ] || say "$AFTER_SAID"
    [ -z "$ACCOUNTS_SAID" ] || say "$ACCOUNTS_SAID"
) >> "$WORK/summary.txt"
STEP=done
status done done "$TARGET runs; the boot environment $BE and $WORK stay for the way back"
say ""
say "DONE: $TARGET runs. Second start with nothing to do, state same as the snapshot."
[ -z "$AFTER_SAID" ] || say "$AFTER_SAID"
[ -z "$ACCOUNTS_SAID" ] || say "$ACCOUNTS_SAID"
say "Left, to go back while they are needed:"
say "  the boot environment $BE"
say "  $WORK (the panel's data and jar from before, and what I saw)"
say "Back to $FROM: daemoxcp-web-update rollback (the panel only) or rollback --full (everything, with a restart)"
exit 0
