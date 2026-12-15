// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.NodeRef;
import dev.gateguardian.clast.ast.NullNode;
import dev.gateguardian.clast.ast.StmtNode;
import dev.gateguardian.clast.ast.StorageClass;
import dev.gateguardian.clast.internal.Long2ObjectMap;
import dev.gateguardian.clast.internal.LongHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.Nullable;

/**
 * Immutable, thread-safe on-demand index over an {@link AstNode} subtree (or full
 * {@link DeclNode.TranslationUnitDecl}), providing $O(1)$
 * zero-boxing ID lookup (preferring the richest definition when Clang emits multiple stubs for the same ID),
 * reference-identity parent links, {@link NodeRef} resolution, {@code previousDecl} redeclaration chain queries
 * ({@link #redeclarationsOf}, {@link #firstDeclarationOf}, {@link #definitionOf}), and readable C/C++ display path
 * formatting.
 */
public final class AstIndex {
    private static final int RICHNESS_DEFINITION = 1_000_000;
    private static final int RICHNESS_VAR_INIT = 100_000;
    private static final int RICHNESS_PER_CHILD = 4;
    private static final int RICHNESS_HAS_LOC = 2;
    private static final int RICHNESS_HAS_RANGE = 1;

    private record NodeScanResult(
            Long2ObjectMap<AstNode> idIndex,
            @Nullable Long2ObjectMap<List<AstNode>> duplicateOccurrences,
            IdentityHashMap<AstNode, AstNode> parentIndex,
            List<DeclNode> redeclared) {}

    private record ChainIndexes(
            Long2ObjectMap<AstNode> firstDeclIndex,
            Long2ObjectMap<AstNode> definitionDeclIndex,
            Long2ObjectMap<List<DeclNode>> redeclChains) {}

    private final AstNode root;
    private final Long2ObjectMap<AstNode> idIndex;
    private final @Nullable Long2ObjectMap<List<AstNode>> duplicateOccurrences;
    private final IdentityHashMap<AstNode, AstNode> parentIndex;
    private final @Nullable Long2ObjectMap<AstNode> firstDeclIndex;
    private final @Nullable Long2ObjectMap<AstNode> definitionDeclIndex;
    private final @Nullable Long2ObjectMap<List<DeclNode>> redeclChains;

    private AstIndex(
            AstNode root,
            Long2ObjectMap<AstNode> idIndex,
            @Nullable Long2ObjectMap<List<AstNode>> duplicateOccurrences,
            IdentityHashMap<AstNode, AstNode> parentIndex,
            @Nullable Long2ObjectMap<AstNode> firstDeclIndex,
            @Nullable Long2ObjectMap<AstNode> definitionDeclIndex,
            @Nullable Long2ObjectMap<List<DeclNode>> redeclChains) {
        this.root = root;
        this.idIndex = idIndex;
        this.duplicateOccurrences = duplicateOccurrences;
        this.parentIndex = parentIndex;
        this.firstDeclIndex = firstDeclIndex;
        this.definitionDeclIndex = definitionDeclIndex;
        this.redeclChains = redeclChains;
    }

    public static AstIndex of(AstNode root) {
        Objects.requireNonNull(root, "root");
        NodeScanResult scan = scanNodes(root);
        if (scan.redeclared().isEmpty()) {
            return new AstIndex(
                    root, scan.idIndex(), scan.duplicateOccurrences(), scan.parentIndex(), null, null, null);
        }
        List<List<DeclNode>> chains = buildRedeclChains(scan.redeclared(), scan.idIndex());
        ChainIndexes chainIdx = buildChainIndexes(chains, scan.parentIndex());
        return new AstIndex(
                root,
                scan.idIndex(),
                scan.duplicateOccurrences(),
                scan.parentIndex(),
                chainIdx.firstDeclIndex(),
                chainIdx.definitionDeclIndex(),
                chainIdx.redeclChains());
    }

