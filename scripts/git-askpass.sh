#!/usr/bin/env bash
# Git receives credentials only on demand, never via a URL, argv or persistent config,
# and only when Git prompts for HTTPS github.com.
set -euo pipefail
prompt="${1:-}"
if [[ "$prompt" =~ ^Username\ for\ \'?https://(x-access-token@)?github\.com([/:\']|$) ]]; then
  printf '%s\n' x-access-token
elif [[ "$prompt" =~ ^Password\ for\ \'?https://(x-access-token@)?github\.com([/:\']|$) ]]; then
  printf '%s\n' "${GLYPHORA_GIT_TOKEN:?Git token is not configured}"
else
  exit 1
fi
