package io.github.farschidnia.tinydb;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * An interactive prompt for a store, with keys and values as UTF-8 text.
 *
 * <pre>
 * java -jar tinydb.jar data/
 * </pre>
 */
public final class Shell {

    private static final String HELP = """
            put <key> <value>     store a value (the value may contain spaces)
            get <key>             print the value of a key
            del <key>             delete a key
            scan [from] [to]      list keys in [from, to)
            flush                 write the memory table to disk
            compact               merge all tables into one
            stats                 show how the store is laid out
            help                  show this help
            quit                  close the store and leave""";

    private Shell() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("usage: java -jar tinydb.jar <directory>");
            System.exit(2);
        }

        PrintStream out = System.out;
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));

        try (TinyDb db = TinyDb.open(Path.of(args[0]))) {
            out.println("tinydb at " + Path.of(args[0]).toAbsolutePath() + ". Type help for commands.");
            while (true) {
                out.print("> ");
                out.flush();
                String line = in.readLine();
                if (line == null || line.strip().equals("quit")) {
                    break;
                }
                try {
                    run(db, line.strip(), out);
                } catch (IOException e) {
                    out.println("error: " + e.getMessage());
                }
            }
        }
    }

    private static void run(TinyDb db, String line, PrintStream out) throws IOException {
        if (line.isEmpty()) {
            return;
        }
        String[] words = line.split("\\s+", 3);
        String command = words[0];

        switch (command) {
            case "put" -> {
                if (words.length < 3) {
                    out.println("usage: put <key> <value>");
                    return;
                }
                db.put(utf8(words[1]), utf8(words[2]));
                out.println("ok");
            }
            case "get" -> {
                if (words.length != 2) {
                    out.println("usage: get <key>");
                    return;
                }
                Optional<byte[]> value = db.get(utf8(words[1]));
                out.println(value.map(Shell::text).orElse("(not found)"));
            }
            case "del" -> {
                if (words.length != 2) {
                    out.println("usage: del <key>");
                    return;
                }
                db.delete(utf8(words[1]));
                out.println("ok");
            }
            case "scan" -> {
                String[] bounds = line.split("\\s+");
                if (bounds.length > 3) {
                    out.println("usage: scan [from] [to]");
                    return;
                }
                byte[] from = bounds.length > 1 ? utf8(bounds[1]) : null;
                byte[] to = bounds.length > 2 ? utf8(bounds[2]) : null;
                List<KeyValue> entries = db.scan(from, to);
                entries.forEach(kv -> out.println(text(kv.key()) + " = " + text(kv.value())));
                out.println("(" + count(entries.size(), "entry", "entries") + ")");
            }
            case "flush" -> {
                db.flush();
                out.println("ok");
            }
            case "compact" -> {
                db.compact();
                out.println("ok");
            }
            case "stats" -> {
                TinyDb.Stats stats = db.stats();
                out.printf("tables:   %s, %s, %d bytes%n", count(stats.tables(), "table", "tables"),
                        count(stats.tableEntries(), "entry", "entries"), stats.tableBytes());
                out.printf("memtable: %s, about %d bytes%n", count(stats.memtableEntries(), "entry", "entries"),
                        stats.memtableBytes());
            }
            case "help" -> out.println(HELP);
            default -> out.println("unknown command \"" + command + "\", type help");
        }
    }

    private static String count(long n, String one, String many) {
        return n + " " + (n == 1 ? one : many);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
