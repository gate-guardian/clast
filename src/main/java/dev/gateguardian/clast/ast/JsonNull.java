// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

/** Sentinel representing an explicit JSON {@code null} inside {@code rawAttributes} maps and lists. */
public enum JsonNull {
    INSTANCE;

    @Override
    public String toString() {
        return "null";
    }
}
