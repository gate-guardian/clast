// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.ast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.AstIndex;
import dev.gateguardian.clast.AstParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class SourceLocationTest {
    @Test
    void decodesFiveThousandDeepExpansionLocWithoutStackOverflow() {
        int depth = 5_000;
        StringBuilder locJson = new StringBuilder(depth * 20);
        locJson.append("{\"id\":\"0x1\",\"kind\":\"TranslationUnitDecl\",\"inner\":[");
        locJson.append("{\"id\":\"0x2\",\"kind\":\"FunctionDecl\",\"name\":\"macro_fn\",\"type\":{\"qualType\":\"void"
                + " ()\"},\"loc\":{");
        for (int i = 0; i < depth; i++) {
            locJson.append("\"expansionLoc\":{");
        }
        locJson.append("\"file\":\"/tmp/macro.h\",\"line\":99,\"col\":7");
        for (int i = 0; i < depth; i++) {
            locJson.append('}');
        }
        locJson.append("}}]}");

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(locJson.toString()));
        DeclNode.FunctionDecl macroFn =
                idx.findById(0x2L, DeclNode.FunctionDecl.class).orElseThrow();
        SourceLocation loc = macroFn.loc();
        SourceLocation.Macro macro = assertInstanceOf(SourceLocation.Macro.class, loc);
        assertEquals("/tmp/macro.h", macro.effectiveFile());
        assertEquals(99, macro.effectiveLine());
        assertEquals(7, macro.effectiveCol());
        assertNotNull(macro.primaryBare());
        assertEquals(
                macro,
                AstIndex.of(AstParser.DEFAULT.parse(locJson.toString()))
                        .findById(0x2L, DeclNode.FunctionDecl.class)
                        .orElseThrow()
                        .loc());
        assertNotEquals(
                macro,
                AstIndex.of(AstParser.DEFAULT.parse(locJson.toString().replace("99", "100")))
                        .findById(0x2L, DeclNode.FunctionDecl.class)
                        .orElseThrow()
                        .loc());
        assertNotNull(macro.toString());
        int ignoredHash = macro.hashCode();
        assertEquals(ignoredHash, macro.hashCode());
        assertThrows(IllegalArgumentException.class, () -> new SourceLocation.Macro(null, null));
    }

    @Test
    void separatesPhysicalAndPresumedCoordinatesAndTracksSameLineAndLineDirectiveState() throws IOException {
        try (InputStream in = SourceLocationTest.class.getResourceAsStream("/snapshots/clang-19/sample_c.json")) {
            assertNotNull(in);
            AstIndex cIdx = AstIndex.of(AstParser.DEFAULT.parse(in));
            DeclNode.TypedefDecl uChar =
                    cIdx.findById(0xf4d5570L, DeclNode.TypedefDecl.class).orElseThrow();
            SourceLocation.Bare loc = assertInstanceOf(SourceLocation.Bare.class, uChar.loc());
            assertEquals(965, loc.line());
            assertEquals(31, loc.presumedLine());
            assertEquals(31, loc.effectiveLine());
            assertTrue(loc.file() != null && loc.file().endsWith("sample_c.i"));
            assertTrue(loc.effectiveFile() != null && loc.effectiveFile().endsWith("bits/types.h"));

            DeclNode.TypedefDecl uShort =
                    cIdx.findById(0xf4d55e0L, DeclNode.TypedefDecl.class).orElseThrow();
            SourceLocation.Bare shortLoc = assertInstanceOf(SourceLocation.Bare.class, uShort.loc());
            assertEquals(966, shortLoc.line());
            assertEquals(32, shortLoc.effectiveLine());
            assertEquals(loc.effectiveFile(), shortLoc.effectiveFile());
        }

        String lineDirectiveAndSameLineJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "VarDecl",
                  "loc": { "file": "/src/real.cpp", "line": 10, "col": 5 },
                  "name": "left",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x11",
                  "kind": "VarDecl",
                  "loc": { "col": 15 },
                  "name": "right",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x20",
                  "kind": "VarDecl",
                  "loc": { "line": 14, "presumedFile": "/virt/virtual.hpp", "presumedLine": 400, "col": 5 },
                  "name": "remap",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x21",
                  "kind": "VarDecl",
                  "loc": { "line": 15, "presumedLine": 401, "col": 5 },
                  "name": "next",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x30",
                  "kind": "VarDecl",
                  "loc": { "file": "/src/other.cpp", "line": 1, "col": 1 },
                  "name": "resumedReal",
                  "type": { "qualType": "int" }
                }
              ]
            }
            """;

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(lineDirectiveAndSameLineJson));
        SourceLocation left = idx.findById(0x10L).orElseThrow().loc();
        SourceLocation right = idx.findById(0x11L).orElseThrow().loc();
        assertNotNull(right);
        assertEquals("/src/real.cpp", right.effectiveFile());
        assertEquals(10, right.effectiveLine());
        assertEquals(15, right.effectiveCol());
        assertEquals(left.effectiveLine(), right.effectiveLine());

        SourceLocation.Bare remap = assertInstanceOf(
                SourceLocation.Bare.class, idx.findById(0x20L).orElseThrow().loc());
        assertEquals("/src/real.cpp", remap.file());
        assertEquals(14, remap.line());
        assertEquals("/virt/virtual.hpp", remap.effectiveFile());
        assertEquals(400, remap.effectiveLine());

        SourceLocation next = idx.findById(0x21L).orElseThrow().loc();
        assertNotNull(next);
        assertEquals("/virt/virtual.hpp", next.effectiveFile());
        assertEquals(401, next.effectiveLine());

        SourceLocation.Bare resumed = assertInstanceOf(
                SourceLocation.Bare.class, idx.findById(0x30L).orElseThrow().loc());
        assertEquals("/src/other.cpp", resumed.effectiveFile());
        assertEquals(1, resumed.effectiveLine());
        assertNull(resumed.presumedFile());
        assertEquals(-1, resumed.presumedLine());
    }

    @Test
    void handlesEmptyLocAndRangeObjectsWhilePreservingStickyFile() {
        String emptyLocJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/tmp/sticky.h", "line": 1, "col": 1 },
                  "name": "anchor",
                  "type": { "qualType": "void ()" }
                },
                {
                  "id": "0x20",
                  "kind": "FunctionDecl",
                  "loc": {},
                  "range": {},
                  "name": "empty_loc",
                  "type": { "qualType": "void ()" }
                }
              ]
            }
            """;
        AstParser stickyParser =
                AstParser.builder().includeFile(Path.of("/tmp/sticky.h")).build();
        AstIndex stickyIdx = AstIndex.of(stickyParser.parse(emptyLocJson));
        DeclNode.FunctionDecl emptyLocFn =
                stickyIdx.findById(0x20L, DeclNode.FunctionDecl.class).orElseThrow();
        SourceLocation.Bare emptyLoc = new SourceLocation.Bare(null, -1, -1, 42, -1, null, -1);
        assertNull(emptyLocFn.loc());
        assertNull(emptyLocFn.range());
        assertEquals(42, emptyLoc.offset());
    }

    @Test
    void decodesOffsetAndTokLenAndSupportsPhysicalLocationAccessAndFiltering() throws IOException {
        try (InputStream in = SourceLocationTest.class.getResourceAsStream("/snapshots/clang-19/sample_c.json")) {
            assertNotNull(in);
            AstIndex cIdx = AstIndex.of(AstParser.DEFAULT.parse(in));
            DeclNode.TypedefDecl uChar =
                    cIdx.findById(0xf4d5570L, DeclNode.TypedefDecl.class).orElseThrow();
            SourceLocation.Bare bare = assertInstanceOf(SourceLocation.Bare.class, uChar.loc());
            assertTrue(bare.offset() > 0);
            assertTrue(bare.tokLen() > 0);
            assertEquals(bare.file(), bare.physicalFile());
            assertEquals(bare.line(), bare.physicalLine());
            assertNotNull(bare.physicalPath());
        }

        String lineRemapJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "VarDecl",
                  "loc": { "offset": 120, "file": "/real/unit.c", "line": 4, "presumedFile": "/virt/gen.c", "presumedLine": 100, "col": 5, "tokLen": 3 },
                  "name": "remapped",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x20",
                  "kind": "VarDecl",
                  "loc": { "offset": 140, "line": 5, "presumedLine": 101, "col": 5, "tokLen": 6 },
                  "name": "inherited_remap",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x30",
                  "kind": "VarDecl",
                  "loc": {
                    "expansionLoc": { "offset": 200, "file": "/real/macro_use.c", "line": 20, "presumedFile": "/virt/macro.c", "presumedLine": 500, "col": 1, "tokLen": 5 },
                    "spellingLoc": { "offset": 300, "file": "/real/macro_def.h", "line": 8, "col": 9, "tokLen": 3 }
                  },
                  "name": "from_macro",
                  "type": { "qualType": "int" }
                }
              ]
            }
            """;

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(lineRemapJson));
        SourceLocation.Bare b1 = assertInstanceOf(
                SourceLocation.Bare.class, idx.findById(0x10L).orElseThrow().loc());
        assertEquals(120, b1.offset());
        assertEquals(3, b1.tokLen());
        assertEquals("/real/unit.c", b1.physicalFile());
        assertEquals(4, b1.physicalLine());
        assertEquals(Path.of("/real/unit.c"), b1.physicalPath());
        assertEquals("/virt/gen.c", b1.effectiveFile());
        assertEquals(100, b1.effectiveLine());

        SourceLocation.Macro macro = assertInstanceOf(
                SourceLocation.Macro.class, idx.findById(0x30L).orElseThrow().loc());
        assertEquals("/real/macro_use.c", macro.physicalFile());
        assertEquals(20, macro.physicalLine());
        assertEquals("/virt/macro.c", macro.effectiveFile());
        assertEquals(500, macro.effectiveLine());

        AstParser logicalFilter =
                AstParser.builder().includeFile(Path.of("/virt/gen.c")).build();
        assertEquals(2, logicalFilter.parse(lineRemapJson).inner().size());

        AstParser physicalFilter = AstParser.builder()
                .includeFile(Path.of("/real/unit.c"))
                .filterByPhysicalFile()
                .build();
        DeclNode.TranslationUnitDecl physTu = physicalFilter.parse(lineRemapJson);
        assertEquals(2, physTu.inner().size());
        assertEquals("remapped", ((DeclNode.VarDecl) physTu.inner().get(0)).name());
        assertEquals("inherited_remap", ((DeclNode.VarDecl) physTu.inner().get(1)).name());

        AstParser physVirtRejected = AstParser.builder()
                .includeFile(Path.of("/virt/gen.c"))
                .filterByPhysicalFile()
                .build();
        assertEquals(0, physVirtRejected.parse(lineRemapJson).inner().size());
    }
}
