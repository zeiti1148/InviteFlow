#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
umask 077
dir=.local/web-demo
mkdir -p "$dir"
secrets="$dir/runtime.env"
if [ ! -f "$secrets" ]; then
  tmp=$(mktemp "$dir/env.XXXXXX")
  {
    echo "MYSQL_PASSWORD=$(openssl rand -hex 24)"
    echo "MYSQL_ROOT_PASSWORD=$(openssl rand -hex 24)"
    echo "INVITE_CODE_KEY=$(openssl rand -base64 32)"
  } >"$tmp"
  ln "$tmp" "$secrets" 2>/dev/null || test -f "$secrets"
  rm "$tmp"
fi
set -a
. "$secrets"
set +a
compose() {
  docker compose -p jiyao-demo -f infra/web-demo/compose.yaml "$@"
}
case "${1:-start}" in
  infra)
    compose up -d mysql redis namesrv
    # The broker image runs as rocketmq. Initialize permissions on this dedicated volume.
    compose run --rm --no-deps -u root --entrypoint sh broker -c 'chown rocketmq:rocketmq /home/rocketmq/store'
    compose up -d broker
    n=0
    until compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -h127.0.0.1 -u"$MYSQL_USER" -N -B "$MYSQL_DATABASE" -e "SHOW CREATE TABLE invite_outbox"' 2>/dev/null | grep -q ck_outbox_claim_aggregate; do
      n=$((n + 1))
      [ "$n" -lt 60 ] || {
        echo "MySQL migration 006 unavailable"
        exit 1
      }
      sleep 2
    done
    n=0
    until compose exec -T broker sh mqadmin updateTopic -n namesrv:9876 -b 127.0.0.1:11911 -t InviteWebDemo -r 4 -w 4 >"$dir/topic.log" 2>&1 && grep -q "success" "$dir/topic.log"; do
      n=$((n + 1))
      [ "$n" -lt 20 ] || {
        echo "Broker unavailable: $dir/topic.log"
        exit 1
      }
      sleep 2
    done
    ;;
  start)
    export INVITE_DB_PASSWORD="$MYSQL_PASSWORD" INVITE_DB_USER=invite_web INVITE_DB_PORT=18306
    export INVITE_REDIS_PORT=18379 INVITE_NAMESERVER=127.0.0.1:19876 INVITE_DISPLAY_ENABLED=true INVITE_LIMIT_ENABLED=true
    # Maven can repackage target/ while the demo is open. Keep each running jar immutable.
    built=target/hm-dianping-0.0.1-SNAPSHOT.jar
    digest=$(openssl dgst -sha256 "$built" | awk '{print $NF}')
    runtime="$dir/invite-$digest.jar"
    if [ ! -f "$runtime" ]; then
      tmp=$(mktemp "$dir/jar.XXXXXX")
      cp "$built" "$tmp"
      mv "$tmp" "$runtime"
    fi
    exec python3 scripts/web-demo-round.py start "$runtime"
    ;;
  code)
    case "${2:-}" in *[!0-9]* | '')
      echo 'Supply the requested phone number'
      exit 2
      ;;
    esac
    exec python3 scripts/web-demo-round.py code "$2"
    ;;
  reset | stop-app) exec python3 scripts/web-demo-round.py "$1" ;;
  stop) python3 scripts/web-demo-round.py stop-round && compose stop ;;
  *)
    echo 'Use infra, start, code PHONE, reset, stop-app or stop'
    exit 2
    ;;
esac
