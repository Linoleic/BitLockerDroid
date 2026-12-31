#!/bin/sh
# Exercise the packaged Android shell script with disposable proc/sys data.
set -eu
script=$(dirname "$0")/../../app/src/main/assets/recover_fuse.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
sed -e 's@/proc/self/mountinfo@table@g' -e 's@/proc/\$pid/cmdline@cmdline@g' \
    -e 's@/sys/fs/fuse/connections/\$minor/waiting@waiting@g' "$script" > "$tmp/recover"
cd "$tmp"

point=/storage/6C1E-A528
row="18294 232 0:341 / $point rw,nosuid,nodev,relatime shared:103 - fuse bitlocker rw,user_id=1023,group_id=1023,allow_other"
pidof() {
    case "$scenario" in
        live|other|unreadable) echo 42 ;;
        unknown) return 2 ;;
        *) return 1 ;;
    esac
}
timeout() {
    [ "$*" = "2 stat -f $point" ] || return 2
    case "$scenario" in
        healthy) return 0 ;;
        timeout) return 124 ;;
        denied) echo "stat: '$point': Permission denied" >&2; return 1 ;;
        replaced) echo "380 ${row#* }" > table ;;
        pending) echo 1 > waiting ;;
    esac
    echo "stat: '$point': Transport endpoint is not connected" >&2
    return 1
}
umount() {
    echo "$*" >> calls
    [ "$scenario" != busy ]
}

check() {
    scenario=$1
    shift
    echo "$row" > table
    echo 0 > waiting
    : > calls
    expected=""
    case "$scenario" in
        stale|other|suffix) expected="detached $point" ;;
        busy) expected="busy $point" ;;
        stacked) echo "380 ${row#* }" >> table ;;
        waiting) echo 2 > waiting ;;
        missing) rm waiting ;;
        foreign) sed 's/fuse bitlocker /fuse other /' table > new; mv new table ;;
        system) sed 's/fuse bitlocker /exfat bitlocker /' table > new; mv new table ;;
        bind) sed 's@ / /storage@ /subdir /storage@' table > new; mv new table ;;
        alias) sed 's@/storage/@/mnt/user/0/@' table > new; mv new table ;;
        unreadable) : > cmdline ;;
    esac
    case "$scenario" in
        live) printf 'bitlocker_fuse\000%s\000rw\000' "$point" > cmdline ;;
        other) printf 'bitlocker_fuse\000%s_2\000rw\000' "$point" > cmdline ;;
    esac
    result=$(set +eu; . ./recover)
    if [ "$result" != "$expected" ] || [ "$(cat calls)" != "${expected#* }" ]; then
        echo "$scenario failed: output=$result calls=$(cat calls)" >&2
        exit 1
    fi
}

for name in stale busy healthy timeout denied replaced pending stacked waiting missing \
            foreign system bind alias unreadable live other unknown; do
    check "$name"
done
check tracked "$point"
point=${point}_2
row=$(echo "$row" | sed 's/6C1E-A528/6C1E-A528_2/')
check suffix
echo "FUSE disconnected mount checks passed"
