#!/usr/bin/env bash
# Verify a published JOSM plugin release end-to-end:
#   1. Stable "latest" URL on GitHub Releases resolves to a real jar
#   2. Manifest in that jar has the expected Plugin-Version (not a git hash)
#   3. Mandatory manifest fields are present
#
# Usage:
#   ./verify-release.sh [vX.Y.Z]
#
# If no version is given, just verifies "latest" resolves and dumps the manifest.

set -euo pipefail

# Read plugin name from build.gradle (the value of josm { pluginName = '...' })
PLUGIN_NAME="$(grep -E "^\s*pluginName\s*=" build.gradle | head -1 | sed -E "s/.*=\s*'([^']+)'.*/\1/")"
if [ -z "$PLUGIN_NAME" ]; then
    echo "ERROR: could not extract pluginName from build.gradle" >&2
    exit 1
fi

# Read owner from build.gradle website() entry
OWNER="$(grep -E "website\(" build.gradle | head -1 | sed -E "s|.*github.com/([^/]+)/.*|\1|")"
if [ -z "$OWNER" ]; then
    echo "ERROR: could not extract owner from build.gradle website() URL" >&2
    exit 1
fi

URL="https://github.com/$OWNER/$PLUGIN_NAME/releases/latest/download/$PLUGIN_NAME.jar"
EXPECTED_VERSION="${1:-}"

echo "Plugin:  $PLUGIN_NAME"
echo "Owner:   $OWNER"
echo "URL:     $URL"
[ -n "$EXPECTED_VERSION" ] && echo "Expect:  Plugin-Version: ${EXPECTED_VERSION#v}"
echo

# 1. Stable URL resolves
echo "==> Checking URL resolves..."
TMPJAR="$(mktemp --suffix=.jar)"
trap 'rm -f "$TMPJAR"' EXIT
if ! curl -sLfo "$TMPJAR" "$URL"; then
    echo "FAIL: could not download jar from $URL" >&2
    exit 1
fi
SIZE=$(wc -c < "$TMPJAR")
echo "    OK ($SIZE bytes)"
echo

# 2. Dump manifest
echo "==> Manifest:"
unzip -p "$TMPJAR" META-INF/MANIFEST.MF | sed 's/^/    /'
echo

# 3. Check mandatory fields
echo "==> Checking mandatory manifest fields..."
MANIFEST=$(unzip -p "$TMPJAR" META-INF/MANIFEST.MF)
for FIELD in Plugin-Class Plugin-Description Plugin-Mainversion Plugin-Version Plugin-Minimum-Java-Version; do
    if ! echo "$MANIFEST" | grep -q "^$FIELD:"; then
        echo "    MISSING: $FIELD" >&2
        exit 1
    fi
    VALUE=$(echo "$MANIFEST" | grep "^$FIELD:" | sed "s/^$FIELD: //")
    echo "    OK   $FIELD: $VALUE"
done
echo

# 3b. Java floor matches build.gradle (minJavaVersion); JOSM refuses the plugin on older Java
EXPECTED_JAVA="$(grep -E "^\s*minJavaVersion\s*=" build.gradle | head -1 | sed -E "s/.*=\s*([0-9]+).*/\1/")"
ACTUAL_JAVA=$(echo "$MANIFEST" | grep "^Plugin-Minimum-Java-Version:" | sed "s/^Plugin-Minimum-Java-Version: //" | tr -d '\r')
if [ -n "$EXPECTED_JAVA" ] && [ "$ACTUAL_JAVA" != "$EXPECTED_JAVA" ]; then
    echo "FAIL: Plugin-Minimum-Java-Version is '$ACTUAL_JAVA', expected '$EXPECTED_JAVA' (build.gradle minJavaVersion)" >&2
    exit 1
fi
echo "==> Plugin-Minimum-Java-Version matches build.gradle: $ACTUAL_JAVA"
echo

# 4. Version matches expected (if provided)
if [ -n "$EXPECTED_VERSION" ]; then
    EXPECTED_BARE="${EXPECTED_VERSION#v}"
    ACTUAL=$(echo "$MANIFEST" | grep "^Plugin-Version:" | sed "s/^Plugin-Version: //")
    if [ "$ACTUAL" != "$EXPECTED_BARE" ]; then
        echo "FAIL: Plugin-Version is '$ACTUAL', expected '$EXPECTED_BARE'" >&2
        echo "      (Likely the release workflow didn't set RELEASE_VERSION from the tag.)" >&2
        exit 1
    fi
    echo "==> Plugin-Version matches expected: $ACTUAL"
fi

echo
echo "All checks passed."
