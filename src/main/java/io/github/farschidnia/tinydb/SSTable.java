package io.github.farschidnia.tinydb;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/**
 * A sorted string table: an immutable file of entries in key order.
 *
 * <pre>
 * data   := entry*                  key length (4) | value length (4, -1 for a deletion) | key | value
 * index  := count (4) | (key length (4) | key | offset (8))*
 *                                   the first key of every block of {@code indexInterval} entries
 * bloom  := see {@link BloomFilter#writeTo}
 * footer := index offset (8) | bloom offset (8) | entry count (8) | crc32 of all of the above (4) | magic (8)
 * </pre>
 *
 * The index and the Bloom filter stay in memory, so a lookup reads at most
 * one block from disk, and none at all when the filter rules the key out.
 */
final class SSTable implements Closeable {

    private static final long MAGIC = 0x74696e7964623031L; // "tinydb01"
    private static final int FOOTER = 8 + 8 + 8 + 4 + 8;

    private final Path file;
    private final FileChannel channel;
    private final byte[][] blockKeys;
    private final long[] blockOffsets;
    private final long dataEnd;
    private final long entryCount;
    private final BloomFilter bloom;

    private SSTable(Path file, FileChannel channel, byte[][] blockKeys, long[] blockOffsets, long dataEnd,
                    long entryCount, BloomFilter bloom) {
        this.file = file;
        this.channel = channel;
        this.blockKeys = blockKeys;
        this.blockOffsets = blockOffsets;
        this.dataEnd = dataEnd;
        this.entryCount = entryCount;
        this.bloom = bloom;
    }

    // ------------------------------------------------------------------ writing

    /**
     * Writes the entries, which must come in strictly ascending key order, to
     * {@code file}. The table appears atomically: it is written under a
     * temporary name, synced and then renamed.
     *
     * @return the number of entries written; for zero no file is created
     */
    static long write(Path file, Iterator<Entry> entries, int indexInterval, int bloomBitsPerKey)
            throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        List<byte[]> indexKeys = new ArrayList<>();
        long[] indexOffsets = new long[16];
        long[] hashes = new long[1024];
        long count = 0;

        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            CheckedOutputStream checked = new CheckedOutputStream(
                    new BufferedOutputStream(Channels.newOutputStream(channel), 1 << 16), new CRC32());
            DataOutputStream out = new DataOutputStream(checked);

            long offset = 0;
            byte[] previous = null;
            while (entries.hasNext()) {
                Entry entry = entries.next();
                byte[] key = entry.key();
                if (previous != null && Bytes.compare(previous, key) >= 0) {
                    throw new IllegalArgumentException("Keys must be written in strictly ascending order");
                }
                if (count > Integer.MAX_VALUE - 8) {
                    throw new IllegalArgumentException("Too many entries for one table");
                }

                if (count % indexInterval == 0) {
                    int block = indexKeys.size();
                    if (block == indexOffsets.length) {
                        indexOffsets = Arrays.copyOf(indexOffsets, block * 2);
                    }
                    indexKeys.add(key);
                    indexOffsets[block] = offset;
                }
                if (count == hashes.length) {
                    hashes = Arrays.copyOf(hashes, hashes.length * 2);
                }
                hashes[(int) count] = BloomFilter.hash(key);

                byte[] value = entry.value();
                out.writeInt(key.length);
                out.writeInt(value == null ? -1 : value.length);
                out.write(key);
                if (value != null) {
                    out.write(value);
                }
                offset += 8L + key.length + (value == null ? 0 : value.length);
                previous = key;
                count++;
            }

            if (count == 0) {
                out.close();
                Files.delete(temporary);
                return 0;
            }

            long indexOffset = offset;
            out.writeInt(indexKeys.size());
            for (int i = 0; i < indexKeys.size(); i++) {
                byte[] key = indexKeys.get(i);
                out.writeInt(key.length);
                out.write(key);
                out.writeLong(indexOffsets[i]);
                offset += 4L + key.length + 8;
            }
            offset += 4;

            long bloomOffset = offset;
            BloomFilter.of(hashes, (int) count, bloomBitsPerKey).writeTo(out);

