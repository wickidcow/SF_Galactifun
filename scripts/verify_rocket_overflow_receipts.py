#!/usr/bin/env python3
"""Strict native-byte reader with declared baseline and bounded recovery expectations."""
import base64
import collections
import copy
import gzip
import hashlib
import uuid
import io
import json
from pathlib import Path
import struct
import sys

CASES = {
    "success": {"cancel_at": 0, "lost_cargo_index": None, "lost_quantity": 0},
    "cancel_first": {"cancel_at": 1, "lost_cargo_index": 25, "lost_quantity": 27},
    "cancel_later": {"cancel_at": 2, "lost_cargo_index": 26, "lost_quantity": 28},
}

# Frozen before candidate execution. Deliberately destructive foreign callbacks do
# not receive a conservation PASS; their exact remaining items and lock are checked.
FIXED_CASES = {
    "success": {"outcome": "commit", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": None},
    "cancel_first": {"outcome": "rollback", "calls": 1, "events": 1, "cancel_at": 1, "final_cancelled": [1], "cause": "Native overflow item was not admitted exactly"},
    "cancel_later": {"outcome": "rollback", "calls": 2, "events": 2, "cancel_at": 2, "final_cancelled": [2], "cause": "Native overflow item was not admitted exactly"},
    "late_cancel": {"outcome": "rollback", "calls": 1, "events": 1, "cancel_at": 0, "final_cancelled": [1], "cause": "Native overflow item was not admitted exactly"},
    "late_uncancel": {"outcome": "commit", "calls": 11, "events": 11, "cancel_at": 1, "final_cancelled": [], "cause": None},
    "writer_before": {"outcome": "rollback", "calls": 2, "events": 1, "cancel_at": 0, "final_cancelled": [], "cause": "native fixture: overflow writer before spawn"},
    "writer_after": {"outcome": "rollback", "calls": 2, "events": 2, "cancel_at": 0, "final_cancelled": [], "cause": "native fixture: overflow writer after spawn"},
    "returned_foreign": {"outcome": "locked", "calls": 2, "events": 2, "cancel_at": 0, "final_cancelled": [], "cause": "Native overflow writer returned a different item", "physical_payload_units": 0, "source_payload_units": 6, "missing_payload_units": 702, "extra_payload_units": 0},
    "transformed": {"outcome": "locked", "calls": 2, "events": 2, "cancel_at": 0, "final_cancelled": [], "cause": "Native overflow item was not admitted exactly", "physical_payload_units": 0, "source_payload_units": 6, "missing_payload_units": 702, "extra_payload_units": 0},
    "disappeared_admitted": {"outcome": "locked", "calls": 2, "events": 2, "cancel_at": 0, "final_cancelled": [2], "cause": "Native overflow item was not admitted exactly", "physical_payload_units": 27, "source_payload_units": 6, "missing_payload_units": 675, "extra_payload_units": 0},
    "source_replaced": {"outcome": "locked", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "Rocket changed during destination insertion", "physical_payload_units": 702, "source_payload_units": 0, "missing_payload_units": 6, "extra_payload_units": 0},
    "destination_slot_replaced": {"outcome": "locked", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "Landing inventory changed during insertion", "physical_payload_units": 0, "source_payload_units": 6, "missing_payload_units": 702, "extra_payload_units": 0},
    "destination_block_replaced": {"outcome": "locked", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "Landing chest was detached or replaced", "physical_payload_units": 356, "source_payload_units": 6, "missing_payload_units": 352, "extra_payload_units": 6},
    "destination_chest_replaced": {"outcome": "locked", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "Landing chest was detached or replaced", "physical_payload_units": 356, "source_payload_units": 6, "missing_payload_units": 352, "extra_payload_units": 6},
    "pad_replaced": {"outcome": "locked", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "Debited cargo changed during overflow delivery", "physical_payload_units": 0, "source_payload_units": 6, "missing_payload_units": 702, "extra_payload_units": 0},
    "cargo_replaced": {"outcome": "locked", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "Debited cargo changed during overflow delivery", "physical_payload_units": 665, "source_payload_units": 6, "missing_payload_units": 37, "extra_payload_units": 0},
    "source_before": {"outcome": "rollback", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "native fixture: source writer source_before"},
    "source_after": {"outcome": "rollback", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "native fixture: source writer source_after"},
    "source_data_after": {"outcome": "rollback", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": "native fixture: source writer source_data_after"},
    "fresh_wrapper": {"outcome": "commit", "calls": 11, "events": 11, "cancel_at": 0, "final_cancelled": [], "cause": None},
}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def nbt(data):
    """Decode all standard NBT types, retaining numeric/list/array tag types."""
    require(len(data) <= 1048576, "Oversized native stack image")
    if data.startswith(b"\x1f\x8b"):
        data = gzip.decompress(data)
    require(len(data) <= 1048576, "Oversized decoded native stack image")
    stream = io.BytesIO(data)

    def take(count):
        value = stream.read(count)
        require(len(value) == count, "Truncated native NBT")
        return value

    def number(fmt):
        return struct.unpack(">" + fmt, take(struct.calcsize(fmt)))[0]

    def string():
        return take(number("H")).decode("utf-8")

    def payload(tag, depth=0):
        require(depth < 64, "Excessive native NBT nesting")
        if tag in (1, 2, 3, 4, 5, 6):
            return number({1: "b", 2: "h", 3: "i", 4: "q", 5: "f", 6: "d"}[tag])
        if tag == 7:
            length = number("i")
            require(0 <= length <= 1048576, "Bad native byte-array length")
            return take(length)
        if tag == 8:
            return string()
        if tag == 9:
            subtype, length = number("B"), number("i")
            require(0 <= length <= 65536 and (subtype != 0 or length == 0), "Bad native list")
            return subtype, tuple(payload(subtype, depth + 1) for _ in range(length))
        if tag == 10:
            value = {}
            while True:
                subtype = number("B")
                if subtype == 0:
                    return value
                name = string()
                require(name not in value, "Duplicate native compound key")
                value[name] = (subtype, payload(subtype, depth + 1))
        if tag in (11, 12):
            length = number("i")
            require(0 <= length <= 65536, "Bad native array length")
            return tuple(number("i" if tag == 11 else "q") for _ in range(length))
        raise RuntimeError("Unknown native NBT type " + str(tag))

    tag = number("B")
    require(tag == 10 and string() == "", "Native image is not an unnamed compound")
    result = payload(tag)
    require(not stream.read(1), "Trailing native NBT bytes")
    return result


def native_stack(item):
    require(type(item["amount"]) is int and item["amount"] > 0 and item["type"] != "AIR", "Invalid native stack")
    raw = base64.b64decode(item["bytes"], validate=True)
    unit = base64.b64decode(item["unitBytes"], validate=True)
    decoded, decoded_unit = nbt(raw), nbt(unit)
    require(decoded.get("count") == (3, item["amount"]), "Native count disagrees with receipt")
    require(decoded.get("id") == (8, "minecraft:" + item["type"].lower()), "Native type disagrees with receipt")
    normalized = copy.deepcopy(decoded)
    normalized["count"] = (3, 1)
    require(normalized == decoded_unit, "Full native bytes differ from unit identity beyond count")
    return unit


def ledger(items):
    result = collections.Counter()
    for item in items:
        if item is None:
            continue
        identity = native_stack(item)
        result[identity] += item["amount"]
    return result


def review(root):
    reports = []
    for name, expected in CASES.items():
        row = json.loads((root / (name + ".json")).read_text())
        require(row["case"] == name and row["ownerThread"] and row["invocationFailure"] is None, "Fixture incomplete")
        require(row["cargoCapacity"] == 36 and row["destinationCapacity"] == 27, "Supported overflow dimensions changed")
        require(len(row["cargoBefore"]) == 36 and all(item["amount"] == i + 2 and item["type"] == "DIAMOND"
                for i, item in enumerate(row["cargoBefore"])), "Predetermined native cargo changed")
        require(len(ledger(row["cargoBefore"])) == 36, "Distinct PDC identities collapsed")
        require(row["expectedDelivery"][2:] == row["cargoBefore"] and len(row["expectedDelivery"]) == 38, "Payload order differs")
        require(row["expectedDelivery"][0]["amount"] == 5 and row["expectedDelivery"][1]["amount"] == 1, "Fuel or rocket payload differs")
        require(row["destinationBefore"] == [None] * 27, "Baseline destination not empty")
        require(row["sourceTypeAfter"] == "AIR" and row["sourceIdAfter"] is None and row["sourceDataAfter"] is None
                and row["skullPdcAfter"] is None and not row["lockedAfter"], "Unchanged-master source disposition differs")
        require(row["cargoAfter"] == [None] * 36 and row["physicalFuelBefore"] == row["physicalFuelAfter"], "Source cargo or physical fuel differs")
        require(row["destinationAfter"] == row["expectedDelivery"][:27], "Committed native destination bytes differ")
        require(row["foreignBefore"]["uuid"] == row["foreignAfter"]["uuid"] and row["foreignAfter"]["valid"]
                and row["foreignBefore"]["stack"] == row["foreignAfter"]["stack"], "Unrelated item entity changed")
        require(row["cancelAt"] == expected["cancel_at"] and row["spawnAttempts"] == 11 and len(row["events"]) == 11, "Real spawn event count differs")
        require([event["index"] for event in row["events"]] == list(range(1, 12)), "Spawn callback order differs")
        require([event["entity"]["stack"] for event in row["events"]] == row["expectedDelivery"][27:], "Real event item bytes differ")
        cancelled = [event for event in row["events"] if event["cancelled"]]
        require(len(cancelled) == bool(expected["cancel_at"]), "Cancellation witness absent or extra")
        if cancelled:
            require(cancelled[0]["index"] == expected["cancel_at"], "Wrong real event cancelled")
            observed = next(item for item in row["seenEntitiesAfter"] if item["uuid"] == cancelled[0]["entity"]["uuid"])
            require(not observed["valid"] and observed["dead"], "Cancelled native entity was admitted")
        live = row["liveItemsAfter"]
        require(all(item["valid"] and not item["dead"] for item in live)
                and len(live) == 11 - bool(expected["cancel_at"]), "Live native overflow count differs")
        before = ledger(row["expectedDelivery"])
        after = ledger(row["destinationAfter"] + [item["stack"] for item in live])
        extra, missing = after - before, before - after
        require(not extra, "Duplicated or transformed output")
        expected_missing = collections.Counter()
        if expected["lost_cargo_index"] is not None:
            lost = row["cargoBefore"][expected["lost_cargo_index"]]
            expected_missing = ledger([lost])
            require(lost["amount"] == expected["lost_quantity"], "Predetermined lost amount differs")
        require(missing == expected_missing, "Baseline native loss differs from frozen expectation")
        reports.append({"case": name, "conservation_pass": not missing, "lost_quantity": sum(missing.values()),
                        "live_drops": len(live), "spawn_events": 11, "exact_full_native_identity": True,
                        "source_removed": True, "reservation_released": True})
    require(sum(not case["conservation_pass"] for case in reports) == 2, "Expected two native baseline regressions")
    return {"result": "BASELINE_REPRODUCED", "positive_controls": 1, "expected_native_failures": 2,
            "cases": reports, "scope": "Actual unchanged finishLaunch on native Paper with a synthetic actor; no connected launch or teleport claim"}


def validate_images(value):
    if isinstance(value, dict):
        if {"type", "amount", "bytes", "unitBytes"} <= value.keys():
            native_stack(value)
            return 1
        return sum(validate_images(child) for child in value.values())
    if isinstance(value, list):
        return sum(validate_images(child) for child in value)
    return 0


def categories(counter, row):
    cargo = ledger(row["cargoBefore"])
    fuel, rocket = (native_stack(item) for item in row["expectedDelivery"][:2])
    return {"cargo": sum(counter[identity] for identity in cargo), "remaining_fuel": counter[fuel],
            "rocket": counter[rocket], "total": sum(counter.values())}


def verify_recovery_record(root, row):
    """Read the actual forced GFR1 receipt, independently of the Java recovery codec."""
    capture = row.get("recoveryCapture", {})
    require(capture.get("verified") is True and capture.get("journalReopened") is True,
            "Missing native recovery journal verification")
    filename = capture.get("journalFile", "")
    require(isinstance(filename, str) and Path(filename).name == filename and filename.endswith(".pending"),
            "Invalid recovery receipt filename")
    path = root / "native-recovery-evidence" / filename
    require(path.is_file() and not path.is_symlink() and 32 < path.stat().st_size <= 16 * 1024 * 1024 + 256,
            "Missing or oversized native recovery receipt")
    raw = path.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == capture.get("journalSha256"), "Recovery receipt digest differs")
    body = raw[:-32]
    require(hashlib.sha256(body).digest() == raw[-32:], "Recovery receipt checksum differs")

    def decoder(data):
        stream = io.BytesIO(data)
        def take(length):
            require(0 <= length <= len(data) - stream.tell(), "Invalid recovery image length")
            return stream.read(length)
        def integer():
            return struct.unpack(">i", take(4))[0]
        def blob():
            return take(integer())
        def site():
            return (str(uuid.UUID(bytes=take(16))), integer(), integer(), integer())
        return stream, take, integer, blob, site

    stream, take, integer, blob, site = decoder(body)
    require(integer() == 0x47465231, "Wrong recovery journal version")
    source, destination = site(), site()
    require(str(uuid.UUID(bytes=take(16))) == capture.get("attempt"), "Recovery attempt differs")
    image = blob()
    require(stream.read(1) == b"" and len(image) == capture.get("bytes")
            and hashlib.sha256(image).hexdigest() == capture.get("sha256"), "Recovery image differs")
    require(filename == "_".join(map(str, source)) + ".pending", "Recovery source filename differs")
    stream, take, integer, blob, site = decoder(image)
    require(integer() == 0x47464932, "Native recovery must capture explicit retained payload")
    block_images = [blob(), blob(), blob()]

    def block_image(data):
        block_stream, _, number, value, location = decoder(data)
        require(number() == 0x47464232, "Wrong recovery block version")
        position = location()
        block = value().decode("utf-8")
        identity = value().decode("utf-8")
        count = number()
        require(0 <= count <= 65536, "Invalid recovery SF data count")
        entries = {}
        for _ in range(count):
            key, val = value().decode("utf-8"), value().decode("utf-8")
            require(key not in entries, "Duplicate recovery SF data key")
            entries[key] = val
        pdc, extra = value(), value()
        require(block_stream.read(1) == b"", "Trailing recovery block bytes")
        return position, block, identity, entries, pdc, extra

    s, p, d = map(block_image, block_images)
    require(s[0] == source and d[0] == destination and p[0] == (source[0], source[1], source[2] - 1, source[3]),
            "Recovery block locations differ")
    require(s[1] == row["sourceBlockDataBefore"] and s[3] == row["sourceDataBefore"]
            and s[4] == base64.b64decode(row["skullPdcBefore"], validate=True)
            and s[5] == base64.b64decode(row["skullProfileBefore"]["bytes"], validate=True),
            "Recovery source image differs")
    require(p[1].split("[")[0] == "minecraft:" + row["padTypeBefore"].lower()
            and p[4] == base64.b64decode(capture["padPdc"], validate=True),
            "Recovery pad identity differs")
    pad_stream, _, pad_int, pad_blob, _ = decoder(p[5])
    require(pad_int() == 0x47465031 and pad_int() == 18
            and len(capture["padNonCargo"]) == 18, "Recovery pad layout differs")
    for slot, item in enumerate(capture["padNonCargo"], 36):
        expected = b"" if item is None else base64.b64decode(item["bytes"], validate=True)
        require(pad_int() == slot and pad_blob() == expected, "Recovery non-cargo slot differs")
        if slot == 49:
            require(item == row["physicalFuelBefore"], "Recovery pad fuel differs")
    require(pad_stream.read(1) == b"", "Trailing pad metadata")
    marker = native_stack(capture["padNonCargo"][0])
    require(nbt(marker).get("id") == (8, "minecraft:paper"), "Missing non-cargo marker")
    require(d[1].split("[")[0] == "minecraft:chest"
            and d[4] == base64.b64decode(capture["landingPdc"], validate=True)
            and d[5] == base64.b64decode(capture["landingStateItem"], validate=True),
            "Recovery landing block/state differs")
    require(nbt(d[4]).get("nativerocketoverflowprobe:landing") is not None,
            "Missing landing PDC witness")
    require(nbt(d[5]).get("id") == (8, "minecraft:chest"), "Missing native chest state item")

    def stacks(items):
        return [b"" if item is None else base64.b64decode(item["bytes"], validate=True) for item in items]

    def indexed(expected, count):
        require(integer() == count == len(expected), "Recovery slot count differs")
        for index, value in enumerate(stacks(expected)):
            require(integer() == index and blob() == value, "Recovery indexed native item differs")

    indexed(row["cargoBefore"], 36)
    indexed(row["destinationBefore"], 27)
    indexed(row["expectedDelivery"][:27], 27)
    leftovers = stacks(row["expectedDelivery"][27:])
    require(integer() == len(leftovers) == capture.get("overflow") == 11, "Recovery overflow count differs")
    require(all(blob() == item for item in leftovers), "Recovery overflow bytes differ")
    retained = stacks(row["expectedDelivery"][:2])
    require(integer() == len(retained) == 2 and all(blob() == item for item in retained),
            "Recovery retained fuel or rocket bytes differ")
    require(stream.read(1) == b"", "Trailing recovery image bytes")
    require(capture.get("cargoSlots") == 36 and capture.get("landingSlots") == 27, "Recovery capture dimensions differ")
    observed = capture.get("overflowEvidence", [])
    require(len(observed) == 2, "Missing native overflow identity witnesses")
    prefix = filename.removesuffix(".pending") + "_" + capture["attempt"] + "_overflow_"
    entity_ids = set()
    for index, witness in enumerate(observed):
        require(witness["index"] == index and witness["world"] == destination[0]
                and witness["admitted"] is (index == 0), "Invalid native overflow witness")
        require(witness["entity"] not in entity_ids, "Duplicate native overflow entity")
        entity_ids.add(witness["entity"])
        for admitted in (False, True):
            evidence_path = path.parent / (prefix + str(index) + (".admitted" if admitted else ".intent"))
            if admitted and index == 1:
                require(not evidence_path.exists(), "Canceled overflow has admission record")
                continue
            require(evidence_path.is_file() and not evidence_path.is_symlink()
                    and evidence_path.stat().st_size == 153, "Missing or malformed overflow evidence")
            evidence = evidence_path.read_bytes()
            require(hashlib.sha256(evidence[:-32]).digest() == evidence[-32:], "Overflow evidence checksum differs")
            evidence_stream, read, number, _, _ = decoder(evidence[:-32])
            require(number() == 0x47464f31 and read(1) == bytes([int(admitted)])
                    and str(uuid.UUID(bytes=read(16))) == capture["attempt"] and number() == index,
                    "Overflow evidence attempt or index differs")
            require(str(uuid.UUID(bytes=read(16))) == witness["world"]
                    and str(uuid.UUID(bytes=read(16))) == witness["entity"],
                    "Overflow evidence native identity differs")
            require(read(32) == hashlib.sha256(raw).digest()
                    and read(32) == hashlib.sha256(leftovers[index]).digest()
                    and evidence_stream.read(1) == b"", "Overflow evidence does not bind prepared item")


def review_fixed(root):
    reports = []
    checked_images = 0
    for name, expected in FIXED_CASES.items():
        row = json.loads((root / (name + ".json")).read_text())
        checked_images += validate_images(row)
        verify_recovery_record(root, row)
        require(row["case"] == name and row["ownerThread"] is True and row["invocationFailure"] is None,
                name + ": fixture incomplete")
        require(row["cargoCapacity"] == 36 and row["destinationCapacity"] == 27, name + ": native dimensions differ")
        require(len(row["cargoBefore"]) == 36 and len(row["expectedDelivery"]) == 38
                and row["expectedDelivery"][2:] == row["cargoBefore"], name + ": payload order differs")
        for slot, item in enumerate(row["cargoBefore"]):
            require(item["type"] == "DIAMOND" and item["amount"] == slot + 2, name + ": frozen cargo changed")
            tags = nbt(base64.b64decode(item["bytes"]))["components"][1]["minecraft:custom_data"][1]["PublicBukkitValues"][1]
            require(tags == {"nativerocketoverflowprobe:case": (8, name),
                             "nativerocketoverflowprobe:slot": (3, slot),
                             "nativerocketoverflowprobe:ledger": (4, 9007199254741111 + slot),
                             "nativerocketoverflowprobe:bytes": (7, bytes((255, 0, slot, 128)))},
                    name + ": typed native PDC differs")
        planned = ledger(row["expectedDelivery"])
        require(categories(planned, row) == {"cargo": 702, "remaining_fuel": 5, "rocket": 1, "total": 708},
                name + ": full planned payload differs")
        require(len(ledger(row["cargoBefore"])) == 36, name + ": native PDC identities collapsed")
        original_data = {"fuel": "8", "fuelType": "ATMOSPHERIC_GAS_HYDROGEN", "isLaunching": "true",
                         "launchState": "LAUNCHING", "unknown-owner-note": "preserve " + name}
        require(row["sourceDataBefore"] == original_data and row["skullProfileBefore"] is not None,
                name + ": original source fuel/profile not seeded")
        require(nbt(base64.b64decode(row["skullPdcBefore"])) == {
            "nativerocketoverflowprobe:source": (8, "source " + name)}, name + ": original skull PDC changed")
        require(row["physicalFuelBefore"] == row["physicalFuelAfter"] and row["physicalFuelBefore"]["type"] == "LAVA_BUCKET"
                and row["physicalFuelBefore"]["amount"] == 1, name + ": physical fuel slot changed")
        require(row["destinationBefore"] == [None] * 27, name + ": destination not empty before launch")
        require(row["freshWrapperSameObject"] is False and row["freshWrapperSameBackend"] is True,
                name + ": native wrapper/backend identity control absent")
        require(row["foreignBefore"] == row["foreignAfter"] and row["foreignAfter"]["valid"]
                and not row["foreignAfter"]["dead"], name + ": unrelated native item changed")
        require(row["cancelAt"] == expected["cancel_at"] and row["writerCalls"] == expected["calls"]
                and row["spawnAttempts"] == expected["events"], name + ": writer/event count differs")
        require(row["sourceWrites"] == int(name in ("source_before", "source_after", "source_data_after")),
                name + ": source fault boundary differs")
        events, finals, observed = row["events"], row["finalEvents"], row["seenEntitiesAfter"]
        require(len(events) == len(finals) == len(observed) == expected["events"], name + ": event ledger incomplete")
        require([event["index"] for event in events] == list(range(1, expected["events"] + 1)), name + ": event order differs")
        require([event["beforeFault"] for event in events] == row["expectedDelivery"][27:27 + expected["events"]],
                name + ": own spawn native bytes differ")
        own_ids = [event["entity"]["uuid"] for event in events]
        require(len(set(own_ids)) == len(own_ids) and [event["uuid"] for event in finals] == own_ids
                and [entity["uuid"] for entity in observed] == own_ids, name + ": native entity identity differs")
        require([i + 1 for i, event in enumerate(finals) if event["cancelled"]] == expected["final_cancelled"],
                name + ": final native cancellation differs")
        high_cancelled = ([expected["cancel_at"]] if expected["cancel_at"] else [])
        if name == "disappeared_admitted":
            high_cancelled = [2]
        require([event["index"] for event in events if event["cancelled"]] == high_cancelled,
                name + ": early event witness differs")
        live = row["localItemsAfter"]
        require(len({entity["uuid"] for entity in live}) == len(live) and all(entity["valid"] and not entity["dead"] for entity in live),
                name + ": live native item ledger differs")
        foreign_id = row["foreignBefore"]["uuid"]
        require([entity for entity in live if entity["uuid"] == foreign_id] == [row["foreignAfter"]],
                name + ": unrelated item not present exactly once")
        non_control = [entity for entity in live if entity["uuid"] != foreign_id]
        require({entity["uuid"] for entity in row["liveItemsAfter"]} <= {entity["uuid"] for entity in non_control},
                name + ": case-marked native item escaped the observed landing area")
        outcome = expected["outcome"]
        require(row["lockedAfter"] is (outcome == "locked"), name + ": reservation disposition differs")
        source_representation = collections.Counter()
        if outcome == "commit":
            require(row["sourceTypeAfter"] == "AIR" and row["sourceIdAfter"] is None and row["sourceDataAfter"] is None
                    and row["skullPdcAfter"] is None and row["skullProfileAfter"] is None, name + ": committed source remains")
        elif name == "source_replaced":
            foreign_data = dict(original_data, fuel="9", **{"unknown-owner-note": "foreign source", "isLaunching": "foreign-lock", "launchState": "FOREIGN_RESERVED"})
            require(row["sourceTypeAfter"] == "PLAYER_HEAD" and row["sourceIdAfter"] == "ROCKET_TIER_THREE"
                    and row["foreignSourceData"] == row["sourceDataAfter"] == foreign_data
                    and row["skullPdcAfter"] == row["foreignSourcePdc"] and row["skullProfileAfter"] is None,
                    name + ": foreign same-ID source was changed")
            require(nbt(base64.b64decode(row["skullPdcAfter"])) == {
                "nativerocketoverflowprobe:foreign_source": (4, 9007199254741999)}, name + ": foreign source PDC differs")
        else:
            wanted_data = dict(original_data)
            if outcome == "rollback":
                wanted_data.update(isLaunching="false", launchState="READY")
            require(row["sourceTypeAfter"] == "PLAYER_HEAD" and row["sourceIdAfter"] == "ROCKET_TIER_THREE"
                    and row["sourceDataAfter"] == wanted_data and row["skullPdcBefore"] == row["skullPdcAfter"]
                    and row["skullProfileBefore"] == row["skullProfileAfter"]
                    and row["sourceBlockDataBefore"] == row["sourceBlockDataAfter"],
                    name + ": source block/profile/PDC/full stored fuel data differs")
            # This describes the still-placed source, not a second physical
            # fuel/rocket stack or a claim that uncertain cargo is saved.
            source_representation = ledger(row["expectedDelivery"][:2])
        expected_cargo = row["cargoBefore"] if outcome == "rollback" or name == "source_replaced" else [None] * 36
        if name == "cargo_replaced":
            expected_cargo = row["cargoBefore"][:35] + [row["replacement"]]
        require(row["cargoAfter"] == expected_cargo, name + ": exact source cargo disposition differs")
        require(row["padTypeAfter"] == ("OBSIDIAN" if name == "pad_replaced" else row["padTypeBefore"]),
                name + ": original/foreign pad was changed")
        expected_recovery = [None] * 27
        if name == "disappeared_admitted":
            expected_recovery[0] = row["cargoBefore"][25]
        require(row["recoveryAfter"] == expected_recovery, name + ": already-delivered control differs")
        expected_destination = row["expectedDelivery"][:27] if outcome == "commit" else [None] * 27
        if name == "destination_slot_replaced":
            expected_destination[8] = row["replacement"]
        require(row["destinationAfter"] == expected_destination, name + ": retained native inventory contents differ")
        if name in ("destination_block_replaced", "destination_chest_replaced"):
            wanted_actual = None if name == "destination_block_replaced" else [row["replacement"]] + [None] * 26
            require(row["destinationBackendStillSame"] is False and row["actualDestinationAfter"] == wanted_actual
                    and row["destinationTypeAfter"] == ("OBSIDIAN" if wanted_actual is None else "CHEST"),
                    name + ": foreign placed destination was touched")
            external = row["destinationSpawnEvents"]
            require(27 <= len(external) <= 49 and len({entity["uuid"] for entity in external}) == len(external),
                    name + ": native container-removal split count differs")
            require(not (set(own_ids) & {entity["uuid"] for entity in external})
                    and {entity["uuid"] for entity in non_control} == {entity["uuid"] for entity in external},
                    name + ": foreign container drops were removed or confused with own entities")
            require(ledger([entity["stack"] for entity in external]) == ledger(row["expectedDelivery"][:27])
                    and ledger([entity["stack"] for entity in non_control]) == ledger(row["expectedDelivery"][:27]),
                    name + ": external 356-unit native container spill differs")
        else:
            require(row["destinationBackendStillSame"] is True and row["actualDestinationAfter"] == expected_destination
                    and row["destinationTypeAfter"] == "CHEST" and row["destinationSpawnEvents"] == [],
                    name + ": destination attachment differs")
        if outcome == "commit":
            require(len(non_control) == 11 and {entity["uuid"] for entity in non_control} == set(own_ids)
                    and ledger([entity["stack"] for entity in non_control]) == ledger(row["expectedDelivery"][27:]),
                    name + ": committed native overflow differs")
        elif name == "transformed":
            require(len(non_control) == 1 and non_control[0]["uuid"] == own_ids[1]
                    and non_control[0]["stack"] == row["replacement"], name + ": transformed foreign entity was touched")
        elif name not in ("destination_block_replaced", "destination_chest_replaced"):
            require(non_control == [], name + ": own item escaped rollback")
        for index, entity in enumerate(observed):
            remains = outcome == "commit" or (name == "transformed" and index == 1)
            require(entity["valid"] is remains and entity["dead"] is not remains,
                    name + ": own entity cleanup/admission differs")
            if remains:
                wanted = row["replacement"] if name == "transformed" else row["expectedDelivery"][27 + index]
                require(entity["stack"] == wanted, name + ": retained owned entity changed native bytes")
        physical_items = row["cargoAfter"] + (row["actualDestinationAfter"] or []) + row["recoveryAfter"] + [entity["stack"] for entity in non_control]
        physical = ledger(physical_items)
        foreign_items = ledger([row["replacement"]]) if name in (
            "transformed", "destination_slot_replaced", "destination_chest_replaced", "cargo_replaced") else collections.Counter()
        wanted_payload = row["expectedDelivery"] if outcome == "commit" else row["cargoBefore"] if outcome == "rollback" or name == "source_replaced" else []
        if name == "disappeared_admitted":
            wanted_payload = [row["cargoBefore"][25]]
        elif name in ("destination_block_replaced", "destination_chest_replaced"):
            wanted_payload = row["expectedDelivery"][:27]
        elif name == "cargo_replaced":
            wanted_payload = row["cargoBefore"][:35]
        wanted_physical = ledger(wanted_payload)
        require(physical == wanted_physical + foreign_items, name + ": exact physical quantity/metadata ledger differs")
        accounting = wanted_physical + source_representation
        missing, extra = planned - accounting, accounting - planned
        if outcome == "locked":
            require(sum(wanted_physical.values()) == expected["physical_payload_units"]
                    and sum(source_representation.values()) == expected["source_payload_units"]
                    and sum(missing.values()) == expected["missing_payload_units"]
                    and sum(extra.values()) == expected["extra_payload_units"], name + ": frozen uncertain-state accounting differs")
        else:
            require(not missing and not extra, name + ": normal commit/complete recovery did not account for all payload identities")
        reports.append({"case": name, "outcome": outcome, "conservation_pass": outcome != "locked",
                        "physical_payload_items": categories(wanted_physical, row),
                        "source_stored_fuel": None if row["sourceDataAfter"] is None else row["sourceDataAfter"].get("fuel"),
                        "retained_original_source_representation": categories(source_representation, row),
                        "missing_including_source_representation": categories(missing, row),
                        "extra_including_source_representation": categories(extra, row),
                        "foreign_item_units_preserved": sum(foreign_items.values()),
                        "own_spawn_events": expected["events"], "external_container_spawn_events": len(row["destinationSpawnEvents"]),
                        "full_typed_native_bytes_checked": True, "reservation_locked": row["lockedAfter"]})
    return {"result": "BOUNDED_EXPECTATIONS_PASS", "commit_cases": 3, "complete_rollback_cases": 8,
            "locked_uncertain_cases": 9, "native_stack_images_decoded": checked_images, "cases": reports,
            "scope": "Actual finishLaunch on native Paper with a synthetic actor. Conservation applies to 3 commits and 8 fully accounted rollbacks. The 9 destructive/uncertain controls check exact remaining items, foreign preservation and lock; they are not conservation passes. Stored original fuel8 is distinct from the planned remaining-fuel payload5. Chest replacement exposes external fuel/rocket copies plus the locked original source. No connected launch, teleport, Folia, durable/crash recovery or arbitrary listener atomicity claim."}


if __name__ == "__main__":
    function = review_fixed if len(sys.argv) > 2 and sys.argv[2] == "fixed" else review
    print(json.dumps(function(Path(sys.argv[1])), indent=2))
