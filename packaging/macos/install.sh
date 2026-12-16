#!/bin/sh
# Installs the Aurora TV server to start whenever you are logged in, or puts a
# new version in place. Run it as yourself, not with sudo, from the unpacked
# release archive:
#
#   ./install.sh
#
# ffmpeg is used for photographs and music: brew install ffmpeg.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
target="$HOME/Library/Application Support/Aurora TV server"
agent="$HOME/Library/LaunchAgents/aurora.tv-server.plist"
domain="gui/$(id -u)"

if [ "$(id -u)" -eq 0 ]; then
    echo "Run this as yourself, without sudo: the server runs as the user who installs it." >&2
    exit 1
fi

launchctl bootout "$domain/aurora.tv-server" 2>/dev/null || true
mkdir -p "$target" "$HOME/Library/LaunchAgents" "$HOME/Library/Logs"
cp "$here/aurora-tv-server" "$target/aurora-tv-server"
chmod 0755 "$target/aurora-tv-server"
for file in "$here"/*.dylib; do
    [ -e "$file" ] && cp "$file" "$target/"
done
# A download is quarantined by macOS, which would refuse to start it unsigned.
xattr -dr com.apple.quarantine "$target" 2>/dev/null || true
sed "s|HOME/|$HOME/|g" "$here/aurora-tv-server.plist" > "$agent"
launchctl bootstrap "$domain" "$agent"

echo "The Aurora TV server is running. Open http://$(hostname):8642/settings to add the library's folders."
command -v ffmpeg >/dev/null 2>&1 || [ -x /opt/homebrew/bin/ffmpeg ] || echo "ffmpeg is not installed; photographs and music need it: brew install ffmpeg"
echo "To remove it: launchctl bootout $domain/aurora.tv-server; rm \"$agent\"; rm -r \"$target\""
