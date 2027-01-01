#!/usr/bin/env bash
# Picks the grpc-integration ref a CI job builds against: the branch named
# BRANCH when it exists on the forge the run is on (SERVER) and holds a commit
# that FALLBACK does not, else FALLBACK. A branch left behind after its merge
# would build a core older than FALLBACK.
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
core="${SERVER%/}/ai-pipestream/grpc-integration"
rc=0
git ls-remote --exit-code --heads "$core" "refs/heads/$BRANCH" >/dev/null || rc=$?
case $rc in
  0)
    history=$(mktemp -d)
    trap 'rm -rf "$history"' EXIT
    git init --quiet --bare "$history"
    # No auto maintenance: git fetch starts `git maintenance run --auto`, which
    # git 2.47 and later detach, and it would still write in "$history" while
    # the trap above deletes it (rm: Directory not empty).
    git -C "$history" fetch --quiet --no-auto-maintenance --filter=tree:0 "$core" "refs/heads/$BRANCH:refs/heads/branch" \
      "$FALLBACK:refs/heads/fallback"
    if git -C "$history" merge-base --is-ancestor branch fallback; then
      echo "grpc-integration branch $BRANCH is already in $FALLBACK"
      ref=$FALLBACK
    else
      ref=$BRANCH
    fi
    ;;
  2) ref=$FALLBACK ;;
  *)
    echo "::error::looking up grpc-integration branch $BRANCH on $SERVER failed (git ls-remote exit $rc)" >&2
    exit 1
    ;;
esac
echo "grpc-integration ref: $ref"
echo "ref=$ref" >> "$GITHUB_OUTPUT"
