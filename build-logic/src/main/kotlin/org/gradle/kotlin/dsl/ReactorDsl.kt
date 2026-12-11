package org.gradle.kotlin.dsl

import org.gradle.api.artifacts.*
import org.gradle.api.artifacts.dsl.*

/// Resolves the `testArtifacts` configuration of another reactor module (`testImplementation(testArtifacts(":base"))`).
fun DependencyHandler.testArtifacts(path: String): Dependency = project(mapOf("path" to path, "configuration" to "testArtifacts"))
