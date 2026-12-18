package io.github.farschidnia.tinydb;

import java.util.Arrays;
import java.util.Comparator;

/** Keys are compared byte by byte as unsigned values, like {@code memcmp}. */
final class Bytes {

    static final Comparator<byte[]> ORDER = Arrays::compareUnsigned;

    private Bytes() {
    }

    static int compare(byte[] a, byte[] b) {
        return Arrays.compareUnsigned(a, b);
    }
}
