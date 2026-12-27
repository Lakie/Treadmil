#!/bin/bash
# Treadmill companion installer for Raspberry Pi 4 (Raspberry Pi OS Bookworm Lite, 64-bit).
# Idempotent: safe to run again after `git pull` — it only changes what differs.
#
#   sudo ./install.sh [--skip-apt] [--no-network] [--no-hdmi-force] [--hostname NAME] [--overlay]
#
# What it does (details: companion/README.md):
#   packages (Xorg, Chromium, GStreamer, PipeWire, avahi, unattended-upgrades), user "companion",
#   files to /opt/companion, /etc/companion/companion.conf (kept if present), systemd units,
#   HDMI forced to 1280x720 without a monitor, uinput, static address on the direct link, mDNS.
set -euo pipefail

SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PREFIX=/opt/companion
CONF_DIR=/etc/companion
CONF="$CONF_DIR/companion.conf"
USER_NAME=companion

SKIP_APT=0
NETWORK=1
HDMI_FORCE=1
OVERLAY=0
NEW_HOSTNAME=treadmill-companion

usage() {
    sed -n '2,12p' "$0"
    exit "${1:-0}"
}

while [ $# -gt 0 ]; do
    case "$1" in
        --skip-apt) SKIP_APT=1 ;;
        --no-network) NETWORK=0 ;;
        --no-hdmi-force) HDMI_FORCE=0 ;;
        --overlay) OVERLAY=1 ;;
        --hostname)
            NEW_HOSTNAME="${2:?--hostname needs a value}"
            # RFC 1123 label: also keeps the value safe for sed and /etc/hosts below.
            if ! [[ "$NEW_HOSTNAME" =~ ^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$ ]]; then
                echo "bad --hostname: lowercase letters, digits and '-', 1..63 chars" >&2
                exit 2
            fi
            shift ;;
        --keep-hostname) NEW_HOSTNAME="" ;;
        -h|--help) usage 0 ;;
        *) echo "unknown option: $1" >&2; usage 2 ;;
    esac
    shift
done

log() { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33mwarning:\033[0m %s\n' "$*" >&2; }
REBOOT_NEEDED=0

[ "$(id -u)" -eq 0 ] || { echo "run as root: sudo $0" >&2; exit 1; }

if [ -r /etc/os-release ]; then
    # shellcheck source=/dev/null
    . /etc/os-release
    [ "${VERSION_CODENAME:-}" = bookworm ] || warn "tested on Debian/Raspberry Pi OS bookworm, this is ${VERSION_CODENAME:-unknown}"
fi
[ "$(uname -m)" = aarch64 ] || warn "expected a 64-bit OS (aarch64), got $(uname -m)"
grep -q "Raspberry Pi 4" /proc/device-tree/model 2>/dev/null || warn "not a Raspberry Pi 4: $(tr -d '\0' < /proc/device-tree/model 2>/dev/null || echo unknown)"

# Install $2 to $3 with mode $1 only if the content differs. Returns 0 if it changed something.
put() {
    local mode="$1" src="$2" dst="$3"
    if [ -f "$dst" ] && cmp -s "$src" "$dst"; then
        return 1
    fi
    install -D -m "$mode" "$src" "$dst"
    echo "    installed $dst"
    return 0
}

# Same as put, but from stdin.
put_text() {
    local mode="$1" dst="$2" tmp
    tmp="$(mktemp)"
    cat > "$tmp"
    if put "$mode" "$tmp" "$dst"; then rm -f "$tmp"; return 0; fi
    rm -f "$tmp"
    return 1
}

# ---- 1. packages ----------------------------------------------------------------------------
if [ "$SKIP_APT" -eq 0 ]; then
    log "packages"
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -q
    browser_pkg=chromium
    if ! apt-cache policy chromium 2>/dev/null | grep -q 'Candidate: [0-9]'; then
        browser_pkg=chromium-browser
    fi
    apt-get install -y -q --no-install-recommends \
        xserver-xorg-core xserver-xorg-input-libinput xinit x11-xserver-utils \
        "$browser_pkg" fonts-noto-core fonts-noto-color-emoji \
        gstreamer1.0-tools gstreamer1.0-plugins-base gstreamer1.0-plugins-good \
        gstreamer1.0-plugins-bad gstreamer1.0-pulseaudio gstreamer1.0-x \
        pipewire pipewire-pulse wireplumber pulseaudio-utils libspa-0.2-bluetooth bluez \
        avahi-daemon python3 unattended-upgrades
fi

# ---- 2. user --------------------------------------------------------------------------------
log "user $USER_NAME"
if ! id "$USER_NAME" >/dev/null 2>&1; then
    useradd --create-home --shell /usr/sbin/nologin --comment "Treadmill companion" "$USER_NAME"
fi
for group in video render input audio bluetooth; do
    getent group "$group" >/dev/null && usermod -aG "$group" "$USER_NAME"
done
# User services (PipeWire) run even before the kiosk session starts.
loginctl enable-linger "$USER_NAME"
systemctl --global enable pipewire.socket pipewire-pulse.socket wireplumber.service >/dev/null 2>&1 || \
    warn "could not enable PipeWire user units globally"

# ---- 3. files -------------------------------------------------------------------------------
log "files in $PREFIX"
for f in companion-session companion-stream companion-control; do
    put 0755 "$SRC/bin/$f" "$PREFIX/bin/$f" || true
done
while IFS= read -r -d '' f; do
    rel="${f#"$SRC/control/"}"
    put 0644 "$f" "$PREFIX/control/$rel" || true
done < <(find "$SRC/control/companion_control" -name '*.py' -print0)

if [ ! -f "$CONF" ]; then
    install -D -m 0644 "$SRC/config/companion.conf" "$CONF"
    echo "    installed $CONF"
else
    put 0644 "$SRC/config/companion.conf" "$CONF.dist" >/dev/null || true
    echo "    kept $CONF (defaults of this version: $CONF.dist)"
fi
# Pairing token: generate once, keep afterwards.
if ! grep -q '^COMPANION_TOKEN=' "$CONF"; then
    printf '\n# Pairing token (CompanionConfig.token on the console).\nCOMPANION_TOKEN=\n' >> "$CONF"
fi
if grep -qx 'COMPANION_TOKEN=' "$CONF"; then
    token="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
    sed -i "s/^COMPANION_TOKEN=\$/COMPANION_TOKEN=$token/" "$CONF"
    echo "    generated COMPANION_TOKEN in $CONF"
fi
chmod 0640 "$CONF"
chgrp "$USER_NAME" "$CONF"

# shellcheck source=config/companion.conf
. "$CONF"
if [ "${COMPANION_LISTEN:-}" = 0.0.0.0 ]; then
    warn "COMPANION_LISTEN=0.0.0.0 in $CONF: the stream is open to the whole Wi-Fi. Fine for spike C4 only;"
    warn "for the product set COMPANION_LISTEN=${COMPANION_DIRECT_ADDR%/*} (direct link)."
fi

install -d -o "$USER_NAME" -g "$USER_NAME" -m 0700 "$(dirname "$COMPANION_PROFILE_DIR")"
install -d -o "$USER_NAME" -g "$USER_NAME" -m 0700 "$COMPANION_PROFILE_DIR"

# ---- 4. audio, input, X ---------------------------------------------------------------------
log "PipeWire null sink, uinput, X"
put 0644 "$SRC/pipewire/10-companion-sink.conf" /etc/pipewire/pipewire.conf.d/10-companion-sink.conf || true
if put 0644 "$SRC/udev/60-companion-uinput.rules" /etc/udev/rules.d/60-companion-uinput.rules; then
    udevadm control --reload-rules || true
fi
echo uinput | put_text 0644 /etc/modules-load.d/companion.conf || true
modprobe uinput || warn "modprobe uinput failed"
udevadm trigger --subsystem-match=misc --sysname-match=uinput || true

# Listen on the direct-link address even while the cable is unplugged (gst tcpserversink too).
if echo 'net.ipv4.ip_nonlocal_bind = 1' | put_text 0644 /etc/sysctl.d/60-companion.conf; then
    sysctl -q -p /etc/sysctl.d/60-companion.conf || true
fi

# Rootless Xorg started from a systemd unit (not from a console login).
put_text 0644 /etc/X11/Xwrapper.config <<'EOF' || true
allowed_users=anybody
needs_root_rights=no
EOF

# ---- 5. HDMI forced on at the stream size (no monitor attached) -----------------------------
CMDLINE=/boot/firmware/cmdline.txt
[ -f "$CMDLINE" ] || CMDLINE=/boot/cmdline.txt
if [ "$HDMI_FORCE" -eq 1 ] && [ -f "$CMDLINE" ]; then
    want="video=HDMI-A-1:${COMPANION_WIDTH}x${COMPANION_HEIGHT}@60D"
    if ! grep -qF "$want" "$CMDLINE"; then
        log "kernel cmdline: $want"
        cp -n "$CMDLINE" "$CMDLINE.companion-backup" || true
        # Single line; replace an older video=HDMI-A-1:... if present.
        sed -i -E "s/ ?video=HDMI-A-1:[^ ]*//; 1 s/\$/ $want/" "$CMDLINE"
        REBOOT_NEEDED=1
    fi
fi

# ---- 6. systemd -----------------------------------------------------------------------------
log "systemd units"
units_changed=0
for u in companion-session companion-stream companion-control; do
    put 0644 "$SRC/systemd/$u.service" "/etc/systemd/system/$u.service" && units_changed=1
done
put 0644 "$SRC/systemd/companion-watchdog.conf" /etc/systemd/system.conf.d/companion-watchdog.conf && REBOOT_NEEDED=1
if [ "$units_changed" -eq 1 ]; then
    systemctl daemon-reload
fi
systemctl enable companion-session.service companion-stream.service companion-control.service >/dev/null

# ---- 7. network: direct link + mDNS ---------------------------------------------------------
if [ "$NETWORK" -eq 1 ]; then
    log "network: $COMPANION_DIRECT_IFACE = $COMPANION_DIRECT_ADDR (direct link to the console)"
    if command -v nmcli >/dev/null 2>&1; then
        if ! nmcli -t -f NAME connection show | grep -qx companion-direct; then
            nmcli connection add type ethernet con-name companion-direct ifname "$COMPANION_DIRECT_IFACE" >/dev/null
        fi
        # No gateway, no DNS: the Pi goes online over its own Wi-Fi; the console keeps its own.
        nmcli connection modify companion-direct \
            ipv4.method manual ipv4.addresses "$COMPANION_DIRECT_ADDR" ipv4.never-default yes \
            ipv4.gateway "" ipv4.dns "" ipv6.method link-local \
            connection.autoconnect yes connection.autoconnect-priority 100
    else
        warn "nmcli not found: configure $COMPANION_DIRECT_ADDR on $COMPANION_DIRECT_IFACE yourself"
    fi

    if [ "${COMPANION_DIRECT_DHCP:-0}" = 1 ]; then
        [ "$SKIP_APT" -eq 1 ] || apt-get install -y -q dnsmasq
        peer="${COMPANION_DIRECT_ADDR%/*}"
        peer="${peer%.*}.1"
        if put_text 0644 /etc/dnsmasq.d/companion-direct.conf <<EOF; then
# One address for the console on the direct link. No router, no DNS (port=0 disables DNS).
port=0
interface=$COMPANION_DIRECT_IFACE
bind-interfaces
dhcp-range=$peer,$peer,255.255.255.0,12h
dhcp-option=3
dhcp-option=6
EOF
            systemctl restart dnsmasq || true
        fi
        systemctl enable dnsmasq >/dev/null 2>&1 || true
    fi

    if [ -n "$NEW_HOSTNAME" ] && [ "$(hostname)" != "$NEW_HOSTNAME" ]; then
        log "hostname $NEW_HOSTNAME (mDNS: $NEW_HOSTNAME.local)"
        old="$(hostname)"
        hostnamectl set-hostname "$NEW_HOSTNAME"
        sed -i -E "s/^(127\.0\.1\.1[[:space:]]+).*/\1$NEW_HOSTNAME/" /etc/hosts
        grep -q "^127\.0\.1\.1" /etc/hosts || echo "127.0.1.1 $NEW_HOSTNAME" >> /etc/hosts
        echo "    was: $old"
    fi
    sed -e "s#<port>5601</port>#<port>$COMPANION_CONTROL_PORT</port>#" \
        -e "s#stream=5600#stream=$COMPANION_STREAM_PORT#" \
        "$SRC/avahi/treadmill-companion.service" \
        | put_text 0644 /etc/avahi/services/treadmill-companion.service || true
    # mDNS only where it is needed (the direct link by default), not on the home network.
    AVAHI_CONF=/etc/avahi/avahi-daemon.conf
    if [ -f "$AVAHI_CONF" ] && [ -n "${COMPANION_MDNS_IFACES:-}" ]; then
        if grep -qE '^#?allow-interfaces=' "$AVAHI_CONF"; then
            sed -i -E "s/^#?allow-interfaces=.*/allow-interfaces=$COMPANION_MDNS_IFACES/" "$AVAHI_CONF"
        else
            sed -i "/^\[server\]/a allow-interfaces=$COMPANION_MDNS_IFACES" "$AVAHI_CONF"
        fi
        systemctl try-restart avahi-daemon >/dev/null 2>&1 || true
    fi
    systemctl enable avahi-daemon >/dev/null 2>&1 || true
fi

# ---- 8. security updates (Debian security + Raspberry Pi archive, which ships Chromium) -----
log "unattended-upgrades"
put_text 0644 /etc/apt/apt.conf.d/52companion-unattended <<'EOF' || true
Unattended-Upgrade::Origins-Pattern {
    "origin=Debian,codename=${distro_codename}-security,label=Debian-Security";
    "origin=Raspberry Pi Foundation,codename=${distro_codename}";
};
Unattended-Upgrade::Automatic-Reboot "false";
EOF
put_text 0644 /etc/apt/apt.conf.d/20auto-upgrades <<'EOF' || true
APT::Periodic::Update-Package-Lists "1";
APT::Periodic::Unattended-Upgrade "1";
EOF

# ---- 9. optional read-only root -------------------------------------------------------------
if [ "$OVERLAY" -eq 1 ]; then
    if ! mountpoint -q "$(dirname "$COMPANION_PROFILE_DIR")"; then
        echo "refusing --overlay: $(dirname "$COMPANION_PROFILE_DIR") is not a separate mount," >&2
        echo "the Google login would be lost on every reboot. See README.md, 'Read-only root'." >&2
        exit 1
    fi
    log "read-only root (overlayfs) via raspi-config"
    # Updates written into the overlay vanish at reboot and only wear the card: switch them off
    # (update manually: disable overlay -> apt full-upgrade -> enable overlay, see README).
    systemctl disable --now apt-daily.timer apt-daily-upgrade.timer >/dev/null 2>&1 || true
    raspi-config nonint do_overlayfs 0
    REBOOT_NEEDED=1
fi

# ---- done -----------------------------------------------------------------------------------
if [ "$REBOOT_NEEDED" -eq 1 ]; then
    log "done; reboot needed: sudo reboot"
else
    log "done; (re)starting services"
    systemctl restart companion-session.service companion-stream.service companion-control.service
fi
echo "stream:  tcp://$(hostname).local:$COMPANION_STREAM_PORT  (MPEG-TS; test: ffplay -fflags nobuffer tcp://<pi>:$COMPANION_STREAM_PORT)"
echo "control: $(hostname).local:$COMPANION_CONTROL_PORT  (JSON lines, companion/PROTOCOL.md)"
echo "pairing token for the console (CompanionConfig.token): sudo grep COMPANION_TOKEN $CONF"
