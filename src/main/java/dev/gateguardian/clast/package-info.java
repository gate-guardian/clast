// SPDX-License-Identifier: Apache-2.0

/**
 * Streaming Clang {@code -ast-dump=json} parser for Java 21+.
 *
 * <p>Every public type in this library — {@link AstParser}, {@link AstIndex}, all
 * {@link dev.gateguardian.clast.ast.AstNode} implementations, {@link dev.gateguardian.clast.type.CType}, and
 * {@link dev.gateguardian.clast.type.QualType} — is immutable and safe to share across threads. Streams returned by
 * {@code AstParser.stream(...)} are sequential and single-use.
 *
 * <p>Clast closes input it opens ({@link java.nio.file.Path}, {@link java.lang.String}) and never closes
 * caller-supplied {@link java.io.InputStream} or {@link java.io.Reader} instances. Structural or AST contract
 * failures throw {@link AstParseException} classified by {@link AstParseException.ErrorKind} with source position
 * and JSONPath diagnostics when available.
 */
@NullMarked
package dev.gateguardian.clast;

import org.jspecify.annotations.NullMarked;
