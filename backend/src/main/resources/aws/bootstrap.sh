#!/bin/bash
set -euo pipefail
exec > >(tee -a /var/log/gamecloud-bootstrap.log /dev/console) 2>&1

deadline=$(date -u -d '@__DEADLINE__' '+%Y-%m-%d %H:%M:%S UTC')
cat >/etc/systemd/system/gamecloud-expire.service <<'UNIT'
[Unit]
Description=End the GameCloud lease
[Service]
Type=oneshot
ExecStart=/usr/sbin/shutdown -h now
UNIT
cat >/etc/systemd/system/gamecloud-expire.timer <<UNIT
[Unit]
Description=GameCloud lease deadline
[Timer]
OnCalendar=$deadline
Persistent=true
[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
systemctl enable --now gamecloud-expire.timer

dnf install -y docker
install -d -m 0700 /var/lib/gamecloud /var/lib/gamecloud/transfers
printf '%s' '__WORLD_IO__' | base64 -d >/var/lib/gamecloud/world-io.sh
printf '%s' '__WORLD_AGENT__' | base64 -d >/var/lib/gamecloud/world-agent
printf '%s' '__IDLE_IO__' | base64 -d >/var/lib/gamecloud/idle-io.sh
chmod 0700 /var/lib/gamecloud/world-agent
ssm_minimum=3.3.2746.0
ssm_compatible() {
  local installed
  installed=$(rpm -q --queryformat '%{VERSION}' amazon-ssm-agent) || return 1
  [[ $(printf '%s\n' "$ssm_minimum" "$installed" | sort -V | head -n 1) == "$ssm_minimum" ]]
}
if ! ssm_compatible; then
  dnf install -y https://s3.us-east-1.amazonaws.com/amazon-ssm-us-east-1/latest/linux_amd64/amazon-ssm-agent.rpm
fi
ssm_compatible
systemctl enable amazon-ssm-agent
systemctl restart amazon-ssm-agent
install -d -m 0755 /etc/docker
printf '%s\n' '{"shutdown-timeout":85}' >/etc/docker/daemon.json
systemctl enable --now docker
docker volume create --label dev.gamecloud.managed=true gamecloud-world
docker create --name gamecloud-minecraft --restart no \
  --label dev.gamecloud.managed=true --stop-timeout 75 \
  --publish 25565:25565 --mount type=volume,source=gamecloud-world,target=/data \
  --memory __LIMIT__m --memory-swap __LIMIT__m --cpus 2 --pids-limit 512 \
  --security-opt no-new-privileges --log-opt max-size=5m --log-opt max-file=2 \
  --env EULA=TRUE --env TYPE=VANILLA --env VERSION=__VERSION__ --env MEMORY=__MEMORY__M \
  --env ENABLE_RCON=true --env MAX_PLAYERS=__MAX_PLAYERS__ --env ONLINE_MODE=true --env ENABLE_WHITELIST=true \
  --env ENFORCE_WHITELIST=false --env WHITELIST=__PLAYERS__ --env STOP_DURATION=60 \
  itzg/minecraft-server:java21
cat >/etc/systemd/system/gamecloud-console.service <<'UNIT'
[Unit]
Description=Minecraft console stream
After=docker.service
Requires=docker.service
[Service]
ExecStart=/usr/bin/docker logs --tail 50 --follow gamecloud-minecraft
Restart=on-failure
RestartSec=10
StandardOutput=journal+console
StandardError=journal+console
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable gamecloud-console.service
