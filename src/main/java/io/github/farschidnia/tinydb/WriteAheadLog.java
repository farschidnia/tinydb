package io.github.farschidnia.tinydb;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Every write is appended here before it reaches the memtable, so a crash
 * can never lose an acknowledged write.
 *
 * <pre>
 * record := crc32 (4) | key length (4) | value length (4, -1 for a deletion) | key | value
 * </pre>
 *
 * The checksum covers everything after itself. A crash in the middle of an
 * append leaves a torn record at the end of the file; replay stops at the
 * first record that is incomplete or fails its checksum, and the file is cut
 * back to the last good record before new writes are appended.
 */
final class WriteAheadLog implements Closeable {

    private static final int HEADER = 12;

    private final FileChannel channel;
    private final boolean sync;

    private WriteAheadLog(FileChannel channel, boolean sync) {
        this.channel = channel;
        this.sync = sync;
    }

    /** What survived in a log file, and where the intact part ends. */
    record Replay(List<Entry> entries, long validLength) {
    }

    static WriteAheadLog create(Path file, boolean sync) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return new WriteAheadLog(channel, sync);
    }

    /** Opens an existing log for appending, dropping anything after {@code validLength}. */
    static WriteAheadLog reopen(Path file, long validLength, boolean sync) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE);
        try {
            channel.truncate(validLength);
            channel.position(validLength);
            channel.force(true);
        } catch (IOException e) {
            channel.close();
            throw e;
        }
        return new WriteAheadLog(channel, sync);
    }

    static Replay replay(Path file) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(Files.readAllBytes(file));
        List<Entry> entries = new ArrayList<>();
        long valid = 0;

        while (buffer.remaining() >= HEADER) {
            int start = buffer.position();
            int checksum = buffer.getInt();
            int keyLength = buffer.getInt();
            int valueLength = buffer.getInt();

            long bodyLength = (long) keyLength + Math.max(valueLength, 0);
            if (keyLength < 0 || valueLength < -1 || bodyLength > buffer.remaining()) {
                break;
            }

            byte[] key = new byte[keyLength];
            buffer.get(key);
            byte[] value = null;
            if (valueLength >= 0) {
                value = new byte[valueLength];
                buffer.get(value);
            }

            CRC32 crc = new CRC32();
            crc.update(buffer.array(), start + 4, buffer.position() - start - 4);
            if ((int) crc.getValue() != checksum) {
                break;
            }

            entries.add(new Entry(key, value));
            valid = buffer.position();
        }
        return new Replay(entries, valid);
    }

    void append(Entry entry) throws IOException {
        byte[] key = entry.key();
        byte[] value = entry.value();
        ByteBuffer record = ByteBuffer.allocate(HEADER + key.length + (value == null ? 0 : value.length));

        record.position(4);
        record.putInt(key.length);
        record.putInt(value == null ? -1 : value.length);
        record.put(key);
        if (value != null) {
            record.put(value);
        }

        CRC32 crc = new CRC32();
        crc.update(record.array(), 4, record.capacity() - 4);
        record.putInt(0, (int) crc.getValue());
        record.rewind();

        while (record.hasRemaining()) {
            channel.write(record);
        }
        if (sync) {
            channel.force(false);
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
