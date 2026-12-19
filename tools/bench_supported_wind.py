#!/usr/bin/env python3
"""Dedicated Minecraft 26.3/NeoForge 26.3.0.118 weather-sleep control in a NEW disposable world.

Create 576 independent one-block Aerolith crafts on a dry, flat stone area.
Compare supported and ordinary weather in A/B/B/A order after calm/settle phases. No other mods or connected players. Requires Java 25,
a disposable installation with server libraries and an already accepted EULA.

Usage: python3 bench_supported_wind.py /path/to/fresh-server mod.jar -- \\
    /path/to/java @libraries/net/neoforged/neoforge/26.3.0.118/unix_args.txt nogui

By default measure 200 normally paced ticks. For a 32-step exact pose hash,
set AEROLITH_BENCH_VERIFY=1 and AEROLITH_TICK_BUDGET_MS=0 and pass
-Daerolith.syncPhysics=true to Java; this is not a timing benchmark.
The weather phases run automatically in an ordinary timed run; storm intensity changes gradually with time, so compare actual wind as well as timers.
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
SIZE = 12
LAYERS = 4
BODIES = SIZE * SIZE * LAYERS
FLOOR = -56
DENSE = False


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
    with (directory / "server.properties").open("a") as props:
        props.write("pause-when-empty-seconds=0\n")
    pack = directory / "world/datapacks/contact_bench"
    fn = pack / "data/aerobench/function"
    fn.mkdir(parents=True)
    (pack / "pack.mcmeta").write_text(json.dumps({"pack": {"min_format": [121, 0],
                                                             "max_format": [121, 0],
                                                             "description": "Aerolith benchmark"}}))
    build = []
    go = []
    # 24 by 24 dry, spaced, one-block crafts on a flat stone area.
    build.append(f'fill 0 {FLOOR} 0 74 {FLOOR} 74 minecraft:smooth_stone')
    for x in range(24):
        for z in range(24):
            at = f"{2+3*x} {FLOOR+3} {2+3*z}"
            build.append(f"setblock {at} minecraft:oak_planks")
            go.append(f"aerolith assemble {at} {at}")
    for name, commands in {
        "build": build,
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
        confirm("forceload add -16 -16 95 95")
        time.sleep(12)
        confirm("function aerobench:build", "tick freeze", "function aerobench:go",
                "scoreboard objectives add aerobench dummy",
                "execute store result score #crafts aerobench if entity @e[type=aerolith:craft]")
        send("scoreboard players get #crafts aerobench")
        actual = wait(r"#crafts has \d+ \[aerobench\]")
        if f"has {BODIES} [aerobench]" not in actual:
            raise RuntimeError(f"Scene did not contain {BODIES} crafts: {actual}")
        # Leave several full frozen server ticks after assembly. Otherwise the command thread
        # can reset counters inside the same main-thread tick that created all crafts.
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
                f"execute store result score #landed aerobench if entity @e[type=aerolith:craft,x=-16,y={FLOOR-1},z=-16,dx=224,dy=2,dz=224]")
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
        if not VERIFY:
            climate = []
            # Reset to calm and let every craft settle before each option; no stacks/players.
            for name, support in [("supported-1","on"), ("ordinary-1","off"), ("ordinary-2","off"), ("supported-2","on")]:
                seen = []
                confirm("aerolith wind 0 0 0", "aerolith wind support " + support)
                send("schedule function aerobench:finish 90t")
                wait(r"\[Server\].*AEROBENCH_FINISHED")
                confirm("aerolith wind weather on", "aerolith wind", collect=seen)
                send("schedule function aerobench:finish 50t")
                wait(r"\[Server\].*AEROBENCH_FINISHED")
                send("aerolith perf reset", "schedule function aerobench:finish 120t")
                wait(r"\[Server\].*AEROBENCH_FINISHED")
                timers = []
                confirm("tick query", "aerolith perf", collect=timers)
                climate.append({"phase": name, "wind": seen, "timers": timers})
            result["weather_phases"] = climate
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
    result = {"scene": "576-independently-supported-weather", "crafts": BODIES, "ticks": TICKS, "jar_sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
              "threads": os.environ.get("AEROLITH_THREADS"), "report": report}
    (directory / "aerobench-result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
