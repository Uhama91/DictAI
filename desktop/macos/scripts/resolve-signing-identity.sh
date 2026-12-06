#!/bin/bash
set -euo pipefail

# resolve-signing-identity.sh
# Priority resolution for DictAI macOS code signing identity:
# 1. DICTAI_SIGNING_IDENTITY env var if non-empty
# 2. Available codesigning identities from DICTAI_AVAILABLE_IDENTITIES (if set for testing) or security find-identity
# 3. First "Developer ID Application: ..." identity
# 4. "DictAI Local Signing" identity
# 5. "-" (ad-hoc fallback)

if [[ -n "${DICTAI_SIGNING_IDENTITY:-}" ]]; then
  printf '%s\n' "$DICTAI_SIGNING_IDENTITY"
  exit 0
fi

if [[ -n "${DICTAI_AVAILABLE_IDENTITIES:-}" ]]; then
  identities="$DICTAI_AVAILABLE_IDENTITIES"
else
  identities="$(security find-identity -v -p codesigning 2>/dev/null || true)"
fi

# 3. Check for Developer ID Application
dev_id_identity=$(printf '%s\n' "$identities" | grep -o 'Developer ID Application: [^"]*' | head -n1 || true)
if [[ -n "$dev_id_identity" ]]; then
  # Extract exact name inside quotes or after prefix
  # security output typically looks like: 1) ABC123XYZ "Developer ID Application: Name (TEAMID)"
  # Let's extract the exact name string inside quotes if quoted, or the match.
  # Better yet, let's parse using grep/sed or extract quoted string containing "Developer ID Application"
  match=$(printf '%s\n' "$identities" | grep '"Developer ID Application:' | head -n1 || true)
  if [[ -n "$match" ]]; then
    name=$(printf '%s\n' "$match" | sed -n 's/.*"\(Developer ID Application: [^"]*\)".*/\1/p')
    if [[ -n "$name" ]]; then
      printf '%s\n' "$name"
      exit 0
    fi
  fi
  # Fallback to direct match if unquoted
  printf '%s\n' "$dev_id_identity"
  exit 0
fi

# 4. Check for DictAI Local Signing
local_match=$(printf '%s\n' "$identities" | grep -E '"DictAI Local Signing"' | head -n1 || true)
if [[ -n "$local_match" ]]; then
  printf 'DictAI Local Signing\n'
  exit 0
fi

# Also check without quotes if listed raw
if printf '%s\n' "$identities" | grep -q 'DictAI Local Signing'; then
  printf 'DictAI Local Signing\n'
  exit 0
fi

# 5. Ad-hoc fallback
printf '%s\n' "-"
