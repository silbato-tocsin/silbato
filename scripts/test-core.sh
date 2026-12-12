#!/usr/bin/env bash
# Compile and run the core tests with plain javac. No Gradle or Android SDK required.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=$(mktemp -d)
javac --release 11 -d "$OUT" $(find core/src -name '*.java')
java -cp "$OUT" org.silbato.core.CoreTests "$@"
rm -rf "$OUT"
