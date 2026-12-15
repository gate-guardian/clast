// SPDX-License-Identifier: Apache-2.0

package dev.gateguardian.clast

import org.gradle.api.Plugin
import org.gradle.api.Project

/** Marker plugin putting the Clast codegen task types onto the build script classpath. */
class ClastPlugin : Plugin<Project> {
    override fun apply(project: Project) {}
}
