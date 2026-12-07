#!/usr/bin/env python3
"""Retained native baseline/fixed runner with exact source, input and log checks."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time
import zipfile
from urllib.request import Request, urlopen

ACTIVE_WORK = None
ACTIVE_PHASE = 'preflight'
PAPER_SHA256 = '2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def verify_journal_release_receipts(rows):
    """An in-memory rollback must not grant release for a durable reservation."""
    def gate(row, field, physical):
        actual = row.get(field)
        require(isinstance(actual, dict) and set(actual) ==
                {'physicalRollbackComplete', 'rollbackComplete', 'mayReleaseLaunch'}
                and actual['physicalRollbackComplete'] is physical
                and actual['rollbackComplete'] is False and actual['mayReleaseLaunch'] is False,
                'Invalid journal release authority: ' + field)

    require(set(rows) == {'journal_success', 'journal_cancel', 'journal_outcome_conflict',
                          'journal_shared_destination'}, 'Incomplete journal release receipts')
    success = rows['journal_success']
    require(success.get('verified') is True and success.get('pending') is True
            and success.get('failureGate') == {} and success.get('retryGate') == {},
            'Successful journal transaction unexpectedly claims failure release evidence')
    for name, physical in [('journal_cancel', True), ('journal_outcome_conflict', False),
                           ('journal_shared_destination', False)]:
        row = rows[name]
        require(row.get('verified') is True, 'Unverified journal failure: ' + name)
        gate(row, 'failureGate', physical)
        if name == 'journal_cancel':
            gate(row, 'retryGate', False)
            require(row.get('pending') is True, 'Rollback reservation lost')
        elif name == 'journal_outcome_conflict':
            require(row.get('retryGate') == {} and row.get('pending') is True,
                    'Terminal conflict reservation lost')
        else:
            require(row.get('newSpawnEvents') == 0 and row.get('sourceUnchanged') is True
                    and row.get('destinationUnchanged') is True, 'Shared destination refusal mutated state')


def verify_saved_state(before, after, name, *, mid_transfer=False):
    """Compare native item contents, not GZIP bytes or unordered NBT compound order.
    Original receipt and journal bytes remain independently hash-pinned.
    """
    import verify_rocket_overflow_receipts as reader

    def stack(a, b, label):
        if a is None or b is None:
            require(a is b, 'Saved slot presence differs: ' + label)
            return
        require(set(a) == set(b) == {'type', 'amount', 'bytes', 'unitBytes'},
                'Saved stack shape differs: ' + label)
        reader.native_stack(a)
        reader.native_stack(b)
        require(a['type'] == b['type'] and a['amount'] == b['amount'],
                'Saved stack quantity/type differs: ' + label)
        for field in ('bytes', 'unitBytes'):
            require(reader.nbt(base64.b64decode(a[field], validate=True)) ==
                    reader.nbt(base64.b64decode(b[field], validate=True)),
                    'Saved typed NBT differs: ' + label + '/' + field)

    a, b = dict(before), dict(after)
    for field, count in (('cargo', 36), ('landingSlots', 27)):
        left, right = a.pop(field), b.pop(field)
        require(len(left) == len(right) == count, 'Saved slot layout differs: ' + name)
        for slot, (x, y) in enumerate(zip(left, right)):
            stack(x, y, name + '/' + field + '/' + str(slot))
    for field in ('fuel', 'padMarker', 'sourceProfile'):
        if field == 'sourceProfile' and field not in a and field not in b:
            continue
        require(field in a and field in b, 'Missing saved field: ' + field)
        if field == 'padMarker':
            require(a[field] is not None and a[field]['type'] == 'GRAY_STAINED_GLASS_PANE',
                    'Generated background differs: ' + name)
        stack(a.pop(field), b.pop(field), name + '/' + field)
    def entity(left, right, label):
        left, right = dict(left), dict(right)
        stack(left.pop('stack'), right.pop('stack'), label)
        require(left == right, 'Saved entity identity differs: ' + label)

    left, right = a.pop('overflowEntities'), b.pop('overflowEntities')
    rollback = name == 'journal_cancel'
    require(len(left) == len(right) == (2 if rollback else 11), 'Saved entity count differs: ' + name)
    ids = set()
    for index, (x, y) in enumerate(zip(left, right)):
        require(set(x) == {'index', 'uuid', 'world', 'admitted', 'stack'} and
                x['index'] == index and x['uuid'] not in ids and x['world'] == a['world'] and
                x['admitted'] is (not rollback or index == 0) and
                (x['stack'] is None) is (rollback or mid_transfer), 'Saved overflow shape differs: ' + name)
        ids.add(x['uuid'])
        entity(x, y, name + '/overflow/' + str(index))
    foreign_a, foreign_b = a.pop('foreignEntity'), b.pop('foreignEntity')
    require(set(foreign_a) == {'uuid', 'world', 'stack'} and foreign_a['uuid'] not in ids
            and foreign_a['world'] == a['world'] and foreign_a['stack']['type'] == 'GOLD_INGOT'
            and foreign_a['stack']['amount'] == 4, 'Saved foreign control differs: ' + name)
    entity(foreign_a, foreign_b, name + '/foreign')
    require(a == b and a.get('padData', {}).get('native-recovery-probe') == name + ':9007199254741111',
            'Saved block, durable pad metadata or journal differs: ' + name)


def verify_saved_overflow_journal(directory, snapshot, name):
    """Independently bind saved entity UUIDs and typed stacks to the original forced GFR1/GFO1 bytes."""
    import io
    import struct
    import uuid
    import verify_rocket_overflow_receipts as reader

    def checked(path):
        require(path.is_file() and not path.is_symlink() and
                32 < path.stat().st_size <= 16 * 1024 * 1024 + 256,
                'Missing or oversized saved overflow receipt: ' + path.name)
        raw = path.read_bytes()
        require(len(raw) > 32 and hashlib.sha256(raw[:-32]).digest() == raw[-32:],
                'Invalid saved overflow receipt checksum: ' + path.name)
        return raw

    def decode(data):
        stream = io.BytesIO(data)
        def take(n):
            require(0 <= n <= len(data) - stream.tell(), 'Truncated saved overflow receipt')
            return stream.read(n)
        def integer():
            return struct.unpack('>i', take(4))[0]
        def blob():
            return take(integer())
        return stream, take, integer, blob

    pending = list(directory.glob('*.pending'))
    require(len(pending) == 1, 'Missing unique saved pending receipt: ' + name)
    raw = checked(pending[0])
    stream, take, integer, blob = decode(raw[:-32])
    require(integer() == 0x47465231, 'Invalid saved pending version')
    source, destination = take(28), take(28)
    for site, coords in ((source, snapshot['source']), (destination, snapshot['landing'])):
        require(str(uuid.UUID(bytes=site[:16])) == snapshot['world'] and
                list(struct.unpack('>iii', site[16:])) == coords, 'Saved journal site differs')
    attempt = str(uuid.UUID(bytes=take(16)))
    image = blob()
    require(not stream.read(1), 'Trailing saved pending receipt')
    stream, take, integer, blob = decode(image)
    require(integer() == 0x47464932, 'Saved image missing explicit retained payload')
    for _ in range(3):
        blob()
    for expected in (36, 27, 27):
        require(integer() == expected, 'Invalid saved journal slot count')
        for index in range(expected):
            require(integer() == index, 'Invalid saved journal slot index')
            blob()
    require(integer() == 11, 'Invalid saved overflow plan count')
    planned = [blob() for _ in range(11)]
    require(integer() == 2, 'Invalid saved retained payload count')
    retained = [blob() for _ in range(2)]
    require(retained == [base64.b64decode(item, validate=True) for item in snapshot['retainedPayload']],
            'Saved retained payload differs from original native witness')
    for item in retained:
        reader.nbt(item)
    require(not stream.read(1), 'Trailing saved image')
    prefix = pending[0].name.removesuffix('.pending') + '_' + attempt + '_overflow_'
    expected_files = set()
    for row in snapshot['overflowEntities']:
        index = row['index']
        for admitted in (False, True):
            path = directory / (prefix + str(index) + ('.admitted' if admitted else '.intent'))
            if admitted and not row['admitted']:
                require(not path.exists(), 'Unexpected saved overflow admission')
                continue
            expected_files.add(path.name)
            evidence = checked(path)
            require(len(evidence) == 153, 'Invalid saved overflow record length')
            stream, take, integer, _ = decode(evidence[:-32])
            require(integer() == 0x47464f31 and take(1) == bytes([int(admitted)]) and
                    str(uuid.UUID(bytes=take(16))) == attempt and integer() == index and
                    str(uuid.UUID(bytes=take(16))) == row['world'] and
                    str(uuid.UUID(bytes=take(16))) == row['uuid'] and
                    take(32) == hashlib.sha256(raw).digest() and
                    take(32) == hashlib.sha256(planned[index]).digest() and not stream.read(1),
                    'Saved overflow receipt binding differs: ' + path.name)
        if row['stack'] is not None:
            require(reader.nbt(base64.b64decode(row['stack']['bytes'], validate=True)) == reader.nbt(planned[index]),
                    'Saved native entity payload differs from original plan: ' + name)
    require({p.name for p in directory.iterdir() if p.suffix in ('.intent', '.admitted')} == expected_files,
            'Unexpected saved overflow record set: ' + name)


def validate_abrupt_exit(returncode, output, marker):
    require(returncode == -signal.SIGKILL, 'Expected externally killed native JVM')
    require(output.count(marker) == 1 and output.count('Saved the game') == 1
            and output.index(marker) < output.index('Saved the game'),
            'Missing or reordered native save-all flush acknowledgement')
    require(not re.search(r'Stopping server|Stopping the server|Disabling Galactifun|NATIVE_OVERFLOW_FIXTURE_INCOMPLETE',
                          output, re.I), 'Unexpected graceful shutdown or incomplete fixture')


def verify_direct_inventory_transfers(probe):
    """Require the native inventory-only overload to conserve success and refuse conflicts."""
    import verify_rocket_overflow_receipts as reader
    result = {}
    for name in ('direct_success', 'direct_cargo_conflict', 'direct_source_conflict'):
        path = probe / (name + '.json')
        require(path.is_file() and not path.is_symlink(), 'Missing direct inventory proof: ' + name)
        row = json.loads(path.read_text())
        require(row['case'] == name and len(row['cargoBefore']) == 36
                and len(row['cargoAfter']) == 36 and len(row['destinationAfter']) == 27,
                'Direct inventory dimensions differ: ' + name)
        reader.validate_images(row)
        original = row['cargoBefore']
        require(all(item['type'] == 'DIAMOND' and item['amount'] == slot + 2
                    for slot, item in enumerate(original)), 'Direct inventory seed differs: ' + name)
        require(row['fuelBefore'] == row['fuelAfter'] and row['fuelBefore']['type'] == 'LAVA_BUCKET',
                'Direct physical fuel changed: ' + name)
        if name == 'direct_success':
            require(row['mayRelease'] is None and row['cause'] is None and row['sourceTypeAfter'] == 'AIR'
                    and row['sourceAfter'] is None and row['pdcAfter'] is None
                    and row['cargoAfter'] == [None] * 36 and row['destinationAfter'] == original[:27]
                    and row['leftovers'] == original[27:], 'Direct successful transfer not conserved')
        else:
            require(row['mayRelease'] is False and row['leftovers'] is None
                    and row['sourceTypeAfter'] == 'PLAYER_HEAD' and row['pdcBefore'] == row['pdcAfter']
                    and row['destinationAfter'] == [None] * 27, 'Direct conflict improperly released: ' + name)
            if name == 'direct_cargo_conflict':
                require(row['cause'] == 'Debited cargo changed during overflow delivery'
                        and row['sourceBefore'] == row['sourceAfter']
                        and row['cargoAfter'] == original[:35] + [row['replacement']],
                        'Direct cargo conflict overwritten or not detected')
            else:
                expected = dict(row['sourceBefore'], **{'unknown-owner-note': 'foreign direct source'})
                require(row['cause'] == 'Rocket changed during destination insertion'
                        and row['sourceAfter'] == expected and row['cargoAfter'] == original,
                        'Direct source conflict overwritten or original pad cargo not restored')
        result[name] = sha(path)
    return result


def require_mid_transfer_baseline_acknowledgement(output, marker):
    ack = 'NATIVE_MID_TRANSFER_STORAGE_BASELINE_ACKNOWLEDGED pads=4'
    require(output.count(ack) == 1 and output.count(marker) == 1
            and output.index(ack) < output.index(marker)
            and 'NATIVE_MID_TRANSFER_KILL_BOUNDARY' not in output
            and 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' not in output,
            'Initial core inventory saves not acknowledged before crash preparation')


def saved_receipt_hashes(probe, names):
    original = {}
    for name in names:
        before = probe / (name + '-saved-before.json')
        require(before.is_file() and not before.is_symlink(), 'Missing initial saved-state receipt: ' + name)
        original[str(before.relative_to(probe))] = sha(before)
        for record in sorted((probe / name).iterdir()):
            require(record.is_file() and not record.is_symlink(), 'Unexpected journal entry')
            original[str(record.relative_to(probe))] = sha(record)
    return original


def inspect_fixture_database(database, witnesses):
    """Read committed SQLite state, never flush or repair the running server's storage."""
    import sqlite3
    from contextlib import closing
    import verify_rocket_overflow_receipts as reader

    require(database.is_file() and not database.is_symlink(), 'Missing native fixture database')
    report = {}
    with closing(sqlite3.connect(database.resolve().as_uri() + '?mode=ro', uri=True, timeout=1)) as connection:
        connection.execute('PRAGMA query_only=ON')
        connection.execute('BEGIN')
        for name, witness in witnesses.items():
            x, y, z = witness['source']
            source = f'world;{x}:{y}:{z}'
            pad = f'world;{x}:{y - 1}:{z}'
            errors = []
            for location, expected_id, expected_data in (
                    (pad, 'LAUNCH_PAD_CORE', witness['padData']),
                    (source, witness['sourceId'], witness['sourceData'])):
                actual_id = connection.execute('SELECT sf_id FROM block_record WHERE loc=?', (location,)).fetchall()
                if actual_id != ([] if expected_id is None else [(expected_id,)]):
                    errors.append(location + ': block identity')
                actual_data = dict(connection.execute('SELECT data_key,data_val FROM block_data WHERE loc=?', (location,)))
                expected_encoded = {key: base64.b64encode(value.encode()).decode()
                                    for key, value in (expected_data or {}).items()}
                if actual_data != expected_encoded:
                    errors.append(location + ': block metadata')
            expected_slots = {slot: stack for slot, stack in enumerate(witness['cargo']) if stack is not None}
            if witness['fuel'] is not None:
                expected_slots[49] = witness['fuel']
            actual_slots = dict(connection.execute('SELECT i_slot,i_item FROM block_inventory WHERE loc=?', (pad,)))
            if actual_slots.keys() != expected_slots.keys():
                errors.append(pad + ': inventory slot set')
            for slot in expected_slots.keys() & actual_slots.keys():
                expected = expected_slots[slot]
                reader.native_stack(expected)
                raw = actual_slots[slot]
                if (not isinstance(raw, bytes) or not raw.startswith(b'SF2\0') or
                        reader.nbt(raw[4:]) != reader.nbt(base64.b64decode(expected['bytes'], validate=True))):
                    errors.append(pad + ': typed slot ' + str(slot))
            report[name] = {'errors': errors, 'committed_slots': sorted(actual_slots)}
    return report


