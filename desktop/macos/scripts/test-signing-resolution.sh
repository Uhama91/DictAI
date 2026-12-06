#!/bin/bash
set -euo pipefail

# test-signing-resolution.sh
# Unit test suite for resolve-signing-identity.sh using DICTAI_AVAILABLE_IDENTITIES (zero keychain mutation!)

cd "$(dirname "$0")"
resolver="./resolve-signing-identity.sh"

failed=0
pass_count=0

assert_eq() {
  local test_name="$1"
  local expected="$2"
  local actual="$3"
  if [[ "$expected" == "$actual" ]]; then
    echo "  PASS: $test_name"
    pass_count=$((pass_count + 1))
  else
    echo "  FAIL: $test_name (expected '$expected', got '$actual')"
    failed=$((failed + 1))
  fi
}

echo "=== Running Signing Resolution Tests ==="

# Test 1: DICTAI_SIGNING_IDENTITY override takes highest priority
res=$(DICTAI_SIGNING_IDENTITY="Custom Override Identity" DICTAI_AVAILABLE_IDENTITIES='1) AAAA "Developer ID Application: Company (TEAM)"' "$resolver")
assert_eq "DICTAI_SIGNING_IDENTITY env override" "Custom Override Identity" "$res"

# Test 2: Developer ID Application wins over Local Signing and fallback
mock_identities='  1) ABC123XYZ "Developer ID Application: Acme Corp (1234567890)"
  2) DEF456UVW "DictAI Local Signing"
  3) GHI789RST "Apple Development: user@example.com (XYZ)"'
res=$(unset DICTAI_SIGNING_IDENTITY; DICTAI_AVAILABLE_IDENTITIES="$mock_identities" "$resolver")
assert_eq "Developer ID Application wins" "Developer ID Application: Acme Corp (1234567890)" "$res"

# Test 3: DictAI Local Signing wins when no Developer ID Application present
mock_identities='  1) DEF456UVW "DictAI Local Signing"
  2) GHI789RST "Apple Development: user@example.com (XYZ)"'
res=$(unset DICTAI_SIGNING_IDENTITY; DICTAI_AVAILABLE_IDENTITIES="$mock_identities" "$resolver")
assert_eq "DictAI Local Signing wins" "DictAI Local Signing" "$res"

# Test 4: Ad-hoc fallback "-" when no matching signing identity found
mock_identities='  1) GHI789RST "Apple Development: user@example.com (XYZ)"'
res=$(unset DICTAI_SIGNING_IDENTITY; DICTAI_AVAILABLE_IDENTITIES="$mock_identities" "$resolver")
assert_eq "Ad-hoc fallback when no match" "-" "$res"

# Test 5: Empty identities input falls back to "-"
res=$(unset DICTAI_SIGNING_IDENTITY; DICTAI_AVAILABLE_IDENTITIES="" "$resolver")
assert_eq "Empty identities fallback" "-" "$res"

# Test 6: Empty DICTAI_AVAILABLE_IDENTITIES stays isolated and never invokes host security keychain
fake_bin=$(mktemp -d "/tmp/dictai-fake-bin-XXXXXXXX")
cat > "$fake_bin/security" <<'EOF'
#!/bin/bash
echo '  1) DEADBEEF "Developer ID Application: Should Never Leak (TEAMID)"'
EOF
chmod +x "$fake_bin/security"
res=$(unset DICTAI_SIGNING_IDENTITY; PATH="$fake_bin:$PATH" DICTAI_AVAILABLE_IDENTITIES="" "$resolver")
if command -v trash >/dev/null; then trash "$fake_bin"; fi
assert_eq "Empty DICTAI_AVAILABLE_IDENTITIES does not fall back to security" "-" "$res"

echo "========================================"
if [[ "$failed" -eq 0 ]]; then
  echo "All $pass_count signing resolution tests PASSED successfully!"
  exit 0
else
  echo "$failed test(s) FAILED."
  exit 1
fi
