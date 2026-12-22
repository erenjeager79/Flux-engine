#!/usr/bin/env bash
# Local integration checkpoint gate (P18 section 04, task F0.3).
# Adapted from the P18 reference after repository inspection:
# project root Flux/, single :app module (no :engine module yet),
# evidence under build/flux-evidence (untracked). pipefail makes
# Gradle failures fail this script. CI remains the authoritative
# runner in environments without a local JDK/Android SDK.
set -Eeuo pipefail

ROOT="$(git rev-parse --show-toplevel)"
PROJECT="$ROOT/Flux"
EVIDENCE="$ROOT/build/flux-evidence"

mkdir -p "$EVIDENCE"

cd "$PROJECT"

test -f ./gradlew
test -f ./gradle/wrapper/gradle-wrapper.jar

COMMIT="$(git rev-parse HEAD)"
printf '%s\n' "$COMMIT" \
  > "$EVIDENCE/commit.txt"

git status --short \
  > "$EVIDENCE/working-tree.txt"

java -version 2>&1 \
  | tee "$EVIDENCE/java-version.log"

bash ./gradlew --version \
  | tee "$EVIDENCE/gradle-version.log"

run_gradle() {
    local label="$1"
    shift
    printf '\n=== %s ===\n' "$label"
    bash ./gradlew \
        "$@" \
        --stacktrace \
        --console=plain \
        --warning-mode all \
        2>&1 | tee "$EVIDENCE/$label.log"
}

run_gradle unit-tests :app:testDebugUnitTest
run_gradle lint :app:lintDebug
run_gradle debug-apk :app:assembleDebug

APK="app/build/outputs/apk/debug/app-debug.apk"
test -s "$APK"

sha256sum "$APK" \
  | tee "$EVIDENCE/apk.sha256"

printf '\nVerification commands completed.\n'
