#!/bin/sh
# The complete way back after an update. Since the one-click update (ONE-CLICK-UPDATE.md) it is daemoxcp-web-update's:
# this file stays for whoever calls it by its old name, and does exactly that:
#
# Usage, as root:
#   rollback-panel.sh UPGRADE_FOLDER
#       = daemoxcp-web-update rollback --full UPGRADE_FOLDER
# UPGRADE_FOLDER is the one the update printed at the start (/home/daemoxcp-web-update-<date>, or
# /home/panel-upgrade-<date> for one made by the upgrade-panel.sh of before). It puts back the boot environment from
# before, the panel's data and its jar, with MySQL's data of now carried into it, and the sites as they are; it does
# not restart: it says to (shutdown -r now).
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
[ $# -eq 1 ] || { echo "usage: $0 UPGRADE_FOLDER" >&2; exit 64; }
exec sh "$update" rollback --full "$1"
