#!/usr/bin/env bash
# Scan tracked files for committed credentials and subscription links.
# Exit 0 = clean, exit 1 = at least one finding. Matches are masked in the output.
set -euo pipefail

root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
cd "$root"

self=scripts/check-secrets.sh
fail=0

# Mask anything token-like: keep a 4 character prefix, redact the rest.
mask() {
  sed -E 's/([A-Za-z0-9_+\/=-]{4})[A-Za-z0-9_+\/=-]{8,}/\1<redacted>/g'
}

emit() {
  local name=$1 hits=$2
  [ -n "$hits" ] || return 0
  fail=1
  printf '%s\n' "$hits" | while IFS= read -r line; do
    printf '[%s] %s\n' "$name" "$(printf '%s' "$line" | mask)"
  done
}

# scan <name> [git-grep arguments...]
scan() {
  local name=$1
  shift
  local hits
  hits=$(git grep -nEI --color=never "$@" -- . ":(exclude)$self" || true)
  emit "$name" "$hits"
}

# GitHub personal access tokens / app tokens.
scan github-token -e '(gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,})'

# Subscription endpoints of known providers carrying a query/path credential.
scan subscription-provider -i \
  -e '(hubcom|tksub|kubsub|node-green|neton)[^[:space:]"'"'"']*[?&/](tid|token|key|sub|id)=[A-Za-z0-9._-]{8,}'

# A UUID used as a subscription credential (token/sub/link parameter).
uuid='[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}'
scan uuid-subscription -i \
  -e "(sub|subscription|token|key)=[^[:space:]]{0,40}${uuid}|/(sub|subscription|link)/[^[:space:]]{0,40}${uuid}"

# PEM private keys outside Rust sources (Rust test fixtures embed sample keys).
pem_keys=$(git grep -nEI --color=never -e '-----BEGIN [A-Z ]*PRIVATE KEY-----' \
  -- . ':(exclude)*.rs' ":(exclude)$self" || true)
emit private-key "$pem_keys"

# Keystore / signing material tracked in git.
keystores=$(git ls-files -- '*.keystore' '*.jks' '*.p12' '*.pfx' '*.bks' || true)
emit keystore "$keystores"

# Native libraries may only live in the Android jniLibs prebuilt directory.
stray_so=$(git ls-files -- '*.so' | grep -v '^android/app/src/main/jniLibs/' || true)
emit stray-so "$stray_so"

if [ "$fail" -ne 0 ]; then
  echo "check-secrets: findings above; remove the secret and rotate it." >&2
  exit 1
fi
echo "check-secrets: clean"
