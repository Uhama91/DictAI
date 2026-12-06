#!/bin/bash
set -euo pipefail

# setup-local-signing.sh
# Idempotent helper to set up a stable self-signed code signing certificate ("DictAI Local Signing")
# in the user's login keychain so macOS TCC Accessibility permissions persist across local rebuilds.

cert_name="DictAI Local Signing"

# Check if already present in valid codesigning identities
existing=$(security find-identity -v -p codesigning 2>/dev/null || true)
if printf '%s\n' "$existing" | grep -q "$cert_name"; then
  echo "✅ Le certificat '$cert_name' est déjà présent et valide dans le trousseau."
  exit 0
fi

echo "⚙️ Génération et installation du certificat local stable '$cert_name'..."

tmp_dir=$(mktemp -d "/tmp/dictai-signing-XXXXXXXX")
cleanup() {
  if command -v trash >/dev/null; then
    trash "$tmp_dir" 2>/dev/null || true
  else
    rm -rf "$tmp_dir" 2>/dev/null || true
  fi
}
trap cleanup EXIT

# 1. Generate private key and self-signed certificate with openssl
openssl req -x509 -newkey rsa:2048 -keyout "$tmp_dir/key.pem" -out "$tmp_dir/cert.pem" \
  -days 3650 -nodes -subj "/CN=$cert_name" \
  -addext "keyUsage=digitalSignature" \
  -addext "extendedKeyUsage=codeSigning" 2>/dev/null

# 2. Export to PKCS#12 (.p12)
openssl pkcs12 -export -out "$tmp_dir/cert.p12" -inkey "$tmp_dir/key.pem" -in "$tmp_dir/cert.pem" \
  -passout pass:dictai

# 3. Import into login keychain
# Note: security import requires password or interaction. Passing -P "dictai" for the p12 export password.
security import "$tmp_dir/cert.p12" -k ~/Library/Keychains/login.keychain-db -P "dictai" \
  -A -T /usr/bin/codesign 2>/dev/null || \
security import "$tmp_dir/cert.p12" -k ~/Library/Keychains/login.keychain -P "dictai" \
  -A -T /usr/bin/codesign

# 4. Trust for code signing (if needed, or user trust settings)
# On macOS, importing with -A and -T /usr/bin/codesign makes it immediately usable by codesign.

echo "✅ Certificat '$cert_name' importé avec succès dans le trousseau login."
echo "💡 Vous pouvez maintenant relancer ./scripts/build-app.sh pour signer avec une identité stable."
