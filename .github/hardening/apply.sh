#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
PART_DIR="$ROOT/.github/hardening"
SCRIPT="${RUNNER_TEMP:-/tmp}/naza_cam_full_hardening_v4.sh"

cat "$PART_DIR"/part-* > "$SCRIPT"
printf '%s  %s\n' \
  'ea535d470da1f0e67e1056dbaed31f82888288e522f2b7ae7d8d4cda338410e5' \
  "$SCRIPT" | sha256sum --check --strict

# GitHub Actions' installation token can commit application source but cannot
# update workflow definitions unless the app has the separate workflows scope.
# Preserve the checksum-verified source patch while deferring that single
# workflow-file replacement to the connector-safe follow-up commit.
python3 - "$SCRIPT" <<'PY'
from pathlib import Path
import re
import sys

path = Path(sys.argv[1])
text = path.read_text(encoding="utf-8")
pattern = (
    r"cat > \.github/workflows/android-release\.yml "
    r"<<'GITHUB_WORKFLOW'\n.*?\nGITHUB_WORKFLOW\n"
)
replacement = (
    "echo 'Workflow update deferred; committing validated source hardening first.'\n"
)
patched, count = re.subn(pattern, replacement, text, count=1, flags=re.S)
if count != 1:
    raise SystemExit("ERROR: expected Android workflow heredoc was not found")
path.write_text(patched, encoding="utf-8")
PY

chmod 700 "$SCRIPT"
exec bash "$SCRIPT" "$ROOT"
