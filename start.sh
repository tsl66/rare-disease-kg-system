#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
mkdir -p out
javac -encoding UTF-8 -d out src/main/java/com/rarekg/*.java
echo
echo "Starting Java backend... Open http://127.0.0.1:8080/"
exec java -cp out com.rarekg.App
