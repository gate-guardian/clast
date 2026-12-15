# Clast

Lightweight, strongly-typed, streaming Clang `-ast-dump=json` parser for Java 21+.

Clast models the C/C++ Clang AST as a sealed hierarchy of immutable interfaces (`DeclNode`, `StmtNode`, `ExprNode`, `TypeNode`, `AttrNode`, `CommentNode`), parses arbitrarily deep trees iteratively without overflowing the JVM call stack, and streams top-level declarations lazily with in-place header/file pruning.

## Requirements

- **Runtime**: Java 21+ (with `org.jspecify:jspecify` compile-only nullness annotations and `tools.jackson.core:jackson-core` 3.x; JPMS module `dev.gateguardian.clast`)
- **Supported Clang JSON dumps**: Generated against `llvmorg-22.1.8` (`schema/clang-nodes.json`) and tested on Clang 16, 18, 19, 21, and 22 C/C++ JSON dumps.

Generate Clang JSON AST input with:

```bash
clang -Xclang -ast-dump=json -fsyntax-only source.cpp > ast.json
```

For C++20/23 projects, pass your normal compilation flags (`-std=c++23`, `-Iinclude`, `-D...`).

## Quickstart

### Full Parse & Traversal

```java
import dev.gateguardian.clast.AstParser;
import dev.gateguardian.clast.ast.DeclNode;

DeclNode.TranslationUnitDecl root = AstParser.DEFAULT.parse(Path.of("ast.json"));

root.descendants(DeclNode.FunctionDecl.class)
    .map(DeclNode.FunctionDecl::name)
    .forEach(System.out::println);
```

When matching generated `AstNode` sealed hierarchies with `switch`, include fallback branches for `OtherDecl`/`OtherStmt`/`OtherExpr`/`OtherType`/`OtherAttr`/`OtherComment` and `UnknownNode` so forward-compatible dumps compile and execute cleanly.

### Streaming & Top-Level Filtering

```java
import dev.gateguardian.clast.AstParser;
import dev.gateguardian.clast.ast.AstNode;
import dev.gateguardian.clast.ast.DeclNode;
import java.util.stream.Stream;

AstParser parser = AstParser.builder()
    .includeDirectory(Path.of("include"))
    .skipImplicit()
    .build();

try (Stream<AstNode> nodes = parser.stream(Path.of("ast.json"))) {
    nodes.filter(DeclNode.FunctionDecl.class::isInstance)
         .map(DeclNode.FunctionDecl.class::cast)
         .forEach(fn -> System.out.println(fn.name()));
}
```

Use `.filterByPhysicalFile()` on `AstParser.builder()` to match `SourceLocation.physicalFile()` rather than `#line`-remapped `effectiveFile()`.

### On-Demand Cross-Node Indexing

```java
import dev.gateguardian.clast.AstIndex;
import dev.gateguardian.clast.ast.DeclNode;
import dev.gateguardian.clast.ast.ExprNode;

AstIndex index = AstIndex.of(root);
root.descendants(ExprNode.DeclRefExpr.class).forEach(ref -> {
    index.resolve(ref.referencedDecl(), DeclNode.class).ifPresent(decl -> {
        var def = index.definitionOf(decl);
        var first = index.firstDeclarationOf(decl);
        var qname = index.qualifiedNameOf(decl);
    });
});
```

### On-Demand C Type Parsing

```java
import dev.gateguardian.clast.type.CType;

var parsed = CType.parse("int (*)(const char *, int)");
var desugared = fn.type().parseDesugared();
```

Unsupported syntax (e.g., `typeof(...)`, `decltype(...)`, `_BitInt(...)`, `__attribute__`, calling conventions) returns `Optional.empty()` rather than misinterpreting specifiers; use `QualType.parseDesugared()` when Clang emits a desugared spelling.

## Build, Verification & Benchmarks

```bash
./gradlew check jmhClasses
./gradlew spotlessApply
./gradlew jmh
```

AST models and Jackson 3 decoders are generated deterministically from `schema/clang-nodes.json` and `schema/clang-fields.json` via the `build-logic` composite build into `build/generated/sources/clast/main/java`. See [docs/design-decisions.md](docs/design-decisions.md) for detailed architectural notes.
