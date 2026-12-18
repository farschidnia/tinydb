package io.github.farschidnia.tinydb;

import java.util.Collections;
import java.util.Iterator;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * The newest writes, sorted in memory. Once it grows past a threshold it is
 * written to disk as an SSTable and replaced by an empty one.
 */
final class MemTable {

    private final ConcurrentSkipListMap<byte[], Entry> entries = new ConcurrentSkipListMap<>(Bytes.ORDER);
    private long footprint;

    /** Callers serialise writes; reads may run concurrently. */
    void apply(Entry entry) {
        Entry previous = entries.put(entry.key(), entry);
        footprint += entry.footprint() - (previous == null ? 0 : previous.footprint());
    }

    Entry get(byte[] key) {
        return entries.get(key);
    }

    /** Entries with keys in [from, to) in ascending order; {@code null} bounds are open. */
    Iterator<Entry> iterator(byte[] from, byte[] to) {
        NavigableMap<byte[], Entry> view = entries;
        if (from != null && to != null) {
            if (Bytes.compare(from, to) >= 0) {
                return Collections.emptyIterator();
            }
            view = entries.subMap(from, true, to, false);
        } else if (from != null) {
            view = entries.tailMap(from, true);
        } else if (to != null) {
            view = entries.headMap(to, false);
        }
        return view.values().iterator();
    }

    long footprint() {
        return footprint;
    }

    int size() {
        return entries.size();
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }
}
