#!/bin/bash
set -euo pipefail
umask 077
cd /data
exec 9>.gamecloud-world.lock
flock -w 20 9 || exit 75

marker=.gamecloud-idle-gate
properties=server.properties

players() {
  local response
  response=$(timeout 12 rcon-cli list)
  [[ $response =~ There\ are\ ([0-9]+)\ of\ a\ max\ of\ [0-9]+\ players\ online: ]] || return 15
  printf '%s' "${BASH_REMATCH[1]}"
}

release() {
  [[ -d $marker ]] || return 0
  local previous
  previous=$(cat "$marker/previous")
  [[ $previous == true || $previous == false ]]
  cp -p "$marker/whitelist.json" whitelist.json
  if [[ $1 == live ]]; then
    timeout 12 rcon-cli 'whitelist reload' >/dev/null
    if [[ $previous == false ]]; then timeout 12 rcon-cli 'whitelist off' >/dev/null; fi
  elif grep -q '^white-list=' "$properties"; then
    sed -i "s/^white-list=.*/white-list=$previous/" "$properties"
  else
    printf 'white-list=%s\n' "$previous" >>"$properties"
  fi
  rm -rf -- "$marker"
}

case "$1" in
  close)
    # Operators bypass the vanilla whitelist. Refuse automation on those worlds.
    if [[ -f ops.json ]] && [[ $(tr -d '[:space:]' <ops.json) != '[]' ]]; then
      echo 'Idle shutdown requires a world without Minecraft operators.' >&2; exit 16
    fi
    if grep -qi '^enforce-whitelist=true' "$properties"; then
      echo 'Idle admission requires whitelist enforcement without kicking existing players.' >&2; exit 16
    fi
    count=$(players)
    if [[ $count != 0 ]]; then
      release live
      printf 'BUSY\n'
      exit 0
    fi
    if [[ ! -d $marker ]]; then
      tmp=$marker.partial
      rm -rf -- "$tmp"
      mkdir -m 0700 "$tmp"
      previous=$(sed -n 's/^white-list=//p' "$properties" | head -n1)
      printf '%s\n' "${previous:-false}" >"$tmp/previous"
      if [[ -f whitelist.json ]]; then cp -p whitelist.json "$tmp/whitelist.json"
      else printf '[]\n' >"$tmp/whitelist.json"; fi
      mv "$tmp" "$marker"
    fi
    printf '[]\n' >whitelist.json
    timeout 12 rcon-cli 'whitelist reload' >/dev/null
    timeout 12 rcon-cli 'whitelist on' >/dev/null
    grep -qi '^white-list=true' "$properties"
    timeout 12 rcon-cli 'whitelist list' | grep -Fq 'There are no whitelisted players'
    # A login admitted before the gate closed cancels this shutdown.
    if [[ $(players) != 0 ]]; then
      release live
      printf 'BUSY\n'
    else
      printf 'CLOSED\n'
    fi
    ;;
  live|offline) release "$1" ;;
  *) exit 2 ;;
esac
