#!/bin/bash
set +x
set -euo pipefail
export PATH="$HOME/.vite-plus/bin:/opt/homebrew/bin:$PATH"
case "${1:-}" in
    '') profile=single; limit=1 ;;
    --session) profile=session; limit=8 ;;
    *) printf '%s\n' 'Usage: bash scripts/start-gemini.sh [--session]' >&2; exit 2 ;;
esac
if [[ $# -gt 1 ]]; then printf '%s\n' 'Usage: bash scripts/start-gemini.sh [--session]' >&2; exit 2; fi
if [[ -z ${GEMINI_API_KEY:-} ]]; then
    if [[ ! -t 0 ]]; then
        printf '%s\n' 'Macのターミナルから起動してください。' >&2
        exit 2
    fi
    if ! IFS= read -r -s -p 'Gemini API key (not displayed): ' GEMINI_API_KEY; then
        printf '\n%s\n' 'APIキーの入力を中断しました。' >&2
        exit 2
    fi
    printf '\n'
fi
# Strip copy/paste whitespace, but leave the opaque credential itself intact.
GEMINI_API_KEY="${GEMINI_API_KEY#"${GEMINI_API_KEY%%[![:space:]]*}"}"
GEMINI_API_KEY="${GEMINI_API_KEY%"${GEMINI_API_KEY##*[![:space:]]}"}"
valid_header_value() {
    local LC_ALL=C
    [[ -n $1 && $1 != *[![:graph:]]* ]]
}
if ! valid_header_value "$GEMINI_API_KEY"; then
    printf '%s\n' 'Google AI StudioのAPIキーだけを、改行や途中の空白なしで貼ってください。' >&2
    exit 2
fi
export GEMINI_API_KEY JARVIS_CONFIRM_GEMINI=YES
unset OPENAI_API_KEY
printf '起動から10分間、最大%s回（1回最大8秒）。AURAで「Geminiへ送信」を押したときだけGoogleへ送信します。\n' "$limit"
exec /bin/bash "$(dirname "$0")/start-usb.sh" gemini "$profile"
