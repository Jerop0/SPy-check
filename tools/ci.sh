#!/usr/bin/env bash
# Runs a command. If it fails, its important lines also appear as an annotation on the commit.
set -o pipefail
log=$(mktemp)
"$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if [ "$status" -ne 0 ]; then
  message=$({
    grep -nE '^e: |error:|FAILED|^FAIL|✖|Error:|AssertionError|What went wrong|Caused by|not ok|Timed out' "$log" | cut -c1-400 | head -n 60
    echo '--- last lines ---'
    tail -n 40 "$log" | cut -c1-400
  } | sed 's/%/%25/g' | sed ':a;N;$!ba;s/\n/%0A/g')
  echo "::error title=${CI_TITLE:-$1}::${message:0:30000}"
fi
exit "$status"
