#!/usr/bin/env bash
set -euo pipefail

if [[ ${1:-} != baseline && ${1:-} != candidate ]]; then
  echo 'Usage: reading-load.sh baseline|candidate [Maven options…]' >&2
  exit 2
fi
mode=$1
shift

here=$(cd "$(dirname "$0")" && pwd)
backend=$(cd "${ZHI_BACKEND_DIR:-$here/../../backend}" && pwd)
mvn -B -f "$backend/pom.xml" -Dtest=RagPipelineTest test "$@" >&2

report="$backend/target/surefire-reports/TEST-com.tongji.llm.rag.RagPipelineTest.xml"
classpath=$(python3 - "$report" <<'PY'
import sys
from pathlib import Path
from xml.etree import ElementTree

report = Path(sys.argv[1])
properties = ElementTree.parse(report).getroot()
for name in ("surefire.test.class.path", "java.class.path"):
    prop = properties.find(f"./properties/property[@name='{name}']")
    if prop is not None and prop.get("value"):
        print(prop.attrib["value"])
        break
else:
    sys.exit("Surefire report did not contain a test class path")
PY
)
dispatch=false
if [[ $mode == candidate ]]; then
  dispatch=true
fi

if [[ -n ${JAVA_HOME:-} ]]; then
  java="$JAVA_HOME/bin/java"
  javac="$JAVA_HOME/bin/javac"
else
  java=java
  javac=javac
fi
work=$(mktemp -d "$backend/target/reading-load.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
"$javac" --release 21 -encoding UTF-8 -proc:none -cp "$classpath" -d "$work" "$here/ReadingLoad.java"
"$java" -Ddispatch.enabled="$dispatch" -Dmock.db.ms="${DB_MS:-15}" -Dmock.model.ms="${MODEL_MS:-65}" \
  -XX:+EnableDynamicAgentLoading -cp "$work:$classpath" com.tongji.llm.rag.ReadingLoad
