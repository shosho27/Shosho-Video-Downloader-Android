#!/bin/bash
# Builds a signed release and publishes it as a GitHub release on this repo,
# with the version.json that the app's self-updater (AppUpdater.kt) looks for.
# Bump versionCode and versionName in app/build.gradle.kts first.
# Needs: gh (logged in), keystore/ and signing.properties in this folder.
set -euo pipefail
cd "$(dirname "$0")"

REPO=shosho27/Shosho-Video-Downloader-Android
CODE=$(sed -n 's/^ *versionCode = \([0-9]*\).*/\1/p' app/build.gradle.kts)
NAME=$(sed -n 's/^ *versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
TAG="v$NAME"
NOTES=${1:-"Version $NAME"}
APK="Shosho-Video-Downloader-$TAG.apk"

[ -f signing.properties ] || { echo "signing.properties is missing: updates must be signed with the release key." >&2; exit 1; }
if gh release view "$TAG" -R "$REPO" >/dev/null 2>&1; then
  echo "$TAG is already released. Bump versionCode/versionName in app/build.gradle.kts." >&2; exit 1
fi

export JAVA_HOME=${JAVA_HOME:-"/Applications/Android Studio.app/Contents/jbr/Contents/Home"}
export ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
./gradlew test assembleRelease -q

OUT=$(mktemp -d)
cp app/build/outputs/apk/release/app-release.apk "$OUT/$APK"
SHA=$(shasum -a 256 "$OUT/$APK" | cut -d' ' -f1)
printf '{"versionCode": %s, "versionName": "%s", "apk": "%s", "sha256": "%s"}\n' "$CODE" "$NAME" "$APK" "$SHA" > "$OUT/version.json"

gh release create "$TAG" -R "$REPO" --target "$(git rev-parse HEAD)" --title "$TAG" --notes "$NOTES" \
  "$OUT/$APK" "$OUT/version.json"
echo "Released $TAG (versionCode $CODE). Installed copies will offer it next time they open."