    private static NodeScanResult scanNodes(AstNode root) {
        int estimatedNodeCount = Math.min(1 << 18, Math.max(64, root.children().size() * 16));
        Long2ObjectMap<AstNode> idIndex = new Long2ObjectMap<>(estimatedNodeCount);
        IdentityHashMap<AstNode, AstNode> parentIndex = new IdentityHashMap<>(estimatedNodeCount);
        List<DeclNode> redeclared = new ArrayList<>();
        Long2ObjectMap<List<AstNode>> duplicateOccurrences = null;

        Deque<AstNode> stack = new ArrayDeque<>();
        if (!(root instanceof NullNode)) {
            stack.push(root);
        }
        while (!stack.isEmpty()) {
            AstNode node = stack.pop();
            long id = node.id();
            if (id != 0L) {
                AstNode existing = idIndex.putIfAbsent(id, node);
                if (existing != null) {
                    if (duplicateOccurrences == null) {
                        duplicateOccurrences = new Long2ObjectMap<>(16);
                    }
                    List<AstNode> occurrences = duplicateOccurrences.get(id);
                    if (occurrences == null) {
                        occurrences = new ArrayList<>(4);
                        occurrences.add(existing);
                        duplicateOccurrences.put(id, occurrences);
                    }
                    occurrences.add(node);
                    if (nodeRichness(node, parentIndex) > nodeRichness(existing, parentIndex)) {
                        idIndex.put(id, node);
                    }
                }
            }
            if (node instanceof DeclNode decl && id != 0L && decl.previousDeclId() != 0L) {
                redeclared.add(decl);
            }
            List<AstNode> children = node.children();
            for (int i = children.size() - 1; i >= 0; i--) {
                AstNode child = children.get(i);
                if (child instanceof NullNode) {
                    continue;
                }
                parentIndex.put(child, node);
                stack.push(child);
            }
        }

        if (duplicateOccurrences != null) {
            duplicateOccurrences.replaceAll(List::copyOf);
        }
        return new NodeScanResult(idIndex, duplicateOccurrences, parentIndex, redeclared);
    }

    private static List<List<DeclNode>> buildRedeclChains(List<DeclNode> redeclared, Long2ObjectMap<AstNode> idIndex) {
        int redeclCount = redeclared.size();
        Long2ObjectMap<List<DeclNode>> nextByPrevId = new Long2ObjectMap<>(Math.max(16, redeclCount * 2));
        LongHashSet registeredRedeclIds = new LongHashSet(Math.max(16, redeclCount * 2));
        long[] prevIdsOrder = new long[redeclCount];
        int prevIdsCount = 0;
        for (DeclNode rawDecl : redeclared) {
            AstNode rep = idIndex.get(rawDecl.id());
            DeclNode chosen = rep instanceof DeclNode d ? d : rawDecl;
            if (registeredRedeclIds.add(chosen.id())) {
                long prevId = rawDecl.previousDeclId();
                List<DeclNode> list = nextByPrevId.get(prevId);
                if (list == null) {
                    list = new ArrayList<>(2);
                    nextByPrevId.put(prevId, list);
                    prevIdsOrder[prevIdsCount++] = prevId;
                }
                list.add(chosen);
            }
        }

        List<List<DeclNode>> chains = new ArrayList<>();
        LongHashSet visitedChainIds = new LongHashSet(Math.max(16, redeclCount * 2));
        for (int i = 0; i < prevIdsCount; i++) {
            long prevId = prevIdsOrder[i];
            AstNode headNode = idIndex.get(prevId);
            boolean isRoot = !(headNode instanceof DeclNode headDecl) || headDecl.previousDeclId() == 0L;
            if (isRoot) {
                List<DeclNode> chain =
                        collectChain(prevId, headNode instanceof DeclNode h ? h : null, nextByPrevId, visitedChainIds);
                if (!chain.isEmpty()) {
                    chains.add(chain);
                }
            }
        }
        for (DeclNode rawDecl : redeclared) {
            if (!visitedChainIds.contains(rawDecl.id())) {
                AstNode rep = idIndex.get(rawDecl.id());
                DeclNode chosen = rep instanceof DeclNode d ? d : rawDecl;
                List<DeclNode> chain = collectChain(chosen.id(), chosen, nextByPrevId, visitedChainIds);
                if (!chain.isEmpty()) {
                    chains.add(chain);
                }
            }
        }
        return chains;
    }

    private static ChainIndexes buildChainIndexes(
            List<List<DeclNode>> chains, IdentityHashMap<AstNode, AstNode> parentIndex) {
        int chainTableCap = Math.max(16, chains.size() * 4);
        Long2ObjectMap<AstNode> firstDeclIndex = new Long2ObjectMap<>(chainTableCap);
        Long2ObjectMap<AstNode> definitionDeclIndex = new Long2ObjectMap<>(chainTableCap);
        Long2ObjectMap<List<DeclNode>> finalChains = new Long2ObjectMap<>(chainTableCap);
        for (List<DeclNode> chain : chains) {
            DeclNode first = chain.getFirst();
            DeclNode definition = pickDefinition(chain, parentIndex);
            List<DeclNode> frozen = List.copyOf(chain);
            for (DeclNode member : frozen) {
                long memberId = member.id();
                firstDeclIndex.put(memberId, first);
                if (definition != null) {
                    definitionDeclIndex.put(memberId, definition);
                }
                finalChains.put(memberId, frozen);
            }
        }
        return new ChainIndexes(firstDeclIndex, definitionDeclIndex, finalChains);
    }

