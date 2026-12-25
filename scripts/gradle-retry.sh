#!/usr/bin/env bash
# Run a Gradle command and retry it once, after a minute, only when a dependency download was
# refused or failed (Maven Central rate limit, HTTP 429). Code, test, lint and signing failures
# are never retried.
#
# Usage: scripts/gradle-retry.sh ./gradlew <tasks and options>
set -euo pipefail

log="$(mktemp)"
trap 'rm -f "$log"' EXIT

if "$@" 2>&1 | tee "$log"; then exit 0; else status=$?; fi
grep -Eq 'status code (429|5[0-9][0-9])|Could not (GET|HEAD) .https?://|Connection reset|Read timed out|Connect timed out' "$log" || exit "$status"
echo "::warning::Dependency download failed (network or rate limit); retrying once in 60 s."
sleep 60
"$@"
