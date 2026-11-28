package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.jvm.tasks.*
import org.jbax.view.*
import java.io.*

/// Parsed specification from `reactor.deps.binary`.
internal data class BinaryDepSpec(
	val wildcard: Boolean,
	val pinned: Map<String, String?>,
	val excluded: Set<String>
) {
	fun isEmpty(): Boolean = !wildcard && pinned.isEmpty()

	fun includes(moduleName: String, protectedTargets: Set<String>): Boolean {
		if (moduleName in excluded || moduleName in protectedTargets) return false
		if (pinned.containsKey(moduleName)) return true
		return wildcard
	}

	fun requestedVersion(moduleName: String): String? = pinned[moduleName]
}

/// Resolved pre-built binary artifact for a reactor module.
internal data class ResolvedBinaryModule(
	val module: String,
	val group: String,
	val artifactId: String,
	val version: String,
	val source: String,
	val mavenCoordinate: String?,
	val jarFile: File?,
	val moduleDeps: Map<String, String?>
)

private val WORKTREE_QUALIFIER_REGEX = Regex("""-\d{10,12}(?:-[A-Za-z0-9._-]+)?$""")
private val ARTIFACT_METADATA_SUFFIX = ".reactor-artifact.properties"

/// Parses `reactor.deps.binary` (e.g. `base,reflection:1.0.74`, `*`, or `*,!base`).
internal fun parseBinaryDepSpec(raw: String): BinaryDepSpec {
	val tokens = parseCsvList(raw)
	if (tokens.isEmpty()) return BinaryDepSpec(false, emptyMap(), emptySet())
	var wildcard = false
	val pinned = LinkedHashMap<String, String?>()
	val excluded = LinkedHashSet<String>()
	tokens.forEach { token ->
		when {
			token == "*" -> wildcard = true
			token.startsWith("!") -> {
				val name = token.removePrefix("!").trim().removePrefix(":")
				if (name.isEmpty() || ':' in name) {
					throw GradleException("Invalid exclusion '$token' in ${ReactorConfig.KEY_DEPS_BINARY}; expected '!<module>'.")
				}
				excluded += name
			}
			':' in token -> {
				val name = token.substringBefore(':').trim().removePrefix(":")
				val version = token.substringAfter(':').trim()
				if (name.isEmpty() || version.isEmpty()) {
					throw GradleException("Invalid versioned entry '$token' in ${ReactorConfig.KEY_DEPS_BINARY}; expected '<module>:<version>'.")
				}
				pinned[name] = version
			}
			else -> {
				val name = token.removePrefix(":").trim()
				if (name.isEmpty()) throw GradleException("Empty module entry in ${ReactorConfig.KEY_DEPS_BINARY}.")
				pinned[name] = null
			}
		}
	}
	return BinaryDepSpec(wildcard, pinned, excluded)
}

/// Numeric-aware version comparator (`1.0.100 > 1.0.99`, unqualified release > qualified pre-release of same base).
internal fun compareReactorVersions(a: String, b: String): Int {
	if (a == b) return 0
	val aBase = a.substringBefore('-')
	val bBase = b.substringBefore('-')
	val aParts = aBase.split('.')
	val bParts = bBase.split('.')
	val maxLen = maxOf(aParts.size, bParts.size)
	for (i in 0 until maxLen) {
		val ap = aParts.getOrNull(i) ?: "0"
		val bp = bParts.getOrNull(i) ?: "0"
		val an = ap.toLongOrNull()
		val bn = bp.toLongOrNull()
		val cmp = if (an != null && bn != null) an.compareTo(bn) else ap.compareTo(bp)
		if (cmp != 0) return cmp
	}
	val aQual = a.substringAfter('-', "")
	val bQual = b.substringAfter('-', "")
	return when {
		aQual.isEmpty() && bQual.isNotEmpty() -> 1
		aQual.isNotEmpty() && bQual.isEmpty() -> -1
		else -> aQual.compareTo(bQual)
	}
}

internal fun isWorktreeQualifiedVersion(version: String): Boolean = WORKTREE_QUALIFIER_REGEX.containsMatchIn(version)

/// Resolves the local Maven repository directory (`-Dmaven.repo.local`, else `~/.m2/repository`).
internal fun resolveMavenLocalDir(): File {
	val override = System.getProperty("maven.repo.local")?.trim()?.takeIf { it.isNotEmpty() }
	if (override != null) return File(expandHomePath(override))
	return File(System.getProperty("user.home"), ".m2/repository")
}

