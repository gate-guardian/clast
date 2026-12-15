// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CodegenDeterminismTest {
    @Test
    fun generatesByteIdenticalJavaSourcesAcrossRepeatedRuns() {
        val upstream = UpstreamNodesFile.fromJson(File("../schema/clang-nodes.json").readText())
        val config = FieldsConfig.fromJson(File("../schema/clang-fields.json").readText())
        val resolved = SchemaResolver.resolve(upstream, config)

        val dirA = Files.createTempDirectory("clast-codegen-a").toFile()
        val dirB = Files.createTempDirectory("clast-codegen-b").toFile()
        try {
            (ModelGenerator.generateSources(resolved) + DecoderGenerator.generateSources(resolved)).writeTo(dirA)
            (ModelGenerator.generateSources(resolved) + DecoderGenerator.generateSources(resolved)).writeTo(dirB)

            val filesA = collectRelativeFiles(dirA)
            val filesB = collectRelativeFiles(dirB)
            assertEquals(filesA.keys, filesB.keys)
            assertEquals(9, filesA.size)
            assertTrue(filesA.containsKey("dev/gateguardian/clast/ast/DeclNode.java"))
            assertTrue(filesA.containsKey("dev/gateguardian/clast/ast/NodeFactory.java"))
            assertFalse(filesA.containsKey("dev/gateguardian/clast/ast/AstNodeSupport.java"))
            for ((rel, bytesA) in filesA) {
                assertEquals(bytesA, filesB.getValue(rel), "Mismatch in generated file $rel")
            }
        } finally {
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    private fun collectRelativeFiles(root: File): Map<String, String> =
        root
            .walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
}
