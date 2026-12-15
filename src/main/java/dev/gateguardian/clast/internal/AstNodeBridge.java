// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.NullNode;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Internal registration bridge connecting unexported decoder internals with package-private generated
 * {@code dev.gateguardian.clast.ast.NodeFactory} without reflection or exported factory types.
 *
 * <p>This class intentionally has no {@code static} initializer block so initializing {@link NullNode} and referencing
 * {@link AstNodeBridge} from concurrent threads cannot deadlock on class initialization locks.
 */
public final class AstNodeBridge {
    @FunctionalInterface
    public interface NodeCreator {
        AstNode create(NodeBuffer buffer, boolean retainRawAttributes);
    }

    @FunctionalInterface
    public interface KindClassifier {
        boolean isKnownKind(String kind);
    }

    private record Hooks(NodeCreator creator, KindClassifier classifier) {}

    private static volatile @Nullable Hooks hooks;

    private AstNodeBridge() {}

    public static synchronized void register(NodeCreator creator, KindClassifier classifier) {
        Objects.requireNonNull(creator, "creator");
        Objects.requireNonNull(classifier, "classifier");
        if (hooks != null) {
            throw new IllegalStateException("AstNodeBridge is already registered");
        }
        hooks = new Hooks(creator, classifier);
    }

    public static AstNode create(NodeBuffer buffer, boolean retainRawAttributes) {
        return ensureHooks().creator().create(buffer, retainRawAttributes);
    }

    public static boolean isKnownKind(String kind) {
        return ensureHooks().classifier().isKnownKind(kind);
    }

    private static Hooks ensureHooks() {
        Hooks h = hooks;
        if (h != null) {
            return h;
        }
        Objects.requireNonNull(NullNode.INSTANCE);
        h = hooks;
        if (h == null) {
            throw new IllegalStateException("AstNodeBridge was not initialized by NullNode");
        }
        return h;
    }
}
