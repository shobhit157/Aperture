#!/usr/bin/env bash
# tools/bots.sh — B4a: run Aperture bots as Docker containers on this laptop.
# Each bot = one container + one folder (its "disk") that survives stop/start.
#
#   SERVER=<EC2-IP> tools/bots.sh create 4   make bot-0 … bot-3
#   tools/bots.sh down bot-3                 closed the app (clean stop)
#   tools/bots.sh up bot-3                   came back
#   tools/bots.sh crash bot-3                power cut (no clean shutdown)
#   SERVER=<IP> tools/bots.sh recreate bot-3 new image / new server IP, same folder
#   tools/bots.sh delete bot-3 [--purge]     remove (--purge also deletes its folder)
#   tools/bots.sh list                       state, memory, folder size
#   tools/bots.sh logs bot-3 [lines]         last log lines (default 80)
#   tools/bots.sh follow bot-3               live log
set -euo pipefail

IMAGE="${IMAGE:-dummy-client:latest}"
SERVER="${SERVER:-}"                                 # EC2 public IP (changes after every EC2 start)
PORT="${PORT:-30000}"
BOTS_DIR="${BOTS_DIR:-/mnt/e/aperture-bots}"         # one folder per bot lives here
SEEDS_FILE="${SEEDS_FILE:-$BOTS_DIR/seeds.env}"      # never commit this file
KEYFILE_BOTS="${KEYFILE_BOTS:-bot-0 bot-1}"          # no seed -> key file on disk, like a real user
SIZE_MULT="${BOT_FILE_SIZE_MULTIPLIER:-30}"          # large test file = 10 MB x 30 = 300 MB
JAVA_HEAP="${JAVA_HEAP:-128m}"
MEM="${MEM:-512m}"                                   # whole container: Java + peer-app
STOP_GRACE="${STOP_GRACE:-15}"                       # seconds for a clean stop

die() { echo "bots.sh: $*" >&2; exit 1; }
need_name() { [[ "${1:-}" =~ ^bot-[0-9]+$ ]] || die "give a bot name like bot-3"; }
exists() { docker container inspect "$1" >/dev/null 2>&1; }
need_server() { [ -n "$SERVER" ] || die "set SERVER=<EC2 public IP>, e.g. SERVER=1.2.3.4 tools/bots.sh create 4"; }

seed_for() {   # prints the bot's seed, making one the first time
  local name="$1"
  mkdir -p "$BOTS_DIR"; touch "$SEEDS_FILE"; chmod 600 "$SEEDS_FILE" 2>/dev/null || true
  local s; s=$(grep -m1 "^$name=" "$SEEDS_FILE" | cut -d= -f2- || true)
  if [ -z "$s" ]; then
    s=$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')
    echo "$name=$s" >> "$SEEDS_FILE"
  fi
  echo "$s"
}

run_bot() {
  local name="$1" dir="$BOTS_DIR/$1"
  mkdir -p "$dir"
  local env=(-e "BOT_NAME=$name" -e "PEER_DATA_DIR=/data" -e "BOT_KEEP_FILES=false"
             -e "BOT_FILE_SIZE_MULTIPLIER=$SIZE_MULT" -e "JAVA_TOOL_OPTIONS=-Xmx$JAVA_HEAP")
  if [[ " $KEYFILE_BOTS " == *" $name "* ]]; then
    echo "  $name: no seed -> key file in $dir"
  else
    env+=(-e "PEER_KEY_SEED=$(seed_for "$name")")
  fi
  docker run -d --name "$name" --label aperture.bot=1 --restart no \
    --memory "$MEM" --stop-timeout "$STOP_GRACE" \
    -w /data -v "$dir:/data" "${env[@]}" \
    --entrypoint java "$IMAGE" \
    -cp /app/app.jar com.shobhit.Network_lab.Client "$SERVER" "$PORT" --bot >/dev/null
  echo "  $name started ($IMAGE -> $SERVER:$PORT)"
}

cmd="${1:-}"; shift || true
case "$cmd" in
  create)
    need_server; n="${1:-}"; [[ "$n" =~ ^[0-9]+$ ]] || die "usage: create <count>"
    for ((i = 0; i < n; i++)); do
      if exists "bot-$i"; then echo "  bot-$i already exists (use up/recreate)"; else run_bot "bot-$i"; fi
    done ;;
  up)      need_name "${1:-}"; docker start "$1" >/dev/null && echo "  $1 is back" ;;
  down)    need_name "${1:-}"; docker stop -t "$STOP_GRACE" "$1" >/dev/null && echo "  $1 closed the app (clean stop)" ;;
  crash)   need_name "${1:-}"; docker kill "$1" >/dev/null && echo "  $1 crashed (SIGKILL, no clean shutdown)" ;;
  recreate)
    need_server; need_name "${1:-}"
    docker rm -f "$1" >/dev/null 2>&1 || true; run_bot "$1"; echo "  (folder kept: same key, same saved transfers)" ;;
  delete)
    need_name "${1:-}"; docker rm -f "$1" >/dev/null 2>&1 || true; echo "  $1 removed"
    if [ "${2:-}" = "--purge" ]; then rm -rf "${BOTS_DIR:?}/$1"; echo "  $1 folder deleted (new identity next time)"; fi ;;
  list)
    docker ps -a --filter label=aperture.bot=1 --format 'table {{.Names}}\t{{.Status}}\t{{.Image}}'
    echo; echo "Memory (running bots):"
    docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}\t{{.CPUPerc}}' \
      $(docker ps -q --filter label=aperture.bot=1) 2>/dev/null || echo "  none running"
    echo; echo "Folders:"; du -sh "$BOTS_DIR"/bot-* 2>/dev/null || echo "  none yet" ;;
  logs)    need_name "${1:-}"; docker logs --tail "${2:-80}" "$1" 2>&1 ;;
  follow)  need_name "${1:-}"; docker logs -f --tail 20 "$1" 2>&1 ;;
  *) sed -n '2,15p' "$0"; exit 1 ;;
esac
