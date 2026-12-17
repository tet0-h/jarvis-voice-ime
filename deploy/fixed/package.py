"""Build and verify a deterministic allowlisted Cloud Shell upload. No directory traversal."""
import gzip
import hashlib
import io
from pathlib import Path
import re
import sys
import tarfile

root = Path(__file__).resolve().parents[2]
paths = ["gateway/Dockerfile", "gateway/.dockerignore", "gateway/wav.mjs",
         "gateway/cloud/run.mjs", "gateway/cloud/firestore.mjs",
         "gateway/cloud/admin.mjs", "gateway/cloud/probe.mjs",
         "deploy/fixed/trial.sh", "deploy/fixed/README.md"]
forbidden = re.compile(
    rb"(?i)-----BEGIN [^-\n]*PRIVATE KEY|AIza[\w-]{30}|ya29\.|sk-[\w-]{20}|"
    rb"(?:access_token|private_key|client_secret|refresh_token)[\"']?\s*[:=]\s*[\"']|"
    rb"Bearer\s+[a-z0-9_.-]{16}|(?<!sha256:)[\da-f]{64}|[a-z0-9+/]{100}|"
    rb"RIFF....WAVE|UklGR|/Users/|/home/|\.git/|generativelanguage|gemini|[\x00-\x08]")
files = {}
for path in paths:
    src = root / path
    if src.resolve() != src or not src.is_file() or src.stat().st_size > 32768:
        sys.exit(f"Invalid source {path}")
    data = src.read_bytes()
    data.decode("utf-8")
    if forbidden.search(data):
        sys.exit(f"Unexpected secret, data or local reference in {path}")
    files[path if path.startswith("gateway/") else src.name] = data

def sha(data):
    return hashlib.sha256(data).hexdigest()

files["SHA256SUMS"] = "".join(f"{sha(data)}  {name}\n" for name, data in files.items()).encode()
stream = io.BytesIO()
with tarfile.open(fileobj=stream, mode="w", format=tarfile.USTAR_FORMAT) as tar:
    for name, data in files.items():
        entry = tarfile.TarInfo("jarvis-fixed/" + name)
        entry.size = len(data)
        entry.mode = 0o755 if name == "trial.sh" else 0o644
        tar.addfile(entry, io.BytesIO(data))
archive = gzip.compress(stream.getvalue(), mtime=0)
with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as tar:
    if tar.getnames() != ["jarvis-fixed/" + n for n in files]:
        sys.exit("Unexpected members")
    for entry in tar:
        if not entry.isfile() or tar.extractfile(entry).read() != files[entry.name.split("/", 1)[1]]:
            sys.exit("Unexpected archive payload")
out = Path(sys.argv[1]).resolve()
with out.open("xb") as f:
    f.write(archive)
if out.read_bytes() != archive:
    sys.exit("Archive write mismatch")
print(files["SHA256SUMS"].decode(), end="")
print(out, len(archive), sha(archive))
