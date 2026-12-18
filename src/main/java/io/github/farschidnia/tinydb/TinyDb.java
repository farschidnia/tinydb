package io.github.farschidnia.tinydb;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A persistent, sorted key-value store built as a log-structured merge tree.
 *
 * <p>Writes go to a write-ahead log and an in-memory table. When that table is
 * full it is written to disk as an immutable, sorted file (an SSTable), and
 * when enough of those have piled up they are merged into one. Reads look at
 * the memory table first and then at the tables from newest to oldest.
 *
 * <p>A store may be used from many threads. Reads run in parallel; writes,
 * flushes and compactions take turns. Only one process can open a directory
 * at a time.
 *
 * <pre>{@code
 * try (TinyDb db = TinyDb.open(Path.of("data"))) {
 *     db.put(key, value);
 *     Optional<byte[]> stored = db.get(key);
 * }
 * }</pre>
 */
public final class TinyDb implements AutoCloseable {

    private static final Pattern DATA_FILE = Pattern.compile("(\\d+)\\.(sst|log)");

    /** A snapshot of how the store is laid out. */
    public record Stats(int tables, long tableEntries, long tableBytes, int memtableEntries, long memtableBytes) {
    }

    private final Path directory;
    private final Options options;
    private final FileChannel lockChannel;
    private final FileLock directoryLock;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private Manifest manifest;
    private List<SSTable> tables = new ArrayList<>();
    private MemTable memtable = new MemTable();
    private WriteAheadLog log;
    private IOException failure;
    private boolean closed;

    private TinyDb(Path directory, Options options, FileChannel lockChannel, FileLock directoryLock) {
        this.directory = directory;
        this.options = options;
        this.lockChannel = lockChannel;
        this.directoryLock = directoryLock;
    }

    public static TinyDb open(Path directory) throws IOException {
        return open(directory, Options.defaults());
    }

