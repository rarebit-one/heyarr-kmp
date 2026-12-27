#!/usr/bin/env bash
# Run only the publication step, with a local directory standing in for a release.
set -euo pipefail
workflow="$(dirname "$0")/../.github/workflows/android-release.yml"
grep -Fxq '  group: android-release-${{ inputs.tag || github.ref_name }}' "$workflow"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
awk '
  /^      - name: Publish the GitHub Release$/ { publish=1 }
  publish && /^        run: \|$/ { body=1; next }
  body && NF && !/^          / { exit }
  body { print substr($0, 11) }
' "$workflow" > "$tmp/publish"
test -s "$tmp/publish"
cd "$tmp"
mkdir bin published home
# Only fixture clients and the local file utilities used by the step are available.
for tool in sha256sum grep mktemp cmp rm cp; do
  ln -s "$(command -v "$tool")" "bin/$tool"
done
cat > bin/git <<'STUB'
#!/bin/bash
echo fixture
STUB
cat > bin/gh <<'STUB'
#!/bin/bash
set -eu
[[ $1 == release && $3 == "$TAG" ]]
action=$2
shift 3
case "$action" in
  view)
    [[ $# == 0 || $* == '--json assets --jq .assets[].name' ]]
    for file in published/*; do echo "${file##*/}"; done ;;
  download)
    [[ $1 == --pattern && $3 == --dir ]]
    cp "published/$2" "$4/" ;;
  upload)
    echo "$*" >> uploads
    for file in "$@"; do
      [[ $file == --clobber ]] || cp "$file" published/
    done ;;
  *) exit 1 ;;
esac
STUB
chmod +x bin/git bin/gh
publish() {
  env -i PATH="$PWD/bin" HOME="$PWD/home" TMPDIR="$PWD" TAG=v1.2.3 VERSION=1.2.3 \
    STABLE=true APK="$apk" /bin/bash -e publish
}

apk=heyarr-mobile-1.2.3.apk
deb=heyarr-desktop-1.2.3-amd64.deb
rpm=heyarr-desktop-1.2.3-x86_64.rpm
for file in "$apk" "$deb" "$rpm"; do echo "$file" > "$file"; done
cp "$deb" published/
echo different > published/"$rpm"
# A later conflict must prevent even the missing APK from being uploaded.
if publish > refusal 2>&1; then
  echo "Expected refusal for different RPM bytes" >&2
  exit 1
fi
grep -Fq "$rpm" refusal
[[ ! -e uploads && ! -e published/$apk && $(<"published/$rpm") == different ]]

cp "$rpm" published/
publish
[[ $(<uploads) == "$apk SHA256SUMS" ]]
cmp "$apk" "published/$apk"
cmp SHA256SUMS published/SHA256SUMS
publish
[[ $(<uploads) == "$apk SHA256SUMS" ]]
