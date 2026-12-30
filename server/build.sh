#!/usr/bin/env sh
# Build the Java server with nothing but a JDK: fetch the one dependency, compile, jar.
set -eu
cd "$(dirname "$0")"
SQLITE_VERSION=3.49.1.0
mkdir -p lib out/main out/test
if [ ! -f "lib/sqlite-jdbc-$SQLITE_VERSION.jar" ]; then
  curl -sfL -o "lib/sqlite-jdbc-$SQLITE_VERSION.jar" \
    "https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/$SQLITE_VERSION/sqlite-jdbc-$SQLITE_VERSION.jar"
fi
CP="lib/sqlite-jdbc-$SQLITE_VERSION.jar"
javac --release 21 -Xlint:all -Werror -d out/main $(find src/main/java -name '*.java')
printf 'Main-Class: dev.raga.bourse.Main\nClass-Path: lib/sqlite-jdbc-%s.jar\n' "$SQLITE_VERSION" > out/MANIFEST.MF
jar --create --file bourse.jar --manifest out/MANIFEST.MF -C out/main .

if [ "${1:-}" = "test" ]; then
  javac --release 21 -cp "out/main:$CP" -d out/test $(find src/test/java -name '*.java')
  java -cp "out/main:out/test:$CP" dev.raga.bourse.ServerTests
fi
