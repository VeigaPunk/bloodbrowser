#!/bin/sh
# Tests the core against a real engine: core/test.sh RUN_DIR PROGRAM EXTENSIONS_DIR [TEST]
# JSON_JAR is org.json's jar, which Android has built in.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
out=${OUT:-/tmp/out}
mkdir -p "$out"
javac -Xlint:all,-serial,-deprecation -Werror -d "$out" -cp "$JSON_JAR" "$here"/src/app/bloodbrowser/core/*.java "$here"/test/CoreTest.java
exec java -cp "$out:$JSON_JAR:$here/resources" CoreTest "$@"
