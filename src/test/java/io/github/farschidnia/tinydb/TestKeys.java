package io.github.farschidnia.tinydb;

import java.nio.charset.StandardCharsets;

final class TestKeys {

    private TestKeys() {
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** Zero padded so that numeric and byte order agree. */
    static byte[] key(int i) {
        return bytes(String.format("key-%08d", i));
    }

    static byte[] value(int i) {
        return bytes("value-" + i);
    }
}
