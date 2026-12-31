#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${COMPILE:?Set COMPILE to the Fabric development classpath}"
mkdir -p work dist
build=$(mktemp -d work/build.XXXXXX)
mkdir -p "$build"/{classes/META-INF/{jars,licenses},decoder}
javac -J-XX:ActiveProcessorCount=2 -proc:none --release 25 -encoding UTF-8 -classpath "$COMPILE:audio/lib/jlayer.jar" \
    -d "$build/classes" src/stillwave/*.java audio/src/stillwave/*.java live/src/stillwave/*.java
printf '%s\n' '{"schemaVersion":1,"id":"stillwave_jlayer","version":"1.0.1","name":"JLayer","license":"LGPL-2.1-or-later","environment":"client"}' > "$build/decoder/fabric.mod.json"
nested="$build/classes/META-INF/jars/jlayer.jar"
cp audio/lib/jlayer.jar "$nested"
# Stable archive entry times let the offline updater verify a rebuilt release.
stamp=2026-12-31T00:00:00Z
jar --update --date="$stamp" --file "$nested" -C "$build/decoder" fabric.mod.json
cp audio/lib/{NOTICE.txt,LGPL-2.1.txt} "$build/classes/META-INF/licenses/"
cp audio/lib/jlayer-sources.jar "$build/classes/META-INF/licenses/jlayer-sources.zip"
cp LICENSE "$build/classes/META-INF/licenses/MIT.txt"
cp fabric.mod.json "$build/classes/"
jar --create --date="$stamp" --file dist/stillwave-audio-1.2.1.jar -C "$build/classes" . -C art/pack . -C resources .
sha256sum dist/stillwave-audio-1.2.1.jar
