// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import org.jspecify.annotations.Nullable;

/** Begin and end source locations spanning an AST node. */
public record SourceRange(
        @Nullable SourceLocation begin, @Nullable SourceLocation end) {}
