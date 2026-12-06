#!/usr/bin/env python3
"""Exact-source, disposable connected Paper permission and reconnect/restart gate."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
import uuid

PAPER_SHA = "2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364"
CORE_SHA = "1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73"
BRIDGE_SHA = {
    "ViaVersion-5.12.3.jar": "f7ee2e4f5bc9fd3fa93f4f5ae7e8a2292eb8adf8a0fbdbffbf880833bb4d7259",
    "ViaBackwards-5.12.3.jar": "181f3aadbd172ddc1819e2114d0c2aeccc640f2f1adf6d92144bfbedf1a96e83",
}
SOURCE = Path(__file__).resolve().parent.parent
PROBE = SOURCE / "scripts/native_probe/NativeTeleportPermitProbe.java"
CLIENT = SOURCE / "scripts/teleport-client/client.cjs"
CASES = {
    1: ["historical_marker_denied", "submit_throw", "after_throw_denied", "overlap_rejected",
        "wrong_destination_denied", "native_cancelled", "after_cancel_denied", "authorized", "return_earth",
        "stargate_blocked_exit", "stargate_cancelled", "stargate_overlap_suppressed", "stargate_authorized", "stargate_return",
        "quit_clears_pending", "reconnect_old_completion", "reconnect_return", "reconnect_direct_denied"],
    2: ["restart_historical_marker", "restart_direct_denied", "restart_authorized", "restart_return"],
}
NATIVE_EVENTS = {1: 13, 2: 3}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def send(process, command):
    require(process.poll() is None, "Process stopped before " + command)
    process.stdin.write((command + "\n").encode())
    process.stdin.flush()


def wait_text(path, predicate, process, timeout, client_log=None):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        text = path.read_text(errors="replace")
        require("NATIVE_TELEPORT_FAIL" not in text, "Connected native fixture failed; see retained log")
        if client_log is not None:
            client = client_log.read_text(errors="replace")
            require(not re.search(r"(?m)^Error:|^Kicked:|^Unexpected disconnect:", client),
                    "Protocol client failed; see retained client log")
        if predicate(text):
            return text
        require(process.poll() is None, "Process exited before required marker: " + str(path))
        time.sleep(0.25)
    raise RuntimeError("Timed out waiting for marker: " + str(path))


def stop(process, command, seconds):
    if process.poll() is None:
        send(process, command)
        process.wait(timeout=seconds)
    require(process.returncode == 0, "Process did not exit normally: " + str(process.returncode))


def kill_if_running(process):
    if process is not None and process.poll() is None:
        process.kill()
        process.wait(timeout=15)


def verify_logs(server, client, boot):
    clean = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", server).replace("\r", "")
    require(re.findall(r"NATIVE_TELEPORT_CASE ([a-z_]+)", clean) == CASES[boot],
            "Native cases missing, repeated or reordered")
    marker = (f"NATIVE_TELEPORT_PASS boot={boot} nativeEvents={NATIVE_EVENTS[boot]}"
              " historicalTypedKeys=true connected=true")
    require(clean.count(marker) == 1, "Missing exact native completion receipt")
    generation = f"NATIVE_GENERATION_INITIALIZED boot={boot} simpleWorlds=4 moonSeedParity=true"
    require(clean.count(generation) == 1 and clean.index(generation) < clean.index("NATIVE_TELEPORT_READY"),
            "Missing startup terrain initialization and seed-parity receipt")
    relic = f"NATIVE_RELIC_HANDOFF boot={boot} registered=2 changedBlockUntouched=true"
    require(clean.count(relic) == 1 and clean.index(relic) < clean.index(marker),
            "Missing exact generated relic handoff and restart receipt")
    require("NATIVE_TELEPORT_FAIL" not in clean, "Native failure marker present")
    require(not re.search(r"\b(?:ERROR|SEVERE|FATAL)\b|\bException\b|Accessing (?:poi|chunk)|"
                          r"Watchdog|off[- ](?:main|owner)|AsyncCatcher|Asynchronous (?:entity|chunk|world)|"
                          r"failed to (?:save|load)|database is locked", clean, re.I),
            "Unexpected runtime or shutdown error in complete server log")
    sessions = 2 if boot == 1 else 1
    require(client.count("GF_CLIENT_LOGIN") == sessions and client.count("GF_CLIENT_END") == sessions
            and client.count("GF_CLIENT_LOADED") >= sessions, "Client lifecycle evidence missing")
    require("Unexpected disconnect" not in client and "Kicked:" not in client,
            "Client failed")
    require("Saving players" in clean and "Saving worlds" in clean, "Missing normal save/shutdown receipt")
    return {"boot": boot, "cases": CASES[boot], "native_events": NATIVE_EVENTS[boot],
            "connected_sessions": sessions, "simple_worlds_initialized": 4,
            "moon_seed_parity": True, "generated_relics_registered": 2,
            "changed_relic_block_untouched": True, "complete_logs_checked": True}


def run_boot(server, evidence, paper, java, boot):
    server_log = evidence / f"server-{boot}.log"
    client_log = evidence / f"client-{boot}.log"
    server_process = client_process = None
    with server_log.open("wb") as sl, client_log.open("wb") as cl:
        try:
            server_process = subprocess.Popen(
                [str(java / "bin/java"), "-Xms512M", "-Xmx2G",
                 f"-Dgalactifun.teleport.probe.boot={boot}", "-jar", str(paper), "nogui"],
                cwd=server, stdin=subprocess.PIPE, stdout=sl, stderr=subprocess.STDOUT)
            wait_text(server_log, lambda t: "NATIVE_TELEPORT_READY" in t and re.search(r"Done \([0-9.]+s\)!", t),
                      server_process, 180)
            client_process = subprocess.Popen(
                ["node", str(CLIENT), "25644", str(CLIENT.parent)],
                stdin=subprocess.PIPE, stdout=cl, stderr=subprocess.STDOUT)
            wait_text(client_log, lambda t: "GF_CLIENT_READY" in t, client_process, 30)
            send(client_process, "connect")
            if boot == 1:
                wait_text(server_log, lambda t: "NATIVE_TELEPORT_RECONNECT_REQUEST" in t, server_process, 90, client_log)
                send(client_process, "disconnect")
                wait_text(server_log, lambda t: "NATIVE_TELEPORT_QUIT_OBSERVED" in t, server_process, 30)
                wait_text(client_log, lambda t: t.count("GF_CLIENT_END") == 1, client_process, 30)
                send(client_process, "connect")
            wait_text(server_log, lambda t: f"NATIVE_TELEPORT_PASS boot={boot}" in t, server_process, 90, client_log)
            stop(client_process, "stop", 15)
            stop(server_process, "stop", 60)
        finally:
            kill_if_running(client_process)
            kill_if_running(server_process)
    receipt = verify_logs(server_log.read_text(errors="replace"), client_log.read_text(errors="replace"), boot)
    receipt.update(server_sha256=digest(server_log), client_sha256=digest(client_log),
                   server_exit=server_process.returncode, client_exit=client_process.returncode)
    (evidence / f"boot-{boot}.json").write_text(json.dumps(receipt, indent=2) + "\n")
    return receipt


def main():
    parser = argparse.ArgumentParser()
    for arg in ("work", "paper", "addon", "core", "bridge-dir"):
        parser.add_argument("--" + arg, type=Path, required=True)
    parser.add_argument("--source-commit", required=True)
    parser.add_argument("--source-tree", required=True)
    parser.add_argument("--addon-sha256", required=True)
    args = parser.parse_args()
    work = args.work.resolve()
    require(not work.exists(), "Refusing to reuse prior fixture")
    server, evidence = work / "server", work / "evidence"
    evidence.mkdir(parents=True)
    plugins = server / "plugins"
    plugins.mkdir(parents=True)
    for label, value in (("HEAD", args.source_commit), ("HEAD^{tree}", args.source_tree)):
        require(subprocess.check_output(["git", "rev-parse", label], cwd=SOURCE, text=True).strip() == value,
                "Exact committed source mismatch: " + label)
    require(not subprocess.check_output(["git", "status", "--porcelain", "--untracked-files=no"],
                                       cwd=SOURCE, text=True).strip(), "Tracked edits are not allowed")
    require(digest(args.paper) == PAPER_SHA and digest(args.core) == CORE_SHA
            and digest(args.addon) == args.addon_sha256, "Pinned server/core/addon hash mismatch")
    for name, expected in BRIDGE_SHA.items():
        require(digest(args.bridge_dir / name) == expected, "Pinned test-only bridge mismatch: " + name)
    inputs = [PROBE, CLIENT, CLIENT.parent / "package.json", CLIENT.parent / "package-lock.json", Path(__file__).resolve(),
              SOURCE / "src/main/java/io/github/addoncommunity/galactifun/api/worlds/SimpleAlienWorld.java",
              SOURCE / "src/main/java/io/github/addoncommunity/galactifun/api/worlds/populators/relics/RelicRegistration.java",
              SOURCE / "src/main/java/io/github/addoncommunity/galactifun/api/worlds/populators/relics/FallenSatellitePopulator.java"]
    (evidence / "inputs.json").write_text(json.dumps({
        "source_commit": args.source_commit, "source_tree": args.source_tree,
        "paper_sha256": PAPER_SHA, "core_sha256": CORE_SHA, "addon_sha256": args.addon_sha256,
        "wire_version": "26.1", "test_only_protocol_bridge": BRIDGE_SHA,
        "source_hashes": {str(p.relative_to(SOURCE)): digest(p) for p in inputs},
        "scope": "Real connected offline loopback player; actual registered Stargate listener with explicitly dispatched gateway-entry event and native travel; not physical gate entry or rocket UI launch",
    }, indent=2) + "\n")
    java = Path(os.environ["JAVA_HOME"])
    cache = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
    jars = sorted((cache / "caches/modules-2/files-2.1").glob("*/*/*/*/*.jar"))
    api = [p for p in jars if "/paper-api/26.3.build.273-stable/" in str(p)]
    require(len(api) == 1, "Expected exact Paper273 API")
    deps = [p for p in jars if "/paper-api/" not in str(p)]
    classes = work / "probe-classes"
    classes.mkdir()
    cp = os.pathsep.join(map(str, api + [args.addon.resolve(), args.core.resolve()] + deps))
    with (evidence / "compile.log").open("wb") as log:
        subprocess.run([str(java / "bin/javac"), "--release", "21", "-encoding", "UTF-8",
                        "-cp", cp, "-d", str(classes), str(PROBE)], stdout=log, stderr=subprocess.STDOUT, check=True)
    (classes / "plugin.yml").write_text("name: NativeTeleportPermitProbe\nmain: test.galactifun.NativeTeleportPermitProbe\n"
                                      "version: '1.0'\napi-version: '1.21.11'\ndepend: [Galactifun]\n")
    subprocess.run([str(java / "bin/jar"), "cf", str(plugins / "NativeTeleportPermitProbe.jar"),
                    "-C", str(classes), "."], check=True)
    shutil.copyfile(args.addon, plugins / "SF_Galactifun.jar")
    shutil.copyfile(args.core, plugins / "Slimefun-Legacy.jar")
    for name in BRIDGE_SHA:
        shutil.copyfile(args.bridge_dir / name, plugins / name)
    actor = "GfPermitProbe"
    actor_id = str(uuid.UUID(bytes=hashlib.md5(("OfflinePlayer:" + actor).encode()).digest(), version=3))
    (server / "whitelist.json").write_text(json.dumps([{"name": actor, "uuid": actor_id}]) + "\n")
    (server / "ops.json").write_text("[]\n")
    (server / "eula.txt").write_text("eula=true\n")
    (server / "server.properties").write_text("online-mode=false\nserver-ip=127.0.0.1\nserver-port=25644\n"
        "spawn-protection=0\nview-distance=2\nsimulation-distance=2\nlevel-type=minecraft:flat\nmax-players=1\n"
        "enforce-secure-profile=false\nwhite-list=true\nenforce-whitelist=true\npause-when-empty-seconds=-1\n"
        'generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},'
        '{"block":"minecraft:stone","height":2},{"block":"minecraft:grass_block","height":1}]}\n')
    (plugins / "Galactifun").mkdir()
    (plugins / "Galactifun/stargates.yml").write_text("# disposable teleport fixture\nowner: teleport-fixture\ngates: {}\n")
    receipts = [run_boot(server, evidence, args.paper.resolve(), java, boot) for boot in (1, 2)]
    require(digest(plugins / "SF_Galactifun.jar") == args.addon_sha256
            and digest(plugins / "Slimefun-Legacy.jar") == CORE_SHA, "Runtime plugin bytes changed")
    for name, expected in BRIDGE_SHA.items():
        require(digest(plugins / name) == expected, "Runtime bridge bytes changed: " + name)
    (evidence / "qualification.json").write_text(json.dumps({"receipts": receipts, "status": "PASS"}, indent=2) + "\n")
    print("PASS: connected native travel, reconnect, historical marker and independent JVM restart")


if __name__ == "__main__":
    main()
