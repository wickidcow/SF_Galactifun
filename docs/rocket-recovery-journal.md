# Rocket recovery journal: staged foundation

The current rocket transfer guards synchronous physical mutations and conditional rollback, but the process-local reservation is not restart-safe. This branch adds a write-once journal primitive; it is deliberately **not yet connected to live launches**. Existing recipes, block data, UUIDs, world names, and gameplay are unchanged.

A pending receipt identifies source and destination world UUIDs and full signed block coordinates, unique attempt UUID, and a bounded binary image. The record carries a SHA-256 checksum. Exclusive creation prevents a second writer from replacing even a truncated record. File data and directory metadata must be forced before admission succeeds. A result record is separate, bound to the exact prepared bytes, write-once, and does not release the pending receipt. An in-memory commit or rollback is not proof that independent world, menu, and entity stores reached disk.

Before runtime integration:
- Build a versioned typed image of source skull state/PDC/profile and SF data, launch pad identity and all cargo slot bytes, landing block and before/after slot bytes, planned overflow and admitted entity identities. Record before any corresponding physical mutation.
- Guard source and pad interactions, already-open menus, native transfer/cargo access and replacement identities while a receipt is unresolved. Audit destination handling and chunk save ordering; never restore source while destination evidence is uncertain.
- Reconcile on restart without replay/refund by default. Provide explicit operator inspection and evidence-bound resolution, including a safe normal success path without leaving every launch permanently locked. Do not delete the original receipt automatically.
- Test real native crash/restart at each physical boundary, corrupt/partial writes, original data, overflow pickup, destination changes, and platforms including Windows. Strict directory force may be unsupported on some platforms; do not weaken it silently. The current primitive assumes an administrator-controlled journal directory with an existing trusted parent, not a concurrent external filesystem writer or guaranteed survival of arbitrary power loss.
- Full connected rocket path, historical world proof, Folia and v84 publication remain held.

## Structured recovery image and read-only result inspection

The GFI1 envelope preserves opaque native source/pad/landing images, indexed original physical cargo slots, every before/after landing slot in order (including explicit empty slots), and planned overflow item images. It rejects duplicate slots, incomplete landing layouts, unknown versions, truncation, trailing bytes and payloads above the journal limit. Zero-length slot bytes mean empty; the other image fields are required. The outer GFR1 journal checksum binds the entire image. Native encoders must still capture exact skull/profile/PDC/SF data, pad identity, actual cargo slot set, destination identity and overflow entity admissions; opaque byte round trips alone do not prove this.

Read-only outcome inspection validates both the exact pending receipt and the outcome's checksum, attempt UUID, enum value and digest binding. Missing results are distinct from malformed results; even a verified in-memory outcome never authorizes automatic release. A journal directory that vanishes during the process is an error, not an empty reservation registry. This is not protection against an administrator removing/replacing the entire journal between boots.

The new envelope and outcome reader remain unwired to live launches; no production reservation or recovery policy changes in this revision.

## Native read-only capture candidate

The private preparation probe captures GFB1 block identities (world UUID, signed coordinates, block data, sorted SF data), native skull PDC and profile item, physical pad fuel, all 36 cargo slots, landing chest PDC, every landing before/after slot and planned overflow. It shares the existing CargoSnapshot and LandingPlan without calling debit, apply, spawn or journal admission. The existing native overflow fixture decodes and independently compares the captured fields and staged inventory before executing the original transaction cases. The build-only workflow is explicitly enabled on this isolated branch; publisher is unchanged. No automatic recovery or live journal integration. Chest lock/name, all pad noncargo state, admitted entity UUIDs, authentic world restart reconciliation and Windows durability remain unproven.

## Expanded native metadata capture

The draft GFB2 block image replaces the earlier draft GFB1 format (not deployed). GFP1 records all 18 indexed non-cargo menu slots and physical pad TileState PDC when present. The landing extra contains a detached native BlockStateMeta chest item rather than flattening typed locks to strings. The native probe seeds a named, locked chest with typed PDC and a pad marker, checks detached lock/name/PDC and independently binds retained item bytes to the journal. These are test-only captures; full exact native lock-predicate and loot/refill-state fidelity, crash reconciliation, admitted entity UUIDs, and production integration remain gates. Existing deployed data is not migrated.

## Overflow identity evidence (draft)

GFO1 adds separate write-once intent and admission records for each planned overflow index, bound to the exact GFR1 digest, native planned item digest, attempt and destination world/entity UUID. The pre-spawn callback must force intent before native admission; a later exact live-item/event check may record admission. Neither is proof of persistence or pickup. Startup inspection rejects orphaned, corrupt, misnamed, duplicate-entity or mismatched receipts. The API requires serialized owner-thread operations and does not yet connect to the live DropPlan; no replay or automatic unlocking. Independent JVM and native crash boundaries for these records remain required.

The isolated native overflow probe now attempts two extra disposable native spawns per fixed case: force intent inside the actual pre-admission consumer, verify and record one successful admission, cancel the other in a native spawn event and retain intent only. Both are removed/absent before the original finishLaunch cases. The independent reader verifies the binary GFO1 evidence, with substituted-UUID and false-canceled-admission corruption controls. This is not the live DropPlan or crash recovery. Writing overflow evidence after an observed terminal outcome is rejected.

## Cross-site reservation admission (draft)

The journal now serializes new admissions within one plugin classloader, including separate journal instances. Before exclusive creation it validates outstanding evidence and refuses overlap with any pending rocket source, the physical block immediately below it, or the landing block, even after an observed outcome. Duplicate attempt IDs and overlapping preexisting receipts fail inspection. The new read-only `isReserved` predicate checks all three positions; `hasPending` remains a source-file predicate, not a complete interaction guard. No receipt format or existing saved data is rewritten. Corrupt or orphan evidence blocks further admission instead of becoming an empty registry.

This is intentionally conservative and still draft-only. Full-directory verification on admission is not suitable for unbounded main-thread production use; a bounded cached index and controlled ownership/lifecycle are required before activation. This is not a cross-process filesystem lock, a complete live interaction guard, or a safe completion/unlock path. Native crash and Windows proof remain required.

## Bounded inspection and native shared-target rejection (draft)

Full verification constructs a temporary site/attempt index and rejects more than 1,024 directory entries or 128 MiB of declared file sizes before decoding the journal. These conservative diagnostic limits are not an eviction policy: no evidence is removed, and oversized sets fail closed. They are not a production latency bound or persistent cache; repeated validation and synchronous I/O remain held from the live path. The native fixture now reopens the successful attempt's journal, attempts a distinct physical rocket transfer into that same committed chest, and requires no second pending record, no spawn, exact source cargo/fuel/PDC/data, exact chest contents and unchanged receipt digests. No auto-completion or release is enabled.
