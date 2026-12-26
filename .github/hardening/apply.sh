#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
PART_DIR="$ROOT/.github/hardening"
SCRIPT="${RUNNER_TEMP:-/tmp}/naza_cam_full_hardening_v4.sh"

cat "$PART_DIR"/part-* > "$SCRIPT"
printf '%s  %s\n' \
  'ea535d470da1f0e67e1056dbaed31f82888288e522f2b7ae7d8d4cda338410e5' \
  "$SCRIPT" | sha256sum --check --strict
chmod 700 "$SCRIPT"
exec bash "$SCRIPT" "$ROOT"
