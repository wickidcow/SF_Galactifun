package io.github.addoncommunity.galactifun.base.items;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Session-local admission for the chunk/teleport request and the original anti-loop cooldown. */
final class StargateRequests {
    private final Map<UUID, Entry> active = new HashMap<>();

    static final class Entry {
        private final UUID owner;
        private final Object session;
        private boolean cooldownElapsed;
        private boolean settled;

        private Entry(UUID owner, Object session) {
            this.owner = owner;
            this.session = session;
        }
    }

    synchronized Entry begin(UUID owner, Object session) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(session);
        if (active.containsKey(owner)) return null;
        Entry entry = new Entry(owner, session);
        active.put(owner, entry);
        return entry;
    }

    synchronized boolean isCurrent(Entry entry) {
        return active.get(entry.owner) == entry;
    }

    synchronized void cooldownElapsed(Entry entry) {
        if (!isCurrent(entry)) return;
        entry.cooldownElapsed = true;
        if (entry.settled) active.remove(entry.owner, entry);
    }

    synchronized void settle(Entry entry) {
        if (!isCurrent(entry)) return;
        entry.settled = true;
        if (entry.cooldownElapsed) active.remove(entry.owner, entry);
    }

    synchronized void disconnect(UUID owner, Object session) {
        Entry entry = active.get(owner);
        if (entry != null && entry.session == session) active.remove(owner, entry);
    }

    synchronized void clear() {
        active.clear();
    }
}
