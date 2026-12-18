package io.github.farschidnia.tinydb;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * The single source of truth for which files make up the store: the live
 * tables, newest first, and the log that holds everything newer than them.
 * Files that are not listed here are leftovers of an interrupted flush or
 * compaction and get deleted on open.
 *
 * <p>The manifest is a small text file that is replaced atomically: written
 * to a temporary file, synced, renamed over the old one, and then the
 * directory is synced so that the rename itself survives a crash.
 */
record Manifest(long nextFileNumber, long logNumber, List<Long> tables) {

    static final String FILE_NAME = "MANIFEST";
    private static final String HEADER = "tinydb 1";

    Manifest {
        tables = List.copyOf(tables);
    }

    static Manifest empty() {
        return new Manifest(1, 0, List.of());
    }

    static Manifest read(Path directory) throws IOException {
        Path file = directory.resolve(FILE_NAME);
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return empty();
        }

        if (lines.size() < 4 || !lines.get(0).equals(HEADER)) {
            throw new CorruptionException(file, "unknown format");
        }
        String last = lines.get(lines.size() - 1);
        List<String> body = lines.subList(0, lines.size() - 1);
        if (!last.equals("crc " + crc(body))) {
            throw new CorruptionException(file, "checksum mismatch");
        }

        try {
            long next = Long.parseLong(value(body.get(1), "next"));
            long log = Long.parseLong(value(body.get(2), "log"));
            List<Long> tables = new ArrayList<>();
            for (String line : body.subList(3, body.size())) {
                tables.add(Long.parseLong(value(line, "table")));
            }
            return new Manifest(next, log, tables);
        } catch (IllegalArgumentException e) {
            throw new CorruptionException(file, e.getMessage());
        }
    }

    void write(Path directory) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add(HEADER);
        lines.add("next " + nextFileNumber);
        lines.add("log " + logNumber);
        for (long table : tables) {
            lines.add("table " + table);
        }
        lines.add("crc " + crc(lines));

        Path temporary = directory.resolve(FILE_NAME + ".tmp");
        Files.write(temporary, lines, StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        Files.move(temporary, directory.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE);
        syncDirectory(directory);
    }

    /** Makes renames and deletions in the directory durable where the platform allows it. */
    static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // Some platforms, Windows among them, cannot open a directory. Renames are
            // still atomic there, they are only not guaranteed to be durable yet.
            if (!System.getProperty("os.name").startsWith("Windows")) {
                throw e;
            }
        }
    }

    private static String value(String line, String key) {
        if (!line.startsWith(key + " ")) {
            throw new IllegalArgumentException("expected \"" + key + "\" but found \"" + line + "\"");
        }
        return line.substring(key.length() + 1);
    }

    private static String crc(List<String> lines) {
        CRC32 crc = new CRC32();
        for (String line : lines) {
            crc.update(line.getBytes(StandardCharsets.UTF_8));
            crc.update('\n');
        }
        return Long.toHexString(crc.getValue());
    }
}
