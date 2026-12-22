#!/bin/sh
# The files of a release page, from the jar tools/build-jar.sh made, in target/release:
#   daemoxcp-web.jar               the jar
#   daemoxcp-web-release.txt       product, version, build, commit, jar and its SHA-256
#   daemoxcp-web-release.txt.sig   its Ed25519 signature, made with the project's private key
#   daemoxcp-web-update.sh         the update program, which checks that signature with the public key it carries
# The panel's Install button and "daemoxcp-web-update upgrade --source DIR" install a release only with the first
# three, and only if the signature is valid; the fourth is for a new server and for a panel that does not carry the
# program yet. The private key stays where its owner keeps it: it is named here, read by OpenSSL, never copied. It is
# the same key as DaemoxCP Mail's releases (ONE-CLICK-UPDATE.md, decision 2): the manifest names the product.
#
# Usage, from the project root, after tools/build-jar.sh at the release's tag:
#   tools/release-files.sh PRIVATE_KEY.pem [OPENSSL]
# OPENSSL: an OpenSSL 3 (macOS's /usr/bin/openssl is LibreSSL, which cannot sign Ed25519 without a digest; Homebrew's
# is /opt/homebrew/opt/openssl@3/bin/openssl). Default: openssl in PATH.
# Created by Pietro Giuseppe D'Amico.
set -eu
cd "$(dirname "$0")/.."
key=${1:?usage: tools/release-files.sh PRIVATE_KEY.pem [OPENSSL]}
openssl=${2:-openssl}
jar=target/daemoxcp-web.jar
update=src/main/resources/upgrade/daemoxcp-web-update.sh
fail() { echo "STOPPED: $*" >&2; exit 1; }
[ -f "$jar" ] || fail "$jar is missing: tools/build-jar.sh first"
"$openssl" version | grep -q '^OpenSSL 3' || fail "$openssl is not OpenSSL 3: $("$openssl" version)"

value() { unzip -p "$jar" build-info.properties | tr -d '\r' | sed -n "s/^$1=//p" | head -1; }
version=$(value version); build=$(value build); commit=$(value commit); modified=$(value modified)
printf '%s' "$version" | grep -Eqx '[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}' \
    || fail "the jar's version is not a release version: $version"
printf '%s' "$build" | grep -Eqx '[0-9]{1,9}' || fail "the jar has no build number: build it with tools/build-jar.sh"
printf '%s' "$commit" | grep -Eqx '[0-9a-f]{40}' || fail "the jar has no commit: build it with tools/build-jar.sh"
[ "$modified" = false ] || fail "the jar was built with changes not saved in a commit"
# The program beside the jar must be the one inside it: the server compares them, and only the jar's is signed.
unzip -p "$jar" upgrade/daemoxcp-web-update.sh | cmp -s - "$update" \
    || fail "the jar does not carry $update as it is now: build the jar again"

sha() { if command -v sha256 >/dev/null 2>&1; then sha256 -q "$1"; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
out=target/release
rm -rf "$out"
mkdir -p "$out"
cp "$jar" "$out/daemoxcp-web.jar"
cp "$update" "$out/daemoxcp-web-update.sh"
printf 'product=daemoxcp-web\nversion=%s\nbuild=%s\ncommit=%s\njar=daemoxcp-web.jar\nsha256=%s\n' \
    "$version" "$build" "$commit" "$(sha "$out/daemoxcp-web.jar")" > "$out/daemoxcp-web-release.txt"
"$openssl" pkeyutl -sign -inkey "$key" -rawin -in "$out/daemoxcp-web-release.txt" \
    -out "$out/daemoxcp-web-release.txt.sig"

# Checked with the public key the update program carries, as the server will check it.
pub=$(mktemp)
trap 'rm -f "$pub"' EXIT
sed -n "/^PUBLIC_KEY='/,/^-----END PUBLIC KEY-----'/p" "$update" | sed "s/^PUBLIC_KEY='//; s/'\$//" > "$pub"
"$openssl" pkeyutl -verify -pubin -inkey "$pub" -rawin -in "$out/daemoxcp-web-release.txt" \
    -sigfile "$out/daemoxcp-web-release.txt.sig" >/dev/null || fail "the signature does not match the key in $update"

echo "DaemoxCP Web $version, build $build, commit $commit: the files in $out, signature checked"
for f in daemoxcp-web.jar daemoxcp-web-release.txt daemoxcp-web-release.txt.sig daemoxcp-web-update.sh; do
    printf '%s  %s\n' "$(sha "$out/$f")" "$f"
done
