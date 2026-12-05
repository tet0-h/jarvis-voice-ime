#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mode="${1:-mock}"
case "$mode" in
    mock) ;;
    gemini)
        [ -n "${GEMINI_API_KEY:-}" ] || { echo 'Set GEMINI_API_KEY privately on your Mac first.' >&2; exit 1; }
        [ "${JARVIS_CONFIRM_GEMINI:-}" = YES ] || { echo 'Gemini mode requires JARVIS_CONFIRM_GEMINI=YES (real audio and a billable API call).' >&2; exit 1; }
        ;;
    *) echo 'Usage: bash scripts/start-usb.sh [mock|gemini]' >&2; exit 2 ;;
esac
command -v openssl >/dev/null
command -v node >/dev/null
node -e 'if (+process.versions.node.split(".")[0] < 22) process.exit(1)' || { echo 'Use Node.js 22 or later.' >&2; exit 1; }
adb=("${ADB:-adb}" -d)
if [ -n "${JARVIS_ADB_SERIAL:-}" ]; then adb=("${ADB:-adb}" -s "$JARVIS_ADB_SERIAL"); fi
pkg=dev.jarvis.ime
"${adb[@]}" get-state >/dev/null
"${adb[@]}" shell run-as "$pkg" true
umask 077
tmp="$(mktemp -d "${TMPDIR:-/tmp}/jarvis-usb.XXXXXX")"
bridged=no
written=no
cleanup() {
    if [ "$bridged" = yes ]; then "${adb[@]}" reverse --remove tcp:8787 >/dev/null 2>&1 || true; fi
    if [ "$written" = yes ]; then
        "${adb[@]}" shell "run-as $pkg rm -f files/jarvis-mode files/jarvis-usb-cert.pem files/jarvis-usb-token" >/dev/null 2>&1 || true
    fi
    rm -rf -- "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
cat >"$tmp/tls.cnf" <<'CERT'
[req]
distinguished_name=dn
x509_extensions=ext
prompt=no
[dn]
CN=JARVIS local USB gateway
[ext]
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=IP:127.0.0.1
CERT
openssl req -x509 -newkey rsa:2048 -nodes -sha256 -days 1 -config "$tmp/tls.cnf" -keyout "$tmp/key.pem" -out "$tmp/cert.pem" 2>/dev/null
JARVIS_GATEWAY_TOKEN="$(openssl rand -hex 32)"
"${adb[@]}" reverse --no-rebind tcp:8787 tcp:8787
bridged=yes
"${adb[@]}" shell "run-as $pkg mkdir -p files"
written=yes
"${adb[@]}" shell -T "run-as $pkg sh -c 'umask 077; cat > files/jarvis-usb-cert.pem'" <"$tmp/cert.pem"
printf '%s\n' "$JARVIS_GATEWAY_TOKEN" | "${adb[@]}" shell -T "run-as $pkg sh -c 'umask 077; cat > files/jarvis-usb-token'"
printf '%s\n' "$mode" | "${adb[@]}" shell -T "run-as $pkg sh -c 'umask 077; cat > files/jarvis-mode'"
echo "Mode: $mode. Keep USB connected. Ctrl+C cleans up."
export JARVIS_GATEWAY_TOKEN
export JARVIS_MODE="$mode" PORT=8787 JARVIS_TLS_CERT="$tmp/cert.pem" JARVIS_TLS_KEY="$tmp/key.pem" JARVIS_MAX_REQUESTS=1
if [ "$mode" = mock ]; then unset GEMINI_API_KEY; fi
node gateway/server.mjs
