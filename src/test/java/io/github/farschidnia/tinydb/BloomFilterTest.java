package io.github.farschidnia.tinydb;

import static io.github.farschidnia.tinydb.TestKeys.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class BloomFilterTest {

    private static final int KEYS = 10_000;

    private static BloomFilter filterOfFirstKeys(int bitsPerKey) {
        long[] hashes = new long[KEYS];
        for (int i = 0; i < KEYS; i++) {
            hashes[i] = BloomFilter.hash(key(i));
        }
        return BloomFilter.of(hashes, KEYS, bitsPerKey);
    }

    @Test
    void neverForgetsAKey() {
        BloomFilter filter = filterOfFirstKeys(10);
        for (int i = 0; i < KEYS; i++) {
            assertTrue(filter.mightContain(key(i)), "key " + i);
        }
    }

    @Test
    void rarelyClaimsAKeyItHasNotSeen() {
        BloomFilter filter = filterOfFirstKeys(10);
        int falsePositives = 0;
        for (int i = KEYS; i < 2 * KEYS; i++) {
            if (filter.mightContain(key(i))) {
                falsePositives++;
            }
        }
        // About 0.8% in theory; allow some slack.
        assertTrue(falsePositives < KEYS * 0.02, falsePositives + " false positives");
    }

    @Test
    void survivesARoundTripThroughBytes() throws IOException {
        BloomFilter filter = filterOfFirstKeys(10);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        filter.writeTo(new DataOutputStream(bytes));

        ByteBuffer buffer = ByteBuffer.wrap(bytes.toByteArray());
        BloomFilter copy = BloomFilter.readFrom(buffer);
        assertEquals(0, buffer.remaining());
        for (int i = 0; i < 2 * KEYS; i++) {
            assertEquals(filter.mightContain(key(i)), copy.mightContain(key(i)));
        }
    }

    @Test
    void anEmptyFilterContainsNothing() {
        BloomFilter filter = BloomFilter.of(new long[0], 0, 10);
        assertFalse(filter.mightContain(key(1)));
    }
}
