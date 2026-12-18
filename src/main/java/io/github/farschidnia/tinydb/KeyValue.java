package io.github.farschidnia.tinydb;

import java.util.Arrays;
import java.util.HexFormat;

/** A key and its current value, as returned by {@link TinyDb#scan}. */
public record KeyValue(byte[] key, byte[] value) {

    public KeyValue {
        key = key.clone();
        value = value.clone();
    }

    @Override
    public byte[] key() {
        return key.clone();
    }

    @Override
    public byte[] value() {
        return value.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof KeyValue that && Arrays.equals(key, that.key) && Arrays.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(key) + Arrays.hashCode(value);
    }

    @Override
    public String toString() {
        HexFormat hex = HexFormat.of();
        return "KeyValue[key=" + hex.formatHex(key) + ", value=" + hex.formatHex(value) + "]";
    }
}
