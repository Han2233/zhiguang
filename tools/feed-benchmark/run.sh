#!/usr/bin/env bash
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")" && pwd)
repo=$(git -C "$here" rev-parse --show-toplevel)
for tool in docker mvn java python3; do
  command -v "$tool" >/dev/null || { echo "Required command missing: $tool" >&2; exit 1; }
done
run=$(mktemp -d "${TMPDIR:-/tmp}/zhg-feed-bench.XXXXXX")
project="$run/project"
mkdir -p "$project/src/main" "$project/src/test/java/com/tongji/bench"
cp "$repo/backend/pom.xml" "$project/"
cp -R "$repo/backend/src/main/java" "$project/src/main/"
cp "$here/FeedReadBenchmarkIT.java" "$project/src/test/java/com/tongji/bench/"
cat > "$run/settings.xml" <<'XML'
<settings><mirrors><mirror><id>central</id><mirrorOf>*</mirrorOf><url>https://repo.maven.apache.org/maven2</url></mirror></mirrors></settings>
XML
image=redis:7.4-alpine
container=$(docker run --pull=never --rm -d --cpus=1 --memory=96m --memory-swap=96m --pids-limit=128 \
  --user redis --cap-drop=ALL --security-opt=no-new-privileges --read-only \
  --tmpfs /data:rw,nosuid,nodev,noexec,size=8m --label zhiguang.qa=resume-feed-bench \
  -p 127.0.0.1::6379 "$image" redis-server --save '' --appendonly no --maxmemory 64mb --maxmemory-policy noeviction)
trap 'docker stop -t 1 "$container" >/dev/null' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
ZG_BENCH_PORT=$(docker port "$container" 6379/tcp | awk -F: 'NR==1{print $NF}')
ZG_BENCH_SHA=$(git -C "$repo" rev-parse HEAD)
ZG_BENCH_IMAGE=$(docker inspect --format '{{.Image}}' "$container")
ZG_BENCH_REDIS_VERSION=$(docker exec "$container" redis-server --version)
export ZG_BENCH_PORT ZG_BENCH_SHA ZG_BENCH_IMAGE ZG_BENCH_REDIS_VERSION
export ZG_BENCH_RESULT="$run/result.json"
echo "Temporary test project and results: $run"
cd "$project"
maven=(mvn -B -s "$run/settings.xml")
if [[ "${MAVEN_OFFLINE:-0}" == 1 ]]; then maven+=(-o); fi
"${maven[@]}" -Dtest=FeedReadBenchmarkIT test | tee "$run/test.log"
python3 "$here/summarize.py" "$ZG_BENCH_RESULT" > "$run/summary.json"
echo "Raw rounds: $ZG_BENCH_RESULT"
echo "Summary: $run/summary.json"
