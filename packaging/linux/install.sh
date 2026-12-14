#!/bin/sh
# Installs the Aurora TV server as a systemd service, or puts a new version in
# place. Run it as root from the unpacked release archive:
#
#   sudo ./install.sh
#
# The server runs as the system user "aurora" (made here if missing), which
# must be able to read the library: add it to the group that owns the files,
# or mount the share for it. ffmpeg is used for photographs and music; install
# it with the system's packages (apt install ffmpeg, dnf install ffmpeg, ...).
set -eu

here=$(cd "$(dirname "$0")" && pwd)
target=/opt/aurora-tv-server
unit=/etc/systemd/system/aurora-tv-server.service

if [ "$(id -u)" -ne 0 ]; then
    echo "Run this as root: sudo $0" >&2
    exit 1
fi
if ! id aurora >/dev/null 2>&1; then
    useradd --system --create-home --home-dir /var/lib/aurora --shell /usr/sbin/nologin aurora
fi

running=no
if systemctl is-active --quiet aurora-tv-server; then
    running=yes
    systemctl stop aurora-tv-server
fi
mkdir -p "$target"
install -m 0755 "$here/aurora-tv-server" "$target/aurora-tv-server"
# Whatever native-image left beside the executable goes with it.
for file in "$here"/*.so; do
    [ -e "$file" ] && install -m 0644 "$file" "$target/"
done
install -m 0644 "$here/aurora-tv-server.service" "$unit"
systemctl daemon-reload
systemctl enable aurora-tv-server >/dev/null
systemctl start aurora-tv-server

if [ "$running" = yes ]; then
    echo "Updated and restarted the Aurora TV server."
else
    echo "The Aurora TV server is running. Open http://$(hostname):8642/settings to add the library's folders."
    command -v ffmpeg >/dev/null 2>&1 || echo "ffmpeg is not installed; photographs and music need it."
fi
