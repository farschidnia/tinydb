package io.github.farschidnia.tinydb;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;

/**
 * The victim of {@link CrashTest}: writes numbered keys forever and prints
 * each number only after the write has returned, so every printed number
 * is a write the store has promised to keep.
 *
 * <p>Key i is written as a put. When i is a multiple of five, key i - 3 is
 * deleted right after, so recovery has deletions to get right as well.
 */
public final class CrashWriter {

    /** Small enough that the writer flushes and compacts while it is being killed. */
    static final Options OPTIONS = Options.defaults().withMemtableBytes(8_000).withCompactionTrigger(3);

    private CrashWriter() {
    }

    public static void main(String[] args) throws IOException {
        Path directory = Path.of(args[0]);
        int next = Integer.parseInt(args[1]);
        PrintStream out = System.out;

        try (TinyDb db = TinyDb.open(directory, OPTIONS)) {
            out.println("ready");
            out.flush();
            for (int i = next; ; i++) {
                db.put(TestKeys.key(i), TestKeys.value(i));
                if (i % 5 == 0) {
                    db.delete(TestKeys.key(i - 3));
                }
                out.println(i);
                out.flush();
            }
        }
    }
}
