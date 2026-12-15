// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;

/**
 * Zero-allocation parser for Clang {@code "0x..."} hexadecimal node IDs into 64-bit unsigned {@code long}, supporting
 * direct reads from Jackson's character buffer.
 */
final class HexIdParser {
    private HexIdParser() {}

    static long parse(JsonParser parser) {
        char[] chars = parser.getStringCharacters();
        return chars == null
                ? parse(parser.getString())
                : parse(chars, parser.getStringOffset(), parser.getStringLength());
    }

    static long parse(char[] chars, int offset, int length) {
        if (offset < 0 || length <= 2 || offset + length > chars.length) {
            return 0L;
        }
        if (chars[offset] != '0' || (chars[offset + 1] != 'x' && chars[offset + 1] != 'X')) {
            return 0L;
        }
        long acc = 0L;
        int end = offset + length;
        for (int i = offset + 2; i < end; i++) {
            int digit = hexDigit(chars[i]);
            if (digit < 0 || (acc >>> 60) != 0L) {
                return 0L;
            }
            acc = (acc << 4) | digit;
        }
        return acc;
    }

    static long parse(@Nullable String raw) {
        if (raw == null) {
            return 0L;
        }
        int len = raw.length();
        if (len <= 2 || raw.charAt(0) != '0' || (raw.charAt(1) != 'x' && raw.charAt(1) != 'X')) {
            return 0L;
        }
        long acc = 0L;
        for (int i = 2; i < len; i++) {
            int digit = hexDigit(raw.charAt(i));
            if (digit < 0 || (acc >>> 60) != 0L) {
                return 0L;
            }
            acc = (acc << 4) | digit;
        }
        return acc;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        return -1;
    }
}
