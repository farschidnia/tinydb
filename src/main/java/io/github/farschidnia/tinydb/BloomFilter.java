package io.github.farschidnia.tinydb;

import java.io.DataOutput;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Answers "is this key possibly in the table?" without touching the disk.
 * It never says no for a key that is there; with 10 bits per key it wrongly
 * says yes for about 1% of the keys that are not.
 *
 * <p>The k bit positions come from one 64-bit hash split into two halves
 * (Kirsch and Mitzenmacher, "Less Hashing, Same Performance", 2006).
 */
final class BloomFilter {

    private final long[] words;
    private final int hashes;

    private BloomFilter(long[] words, int hashes) {
        this.words = words;
        this.hashes = hashes;
    }

    /** Builds a filter from the {@link #hash(byte[]) hashes} of the first {@code count} keys. */
    static BloomFilter of(long[] keyHashes, int count, int bitsPerKey) {
        long bits = Math.max(64, (long) count * bitsPerKey);
        long[] words = new long[(int) ((bits + 63) / 64)];
        int hashes = (int) Math.max(1, Math.min(30, Math.round(bitsPerKey * Math.log(2))));

        BloomFilter filter = new BloomFilter(words, hashes);
        for (int i = 0; i < count; i++) {
            filter.add(keyHashes[i]);
        }
        return filter;
    }

    boolean mightContain(byte[] key) {
        long hash = hash(key);
        long bits = (long) words.length * 64;
        int h1 = (int) hash;
        int h2 = (int) (hash >>> 32);
        for (int i = 0; i < hashes; i++) {
            long bit = Integer.toUnsignedLong(h1 + i * h2) % bits;
            if ((words[(int) (bit >>> 6)] & (1L << bit)) == 0) {
                return false;
            }
        }
        return true;
    }

    private void add(long hash) {
        long bits = (long) words.length * 64;
        int h1 = (int) hash;
        int h2 = (int) (hash >>> 32);
        for (int i = 0; i < hashes; i++) {
            long bit = Integer.toUnsignedLong(h1 + i * h2) % bits;
            words[(int) (bit >>> 6)] |= 1L << bit;
        }
    }

    void writeTo(DataOutput out) throws IOException {
        out.writeInt(hashes);
        out.writeInt(words.length);
        for (long word : words) {
            out.writeLong(word);
        }
    }

    static BloomFilter readFrom(ByteBuffer in) {
        int hashes = in.getInt();
        long[] words = new long[in.getInt()];
        in.asLongBuffer().get(words);
        in.position(in.position() + words.length * Long.BYTES);
        return new BloomFilter(words, hashes);
    }

    /** 64-bit FNV-1a, finished with the MurmurHash3 mixer to spread the bits. */
    static long hash(byte[] key) {
        long h = 0xcbf29ce484222325L;
        for (byte b : key) {
            h ^= b & 0xff;
            h *= 0x100000001b3L;
        }
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }
}
