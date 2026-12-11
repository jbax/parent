package org.jbax

import org.gradle.jvm.tasks.*
import java.time.*
import java.time.format.*

val buildNumberFormat = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.systemDefault())

afterEvaluate {
	version = resolveModuleVersion()
}

tasks.withType<Jar>().configureEach {
	val versionProvider = project.provider { project.version.toString() }
	doFirst {
		val built = Instant.now()
		manifest.attributes(
			"Implementation-Version" to versionProvider.get(),
			"Build-Time" to built.toString(),
			"Build-Number" to buildNumberFormat.format(built)
		)
	}
}
