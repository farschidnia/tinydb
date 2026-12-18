package io.github.farschidnia.tinydb;

import static io.github.farschidnia.tinydb.TestKeys.bytes;
import static io.github.farschidnia.tinydb.TestKeys.key;
import static io.github.farschidnia.tinydb.TestKeys.text;
import static io.github.farschidnia.tinydb.TestKeys.value;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TinyDbTest {

    /**
     * Tiny memtables so that flushes and compactions happen all the time.
     * Syncing is off because these tests are about logic; CrashTest covers durability.
     */
    private static final Options BUSY = Options.defaults()
            .withMemtableBytes(2_000)
            .withCompactionTrigger(3)
            .withSyncWrites(false);

    @TempDir
    Path directory;

    @Test
    void storesOverwritesAndDeletes() throws IOException {
        try (TinyDb db = TinyDb.open(directory)) {
            assertTrue(db.get(bytes("a")).isEmpty());

            db.put(bytes("a"), bytes("1"));
            assertEquals("1", text(db.get(bytes("a")).orElseThrow()));

            db.put(bytes("a"), bytes("2"));
            assertEquals("2", text(db.get(bytes("a")).orElseThrow()));

            db.delete(bytes("a"));
            assertTrue(db.get(bytes("a")).isEmpty());
        }
    }

    @Test
    void keepsEmptyValuesApartFromDeletions() throws IOException {
        try (TinyDb db = TinyDb.open(directory)) {
            db.put(bytes("empty"), new byte[0]);
            db.flush();
            assertArrayEquals(new byte[0], db.get(bytes("empty")).orElseThrow());
        }
    }

    @Test
    void remembersEverythingAfterReopening() throws IOException {
        try (TinyDb db = TinyDb.open(directory, BUSY)) {
            for (int i = 0; i < 500; i++) {
                db.put(key(i), value(i));
            }
            for (int i = 0; i < 500; i += 5) {
                db.delete(key(i));
            }
        }
        try (TinyDb db = TinyDb.open(directory, BUSY)) {
            for (int i = 0; i < 500; i++) {
                Optional<byte[]> stored = db.get(key(i));
                if (i % 5 == 0) {
                    assertTrue(stored.isEmpty(), "key " + i + " was deleted");
                } else {
                    assertArrayEquals(value(i), stored.orElseThrow(), "key " + i);
                }
            }
        }
    }

    @Test
    void recoversUnflushedWritesFromTheLog() throws IOException {
        Path live = directory.resolve("live");
        Path crashed = directory.resolve("crashed");
        try (TinyDb db = TinyDb.open(live)) {
            db.put(bytes("only in the log"), bytes("yes"));
            assertEquals(0, db.stats().tables());
            // What a crash would leave behind: the files as they are while the store is open.
            copyTree(live, crashed);
        }
        try (TinyDb db = TinyDb.open(crashed)) {
            assertEquals("yes", text(db.get(bytes("only in the log")).orElseThrow()));
        }
    }

    @Test
    void matchesASortedMapUnderRandomOperations() throws IOException {
        Random random = new Random(42);
        TreeMap<String, String> model = new TreeMap<>();

        TinyDb db = TinyDb.open(directory, BUSY);
        try {
            for (int step = 0; step < 20_000; step++) {
                String key = String.format("k%04d", random.nextInt(800));
                int action = random.nextInt(100);
                if (action < 55) {
                    String value = "v" + step;
                    db.put(bytes(key), bytes(value));
                    model.put(key, value);
                } else if (action < 80) {
                    db.delete(bytes(key));
                    model.remove(key);
                } else if (action < 98) {
                    assertEquals(Optional.ofNullable(model.get(key)), db.get(bytes(key)).map(TestKeys::text), key);
                } else if (action < 99) {
                    db.close();
                    db = TinyDb.open(directory, BUSY);
                } else {
                    String from = String.format("k%04d", random.nextInt(800));
                    String to = String.format("k%04d", random.nextInt(800));
                    assertEquals(expectedScan(model, from, to), actualScan(db, from, to), from + ".." + to);
                }
            }
            assertEquals(expectedScan(model, null, null), actualScan(db, null, null));
            assertTrue(db.stats().tables() < BUSY.compactionTrigger());
        } finally {
            db.close();
        }
    }

    @Test
    void scansRespectBoundsAndSkipDeletions() throws IOException {
        try (TinyDb db = TinyDb.open(directory, BUSY)) {
            for (int i = 0; i < 100; i++) {
                db.put(key(i), value(i));
            }
            db.flush();
            db.delete(key(10));
            db.put(key(11), bytes("new"));

            List<KeyValue> entries = db.scan(key(9), key(13));
            assertEquals(3, entries.size());
            assertEquals(text(key(9)), text(entries.get(0).key()));
            assertEquals("new", text(entries.get(1).value()));
            assertEquals(text(key(12)), text(entries.get(2).key()));

            assertTrue(db.scan(key(50), key(50)).isEmpty());
            assertTrue(db.scan(key(60), key(50)).isEmpty());
            assertEquals(99, db.scan(null, null).size());
        }
    }

    @Test
    void compactionDropsDeletedKeysForGood() throws IOException {
        try (TinyDb db = TinyDb.open(directory)) {
            for (int i = 0; i < 100; i++) {
                db.put(key(i), value(i));
            }
            db.flush();
            for (int i = 0; i < 100; i++) {
                db.delete(key(i));
            }
            db.compact();

            TinyDb.Stats stats = db.stats();
            assertEquals(0, stats.tables());
            assertEquals(0, stats.memtableEntries());
            assertTrue(db.scan(null, null).isEmpty());
        }
        try (Stream<Path> files = Files.list(directory)) {
            assertTrue(files.noneMatch(file -> file.toString().endsWith(".sst")));
        }
    }

    @Test
    void deletesFilesLeftBehindByACrash() throws IOException {
        try (TinyDb db = TinyDb.open(directory)) {
            db.put(bytes("a"), bytes("1"));
        }
        Files.write(directory.resolve("000999.sst"), new byte[] {1, 2, 3});
        Files.write(directory.resolve("000998.log"), new byte[] {1, 2, 3});
        Files.write(directory.resolve("000997.sst.tmp"), new byte[] {1, 2, 3});

        try (TinyDb db = TinyDb.open(directory)) {
            assertEquals("1", text(db.get(bytes("a")).orElseThrow()));
        }
        assertFalse(Files.exists(directory.resolve("000999.sst")));
        assertFalse(Files.exists(directory.resolve("000998.log")));
        assertFalse(Files.exists(directory.resolve("000997.sst.tmp")));
    }

    @Test
    void opensAfterACrashDuringTheVeryFirstOpen() throws IOException {
        // The first open creates the log before it writes the manifest.
        Files.createDirectories(directory);
        Files.write(directory.resolve("000001.log"), new byte[0]);

        try (TinyDb db = TinyDb.open(directory)) {
            db.put(bytes("a"), bytes("1"));
        }
        try (TinyDb db = TinyDb.open(directory)) {
            assertEquals("1", text(db.get(bytes("a")).orElseThrow()));
        }
    }

    @Test
    void refusesASecondOpenOfTheSameDirectory() throws IOException {
        TinyDb first = TinyDb.open(directory);
        try {
            IOException error = assertThrows(IOException.class, () -> TinyDb.open(directory));
            assertTrue(error.getMessage().contains("already in use"));
        } finally {
            first.close();
        }
        TinyDb.open(directory).close();
    }

    @Test
    void reportsACorruptTableInsteadOfReturningWrongData() throws IOException {
        try (TinyDb db = TinyDb.open(directory)) {
            db.put(bytes("a"), bytes("1"));
            db.flush();
        }
        Path table;
        try (Stream<Path> files = Files.list(directory)) {
            table = files.filter(file -> file.toString().endsWith(".sst")).findFirst().orElseThrow();
        }
        byte[] content = Files.readAllBytes(table);
        content[0] ^= 1;
        Files.write(table, content);

        assertThrows(CorruptionException.class, () -> TinyDb.open(directory));
    }

    @Test
    void handlesConcurrentReadersAndWriters() throws Exception {
        try (TinyDb db = TinyDb.open(directory, BUSY)) {
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<?>> tasks = new ArrayList<>();
                for (int writer = 0; writer < 4; writer++) {
                    int offset = writer * 1000;
                    tasks.add(pool.submit(() -> {
                        for (int i = 0; i < 500; i++) {
                            db.put(key(offset + i), value(offset + i));
                        }
                        return null;
                    }));
                }
                for (int reader = 0; reader < 4; reader++) {
                    tasks.add(pool.submit(() -> {
                        for (int i = 0; i < 500; i++) {
                            db.get(key(i));
                            db.scan(key(i), key(i + 20));
                        }
                        return null;
                    }));
                }
                for (Future<?> task : tasks) {
                    task.get();
                }
            } finally {
                pool.shutdown();
            }

            for (int writer = 0; writer < 4; writer++) {
                for (int i = 0; i < 500; i++) {
                    int n = writer * 1000 + i;
                    assertArrayEquals(value(n), db.get(key(n)).orElseThrow());
                }
            }
        }
    }

    @Test
    void refusesUseAfterClose() throws IOException {
        TinyDb db = TinyDb.open(directory);
        db.close();
        db.close();
        assertThrows(IllegalStateException.class, () -> db.get(bytes("a")));
    }

    private static Map<String, String> expectedScan(TreeMap<String, String> model, String from, String to) {
        if (from == null) {
            return model;
        }
        if (from.compareTo(to) >= 0) {
            return Map.of();
        }
        return model.subMap(from, true, to, false);
    }

    private static Map<String, String> actualScan(TinyDb db, String from, String to) throws IOException {
        Map<String, String> result = new TreeMap<>();
        for (KeyValue kv : db.scan(from == null ? null : bytes(from), to == null ? null : bytes(to))) {
            result.put(text(kv.key()), text(kv.value()));
        }
        return result;
    }

    private static void copyTree(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (Stream<Path> files = Files.list(from)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
    }
}
