#!/bin/bash
set +x
set -euo pipefail
export PATH="$HOME/.vite-plus/bin:/opt/homebrew/bin:$PATH"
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
printf '%s\n' '最大8秒、1回のみ。AURAで「Geminiへ送信」を押したときだけGoogleへ送信します。'
exec /bin/bash "$(dirname "$0")/start-usb.sh" gemini
