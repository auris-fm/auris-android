#!/usr/bin/env bash
# Release control: the signing path the lane writes is the path Gradle reads.
#
# Gap this closes: the upstream 8.26.3 merge replaced the signing block with a
# version that only looks for upload.jks in the CI-decrypted secrets dir, while
# auris-release-aab.sh still writes signingKeyStoreFile into secret.properties.
# canSignRelease silently went false, upstream's guard stopped bundleRelease,
# and nothing reached Play or R2. No existing control tested signing.
#
# Static checks, same style as release-jvm-caps.test.sh, plus mutation checks:
# the assertions must fail against the broken (2cccede5af) shape of the block.

set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$DIR"

pass=0
fail=0
check() { # check <want: yes|no> <description> <actual: yes|no>
    local want="$1" desc="$2" got="$3"
    if [ "$want" = "$got" ]; then
        echo "ok: $desc"; pass=$((pass+1))
    else
        echo "FAIL: $desc (got '$got' want '$want')"; fail=$((fail+1))
    fi
}

# --- 1. The lane writes signingKeyStoreFile into secret.properties -------------
check yes "auris-release-aab.sh writes signingKeyStoreFile into secret.properties" \
  "$(grep -q 'printf .signingKeyStoreFile=' .buildkite/commands/auris-release-aab.sh && echo yes || echo no)"

# --- 2. Gradle reads signingKeyStoreFile from secret.properties ----------------
check yes "dependencies.gradle.kts reads signingKeyStoreFile from secret.properties" \
  "$(grep -q 'getProperty("signingKeyStoreFile"' dependencies.gradle.kts && echo yes || echo no)"

# --- 3. The lane's path wins; upload.jks is only a fallback --------------------
# The storeFile value must derive from signingKeyStoreFile when present; a block
# that derives storeFile solely from upload.jks reintroduces the regression.
check yes "storeFile prefers the signingKeyStoreFile path over the decrypted-dir fallback" \
  "$(grep -q 'val storeFilePath = secretProperties.getProperty("signingKeyStoreFile"' dependencies.gradle.kts && grep 'val storeFile =' dependencies.gradle.kts | grep -q 'storeFilePath' && echo yes || echo no)"

# --- 4. MUTATION: the broken upstream-only shape must fail check 2 and 3 ------
# This is the dependencies.gradle.kts signing block as merged in 2cccede5af:
# it never reads signingKeyStoreFile, so checks 2 and 3 must go red against it.
broken='        // App Signing
        val uploadKeystore = File(gradle.extra["decryptedSecretsDir"] as File, "upload.jks")
        val uploadStorePassword = secretProperties.getProperty("signingKeyStorePassword")
        val canSignRelease = uploadKeystore.exists() &&
            listOf(uploadStorePassword).none { it.isNullOrBlank() }
        set("canSignRelease", canSignRelease)
        if (canSignRelease) {
            set("storeFile", uploadKeystore)
        }'
check yes "the broken upstream-only block would be caught (no signingKeyStoreFile read)" \
  "$(printf '%s\n' "$broken" | grep -q 'getProperty("signingKeyStoreFile"' && echo no || echo yes)"
check yes "the broken upstream-only block would be caught (storeFile not from signingKeyStoreFile)" \
  "$(printf '%s\n' "$broken" | grep -q 'val storeFilePath = secretProperties.getProperty("signingKeyStoreFile"' && echo no || echo yes)"

echo "---"
# --- 5. The secrets fallback is signing-only -----------------------------------
# The decrypted-dir secret.properties (what upstream's configure_apply writes in
# CI) must contribute ONLY signing keys. If any other key could fall back to it,
# a build without the lane's repo-root file would silently pick up upstream's
# Sentry DSNs and app keys.
check no "dependencies.gradle.kts has no whole-file decrypted fallback" \
  "$(grep -q 'file("secret.properties").takeIf { it.exists() }' dependencies.gradle.kts && echo yes || echo no)"
check yes "the decrypted fallback is filtered to signing keys" \
  "$(grep -q 'filterKeys { it.toString().startsWith("signingKey") }' dependencies.gradle.kts && echo yes || echo no)"
# Mutation: an UNFILTERED merge of the whole decrypted file must not exist --
# that is exactly the too-wide fallback this check guards against.
check no "the whole decrypted file is never merged unfiltered" \
  "$(grep -Eq 'putAll\(decryptedSecretProperties\)' dependencies.gradle.kts && echo yes || echo no)"

echo "passed: $pass  failed: $fail"
[ "$fail" -eq 0 ]

