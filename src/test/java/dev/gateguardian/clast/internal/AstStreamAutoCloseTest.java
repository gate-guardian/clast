// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.gateguardian.clast.AstParseException;
import dev.gateguardian.clast.ast.AstNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AstStreamAutoCloseTest {
    @Test
    void autoClosesPathBackedDecoderOnNaturalExhaustionAndMidStreamFailureWithoutTryWithResources(@TempDir Path tempDir)
            throws IOException {
        Path validPath = tempDir.resolve("valid.json");
        Files.writeString(validPath, """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "a", "type": { "qualType": "void ()" } },
                { "id": "0x3", "kind": "FunctionDecl", "name": "b", "type": { "qualType": "void ()" } }
              ]
            }
            """, StandardCharsets.UTF_8);

        AstDecoder exhaustedDecoder = AstDecoder.open(validPath, ParseOptions.DEFAULT);
        Stream<AstNode> exhaustedStream = AstStream.open(exhaustedDecoder);
        assertFalse(exhaustedDecoder.isClosed());
        assertEquals(2, exhaustedStream.count());
        assertTrue(exhaustedDecoder.isClosed(), "Exhausted stream must auto-close owned decoder");

        Path brokenPath = tempDir.resolve("broken.json");
        Files.writeString(brokenPath, """
            {
              "id": "0x1",
              "kind": "TranslationUnitDecl",
              "inner": [
                { "id": "0x2", "kind": "FunctionDecl", "name": "ok", "type": { "qualType": "void ()" } },
                "not_an_object"
              ]
            }
            """, StandardCharsets.UTF_8);

        AstDecoder failingDecoder = AstDecoder.open(brokenPath, ParseOptions.DEFAULT);
        Stream<AstNode> failingStream = AstStream.open(failingDecoder);
        assertThrows(AstParseException.class, failingStream::count);
        assertTrue(failingDecoder.isClosed(), "Mid-stream failure must auto-close owned decoder");
    }
}
