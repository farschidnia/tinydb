package io.github.farschidnia.tinydb;

import static io.github.farschidnia.tinydb.TestKeys.key;
import static io.github.farschidnia.tinydb.TestKeys.value;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Starts a separate JVM that writes as fast as it can, kills it with
 * SIGKILL at a random moment, and checks that every write it acknowledged
 * survived. Repeated several times on the same directory, so later rounds
 * also recover from earlier crashes, including ones in the middle of a
 * flush or a compaction.
 */
class CrashTest {

    private static final int ROUNDS = 8;
    private static final int ROUND_SIZE = 10_000_000;

    @TempDir
    Path directory;

    private record Round(int first, int last) {
    }

    @Test
    void keepsEveryAcknowledgedWriteThroughKillNine() throws Exception {
        Random random = new Random(7);
        List<Round> rounds = new ArrayList<>();

        for (int r = 1; r <= ROUNDS; r++) {
            int first = r * ROUND_SIZE;
            int last = runAndKill(first, 100 + random.nextInt(500));
            rounds.add(new Round(first, last));
        }

        int writes = rounds.stream().mapToInt(round -> round.last() - round.first() + 1).sum();
        assertTrue(writes > 100, "the writer should have got some work done, but only managed " + writes);

        try (TinyDb db = TinyDb.open(directory, CrashWriter.OPTIONS)) {
            for (Round round : rounds) {
                verify(db, round);
            }
        }
    }

    /** Runs the writer until it is killed and returns the last write it acknowledged. */
    private int runAndKill(int first, int millis) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process process = new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
                CrashWriter.class.getName(), directory.toString(), String.valueOf(first))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();

        AtomicInteger last = new AtomicInteger(first - 1);
        CountDownLatch ready = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            try (BufferedReader lines = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    if (line.equals("ready")) {
                        ready.countDown();
                    } else {
                        last.set(Integer.parseInt(line));
                    }
                }
            } catch (IOException e) {
                // The pipe breaks when the process dies; what was read so far counts.
            } finally {
                ready.countDown();
            }
        });
        reader.start();

        // Kill it while it writes, not while the JVM is still starting.
        assertTrue(ready.await(30, TimeUnit.SECONDS), "writer did not start");
        Thread.sleep(millis);
        process.destroyForcibly();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "writer did not die");
        reader.join();
        return last.get();
    }

    /**
     * Every acknowledged write must be visible. The write that was in flight
     * when the process died may or may not have made it, and so may the
     * deletion that belongs to it.
     */
    private static void verify(TinyDb db, Round round) throws IOException {
        int last = round.last();
        for (int i = round.first(); i <= last + 10; i++) {
            Optional<byte[]> stored = db.get(key(i));
            int deleter = i + 3;
            boolean deletedForSure = deleter % 5 == 0 && deleter <= last;
            boolean maybeDeleted = deleter % 5 == 0 && deleter == last + 1;

            if (i > last + 1) {
                assertTrue(stored.isEmpty(), "key " + i + " was never written");
            } else if (i == last + 1 || maybeDeleted) {
                if (stored.isPresent()) {
                    assertArrayEquals(value(i), stored.get(), "key " + i);
                }
            } else if (deletedForSure) {
                assertTrue(stored.isEmpty(), "key " + i + " was deleted");
            } else {
                assertArrayEquals(value(i), stored.orElse(null), "acknowledged key " + i + " is missing");
            }
        }
    }
}
