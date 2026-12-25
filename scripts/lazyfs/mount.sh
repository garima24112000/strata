#!/bin/sh
# Mounts LazyFS inside the container of scripts/lazyfs.sh, again if it has died. What it had not synced is gone then.
set -eu
mounted=/mnt/lazyfs
below=/var/lib/lazyfs
fusermount3 -uz "$mounted" 2>/dev/null || true
mkdir -p "$mounted" "$below"
[ -p /run/lazyfs-commands ] || mkfifo /run/lazyfs-commands /run/lazyfs-finished
# The arguments of LazyFS's own mount-lazyfs.sh, single-threaded and in the foreground of this background job.
/lazyfs/lazyfs/build/lazyfs "$mounted" --config-path /lazyfs-scripts/lazyfs.toml -o allow_other -o modules=subdir -o subdir="$below" \
  -s -f >>/out/lazyfs.log 2>&1 </dev/null &
tries=0
until mountpoint -q "$mounted"; do
  tries=$((tries + 1))
  [ "$tries" -le 100 ] || { echo "lazyfs: not mounted after 10 s; see lazyfs.log" >&2; exit 1; }
  sleep 0.1
done
