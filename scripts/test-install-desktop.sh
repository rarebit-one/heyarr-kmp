#!/usr/bin/env bash
set -euo pipefail

installer="$(cd "$(dirname "$0")" && pwd)/install-desktop.sh"
fixture=$(mktemp -d /tmp/heyarr-install.XXXXXXXX)
trap 'rm -rf "$fixture"' EXIT
cd "$fixture"
export HOME="$fixture/home" PATH="$fixture/stubs:/usr/bin:/bin:/run/current-system/sw/bin"
mkdir -p "$HOME" stubs
cat > stubs/git <<'STUB'
#!/usr/bin/env bash
[[ "$*" == "rev-parse --show-toplevel" ]] || exit 1
pwd
STUB
cat > gradlew <<'STUB'
#!/usr/bin/env bash
set -eu
app=composeApp/build/compose/binaries/main/app/heyarr-desktop
mkdir -p "$app/bin" "$app/lib"
printf '#!/bin/sh\necho %s\n' "$BUILD_ID" > "$app/bin/heyarr-desktop"
chmod +x "$app/bin/heyarr-desktop"
STUB
chmod +x stubs/git gradlew

failed_same_version_reinstall_preserves_current() {
    local lib="$HOME/.local/lib/heyarr-desktop" launcher="$HOME/.local/bin/heyarr-desktop" original
    BUILD_ID=old bash "$installer" v1
    original=$(readlink "$lib/current")
    [[ $("$launcher") == old ]]

    # Simulate running out of space after writing part of the replacement.
    cat > stubs/cp <<'STUB'
#!/usr/bin/env bash
mkdir -p "${!#}/bin"
echo partial > "${!#}/bin/heyarr-desktop"
touch copy-failed
exit 1
STUB
    chmod +x stubs/cp
    if BUILD_ID=new bash "$installer" v1; then
        echo "expected copy failure" >&2
        exit 1
    fi
    [[ -f copy-failed ]]
    [[ $(readlink "$lib/current") == "$original" ]]
    [[ $("$launcher") == old ]]

    rm stubs/cp
    BUILD_ID=new bash "$installer" v1
    [[ $("$launcher") == new ]]
    [[ $("$lib/$original/bin/heyarr-desktop") == old ]]
}

failed_same_version_reinstall_preserves_current
