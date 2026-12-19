#!/bin/sh
# Opt-in test adapter. Only the synthetic prompt on stdin leaves the test JVM.
set -eu
host=${CODE_MODE_FLEET_HOST:?Set CODE_MODE_FLEET_HOST to a trusted SSH alias with claude-2}
case "$host" in -*|*[!a-zA-Z0-9.-]*) exit 2;; esac
ssh -T -o BatchMode=yes "$host" '
  set -eu
  export PATH="$HOME/.local/bin:$PATH"
  scratch=$(mktemp -d)
  trap '\''rmdir "$scratch" 2>/dev/null || true'\'' EXIT
  cd "$scratch"
  claude-2 -p --output-format text --no-session-persistence --setting-sources "" \
    --strict-mcp-config --permission-mode dontAsk --tools "" \
    --system-prompt "Respond with only the requested source or JSON. No markdown, preamble or explanation. When JSON is requested, the entire response must parse as a JSON object. Start immediately with { and end with }. Do not narrate any step."
'
