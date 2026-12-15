// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.gateguardian.clast.AstParseException.ErrorKind;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.ExprNode;
import dev.gateguardian.clast.ast.UnknownNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AstFilterTest {
    @Test
    void prunesTopLevelInPlaceComposesFiltersAndTracksLocationsThroughPrunedSubtrees() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x2",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/tmp/target.h", "line": 1, "col": 1 },
                  "name": "implicit_skip",
                  "isImplicit": true,
                  "type": { "qualType": "void (void)" }
                },
                {
                  "id": "0x3",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/usr/include/sys.h", "line": 10, "col": 1 },
                  "name": "sys_fn",
                  "type": { "qualType": "void (void)" },
                  "inner": [
                    {
                      "id": "0x4",
                      "kind": "CompoundStmt",
                      "inner": [
                        {
                          "id": "0x5",
                          "kind": "DeclStmt",
                          "loc": { "file": "/tmp/target.h", "line": 12, "col": 1 }
                        }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x6",
                  "kind": "CustomUnknown",
                  "loc": { "line": 20, "col": 1 },
                  "extraKey": "extraVal"
                },
                {
                  "id": "0x7",
                  "kind": "FunctionDecl",
                  "loc": { "line": 25, "col": 1 },
                  "name": "filtered_by_kind",
                  "type": { "qualType": "void (void)" }
                }
              ]
            }
            """;

        DeclNode.TranslationUnitDecl tu = AstParser.builder()
                .skipImplicit()
                .filter((kind, file) -> !"FunctionDecl".equals(kind))
                .includeFile(Path.of("/tmp/target.h"))
                .build()
                .parse(json);
        assertEquals(1, tu.inner().size());
        UnknownNode unkDefault = assertInstanceOf(UnknownNode.class, tu.inner().getFirst());
        assertEquals(Map.of(), unkDefault.rawAttributes());

        AstIndex retainedIdx =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(json));
        UnknownNode unkRetained = retainedIdx.findById(0x6L, UnknownNode.class).orElseThrow();
        assertEquals("extraVal", unkRetained.rawAttributes().get("extraKey"));
    }

    @Test
    void composesIncludeFileAndIncludeDirectoryUnion(@TempDir Path tempDir) throws IOException {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/proj/a.h", "line": 1, "col": 1 },
                  "name": "fn_a",
                  "type": { "qualType": "void ()" }
                },
                {
                  "id": "0x20",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/proj/sub/b.h", "line": 2, "col": 1 },
                  "name": "fn_b",
                  "type": { "qualType": "void ()" }
                },
                {
                  "id": "0x30",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/proj/other/c.h", "line": 3, "col": 1 },
                  "name": "fn_c",
                  "type": { "qualType": "void ()" }
                }
              ]
            }
            """;
        Path astFile = tempDir.resolve("ast.json");
        Files.writeString(astFile, json, StandardCharsets.UTF_8);

        AstParser subsetParser = AstParser.builder()
                .includeFile(Path.of("/proj/a.h"))
                .includeDirectory(Path.of("/proj/sub"))
                .build();
        DeclNode.TranslationUnitDecl subset = subsetParser.parse(astFile);
        List<String> subsetNames = subset.inner().stream()
                .map(DeclNode.class::cast)
                .map(DeclNode::name)
                .toList();
        assertEquals(List.of("fn_a", "fn_b"), subsetNames);

        List<String> streamedSubset;
        try (Stream<AstNode> stream = subsetParser.stream(astFile)) {
            streamedSubset =
                    stream.map(DeclNode.class::cast).map(DeclNode::name).toList();
        }
        assertEquals(subsetNames, streamedSubset);
    }

    @Test
    void tracksCurrentFileAcrossRangeBoundariesWithoutIncludedFromPollution() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x2",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/tmp/sub/main.c", "line": 2, "col": 1 },
                  "range": {
                    "begin": { "file": "/tmp/sub/hdr.h", "line": 1, "col": 1, "includedFrom": { "file": "/tmp/sub/other.c" } },
                    "end": { "file": "/tmp/sub/main.c", "line": 3, "col": 1, "includedFrom": { "file": "/tmp/sub/other.c" } }
                  },
                  "name": "cross_fn",
                  "type": { "qualType": "void (void)" }
                },
                {
                  "id": "0x3",
                  "kind": "FunctionDecl",
                  "loc": { "line": 4, "col": 5 },
                  "name": "after_cross",
                  "type": { "qualType": "void (void)" }
                },
                {
                  "id": "0x4",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/tmp/sub/ignored.h", "line": 10, "col": 1 },
                  "range": {
                    "end": { "file": "/tmp/sub/main.c", "line": 12, "col": 1 }
                  },
                  "name": "pruned_with_inner",
                  "type": { "qualType": "void (void)" },
                  "inner": [
                    {
                      "id": "0x5",
                      "kind": "CompoundStmt",
                      "range": {
                        "begin": { "file": "/tmp/sub/hdr2.h", "line": 1, "col": 1 },
                        "end": { "file": "/tmp/sub/main.c", "line": 13, "col": 1 }
                      }
                    }
                  ]
                },
                {
                  "id": "0x6",
                  "kind": "FunctionDecl",
                  "loc": { "line": 15, "col": 5 },
                  "name": "after_pruned_range",
                  "type": { "qualType": "void (void)" }
                }
              ]
            }
            """;

        AstParser mainOnly =
                AstParser.builder().includeFile(Path.of("/tmp/sub/main.c")).build();
        DeclNode.TranslationUnitDecl tu = mainOnly.parse(json);
        List<String> kept = tu.inner().stream()
                .map(DeclNode.class::cast)
                .map(DeclNode::name)
                .toList();
        assertEquals(List.of("cross_fn", "after_cross", "after_pruned_range"), kept);

        List<String> streamed;
        try (Stream<AstNode> s = mainOnly.stream(json)) {
            streamed = s.map(DeclNode.class::cast).map(DeclNode::name).toList();
        }
        assertEquals(kept, streamed);
    }

    @Test
    void evaluatesTopLevelFilterOncePerDeclaration() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x2",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/tmp/once.cpp", "line": 1, "col": 1 },
                  "name": "implicit_fn",
                  "isImplicit": true,
                  "type": { "qualType": "void ()" },
                  "inner": []
                },
                {
                  "id": "0x3",
                  "kind": "NamespaceDecl",
                  "loc": { "line": 3, "col": 1 },
                  "name": "A"
                },
                {
                  "id": "0x6",
                  "kind": "CXXMethodDecl",
                  "name": "run",
                  "type": { "qualType": "void ()" },
                  "inner": [ { "id": "0x7", "kind": "CompoundStmt" } ],
                  "loc": { "line": 9, "col": 1 }
                },
                {
                  "id": "0x8",
                  "kind": "FunctionDecl",
                  "name": "loc_after_inner",
                  "type": { "qualType": "void ()" },
                  "inner": [],
                  "loc": { "line": 12, "col": 1 }
                }
              ]
            }
            """;

        AtomicInteger filterCalls = new AtomicInteger();
        AstParser.builder()
                .skipImplicit()
                .filter((kind, file) -> {
                    filterCalls.incrementAndGet();
                    return true;
                })
                .build()
                .parse(json);
        assertEquals(3, filterCalls.get());
    }

    @Test
    void snapshotsInheritedFileAgainstRangeEndAndChildPollutionAndDeduplicatesFilterCalls() {
        String json = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/proj/main.c", "line": 1, "col": 1 },
                  "name": "anchor",
                  "type": { "qualType": "void ()" }
                },
                {
                  "id": "0x20",
                  "kind": "FunctionDecl",
                  "name": "omitted_loc_polluted_by_range_end_and_child",
                  "range": { "end": { "file": "/usr/include/sys.h", "line": 5, "col": 1 } },
                  "type": { "qualType": "void ()" },
                  "inner": [
                    {
                      "id": "0x21",
                      "kind": "CompoundStmt",
                      "loc": { "file": "/usr/include/sys.h", "line": 4, "col": 1 }
                    }
                  ],
                  "inner": [
                    {
                      "id": "0x22",
                      "kind": "DeclStmt",
                      "loc": { "file": "/usr/include/sys2.h", "line": 6, "col": 1 }
                    }
                  ]
                }
              ]
            }
            """;

        AtomicInteger filterCalls = new AtomicInteger();
        AstParser parser = AstParser.builder()
                .filter((kind, file) -> {
                    filterCalls.incrementAndGet();
                    return "/proj/main.c".equals(file);
                })
                .build();

        DeclNode.TranslationUnitDecl tu = parser.parse(json);
        assertEquals(
                List.of("anchor", "omitted_loc_polluted_by_range_end_and_child"),
                tu.inner().stream()
                        .map(DeclNode.class::cast)
                        .map(DeclNode::name)
                        .toList());
        assertEquals(2, filterCalls.get(), "TopLevelFilter must evaluate once even with duplicate inner keys");

        filterCalls.set(0);
        try (Stream<AstNode> stream = parser.stream(json)) {
            assertEquals(
                    List.of("anchor", "omitted_loc_polluted_by_range_end_and_child"),
                    stream.map(DeclNode.class::cast).map(DeclNode::name).toList());
        }
        assertEquals(2, filterCalls.get());
    }

    @Test
    void enforcesRootFieldParityBetweenParseAndStream() {
        String rootLocJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "attrLoc": { "file": "/proj/root_attr.c", "line": 1, "col": 1 },
              "loc": { "file": "/proj/root.c", "line": 1, "col": 1 },
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "name": "inherits_root_loc",
                  "type": { "qualType": "void ()" }
                }
              ]
            }
            """;

        AstParser mainFilter =
                AstParser.builder().includeFile(Path.of("/proj/root.c")).build();
        assertEquals(1, mainFilter.parse(rootLocJson).inner().size());
        try (Stream<AstNode> stream = mainFilter.stream(rootLocJson)) {
            assertEquals(1, stream.count());
        }

        String badRootRangeJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "loc": { "line": 99999999999999999999 },
              "inner": []
            }
            """;
        AstParseException parseEx =
                assertThrows(AstParseException.class, () -> AstParser.DEFAULT.parse(badRootRangeJson));
        AstParseException streamEx = assertThrows(AstParseException.class, () -> {
            try (Stream<AstNode> stream = AstParser.DEFAULT.stream(badRootRangeJson)) {
                stream.count();
            }
        });
        assertEquals(ErrorKind.MALFORMED_JSON, parseEx.kind());
        assertEquals(parseEx.kind(), streamEx.kind());
    }

    @Test
    void delaysPruningWhenFileIsUnknownAndIsolatesUnknownMetadataFromLocationTracking() {
        String rangeBeforeInner = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "VarDecl",
                  "loc": {},
                  "range": { "begin": { "file": "/a.h", "line": 1, "col": 1 } },
                  "inner": [],
                  "name": "v"
                }
              ]
            }
            """;
        String rangeAfterInner = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "VarDecl",
                  "loc": {},
                  "inner": [],
                  "range": { "begin": { "file": "/a.h", "line": 1, "col": 1 } },
                  "name": "v"
                }
              ]
            }
            """;

        AstParser aFilter = AstParser.builder().includeFile(Path.of("/a.h")).build();
        assertEquals(1, aFilter.parse(rangeBeforeInner).inner().size());
        assertEquals(1, aFilter.parse(rangeAfterInner).inner().size());
        try (Stream<AstNode> s = aFilter.stream(rangeAfterInner)) {
            assertEquals(1, s.count());
        }

        String metadataJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/out.h", "line": 1, "col": 1 },
                  "metadata": { "loc": { "file": "/in.h", "line": 99, "col": 1 } },
                  "name": "pruned_with_metadata",
                  "inner": []
                },
                {
                  "id": "0x20",
                  "kind": "VarDecl",
                  "loc": { "line": 2, "col": 1 },
                  "name": "inherits_real_out",
                  "type": { "qualType": "int" }
                }
              ]
            }
            """;

        AstIndex unpruned = AstIndex.of(AstParser.DEFAULT.parse(metadataJson));
        assertEquals("/out.h", unpruned.findById(0x20L).orElseThrow().loc().effectiveFile());

        AstParser inFilter = AstParser.builder().includeFile(Path.of("/in.h")).build();
        assertEquals(0, inFilter.parse(metadataJson).inner().size());
        try (Stream<AstNode> s = inFilter.stream(metadataJson)) {
            assertEquals(0, s.count());
        }

        String prunedMacroLocJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/skip.h", "line": 1, "col": 1 },
                  "name": "pruned_macro",
                  "type": { "qualType": "void ()" },
                  "inner": [
                    {
                      "id": "0x11",
                      "kind": "CompoundStmt",
                      "loc": {
                        "expansionLoc": { "file": "/skip.h", "line": 50, "col": 3 },
                        "spellingLoc": { "file": "/keep.h", "line": 9, "col": 1 }
                      }
                    }
                  ]
                },
                {
                  "id": "0x20",
                  "kind": "VarDecl",
                  "loc": { "line": 100, "col": 1 },
                  "name": "retained_anchor",
                  "type": { "qualType": "int" }
                }
              ]
            }
            """;
        AstParser keepFilter =
                AstParser.builder().includeFile(Path.of("/keep.h")).build();
        DeclNode.TranslationUnitDecl keepTu = keepFilter.parse(prunedMacroLocJson);
        assertEquals(1, keepTu.inner().size());
        assertEquals("/keep.h", keepTu.inner().getFirst().loc().effectiveFile());
        assertEquals(100, keepTu.inner().getFirst().loc().effectiveLine());
        try (Stream<AstNode> s = keepFilter.stream(prunedMacroLocJson)) {
            assertEquals(1, s.count());
        }
    }

    @Test
    void isolatesStickyLocationsInsideExplicitTemplateArgsDefaultArgAndTemplateArgsAsWritten() {
        // Reproduces Clang 21.1.8:
        // template<class T> void f(T a) { a.template foo<int\n>(); }
        // plus defaultArg (TemplateTypeParmDecl) and templateArgsAsWritten (ConceptReference)
        String templateArgsJson = """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                {
                  "id": "0x10",
                  "kind": "FunctionTemplateDecl",
                  "loc": { "file": "/src/tmpl.cpp", "line": 1, "col": 24 },
                  "name": "f",
                  "inner": [
                    {
                      "id": "0x11",
                      "kind": "TemplateTypeParmDecl",
                      "loc": { "line": 1, "col": 10 },
                      "range": {
                        "begin": { "col": 10 },
                        "end": { "col": 25 }
                      },
                      "defaultArg": {
                        "kind": "TemplateArgument",
                        "range": {
                          "begin": { "line": 1, "col": 18 },
                          "end": { "line": 99, "col": 5 }
                        },
                        "type": { "qualType": "int" }
                      },
                      "name": "T",
                      "tagUsed": "class",
                      "depth": 0,
                      "index": 0
                    },
                    {
                      "id": "0x11b",
                      "kind": "TemplateTypeParmDecl",
                      "loc": { "col": 20 },
                      "name": "U",
                      "tagUsed": "class",
                      "depth": 0,
                      "index": 1
                    },
                    {
                      "id": "0x12",
                      "kind": "FunctionDecl",
                      "loc": { "line": 1, "col": 24 },
                      "name": "f",
                      "type": { "qualType": "void (T)" },
                      "inner": [
                        {
                          "id": "0x13",
                          "kind": "ParmVarDecl",
                          "loc": { "col": 28 },
                          "name": "a",
                          "type": { "qualType": "T" }
                        },
                        {
                          "id": "0x14",
                          "kind": "CompoundStmt",
                          "range": {
                            "begin": { "col": 31 },
                            "end": { "line": 2, "col": 8 }
                          },
                          "inner": [
                            {
                              "id": "0x15",
                              "kind": "CallExpr",
                              "range": {
                                "begin": { "line": 1, "col": 33 },
                                "end": { "line": 2, "col": 6 }
                              },
                              "type": { "qualType": "<dependent type>" },
                              "inner": [
                                {
                                  "id": "0x16",
                                  "kind": "CXXDependentScopeMemberExpr",
                                  "range": {
                                    "begin": { "line": 1, "col": 33 },
                                    "end": { "line": 2, "col": 4 }
                                  },
                                  "type": { "qualType": "<bound member function type>" },
                                  "member": "foo",
                                  "hasTemplateKeyword": true,
                                  "hasExplicitTemplateArgs": true,
                                  "explicitTemplateArgs": [
                                    {
                                      "kind": "TemplateArgument",
                                      "range": {
                                        "begin": { "line": 1, "col": 49 },
                                        "end": { "col": 49 }
                                      },
                                      "type": { "qualType": "int" }
                                    }
                                  ],
                                  "inner": [
                                    {
                                      "id": "0x17",
                                      "kind": "DeclRefExpr",
                                      "range": {
                                        "begin": { "col": 33 },
                                        "end": { "col": 33 }
                                      },
                                      "type": { "qualType": "T" },
                                      "referencedDecl": { "id": "0x13", "kind": "ParmVarDecl", "name": "a" }
                                    }
                                  ]
                                }
                              ]
                            },
                            {
                              "id": "0x18",
                              "range": {
                                "begin": { "line": 1, "col": 33 },
                                "end": { "line": 2, "col": 4 }
                              },
                              "explicitTemplateArgs": [
                                {
                                  "kind": "TemplateArgument",
                                  "range": {
                                    "begin": { "line": 1, "col": 49 },
                                    "end": { "col": 49 }
                                  },
                                  "type": { "qualType": "int" }
                                }
                              ],
                              "kind": "CXXDependentScopeMemberExpr",
                              "type": { "qualType": "<bound member function type>" },
                              "member": "bar",
                              "hasTemplateKeyword": true,
                              "hasExplicitTemplateArgs": true,
                              "inner": [
                                {
                                  "id": "0x19",
                                  "kind": "DeclRefExpr",
                                  "range": {
                                    "begin": { "col": 33 },
                                    "end": { "col": 33 }
                                  },
                                  "type": { "qualType": "T" },
                                  "referencedDecl": { "id": "0x13", "kind": "ParmVarDecl", "name": "a" }
                                }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                  ]
                },
                {
                  "id": "0x20",
                  "kind": "FunctionDecl",
                  "loc": { "file": "/src/skip_holder.cpp", "line": 50, "col": 1 },
                  "name": "pruned_holder",
                  "type": { "qualType": "void ()" },
                  "inner": [
                    {
                      "id": "0x21",
                      "kind": "CXXDependentScopeMemberExpr",
                      "range": {
                        "begin": { "line": 51, "col": 1 },
                        "end": { "line": 52, "col": 5 }
                      },
                      "explicitTemplateArgs": [
                        {
                          "kind": "TemplateArgument",
                          "range": {
                            "begin": { "file": "/src/tmpl.cpp", "line": 10, "col": 1 },
                            "end": { "line": 12, "col": 4 }
                          }
                        }
                      ],
                      "inner": []
                    }
                  ]
                },
                {
                  "id": "0x30",
                  "kind": "VarDecl",
                  "loc": { "line": 13, "col": 5 },
                  "name": "after_pruned_container",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x40",
                  "kind": "ConceptRefCustom",
                  "loc": { "file": "/src/concept.cpp", "line": 5, "col": 1 },
                  "templateArgsAsWritten": [
                    {
                      "kind": "TemplateArgument",
                      "range": {
                        "begin": { "file": "/src/concept_arg.hpp", "line": 88, "col": 2 },
                        "end": { "col": 6 }
                      }
                    }
                  ]
                },
                {
                  "id": "0x41",
                  "kind": "VarDecl",
                  "loc": { "col": 1 },
                  "name": "after_concept_normal",
                  "type": { "qualType": "int" }
                },
                {
                  "id": "0x50",
                  "templateArgsAsWritten": [
                    {
                      "kind": "TemplateArgument",
                      "range": {
                        "begin": { "file": "/src/out_of_order_arg.hpp", "line": 77, "col": 3 },
                        "end": { "col": 8 }
                      }
                    }
                  ],
                  "kind": "ConceptRefOutOfOrder"
                },
                {
                  "id": "0x60",
                  "kind": "VarDecl",
                  "loc": { "col": 1 },
                  "name": "after_concept_out_of_order",
                  "type": { "qualType": "int" }
                }
              ]
            }
            """;

        AstIndex idx = AstIndex.of(AstParser.DEFAULT.parse(templateArgsJson));
        DeclNode.TemplateTypeParmDecl paramU =
                idx.findById(0x11bL, DeclNode.TemplateTypeParmDecl.class).orElseThrow();
        assertEquals(99, paramU.loc().effectiveLine());
        DeclNode.ParmVarDecl paramA =
                idx.findById(0x13L, DeclNode.ParmVarDecl.class).orElseThrow();
        assertEquals(1, paramA.loc().effectiveLine());
        ExprNode.DeclRefExpr declRefA =
                idx.findById(0x17L, ExprNode.DeclRefExpr.class).orElseThrow();
        assertNotNull(declRefA.range());
        assertEquals(1, declRefA.range().begin().effectiveLine());
        assertEquals(33, declRefA.range().begin().effectiveCol());
        assertEquals(1, declRefA.range().end().effectiveLine());
        assertEquals(33, declRefA.range().end().effectiveCol());
        ExprNode.DeclRefExpr declRefBeforeKind =
                idx.findById(0x19L, ExprNode.DeclRefExpr.class).orElseThrow();
        assertEquals(1, declRefBeforeKind.range().begin().effectiveLine());
        assertEquals(33, declRefBeforeKind.range().begin().effectiveCol());

        assertEquals(
                "/src/concept_arg.hpp", idx.findById(0x41L).orElseThrow().loc().effectiveFile());
        assertEquals(88, idx.findById(0x41L).orElseThrow().loc().effectiveLine());
        assertEquals(
                "/src/out_of_order_arg.hpp",
                idx.findById(0x60L).orElseThrow().loc().effectiveFile());
        assertEquals(77, idx.findById(0x60L).orElseThrow().loc().effectiveLine());

        AstIndex retainedIdx =
                AstIndex.of(AstParser.builder().retainRawAttributes().build().parse(templateArgsJson));
        assertEquals(99, retainedIdx.findById(0x11bL).orElseThrow().loc().effectiveLine());
        ExprNode.DeclRefExpr retainedRefA =
                retainedIdx.findById(0x17L, ExprNode.DeclRefExpr.class).orElseThrow();
        assertEquals(1, retainedRefA.range().begin().effectiveLine());
        assertEquals(33, retainedRefA.range().begin().effectiveCol());
        ExprNode.DeclRefExpr retainedRefBeforeKind =
                retainedIdx.findById(0x19L, ExprNode.DeclRefExpr.class).orElseThrow();
        assertEquals(1, retainedRefBeforeKind.range().begin().effectiveLine());
        assertEquals(33, retainedRefBeforeKind.range().begin().effectiveCol());
        assertEquals(
                "/src/concept_arg.hpp",
                retainedIdx.findById(0x41L).orElseThrow().loc().effectiveFile());
        assertEquals(88, retainedIdx.findById(0x41L).orElseThrow().loc().effectiveLine());
        assertEquals(
                "/src/out_of_order_arg.hpp",
                retainedIdx.findById(0x60L).orElseThrow().loc().effectiveFile());
        assertEquals(77, retainedIdx.findById(0x60L).orElseThrow().loc().effectiveLine());
        assertInstanceOf(
                List.class,
                retainedIdx
                        .findById(0x40L, UnknownNode.class)
                        .orElseThrow()
                        .rawAttributes()
                        .get("templateArgsAsWritten"));
        assertInstanceOf(
                List.class,
                retainedIdx
                        .findById(0x50L, UnknownNode.class)
                        .orElseThrow()
                        .rawAttributes()
                        .get("templateArgsAsWritten"));

        AstParser tmplFilter =
                AstParser.builder().includeFile(Path.of("/src/tmpl.cpp")).build();
        DeclNode.TranslationUnitDecl tmplOnly = tmplFilter.parse(templateArgsJson);
        assertEquals(2, tmplOnly.inner().size());
        DeclNode.VarDecl afterPruned = (DeclNode.VarDecl) tmplOnly.inner().get(1);
        assertEquals("after_pruned_container", afterPruned.name());
        assertEquals("/src/tmpl.cpp", afterPruned.loc().effectiveFile());
        assertEquals(13, afterPruned.loc().effectiveLine());

        try (Stream<AstNode> stream = tmplFilter.stream(templateArgsJson)) {
            List<AstNode> streamed = stream.toList();
            assertEquals(2, streamed.size());
            ExprNode.DeclRefExpr streamedRefA = streamed.getFirst()
                    .descendants(ExprNode.DeclRefExpr.class)
                    .findFirst()
                    .orElseThrow();
            assertEquals(1, streamedRefA.range().begin().effectiveLine());
            assertEquals(33, streamedRefA.range().begin().effectiveCol());
            assertEquals("/src/tmpl.cpp", streamed.get(1).loc().effectiveFile());
            assertEquals(13, streamed.get(1).loc().effectiveLine());
        }
    }

    @Test
    void filtersExplicitCoordinatesDeterministicallyRegardlessOfJsonKeyOrder() {
        String[] permutations = {"""
            {"id":"0x1","kind":"TranslationUnitDecl","inner":[
              {"id":"0x10","kind":"VarDecl","range":{"begin":{"file":"A.h","line":3,"col":1}},"inner":[],"loc":{"file":"B.h","line":1,"col":1},"name":"v"}
            ]}
            """, """
                {"id":"0x1","kind":"TranslationUnitDecl","inner":[
                  {"id":"0x10","kind":"VarDecl","range":{"begin":{"file":"A.h","line":3,"col":1}},"loc":{"file":"B.h","line":1,"col":1},"inner":[],"name":"v"}
                ]}
                """, """
                    {"id":"0x1","kind":"TranslationUnitDecl","inner":[
                      {"id":"0x10","kind":"VarDecl","inner":[],"loc":{"file":"B.h","line":1,"col":1},"range":{"begin":{"file":"A.h","line":3,"col":1}},"name":"v"}
                    ]}
                    """, """
                        {"id":"0x1","kind":"TranslationUnitDecl","inner":[
                          {"id":"0x10","kind":"VarDecl","loc":{"file":"B.h","line":1,"col":1},"inner":[],"range":{"begin":{"file":"A.h","line":3,"col":1}},"name":"v"}
                        ]}
                        """};

        AtomicInteger filterCalls = new AtomicInteger();
        AstParser keepB = AstParser.builder()
                .includeFile(Path.of("B.h"))
                .filter((kind, file) -> {
                    filterCalls.incrementAndGet();
                    return true;
                })
                .build();
        AstParser keepA = AstParser.builder().includeFile(Path.of("A.h")).build();

        for (String json : permutations) {
            filterCalls.set(0);
            assertEquals(1, keepB.parse(json).inner().size(), json);
            assertEquals(1, filterCalls.get(), json);

            filterCalls.set(0);
            try (Stream<AstNode> s = keepB.stream(json)) {
                assertEquals(1, s.count(), json);
            }
            assertEquals(1, filterCalls.get(), json);

            assertEquals(0, keepA.parse(json).inner().size(), json);
            try (Stream<AstNode> s = keepA.stream(json)) {
                assertEquals(0, s.count(), json);
            }
        }
    }
}