            int crc = (int) checked.getChecksum().getValue();
            out.writeLong(indexOffset);
            out.writeLong(bloomOffset);
            out.writeLong(count);
            out.writeInt(crc);
            out.writeLong(MAGIC);
            out.flush();
            channel.force(true);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temporary);
            throw e;
        }

        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        return count;
    }

    // ------------------------------------------------------------------ reading

    /** Opens a table, verifying its checksum and loading its index and Bloom filter. */
    static SSTable open(Path file) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            long size = channel.size();
            if (size < FOOTER) {
                throw new CorruptionException(file, "too short to be a table");
            }

            ByteBuffer footer = read(channel, size - FOOTER, FOOTER);
            long indexOffset = footer.getLong();
            long bloomOffset = footer.getLong();
            long entryCount = footer.getLong();
            int crc = footer.getInt();
            if (footer.getLong() != MAGIC) {
                throw new CorruptionException(file, "not a table (bad magic number)");
            }
            if (indexOffset < 0 || indexOffset > bloomOffset || bloomOffset > size - FOOTER) {
                throw new CorruptionException(file, "footer points outside the file");
            }
            if (checksum(channel, size - FOOTER) != crc) {
                throw new CorruptionException(file, "checksum mismatch");
            }

            ByteBuffer meta = read(channel, indexOffset, size - FOOTER - indexOffset);
            int blocks = meta.getInt();
            byte[][] blockKeys = new byte[blocks][];
            long[] blockOffsets = new long[blocks];
            for (int i = 0; i < blocks; i++) {
                blockKeys[i] = new byte[meta.getInt()];
                meta.get(blockKeys[i]);
                blockOffsets[i] = meta.getLong();
            }
            meta.position(Math.toIntExact(bloomOffset - indexOffset));
            BloomFilter bloom = BloomFilter.readFrom(meta);

            return new SSTable(file, channel, blockKeys, blockOffsets, indexOffset, entryCount, bloom);
        } catch (IOException e) {
            channel.close();
            throw e;
        } catch (RuntimeException e) {
            channel.close();
            throw new CorruptionException(file, "unreadable metadata (" + e + ")");
        }
    }

    /** The newest version of the key in this table, possibly a deletion, or {@code null}. */
    Entry get(byte[] key) throws IOException {
        if (!bloom.mightContain(key)) {
            return null;
        }
        int block = floorBlock(key);
        if (block < 0) {
            return null;
        }
        ByteBuffer data = readBlock(block);
        while (data.hasRemaining()) {
            Entry entry = decode(data);
            int order = Bytes.compare(entry.key(), key);
            if (order == 0) {
                return entry;
            }
            if (order > 0) {
                return null;
            }
        }
        return null;
    }

    /**
     * Entries with keys in [from, to) in ascending order; {@code null} bounds
     * are open. Read errors surface as {@link UncheckedIOException}.
     */
    Iterator<Entry> iterator(byte[] from, byte[] to) {
        return new Iterator<>() {
            private int block = from == null ? 0 : Math.max(0, floorBlock(from));
            private ByteBuffer data;
            private Entry next = advance();

            private Entry advance() {
                try {
                    while (true) {
                        if (data == null || !data.hasRemaining()) {
                            if (block >= blockKeys.length) {
                                return null;
                            }
                            data = readBlock(block++);
                        }
                        Entry entry = decode(data);
                        if (from != null && Bytes.compare(entry.key(), from) < 0) {
                            continue;
                        }
                        if (to != null && Bytes.compare(entry.key(), to) >= 0) {
                            block = blockKeys.length;
                            data = null;
                            return null;
                        }
                        return entry;
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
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

    Path file() {
        return file;
    }

    long entryCount() {
        return entryCount;
    }

    long sizeOnDisk() throws IOException {
        return channel.size();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    // ------------------------------------------------------------------ helpers

    /** Index of the last block whose first key is at most {@code key}, or -1. */
    private int floorBlock(byte[] key) {
        int lo = 0;
        int hi = blockKeys.length - 1;
        int found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (Bytes.compare(blockKeys[mid], key) <= 0) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return found;
    }

    private ByteBuffer readBlock(int block) throws IOException {
        long start = blockOffsets[block];
        long end = block + 1 < blockOffsets.length ? blockOffsets[block + 1] : dataEnd;
        return read(channel, start, end - start);
    }

    private static Entry decode(ByteBuffer data) {
        byte[] key = new byte[data.getInt()];
        int valueLength = data.getInt();
        data.get(key);
        byte[] value = null;
        if (valueLength >= 0) {
            value = new byte[valueLength];
            data.get(value);
        }
        return new Entry(key, value);
    }

    private static ByteBuffer read(FileChannel channel, long position, long length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(length));
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new EOFException("Unexpected end of table");
            }
        }
        return buffer.flip();
    }

    private static int checksum(FileChannel channel, long length) throws IOException {
        CRC32 crc = new CRC32();
        ByteBuffer chunk = ByteBuffer.allocate(1 << 16);
        long position = 0;
        while (position < length) {
            chunk.clear().limit((int) Math.min(chunk.capacity(), length - position));
            int read = channel.read(chunk, position);
            if (read < 0) {
                throw new EOFException("Unexpected end of table");
            }
            chunk.flip();
            crc.update(chunk);
            position += read;
        }
        return (int) crc.getValue();
    }
}
