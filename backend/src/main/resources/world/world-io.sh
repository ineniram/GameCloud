#!/bin/bash
set -euo pipefail
umask 077
mode=$1
token=$2
archive=/tmp/gamecloud-$token.tar.gz
[[ $token =~ ^[0-9a-f-]{36}$ ]]
exec 9>/data/.gamecloud-world.lock
flock -w 20 9 || exit 75
cd /data
case "$mode" in
  capture)
    running=$3
    limit=$4
    rawlimit=$5
    [[ -s world/level.dat ]] || { echo 'No Minecraft world exists.' >&2; exit 13; }
    trap 'rm -f "$archive.partial"' EXIT
    if [[ $running == yes ]]; then
      finish() {
        local status=$?
        rm -f "$archive.partial"
        timeout 15 rcon-cli save-on >&2 || status=14
        exit "$status"
      }
      trap finish EXIT
      timeout 15 rcon-cli save-off >&2
      timeout 60 rcon-cli 'save-all flush' >&2
    fi
    # GNU du reports file lengths; the controller independently checks every tar entry.
    bytes=$(du -sb world | cut -f1)
    [[ $bytes -le $rawlimit ]] || { echo 'World exceeds the expanded backup limit.' >&2; exit 15; }
    (ulimit -f "$(( (limit+1023)/1024 ))"; timeout 150 tar --exclude=world/session.lock \
      --exclude=world/.gamecloud-restored --sort=name -czf "$archive.partial" world)
    [[ $(stat -c%s "$archive.partial") -le $limit ]]
    mv -f "$archive.partial" "$archive"
    ;;
  restore)
    checksum=$3
    replace=$4
    [[ $checksum =~ ^[0-9a-f]{64}$ ]]
    stage="/data/.gamecloud-stage-$token"
    rollback="/data/.gamecloud-rollback-$token"
    if [[ -f world/.gamecloud-restored ]] && grep -Fxq "$token" world/.gamecloud-restored; then
      rm -rf -- "$stage" "$rollback"
      exit 0
    fi
    if [[ -e world && $replace != yes ]]; then
      echo 'World already exists. Explicit replacement confirmation is required.' >&2
      exit 16
    fi
    [[ $(sha256sum "$archive" | cut -d' ' -f1) == "$checksum" ]]
    finish() {
      local status=$?
      if [[ ! -e world && -d $rollback ]]; then mv -- "$rollback" world; fi
      if [[ $status != 0 ]]; then rm -rf -- "$stage"; fi
      exit "$status"
    }
    trap finish EXIT
    rm -rf -- "$stage"
    mkdir -m 0700 "$stage"
    timeout 150 tar --no-same-owner --no-same-permissions --no-xattrs --no-acls --no-selinux -xzf "$archive" -C "$stage"
    [[ -s $stage/world/level.dat ]]
    printf '%s\n' "$token" >"$stage/world/.gamecloud-restored"
    chown -R "$(if [[ -d world ]]; then stat -c '%u:%g' world; else printf '1000:1000'; fi)" "$stage/world"
    if [[ -e world ]]; then
      [[ ! -e $rollback ]]
      mv -- world "$rollback"
    fi
    mv -- "$stage/world" world
    rm -rf -- "$stage" "$rollback"
    ;;
  *) exit 2 ;;
esac