/// Writes module-relative artifact metadata alongside the built JAR (`<artifactId>-<version>.reactor-artifact.properties`).
internal fun writeReactorArtifactMetadata(
	libsDir: File,
	moduleName: String,
	group: String,
	artifactId: String,
	version: String,
	jarName: String?,
	testJarName: String?,
	moduleDeps: Map<String, String>
) {
	val file = File(libsDir, "$artifactId-$version$ARTIFACT_METADATA_SUFFIX")
	val formattedDeps = moduleDeps.takeIf { it.isNotEmpty() }
		?.entries?.sortedBy { it.key }?.joinToString(",") { "${it.key}:${it.value}" }
	PropertiesFile.read(file)
		.set("module", moduleName)
		.set("group", group)
		.set("artifactId", artifactId)
		.set("version", version)
		.setIfNotBlank("jar", jarName)
		.setIfNotBlank("testJar", testJarName)
		.setIfNotBlank("deps", formattedDeps)
		.save()
}

internal fun parseRecordedModuleDeps(raw: String?): Map<String, String?> {
	if (raw.isNullOrBlank()) return emptyMap()
	val out = LinkedHashMap<String, String?>()
	parseCsvList(raw).forEach { entry ->
		val name = entry.substringBefore(':').trim()
		val ver = entry.substringAfter(':', "").trim().takeIf { it.isNotEmpty() }
		if (name.isNotEmpty()) out[name] = ver
	}
	return out
}

internal fun resolveFromMavenLocal(
	mavenLocalDir: File,
	moduleName: String,
	group: String,
	artifactId: String,
	requestedVersion: String?,
	allowWorktreeVersions: Boolean
): ResolvedBinaryModule? {
	val groupDir = File(mavenLocalDir, group.replace('.', File.separatorChar))
	val artifactDir = File(groupDir, artifactId)
	if (!artifactDir.isDirectory) return null

	val candidates = if (requestedVersion != null) {
		listOf(requestedVersion)
	} else {
		artifactDir.listFiles()
			?.filter { it.isDirectory }
			?.map { it.name }
			?.filter { allowWorktreeVersions || !isWorktreeQualifiedVersion(it) }
			?.sortedWith(::compareReactorVersions)
			?.reversed()
			.orEmpty()
	}

	val matchedVersion = candidates.firstOrNull { ver ->
		val dir = File(artifactDir, ver)
		File(dir, "$artifactId-$ver.jar").isFile && File(dir, "$artifactId-$ver.pom").isFile
	} ?: return null

	return ResolvedBinaryModule(
		module = moduleName,
		group = group,
		artifactId = artifactId,
		version = matchedVersion,
		source = "mavenLocal",
		mavenCoordinate = "$group:$artifactId:$matchedVersion",
		jarFile = File(File(artifactDir, matchedVersion), "$artifactId-$matchedVersion.jar"),
		moduleDeps = emptyMap()
	)
}

internal fun resolveFromBuildLibs(
	searchLibsDirs: List<File>,
	moduleName: String,
	group: String,
	artifactId: String,
	requestedVersion: String?,
	allowWorktreeVersions: Boolean
): ResolvedBinaryModule? {
	val prefix = "$artifactId-"
	val ignoredSuffixes = listOf("-sources.jar", "-javadoc.jar", "-tests.jar", "-plain.jar", "-shaded.jar")

	data class Candidate(val version: String, val jar: File, val libsDir: File)
	val candidates = mutableListOf<Candidate>()

	searchLibsDirs.filter { it.isDirectory }.forEach { libsDir ->
		libsDir.listFiles()?.forEach { file ->
			if (!file.isFile || !file.name.startsWith(prefix) || !file.name.endsWith(".jar")) return@forEach
			if (ignoredSuffixes.any { file.name.endsWith(it) }) return@forEach
			val ver = file.name.removePrefix(prefix).removeSuffix(".jar")
			if (ver.isBlank()) return@forEach
			if (requestedVersion != null && ver != requestedVersion) return@forEach
			if (requestedVersion == null && !allowWorktreeVersions && isWorktreeQualifiedVersion(ver)) return@forEach
			candidates += Candidate(ver, file, libsDir)
		}
	}

	val best = candidates.sortedWith { a, b -> compareReactorVersions(b.version, a.version) }.firstOrNull() ?: return null
	val metaFile = File(best.libsDir, "$artifactId-${best.version}$ARTIFACT_METADATA_SUFFIX")
	val recordedDeps = parseRecordedModuleDeps(readPropertiesFile(metaFile)["deps"])
	return ResolvedBinaryModule(
		module = moduleName,
		group = group,
		artifactId = artifactId,
		version = best.version,
		source = best.libsDir.absolutePath,
		mavenCoordinate = null,
		jarFile = best.jar,
		moduleDeps = recordedDeps
	)
}

