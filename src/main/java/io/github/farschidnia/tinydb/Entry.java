package io.github.farschidnia.tinydb;

/**
 * One version of a key as it moves through the store. A {@code null} value
 * marks a deletion (a tombstone), which has to be kept until compaction can
 * prove that no older version of the key survives anywhere.
 */
record Entry(byte[] key, byte[] value) {

    static Entry put(byte[] key, byte[] value) {
        return new Entry(key, value);
    }

    static Entry delete(byte[] key) {
        return new Entry(key, null);
    }

    boolean isDeletion() {
        return value == null;
    }

    /** Rough memory footprint, used to decide when the memtable is full. */
    long footprint() {
        return 32L + key.length + (value == null ? 0 : value.length);
    }
}
