#!/bin/sh
# 由 PostgreSQL 调用，把归档写入独立的 POSIX 灾备卷。
set -eu
umask 077

archive_dir=$1
source_file=$2
wal_name=$3

case "$wal_name" in
    *[!A-Za-z0-9.]*) exit 1 ;;
esac
if ! printf '%s\n' "$wal_name" | LC_ALL=C grep -Eq '^([0-9A-F]{24}(\.partial|\.[0-9A-F]{8}\.backup)?|[0-9A-F]{8}\.history)$'; then
    printf '无效的 PostgreSQL 归档文件名 %s\n' "$wal_name" >&2
    exit 1
fi

destination="$archive_dir/$wal_name"
if [ ! -e "$destination" ]; then
    pending=$(mktemp "$archive_dir/.${wal_name}.XXXXXX")
    trap 'rm -f -- "$pending"' EXIT
    cp -- "$source_file" "$pending"
    sync -d "$pending"
    # 同一归档文件重试时保留已落盘的对象，再比对字节。
    if ! ln -- "$pending" "$destination" && [ ! -f "$destination" ]; then
        exit 1
    fi
fi

if ! cmp -s -- "$source_file" "$destination"; then
    printf 'PostgreSQL 归档文件字节不一致 %s\n' "$wal_name" >&2
    exit 1
fi
sync -f "$archive_dir"
