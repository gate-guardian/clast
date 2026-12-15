// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Callback visitor for stack-safe iterative {@link AstNode#walk(AstWalker)} traversals with subtree pruning,
 * post-order exit hooks, and early termination.
 */
@FunctionalInterface
public interface AstWalker {
    /** Control flow directive returned by {@link #enter(AstNode)}. */
    enum Action {
        /** Visit child nodes and then invoke {@link #exit(AstNode)} in post-order. */
        CONTINUE,
        /** Prune this node's subtree and skip invoking {@link #exit(AstNode)} for it. */
        SKIP_CHILDREN,
        /** Terminate the entire traversal immediately without visiting further nodes or pending exit hooks. */
        STOP,
    }

    Action enter(AstNode node);

    /** Invoked after all descendants of {@code node} have been visited (only when {@link #enter} returned {@link Action#CONTINUE}). */
    default void exit(AstNode node) {}

    static AstWalker of(Function<AstNode, Action> onEnter, Consumer<AstNode> onExit) {
        Objects.requireNonNull(onEnter, "onEnter");
        Objects.requireNonNull(onExit, "onExit");
        return new AstWalker() {
            @Override
            public Action enter(AstNode node) {
                return onEnter.apply(node);
            }

            @Override
            public void exit(AstNode node) {
                onExit.accept(node);
            }
        };
    }
}
