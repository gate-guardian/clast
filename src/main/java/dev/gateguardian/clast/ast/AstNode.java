// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.Nullable;

/**
 * Root sealed hierarchy for every Clang JSON AST node, with stack-safe traversal operations. All implementations
 * are immutable and safe to share across threads.
 */
public sealed interface AstNode
        permits DeclNode, StmtNode, ExprNode, TypeNode, AttrNode, CommentNode, NullNode, UnknownNode {
    /**
     * Parsed 64-bit single-dump AST node ID ({@code 0L} if absent, malformed, or overflowing 64 bits), derived from
     * Clang pointer addresses and therefore not stable across separate dumps or translation units.
     */
    long id();

    /** Clang AST node kind string (e.g. {@code "FunctionDecl"}, {@code "BinaryOperator"}). */
    String kind();

    /** Normalized source location (with sticky {@code file} inherited when applicable). */
    @Nullable
    SourceLocation loc();

    /** Source span of the node, if emitted by Clang. */
    @Nullable
    SourceRange range();

    boolean isImplicit();

    boolean isInvalid();

    /** Child AST nodes in declaration/lexical order. */
    List<AstNode> inner();

    /**
     * All structural AST children of this node in JSON document order, including separate child slots such as
     * {@link ExprNode.InitListExpr#arrayFiller()} (which precedes {@link #inner()}). Defaults to {@link #inner()}.
     */
    default List<AstNode> children() {
        return inner();
    }

    /** Returns a lazy depth-first pre-order stream over all descendants of this node (excluding this node). */
    default Stream<AstNode> descendants() {
        return dfsStream(this, false);
    }

    /** Returns a lazy depth-first pre-order stream over descendants of this node matching {@code type}. */
    default <T extends AstNode> Stream<T> descendants(Class<T> type) {
        Objects.requireNonNull(type, "type");
        return descendants().filter(type::isInstance).map(type::cast);
    }

    /** Returns a lazy depth-first pre-order stream starting with this node followed by its descendants. */
    default Stream<AstNode> selfAndDescendants() {
        return dfsStream(this, true);
    }

    /** Returns a lazy depth-first pre-order stream over this node and its descendants matching {@code type}. */
    default <T extends AstNode> Stream<T> selfAndDescendants(Class<T> type) {
        Objects.requireNonNull(type, "type");
        return selfAndDescendants().filter(type::isInstance).map(type::cast);
    }

    /** Performs an iterative pre-order/post-order walk over this subtree controlled by {@code walker}. */
    @SuppressWarnings("ReferenceEquality")
    default void walk(AstWalker walker) {
        Objects.requireNonNull(walker, "walker");
        if (this instanceof NullNode) {
            return;
        }
        final Object exitMarker = new Object();
        Deque<Object> stack = new ArrayDeque<>();
        stack.push(this);
        while (!stack.isEmpty()) {
            Object top = stack.pop();
            if (top == exitMarker) {
                walker.exit((AstNode) stack.pop());
            } else {
                AstNode node = (AstNode) top;
                switch (walker.enter(node)) {
                    case CONTINUE -> {
                        stack.push(node);
                        stack.push(exitMarker);
                        List<AstNode> children = node.children();
                        for (int i = children.size() - 1; i >= 0; i--) {
                            AstNode child = children.get(i);
                            if (!(child instanceof NullNode)) {
                                stack.push(child);
                            }
                        }
                    }
                    case SKIP_CHILDREN -> {}
                    case STOP -> {
                        return;
                    }
                }
            }
        }
    }

    private static Stream<AstNode> dfsStream(AstNode root, boolean includeRoot) {
        Spliterator<AstNode> spliterator =
                new Spliterators.AbstractSpliterator<>(Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL) {
                    private final Deque<AstNode> stack = new ArrayDeque<>();

                    {
                        if (includeRoot) {
                            if (!(root instanceof NullNode)) {
                                stack.push(root);
                            }
                        } else {
                            pushChildrenReversed(root);
                        }
                    }

                    @Override
                    public boolean tryAdvance(Consumer<? super AstNode> action) {
                        Objects.requireNonNull(action, "action");
                        if (stack.isEmpty()) {
                            return false;
                        }
                        AstNode current = stack.pop();
                        pushChildrenReversed(current);
                        action.accept(current);
                        return true;
                    }

                    @Override
                    public void forEachRemaining(Consumer<? super AstNode> action) {
                        Objects.requireNonNull(action, "action");
                        while (!stack.isEmpty()) {
                            AstNode current = stack.pop();
                            pushChildrenReversed(current);
                            action.accept(current);
                        }
                    }

                    private void pushChildrenReversed(AstNode node) {
                        List<AstNode> children = node.children();
                        for (int i = children.size() - 1; i >= 0; i--) {
                            AstNode child = children.get(i);
                            if (!(child instanceof NullNode)) {
                                stack.push(child);
                            }
                        }
                    }
                };
        return StreamSupport.stream(spliterator, false);
    }
}
