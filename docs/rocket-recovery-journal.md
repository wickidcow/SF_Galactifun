# Rocket recovery journal: staged foundation

The current rocket transfer guards synchronous physical mutations and conditional rollback, but the process-local reservation is not restart-safe. This branch adds a write-once journal primitive; it is deliberately **not yet connected to live launches**. Existing recipes, block data, UUIDs, world names, and gameplay are unchanged.

A pending receipt identifies source and destination world UUIDs and full signed block coordinates, unique attempt UUID, and a bounded binary image. The record carries a SHA-256 checksum. Exclusive creation prevents a second writer from replacing even a truncated record. File data and directory metadata must be forced before admission succeeds. A result record is separate, bound to the exact prepared bytes, write-once, and does not release the pending receipt. An in-memory commit or rollback is not proof that independent world, menu, and entity stores reached disk.

Before runtime integration:
- Build a versioned typed image of source skull state/PDC/profile and SF data, launch pad identity and all cargo slot bytes, landing block and before/after slot bytes, planned overflow and admitted entity identities. Record before any corresponding physical mutation.
- Guard source and pad interactions, already-open menus, native transfer/cargo access and replacement identities while a receipt is unresolved. Audit destination handling and chunk save ordering; never restore source while destination evidence is uncertain.
- Reconcile on restart without replay/refund by default. Provide explicit operator inspection and evidence-bound resolution, including a safe normal success path without leaving every launch permanently locked. Do not delete the original receipt automatically.
- Test real native crash/restart at each physical boundary, corrupt/partial writes, original data, overflow pickup, destination changes, and platforms including Windows. Strict directory force may be unsupported on some platforms; do not weaken it silently. The current primitive assumes an administrator-controlled journal directory with an existing trusted parent, not a concurrent external filesystem writer or guaranteed survival of arbitrary power loss.
- Full connected rocket path, historical world proof, Folia and v84 publication remain held.
