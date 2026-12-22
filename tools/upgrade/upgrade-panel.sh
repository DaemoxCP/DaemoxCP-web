#!/bin/sh
# The panel's update with a jar of your own. Since the one-click update (ONE-CLICK-UPDATE.md) the round is
# daemoxcp-web-update's: the same program the panel carries in its jar and the Updates page runs, which every release
# ships too. This file stays for whoever calls it by its old name, and does exactly that:
#
# Usage, as root:
#   upgrade-panel.sh NEW_JAR JAR_SHA256
#       = daemoxcp-web-update upgrade --jar NEW_JAR --sha256 JAR_SHA256
#   upgrade-panel.sh --check-log FILE first|second
#       = daemoxcp-web-update --check-log FILE first|second
#
#   NEW_JAR      the jar to put in place of the one that is running; nothing is touched until its fingerprint is
#                the expected one
#   JAR_SHA256   the expected fingerprint, taken from where the jar was built or from the release notes, never from
#                the jar itself
#
# daemoxcp-web-update is looked for next to this file, in the repository (src/main/resources/upgrade), then in
# /usr/local/sbin.
# Created by Pietro Giuseppe D'Amico.
set -u
here=$(dirname "$0")
update=
for s in "$here/daemoxcp-web-update.sh" "$here/../../src/main/resources/upgrade/daemoxcp-web-update.sh" \
         /usr/local/sbin/daemoxcp-web-update; do
    [ -f "$s" ] && { update=$s; break; }
done
[ -n "$update" ] || { echo "daemoxcp-web-update is missing: it is on the release page, next to the jar" >&2; exit 1; }
[ "${1:-}" = --check-log ] && exec sh "$update" "$@"
if [ $# -ne 2 ]; then
    echo "usage: $0 NEW_JAR JAR_SHA256" >&2
    echo "       $0 --check-log FILE first|second" >&2
    exit 64
fi
exec sh "$update" upgrade --jar "$1" --sha256 "$2"
