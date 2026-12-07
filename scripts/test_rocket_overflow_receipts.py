#!/usr/bin/env python3
"""Read-only positive and deliberately corrupted native-proof controls."""
import argparse
import base64
import copy
import gzip
import hashlib
import json
from pathlib import Path
import shutil
import struct
import tempfile

import run_native_rocket_overflow as runner
import verify_rocket_overflow_receipts as reader


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def change_tag(item, old, new):
    for key in ("bytes", "unitBytes"):
        raw = gzip.decompress(base64.b64decode(item[key], validate=True))
        reader.require(raw.count(old) == 1, "Mutation target must occur exactly once")
        item[key] = base64.b64encode(gzip.compress(raw.replace(old, new), mtime=0)).decode()


def change_cargo_metadata(row, old, new):
    change_tag(row["cargoBefore"][0], old, new)
    change_tag(row["expectedDelivery"][2], old, new)


def controls(proof, log, evidence):
    originals = {name: json.loads((proof / (name + ".json")).read_text()) for name in reader.FIXED_CASES}
    original_hashes = {str(path.resolve()): digest(path) for path in sorted(proof.glob("*.json"))}
    original_hashes[str(log.resolve())] = digest(log)
    reader.require(reader.review_fixed(proof)["result"] == "BOUNDED_EXPECTATIONS_PASS", "Original native proof rejected")
    full_log = log.read_text()
    log_review = runner.inspect_log(full_log, reader.FIXED_CASES, True)
    rejected = []

    def rejects(name, action):
        try:
            action()
        except RuntimeError as failure:
            rejected.append({"control": name, "rejection": str(failure)})
        else:
            raise RuntimeError("Corrupted native proof was accepted: " + name)

    mutations = [
        ("declared amount disagrees with full bytes", "success", lambda row: row["cargoBefore"][0].update(amount=1)),
        ("typed PDC long changes in both native images", "success", lambda row: change_cargo_metadata(
            row, struct.pack(">q", 9007199254741111), struct.pack(">q", 9007199254741112))),
        ("typed PDC byte array changes in both native images", "success", lambda row: change_cargo_metadata(
            row, bytes((255, 0, 0, 128)), bytes((255, 0, 0, 127)))),
        ("abort spends original stored fuel", "cancel_first", lambda row: row["sourceDataAfter"].update(fuel="5")),
        ("abort loses original skull profile", "cancel_later", lambda row: row.update(skullProfileAfter=None)),
        ("late cancellation witness disappears", "late_cancel", lambda row: row["finalEvents"][0].update(cancelled=False)),
        ("late uncancellation witness disappears", "late_uncancel", lambda row: row["finalEvents"][0].update(cancelled=True)),
        ("captured owned item is omitted", "writer_after", lambda row: row["seenEntitiesAfter"].pop()),
        ("owned item survives successful rollback", "writer_before", lambda row: row["seenEntitiesAfter"][0].update(valid=True, dead=False)),
        ("foreign control entity disappears", "returned_foreign", lambda row: row["localItemsAfter"].clear()),
        ("uncertain launch is unlocked", "transformed", lambda row: row.update(lockedAfter=False)),
        ("foreign same-ID source flags are reset", "source_replaced", lambda row: row["sourceDataAfter"].update(isLaunching="false", launchState="READY")),
        ("already-delivered cargo is recreated", "disappeared_admitted", lambda row: row["cargoAfter"].__setitem__(25, row["cargoBefore"][25])),
        ("foreign destination slot is erased", "destination_slot_replaced", lambda row: row["actualDestinationAfter"].__setitem__(8, None)),
        ("stale chest backend is accepted", "destination_chest_replaced", lambda row: row.update(destinationBackendStillSame=True)),
        ("external spill item is removed", "destination_block_replaced", lambda row: row["localItemsAfter"].pop()),
        ("external spill entity is claimed as owned", "destination_chest_replaced", lambda row: row["destinationSpawnEvents"][0].update(uuid=row["events"][0]["entity"]["uuid"])),
        ("foreign cargo slot is overwritten", "cargo_replaced", lambda row: row["cargoAfter"].__setitem__(35, row["cargoBefore"][35])),
    ]
    with tempfile.TemporaryDirectory(prefix="galactifun-overflow-reader-controls-") as folder:
        temporary = Path(folder)
        shutil.copytree(proof / "native-recovery-evidence", temporary / "native-recovery-evidence")
        for name in reader.FIXED_CASES:
            shutil.copyfile(proof / (name + ".json"), temporary / (name + ".json"))
        for label, name, mutate in mutations:
            row = copy.deepcopy(originals[name])
            mutate(row)
            target = temporary / (name + ".json")
            target.write_text(json.dumps(row) + "\n")
            rejects(label, lambda: reader.review_fixed(temporary))
            shutil.copyfile(proof / (name + ".json"), target)

        row = copy.deepcopy(originals["success"])
        target = temporary / "success.json"
        record = temporary / "native-recovery-evidence" / row["recoveryCapture"]["journalFile"]
        original = record.read_bytes()
        record.write_bytes(original[:-1])
        row["recoveryCapture"]["journalSha256"] = digest(record)
        target.write_text(json.dumps(row) + "\n")
        rejects("truncated durable native journal with matching outer hash", lambda: reader.review_fixed(temporary))
        record.write_bytes(original)
        row = copy.deepcopy(originals["success"])
        row["recoveryCapture"]["attempt"] = "00000000-0000-0000-0000-000000000000"
        target.write_text(json.dumps(row) + "\n")
        rejects("wrong durable recovery attempt", lambda: reader.review_fixed(temporary))
        row = copy.deepcopy(originals["success"])
        row["recoveryCapture"]["padNonCargo"][0] = None
        target.write_text(json.dumps(row) + "\n")
        rejects("missing non-cargo pad marker", lambda: reader.review_fixed(temporary))
        row = copy.deepcopy(originals["success"])
        row["recoveryCapture"]["landingStateItem"] = row["physicalFuelBefore"]["bytes"]
        target.write_text(json.dumps(row) + "\n")
        rejects("substituted native landing state", lambda: reader.review_fixed(temporary))
        shutil.copyfile(proof / "success.json", target)
        capture = originals["success"]["recoveryCapture"]
        prefix = capture["journalFile"].removesuffix(".pending") + "_" + capture["attempt"] + "_overflow_"
        admission = temporary / "native-recovery-evidence" / (prefix + "0.admitted")
        original_admission = admission.read_bytes()
        changed = bytearray(original_admission[:-32])
        changed[41] ^= 1  # entity UUID starts after 4+1+16+4+16 bytes
        admission.write_bytes(changed + hashlib.sha256(changed).digest())
        rejects("overflow admission substituted entity with valid checksum", lambda: reader.review_fixed(temporary))
        admission.write_bytes(original_admission)
        canceled = temporary / "native-recovery-evidence" / (prefix + "1.admitted")
        shutil.copyfile(admission, canceled)
        rejects("canceled native overflow gains admission file", lambda: reader.review_fixed(temporary))
        canceled.unlink()

    release_rows = {name: json.loads((proof / (name + ".json")).read_text()) for name in
                    ("journal_success", "journal_cancel", "journal_outcome_conflict", "journal_shared_destination")}
    runner.verify_journal_release_receipts(release_rows)
    for label, case, field, key, value in (
        ("physically rolled back journal grants release", "journal_cancel", "failureGate", "mayReleaseLaunch", True),
        ("legacy rollback accessor grants journal release", "journal_cancel", "failureGate", "rollbackComplete", True),
        ("rollback completion evidence removed", "journal_cancel", "failureGate", "physicalRollbackComplete", False),
        ("retry against retained journal grants release", "journal_cancel", "retryGate", "mayReleaseLaunch", True),
        ("terminal collision falsely claims rollback", "journal_outcome_conflict", "failureGate", "physicalRollbackComplete", True),
        ("shared landing refusal grants release", "journal_shared_destination", "failureGate", "mayReleaseLaunch", True),
    ):
        altered = copy.deepcopy(release_rows)
        altered[case][field][key] = value
        rejects(label, lambda: runner.verify_journal_release_receipts(altered))

    saved = {}
    for name in ("journal_success", "journal_cancel", "journal_outcome_conflict"):
        before = json.loads((proof / (name + "-saved-before.json")).read_text())
        after = json.loads((proof / (name + "-saved-after.json")).read_text())
        runner.verify_saved_state(before, after, name)
        runner.verify_saved_overflow_journal(proof / name, before, name)
        saved[name] = (before, after)
        original_hashes.update({str(p.resolve()): digest(p) for p in (proof / name).iterdir() if p.is_file()})

    before, after = saved["journal_success"]
    changed = copy.deepcopy(after)
    changed["overflowEntities"][0]["uuid"] = changed["overflowEntities"][1]["uuid"]
    rejects("saved overflow UUID substituted", lambda: runner.verify_saved_state(before, changed, "journal_success"))
    changed = copy.deepcopy(after)
    changed["foreignEntity"]["uuid"] = changed["overflowEntities"][0]["uuid"]
    rejects("saved foreign entity replaced by owned UUID", lambda: runner.verify_saved_state(before, changed, "journal_success"))
    changed = copy.deepcopy(before)
    changed["overflowEntities"][0]["stack"] = copy.deepcopy(changed["overflowEntities"][1]["stack"])
    # Even a matching before/after pair with valid native images must still bind
    # the entity payload to its own original planned receipt, not another slot.
    runner.verify_saved_state(changed, copy.deepcopy(changed), "journal_success")
    rejects("matching saved images use wrong planned overflow stack",
            lambda: runner.verify_saved_overflow_journal(proof / "journal_success", changed, "journal_success"))
    changed = copy.deepcopy(before)
    changed["retainedPayload"].reverse()
    runner.verify_saved_state(changed, copy.deepcopy(changed), "journal_success")
    rejects("matching saved snapshots substitute retained payload order",
            lambda: runner.verify_saved_overflow_journal(proof / "journal_success", changed, "journal_success"))
    rolled_before, rolled_after = saved["journal_cancel"]
    changed = copy.deepcopy(rolled_after)
    changed["overflowEntities"][0]["stack"] = copy.deepcopy(before["overflowEntities"][0]["stack"])
    rejects("rolled back overflow reappears", lambda: runner.verify_saved_state(rolled_before, changed, "journal_cancel"))

    with tempfile.TemporaryDirectory(prefix="galactifun-saved-entity-controls-") as folder:
        target = Path(folder) / "journal_success"
        shutil.copytree(proof / "journal_success", target)
        intent = next(target.glob("*_overflow_0.intent"))
        original = intent.read_bytes()
        altered = bytearray(original[:-32])
        altered[41] ^= 1
        intent.write_bytes(altered + hashlib.sha256(altered).digest())
        rejects("saved overflow intent wrong entity with valid checksum",
                lambda: runner.verify_saved_overflow_journal(target, before, "journal_success"))
        intent.write_bytes(original)
        next(target.glob("*_overflow_0.admitted")).unlink()
        rejects("saved overflow admission removed",
                lambda: runner.verify_saved_overflow_journal(target, before, "journal_success"))

    # These controls test the independent exit oracle only; real abrupt native
    # evidence is produced by the separate clean-source CI lane.
    marker = 'NATIVE_OVERFLOW_OBSERVATIONS_COMPLETE cases=20 actualFinishLaunch=true'
    abrupt_log = marker + '\nSaved the game\n'
    runner.validate_abrupt_exit(-9, abrupt_log, marker)
    for label, code, log in (
        ('graceful exit is not an abrupt crash', 0, abrupt_log),
        ('missing save acknowledgement', -9, marker),
        ('save acknowledgement precedes transfer', -9, 'Saved the game\n' + marker),
        ('duplicate save acknowledgement', -9, abrupt_log + 'Saved the game\n'),
        ('graceful shutdown before kill', -9, abrupt_log + 'Stopping server\n'),
        ('incomplete fixture before kill', -9, abrupt_log + 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE\n'),
    ):
        rejects(label, lambda: runner.validate_abrupt_exit(code, log, marker))

    ack = 'NATIVE_MID_TRANSFER_STORAGE_BASELINE_ACKNOWLEDGED pads=4'
    runner.require_mid_transfer_baseline_acknowledgement(ack + '\n' + marker, marker)
    for label, changed in (
        ('missing initial core save acknowledgement', marker),
        ('partial initial core save acknowledgement', ack.replace('pads=4', 'pads=3') + '\n' + marker),
        ('late initial core save acknowledgement', marker + '\n' + ack),
        ('duplicate initial core save acknowledgement', ack + '\n' + ack + '\n' + marker),
        ('transfer before initial core save qualification', ack + '\n' + marker + '\nNATIVE_MID_TRANSFER_KILL_BOUNDARY'),
    ):
        rejects(label, lambda: runner.require_mid_transfer_baseline_acknowledgement(changed, marker))

    # Independent SQLite prerequisite controls use a disposable database only.
    # The real server database is inspected read-only, never seeded by this oracle.
    import sqlite3
    with tempfile.TemporaryDirectory(prefix="galactifun-db-controls-") as folder:
        database = Path(folder) / "fixture.db"
        witness = json.loads((proof / "journal_cancel-saved-before.json").read_text())
        witnesses = {"journal_cancel": witness}
        x, y, z = witness["source"]
        pad, source = f"world;{x}:{y - 1}:{z}", f"world;{x}:{y}:{z}"
        connection = sqlite3.connect(database)
        try:
            connection.executescript("CREATE TABLE block_record(loc TEXT,sf_id TEXT);"
                                     "CREATE TABLE block_data(loc TEXT,data_key TEXT,data_val TEXT);"
                                     "CREATE TABLE block_inventory(loc TEXT,i_slot INTEGER,i_item BLOB);")
            for location, sf_id, metadata in ((pad, "LAUNCH_PAD_CORE", witness["padData"]),
                                              (source, witness["sourceId"], witness["sourceData"])):
                connection.execute("INSERT INTO block_record VALUES(?,?)", (location, sf_id))
                for key, value in metadata.items():
                    connection.execute("INSERT INTO block_data VALUES(?,?,?)",
                                       (location, key, base64.b64encode(value.encode()).decode()))
            for slot, item in list(enumerate(witness["cargo"])) + [(49, witness["fuel"])]:
                if item is not None:
                    connection.execute("INSERT INTO block_inventory VALUES(?,?,?)",
                                       (pad, slot, b"SF2\0" + base64.b64decode(item["bytes"], validate=True)))
            connection.commit()
            original_hash = digest(database)
            def check_database(path):
                reader.require(all(not row["errors"] for row in runner.inspect_fixture_database(path, witnesses).values()),
                               "Committed fixture database differs")
            check_database(database)
            for label, sql in (
                    ("committed pad metadata omitted", "DELETE FROM block_data WHERE data_key='native-recovery-probe'"),
                    ("committed source identity omitted", "DELETE FROM block_record WHERE sf_id='ROCKET_TIER_THREE'"),
                    ("committed fuel slot omitted", "DELETE FROM block_inventory WHERE i_slot=49"),
                    ("committed native item encoding changed", "UPDATE block_inventory SET i_item=substr(i_item,1,3) WHERE i_slot=0")):
                mutated = Path(folder) / "mutated.db"
                with sqlite3.connect(mutated) as clone:
                    connection.backup(clone)
                    clone.execute(sql)
                rejects(label, lambda: check_database(mutated))
                clone.close()
                mutated.unlink()
            reader.require(digest(database) == original_hash, "Read-only fixture oracle modified database")
        finally:
            connection.close()

    log_mutations = {
        "wrong declared transaction cause": full_log.replace(
            "Caused by: java.lang.IllegalStateException: Native overflow item was not admitted exactly",
            "Caused by: java.lang.IllegalStateException: unrelated runtime failure", 1),
        "wrong rollback-complete result": full_log.replace("rollback complete=true", "rollback complete=false", 1),
        "unexpected suppressed transaction error": full_log.replace(
            "Caused by: java.lang.IllegalStateException: Native overflow item was not admitted exactly",
            "Suppressed: java.lang.IllegalStateException: unexpected storage failure\nCaused by: java.lang.IllegalStateException: Native overflow item was not admitted exactly", 1),
        "unexpected shutdown storage exception": full_log + "\n[00:00:00 ERROR]: failed to save chunk\njava.lang.IllegalStateException: disk\n",
        "unexpected owner-thread failure": full_log + "\n[00:00:00 WARN]: Thread failed main thread check: Accessing poi chunk off-main\n",
        "late external network error": full_log + "\n[00:00:00 ERROR]: [PaperVersionFetcher] Error while parsing version\njava.net.UnknownHostException: fill.papermc.io\n",
    }
    for label, changed in log_mutations.items():
        reader.require(changed != full_log, "Log mutation did not change proof")
        rejects(label, lambda: runner.inspect_log(changed, reader.FIXED_CASES, True))
    clean_review = copy.deepcopy(log_review)
    clean_review["classified_startup_network_failures"] = []
    runner.require_clean_log(clean_review)
    contaminated = copy.deepcopy(clean_review)
    contaminated["classified_startup_network_failures"] = ["java.net.UnknownHostException: fill.papermc.io"]
    rejects("strict CI rejects classified startup DNS", lambda: runner.require_clean_log(contaminated))
    reader.require(all(digest(Path(path)) == expected for path, expected in original_hashes.items()),
                   "Reader controls changed original native evidence")
    evidence.parent.mkdir(parents=True, exist_ok=True)
    report = {
        "result": "PASS", "kind": "Reader corruption controls, not additional native executions",
        "positive_native_case_count": 20, "negative_control_count": len(rejected), "negative_controls": rejected,
        "original_proof_unchanged": original_hashes,
        "source_hashes": {name: digest(Path(__file__).with_name(name)) for name in
                          ("verify_rocket_overflow_receipts.py", "run_native_rocket_overflow.py", "test_rocket_overflow_receipts.py")},
        "original_startup_network_blocks": len(log_review["classified_startup_network_failures"]),
    }
    evidence.write_text(json.dumps(report, indent=2) + "\n")
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--proof", type=Path, required=True)
    parser.add_argument("--log", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    report = controls(args.proof, args.log, args.evidence)
    print(json.dumps({"result": report["result"], "negative_controls_rejected": report["negative_control_count"]}))
