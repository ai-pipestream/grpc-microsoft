#!/usr/bin/env bash
# Picks the grpc-integration ref a CI job builds against: the branch named
# BRANCH when it exists on the forge the run is on (SERVER), else FALLBACK.
# The core is private on Forgejo, so the lookup authenticates with TOKEN,
# passed to git through GIT_CONFIG_* variables, never on its command line.
# A lookup that fails (auth, DNS, TLS, HTTP) fails the job instead of
# quietly building against FALLBACK. Writes ref=<ref> to GITHUB_OUTPUT.
set -euo pipefail
: "${BRANCH:?BRANCH is required}" "${SERVER:?SERVER is required}" "${TOKEN:?TOKEN is required}"
: "${FALLBACK:?FALLBACK is required}" "${GITHUB_OUTPUT:?GITHUB_OUTPUT is required}"
auth=$(printf 'x-access-token:%s' "$TOKEN" | base64 -w0)
echo "::add-mask::${auth}"
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=http.extraHeader
export GIT_CONFIG_VALUE_0="Authorization: Basic ${auth}"
rc=0
git ls-remote --exit-code --heads "${SERVER%/}/ai-pipestream/grpc-integration" "$BRANCH" >/dev/null || rc=$?
case $rc in
  0) ref=$BRANCH ;;
  2) ref=$FALLBACK ;;
  *)
    echo "::error::looking up grpc-integration branch $BRANCH on $SERVER failed (git ls-remote exit $rc)" >&2
    exit 1
    ;;
esac
echo "grpc-integration ref: $ref"
echo "ref=$ref" >> "$GITHUB_OUTPUT"
