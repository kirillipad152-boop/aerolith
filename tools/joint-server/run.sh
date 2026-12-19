#!/usr/bin/env bash
# Run from any directory. Inputs: a tested Aerolith candidate JAR with MechanicalJoints, an
# installed Minecraft 26.3/NeoForge 26.3.0.118 server, a brand-new (nonexistent) test directory.
# No installation/mod/world is changed. Requires JAVA_HOME pointing to a JDK 25 installation.
set -euo pipefail
[[ $# -eq 3 ]] || { echo "Usage: $0 CANDIDATE.jar SERVER_INSTALL NEW_DIR" >&2; exit 2; }
: "${JAVA_HOME:?Set JAVA_HOME to JDK 25}"
jar=$(realpath "$1")
server=$(realpath "$2")
fresh=$(realpath -m "$3")
src=$(cd "$(dirname "$0")" && pwd)
name=libraries/net/neoforged/neoforge/26.3.0.118/unix_args.txt
[[ -f "$jar" && -f "$server/$name" && ! -e "$fresh" ]] ||
    { echo "Missing JAR or NeoForge .118; output path must not already exist." >&2; exit 2; }
grep -qx 'eula=true' "$server/eula.txt" || { echo "First accept the Minecraft EULA yourself in the server installation." >&2; exit 2; }
mkdir -p "$fresh"/{classes,mods}
libdir=$(realpath "$server/libraries")
ln -s "$libdir" "$fresh/libraries"
cp "$server/eula.txt" "$fresh/eula.txt"
cp "$jar" "$fresh/mods/aerolith.jar"
cp="$jar:$(find "$libdir" -name '*.jar' | grep -vE '/net/minecraft/server/|/installertools/' | paste -sd:)"
"$JAVA_HOME/bin/javac" -proc:none -cp "$cp" -d "$fresh/classes" "$src/Harness.java"
"$JAVA_HOME/bin/jar" cf "$fresh/mods/harness.jar" -C "$fresh/classes" . -C "$src" META-INF
cat > "$fresh/server.properties" <<'PROPS'
server-ip=127.0.0.1
server-port=0
online-mode=false
level-type=minecraft\:flat
generate-structures=false
spawn-monsters=false
difficulty=peaceful
view-distance=6
simulation-distance=6
level-seed=1
pause-when-empty-seconds=-1
PROPS
cd "$fresh"
timeout 240 "$JAVA_HOME/bin/java" -Xms384m -Xmx1400m @"$name" nogui >server.log 2>&1
grep '^PASS ' joint-harness.txt || { echo 'Failed; see server.log' >&2; exit 1; }
