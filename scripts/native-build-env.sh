#!/usr/bin/env bash
# Source this from build entrypoints; gradle.properties owns the ABI/version.
. "$ROOT/scripts/native-build-jobs.sh"
LUMINA_SOURCE_REVISION="${LUMINA_SOURCE_REVISION:-$(python3 "$ROOT/scripts/native-source-identity.py" "$ROOT")}"
LUMINA_BUILD_ID="${LUMINA_BUILD_ID:-$(sed -n 's/^lumina\.version=//p' "$ROOT/gradle.properties" | sed 's/-SNAPSHOT$//')}"
LUMINA_ABI_ID="${LUMINA_ABI_ID:-$(sed -n 's/^lumina\.nativeAbi=//p' "$ROOT/gradle.properties")}"
export LUMINA_SOURCE_REVISION LUMINA_BUILD_ID LUMINA_ABI_ID
