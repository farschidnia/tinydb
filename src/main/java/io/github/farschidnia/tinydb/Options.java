package io.github.farschidnia.tinydb;

/**
 * Tuning knobs for a store.
 *
 * @param memtableBytes     how large the in-memory table may grow before it is flushed to disk
 * @param syncWrites        whether every write waits for the log to reach the disk; without it,
 *                          a power failure (not a process crash) can lose the latest writes
 * @param compactionTrigger how many tables may pile up before they are merged into one
 * @param indexInterval     how many entries share one index entry, and therefore one disk read
 * @param bloomBitsPerKey   Bloom filter size; 10 bits per key give about 1% false positives
 */
public record Options(long memtableBytes, boolean syncWrites, int compactionTrigger, int indexInterval,
                      int bloomBitsPerKey) {

    public Options {
        if (memtableBytes <= 0) {
            throw new IllegalArgumentException("memtableBytes must be positive");
        }
        if (compactionTrigger < 2) {
            throw new IllegalArgumentException("compactionTrigger must be at least 2");
        }
        if (indexInterval < 1) {
            throw new IllegalArgumentException("indexInterval must be at least 1");
        }
        if (bloomBitsPerKey < 1) {
            throw new IllegalArgumentException("bloomBitsPerKey must be at least 1");
        }
    }

    public static Options defaults() {
        return new Options(4L << 20, true, 4, 16, 10);
    }

    public Options withMemtableBytes(long bytes) {
        return new Options(bytes, syncWrites, compactionTrigger, indexInterval, bloomBitsPerKey);
    }

    public Options withSyncWrites(boolean sync) {
        return new Options(memtableBytes, sync, compactionTrigger, indexInterval, bloomBitsPerKey);
    }

    public Options withCompactionTrigger(int tables) {
        return new Options(memtableBytes, syncWrites, tables, indexInterval, bloomBitsPerKey);
    }
}
