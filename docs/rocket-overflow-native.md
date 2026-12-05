# Native rocket overflow admission and recovery

The guarded `finishLaunch` path checks capacity overflow before removing the source rocket. It preserves the existing 36-stack pad, 27-slot landing chest and native world-drop behavior. The public inventory-only `RocketCargoTransfer.transfer` API keeps its existing behavior; callers that do not request guarded drops still receive ordinary leftovers.

The transaction prepares native inventory effects, debits the captured cargo, writes the chest, then creates and verifies each overflow entity. The pre-spawn consumer captures the actual native `Item`; the observer retains the `ItemSpawnEvent` itself, so the check after the call sees a later listener's final cancellation change. Admission and final commit require the captured/returned entity identity, live native world ownership, exact native item bytes/count and an uncancelled final event.

The guarded path also checks the placed chest and its underlying inventory after callbacks, the original pad/menu and empty debited cargo slots, and the original source skull/profile/PDC/full Slimefun data. Recovery removes only captured entities whose ownership and exact contents still match, then conditionally rolls back the chest and source. A transformed or previously admitted but missing item, a detached destination, or a foreign source/pad/slot can make recovery uncertain. Such a case stays locked and does not recreate unaccounted cargo.

## Native baseline and fixed observations

The unchanged-master baseline is source `0d9cc3cf0d77824ed83176b9f88f82c8bb55cedc`, raw JAR SHA-256 `29665e5111d68e1cddc8fffbbded0480d9feacb8df360f68c5ca14db1fe9858b`. It executes the actual registered Tier Three rocket's `finishLaunch` on real Paper blocks, inventories, items and cancellable spawn events. A synthetic `Player` supplies only UUID, permission context and messages; it is not a connected player or a countdown/chat/teleport simulation.

The fixture uses 36 different full native PDC identities with amounts 2 through 37: 702 cargo units. Planned delivery additionally includes five remaining fuel items and one returned rocket, for 708 units. The source starts with eight stored fuel units and a cost of three. Complete aborts must retain the original stored **eight**, all 702 original cargo units, exact source profile/PDC/data, and unchanged physical fuel slot. The five-unit delivery representation is not substituted for that original eight-unit fuel state.

On unchanged master, the first cancelled native overflow event loses exactly 27 cargo units; cancelling the second loses exactly 28. The source is already removed and the reservation released. The positive control delivers all 708 units. The initial baseline fixture startup attempt was incomplete because it used an unregistered gas ID; its original evidence is retained separately and is not product-regression evidence.

The corrected local candidate was built with Java 21 bytecode against immutable Legacy v83 and passed 28 Java tests. Its exact raw SHA-256 is `20e202f173febf841ce6091ac67127a984a182ba376f7c107974ffd530d9190a`. The first fixed run used the reviewed production source and expectations frozen before execution, and passed this matrix:

| Outcome | Controls | Required state |
| --- | --- | --- |
| Commit (3) | ordinary success, late uncancellation, fresh wrapper of the same native chest | Exact 708-unit delivery, 11 admitted overflow entities, source removed, reservation released |
| Complete rollback (8) | first/later cancellation, late cancellation, writer failure before/after spawn, source removal failure before/after mutation/after data removal | All original 702 cargo units and stored fuel 8 restored, exact source block/profile/PDC/data, no delivered copies, reservation released |
| Locked uncertain recovery (9) | returned foreign entity, transformed item, already-delivered missing item, foreign source, foreign destination slot, replaced destination block/chest, replaced pad, foreign source cargo slot | Exact surviving/foreign state required; no universal conservation claim |

For the nine uncertain controls, the native reader compares complete typed NBT identities, not only material names or display strings:

| Control | Confirmed surviving planned physical items | Other required observation |
| --- | ---: | --- |
| Returned foreign entity | 0 | Unrelated gold entity untouched; original source retained and locked |
| Transformed own entity | 0 | Foreign emerald 3 remains untouched; original source retained and locked |
| Already-delivered missing entity | 27 cargo | Recovery chest keeps the exact 27 units; no source copy is recreated |
| Replaced same-ID source | 0 | Exact foreign fuel 9, launch flags, unknown key and skull PDC remain untouched |
| Replaced destination slot | 0 | Foreign emerald 3 remains in its slot; original source retained and locked |
| Replaced destination block | 350 cargo + fuel 5 + rocket 1 = 356 | Paper's external chest-removal drops survive; 352 cargo units remain unrecovered |
| Replaced destination chest | 350 cargo + fuel 5 + rocket 1 = 356 | New chest/foreign emerald 3 survives; 352 cargo units remain unrecovered |
| Replaced pad | 0 | Foreign pad remains; original source retained and locked |
| Replaced cargo slot | 665 cargo | Original slots 0–34 restored; foreign emerald 3 preserved in slot 35; 37 original cargo units remain unrecovered |

On the pinned Paper runtime, replacing a chest calls its native container-removal side effects even with `applyPhysics=false`. The old container empties into independently spawned items, split into native 10–30-unit pieces. Those entities are foreign to the transaction and remain untouched. The retained original source still contains fuel8 and a rocket block, while the external spill includes fuel 5 and a rocket item. This exposes six units of duplicate **delivery entitlement**; those are not six additional observed physical source items. These controls explicitly report this exposure and do not receive a conservation PASS.

## Inputs, evidence, and log scope

The local baseline and fixed run use:

- Immutable Legacy v83, SHA-256 `1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73`.
- Paper 26.3 stable build 273, SHA-256 `2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364`.
- Exact 273 API compilation for the disposable native probe; the probe is never included in the addon JAR.

The first fixed run decoded 2,828 full native stack images and preserved 278 evidence/world/database files. An independent review redecoded the native items, checked all 20 source/physical/foreign ledgers and rehashed every retained file. Its normal-exit log contains exactly 17 named production `TransferException` controls: eight complete rollbacks and nine uncertain recoveries. No additional operation, owner-thread, storage or shutdown error was found.

That local transaction-oracle PASS coexists with **eight retained startup DNS failure blocks** for Minecraft service discovery and Paper version lookup. It is not clean whole-runtime acceptance. The committed-source CI gate additionally requires zero separately classified startup, external-network or runtime failures; DNS classification cannot make that stricter gate pass.

The scripts retain the full log, frozen sources, actual loaded plugin hashes, raw native observations and world/database state, including failed runs. Before execution, the runner records the complete expectation table and exact raw/source inputs. Clean CI requires an unchanged tracked checkout with exact commit/tree and same-job raw JAR hash. The normal and optimized-Python corruption controls reject altered native amounts/PDC, missing cancellation witnesses, changed source fuel/profile/foreign flags, recreated cargo, lost or misowned entities, incorrect lock/backend states and unexpected log failures.

The existing v80, v83 and exact `a015e3acdd792053652ec75d3ef7c9be33b24138` two-boot native lanes remain separate required gates. The new overflow lane does not replace their restart coverage.

## Remaining boundaries

This work does not qualify connected-player countdown/chat delivery, successful teleportation, arbitrary reentrant listener side effects, Folia cross-region behavior, unloaded chunks, hard-crash recovery or a durable transaction journal. The uncertain in-memory reservation is not promised to survive restart. Issue #14 still needs its authentic affected-player report and exception; this fixture does not clear it.

Version 1.0.11 remains held. Published release assets and tags are immutable. Final coordinated v84 integration and release qualification, including any publisher-side adoption of this new gate, remain separate work.
