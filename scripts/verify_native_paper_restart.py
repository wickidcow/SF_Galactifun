#!/usr/bin/env python3
"""Disposable two-boot Paper 26.3/Slimefun/Galactifun startup and saved-gate safety gate.

This checks actual server enable/restart and byte-exact stargates.yml retention.
It does NOT certify entity distance-despawn, player navigation, or real owner worlds.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from urllib.request import Request, urlopen

PAPER_BUILD = 249
PAPER_SHA256 = "4c734aeb4da98845934af1e5481f0df7c80ad3ca50d272319ffe2b0e8a187c8a"
PAPER_API = "https://fill.papermc.io/v3/projects/paper/versions/26.3/builds"
USER_AGENT = "SlimefunLegacyAddonValidation/1.0 (https://github.com/wickidcow/SF_Galactifun)"
STARGATES_FIXTURE = (
    "# Preserve this owner's entire YAML exactly, including unknown keys and signed coordinates\n"
    "custom-owner: OriginalOwner\n"
    "gates:\n"
    "  ffffffff:\n"
    "    world: unloaded_planet\n"
    "    x: -2147483648\n"
    "    y: -64\n"
    "    z: 2147483647\n"
    "    custom: retain\n"
    "future:\n"
    "  enabled: false\n"
)


def download_pinned_paper(destination: Path) -> None:
    request = Request(PAPER_API, headers={"User-Agent": USER_AGENT})
    with urlopen(request, timeout=45) as response:
        builds = json.load(response)
    if not isinstance(builds, list):
        raise RuntimeError("Unexpected PaperMC build response")
    record = next((build for build in builds
                   if build.get("id") == PAPER_BUILD and build.get("channel") == "STABLE"), None)
    if not record:
        raise RuntimeError("Pinned Paper 26.3 stable build 249 not found")
    download = record["downloads"]["server:default"]
    if download["checksums"]["sha256"].lower() != PAPER_SHA256:
        raise RuntimeError("Pinned Paper server checksum changed")
    url = download["url"]
    if not url.startswith("https://fill-data.papermc.io/"):
        raise RuntimeError("Unrecognized PaperMC artifact host")
    request = Request(url, headers={"User-Agent": USER_AGENT})
    with urlopen(request, timeout=120) as response, destination.open("wb") as output:
        shutil.copyfileobj(response, output)
    digest = hashlib.sha256(destination.read_bytes()).hexdigest()
    if digest != PAPER_SHA256:
        raise RuntimeError(f"Downloaded Paper checksum mismatch: {digest}")


def compile_native_probe(root: Path, plugins: Path) -> None:
    """Build a CI-only JavaPlugin against the exact Paper 26.3 API."""
    cache = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle"))) / "caches/modules-2/files-2.1"
    api_paths = list(cache.glob(
        "io.papermc.paper/paper-api/"
        "26.3.build.205-stable/*/paper-api-26.3.build.205-stable.jar"
    ))
    if len(api_paths) != 1:
        raise RuntimeError(f"Expected exactly one Paper 26.3 API JAR in Gradle cache: {api_paths}")
    classes = root / "probe-classes"
    classes.mkdir()
    source = Path("scripts/native_probe/NativeAlienProbe.java").resolve()
    # The Paper API exposes Kyori Adventure interfaces on JavaPlugin supertypes.
    # Include the resolved, read-only compile API dependency jars for the probe.
    adventure_jars = sorted(cache.glob("net.kyori/*/*/*/*.jar"))
    if not adventure_jars:
        raise RuntimeError("Kyori Adventure Paper API compile dependencies were not resolved")
    # Core and Paper signatures also reference JetBrains annotations (javac
    # 25 fails with CompletionFailure if absent) and Guava.
    annotation_jars = sorted(cache.glob("org.jetbrains/annotations/*/*/*.jar"))
    if not annotation_jars:
        raise RuntimeError("JetBrains annotation compile dependency was not resolved")
    guava_jars = sorted(cache.glob("com.google.guava/*/*/*/*.jar"))
    classpath = os.pathsep.join(
        [str(api_paths[0]), str((plugins / "Slimefun-Legacy.jar").resolve())]
        + [str(jar) for jar in adventure_jars + annotation_jars + guava_jars]
    )
    subprocess.run(
        ["javac", "--release", "21", "-encoding", "UTF-8",
         "-cp", classpath, "-d", str(classes), str(source)],
        check=True
    )
    (classes / "plugin.yml").write_text(
        "name: NativeAlienProbe\n"
        "main: test.galactifun.NativeAlienProbe\n"
        "version: '1.0'\n"
        "api-version: '1.21.11'\n"
        "depend: [Galactifun]\n",
        encoding="utf-8"
    )
    subprocess.run(["jar", "cf", str((plugins / "NativeAlienProbe.jar").resolve()), "."],
                   cwd=classes, check=True)


def run_server(workdir: Path, paper_jar: Path, evidence: Path, cycle: int) -> None:
    command = ["java", "-Xms512M", "-Xmx2G", f"-Dgalactifun.probe.cycle={cycle}", "-jar", str(paper_jar), "nogui"]
    process = subprocess.Popen(
        command, cwd=workdir, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", bufsize=1
    )
    lines: list[str] = []
    ready = threading.Event()
    probe_finished = threading.Event()
    def read_log() -> None:
        assert process.stdout is not None
        for line in process.stdout:
            lines.append(line)
            if "Done (" in line and "For help" in line:
                ready.set()
            if "NATIVE_PROBE_COMPLETE" in line or "NATIVE_RESTART_MENU_READINESS_FAIL" in line:
                probe_finished.set()
    log_reader = threading.Thread(target=read_log, daemon=True)
    log_reader.start()
    deadline = time.monotonic() + 180
    stop_sent = False
    ready_at = None
    try:
        while process.poll() is None and time.monotonic() < deadline:
            if ready.is_set() and ready_at is None:
                ready_at = time.monotonic()
            # Permit next-tick startup verification and async post-startup hooks.
            if ready_at is not None and time.monotonic() - ready_at >= 5 and probe_finished.is_set() and not stop_sent:
                assert process.stdin is not None
                process.stdin.write("stop\n")
                process.stdin.flush()
                stop_sent = True
            time.sleep(0.25)
        if process.poll() is None:
            raise TimeoutError(f"Paper boot/restart cycle {cycle} did not complete within 180s")
    finally:
        try:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=15)
        finally:
            # Drain stdout on timeout/kill as well as normal shutdown before
            # preserving the failure log and deleting the disposable server.
            log_reader.join(timeout=10)
            evidence.mkdir(parents=True, exist_ok=True)
            (evidence / f"paper-cycle-{cycle}.log").write_text("".join(lines), encoding="utf-8")
            if log_reader.is_alive():
                message = f"Paper log reader did not drain within 10s on cycle {cycle}; retained log may be incomplete"
                failure = sys.exception()
                if failure is None:
                    raise RuntimeError(message)
                failure.add_note(message)
    output = "".join(lines)
    if process.returncode != 0 or not ready.is_set():
        raise RuntimeError(f"Paper failed to start/stop on cycle {cycle}; tail:\n" + "".join(lines[-65:]))
    if "################# Galactifun" not in output:
        raise RuntimeError(f"Galactifun did not finish enabling on cycle {cycle}; tail:\n" + "".join(lines[-65:]))
    if "Error occurred while enabling Galactifun" in output:
        raise RuntimeError(f"Galactifun threw during enable on cycle {cycle}")
    if "NATIVE_RESTART_MENU_READINESS_FAIL" in output:
        raise RuntimeError(f"Native restart menus were not ready on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if cycle == 2 and (output.count("NATIVE_RESTART_MENU_WINDOW dataLoaded=true menuPresent=false") != 1
                      or output.count("NATIVE_RESTART_MENUS_READY pads=13 controlledWindowObserved=true fuel=LAVA_BUCKET:1:") != 1):
        raise RuntimeError("Native loaded-flag/menu-publication window was not characterized")
    if "NATIVE_ALIEN_POLICY_FAIL" in output or "NATIVE_ALIEN_POLICY_PASS" not in output:
        raise RuntimeError(f"Real native Martian/Titan King distance policy failed on cycle {cycle}; tail:\n" + "".join(lines[-75:]))
    if output.count("NATIVE_PARTICLE_OVERLOADS_PASS") != 1:
        raise RuntimeError(f"Galactifun particle overload probe failed on cycle {cycle}; tail:\n" + "".join(lines[-75:]))
    if "NATIVE_LAUNCH_CARGO_CONSERVATION_FAIL" in output or output.count("NATIVE_LAUNCH_CARGO_CONSERVATION_PASS") != 1:
        raise RuntimeError(f"Galactifun native physical launch cargo conservation failed on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if "NATIVE_ROCKET_ATTEMPT_FAIL" in output or output.count("NATIVE_ROCKET_ATTEMPT_PASS") != 1:
        raise RuntimeError(f"Galactifun rocket attempt probe failed on cycle {cycle}; tail:\n" + "".join(lines[-75:]))
    if ("NATIVE_ROCKET_FUEL_ADMISSION_FAIL" in output
            or output.count("NATIVE_ROCKET_FUEL_ADMISSION_PASS") != 1
            or output.count("NATIVE_ROCKET_FUEL_SNAPSHOT_WITNESS gui=7 selected=8 sourceBefore=3 sourceAfter=2 lockedStable=true remaining=5 changedRejected=true") != 1):
        raise RuntimeError(f"Native rocket fuel admission witness failed on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if output.count("NATIVE_ROCKET_SOURCE_DEBIT_ROLLBACK_PASS beforeWrite=true afterWrite=true cargoExact=true fuelExact=true") != 1:
        raise RuntimeError(f"Native rocket source debit rollback witness failed on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if output.count("NATIVE_ROCKET_DESTINATION_TRANSACTION_PASS insertBefore=true insertAfter=true sourceBefore=true sourceAfter=true success=true capacity=true metadataExact=true") != 1:
        raise RuntimeError(f"Native rocket destination transaction witness failed on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if output.count("NATIVE_ROCKET_REPLACED_SOURCE_PASS cargoRestored=true releaseDenied=true foreignSourcePreserved=true") != 1:
        raise RuntimeError(f"Native replaced-source cargo/release witness failed on cycle {cycle}")
    if output.count("NATIVE_ROCKET_RESTORATION_CONFLICT_PASS cargoDebitRetained=true returnedImagePreserved=true releaseDenied=true") != 1:
        raise RuntimeError(f"Native stale delivery conflict witness failed on cycle {cycle}")
    if output.count("NATIVE_ROCKET_FOREIGN_RESTORE_DATA_PASS metadataPreserved=true cargoDebitRetained=true releaseDenied=true") != 1:
        raise RuntimeError(f"Native foreign source restoration witness failed on cycle {cycle}")
    if output.count("NATIVE_ROCKET_DESTINATION_RESTART_PASS ") != (10 if cycle == 2 else 0):
        raise RuntimeError(f"Native rocket destination restart witness failed on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if output.count("NATIVE_ROCKET_FOREIGN_DESTINATION_PASS laterSlotPreserved=true rollbackRefused=true") != 1:
        raise RuntimeError(f"Native foreign destination preservation failed on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if output.count("NATIVE_ROCKET_DESTINATION_PREFLIGHT_PASS actualChest=true injectedRejected=true replacedRejected=true sourceExact=true foreignExact=true") != 1:
        raise RuntimeError(f"Native rocket destination preflight witness failed on cycle {cycle}; tail:\n" + "".join(lines[-100:]))
    if output.count("NATIVE_LAUNCH_CARGO_RESTART_PASS ") != (5 if cycle == 2 else 0):
        raise RuntimeError(f"Galactifun cargo restart receipt mismatch on cycle {cycle}")
    print(f"Native Paper 26.3 cycle {cycle}: Galactifun enabled and stopped cleanly")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--plugin", type=Path, required=True)
    parser.add_argument("--core", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, default=Path("build/native-evidence"))
    parser.add_argument("--core-source", default=None)
    args = parser.parse_args()
    plugin, core = args.plugin.resolve(), args.core.resolve()
    for jar in (plugin, core):
        if not jar.is_file() or jar.stat().st_size < 1000:
            raise RuntimeError(f"Missing real plugin JAR: {jar}")
    evidence = args.evidence.resolve()
    evidence.mkdir(parents=True, exist_ok=True)
    receipt = {
        "paper_build": PAPER_BUILD,
        "paper_sha256": PAPER_SHA256,
        "core_source": args.core_source,
        "core_sha256": hashlib.sha256(core.read_bytes()).hexdigest(),
        "plugin_sha256": hashlib.sha256(plugin.read_bytes()).hexdigest(),
        "addon_checkout": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
        "native_probe_sha256": hashlib.sha256(Path("scripts/native_probe/NativeAlienProbe.java").read_bytes()).hexdigest(),
        "native_runner_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
    }
    (evidence / "inputs.json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
    with tempfile.TemporaryDirectory(prefix="galactifun-paper263-native-") as folder:
        root = Path(folder)
        server_jar = root / "paper-26.3-249.jar"
        download_pinned_paper(server_jar)
        workdir = root / "server"
        plugins = workdir / "plugins"
        plugins.mkdir(parents=True)
        shutil.copyfile(plugin, plugins / "SF_Galactifun.jar")
        shutil.copyfile(core, plugins / "Slimefun-Legacy.jar")
        compile_native_probe(root, plugins)
        (workdir / "eula.txt").write_text("eula=true\n", encoding="ascii")
        (workdir / "server.properties").write_text(
            "online-mode=false\nserver-ip=127.0.0.1\n"
            "spawn-protection=0\nview-distance=3\nsimulation-distance=3\n"
            "level-type=minecraft:flat\nmax-players=1\n",
            encoding="ascii"
        )
        data = plugins / "Galactifun" / "stargates.yml"
        data.parent.mkdir()
        original = STARGATES_FIXTURE.encode("utf-8")
        data.write_bytes(original)
        for cycle in (1, 2):
            try:
                run_server(workdir, server_jar, evidence, cycle)
                if data.read_bytes() != original:
                    raise AssertionError(f"Existing stargates.yml bytes changed on cycle {cycle}")
            except BaseException:
                # The server has stopped before these synthetic fixture files are copied.
                # Keep the failed database and worlds; logs alone cannot distinguish a
                # menu still loading from persisted item loss after temporary cleanup.
                failure_data = evidence / f"failed-cycle-{cycle}-data"
                shutil.copytree(workdir, failure_data,
                                ignore=shutil.ignore_patterns("*.jar", "libraries", "versions", "cache"))
                raise
            if cycle == 1:
                shutil.copytree(workdir / "data-storage", evidence / "cycle-1-data-storage")
    print("PASS: native Paper 26.3 enabled Galactifun twice; original stargates.yml remains byte-exact")
    print("PASS: real native Martian and Titan King spawn with expected distance-despawn flags on both boots")
    print("PASS: real Paper accepts all five data-free ASH, SOUL_FIRE_FLAME and SMOKE particle overload calls on both boots")
    print("PASS: five native launch cargo variants debit physical storage exactly, including restart and repeat take")
    print("PASS: bounded native destination insertion/source rollback, foreign replacements and source/destination restart state")
    print("LIMITATION: connected-player launch/delivery, world-drop/teleport failures, hard-crash recovery, unloaded chunks and Folia remain untested")


if __name__ == "__main__":
    main()
