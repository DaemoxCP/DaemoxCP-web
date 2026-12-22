#!/bin/sh
# Tests the simulation on a COPY of the pkg database, against a fake pkg.
#
# The point to prove cannot be seen by reading the code: that the unlock happens in the copy
# and not in the real database, that the protected dependencies named by pkg are added, and
# that the copy disappears at the end. On the server this is not tested by playing with the
# real locks; here a fake pkg answers only the commands PackagePlan uses and keeps the "locks"
# as files in `$FAKE_DB/locked`.
#
# To be run from the project root, AFTER building the jar and compiling the tests.
set -e
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/bin" "$TMP/db/locked"
touch "$TMP/db/locked/kafka" "$TMP/db/locked/openjdk21" "$TMP/db/locked/nginx"
cat > "$TMP/bin/pkg" <<'FAKE'
#!/bin/sh
DB="$FAKE_DB"
if [ "$1" = "config" ]; then echo "$FAKE_DB"; exit 0; fi
if [ "$1" = "-o" ]; then DB="${2#PKG_DBDIR=}"; shift 2; fi
case "$1" in
  query)  [ "$3" = "pkg" ] && echo "2.1.0"; exit 0 ;;
  rquery) [ "$4" = "pkg" ] && echo "2.2.0"; exit 0 ;;
  version)
    if [ "$2" = "-t" ]; then
      if [ "$3" = "$4" ]; then echo "="; exit 0; fi
      lower=$(printf '%s\n%s\n' "$3" "$4" | sort -V | head -1)
      if [ "$lower" = "$3" ]; then echo "<"; else echo ">"; fi
      exit 0
    fi ;;
  unlock) rm -f "$DB/locked/$3"; exit 0 ;;
  upgrade)
    shift 3
    for p in "$@"; do
      case "$p" in
        kafka)
          if [ -f "$DB/locked/openjdk21" ]; then
            printf 'Installed packages LOCKED:\n\tPackage openjdk21-21.0.8+9.1 is locked and may not be upgraded to version 21.0.9+10.1\n\n'
            printf 'Installed packages to be UPGRADED:\n\tkafka: 4.3.0 -> 4.3.1\n\nNumber of packages to be upgraded: 1\n'
          else
            printf 'Installed packages to be UPGRADED:\n\tkafka: 4.3.0 -> 4.3.1\n\topenjdk21: 21.0.8+9.1 -> 21.0.9+10.1\n\nNumber of packages to be upgraded: 2\n'
          fi ;;
        nginx) echo "Your packages are up to date." ;;
      esac
    done
    exit 0 ;;
esac
echo "fake pkg: command not expected: $*" >&2
exit 1
FAKE
chmod +x "$TMP/bin/pkg"
FAKE_DB="$TMP/db" PATH="$TMP/bin:$PATH" \
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackagePlanTest simulation