internal fun findTestArtifactJar(
	searchLibsDirs: List<File>,
	mavenLocalDir: File,
	group: String,
	artifactId: String,
	version: String
): File? {
	val expectedName = "$artifactId-$version-tests.jar"
	searchLibsDirs.forEach { libsDir ->
		val candidate = File(libsDir, expectedName)
		if (candidate.isFile) return candidate
	}
	val m2Candidate = File(File(File(mavenLocalDir, group.replace('.', File.separatorChar)), artifactId), "$version/$expectedName")
	if (m2Candidate.isFile) return m2Candidate
	return null
}

/// Wires artifact metadata generation and the `publishDepsToMavenLocal` helper task on each module.
fun Project.configureModuleBinaryMetadata() {
	val moduleName = project.name
	val groupProp = objects.property(String::class.java)
	val artifactIdProp = objects.property(String::class.java)
	val versionProp = objects.property(String::class.java)
	val moduleDepsProp = objects.mapProperty(String::class.java, String::class.java)
	val libsDirProvider = layout.buildDirectory.dir("libs")

	gradle.projectsEvaluated {
		groupProp.set(project.group.toString())
		groupProp.finalizeValue()
		artifactIdProp.set(project.publishedArtifactId())
		artifactIdProp.finalizeValue()
		versionProp.set(project.version.toString())
		versionProp.finalizeValue()
		val deps = LinkedHashMap<String, String>()
		listOf("api", "implementation").forEach { cfgName ->
			configurations.findByName(cfgName)?.dependencies?.withType(ProjectDependency::class.java)?.forEach { dep ->
				val target = rootProject.findProject(dep.path)
				if (target != null) deps[target.name] = target.version.toString()
			}
		}
		moduleDepsProp.set(deps)
		moduleDepsProp.finalizeValue()
	}

	fun Jar.registerArtifactMetadata(isTestJar: Boolean) {
		val archiveName = archiveFileName
		doLast {
			writeReactorArtifactMetadata(
				libsDir = libsDirProvider.get().asFile,
				moduleName = moduleName,
				group = groupProp.get(),
				artifactId = artifactIdProp.get(),
				version = versionProp.get(),
				jarName = if (isTestJar) null else archiveName.orNull,
				testJarName = if (isTestJar) archiveName.orNull else null,
				moduleDeps = moduleDepsProp.get()
			)
		}
	}

	afterEvaluate {
		tasks.matching { it.name == "jar" || (it.name == "shadowJar" && configurations.findByName("shadeBundle")?.dependencies?.isNotEmpty() == true) }
			.configureEach { if (this is Jar) registerArtifactMetadata(isTestJar = false) }
		tasks.matching { it.name == "testJar" }
			.configureEach { if (this is Jar) registerArtifactMetadata(isTestJar = true) }
	}

	if (tasks.findByName("publishDepsToMavenLocal") == null) {
		val publishDeps = tasks.register("publishDepsToMavenLocal") {
			group = "publishing"
			description = "Publishes all transitive reactor project dependencies of this module to mavenLocal (and builds their testJar when enabled)."
		}
		gradle.projectsEvaluated {
			val visited = LinkedHashSet<String>()
			fun collectDeps(proj: Project) {
				proj.configurations.forEach { cfg ->
					cfg.dependencies.withType(ProjectDependency::class.java).forEach { dep ->
						val target = rootProject.findProject(dep.path) ?: return@forEach
						if (target.path != project.path && visited.add(target.path)) {
							collectDeps(target)
						}
					}
				}
			}
			collectDeps(project)
			publishDeps.configure {
				visited.forEach { depPath ->
					val depProject = rootProject.findProject(depPath) ?: return@forEach
					if (depProject.tasks.findByName("publishToMavenLocal") != null) {
						dependsOn("$depPath:publishToMavenLocal")
					}
					if (depProject.tasks.findByName("testJar") != null) {
						dependsOn("$depPath:testJar")
					}
				}
			}
		}
	}
}

