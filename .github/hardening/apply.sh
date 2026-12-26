#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
cd "$ROOT"

START_HEAD="$(git rev-parse HEAD)"

on_error() {
  code=$?
  echo "Camera permission hardening failed; restoring checkout." >&2
  git reset --hard "$START_HEAD" >/dev/null 2>&1 || true
  git clean -fd >/dev/null 2>&1 || true
  exit "$code"
}
trap on_error ERR

python3 - <<'PY'
from pathlib import Path

path = Path('android/app/src/main/kotlin/com/qroadscan/nazacam/MainActivity.kt')
text = path.read_text(encoding='utf-8')

if 'import android.annotation.SuppressLint\n' not in text:
    text = text.replace(
        'package com.qroadscan.nazacam\n\n',
        'package com.qroadscan.nazacam\n\nimport android.annotation.SuppressLint\n',
        1,
    )

old = '''    private fun openCamera(localGeneration: Long): Long {
        val config = captureConfig ?: error("Capture configuration unavailable")
        val localAttempt = ++openAttempt
        cameraManager.openCamera(
'''
new = '''    @SuppressLint("MissingPermission")
    private fun openCamera(localGeneration: Long): Long {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("Camera permission was revoked")
        }
        val config = captureConfig ?: error("Capture configuration unavailable")
        val localAttempt = ++openAttempt
        cameraManager.openCamera(
'''

if old not in text:
    if '@SuppressLint("MissingPermission")' in text and 'Camera permission was revoked' in text:
        print('Camera permission guard already present')
    else:
        raise SystemExit('ERROR: openCamera insertion point was not found')
else:
    text = text.replace(old, new, 1)

path.write_text(text, encoding='utf-8')
print('✓ Added per-attempt Camera2 permission guard')
PY

flutter pub get
dart format lib test
flutter analyze --no-pub
flutter test --no-pub
flutter build apk --debug --no-pub
(
  cd android
  ./gradlew :app:lintDebug --no-daemon
)

git add android/app/src/main/kotlin/com/qroadscan/nazacam/MainActivity.kt
git diff --cached --check
git commit -m "Recheck camera permission before Camera2 open"
git push
trap - ERR

echo "✓ Camera permission guard compiled, passed lint, and was pushed."
