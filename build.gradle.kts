import com.diffplug.spotless.LineEnding
import dev.gateguardian.clast.GenerateAstModelTask
import dev.gateguardian.clast.SyncClangSchemaTask
import net.ltgt.gradle.errorprone.errorprone
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.external.javadoc.CoreJavadocOptions

plugins {
    `java-library`
    `maven-publish`
    alias(libs.plugins.errorprone)
    alias(libs.plugins.spotless)
    alias(libs.plugins.openjavaformat)
    alias(libs.plugins.jmh)
    id("dev.gateguardian.clast")
}

description = "Pure Java 21 streaming Clang JSON AST parser, C/C++ AST model, C declarator parser, and traversal API."

java {
    withSourcesJar()
    withJavadocJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
    val isTestOrJmh = name.contains("Test", ignoreCase = true) || name.contains("Jmh", ignoreCase = true)
    options.errorprone {
        excludedPaths.set(".*[/\\\\]build[/\\\\]generated[/\\\\].*")
        allErrorsAsWarnings.set(false)
        option("NullAway:OnlyNullMarked", "true")
        option("NullAway:JSpecifyMode", "true")
        if (isTestOrJmh) {
            disable("NullAway")
        } else {
            error("NullAway")
        }
        if (name.contains("Jmh", ignoreCase = true)) {
            enabled.set(false)
        }
    }
}

dependencies {
    compileOnly(libs.jspecify)
    implementation(libs.jackson.core)

    errorprone(libs.errorprone.core)
    errorprone(libs.nullaway)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

val generatedAstDir = layout.buildDirectory.dir("generated/sources/clast/main/java")
val clangNodesFile = layout.projectDirectory.file("schema/clang-nodes.json")
val clangFieldsFile = layout.projectDirectory.file("schema/clang-fields.json")

val syncClangSchema =
    tasks.register<SyncClangSchemaTask>("syncClangSchema") {
        group = "clast"
        description = "Fetches upstream LLVM/Clang AST definitions and writes schema/clang-nodes.json."
        sourceManifestFile.set(layout.projectDirectory.file("schema/clang-source.properties"))
        llvmTagOverride.set(providers.gradleProperty("llvmTag"))
        clangVersionOverride.set(providers.gradleProperty("clangVersion"))
        llvmSourceDirOverride.set(providers.gradleProperty("llvmSourceDir"))
        nodesOutputFile.set(clangNodesFile)
    }

val generateAstModel =
    tasks.register<GenerateAstModelTask>("generateAstModel") {
        group = "build"
        description =
            "Generates Java AST model and decoder sources from schema/clang-nodes.json and schema/clang-fields.json."
        mustRunAfter(syncClangSchema)
        nodesFile.set(clangNodesFile)
        fieldsFile.set(clangFieldsFile)
        outputDir.set(generatedAstDir)
    }

sourceSets.named("main") { java.srcDir(generateAstModel) }

tasks.named<Javadoc>("javadoc") { (options as CoreJavadocOptions).addStringOption("Xdoclint:none", "-quiet") }

val spdxHeader = "// SPDX-License-Identifier: Apache-2.0\n\n"
val javaLicenseDelimiter = "(package |import |public |open |module |class |interface |enum |record |@|/\\*\\*)"
val ktLicenseDelimiter = "(package |import |plugins |object |class |interface |enum |abstract |data |fun |val )"
val ktfmtVersion = libs.versions.ktfmt.get()

spotless {
    encoding(Charsets.UTF_8)
    lineEndings = LineEnding.UNIX

    java {
        target("src/**/*.java")
        licenseHeader(spdxHeader, javaLicenseDelimiter)
        trimTrailingWhitespace()
        endWithNewline()
    }

    kotlin {
        target("build-logic/src/**/*.kt")
        licenseHeader(spdxHeader, ktLicenseDelimiter)
        ktfmt(ktfmtVersion).kotlinlangStyle().configure {
            it.setMaxWidth(120)
            it.setRemoveUnusedImports(true)
        }
        trimTrailingWhitespace()
        endWithNewline()
    }

    kotlinGradle {
        target("*.gradle.kts", "build-logic/*.gradle.kts")
        ktfmt(ktfmtVersion).kotlinlangStyle().configure {
            it.setMaxWidth(120)
            it.setRemoveUnusedImports(true)
        }
        trimTrailingWhitespace()
        endWithNewline()
    }

    format("misc") {
        target(".gitignore", ".gitattributes", ".editorconfig", "gradle.properties")
        trimTrailingWhitespace()
        endWithNewline()
    }
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }

tasks.named("check") { dependsOn(gradle.includedBuild("build-logic").task(":test")) }

jmh {
    jmhVersion.set(libs.versions.jmh.get())
    profilers.set(listOf("gc"))
    warmupIterations.set(3)
    warmup.set("2s")
    iterations.set(5)
    timeOnIteration.set("3s")
    fork.set(1)
    benchmarkMode.set(listOf("avgt"))
    timeUnit.set("ms")
}

publishing {
    publications.register<MavenPublication>("maven") {
        from(components["java"])
        pom {
            name.set(project.name)
            description.set(provider { project.description })
            licenses {
                license {
                    name.set("Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0")
                }
            }
        }
    }
    repositories {
        maven {
            name = "MorphismMC"
            url = uri("https://repo.morphismmc.net/releases")
            credentials {
                username = providers.environmentVariable("MORPHISMMC_MAVEN_USERNAME").getOrElse("")
                password = providers.environmentVariable("MORPHISMMC_MAVEN_PASSWORD").getOrElse("")
            }
        }
    }
}