    private static List<DeclNode> collectChain(
            long startId,
            @Nullable DeclNode headDecl,
            Long2ObjectMap<List<DeclNode>> nextByPrevId,
            LongHashSet visited) {
        List<DeclNode> chain = new ArrayList<>(2);
        if (headDecl != null && visited.add(headDecl.id())) {
            chain.add(headDecl);
        }
        long[] queue = new long[4];
        int head = 0;
        int tail = 0;
        queue[tail++] = startId;
        while (head < tail) {
            long prevId = queue[head++];
            List<DeclNode> nexts = nextByPrevId.get(prevId);
            if (nexts == null) {
                continue;
            }
            for (DeclNode next : nexts) {
                long nextId = next.id();
                if (visited.add(nextId)) {
                    chain.add(next);
                    if (tail == queue.length) {
                        queue = Arrays.copyOf(queue, queue.length << 1);
                    }
                    queue[tail++] = nextId;
                }
            }
        }
        return chain;
    }

    private static int nodeRichness(AstNode node, IdentityHashMap<AstNode, AstNode> parentIndex) {
        boolean isDef = node instanceof DeclNode d && isDefinition(d, parentIndex);
        return nodeRichness(node, isDef);
    }

    private static int nodeRichness(AstNode node, boolean isDef) {
        int score = 0;
        if (isDef && node instanceof DeclNode d) {
            score = RICHNESS_DEFINITION;
            DeclNode target = d instanceof DeclNode.RedeclarableTemplateDecl tmpl ? templatedDeclOf(tmpl) : d;
            if (target instanceof DeclNode.VarDecl var && var.initStyle() != null) {
                score += RICHNESS_VAR_INIT;
            }
        }
        score += node.children().size() * RICHNESS_PER_CHILD;
        if (node.loc() != null) {
            score += RICHNESS_HAS_LOC;
        }
        if (node.range() != null) {
            score += RICHNESS_HAS_RANGE;
        }
        return score;
    }

    private static @Nullable AstNode lexicalEnclosingScope(
            AstNode node, IdentityHashMap<AstNode, AstNode> parentIndex) {
        AstNode parent = parentIndex.get(node);
        while (parent instanceof DeclNode.RedeclarableTemplateDecl) {
            parent = parentIndex.get(parent);
        }
        return parent;
    }

    private static boolean isDefinition(DeclNode d, IdentityHashMap<AstNode, AstNode> parentIndex) {
        return switch (d) {
            case DeclNode.TypeAliasTemplateDecl ignored -> true;
            case DeclNode.RedeclarableTemplateDecl tmpl -> {
                DeclNode templated = templatedDeclOf(tmpl);
                yield templated != null && isDefinitionInScope(templated, lexicalEnclosingScope(tmpl, parentIndex));
            }
            default -> isDefinitionInScope(d, lexicalEnclosingScope(d, parentIndex));
        };
    }

    private static boolean isDefinitionInScope(DeclNode d, @Nullable AstNode enclosingScope) {
        return switch (d) {
            case DeclNode.RecordDecl rec -> rec.completeDefinition();
            case DeclNode.EnumDecl en -> hasEnumConstants(en);
            case DeclNode.FunctionDecl fn ->
                hasFunctionBody(fn) || fn.explicitlyDefaulted() != null || fn.isExplicitlyDeleted();
            case DeclNode.VarDecl var -> isVarDefinition(var, enclosingScope);
            default -> false;
        };
    }

    private static boolean isVarDefinition(DeclNode.VarDecl var, @Nullable AstNode enclosingScope) {
        if (var instanceof DeclNode.ParmVarDecl || var instanceof DeclNode.ImplicitParamDecl) {
            return false;
        }
        if (enclosingScope instanceof DeclNode.RecordDecl) {
            return var.isConstexpr() || var.isInline();
        }
        if (enclosingScope instanceof DeclNode.LinkageSpecDecl linkage && !linkage.hasBraces()) {
            // Single-declaration extern "C" int foo; omits storageClass="extern" in Clang JSON;
            // only explicit initializers turn it into a definition.
            return var.initStyle() != null;
        }
        return var.initStyle() != null || var.storageClass() != StorageClass.EXTERN;
    }

