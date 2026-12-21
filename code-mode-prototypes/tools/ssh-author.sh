#!/bin/sh
# Optional transport for the single-prompt executable in docs/query-and-services.md.
set -eu
host=${CODE_MODE_AUTHOR_SSH:?Set CODE_MODE_AUTHOR_SSH to a trusted SSH alias}
command=${CODE_MODE_REMOTE_AUTHOR:?Set CODE_MODE_REMOTE_AUTHOR to the absolute path of the remote executable}
case "$host" in -*|*[!a-zA-Z0-9._-]*) exit 2;; esac
# SSH passes the command to a remote shell. Accept a single executable path without arguments.
case "$command" in *[!a-zA-Z0-9_./-]*) exit 2;; /*) ;; *) exit 2;; esac
exec ssh -T -o BatchMode=yes "$host" "set -eu
  scratch=\$(mktemp -d)
  trap 'rmdir \"\$scratch\" 2>/dev/null || true' EXIT
  cd \"\$scratch\"
  '$command'"
