#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
PART_DIR="$ROOT/.github/hardening"
SCRIPT="${RUNNER_TEMP:-/tmp}/naza_cam_full_hardening_v4.sh"

cat "$PART_DIR"/part-* > "$SCRIPT"
printf '%s  %s\n' \
  'ea535d470da1f0e67e1056dbaed31f82888288e522f2b7ae7d8d4cda338410e5' \
  "$SCRIPT" | sha256sum --check --strict

# The Actions installation token has contents:write but not the separate
# workflows permission. Keep the checksum-verified application hardening while
# preventing this job from changing any workflow definition. Workflow changes
# are committed separately through the GitHub connector.
python3 - "$SCRIPT" <<'PY'
from pathlib import Path
import re
import sys

path = Path(sys.argv[1])
text = path.read_text(encoding="utf-8")

workflow_pattern = (
    r"cat > \.github/workflows/android-release\.yml "
    r"<<'GITHUB_WORKFLOW'\n.*?\nGITHUB_WORKFLOW\n"
)
text, workflow_count = re.subn(
    workflow_pattern,
    "echo 'Workflow update deferred; committing validated source hardening first.'\n",
    text,
    count=1,
    flags=re.S,
)
if workflow_count != 1:
    raise SystemExit("ERROR: expected Android workflow heredoc was not found")

# Defense in depth: even if another command touches a workflow file, restore
# every workflow definition to this run's starting commit immediately before
# staging. The literal shell variables are intentionally evaluated by the
# reconstructed hardening script, not by this Python patcher.
stage_pattern = r"\ngit add -A\n"
stage_replacement = (
    "\n"
    "git restore --source=\"$START_HEAD\" -- .github/workflows\n"
    "if ! git diff --quiet -- .github/workflows; then\n"
    "  echo 'ERROR: workflow directory still differs after restore.' >&2\n"
    "  exit 1\n"
    "fi\n"
    "git add -A\n"
)
text, stage_count = re.subn(
    stage_pattern,
    stage_replacement,
    text,
    count=1,
)
if stage_count != 1:
    raise SystemExit("ERROR: expected git staging command was not found")

path.write_text(text, encoding="utf-8")
PY

chmod 700 "$SCRIPT"
exec bash "$SCRIPT" "$ROOT"
