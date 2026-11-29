#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
notices=packaging/licenses/ios-notices.txt
[ -f "$notices" ] || { echo "no $notices; run packaging/licenses/notices.sh ios first" >&2; exit 1; }
cp "$notices" mobile/ios/throcc/THIRD-PARTY-NOTICES.txt
mobile/ios/build-core.sh device

# IOS_PROFILE_FILE is an App Store provisioning profile for cc.thro.throcc whose Apple
# Distribution identity is in the keychain; without it the archive is unsigned.
# APP_STORE_KEY_FILE, APP_STORE_KEY_ID and APP_STORE_ISSUER have the signed archive
# uploaded to App Store Connect. BUILD_NUMBER sets CFBundleVersion, which every upload
# needs higher than the last.
out=target/ios
archive="$out/throcc.xcarchive"
rm -rf "$out"
build=(xcodebuild -quiet -project mobile/ios/throcc.xcodeproj -scheme throcc -configuration Release
    -destination 'generic/platform=iOS' -derivedDataPath mobile/ios/build -archivePath "$archive")
[ -z "${BUILD_NUMBER:-}" ] || build+=(CURRENT_PROJECT_VERSION="$BUILD_NUMBER")
if [ -n "${IOS_PROFILE_FILE:-}" ]; then
    profile=$(security cms -D -i "$IOS_PROFILE_FILE" | plutil -extract UUID raw -)
    profiles="$HOME/Library/Developer/Xcode/UserData/Provisioning Profiles"
    mkdir -p "$profiles"
    cp "$IOS_PROFILE_FILE" "$profiles/$profile.mobileprovision"
    build+=(CODE_SIGN_STYLE=Manual CODE_SIGN_IDENTITY="Apple Distribution"
        PROVISIONING_PROFILE_SPECIFIER="$profile")
else
    build+=(CODE_SIGNING_ALLOWED=NO)
fi
"${build[@]}" archive

if [ -n "${APP_STORE_KEY_FILE:-}" ]; then
    [ -n "${IOS_PROFILE_FILE:-}" ] || { echo "uploading needs IOS_PROFILE_FILE" >&2; exit 1; }
    cat >"$out/ExportOptions.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>method</key>
	<string>app-store-connect</string>
	<key>destination</key>
	<string>upload</string>
	<key>signingStyle</key>
	<string>manual</string>
	<key>provisioningProfiles</key>
	<dict>
		<key>cc.thro.throcc</key>
		<string>$profile</string>
	</dict>
	<key>manageAppVersionAndBuildNumber</key>
	<false/>
</dict>
</plist>
EOF
    xcodebuild -exportArchive -archivePath "$archive" -exportOptionsPlist "$out/ExportOptions.plist" \
        -exportPath "$out/export" -authenticationKeyPath "$APP_STORE_KEY_FILE" \
        -authenticationKeyID "$APP_STORE_KEY_ID" -authenticationKeyIssuerID "$APP_STORE_ISSUER"
    echo "uploaded $archive to App Store Connect"
else
    echo "built $archive"
fi
