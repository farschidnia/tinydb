package io.github.farschidnia.tinydb;

import static io.github.farschidnia.tinydb.TestKeys.bytes;
import static io.github.farschidnia.tinydb.TestKeys.text;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteAheadLogTest {

    @TempDir
    Path directory;

    private Path writeLog(Entry... entries) throws IOException {
        Path file = directory.resolve("000001.log");
        try (WriteAheadLog log = WriteAheadLog.create(file, false)) {
            for (Entry entry : entries) {
                log.append(entry);
            }
        }
        return file;
    }

    @Test
    void replaysWritesAndDeletionsInOrder() throws IOException {
        Path file = writeLog(Entry.put(bytes("a"), bytes("1")), Entry.delete(bytes("b")),
                Entry.put(bytes("c"), new byte[0]));

        WriteAheadLog.Replay replay = WriteAheadLog.replay(file);
        List<Entry> entries = replay.entries();
        assertEquals(3, entries.size());
        assertEquals("a", text(entries.get(0).key()));
        assertEquals("1", text(entries.get(0).value()));
        assertNull(entries.get(1).value());
        assertArrayEquals(new byte[0], entries.get(2).value());
        assertEquals(Files.size(file), replay.validLength());
    }

    @Test
    void ignoresATornRecordAtTheEnd() throws IOException {
        Path file = writeLog(Entry.put(bytes("a"), bytes("1")), Entry.put(bytes("b"), bytes("2")));
        long intact = Files.size(file);
        // A crash in the middle of an append: header written, body missing.
        Files.write(file, new byte[] {1, 2, 3, 4, 0, 0, 0, 9, 0, 0}, StandardOpenOption.APPEND);

        WriteAheadLog.Replay replay = WriteAheadLog.replay(file);
        assertEquals(2, replay.entries().size());
        assertEquals(intact, replay.validLength());
    }

    @Test
    void stopsAtARecordThatFailsItsChecksum() throws IOException {
        Path file = writeLog(Entry.put(bytes("a"), bytes("1")), Entry.put(bytes("b"), bytes("2")),
                Entry.put(bytes("c"), bytes("3")));
        long secondRecord = 12 + 1 + 1;
        try (RandomAccessFile raw = new RandomAccessFile(file.toFile(), "rw")) {
            raw.seek(secondRecord + 12);
            raw.write('X');
        }

        WriteAheadLog.Replay replay = WriteAheadLog.replay(file);
        assertEquals(1, replay.entries().size());
        assertEquals(secondRecord, replay.validLength());
    }

    @Test
    void appendsAfterTheIntactPartWhenReopened() throws IOException {
        Path file = writeLog(Entry.put(bytes("a"), bytes("1")));
        Files.write(file, new byte[] {9, 9, 9}, StandardOpenOption.APPEND);

        WriteAheadLog.Replay replay = WriteAheadLog.replay(file);
        try (WriteAheadLog log = WriteAheadLog.reopen(file, replay.validLength(), false)) {
            log.append(Entry.put(bytes("b"), bytes("2")));
        }

        List<Entry> entries = WriteAheadLog.replay(file).entries();
        assertEquals(2, entries.size());
        assertEquals("b", text(entries.get(1).key()));
    }
}
