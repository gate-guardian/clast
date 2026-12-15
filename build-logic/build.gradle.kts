// SPDX-License-Identifier: Apache-2.0

plugins {
    `kotlin-dsl`
    kotlin("plugin.serialization") version embeddedKotlinVersion
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.kodegen.bom))
    implementation(libs.kodegen.java)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    inputs
        .files(
            layout.projectDirectory.file("../schema/clang-nodes.json"),
            layout.projectDirectory.file("../schema/clang-fields.json"),
        )
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

gradlePlugin {
    plugins {
        register("clast") {
            id = "dev.gateguardian.clast"
            implementationClass = "dev.gateguardian.clast.ClastPlugin"
        }
    }
}
