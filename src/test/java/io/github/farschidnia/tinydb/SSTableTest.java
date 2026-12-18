package io.github.farschidnia.tinydb;

import static io.github.farschidnia.tinydb.TestKeys.bytes;
import static io.github.farschidnia.tinydb.TestKeys.key;
import static io.github.farschidnia.tinydb.TestKeys.text;
import static io.github.farschidnia.tinydb.TestKeys.value;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SSTableTest {

    private static final int COUNT = 1000;

    @TempDir
    Path directory;

    /** Every third key is a deletion. */
    private Path writeTable() throws IOException {
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < COUNT; i++) {
            entries.add(i % 3 == 0 ? Entry.delete(key(i * 2)) : Entry.put(key(i * 2), value(i)));
        }
        Path file = directory.resolve("000001.sst");
        assertEquals(COUNT, SSTable.write(file, entries.iterator(), 16, 10));
        return file;
    }

    @Test
    void findsEveryKeyItWasGiven() throws IOException {
        try (SSTable table = SSTable.open(writeTable())) {
            assertEquals(COUNT, table.entryCount());
            for (int i = 0; i < COUNT; i++) {
                Entry entry = table.get(key(i * 2));
                assertNotNull(entry, "key " + i);
                if (i % 3 == 0) {
                    assertTrue(entry.isDeletion());
                } else {
                    assertArrayEquals(value(i), entry.value());
                }
            }
        }
    }

    @Test
    void findsNothingBetweenOrAroundItsKeys() throws IOException {
        try (SSTable table = SSTable.open(writeTable())) {
            for (int i = 0; i < COUNT; i++) {
                assertNull(table.get(key(i * 2 + 1)));
            }
            assertNull(table.get(bytes("")));
            assertNull(table.get(bytes("zzz")));
        }
    }

    @Test
    void iteratesOverARange() throws IOException {
        try (SSTable table = SSTable.open(writeTable())) {
            List<String> keys = new ArrayList<>();
            table.iterator(key(101), key(140)).forEachRemaining(entry -> keys.add(text(entry.key())));

            List<String> expected = new ArrayList<>();
            for (int k = 102; k < 140; k += 2) {
                expected.add(text(key(k)));
            }
            assertEquals(expected, keys);
        }
    }

    @Test
    void iteratesOverEverythingWithOpenBounds() throws IOException {
        try (SSTable table = SSTable.open(writeTable())) {
            Iterator<Entry> all = table.iterator(null, null);
            int count = 0;
            byte[] previous = null;
            while (all.hasNext()) {
                byte[] current = all.next().key();
                if (previous != null) {
                    assertTrue(Bytes.compare(previous, current) < 0);
                }
                previous = current;
                count++;
            }
            assertEquals(COUNT, count);
            assertFalse(table.iterator(key(5000), null).hasNext());
        }
    }

    @Test
    void writesNoFileForNoEntries() throws IOException {
        Path file = directory.resolve("000002.sst");
        assertEquals(0, SSTable.write(file, Collections.emptyIterator(), 16, 10));
        assertFalse(Files.exists(file));
        assertFalse(Files.exists(directory.resolve("000002.sst.tmp")));
    }

    @Test
    void refusesKeysOutOfOrder() {
        Path file = directory.resolve("000003.sst");
        List<Entry> entries = List.of(Entry.put(key(2), value(2)), Entry.put(key(1), value(1)));
        assertThrows(IllegalArgumentException.class, () -> SSTable.write(file, entries.iterator(), 16, 10));
        assertFalse(Files.exists(directory.resolve("000003.sst.tmp")));
    }

    @Test
    void detectsAFlippedByte() throws IOException {
        Path file = writeTable();
        try (RandomAccessFile raw = new RandomAccessFile(file.toFile(), "rw")) {
            raw.seek(100);
            int original = raw.read();
            raw.seek(100);
            raw.write(original ^ 0x01);
        }
        CorruptionException error = assertThrows(CorruptionException.class, () -> SSTable.open(file));
        assertTrue(error.getMessage().contains("checksum"));
    }

    @Test
    void detectsATruncatedFile() throws IOException {
        Path file = writeTable();
        try (RandomAccessFile raw = new RandomAccessFile(file.toFile(), "rw")) {
            raw.setLength(raw.length() - 10);
        }
        assertThrows(CorruptionException.class, () -> SSTable.open(file));
    }
}