def await_fixture_database(database, witnesses, process, evidence, log_path):
    """Paper save-all acknowledges world IO, not Slimefun's delayed SQLite metadata writes."""
    import sqlite3
    deadline = time.monotonic() + 60
    while process.poll() is None and time.monotonic() < deadline:
        require('NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' not in log_path.read_text(errors='replace'),
                'Native fixture failed while waiting for its committed baseline')
        try:
            report = inspect_fixture_database(database, witnesses)
        except sqlite3.OperationalError as failure:
            report = {'database': {'errors': [str(failure)]}}
        evidence.write_text(json.dumps(report, indent=2) + '\n')
        if all(not row['errors'] for row in report.values()):
            return report
        time.sleep(0.25)
    raise RuntimeError('Pre-transfer SQLite baseline never became exact; no qualifying crash boundary attempted')


def download_paper(destination, evidence):
    headers = {'User-Agent': 'GalactifunNativeOverflowValidation/1.0 (https://github.com/wickidcow/SF_Galactifun)'}
    with urlopen(Request('https://fill.papermc.io/v3/projects/paper/versions/26.3/builds', headers=headers), timeout=45) as response:
        builds = json.load(response)
    require(isinstance(builds, list), 'Unexpected Paper build metadata')
    record = next((row for row in builds if row.get('id') == 273 and row.get('channel') == 'STABLE'), None)
    require(record is not None, 'Pinned Paper273 stable build absent')
    download = record['downloads']['server:default']
    require(download['checksums']['sha256'] == PAPER_SHA256
            and download['url'].startswith('https://fill-data.papermc.io/'), 'Pinned Paper273 metadata differs')
    (evidence / 'paper-download.json').write_text(json.dumps(record, indent=2) + '\n')
    with urlopen(Request(download['url'], headers=headers), timeout=45) as response, destination.open('wb') as output:
        shutil.copyfileobj(response, output)
    require(sha(destination) == PAPER_SHA256, 'Pinned Paper273 downloaded bytes differ')


