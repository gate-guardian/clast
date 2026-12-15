// SPDX-License-Identifier: Apache-2.0

/** Pure Java 21+ streaming Clang JSON AST parser, C/C++ AST model, C declarator parser, and traversal API. */
module dev.gateguardian.clast {
    requires static org.jspecify;
    requires tools.jackson.core;

    exports dev.gateguardian.clast;
    exports dev.gateguardian.clast.ast;
    exports dev.gateguardian.clast.type;
}
