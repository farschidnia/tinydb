package io.github.farschidnia.tinydb;

import java.io.IOException;
import java.nio.file.Path;

/** A file of the store failed its checksum or does not have the expected layout. */
public final class CorruptionException extends IOException {

    private static final long serialVersionUID = 1L;

    CorruptionException(Path file, String problem) {
        super(file.getFileName() + ": " + problem);
    }
}
