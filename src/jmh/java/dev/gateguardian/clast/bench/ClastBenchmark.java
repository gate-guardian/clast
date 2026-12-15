// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.bench;

import dev.gateguardian.clast.AstIndex;
import dev.gateguardian.clast.AstParser;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.ExprNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@State(Scope.Benchmark)
public class ClastBenchmark {
    private static final int CHUNK_REPEAT_COUNT = 56;
    private static final String PRIMARY_SNAPSHOT_FILE = "/tmp/clast_full_cpp20.cpp";
    private static final Pattern HEX_ID_PROPERTY_PATTERN = Pattern.compile(
            "(\"(?:id|previousDecl|parentDeclContextId|TemplateInstantiationPattern|temp|labelDeclId|targetLabelDeclId|declId|referencedMemberDecl|typeAliasDeclId)\"\\s*:\\s*\"0x)([0-9a-fA-F]+)(\")");

    private Path tempDir;
    private Path smallPath;
    private Path largePath;
    private AstParser filteredParser;
    private AstParser highPruneParser;
    private DeclNode.TranslationUnitDecl largeRoot;

    @Setup(Level.Trial)
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("clast-jmh-");
        String snapshotJson;
        Path snapshotFile = Path.of("src/test/resources/snapshots/clang-22/full_cpp20.json");
        if (Files.isRegularFile(snapshotFile)) {
            snapshotJson = Files.readString(snapshotFile, StandardCharsets.UTF_8);
        } else {
            try (InputStream in = ClastBenchmark.class.getResourceAsStream("/snapshots/clang-22/full_cpp20.json")) {
                if (in == null) {
                    throw new IllegalStateException("Missing /snapshots/clang-22/full_cpp20.json");
                }
                snapshotJson = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        smallPath = tempDir.resolve("small.json");
        Files.writeString(smallPath, snapshotJson, StandardCharsets.UTF_8);

        largePath = tempDir.resolve("large.json");
        writeLargeAst(snapshotJson, largePath);

        filteredParser = AstParser.builder()
                .includeDirectory(Path.of("/proj/include"))
                .skipImplicit()
                .build();
        highPruneParser = AstParser.builder()
                .includeFile(Path.of("/proj/include/chunk_0.hpp"))
                .skipImplicit()
                .build();
        largeRoot = AstParser.DEFAULT.parse(largePath);

        validateWorkloads();
    }

    private void validateWorkloads() {
        DeclNode.TranslationUnitDecl filtered = filteredParser.parse(largePath);
        long totalNodes = filtered.descendants().count();
        long namespaces = filtered.descendants(DeclNode.NamespaceDecl.class).count();
        long functions = filtered.descendants(DeclNode.FunctionDecl.class).count();
        long classes = filtered.descendants(DeclNode.CXXRecordDecl.class).count();
        if (totalNodes < 5_000 || namespaces == 0 || functions == 0 || classes == 0) {
            throw new IllegalStateException("Unexpected filtered benchmark composition: total="
                    + totalNodes
                    + ", namespaces="
                    + namespaces
                    + ", functions="
                    + functions
                    + ", classes="
                    + classes);
        }
        long highPruneCount;
        try (Stream<AstNode> stream = highPruneParser.stream(largePath)) {
            highPruneCount = stream.count();
        }
        if (highPruneCount == 0 || highPruneCount >= filtered.inner().size()) {
            throw new IllegalStateException("Unexpected high-prune count: " + highPruneCount);
        }

        AstIndex largeIdx = AstIndex.of(largeRoot);
        largeRoot.descendants(ExprNode.MemberExpr.class).forEach(me -> {
            long targetId = me.referencedMemberDeclId();
            if (targetId != 0L && largeIdx.findById(targetId).isEmpty()) {
                throw new IllegalStateException(
                        "Unresolvable MemberExpr.referencedMemberDeclId in largeRoot: 0x" + Long.toHexString(targetId));
            }
        });
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        if (tempDir != null && Files.exists(tempDir)) {
            try (Stream<Path> paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    @Benchmark
    public DeclNode.TranslationUnitDecl parseSmall() {
        return AstParser.DEFAULT.parse(smallPath);
    }

    @Benchmark
    public DeclNode.TranslationUnitDecl parseLarge() {
        return AstParser.DEFAULT.parse(largePath);
    }

    @Benchmark
    public AstIndex parseLargeAndIndex() {
        return AstIndex.of(AstParser.DEFAULT.parse(largePath));
    }

    @Benchmark
    public DeclNode.TranslationUnitDecl parseLargeFiltered() {
        return filteredParser.parse(largePath);
    }

    @Benchmark
    public long streamLargeFiltered() {
        try (Stream<AstNode> stream = filteredParser.stream(largePath)) {
            return stream.count();
        }
    }

    @Benchmark
    public long streamLargeHighPrune() {
        try (Stream<AstNode> stream = highPruneParser.stream(largePath)) {
            return stream.count();
        }
    }

    @Benchmark
    public AstIndex indexLarge() {
        return AstIndex.of(largeRoot);
    }

    private static void writeLargeAst(String snapshotJson, Path dest) throws IOException {
        if (!snapshotJson.contains(PRIMARY_SNAPSHOT_FILE)) {
            throw new IllegalStateException("Snapshot missing expected source file: " + PRIMARY_SNAPSHOT_FILE);
        }
        int innerKeyIdx = snapshotJson.indexOf("\"inner\"");
        int arrayStart = snapshotJson.indexOf('[', innerKeyIdx);
        int arrayEnd = snapshotJson.lastIndexOf(']');
        String innerBody = snapshotJson.substring(arrayStart + 1, arrayEnd).trim();

        StringBuilder sb = new StringBuilder(innerBody.length() * CHUNK_REPEAT_COUNT + 256);
        sb.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        for (int chunk = 0; chunk < CHUNK_REPEAT_COUNT; chunk++) {
            if (chunk > 0) {
                sb.append(',');
            }
            long offset = (chunk + 1L) << 36;
            String rewrittenIds = rewriteHexIdProperties(innerBody, offset);
            String chunkFile =
                    (chunk & 1) == 0 ? "/proj/include/chunk_" + chunk + ".hpp" : "/usr/include/sys_" + chunk + ".hpp";
            sb.append(rewrittenIds.replace("\"" + PRIMARY_SNAPSHOT_FILE + "\"", "\"" + chunkFile + "\""));
        }
        sb.append("]}");
        Files.writeString(dest, sb.toString(), StandardCharsets.UTF_8);
    }

    private static String rewriteHexIdProperties(String text, long offset) {
        Matcher m = HEX_ID_PROPERTY_PATTERN.matcher(text);
        StringBuilder sb = new StringBuilder(text.length());
        while (m.find()) {
            long raw = Long.parseUnsignedLong(m.group(2), 16);
            String replacement = raw == 0L ? m.group(0) : m.group(1) + Long.toHexString(raw + offset) + m.group(3);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
