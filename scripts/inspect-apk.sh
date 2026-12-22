#!/usr/bin/env bash
# APK signature/metadata inspection (P18 section 06, task F0.3).
# Adapted from the P18 reference; requires a verified build-tools
# version via BUILD_TOOLS_VERSION (fail-closed if unset).
set -Eeuo pipefail

APK="${1:?APK path required}"
test -s "$APK"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
test -n "$SDK"

BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:?Set verified build-tools version}"
TOOLS="$SDK/build-tools/$BUILD_TOOLS_VERSION"

test -x "$TOOLS/apksigner"
test -x "$TOOLS/aapt"

printf '\n=== APK FILE ===\n'
stat -c '%n %s bytes' "$APK"

printf '\n=== SHA-256 ===\n'
sha256sum "$APK"

printf '\n=== SIGNATURE ===\n'
"$TOOLS/apksigner" verify \
    --verbose \
    --print-certs \
    "$APK"

printf '\n=== PACKAGE METADATA ===\n'
"$TOOLS/aapt" dump badging "$APK"

printf '\n=== APK INSPECTION COMPLETED ===\n'
