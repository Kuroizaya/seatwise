#!/usr/bin/env sh
# Build, test and run Seatwise with only a JDK (21 or newer).
#   ./build.sh        compile + run the tests
#   ./build.sh run    compile + start the server on http://127.0.0.1:8090
set -e
cd "$(dirname "$0")"
rm -rf out
javac --release 21 -d out $(find src -name '*.java')
cp -r src/main/resources/static out/static
if [ "$1" = "run" ]; then exec java -cp out dev.haytame.seatwise.Main; fi
java -cp out dev.haytame.seatwise.SeatwiseTests
