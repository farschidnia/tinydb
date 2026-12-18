# tinydb

A small, persistent key-value store in plain Java, built the way LevelDB and RocksDB are: as a log-structured merge tree. About 1,500 lines including comments, no dependencies.

```java
try (TinyDb db = TinyDb.open(Path.of("data"))) {
    db.put(key, value);
    Optional<byte[]> stored = db.get(key);
    List<KeyValue> range = db.scan(from, to);
    db.delete(key);
}
```

It survives `kill -9`. A test proves it on every build.

## How it works

```
put / delete --> write-ahead log   append + fsync, then acknowledge
             \-> memtable          sorted, in memory
                    |  full
                    v
                 SSTable           sorted, immutable file + index + Bloom filter
                    |  too many
                    v
                 compaction        merge all tables into one, drop deleted keys
```

- **Write-ahead log** ([`WriteAheadLog`](src/main/java/io/github/farschidnia/tinydb/WriteAheadLog.java)): every write is appended with a CRC32 and synced before `put` returns. After a crash the log is replayed; a record that was only half written fails its checksum, and the log is cut back to the last intact record.
- **Memtable** ([`MemTable`](src/main/java/io/github/farschidnia/tinydb/MemTable.java)): a skip list of the newest writes. Deletions are stored as tombstones, because an older value of the key may still sit in a table on disk.
- **SSTables** ([`SSTable`](src/main/java/io/github/farschidnia/tinydb/SSTable.java)): when the memtable is full it is written out as a sorted file with a sparse index and a Bloom filter. Both stay in memory, so a lookup reads at most one small block from disk, and nothing at all for most keys that are not there. Every table carries a checksum that is verified when it is opened.
- **Bloom filters** ([`BloomFilter`](src/main/java/io/github/farschidnia/tinydb/BloomFilter.java)): 10 bits per key give about 1% false positives. The k bit positions come from a single 64-bit hash.
- **Compaction**: once enough tables pile up, they are merged into one with a k-way merge ([`MergingIterator`](src/main/java/io/github/farschidnia/tinydb/MergingIterator.java)). The newest version of each key wins. Since nothing is older than the merged tables, tombstones can be dropped for good.
- **Manifest** ([`Manifest`](src/main/java/io/github/farschidnia/tinydb/Manifest.java)): a small file that names the live tables and the current log. It is replaced atomically (write, fsync, rename, fsync the directory). Files it does not name are leftovers of an interrupted flush or compaction and are deleted on open.

The order of the steps in a flush is what makes every crash recoverable: the new table and the new log exist on disk before the manifest names them, and the old log is deleted only after that.

## The crash test

[`CrashTest`](src/test/java/io/github/farschidnia/tinydb/CrashTest.java) starts a second JVM that writes and deletes keys as fast as it can, printing each key only after the write has returned. At a random moment the test kills it with `SIGKILL`, eight times in a row on the same directory, and then checks:

- every acknowledged write is there, with the right value,
- every acknowledged deletion is gone,
- nothing that was never written shows up.

The memtable in that test is tiny, so the writer is often killed in the middle of a flush or a compaction. When the log replay is removed on purpose, the test fails at once.

## Try it

Needs Java 17 and Maven.

```sh
mvn package
java -jar target/tinydb-1.0.0.jar data
```

```
> put name Ada Lovelace
ok
> get name
Ada Lovelace
> scan
name = Ada Lovelace
(1 entry)
> stats
tables:   0 tables, 0 entries, 0 bytes
memtable: 1 entry, about 48 bytes
```

## Tests

```sh
mvn test
```

30 tests: the file formats and their corruption checks, a randomized run of 20,000 operations against a `TreeMap`, concurrent readers and writers, and the crash test.

## Limits

tinydb is meant to be read and understood, not to replace RocksDB.

- Compaction merges all tables at once and blocks writes while it runs.
- `scan` returns a list, so very large ranges have to fit in memory.
- Tables are checked against their checksum in full when the store opens.
- `syncWrites` (on by default) protects against power loss; without it, a process crash still loses nothing, but an operating system crash can lose the latest writes.
