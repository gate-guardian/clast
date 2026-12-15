// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import dev.gateguardian.clast.ast.AstNode;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.Nullable;

/** Lazy {@link Stream} spliterator over {@link AstDecoder} top-level declarations. */
public final class AstStream extends Spliterators.AbstractSpliterator<AstNode> implements AutoCloseable {
    private final AstDecoder decoder;
    private boolean closed;

    private AstStream(AstDecoder decoder) {
        super(Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL);
        this.decoder = decoder;
    }

    @Override
    public @Nullable Spliterator<AstNode> trySplit() {
        return null;
    }

    public static Stream<AstNode> open(AstDecoder decoder) {
        AstStream spliterator = new AstStream(decoder);
        return StreamSupport.stream(spliterator, false).onClose(spliterator::close);
    }

    @Override
    public boolean tryAdvance(Consumer<? super AstNode> action) {
        Objects.requireNonNull(action, "action");
        if (closed) {
            return false;
        }
        AstNode next;
        try {
            next = decoder.nextTopLevel();
        } catch (Throwable t) {
            try {
                close();
            } catch (Throwable closeErr) {
                t.addSuppressed(closeErr);
            }
            throw t;
        }
        if (next == null) {
            close();
            return false;
        }
        action.accept(next);
        return true;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        decoder.close();
    }
}
