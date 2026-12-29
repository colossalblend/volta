#!/usr/bin/env bash
# Build device and simulator slices from the release's go.mod and go.sum, including
# gomobile and gobind. Keep the previous release for control runs and rollback.
#   ios/scripts/build-libxray.sh v26.12.22 ios/Frameworks
set -euo pipefail

VERSION="${1:?libXray tag, e.g. v26.12.22}"
case "$VERSION" in
  v26.12.22)
    COMMIT=6088b4e52f1e65f3e708c4db1ab9998d23fe2d2e
    CORE=v1.260327.1-0.20261222153708-cb0b20ee851d ;;
  v26.10.31)
    COMMIT=7fe8528063e54343af8ba9a37431afc56000de21
    CORE=v1.260327.1-0.20261031132019-a4a3dff5b20c ;;
  *) echo "::error::Unpinned libXray version: $VERSION"; exit 1 ;;
esac
OUT="$(mkdir -p "${2:?output directory}" && cd "$2" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

export GOTOOLCHAIN="${GOTOOLCHAIN:-auto}" GOWORK=off GOBIN="$WORK/bin"
export PATH="$GOBIN:$PATH"

git clone --quiet --depth 1 --branch "$VERSION" https://github.com/XTLS/libXray "$WORK/libXray"
cd "$WORK/libXray"
[ "$(git rev-parse HEAD)" = "$COMMIT" ] || { echo "::error::libXray tag moved"; exit 1; }
echo "libXray $VERSION ($COMMIT)"

# Mirror build/app/apple_gomobile.py's bind step directly. The upstream bootstrap
# runs go get and gomobile init, which reinstalls gobind at a floating version.
ACTUAL=$(go list -mod=readonly -m -f '{{if not .Replace}}{{.Version}}{{end}}' github.com/xtls/xray-core)
[ "$ACTUAL" = "$CORE" ] || { echo "::error::Expected Xray $CORE, got $ACTUAL"; exit 1; }
go list -mod=readonly -m github.com/xtls/xray-core golang.org/x/mobile
go install -mod=readonly golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
gomobile bind -target ios,iossimulator -ldflags='-s -w' -iosversion 15.0
go mod verify
git diff --exit-code -- go.mod go.sum

for slice in LibXray.xcframework/ios-arm64 LibXray.xcframework/ios-*-simulator; do
  # Both the app and the extension call this API through Bridge/XrayBridge.swift.
  grep -q 'LibXrayInvoke(' "$slice/LibXray.framework/Headers/LibXray.objc.h" || {
    echo "::error::Missing LibXrayInvoke in $slice"; exit 1;
  }
done
rm -rf "$OUT/LibXray.xcframework"
cp -R LibXray.xcframework "$OUT/"
echo "$VERSION" > "$OUT/LibXray.version"

find "$OUT/LibXray.xcframework" -maxdepth 2 -print
du -sh "$OUT/LibXray.xcframework"
