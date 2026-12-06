#!/bin/bash
set -euo pipefail

# setup-local-signing.sh
# Idempotent helper to set up a stable self-signed code signing certificate ("DictAI Local Signing")
# in the user's login keychain so macOS TCC Accessibility permissions persist across local rebuilds.

cert_name="DictAI Local Signing"

# Check if already present in valid codesigning identities
existing=$(security find-identity -v -p codesigning 2>/dev/null || true)
if printf '%s\n' "$existing" | grep -Fq "\"$cert_name\""; then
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

keychain="$HOME/Library/Keychains/login.keychain-db"
if [[ ! -f "$keychain" && -f "$HOME/Library/Keychains/login.keychain" ]]; then
  keychain="$HOME/Library/Keychains/login.keychain"
fi

# 1. Generate private key and self-signed certificate with openssl (fallback to /usr/bin/openssl)
if ! openssl req -x509 -newkey rsa:2048 -keyout "$tmp_dir/key.pem" -out "$tmp_dir/cert.pem" \
  -days 3650 -nodes -subj "/CN=$cert_name" \
  -addext "keyUsage=digitalSignature" \
  -addext "extendedKeyUsage=codeSigning" 2>/dev/null; then
  /usr/bin/openssl req -x509 -newkey rsa:2048 -keyout "$tmp_dir/key.pem" -out "$tmp_dir/cert.pem" \
    -days 3650 -nodes -subj "/CN=$cert_name" \
    -addext "keyUsage=digitalSignature" \
    -addext "extendedKeyUsage=codeSigning" 2>/dev/null
fi

# 2. Export to PKCS#12 (.p12) using macOS security-compatible legacy PBE/MAC algorithms
# (OpenSSL 3/4 defaults to PBES2/AES256/SHA256 which macOS security import rejects).
if ! openssl pkcs12 -export -out "$tmp_dir/cert.p12" \
  -inkey "$tmp_dir/key.pem" -in "$tmp_dir/cert.pem" \
  -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 \
  -passout pass:dictai 2>/dev/null; then
  /usr/bin/openssl pkcs12 -export -out "$tmp_dir/cert.p12" \
    -inkey "$tmp_dir/key.pem" -in "$tmp_dir/cert.pem" \
    -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 \
    -passout pass:dictai
fi

# 3. Import into login keychain
security import "$tmp_dir/cert.p12" -k "$keychain" -P "dictai" -A -T /usr/bin/codesign

# 4. Mark the self-signed certificate as trusted for Code Signing
if ! security add-trusted-cert -r trustRoot -p codeSign -k "$keychain" "$tmp_dir/cert.pem"; then
  echo "❌ Impossible d'approuver automatiquement le certificat '$cert_name' pour la signature de code." >&2
  echo "💡 Ouvrez « Trousseau d'accès » → session « login » → « $cert_name » → « Faire confiance → Signature de code : Toujours approuver »." >&2
  exit 1
fi

# 5. Verify the identity is now valid for codesigning
verified=$(security find-identity -v -p codesigning 2>/dev/null || true)
if ! printf '%s\n' "$verified" | grep -Fq "\"$cert_name\""; then
  echo "❌ Le certificat '$cert_name' a été importé mais n'est pas reconnu comme identité de signature valide." >&2
  echo "💡 Ouvrez « Trousseau d'accès » → session « login » → « $cert_name » → « Faire confiance → Signature de code : Toujours approuver »." >&2
  exit 1
fi

echo "✅ Certificat '$cert_name' importé et approuvé avec succès dans le trousseau login."
echo "💡 Vous pouvez maintenant relancer ./scripts/build-app.sh pour signer avec une identité stable."
