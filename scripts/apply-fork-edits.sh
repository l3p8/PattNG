#!/usr/bin/env bash
# Re-apply this fork's edits to a tree that has just taken in upstream's
# PattNG (patterniha/PattNG), or to a fresh checkout of it.
#
#   scripts/apply-fork-edits.sh           apply what is mechanical
#   scripts/apply-fork-edits.sh --check   report only, change nothing
#
# The mechanical parts are the ones with no judgement in them: the submodule
# that points at the purged core, the ABI list, the build scripts that only
# existed for Tor and Psiphon, and the ignore rule that went with one of them.
#
# The Kotlin side is not mechanical: upstream keeps editing the Aether feature
# while this fork removes Tor and Psiphon from it, so what upstream adds has to
# be removed again by hand. That is what the report at the end is for. The
# script exits non-zero while any of it remains, so it can gate a merge.
#
# Idempotent: a second run changes nothing.

set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO"

CHECK=0
case "${1:-}" in
    --check) CHECK=1 ;;
    "") ;;
    *) echo "usage: scripts/apply-fork-edits.sh [--check]" >&2; exit 2 ;;
esac

CORE_URL="https://github.com/l3p8/Aether.git"
echo "apply-fork-edits: $([[ $CHECK == 1 ]] && echo 'check only' || echo 'applying')"

if grep -q "patterniha/Aether" .gitmodules 2>/dev/null; then
    echo "  - .gitmodules: the aether submodule moves to $CORE_URL"
    [[ $CHECK == 1 ]] || {
        git config -f .gitmodules submodule.aether.url "$CORE_URL"
        git submodule sync aether >/dev/null 2>&1 || true
    }
else
    echo "  - .gitmodules: already $CORE_URL"
fi

if grep -q 'ABIS="armeabi-v7a arm64-v8a x86_64"' compile-aether.sh 2>/dev/null; then
    echo "  - compile-aether.sh: arm64-v8a alone"
    [[ $CHECK == 1 ]] || sed -i 's/^ABIS="armeabi-v7a arm64-v8a x86_64"$/ABIS="arm64-v8a"/' compile-aether.sh
fi
if grep -q -- "--features tor" compile-aether.sh 2>/dev/null; then
    echo "  - compile-aether.sh: --features tor dropped"
    [[ $CHECK == 1 ]] || sed -i 's/ --features tor//' compile-aether.sh
fi

for script in compile-psiphon.sh compile-pt.sh fetch-psiphon-servers.sh; do
    if [[ -e "$script" ]]; then
        echo "  - delete $script"
        [[ $CHECK == 1 ]] || { git rm -q --cached "$script" 2>/dev/null || rm -f "$script"; }
    fi
done

if grep -q "psiphon_servers.stamp" .gitignore 2>/dev/null; then
    echo "  - .gitignore: the psiphon server list rule goes"
    [[ $CHECK == 1 ]] || {
        grep -v "psiphon_servers.stamp" .gitignore | grep -v "^# Written by fetch-psiphon-servers.sh" >.gitignore.new
        mv .gitignore.new .gitignore
    }
fi

LEFTOVER="$(git grep -l -i -E 'psiphon|lyrebird|obfs4|bridgedb|--features tor|AETHER_TOR|AETHER_PSIPHON' -- \
    'V2rayNG/app/src' '.github' '*.sh' '*.kts' '.gitmodules' 2>/dev/null || true)"

if [[ -n "$LEFTOVER" ]]; then
    echo
    echo "leftover(s), need a person or an agent:"
    while IFS= read -r file; do
        [[ -n "$file" ]] || continue
        echo
        echo "  $file"
        git grep -n -i -E 'psiphon|lyrebird|obfs4|bridgedb|--features tor|AETHER_TOR|AETHER_PSIPHON' -- "$file" \
            | head -8 | sed 's/^/    /'
    done <<<"$LEFTOVER"
    echo
    echo "then verify with:"
    echo "  cd V2rayNG && ./gradlew :app:compilePlaystoreDebugKotlin :app:testPlaystoreDebugUnitTest"
    exit 1
fi

echo
echo "clean. verify with:"
echo "  cd V2rayNG && ./gradlew :app:compilePlaystoreDebugKotlin :app:testPlaystoreDebugUnitTest"
