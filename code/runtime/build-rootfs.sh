#!/bin/sh
# Builds the Linux userland the app runs Claude Code in: Debian (trixie) with Python, git and a few
# packages, packed as one tar.xz (unpacked by the app on first launch; Claude Code itself is
# downloaded then, with claude-update).
# usage: build-rootfs.sh <aarch64|x86_64> <out.tar.xz>   (as root: debootstrap sets file owners)
set -eu
ARCH=$1
OUT=$(realpath "$2")
DEBIAN=trixie
PACKAGES="bash,python3,git,ripgrep,fd-find,curl,less,ca-certificates,tzdata,busybox-static,procps,openssh-client"
MIRROR=https://deb.debian.org/debian
# What the app's apt installs from later (fast from China, works anywhere).
APP_MIRROR=https://mirrors.aliyun.com/debian
APP_SEC_MIRROR=https://mirrors.aliyun.com/debian-security

case $ARCH in
    aarch64) DEB_ARCH=arm64; QEMU_ARCH=aarch64 ;;
    x86_64) DEB_ARCH=amd64; QEMU_ARCH=x86_64 ;;
    *) echo "unknown arch $ARCH" >&2; exit 1 ;;
esac

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
root=$work/root
mkdir -p "$root"

SCRIPT=""
if [ ! -e "/usr/share/debootstrap/scripts/$DEBIAN" ] && [ -e /usr/share/debootstrap/scripts/sid ]; then
    SCRIPT=/usr/share/debootstrap/scripts/sid
fi

host=$(uname -m)
if [ "$host" = "$ARCH" ]; then
    debootstrap --variant=minbase --arch="$DEB_ARCH" --include="$PACKAGES" \
        "$DEBIAN" "$root" "$MIRROR" ${SCRIPT:+"$SCRIPT"}
else
    debootstrap --variant=minbase --arch="$DEB_ARCH" --foreign --include="$PACKAGES" \
        "$DEBIAN" "$root" "$MIRROR" ${SCRIPT:+"$SCRIPT"}
    copied_qemu=""
    if ! grep -q 'flags:.*F' "/proc/sys/fs/binfmt_misc/qemu-${QEMU_ARCH}" 2>/dev/null; then
        qemu_bin=$(command -v "qemu-${QEMU_ARCH}-static")
        cp "$qemu_bin" "$root/usr/bin/"
        copied_qemu="$root/usr/bin/$(basename "$qemu_bin")"
    fi
    chroot "$root" /debootstrap/debootstrap --second-stage
    [ -n "$copied_qemu" ] && rm -f "$copied_qemu"
fi

cat > "$root/etc/apt/sources.list" <<EOF
deb $APP_MIRROR $DEBIAN main contrib non-free non-free-firmware
deb $APP_MIRROR $DEBIAN-updates main contrib non-free non-free-firmware
deb $APP_SEC_MIRROR $DEBIAN-security main contrib non-free non-free-firmware
EOF

# Android's kernel restricts non-root socket/file access inside chroot, so apt's _apt sandbox user
# cannot download packages reliably.
mkdir -p "$root/etc/apt/apt.conf.d"
cat > "$root/etc/apt/apt.conf.d/99android-chroot" <<'EOF'
APT::Sandbox::User "root";
EOF

grep -qxF /bin/bash "$root/etc/shells" || echo /bin/bash >> "$root/etc/shells"
sed -i 's|^\(root:[^:]*:[^:]*:[^:]*:[^:]*:[^:]*:\).*|\1/bin/bash|' "$root/etc/passwd"

# Debian packages fd as fdfind; expose fd too for tools expecting it.
mkdir -p "$root/usr/local/bin"
ln -sf /usr/bin/fdfind "$root/usr/local/bin/fd"

# Claude Code is not in it: the app installs it from Anthropic's releases with claude-update on
# first launch, and claude-update updates it, the only place it comes from.
cat > "$root/usr/local/bin/claude-update" <<'UPDATE'
#!/bin/sh
# claude-update [version]: puts that version of Claude Code (the latest when none is given) in
# /usr/local/bin/claude, checked against its release manifest. App updates leave it.
set -eu
B=https://downloads.claude.ai/claude-code-releases
V=${1:-$(curl -fsSL "$B/latest")}
case $(uname -m) in aarch64|arm64) P=linux-arm64 ;; *) P=linux-x64 ;; esac
sum=$(curl -fsSL "$B/$V/manifest.json" | python3 -c "import json,sys; print(json.load(sys.stdin)['platforms']['$P']['checksum'])")
trap 'rm -f /tmp/claude.new' EXIT
curl -fL -o /tmp/claude.new "$B/$V/$P/claude"
echo "$sum  /tmp/claude.new" | sha256sum -c -
chmod 755 /tmp/claude.new
/tmp/claude.new --version
mv -f /tmp/claude.new /usr/local/bin/claude
UPDATE
chmod 755 "$root/usr/local/bin/claude-update"

rm -rf "$root/var/cache/apt/archives/"*.deb "$root/var/cache/apt/archives/partial/"* "$root/var/lib/apt/lists/"*
rm -rf "$root/dev/"* "$root/proc/"* "$root/sys/"* "$root/tmp/"* "$root/run/"*
rm -f "$root/etc/resolv.conf"
tar --numeric-owner --hard-dereference -C "$root" -cf - . | xz -T0 -6 > "$OUT"
ls -l "$OUT"
