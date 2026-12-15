// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Offline cacheable codegen task merging {@code schema/clang-nodes.json} and {@code schema/clang-fields.json} via
 * [SchemaResolver], auditing dumper coverage, and emitting Java AST model & decoder sources.
 */
@CacheableTask
abstract class GenerateAstModelTask : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val nodesFile: RegularFileProperty

    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val fieldsFile: RegularFileProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile
        out.deleteRecursively()

        val upstream = UpstreamNodesFile.fromJson(nodesFile.get().asFile.readText())
        val config = FieldsConfig.fromJson(fieldsFile.get().asFile.readText())
        val resolved = SchemaResolver.resolve(upstream, config)

        val failures = SchemaResolver.auditDumperCoverage(upstream, config, resolved).failures()
        require(failures.isEmpty()) { failures.joinToString("\n") }

        (ModelGenerator.generateSources(resolved) + DecoderGenerator.generateSources(resolved)).writeTo(out)
    }
}