    private static @Nullable DeclNode templatedDeclOf(DeclNode.RedeclarableTemplateDecl tmpl) {
        return switch (tmpl) {
            case DeclNode.ClassTemplateDecl cls -> {
                for (AstNode child : cls.inner()) {
                    if (child instanceof DeclNode.CXXRecordDecl rec
                            && !(child instanceof DeclNode.ClassTemplateSpecializationDecl)) {
                        yield rec;
                    }
                }
                yield null;
            }
            case DeclNode.FunctionTemplateDecl fn -> {
                for (AstNode child : fn.inner()) {
                    if (child instanceof DeclNode.FunctionDecl f && f.templateInstantiationPatternId() == 0L) {
                        yield f;
                    }
                }
                yield null;
            }
            case DeclNode.VarTemplateDecl var -> {
                for (AstNode child : var.inner()) {
                    if (child instanceof DeclNode.VarDecl v
                            && !(child instanceof DeclNode.VarTemplateSpecializationDecl)) {
                        yield v;
                    }
                }
                yield null;
            }
            case DeclNode.TypeAliasTemplateDecl alias -> {
                for (AstNode child : alias.inner()) {
                    if (child instanceof DeclNode.TypeAliasDecl td) {
                        yield td;
                    }
                }
                yield null;
            }
        };
    }

