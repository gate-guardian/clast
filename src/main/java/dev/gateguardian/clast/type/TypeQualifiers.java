// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.type;

/** CVR + atomic qualifiers attached to a C base type or pointer indirection. */
public record TypeQualifiers(boolean isConst, boolean isVolatile, boolean isRestrict, boolean isAtomic) {
    static final int BIT_CONST = 1;
    static final int BIT_VOLATILE = 2;
    static final int BIT_RESTRICT = 4;
    static final int BIT_ATOMIC = 8;

    private static final TypeQualifiers[] CACHE = new TypeQualifiers[16];
    private static final String[] FORMATTED = new String[16];

    static {
        for (int mask = 0; mask < 16; mask++) {
            TypeQualifiers tq = new TypeQualifiers(
                    (mask & BIT_CONST) != 0,
                    (mask & BIT_VOLATILE) != 0,
                    (mask & BIT_RESTRICT) != 0,
                    (mask & BIT_ATOMIC) != 0);
            CACHE[mask] = tq;
            FORMATTED[mask] = buildFormatted(tq);
        }
    }

    public static final TypeQualifiers NONE = CACHE[0];
    public static final TypeQualifiers CONST = CACHE[BIT_CONST];

    static TypeQualifiers ofMask(int mask) {
        return CACHE[mask & 0xF];
    }

    int mask() {
        return (isConst ? BIT_CONST : 0)
                | (isVolatile ? BIT_VOLATILE : 0)
                | (isRestrict ? BIT_RESTRICT : 0)
                | (isAtomic ? BIT_ATOMIC : 0);
    }

    String formatTokens() {
        return FORMATTED[mask()];
    }

    private static String buildFormatted(TypeQualifiers tq) {
        StringBuilder sb = new StringBuilder();
        if (tq.isConst) appendToken(sb, "const");
        if (tq.isVolatile) appendToken(sb, "volatile");
        if (tq.isRestrict) appendToken(sb, "restrict");
        if (tq.isAtomic) appendToken(sb, "_Atomic");
        return sb.toString();
    }

    private static void appendToken(StringBuilder sb, String token) {
        if (!sb.isEmpty()) {
            sb.append(' ');
        }
        sb.append(token);
    }
}