def require_clean_log(review):
    require(not review['classified_startup_network_failures']
            and not review['unqualified_runtime_owner_storage_failures'],
            'Clean CI acceptance rejects separately classified startup/network/runtime failures')


def inspect_log(output, cases, fixed):
    clean = re.sub(r'\x1b\[[0-?]*[ -/]*[@-~]', '', output).replace('\r', '')
    lines = [line.strip(' >') for line in clean.splitlines() if line.strip(' >')]
    groups = []
    for line in lines:
        if re.match(r'\[\d\d:\d\d:\d\d (?:INFO|WARN|ERROR|SEVERE|FATAL)\]:', line) or not groups:
            groups.append([line])
        else:
            groups[-1].append(line)
    active = None
    begun, recorded, expected_failures, startup_network = [], [], [], []
    first_case_seen = False
    suspicious = re.compile(r'\b(?:ERROR|SEVERE|FATAL)\b|Exception|Accessing (?:poi|chunk)|Thread .*failed.*check|off[- ](?:main|owner)|AsyncCatcher|Asynchronous (?:entity|chunk|world)|failed to (?:save|load)|database is locked', re.I)
    for group in groups:
        header = group[0]
        begin = re.search(r'NATIVE_OVERFLOW_CASE_BEGIN (\w+)$', header)
        end = re.search(r'NATIVE_OVERFLOW_CASE_RECORDED (\w+) spawnAttempts=(\d+)$', header)
        if begin:
            require(active is None and begin[1] in cases, 'Unexpected case start in full log')
            active = begin[1]
            begun.append(active)
            first_case_seen = True
        if end:
            if fixed:
                require(active == end[1] and int(end[2]) == cases[active]['events'], 'Unexpected case completion in full log')
            recorded.append(end[1])
            active = None
        if not any(suspicious.search(line) for line in group):
            continue
        if fixed and active is not None and '[Galactifun] Rocket cargo transfer failed at Location{' in header:
            expected = cases[active]
            require(expected['outcome'] != 'commit' and active not in expected_failures, 'Unexpected/duplicate production transfer failure')
            complete = str(expected['outcome'] == 'rollback').lower()
            root = 'io.github.addoncommunity.galactifun.util.RocketCargoTransfer$TransferException: Rocket cargo transfer failed; rollback complete=' + complete
            cause = 'Caused by: java.lang.IllegalStateException: ' + expected['cause']
            non_frames = [line for line in group[1:] if not re.match(r'^\s+(?:at \S+|\.\.\. \d+ more)', line)]
            require(non_frames == [root, cause], active + ': unexpected transfer exception/cause/suppression')
            require(any('RocketCargoTransfer.transferPrepared(' in line for line in group)
                    and any('Rocket.finishLaunch(' in line for line in group)
                    and any('NativeRocketOverflowProbe.runCase(' in line for line in group),
                    active + ': failure did not traverse the real launch transaction')
            x = 2048 + 64 * list(cases).index(active)
            require(f'x={x}.0,y=81.0,z=256.0,' in header, active + ': transfer failure source differs')
            expected_failures.append(active)
            continue
        # Only these observed external network failures are classified, only
        # before any native operation. No runtime/storage exception is waived.
        body = [line for line in group[1:] if not re.match(r'^\s+(?:at \S+|\.\.\. \d+ more)', line)]
        network = False
        if not first_case_seen and header.endswith('WARN]: Failed to connect'):
            network = body in [
                ['com.mojang.authlib.exceptions.MinecraftClientException: Failed to read from https://discovery.minecraftservices.com/minecraft/client due to discovery.minecraftservices.com',
                 'Caused by: java.net.UnknownHostException: discovery.minecraftservices.com'],
                ['com.mojang.authlib.exceptions.MinecraftClientException: Services are unavailable'],
            ] and any('MinecraftServicesDiscoveryService.' in line for line in group)
        elif not first_case_seen and ('[PaperVersionFetcher] Error while parsing version' in header):
            network = body == ['java.net.UnknownHostException: fill.papermc.io']
        elif not first_case_seen and header.endswith('ERROR]: *** Error obtaining version information! Cannot fetch version info ***'):
            network = not body and any('fill.papermc.io' in entry for entry in startup_network)
        if network:
            startup_network.append('\n'.join(group))
            continue
        raise RuntimeError('Unqualified runtime/owner/storage/log failure: ' + '\n'.join(group))
    require(recorded == list(cases) and active is None, 'Recorded cases are absent, extra or reordered')
    if fixed:
        require(begun == list(cases), 'Case starts are absent, extra or reordered')
        require(expected_failures == [name for name, case in cases.items() if case['outcome'] != 'commit'],
                'Named production failure controls were absent or extra')
    return {'expected_production_failures': expected_failures,
            'classified_startup_network_failures': startup_network,
            'unqualified_runtime_owner_storage_failures': [],
            'all_lines_including_shutdown_checked': True}


