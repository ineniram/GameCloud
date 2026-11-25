#!/bin/bash
set -euo pipefail
action=$1
mapfile -t params < <(printf '%s' "$2" | base64 -d)
container=gamecloud-minecraft
helper() {
  docker run --rm --network none --memory 256m --pids-limit 32 \
    --security-opt no-new-privileges --mount type=volume,source=gamecloud-world,target=/data \
    --mount type=bind,source=/var/lib/gamecloud/world-io.sh,target=/world-io.sh,readonly \
    --mount type=bind,source=/var/lib/gamecloud/transfers,target=/tmp \
    --entrypoint bash itzg/minecraft-server:java21 /world-io.sh "$@"
}
exec 9>/var/lib/gamecloud/world-agent.lock
flock -w 25 9 || exit 75
find /var/lib/gamecloud/transfers -maxdepth 1 -type f -name 'gamecloud-*.tar.gz*' -mmin +15 -delete
docker inspect "$container" >/dev/null 2>&1 || exit 75
if [[ $action == start ]]; then
  if [[ $(docker inspect -f '{{.State.Running}}' "$container") == false ]]; then
    docker run --rm --network none --memory 128m --pids-limit 16 \
      --mount type=volume,source=gamecloud-world,target=/data \
      --mount type=bind,source=/var/lib/gamecloud/idle-io.sh,target=/idle.sh,readonly \
      --entrypoint bash itzg/minecraft-server:java21 /idle.sh offline
  fi
  docker start "$container" >/dev/null
  systemctl restart --no-block gamecloud-console.service
  exit 0
fi
if [[ $action == idleClose || $action == idleRelease ]]; then
  mode=close
  if [[ $action == idleRelease ]]; then mode=live; fi
  docker exec "$container" bash -c "$(cat /var/lib/gamecloud/idle-io.sh)" gamecloud-idle "$mode"
  exit $?
fi
token=${params[0]}
[[ $token =~ ^[0-9a-f-]{36}$ ]]
transfer=/var/lib/gamecloud/transfers/gamecloud-$token.tar.gz
remote=/tmp/gamecloud-$token.tar.gz
case "$action" in
  capture)
    if [[ $(docker inspect -f '{{.State.Running}}' "$container") == true ]]; then
      docker exec "$container" bash -c "$(cat /var/lib/gamecloud/world-io.sh)" gamecloud capture \
        "$token" yes "${params[1]}" "${params[2]}" >&2
      docker cp "$container:$remote" "$transfer"
      docker exec "$container" rm -f "$remote"
    else
      helper capture "$token" no "${params[1]}" "${params[2]}" >&2
    fi
    printf '%s %s\n' "$(stat -c%s "$transfer")" "$(sha256sum "$transfer" | cut -d' ' -f1)"
    ;;
  upload)
    trap 'rm -f "$transfer"' EXIT
    [[ $(sha256sum "$transfer" | cut -d' ' -f1) == "${params[2]}" ]]
    checksum=$(openssl dgst -sha256 -binary "$transfer" | base64 -w0)
    curl --silent --fail --max-time 140 --proto '=https' --upload-file "$transfer" \
      -H 'If-None-Match: *' -H 'Content-Type: application/gzip' -H "x-amz-checksum-sha256: $checksum" \
      "${params[1]}" >/dev/null
    ;;
  restore)
    [[ $(docker inspect -f '{{.State.Running}}' "$container") == false ]] || exit 17
    trap 'rm -f "$transfer"' EXIT
    curl --silent --fail --max-time 140 --proto '=https' --max-filesize "${params[4]}" \
      --output "$transfer" "${params[1]}"
    helper restore "$token" "${params[2]}" "${params[3]}"
    ;;
  *) exit 2 ;;
esac
