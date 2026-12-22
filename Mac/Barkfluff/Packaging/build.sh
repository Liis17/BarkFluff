#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

branch=${BARKFLUFF_BRANCH:-$(git branch --show-current)}
case "$branch" in
    master) icon=AppIconStable ;;
    dev) icon=AppIconDev ;;
    *) icon=AppIconNightly ;;
esac

exec xcodebuild -project Barkfluff.xcodeproj -scheme Barkfluff \
    ASSETCATALOG_COMPILER_APPICON_NAME="$icon" "$@"
