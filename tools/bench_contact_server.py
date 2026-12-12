#!/usr/bin/env python3
"""Dedicated 26.3 load test with 2,048 real Aerolith crafts, in a NEW disposable world.

Run from an environment with JAVA_HOME (Java 25) and a NeoForge 26.3.0.118
server installed in the target directory (libraries and user_jvm_args.txt
only). Accept the Minecraft EULA in that directory yourself. Example:
  python3 tools/bench_contact_server.py /path/to/new-server mod.jar -- \
    /path/to/java @user_jvm_args.txt @libraries/net/neoforged/neoforge/26.3.0.118/unix_args.txt nogui

Run the same command with the base and candidate JARs in separate fresh
directories. Never run this on a real world. The native contact benchmark
covers sustained moving contacts; this fixture measures real Minecraft
entities, plot/chunk overhead, landing impacts and settling at natural 20 Hz.
Set AEROLITH_BENCH_SCENE=dense for adjacent columns, plus optionally
AEROLITH_PROFILE=1 AEROLITH_CONTACT_PROFILE=1 in a separate topology run.
For exact Minecraft state parity, use AEROLITH_BENCH_VERIFY=1,
AEROLITH_TICK_BUDGET_MS=0 and pass -Daerolith.syncPhysics=true to Java.
This is a fixed-step correctness check, NOT a TPS benchmark.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import queue
import re
import shutil
import subprocess
import threading
import time

# One deliberate 10-second real-time window covering contact and settling, not a tick sprint.
VERIFY = os.environ.get("AEROLITH_BENCH_VERIFY") == "1"
TICKS = 32 if VERIFY else 200
SIZE = 16
LAYERS = 8
BODIES = SIZE * SIZE * LAYERS
FLOOR = -56
DENSE = os.environ.get("AEROLITH_BENCH_SCENE") == "dense"


def fixture(directory, jar):
    if (directory / "world").exists() or (directory / "server.properties").exists():
        raise SystemExit("Use a fresh dedicated server directory (no world or server.properties).")
    if not (directory / "eula.txt").is_file() or "eula=true" not in (directory / "eula.txt").read_text().splitlines():
        raise SystemExit("Accept the Minecraft EULA yourself in this disposable server directory first.")
    mods = directory / "mods"
    mods.mkdir(exist_ok=True)
    if any(mods.iterdir()):
        raise SystemExit("Use an empty mods directory to isolate the test.")
    shutil.copyfile(jar, mods / jar.name)
    (directory / "server.properties").write_text(
        "server-ip=127.0.0.1\nserver-port=0\nonline-mode=false\n"
        "level-type=minecraft\\:flat\ngenerate-structures=false\n"
        "spawn-monsters=false\ndifficulty=peaceful\nview-distance=6\nsimulation-distance=6\n"
        "max-tick-time=-1\nsync-chunk-writes=false\nfunction-permission-level=4\nlevel-seed=1\n")
    pack = directory / "world/datapacks/contact_bench"
    fn = pack / "data/aerobench/function"
    fn.mkdir(parents=True)
    (pack / "pack.mcmeta").write_text(json.dumps({"pack": {"min_format": [121, 0],
                                                             "max_format": [121, 0],
                                                             "description": "Aerolith benchmark"}}))
    build = []
    go = []
    for layer in range(LAYERS):
        for x in range(SIZE):
            for z in range(SIZE):
                # Aligned columns guarantee body-to-body contacts without relying on edge overlap.
                stride = 1 if DENSE else 2
                x1, z1 = x * stride, z * stride
                at = f"{x1} {FLOOR + 3 + layer * 2} {z1}"
                build.append(f"setblock {at} minecraft:oak_planks")
                go.append(f"aerolith assemble {at} {at}")
    for name, commands in {
        "build": [f"fill -16 {FLOOR} -16 47 {FLOOR} 47 minecraft:smooth_stone", *build],
        "go": go,
        # Functions suppress command feedback. Ask for timings from the real console after the marker.
        "impact": ["say AEROBENCH_IMPACTS"],
        "finish": (["tick freeze"] if VERIFY else []) + ["say AEROBENCH_FINISHED"],
    }.items():
        (fn / f"{name}.mcfunction").write_text("\n".join(commands) + "\n")


def measure(directory, command):
    proc = subprocess.Popen(command, cwd=directory, text=True, bufsize=1,
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    lines = queue.Queue()

    def read():
        with (directory / "aerobench-console.log").open("w") as log:
            for line in proc.stdout:
                log.write(line)
                log.flush()
                lines.put(line.rstrip())
        lines.put(None)

    threading.Thread(target=read, daemon=True).start()

    def wait(pattern, timeout=180, collect=None):
        deadline = time.monotonic() + timeout
        while True:
            left = deadline - time.monotonic()
            if left <= 0:
                raise TimeoutError(pattern)
            try:
                line = lines.get(timeout=left)
            except queue.Empty as exc:
                raise TimeoutError(f"Waiting for {pattern}; see aerobench-console.log") from exc
            if line is None:
                raise RuntimeError("Server exited. See aerobench-console.log")
            if collect is not None:
                collect.append(line)
            if re.search(pattern, line):
                return line

    def send(*cmds):
        proc.stdin.write("\n".join(cmds) + "\n")
        proc.stdin.flush()

    def confirm(*cmds, collect=None):
        send(*cmds, "say AEROBENCH_READY")
        wait(r"\[Server\].*AEROBENCH_READY", collect=collect)

    try:
        wait(r"Done \(")
        confirm("forceload add -32 -32 63 63")
        time.sleep(8)
        confirm("function aerobench:build", "tick freeze", "function aerobench:go",
                "scoreboard objectives add aerobench dummy",
                "execute store result score #crafts aerobench if entity @e[type=aerolith:craft]")
        send("scoreboard players get #crafts aerobench")
        actual = wait(r"#crafts has \d+ \[aerobench\]")
        if f"has {BODIES} [aerobench]" not in actual:
            raise RuntimeError(f"Scene did not contain {BODIES} crafts: {actual}")
        # Leave several full frozen server ticks after assembly. Otherwise the command thread
        # can reset counters inside the same main-thread tick that created all 2,048 crafts.
        time.sleep(2)
        report = []
        impact = []
        send("aerolith perf reset", f"schedule function aerobench:finish {TICKS}t",
             *([] if VERIFY else ["schedule function aerobench:impact 60t"]), "tick unfreeze")
        if not VERIFY:
            wait(r"\[Server\].*AEROBENCH_IMPACTS")
            confirm("aerolith perf", collect=impact)
        wait(r"\[Server\].*AEROBENCH_FINISHED")
        confirm("tick query", "aerolith perf", collect=report)
        found = [s for s in report if re.search(r"Average (?:time per tick|tick time)|P50|server\.\w+", s)]
        if not any("server.tick " in s for s in found) or not any("server.native-step " in s for s in found):
            raise RuntimeError(f"No valid server and physics timers in console: {report}")
        confirm("execute store result score #retained aerobench if entity @e[type=aerolith:craft]",
                f"execute store result score #landed aerobench if entity @e[type=aerolith:craft,x=-16,y={FLOOR-1},z=-16,dx=64,dy=2,dz=64]")
        send("scoreboard players get #retained aerobench", "scoreboard players get #landed aerobench")
        retained = int(re.search(r"#retained has (\d+)", wait(r"#retained has \d+"))[1])
        landed = int(re.search(r"#landed has (\d+)", wait(r"#landed has \d+"))[1])
        if retained != BODIES or landed == 0:
            raise RuntimeError(f"Invalid impact scene: {retained} retained, {landed} reached the floor")
        result = {"timers": found, "impact_timers": [s for s in impact if re.search(r"server\.\w+", s)],
                  "retained": retained, "reached_floor": landed}
        if VERIFY:
            snapshot = []
            confirm("execute as @e[type=aerolith:craft] run data get entity @s", collect=snapshot)
            records = []
            for line in snapshot:
                pos = re.search(r"\bPos: (\[[^]]+\])", line)
                motion = re.search(r"\bMotionSI: (\[[^]]+\])", line)
                if pos and motion:
                    records.append((pos[1], motion[1]))
            if len(records) != BODIES:
                raise RuntimeError(f"Expected {BODIES} complete Minecraft poses, got {len(records)}")
            # Ignore random entity/owner UUIDs and the iteration order of @e.
            result["state_sha256"] = hashlib.sha256(json.dumps(sorted(records)).encode()).hexdigest()
        return result
    finally:
        if proc.poll() is None:
            send("stop")
            try:
                proc.wait(60)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("directory", type=Path)
    parser.add_argument("jar", type=Path)
    parser.add_argument("server", nargs=argparse.REMAINDER, help="server launch command after --")
    args = parser.parse_args()
    command = [*args.server]
    if command[:1] == ["--"]:
        command.pop(0)
    if not command:
        parser.error("provide a server launch command")
    if VERIFY and (os.environ.get("AEROLITH_TICK_BUDGET_MS") != "0"
                   or "-Daerolith.syncPhysics=true" not in command):
        parser.error("verification needs AEROLITH_TICK_BUDGET_MS=0 and -Daerolith.syncPhysics=true")
    directory, jar = args.directory.resolve(), args.jar.resolve()
    fixture(directory, jar)
    report = measure(directory, command)
    if os.environ.get("AEROLITH_CONTACT_PROFILE"):
        samples = [(int(p), int(g)) for p, g in re.findall(
            rf"CONTACT crafts={BODIES} pairs=(\d+) largest_group=(\d+)",
            (directory / "aerobench-console.log").read_text())]
        if not samples or DENSE and max(g for p, g in samples) != BODIES:
            raise RuntimeError("The profiler did not verify the full dense contact group")
        pairs, group = max(samples, key=lambda sample: (sample[1], sample[0]))
        report["contact_graph"] = {"largest_group": group, "pairs_in_snapshot": pairs, "snapshots": len(samples)}
    result = {"scene": "dense" if DENSE else "stacks", "crafts": BODIES, "ticks": TICKS, "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
              "threads": os.environ.get("AEROLITH_THREADS"), "report": report}
    (directory / "aerobench-result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