def main():
    global ACTIVE_WORK, ACTIVE_PHASE
    parser = argparse.ArgumentParser()
    parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--addon', type=Path, required=True)
    parser.add_argument('--core', type=Path, required=True)
    parser.add_argument('--paper', type=Path)
    parser.add_argument('--java-home', type=Path, default=Path(os.environ.get('JAVA_HOME', '/nonexistent-java-home')))
    parser.add_argument('--gradle-cache', type=Path, default=Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle'))))
    parser.add_argument('--runtime-cache', type=Path)
    parser.add_argument('--mode', choices=('baseline', 'fixed'), required=True)
    parser.add_argument('--candidate-receipt', type=Path)
    parser.add_argument('--source-commit')
    parser.add_argument('--source-tree')
    parser.add_argument('--addon-sha256')
    parser.add_argument('--require-clean-runtime', action='store_true')
    parser.add_argument('--abrupt-after-save', action='store_true')
    parser.add_argument('--mid-transfer', action='store_true')
    args = parser.parse_args()
    require(not args.mid_transfer or args.abrupt_after_save,
            'Mid-transfer lane requires the strict abrupt-save harness')
    require(not args.abrupt_after_save or (os.name == 'posix' and args.mode == 'fixed' and args.source_commit is not None and args.require_clean_runtime),
            'Abrupt lane requires POSIX exact-source strict fixed validation')
    work = args.work.resolve()
    require(not work.exists(), 'Refusing to reuse an old run directory')
    work.mkdir(parents=True)
    ACTIVE_WORK = work
    source = Path(__file__).resolve().parent.parent
    evidence, server = work / 'evidence', work / 'server'
    evidence.mkdir()
    if args.paper is None:
        args.paper = work / 'paper-26.3-273.jar'
        download_paper(args.paper, evidence)
    plugins = server / 'plugins'
    plugins.mkdir(parents=True)
    source_files = ['scripts/native_probe/NativeRocketOverflowProbe.java',
                    'scripts/verify_rocket_overflow_receipts.py', 'scripts/run_native_rocket_overflow.py',
                    'scripts/test_rocket_overflow_receipts.py']
    import verify_rocket_overflow_receipts as reader
    cases = reader.CASES if args.mode == 'baseline' else reader.FIXED_CASES
    production_files = ['src/main/java/io/github/addoncommunity/galactifun/util/RocketCargoTransfer.java',
                        'src/main/java/io/github/addoncommunity/galactifun/api/items/Rocket.java',
                        'src/main/java/io/github/addoncommunity/galactifun/base/items/LaunchPadCore.java']
    freeze = {'addon_source': '0d9cc3cf0d77824ed83176b9f88f82c8bb55cedc' if args.mode == 'baseline' else None,
              'base_commit': '0d9cc3cf0d77824ed83176b9f88f82c8bb55cedc',
              'base_tree': '47a19a88f76a255f3f44c98b2f682caa3b67c4e6',
              'artifact_id': 15844575763 if args.mode == 'baseline' else None,
              'artifact_run': 47339807911 if args.mode == 'baseline' else None,
              'addon_sha256': sha(args.addon), 'core_sha256': sha(args.core), 'paper_sha256': sha(args.paper),
              'sources': {name: sha(source / name) for name in source_files + production_files},
              'expected_observations': cases, 'mode': args.mode}
    if args.mode == 'baseline':
        require(args.source_commit is None and args.candidate_receipt is None,
                'Unchanged-master baseline cannot accept candidate source overrides')
        require(freeze['addon_sha256'] == '29665e5111d68e1cddc8fffbbded0480d9feacb8df360f68c5ca14db1fe9858b', 'Wrong unchanged addon')
        subprocess.run(['git', 'diff', '--exit-code', 'HEAD', '--', 'src/main'], cwd=source, check=True)
    elif args.source_commit is not None:
        require(args.candidate_receipt is None and args.require_clean_runtime, 'Clean-source CI needs strict runtime acceptance and no dirty build receipt')
        require(re.fullmatch(r'[0-9a-f]{40}', args.source_commit or '') is not None
                and re.fullmatch(r'[0-9a-f]{40}', args.source_tree or '') is not None
                and re.fullmatch(r'[0-9a-f]{64}', args.addon_sha256 or '') is not None,
                'Exact source/tree/raw CI bindings are required')
        require(args.addon_sha256 == freeze['addon_sha256'], 'Supplied same-run raw addon differs')
        require(subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=source, text=True).strip() == args.source_commit
                and subprocess.check_output(['git', 'rev-parse', 'HEAD^{tree}'], cwd=source, text=True).strip() == args.source_tree,
                'Actual source commit/tree differs')
        require(not subprocess.check_output(['git', 'status', '--porcelain', '--untracked-files=no'], cwd=source, text=True).strip(),
                'Clean committed-source gate contains tracked edits')
        subprocess.run(['git', 'ls-files', '--error-unmatch', *source_files, *production_files], cwd=source,
                       stdout=subprocess.DEVNULL, check=True)
        freeze.update(addon_source=args.source_commit, addon_tree=args.source_tree, base_commit=None, base_tree=None,
                      require_clean_runtime=True, provenance='clean committed-source CI; raw SHA supplied by same build job')
    else:
        require(args.candidate_receipt is not None, 'Fixed uncommitted candidate requires its build receipt')
        receipt = json.loads(args.candidate_receipt.read_text())
        require(receipt['source_commit'] is None and receipt['base_commit'] == freeze['base_commit']
                and receipt['jar_sha256'] == freeze['addon_sha256'] and receipt['jar_bytes'] == args.addon.stat().st_size
                and receipt['production_source_hashes'] == {name: freeze['sources'][name] for name in production_files},
                'Candidate raw/source receipt mismatch')
        require(receipt['unit_counts'] == {'tests': 28, 'failures': 0, 'errors': 0, 'skipped': 0}, 'Candidate unit gate incomplete')
        freeze['candidate_receipt_sha256'] = sha(args.candidate_receipt)
        shutil.copyfile(args.candidate_receipt, evidence / 'candidate-build-receipt.json')
    require(freeze['core_sha256'] == '1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73', 'Wrong immutable v83')
    require(freeze['paper_sha256'] == PAPER_SHA256, 'Wrong pinned Paper 26.3 build 273')
    if freeze['base_commit'] is not None:
        require(subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=source, text=True).strip() == freeze['base_commit'], 'Wrong base checkout')
    (evidence / 'production.patch').write_bytes(subprocess.check_output(['git', 'diff', 'HEAD', '--', 'src/main'], cwd=source))
    (evidence / 'pre-run-freeze.json').write_text(json.dumps(freeze, indent=2) + '\n')
    for name in source_files + production_files:
        target = evidence / 'frozen-source' / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / name, target)
    if args.runtime_cache is not None:
        for name in ('libraries', 'versions', 'cache'):
            shutil.copytree(args.runtime_cache / name, server / name, copy_function=os.link)
    shutil.copyfile(args.addon, plugins / 'SF_Galactifun.jar')
    shutil.copyfile(args.core, plugins / 'Slimefun-Legacy.jar')
    classes = evidence / 'probe-classes'
    classes.mkdir()
    jars = sorted((args.gradle_cache / 'caches/modules-2/files-2.1').glob('*/*/*/*/*.jar'))
    api = [p for p in jars if '/paper-api/26.3.build.273-stable/' in str(p)]
    require(len(api) == 1, 'Expected exact Paper 273 API')
    deps = [p for p in jars if '/paper-api/' not in str(p)]
    classpath = os.pathsep.join(map(str, api + [args.core.resolve()] + deps))
    with (evidence / 'compile.log').open('wb') as log:
        ACTIVE_PHASE = 'compile-helper'
        subprocess.run([str(args.java_home / 'bin/javac'), '--release', '21', '-encoding', 'UTF-8',
                        '-cp', classpath, '-d', str(classes), str(evidence / 'frozen-source' / source_files[0])], stdout=log, stderr=subprocess.STDOUT, check=True)
    (classes / 'plugin.yml').write_text("name: NativeRocketOverflowProbe\nmain: test.galactifun.NativeRocketOverflowProbe\nversion: '1.0'\napi-version: '1.21.11'\ndepend: [Galactifun]\n")
    subprocess.run([str(args.java_home / 'bin/jar'), 'cf', str(plugins / 'NativeRocketOverflowProbe.jar'), '-C', str(classes), '.'], check=True)
    (server / 'eula.txt').write_text('eula=true\n')
    (server / 'server.properties').write_text('online-mode=false\nserver-ip=127.0.0.1\nserver-port=25643\nspawn-protection=0\nview-distance=2\nsimulation-distance=2\nlevel-type=minecraft:flat\nmax-players=1\n'
            'generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:stone","height":2},{"block":"minecraft:grass_block","height":1}]}\n')
    (plugins / 'Galactifun').mkdir()
    gates = b'# native synthetic fixture; original unknown keys retained\nowner: overflow-fixture\ngates: {}\n'
    (plugins / 'Galactifun/stargates.yml').write_bytes(gates)
    log_path = evidence / 'server.log'
    marker = f'NATIVE_OVERFLOW_OBSERVATIONS_COMPLETE cases={len(cases)} actualFinishLaunch=true'
    command = [str(args.java_home / 'bin/java'), '-Xms512M', '-Xmx2G', '-Dgalactifun.overflow.mode=' + args.mode,
               '-jar', str(args.paper.resolve()), 'nogui']
    if args.mid_transfer:
        command.insert(3, '-Dgalactifun.overflow.midTransfer=true')
    process = None
    abrupt = None
    mid_transfer = None
    names = ('journal_success', 'journal_cancel', 'journal_outcome_conflict')
    probe = plugins / 'NativeRocketOverflowProbe'
    ACTIVE_PHASE = 'native-runtime'
    with log_path.open('wb') as log:
        try:
            process = subprocess.Popen(command, cwd=server, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT)
            deadline = time.monotonic() + 240
            while process.poll() is None and time.monotonic() < deadline:
                output = log_path.read_text(errors='replace')
                if marker in output or 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' in output:
                    break
                time.sleep(0.5)
            if args.abrupt_after_save:
                require(process.poll() is None and output.count(marker) == 1
                        and 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' not in output,
                        'Cannot kill before all native transfer observations complete')
                if args.mid_transfer:
                    require_mid_transfer_baseline_acknowledgement(output, marker)
                pre_kill = saved_receipt_hashes(probe, names)
                require('Saved the game' not in output, 'Unexpected prior save acknowledgement')
                process.stdin.write(b'save-all flush\n')
                process.stdin.flush()
                deadline = time.monotonic() + 90
                while process.poll() is None and time.monotonic() < deadline:
                    output = log_path.read_text(errors='replace')
                    if 'Saved the game' in output:
                        break
                    time.sleep(0.2)
                require(process.poll() is None and output.count('Saved the game') == 1,
                        'Native save-all flush not acknowledged while process alive')
                require(saved_receipt_hashes(probe, names) == pre_kill,
                        'Original receipts changed during explicit save')
                if args.mid_transfer:
                    pre = probe / 'journal_mid_transfer-pre-save.json'
                    directory = probe / 'journal_mid_transfer'
                    require(pre.is_file() and not list(directory.iterdir()),
                            'Missing untouched pre-transfer fixture')
                    pre_sha = sha(pre)
                    database = server / 'data-storage/Slimefun/block-storage.db'
                    witnesses = {name: json.loads((probe / (name + '-saved-before.json')).read_text())
                                 for name in names}
                    witnesses['journal_mid_transfer'] = json.loads(pre.read_text())
                    await_fixture_database(database, witnesses, process,
                                           evidence / 'mid-transfer-database-before.json', log_path)
                    require(saved_receipt_hashes(probe, names) == pre_kill and sha(pre) == pre_sha,
                            'Original fixture witnesses changed while waiting for committed database')
                    (probe / 'mid-transfer-start').touch(exist_ok=False)
                    deadline = time.monotonic() + 20
                    while process.poll() is None and time.monotonic() < deadline:
                        output = log_path.read_text(errors='replace')
                        if 'NATIVE_MID_TRANSFER_KILL_BOUNDARY' in output or 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' in output:
                            break
                        time.sleep(0.05)
                    require(process.poll() is None and output.count('NATIVE_MID_TRANSFER_KILL_BOUNDARY') == 1
                            and output.index('Saved the game') < output.index('NATIVE_MID_TRANSFER_KILL_BOUNDARY')
                            and 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' not in output,
                            'Actual in-flight native transfer boundary not reached')
                    boundary = probe / 'journal_mid_transfer-boundary.json'
                    require(boundary.is_file() and sha(pre) == pre_sha, 'Original crash witness missing or changed')
                    record_hashes = {p.name: sha(p) for p in directory.iterdir()}
                    require(len(record_hashes) == 23 and not any(n.endswith('.outcome') for n in record_hashes),
                            'In-flight receipt must have one pending and 22 overflow records, no outcome')
                    mid_transfer = {'pre_sha256': pre_sha, 'boundary_sha256': sha(boundary),
                                    'journal': record_hashes, 'boundary': 'after all native admissions, before source removal',
                                    'no_post_transfer_save': True}
                process.kill()
                process.wait(timeout=15)
                validate_abrupt_exit(process.returncode, log_path.read_text(errors='replace'), marker)
                if mid_transfer is not None:
                    database_after = inspect_fixture_database(database, witnesses)
                    (evidence / 'mid-transfer-database-after-kill.json').write_text(json.dumps(database_after, indent=2) + '\n')
                    (evidence / 'mid-transfer-kill.json').write_text(json.dumps(mid_transfer, indent=2) + '\n')
                require(saved_receipt_hashes(probe, names) == pre_kill, 'Receipts changed across kill')
                abrupt = {'signal': 'SIGKILL', 'process_exit': process.returncode,
                          'save_acknowledged': True, 'graceful_stop_requested': False,
                          'before_kill_receipts': pre_kill, 'log_sha256': sha(log_path)}
                (evidence / 'abrupt-exit.json').write_text(json.dumps(abrupt, indent=2) + '\n')
            elif process.poll() is None:
                process.stdin.write(b'stop\n')
                process.stdin.flush()
                try: process.wait(timeout=60)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=15)
                    raise RuntimeError('Native server did not stop normally')
        finally:
            if process is not None and process.poll() is None:
                process.kill()
                process.wait(timeout=15)
    output = log_path.read_text(errors='replace')
    if args.abrupt_after_save:
        validate_abrupt_exit(process.returncode, output, marker)
        require(abrupt is not None, 'Missing abrupt exit evidence')
    else:
        require(process.returncode == 0, 'Native server exit was nonzero')
    require(output.count(marker) == 1 and 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' not in output,
            'Native fixture incomplete; original full log/world retained')
    ACTIVE_PHASE = 'full-log-review'
    logs = inspect_log(output, cases, args.mode == 'fixed')
    (evidence / 'full-log-review.json').write_text(json.dumps(logs, indent=2) + '\n')
    if args.require_clean_runtime:
        require_clean_log(logs)
    require((plugins / 'Galactifun/stargates.yml').read_bytes() == gates, 'Original saved gate bytes changed')
    environment = json.loads((plugins / 'NativeRocketOverflowProbe/environment.json').read_text())
    require(environment['ownerThread'] is True and environment['addon']['sha256'] == freeze['addon_sha256']
            and environment['core']['sha256'] == freeze['core_sha256']
            and environment['addon']['version'] == '1.0.11' and environment['core']['version'] == '4.1.83'
            and environment['paper'] == '26.3-273-f9a9898 (MC: 26.3)', 'Actual native environment/input mismatch')
    require(all(sha(source / name) == expected for name, expected in freeze['sources'].items()), 'Source changed after freeze')
    initial_exit = process.returncode
    direct_inventory = verify_direct_inventory_transfers(probe) if args.mode == 'fixed' and args.source_commit is not None else None
    restart = None
    # Only the exact clean-source fixed lane uses the new saved-world gate.
    # Historical baseline/candidate receipts and the original first-boot gate are unchanged.
    if args.mode == 'fixed' and args.source_commit is not None:
        ACTIVE_PHASE = 'saved-world-restart'
        release_names = (*names, 'journal_shared_destination')
        release_rows = {name: json.loads((probe / (name + '.json')).read_text()) for name in release_names}
        verify_journal_release_receipts(release_rows)
        release_receipt_hashes = {name: sha(probe / (name + '.json')) for name in release_names}
        original = saved_receipt_hashes(probe, names)
        if abrupt is not None:
            require(original == abrupt['before_kill_receipts'], 'Pre-kill receipts differ before reopening')
        restart_log = evidence / 'restart-server.log'
        restart_marker = 'NATIVE_RECOVERY_SAVED_WORLD_COMPLETE cases=3'
        restart_command = command[:3] + ['-Dgalactifun.overflow.restart=true'] + command[3:]
        process = None
        with restart_log.open('wb') as log:
            try:
                process = subprocess.Popen(restart_command, cwd=server, stdin=subprocess.PIPE, stdout=log,
                                           stderr=subprocess.STDOUT)
                deadline = time.monotonic() + 240
                while process.poll() is None and time.monotonic() < deadline:
                    output = restart_log.read_text(errors='replace')
                    if restart_marker in output or 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' in output:
                        break
                    time.sleep(0.5)
                if process.poll() is None:
                    process.stdin.write(b'stop\n')
                    process.stdin.flush()
                    try: process.wait(timeout=60)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=15)
                        raise RuntimeError('Saved-world restart server did not stop normally')
            finally:
                if process is not None and process.poll() is None:
                    process.kill()
                    process.wait(timeout=15)
        output = restart_log.read_text(errors='replace')
        require(process.returncode == 0 and output.count(restart_marker) == 1
                and 'NATIVE_OVERFLOW_FIXTURE_INCOMPLETE' not in output,
                'Saved-world restart did not qualify')
        restart_logs = inspect_log(output, {}, True)
        require_clean_log(restart_logs)
        require(all(output.count('NATIVE_RECOVERY_SAVED_WORLD_VERIFIED ' + name) == 1 for name in names),
                'Missing or duplicate saved-world markers')
        observed = json.loads((probe / 'restart-environment.json').read_text())
        require(observed['ownerThread'] is True and observed['paper'] == environment['paper']
                and observed['addon']['sha256'] == freeze['addon_sha256']
                and observed['core']['sha256'] == freeze['core_sha256'], 'Restart input differs')
        actual = {}
        for name in names:
            before = json.loads((probe / (name + '-saved-before.json')).read_text())
            after = json.loads((probe / (name + '-saved-after.json')).read_text())
            verify_saved_state(before, after, name)
            verify_saved_overflow_journal(probe / name, before, name)
            require(before['world'] == observed['world']
                    and len(before['cargo']) == 36 and len(before['landingSlots']) == 27
                    and before['fuel'] is not None and before['padMarker'] is not None
                    and before['journal'], 'Saved physical or journal state differs: ' + name)
            actual[name] = sha(probe / (name + '-saved-after.json'))
            require(set(p.name for p in (probe / name).iterdir()) == set(before['journal']),
                    'Journal entry set changed: ' + name)
        require(all(sha(probe / path) == digest for path, digest in original.items()),
                'Original saved-state receipts or journal bytes changed on restart')
        require((plugins / 'Galactifun/stargates.yml').read_bytes() == gates, 'Saved gate bytes changed on restart')
        require(all(sha(probe / (name + '.json')) == digest for name, digest in release_receipt_hashes.items()),
                'Original journal release authority receipts changed on restart')
        if args.mid_transfer:
            require(all(not row['errors'] for row in database_after.values()),
                    'Mixed committed database state after in-flight kill; manual reconciliation required')
            require(mid_transfer is not None and output.count('NATIVE_MID_TRANSFER_RESTART_VERIFIED') == 1,
                    'Missing native mid-transfer restart witness')
            name = 'journal_mid_transfer'
            pre_path = probe / (name + '-pre-save.json')
            boundary_path = probe / (name + '-boundary.json')
            after_path = probe / (name + '-saved-after.json')
            require(sha(pre_path) == mid_transfer['pre_sha256'] and sha(boundary_path) == mid_transfer['boundary_sha256'],
                    'Original mid-transfer evidence changed on restart')
            pre, boundary, after = (json.loads(p.read_text()) for p in (pre_path, boundary_path, after_path))
            require(boundary['journal'] == mid_transfer['journal'] ==
                    {p.name: sha(p) for p in (probe / name).iterdir()},
                    'In-flight journal changed on restart')
            verify_saved_overflow_journal(probe / name, boundary, name)
            require(len(boundary['overflowEntities']) == 11 and all(r['admitted'] and r['stack'] is not None
                    for r in boundary['overflowEntities']), 'Incomplete live native overflow evidence')
            require(all(x is None for x in boundary['cargo']) and all(x is not None for x in boundary['landingSlots'])
                    and all(x is not None for x in pre['cargo']) and all(x is None for x in pre['landingSlots']),
                    'Incorrect physical pre-save or in-flight evidence')
            # Expected saved physical state comes only from the original pre-save
            # witness; expected journal and admitted UUIDs come from the later
            # in-flight boundary. No fabricated pre-save journal or world state.
            expected = dict(pre)
            expected['journal'] = boundary['journal']
            expected['retainedPayload'] = boundary['retainedPayload']
            expected['overflowEntities'] = [dict(row, stack=None) for row in boundary['overflowEntities']]
            verify_saved_state(expected, after, name, mid_transfer=True)
            require(json.loads((probe / (name + '-loaded-drops.json')).read_text()) == []
                    and json.loads((probe / (name + '-slot-states.json')).read_text()) ==
                    {'cargo': 'BEFORE_ONLY', 'landing': 'BEFORE_ONLY'}, 'Saved in-flight state differs')
            mid_transfer['restart_sha256'] = sha(after_path)
            mid_transfer['scope'] = 'pre-transfer save, external kill before source removal; no replay, refund or release authority'
            (evidence / 'mid-transfer-review.json').write_text(json.dumps(mid_transfer, indent=2) + '\n')
        restart = {'cases': list(names), 'process_exit': process.returncode,
                   'journal_release_receipts': release_receipt_hashes,
                   'log_sha256': sha(restart_log), 'log_review': restart_logs,
                   'original_receipts': original, 'observed_receipts': actual,
                   'scope': ('external SIGKILL after acknowledged save-all flush; ' if abrupt else 'normal stopped-world restart; ')
                            + 'full typed NBT equality, raw receipts retained; controlled overflow and foreign entity UUID/item persistence; no pickup, despawn or automatic recovery claim; '
                            + ('separate in-flight boundary qualified in mid-transfer-review.json' if args.mid_transfer else 'no pre-save crash claim')}
        (evidence / 'saved-world-restart-review.json').write_text(json.dumps(restart, indent=2) + '\n')
    ACTIVE_PHASE = 'independent-native-oracle'
    result = (reader.review if args.mode == 'baseline' else reader.review_fixed)(plugins / 'NativeRocketOverflowProbe')
    result.update({'inputs': freeze, 'process_exit': initial_exit, 'full_log_sha256': sha(log_path),
                   'abrupt_exit': abrupt,
                   'mid_transfer': mid_transfer,
                   'saved_world_restart': restart,
                   'direct_inventory_receipts': direct_inventory,
                   'helper_sha256': sha(plugins / 'NativeRocketOverflowProbe.jar'), 'log_review': logs,
                   'saved_world_and_database_retained': True})
    (evidence / (args.mode + '-review.json')).write_text(json.dumps(result, indent=2) + '\n')
    files = {}
    for path in sorted(work.rglob('*')):
        relative = path.relative_to(work)
        if not path.is_file() or relative == Path('paper-26.3-273.jar') or relative.parts[:2] in [('server', 'libraries'), ('server', 'versions'), ('server', 'cache')]:
            continue
        files[str(relative)] = {'bytes': path.stat().st_size, 'sha256': sha(path)}
    (evidence / 'retained-file-inventory.json').write_text(json.dumps(files, indent=2) + '\n')
    print(json.dumps({'result': result['result'], 'evidence': str(evidence), 'cases': result['cases']}, indent=2))


if __name__ == '__main__':
    try:
        main()
    except Exception as failure:
        if ACTIVE_WORK is not None:
            status = 'EXPECTATION_REJECTED' if ACTIVE_PHASE == 'independent-native-oracle' else 'RUNTIME_REJECTED' if ACTIVE_PHASE == 'full-log-review' else 'INCOMPLETE'
            log = ACTIVE_WORK / 'evidence/server.log'
            (ACTIVE_WORK / 'run-failure.json').write_text(json.dumps({
                'status': status, 'phase': ACTIVE_PHASE, 'error': str(failure),
                'full_log_sha256': sha(log) if log.exists() else None,
                'world_database_and_original_logs_retained': True,
                'qualification_pass': False}, indent=2) + '\n')
        raise
