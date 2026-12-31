# Run in the global mount namespace. Arguments are mounts still tracked by
# the app: their final sync result must go through checked unmount instead.
export LC_ALL=C
set -f

no_owner() {
    pids=$(pidof bitlocker_fuse libbitlocker_fuse.so)
    case $? in
        1) [ -z "$pids" ]; return ;;
        0) [ -n "$pids" ] || return 1 ;;
        *) return 1 ;;
    esac
    for pid in $pids; do
        args=$(tr "\000" "\n" < "/proc/$pid/cmdline") || return 1
        [ -n "$args" ] || return 1
        printf "%s\n" "$args" | grep -Fxq "$point"
        [ $? = 1 ] || return 1
    done
}

unchanged() {
    no_owner || return 1
    waiting=$(cat "/sys/fs/fuse/connections/$minor/waiting" 2>/dev/null) || return 1
    [ "$waiting" = 0 ] || return 1
    # A stacked mount, a replacement (even with a recycled FUSE minor),
    # or a read error must prevent unmount.
    current=$(grep -F " $point " /proc/self/mountinfo) || return 1
    [ "$current" = "$record" ]
}

grep -E '^[0-9]+ [0-9]+ 0:[0-9]+ / /storage/[A-Z0-9]{4}-[A-Z0-9]{4}(_[0-9]+)? .* - fuse bitlocker ' /proc/self/mountinfo |
while IFS= read -r record; do
    read -r id parent dev root point rest <<EOF
$record
EOF
    minor=${dev#0:}
    for tracked in "$@"; do
        [ "$tracked" != "$point" ] || continue 2
    done
    unchanged || continue
    # Android toybox stat returns the same exit code for many errors.
    # A timeout, a permission error or a slow filesystem is not ENOTCONN.
    diagnostic=$(timeout 2 stat -f "$point" 2>&1)
    [ $? = 1 ] || continue
    [ "$diagnostic" = "stat: '$point': Transport endpoint is not connected" ] || continue
    unchanged || continue
    if umount "$point"; then
        echo "detached $point"
    else
        echo "busy $point"
    fi
done
