#!/usr/bin/env bash
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")" && pwd)
repo=$(git -C "$here" rev-parse --show-toplevel)
run=$(mktemp -d "${TMPDIR:-/tmp}/zg-replay.XXXXXX")
echo "Experiment directory: $run"
# Never use an external Docker host, the application's config or its Maven output.
unset DOCKER_HOST DOCKER_TLS_VERIFY DOCKER_CERT_PATH
[[ $(docker context inspect --format '{{.Endpoints.docker.Host}}') == unix://* ]] || exit 1
project="$run/project"
mkdir -p "$project/src/main" "$project/src/test/java/com/tongji/counter/event" "$project/src/test/resources"
cp "$repo/backend/pom.xml" "$project/"
cp -R "$repo/backend/src/main/java" "$project/src/main/"
cp "$here/CounterReplayIT.java" "$repo/backend/src/test/java/com/tongji/counter/event/CounterRebuildConsumerTest.java" \
  "$project/src/test/java/com/tongji/counter/event/"
echo '<configuration><root level="OFF"/></configuration>' > "$project/src/test/resources/logback-test.xml"
cat > "$run/settings.xml" <<'XML'
<settings><mirrors><mirror><id>central</id><mirrorOf>*</mirrorOf><url>https://repo.maven.apache.org/maven2</url></mirror></mirrors></settings>
XML
cd "$project"
maven=(mvn -q -B -s "$run/settings.xml")
if [[ "${MAVEN_OFFLINE:-1}" == 1 ]]; then maven+=(-o); fi
"${maven[@]}" test-compile
redis_id=
kafka_id=
shadow_id=
cleanup() {
  if [[ -n "$kafka_id" ]]; then docker rm -fv "$kafka_id" >/dev/null || true; fi
  if [[ -n "$shadow_id" ]]; then docker rm -fv "$shadow_id" >/dev/null || true; fi
  if [[ -n "$redis_id" ]]; then docker rm -fv "$redis_id" >/dev/null || true; fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
export REPLAY_SHADOW REPLAY_RUN REPLAY_PORT REPLAY_REDIS REPLAY_SHA REPLAY_OUT
REPLAY_RUN=$(python3 -c 'import base64,uuid;print(base64.urlsafe_b64encode(uuid.uuid4().bytes).decode().rstrip("="))')
REPLAY_PORT=$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])')
REPLAY_SHA=$(git -C "$repo" rev-parse HEAD)
REPLAY_OUT="$run/result.json"
flags=(--pull=never --rm -d --label "zhiguang.replay=$REPLAY_RUN" --security-opt=no-new-privileges)
redis_id=$(docker run "${flags[@]}" --memory=96m --cpus=1 --user redis --tmpfs /data:size=8m \
  -p 127.0.0.1::6379 redis:7.4-alpine redis-server --save '' --appendonly no)
REPLAY_REDIS=$(docker port "$redis_id" 6379/tcp | awk -F: 'NR==1{print $NF}')
shadow_id=$(docker run "${flags[@]}" --memory=96m --cpus=1 --user redis --tmpfs /data:size=8m \
  -p 127.0.0.1::6379 redis:7.4-alpine redis-server --save '' --appendonly no)
REPLAY_SHADOW=$(docker port "$shadow_id" 6379/tcp | awk -F: 'NR==1{print $NF}')
for i in {1..30}; do
  if docker exec "$shadow_id" redis-cli -n 15 SET replay:owner "$REPLAY_RUN" | grep -q OK; then break; fi
  sleep 0.2
done
for i in {1..30}; do
  if docker exec "$redis_id" redis-cli SET replay:owner "$REPLAY_RUN" | grep -q OK; then break; fi
  sleep 0.2
done
kafka_id=$(docker run "${flags[@]}" --memory=640m --cpus=2 \
  -p "127.0.0.1:$REPLAY_PORT:9092" -e CLUSTER_ID="$REPLAY_RUN" \
  -e KAFKA_HEAP_OPTS='-Xms128m -Xmx256m' -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller \
  -e KAFKA_LISTENERS='PLAINTEXT://:9092,CONTROLLER://:9093,INTERNAL://:9094' \
  -e KAFKA_ADVERTISED_LISTENERS="PLAINTEXT://127.0.0.1:$REPLAY_PORT,INTERNAL://localhost:9094" \
  -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP='CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT,INTERNAL:PLAINTEXT' \
  -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER -e KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL \
  -e KAFKA_CONTROLLER_QUORUM_VOTERS='1@localhost:9093' -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 \
  -e KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0 -e KAFKA_AUTO_CREATE_TOPICS_ENABLE=false apache/kafka:3.9.1)
if ! "${maven[@]}" -Dtest=CounterRebuildConsumerTest,CounterReplayIT test | tee "$run/test.log"; then
  docker logs "$kafka_id" > "$run/kafka.log" 2>&1 || true
  exit 1
fi
echo "Measurements: $REPLAY_OUT"
python3 - "$REPLAY_OUT" <<'PY'
import json,sys
results=json.load(open(sys.argv[1]))
for name, row in results['checks'].items():
    print('PASS' if row['passed'] else 'FAIL', name, row['observed'], 'expected', row['expected'])
if not all(r['passed'] for r in results['checks'].values()):
    print('Measurements completed. Reliability checks FAILED.')
    sys.exit(2)
PY