/// Substitutes upstream `project(":dep")` dependencies with pre-built JARs when `reactor.deps.binary` is set.
fun Project.configureReactorBinaryDependencies() {
	if (path != ":") return
	val config = getReactorConfig()
	val rawSpec = config.rawValue(ReactorConfig.KEY_DEPS_BINARY)?.trim().orEmpty()
	if (rawSpec.isEmpty()) return

	val spec = parseBinaryDepSpec(rawSpec)
	if (spec.isEmpty()) return
	val allowWorktree = config.strictBoolean(ReactorConfig.KEY_DEPS_BINARY_ALLOW_WORKTREE) ?: false
	val mavenLocalDir = resolveMavenLocalDir()

	val backingReactorModulesDir = ViewManifest.readOrNull(rootDir)?.resolvedReactorModulesDir()

	val requestedModuleTargets = gradle.startParameter.taskNames
		.filter { it.contains(':') }
		.map { it.removePrefix(":").substringBefore(':') }
		.filter { it.isNotEmpty() }
		.toSet()
	val viewTargets = parseCsvSet(config.value(ReactorConfig.KEY_VIEW, ""))
	val protectedTargets = when {
		requestedModuleTargets.isNotEmpty() -> requestedModuleTargets
		viewTargets.isNotEmpty() -> viewTargets
		else -> emptySet()
	}

	gradle.projectsEvaluated {
		val subprojectsByName = subprojects.associateBy { it.name }
		val resolvedCache = LinkedHashMap<String, ResolvedBinaryModule>()

		fun libsDirsFor(depName: String): List<File> = buildList {
			subprojectsByName[depName]?.let { add(it.layout.buildDirectory.dir("libs").get().asFile) }
			if (backingReactorModulesDir != null) {
				val backing = File(backingReactorModulesDir, "$depName/build/libs")
				if (none { it.canonicalFile == backing.canonicalFile }) add(backing)
			}
		}

		fun resolveModule(depName: String, pinnedOverride: String?): ResolvedBinaryModule {
			resolvedCache[depName]?.let { return it }
			val depProj = subprojectsByName[depName]
				?: throw GradleException("Binary dependency '$depName' in ${ReactorConfig.KEY_DEPS_BINARY} is not an included reactor module.")
			val group = depProj.group.toString().ifBlank { config.value(ReactorConfig.KEY_GROUP, "") }
			val artifactId = depProj.publishedArtifactId()
			val requested = pinnedOverride ?: spec.requestedVersion(depName)
			val libsDirs = libsDirsFor(depName)

			val resolved = resolveFromMavenLocal(mavenLocalDir, depName, group, artifactId, requested, allowWorktree)
				?: resolveFromBuildLibs(libsDirs, depName, group, artifactId, requested, allowWorktree)
				?: throw GradleException(
					"Binary dependency ':$depName' (${if (requested != null) "$artifactId:$requested" else "latest $artifactId"}) not found.\n" +
						"Checked mavenLocal (${mavenLocalDir.absolutePath}) and build/libs (${libsDirs.joinToString { it.absolutePath }}).\n" +
						"Build it first with './gradlew :$depName:jar' or './gradlew :$depName:publishToMavenLocal'."
				)
			resolvedCache[depName] = resolved
			logger.lifecycle("[binary-dep] :{} -> {}:{} ({})", depName, resolved.artifactId, resolved.version, resolved.source)
			return resolved
		}

		fun collectTransitiveBuildLibs(
			rootResolved: ResolvedBinaryModule,
			jars: MutableSet<File>,
			externalCompile: MutableList<ExternalModuleDependency>,
			externalRuntime: MutableList<ExternalModuleDependency>,
			visited: MutableSet<String>
		) {
			if (!visited.add(rootResolved.module)) return
			rootResolved.jarFile?.let { jars += it }
			val depProj = subprojectsByName[rootResolved.module]
			if (depProj != null) {
				depProj.configurations.findByName("api")?.dependencies?.withType(ExternalModuleDependency::class.java)?.forEach {
					externalCompile += it
				}
				depProj.configurations.findByName("implementation")?.dependencies?.withType(ExternalModuleDependency::class.java)?.forEach {
					externalRuntime += it
				}
				depProj.configurations.findByName("runtimeOnly")?.dependencies?.withType(ExternalModuleDependency::class.java)?.forEach {
					externalRuntime += it
				}
			}

			val transitiveModules = if (rootResolved.moduleDeps.isNotEmpty()) {
				rootResolved.moduleDeps
			} else {
				depProj?.let { proj ->
					buildMap<String, String?> {
						listOf("api", "implementation").forEach { cfgName ->
							proj.configurations.findByName(cfgName)?.dependencies?.withType(ProjectDependency::class.java)?.forEach { pd ->
								subprojectsByName[pd.path.removePrefix(":")]?.let { put(it.name, null) }
							}
						}
					}
				}.orEmpty()
			}

			transitiveModules.forEach { (transName, transVersion) ->
				val resolvedTrans = resolveModule(transName, transVersion)
				collectTransitiveBuildLibs(resolvedTrans, jars, externalCompile, externalRuntime, visited)
			}
		}

		val editableConfigNames = listOf(
			"api", "implementation", "compileOnly", "runtimeOnly",
			"testImplementation", "testCompileOnly", "testRuntimeOnly"
		)

		val globalMavenSubstitutions = LinkedHashMap<String, ResolvedBinaryModule>()

		subprojects.forEach { consumer ->
			editableConfigNames.forEach { cfgName ->
				val cfg = consumer.configurations.findByName(cfgName) ?: return@forEach
				if (cfg.state != Configuration.State.UNRESOLVED) return@forEach
				val projectDeps = cfg.dependencies.withType(ProjectDependency::class.java).toList()
				projectDeps.forEach { projDep ->
					val depName = projDep.path.removePrefix(":")
					if (!spec.includes(depName, protectedTargets)) return@forEach
					val resolved = resolveModule(depName, null)

					if (projDep.targetConfiguration == "testArtifacts") {
						val testJar = findTestArtifactJar(
							searchLibsDirs = libsDirsFor(depName),
							mavenLocalDir = mavenLocalDir,
							group = resolved.group,
							artifactId = resolved.artifactId,
							version = resolved.version
						) ?: throw GradleException(
							"Binary testArtifacts JAR '${resolved.artifactId}-${resolved.version}-tests.jar' for ':$depName' not found.\n" +
								"Build it first with './gradlew :$depName:testJar'."
						)
						cfg.dependencies.remove(projDep)
						consumer.dependencies.add(cfgName, consumer.files(testJar))
						logger.lifecycle("[binary-dep] :{} (testArtifacts) -> {}", depName, testJar.name)
						return@forEach
					}

					if (resolved.mavenCoordinate != null) {
						globalMavenSubstitutions[depName] = resolved
					} else {
						val jars = LinkedHashSet<File>()
						val extCompile = mutableListOf<ExternalModuleDependency>()
						val extRuntime = mutableListOf<ExternalModuleDependency>()
						collectTransitiveBuildLibs(resolved, jars, extCompile, extRuntime, LinkedHashSet())
						cfg.dependencies.remove(projDep)
						consumer.dependencies.add(cfgName, consumer.files(jars))
						val runtimeCfg = if (cfgName.startsWith("test")) "testRuntimeOnly" else "runtimeOnly"
						extCompile.forEach { ext -> consumer.dependencies.add(cfgName, ext.copy()) }
						extRuntime.forEach { ext ->
							if (consumer.configurations.findByName(runtimeCfg) != null) {
								consumer.dependencies.add(runtimeCfg, ext.copy())
							}
						}
					}
				}
			}
		}

		if (globalMavenSubstitutions.isNotEmpty()) {
			subprojects.forEach { consumer ->
				consumer.configurations.configureEach {
					if (state != Configuration.State.UNRESOLVED || !isCanBeResolved) return@configureEach
					resolutionStrategy.dependencySubstitution {
						globalMavenSubstitutions.forEach { (depName, resolved) ->
							substitute(project(":$depName")).using(module(resolved.mavenCoordinate!!))
						}
					}
				}
			}
		}
	}
}
