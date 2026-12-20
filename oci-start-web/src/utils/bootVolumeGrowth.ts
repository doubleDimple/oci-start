// Keep the script inspectable. The only value from the page is a validated capacity.
// Each entry is a complete Bash statement so the clipboard contains one runnable line.
export function bootVolumeGrowth(targetGb: number | undefined) {
  if (!targetGb || targetGb <= 0 || !Number.isSafeInteger(targetGb) || !Number.isSafeInteger(targetGb * 1024 ** 3)) return null
  const commands = [
    'set -euo pipefail',
    'export LC_ALL=C PATH=/usr/sbin:/usr/bin:/sbin:/bin',
    'fail() { echo "$*" >&2; exit 1; }',
    `target=${targetGb}`,
    'root=$(readlink -f "$(findmnt -nro SOURCE /)")',
    'fs=$(findmnt -nro FSTYPE /)',
    '[[ $fs == ext4 || $fs == xfs ]] || fail "Unsupported root filesystem: $fs"',
    'type=$(lsblk -ndo TYPE "$root")',
    'native=0',
    'if [[ -f /etc/oracle-release && -x /usr/libexec/oci-growfs ]]; then native=1; fi',
    '[[ $type == part || ( $type == lvm && $native == 1 ) ]] || fail "Unsupported root device: $root"',
    'tree=$(lsblk -srno TYPE,NAME "$root")',
    'if grep -qEv "^(part|lvm|disk) " <<< "$tree"; then fail "Unsupported disk layout"; fi',
    'disk=$(sed -n "s/^disk //p" <<< "$tree")',
    '[[ $disk =~ ^[[:alnum:]_.-]+$ ]] || fail "Expected a single root disk"',
    'dev=/dev/$disk',
    'expected=$((target * 1024 * 1024 * 1024))',
    'size() { lsblk -bdno SIZE "$dev"; }',
    'echo "Root: $root ($fs), disk: $dev, target: ${target}G"',
    'if (( $(size) < expected )); then scan=/sys/class/block/$disk/device/rescan; [[ -w $scan ]] || fail "Rescan unavailable. Check the disk in OCI."; dd iflag=direct if="$dev" of=/dev/null count=1; echo 1 > "$scan"; for i in {1..10}; do (( $(size) >= expected )) && break; sleep 1; done; fi',
    '[[ $(size) == "$expected" ]] || fail "Disk size does not match target. Check the instance and OCI volume, then retry."',
    'if (( native )); then /usr/libexec/oci-growfs -y; lsblk "$dev"; df -hT /; exit 0; fi',
    'part=/sys/class/block/${root##*/}',
    'num=$(cat "$part/partition")',
    'start=$(cat "$part/start")',
    // Linux reports sysfs start and size in units of 512 bytes, including on 4K devices.
    'for sibling in /sys/class/block/"$disk"/*/start; do [[ -r $sibling ]] || fail "Cannot verify partition layout"; (( $(cat "$sibling") <= start )) || fail "Another partition follows $root"; done',
    'gap() { echo $((expected / 512 - start - $(cat "$part/size"))); }',
    'tool=resize2fs; pkg=e2fsprogs',
    'if [[ $fs == xfs ]]; then tool=xfs_growfs; pkg=xfsprogs; fi',
    'packages=()',
    'if (( $(gap) > 2048 )) && ! command -v growpart >/dev/null; then packages+=(cloud-guest-utils); fi',
    'if ! command -v "$tool" >/dev/null; then packages+=("$pkg"); fi',
    'if (( ${#packages[@]} )); then command -v apt-get >/dev/null || fail "Install ${packages[*]} or equivalent tools first"; apt-get update; DEBIAN_FRONTEND=noninteractive apt-get install -y "${packages[@]}"; fi',
    'command -v "$tool" >/dev/null || fail "Missing $tool"',
    'if (( $(gap) > 2048 )); then growpart "$dev" "$num"; for i in {1..5}; do (( $(gap) <= 2048 )) && break; sleep 1; done; fi',
    '(( $(gap) <= 2048 )) || fail "Kernel still reports the old partition size. Check lsblk before retrying."',
    'if [[ $fs == ext4 ]]; then resize2fs "$root"; else xfs_growfs -d /; fi',
    'lsblk "$dev"',
    'df -hT /',
  ]
  const script = commands.join('; ').replace(/'/g, "'\\''")
  return `(runner=; if [ "$(id -u)" != 0 ]; then runner=sudo; fi; $runner bash -c '${script}')`
}