    /** Opens the store in {@code directory}, creating it if needed and recovering after a crash. */
    public static TinyDb open(Path directory, Options options) throws IOException {
        Objects.requireNonNull(options, "options");
        Files.createDirectories(directory);

        FileChannel lockChannel = FileChannel.open(directory.resolve("LOCK"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock directoryLock;
        try {
            directoryLock = lockChannel.tryLock();
        } catch (OverlappingFileLockException e) {
            directoryLock = null;
        } catch (IOException e) {
            lockChannel.close();
            throw e;
        }
        if (directoryLock == null) {
            lockChannel.close();
            throw new IOException(directory + " is already in use");
        }

        TinyDb db = new TinyDb(directory, options, lockChannel, directoryLock);
        try {
            db.recover();
        } catch (IOException | RuntimeException e) {
            try {
                db.release();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        return db;
    }

    // -------------------------------------------------------------------- API

    public void put(byte[] key, byte[] value) throws IOException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        write(Entry.put(key.clone(), value.clone()));
    }

    public void delete(byte[] key) throws IOException {
        Objects.requireNonNull(key, "key");
        write(Entry.delete(key.clone()));
    }

    public Optional<byte[]> get(byte[] key) throws IOException {
        Objects.requireNonNull(key, "key");
        Lock read = lock.readLock();
        read.lock();
        try {
            ensureOpen();
            Entry entry = memtable.get(key);
            for (int i = 0; entry == null && i < tables.size(); i++) {
                entry = tables.get(i).get(key);
            }
            return entry == null || entry.isDeletion() ? Optional.empty() : Optional.of(entry.value().clone());
        } finally {
            read.unlock();
        }
    }

    /**
     * All live entries with keys in [from, to), in ascending key order.
     * Either bound may be {@code null} to leave that end open.
     */
    public List<KeyValue> scan(byte[] from, byte[] to) throws IOException {
        Lock read = lock.readLock();
        read.lock();
        try {
            ensureOpen();
            List<KeyValue> result = new ArrayList<>();
            Iterator<Entry> merged = merge(memtable.iterator(from, to), from, to);
            while (merged.hasNext()) {
                Entry entry = merged.next();
                if (!entry.isDeletion()) {
                    result.add(new KeyValue(entry.key(), entry.value()));
                }
            }
            return result;
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            read.unlock();
        }
    }

    /** Writes the memory table to disk now instead of waiting until it is full. */
    public void flush() throws IOException {
        mutate(this::flushLocked);
    }

    /** Flushes, then merges all tables into one and drops deleted and overwritten entries. */
    public void compact() throws IOException {
        mutate(() -> {
            flushLocked();
            compactLocked();
        });
    }

    public Stats stats() throws IOException {
        Lock read = lock.readLock();
        read.lock();
        try {
            ensureOpen();
            long entries = 0;
            long bytes = 0;
            for (SSTable table : tables) {
                entries += table.entryCount();
                bytes += table.sizeOnDisk();
            }
            return new Stats(tables.size(), entries, bytes, memtable.size(), memtable.footprint());
        } finally {
            read.unlock();
        }
    }

    /** Flushes the memory table and releases the directory. Closing twice does nothing. */
    @Override
    public void close() throws IOException {
        Lock write = lock.writeLock();
        write.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (failure == null) {
                    rethrowUnchecked(this::flushLocked);
                }
            } finally {
                release();
            }
        } finally {
            write.unlock();
        }
    }

    // --------------------------------------------------------------- recovery

    private void recover() throws IOException {
        manifest = Manifest.read(directory);
        // First, so that a file from a crashed earlier attempt cannot block a name we need.
        deleteLeftovers();
        for (long number : manifest.tables()) {
            tables.add(SSTable.open(tableFile(number)));
        }

        if (manifest.logNumber() == 0) {
            long logNumber = manifest.nextFileNumber();
            log = WriteAheadLog.create(logFile(logNumber), options.syncWrites());
            manifest = new Manifest(logNumber + 1, logNumber, manifest.tables());
            manifest.write(directory);
        } else {
            Path file = logFile(manifest.logNumber());
            if (!Files.exists(file)) {
                throw new CorruptionException(directory.resolve(Manifest.FILE_NAME),
                        "log " + file.getFileName() + " is missing");
            }
            WriteAheadLog.Replay replay = WriteAheadLog.replay(file);
            replay.entries().forEach(memtable::apply);
            log = WriteAheadLog.reopen(file, replay.validLength(), options.syncWrites());
        }
    }

    /** Removes files that an interrupted flush or compaction left behind. */
    private void deleteLeftovers() throws IOException {
        Set<Long> live = new HashSet<>(manifest.tables());
        live.add(manifest.logNumber());

        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                Matcher match = DATA_FILE.matcher(name);
                boolean leftover = name.endsWith(".tmp")
                        || match.matches() && !live.contains(Long.parseLong(match.group(1)));
                if (leftover) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    // ------------------------------------------------------------ write path

    private interface IoAction {
        void run() throws IOException;
    }

    private void write(Entry entry) throws IOException {
        mutate(() -> {
            log.append(entry);
            memtable.apply(entry);
            if (memtable.footprint() >= options.memtableBytes()) {
                flushLocked();
            }
        });
    }

    /**
     * Runs a change under the write lock. If it fails half way, the files on
     * disk may no longer match what is in memory, so the store refuses further
     * writes; reopening it recovers from the files.
     */
    private void mutate(IoAction mutation) throws IOException {
        Lock write = lock.writeLock();
        write.lock();
        try {
            ensureOpen();
            if (failure != null) {
                throw new IOException("Store needs to be reopened after an earlier error", failure);
            }
            try {
                rethrowUnchecked(mutation);
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        } finally {
            write.unlock();
        }
    }

    /**
     * Turns the memory table into a table on disk. The order of the steps keeps
     * every crash recoverable: the new table and the new log exist before the
     * manifest names them, and the old log is deleted only after it does.
     */
    private void flushLocked() throws IOException {
        if (memtable.isEmpty()) {
            return;
        }
        long tableNumber = manifest.nextFileNumber();
        long logNumber = tableNumber + 1;

        SSTable.write(tableFile(tableNumber), memtable.iterator(null, null),
                options.indexInterval(), options.bloomBitsPerKey());
        SSTable table = SSTable.open(tableFile(tableNumber));
        WriteAheadLog nextLog;
        try {
            nextLog = WriteAheadLog.create(logFile(logNumber), options.syncWrites());
        } catch (IOException e) {
            table.close();
            throw e;
        }

        List<Long> live = new ArrayList<>();
        live.add(tableNumber);
        live.addAll(manifest.tables());
        Manifest next = new Manifest(logNumber + 1, logNumber, live);
        try {
            next.write(directory);
        } catch (IOException e) {
            nextLog.close();
            table.close();
            throw e;
        }

        long oldLogNumber = manifest.logNumber();
        WriteAheadLog oldLog = log;
        manifest = next;
        log = nextLog;
        tables.add(0, table);
        memtable = new MemTable();

        oldLog.close();
        Files.deleteIfExists(logFile(oldLogNumber));

        if (tables.size() >= options.compactionTrigger()) {
            compactLocked();
        }
    }

    /**
     * Merges every table into one. Because nothing older than the oldest table
     * exists, deletions have done their job and can be dropped here.
     */
    private void compactLocked() throws IOException {
        if (tables.isEmpty()) {
            return;
        }
        long number = manifest.nextFileNumber();
        Iterator<Entry> merged = withoutDeletions(merge(null, null, null));
        long written = SSTable.write(tableFile(number), merged, options.indexInterval(), options.bloomBitsPerKey());
        SSTable table = written > 0 ? SSTable.open(tableFile(number)) : null;

        Manifest next = new Manifest(number + 1, manifest.logNumber(), table == null ? List.of() : List.of(number));
        try {
            next.write(directory);
        } catch (IOException e) {
            if (table != null) {
                table.close();
            }
            throw e;
        }

        List<SSTable> old = tables;
        manifest = next;
        tables = new ArrayList<>();
        if (table != null) {
            tables.add(table);
        }
        for (SSTable stale : old) {
            stale.close();
            Files.deleteIfExists(stale.file());
        }
    }

    // ---------------------------------------------------------------- helpers

    /** The tables merged, newest first, optionally behind a newer source. */
    private Iterator<Entry> merge(Iterator<Entry> newest, byte[] from, byte[] to) {
        List<Iterator<Entry>> sources = new ArrayList<>();
        if (newest != null) {
            sources.add(newest);
        }
        for (SSTable table : tables) {
            sources.add(table.iterator(from, to));
        }
        return new MergingIterator(sources);
    }

    private static Iterator<Entry> withoutDeletions(Iterator<Entry> entries) {
        return new Iterator<>() {
            private Entry next = advance();

            private Entry advance() {
                while (entries.hasNext()) {
                    Entry entry = entries.next();
                    if (!entry.isDeletion()) {
                        return entry;
                    }
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Entry next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                Entry current = next;
                next = advance();
                return current;
            }
        };
    }

    /** Table iterators report read errors unchecked; this turns them back into IOExceptions. */
    private static void rethrowUnchecked(IoAction action) throws IOException {
        try {
            action.run();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Store is closed");
        }
    }

    /** Closes every file and releases the directory, keeping the first error. */
    private void release() throws IOException {
        IOException error = null;
        List<IoAction> resources = new ArrayList<>();
        if (log != null) {
            resources.add(log::close);
        }
        for (SSTable table : tables) {
            resources.add(table::close);
        }
        resources.add(directoryLock::release);
        resources.add(lockChannel::close);

        for (IoAction resource : resources) {
            try {
                resource.run();
            } catch (IOException e) {
                if (error == null) {
                    error = e;
                } else {
                    error.addSuppressed(e);
                }
            }
        }
        if (error != null) {
            throw error;
        }
    }

    private Path tableFile(long number) {
        return directory.resolve(String.format("%06d.sst", number));
    }

    private Path logFile(long number) {
        return directory.resolve(String.format("%06d.log", number));
    }
}
