#!/usr/bin/env bash
# Exercise the packaged Cloud Shell build path, locally, without any cloud operations.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
export PROJECT="demo-jarvis-$RANDOM-$RANDOM" TRIAL="trial-$(date +%s)"
tag="asia-northeast1-docker.pkg.dev/$PROJECT/jarvis-$TRIAL/fixed:$TRIAL"
existing=$(docker image ls -q "$tag")
[[ -z "$existing" ]] || exit 1
tmp=$(mktemp -d)
cleanup() {
  docker image rm "$tag" >/dev/null 2>&1 || true
  rm -rf "$tmp"
}
trap cleanup EXIT
python3 deploy/fixed/package.py "$tmp/test.tar.gz" >/dev/null
(
  cd "$tmp"
  tar --no-same-permissions -xzf test.tar.gz
  cd jarvis-fixed
  python3 - <<'PY'
from pathlib import Path
from stat import S_IMODE
for name in ["gateway", "gateway/cloud", "gateway/cloud/run.mjs",
             "gateway/cloud/firestore.mjs", "gateway/wav.mjs"]:
    path = Path(name)
    mode = S_IMODE(path.stat().st_mode)
    if mode != (0o700 if path.is_dir() else 0o600):
        raise SystemExit(f"umask 077 precondition failed: {name} {mode:o}")
print("Extracted directories 0700, runtime files 0600")
PY
  bash trial.sh build
  docker image rm "$tag" >/dev/null

  # Some builders always create COPY destinations as 0755. Force the other
  # case in this temporary copy so missing directory fixes also fail locally.
  python3 - <<'PY'
from pathlib import Path
dockerfile = Path("gateway/Dockerfile")
lines = dockerfile.read_text().splitlines()
last_copy = max(i for i, line in enumerate(lines) if line.startswith("COPY "))
lines.insert(last_copy + 1, "RUN chmod 0700 /app /app/cloud")
dockerfile.write_text("\n".join(lines) + "\n")
print("Testing forced 0700 destination directories after COPY")
PY
  bash trial.sh build
)