    private static @Nullable DeclNode pickDefinition(
            List<DeclNode> chain, IdentityHashMap<AstNode, AstNode> parentIndex) {
        DeclNode best = null;
        int bestScore = -1;
        for (DeclNode d : chain) {
            if (!isDefinition(d, parentIndex)) {
                continue;
            }
            int score = nodeRichness(d, true);
            if (score >= bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }

    private static boolean hasEnumConstants(DeclNode.EnumDecl en) {
        for (AstNode child : en.inner()) {
            if (child instanceof DeclNode.EnumConstantDecl) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasFunctionBody(DeclNode.FunctionDecl fn) {
        for (AstNode child : fn.inner()) {
            if (child instanceof StmtNode) {
                return true;
            }
        }
        return false;
    }

    public AstNode root() {
        return root;
    }

    public Optional<AstNode> findById(long id) {
        return id == 0L ? Optional.empty() : Optional.ofNullable(idIndex.get(id));
    }

    /** Returns every AST node occurrence sharing {@code id} in document pre-order. */
    public List<AstNode> findAllById(long id) {
        if (id == 0L) {
            return List.of();
        }
        if (duplicateOccurrences != null) {
            List<AstNode> multi = duplicateOccurrences.get(id);
            if (multi != null) {
                return multi;
            }
        }
        AstNode single = idIndex.get(id);
        return single != null ? List.of(single) : List.of();
    }

    public <T extends AstNode> Optional<T> findById(long id, Class<T> type) {
        Objects.requireNonNull(type, "type");
        return findById(id).filter(type::isInstance).map(type::cast);
    }

    public Optional<AstNode> resolve(@Nullable NodeRef ref) {
        return ref == null ? Optional.empty() : findById(ref.id());
    }

    public <T extends AstNode> Optional<T> resolve(@Nullable NodeRef ref, Class<T> type) {
        Objects.requireNonNull(type, "type");
        return ref == null ? Optional.empty() : findById(ref.id(), type);
    }

    public Optional<AstNode> parentOf(AstNode node) {
        Objects.requireNonNull(node, "node");
        return Optional.ofNullable(parentIndex.get(node));
    }

    /** Returns a lazy stream of ancestors of {@code node}, ordered from immediate parent up to {@link #root()}. */
    public Stream<AstNode> ancestorsOf(AstNode node) {
        Objects.requireNonNull(node, "node");
        Iterator<AstNode> it = new Iterator<>() {
            private @Nullable AstNode cur = parentIndex.get(node);

            @Override
            public boolean hasNext() {
                return cur != null;
            }

            @Override
            public AstNode next() {
                AstNode next = cur;
                if (next == null) {
                    throw new NoSuchElementException();
                }
                cur = parentIndex.get(next);
                return next;
            }
        };
        return StreamSupport.stream(
                Spliterators.spliteratorUnknownSize(it, Spliterator.ORDERED | Spliterator.NONNULL), false);
    }

    /**
     * Returns the earliest visible declaration in {@code decl}'s redeclaration chain within this index (or the
     * single richest same-ID representative when {@code decl} has repeated stubs for one ID without a
     * {@code previousDecl} chain), falling back to {@code decl} itself.
     *
     * <p>When earlier forward declarations were filtered out (e.g. via {@link AstParser.Builder#includeFile}),
     * callers can test {@code first.previousDeclId() == 0L} to distinguish an intact chain root from a pruned head.
     */
    @SuppressWarnings("unchecked")
    public <T extends DeclNode> T firstDeclarationOf(T decl) {
        Objects.requireNonNull(decl, "decl");
        long id = decl.id();
        if (id != 0L) {
            if (firstDeclIndex != null) {
                AstNode first = firstDeclIndex.get(id);
                if (decl.getClass().isInstance(first)) {
                    return (T) first;
                }
            }
            AstNode rep = idIndex.get(id);
            if (decl.getClass().isInstance(rep)) {
                return (T) rep;
            }
        }
        return decl;
    }

    /**
     * Returns the defining declaration in {@code decl}'s redeclaration chain (or richest same-ID definition when Clang
     * emits repeated stubs for one ID), or {@link Optional#empty()} if only forward declarations exist or the JSON
     * lacks sufficient evidence (for example, empty {@code enum} definitions without enumerators, or isolated subtrees
     * missing enclosing {@link DeclNode.RecordDecl}/{@link DeclNode.LinkageSpecDecl} context).
     */
    @SuppressWarnings({"unchecked", "ReferenceEquality"})
    public <T extends DeclNode> Optional<T> definitionOf(T decl) {
        Objects.requireNonNull(decl, "decl");
        long id = decl.id();
        if (id != 0L) {
            if (definitionDeclIndex != null) {
                AstNode def = definitionDeclIndex.get(id);
                if (decl.getClass().isInstance(def)) {
                    return Optional.of((T) def);
                }
            }
            AstNode rep = idIndex.get(id);
            if (rep instanceof DeclNode repDecl && decl.getClass().isInstance(repDecl)) {
                if (isDefinition(repDecl, parentIndex)) {
                    return Optional.of((T) repDecl);
                }
                if (repDecl == decl) {
                    return Optional.empty();
                }
            }
        }
        return isDefinition(decl, parentIndex) ? Optional.of(decl) : Optional.empty();
    }

    /**
     * Returns the ordered redeclaration chain visible in this index for {@code decl}, or the normalized single-element
     * representative list when no {@code previousDecl} chain exists.
     */
    public List<DeclNode> redeclarationsOf(DeclNode decl) {
        Objects.requireNonNull(decl, "decl");
        long id = decl.id();
        if (id != 0L) {
            if (redeclChains != null) {
                List<DeclNode> chain = redeclChains.get(id);
                if (chain != null) {
                    return chain;
                }
            }
            AstNode rep = idIndex.get(id);
            if (rep instanceof DeclNode repDecl) {
                return List.of(repDecl);
            }
        }
        return List.of(decl);
    }

    /**
     * Returns a human-readable lexical/declaration-context display path (e.g. {@code demo::Box::run}).
     *
     * <p>This helper omits template arguments and function parameter signatures, and walks enclosing C scopes (including
     * unscoped C enums), so it is not a unique symbol identifier across overloads or template specializations. For
     * same-dump identity, use non-zero {@link AstNode#id()} or {@link #firstDeclarationOf(DeclNode)} (noting that raw
     * Clang pointer IDs are only valid within a single JSON dump).
     */
    public String qualifiedNameOf(DeclNode node) {
        Objects.requireNonNull(node, "node");
        String selfName = node.name();
        if (selfName == null || selfName.isEmpty()) {
            return "";
        }
        Deque<String> parts = new ArrayDeque<>();
        Set<AstNode> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        AstNode cur = node;
        while (cur != null && visited.add(cur)) {
            if (cur instanceof DeclNode d) {
                String name = d.name();
                if (name != null && !name.isEmpty()) {
                    if (d instanceof DeclNode.RedeclarableTemplateDecl
                            && !parts.isEmpty()
                            && name.equals(parts.peekFirst())) {
                        // Skip redundant wrapper name matching its inner templated declaration.
                    } else {
                        parts.addFirst(name);
                    }
                }
                long semParentId = d.parentDeclContextId();
                AstNode semParent = semParentId != 0L ? idIndex.get(semParentId) : null;
                cur = semParent != null ? semParent : parentIndex.get(cur);
            } else {
                cur = parentIndex.get(cur);
            }
        }
        return String.join("::", parts);
    }
}
