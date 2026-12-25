package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.attributes.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.jvm.tasks.*
import org.jbax.view.*
import java.io.*

/// Parsed specification from `reactor.deps.binary`.
internal data class BinaryDepSpec(val wildcard: Boolean, val pinned: Map<String, String?>, val excluded: Set<String>) {
	fun isEmpty(): Boolean = !wildcard && pinned.isEmpty()
	fun includes(moduleName: String, protectedTargets: Set<String>): Boolean = moduleName !in excluded && moduleName !in protectedTargets && (wildcard || moduleName in pinned)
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
private const val ARTIFACT_METADATA_SUFFIX = ".reactor-artifact.properties"
private val IGNORED_JAR_SUFFIXES = listOf("-sources.jar", "-javadoc.jar", "-tests.jar", "-plain.jar", "-shaded.jar")
private val EDITABLE_BINARY_CONFIGS = listOf("api", "implementation", "compileOnly", "runtimeOnly", "testImplementation", "testCompileOnly", "testRuntimeOnly")

private fun mavenLocalArtifactDir(mavenLocalDir: File, group: String, artifactId: String): File = mavenLocalDir / group.replace('.', File.separatorChar) / artifactId

private fun ExternalModuleDependency.isPlatformDependency(): Boolean {
	val category = attributes.getAttribute(Category.CATEGORY_ATTRIBUTE)?.name
	return category == Category.REGULAR_PLATFORM || category == Category.ENFORCED_PLATFORM
}

private fun Project.directMainProjectDependencies(): List<Project> = buildList {
	listOf("api", "implementation").forEach { cfgName ->
		configurations.findByName(cfgName)?.dependencies?.withType(ProjectDependency::class.java)?.forEach { dep -> rootProject.findProject(dep.path)?.let(::add) }
	}
}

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
				if (name.isEmpty() || ':' in name) fail("Invalid exclusion '$token' in ${ReactorConfig.KEY_DEPS_BINARY}; expected '!<module>'.")
				excluded += name
			}
			':' in token -> {
				val name = token.substringBefore(':').trim().removePrefix(":")
				val version = token.substringAfter(':').trim()
				if (name.isEmpty() || version.isEmpty()) fail("Invalid versioned entry '$token' in ${ReactorConfig.KEY_DEPS_BINARY}; expected '<module>:<version>'.")
				pinned[name] = version
			}
			else -> {
				val name = token.removePrefix(":").trim()
				if (name.isEmpty()) fail("Empty module entry in ${ReactorConfig.KEY_DEPS_BINARY}.")
				pinned[name] = null
			}
		}
	}
	return BinaryDepSpec(wildcard, pinned, excluded)
}

internal fun isWorktreeQualifiedVersion(version: String): Boolean = WORKTREE_QUALIFIER_REGEX.containsMatchIn(version)

/// Resolves the local Maven repository directory (`-Dmaven.repo.local`, else `~/.m2/repository`).
internal fun resolveMavenLocalDir(): File = System.getProperty("maven.repo.local").trimmedOrNull()?.let { File(expandHomePath(it)) } ?: (File(System.getProperty("user.home")) / ".m2/repository")

/// Writes module-relative artifact metadata alongside the built JAR (`<artifactId>-<version>.reactor-artifact.properties`).
internal fun writeReactorArtifactMetadata(libsDir: File, moduleName: String, group: String, artifactId: String, version: String, jarName: String?, testJarName: String?, moduleDeps: Map<String, String>) {
	val formattedDeps = moduleDeps.takeIf { it.isNotEmpty() }?.entries?.sortedBy { it.key }?.joinToString(",") { "${it.key}:${it.value}" }
	editPropertiesFile(libsDir / "$artifactId-$version$ARTIFACT_METADATA_SUFFIX") {
		setProperty("module", moduleName)
		setProperty("group", group)
		setProperty("artifactId", artifactId)
		setProperty("version", version)
		if (!jarName.isNullOrBlank()) setProperty("jar", jarName)
		if (!testJarName.isNullOrBlank()) setProperty("testJar", testJarName)
		if (!formattedDeps.isNullOrBlank()) setProperty("deps", formattedDeps)
	}
}

internal fun parseRecordedModuleDeps(raw: String?): Map<String, String?> {
	if (raw.isNullOrBlank()) return emptyMap()
	return LinkedHashMap<String, String?>().also { out ->
		parseCsvList(raw).forEach { entry ->
			val name = entry.substringBefore(':').trim()
			if (name.isNotEmpty()) out[name] = entry.substringAfter(':', "").trimmedOrNull()
		}
	}
}

internal fun resolveFromMavenLocal(mavenLocalDir: File, moduleName: String, group: String, artifactId: String, requestedVersion: String?, allowWorktreeVersions: Boolean): ResolvedBinaryModule? {
	val artifactDir = mavenLocalArtifactDir(mavenLocalDir, group, artifactId).ifDir() ?: return null
	val candidates = if (requestedVersion != null) listOf(requestedVersion)
	else artifactDir.childDirs.names().filter { allowWorktreeVersions || !isWorktreeQualifiedVersion(it) }.sortedWith(Comparator(::compareReactorVersions).reversed())

	val matchedVersion = candidates.firstOrNull { ver ->
		val dir = artifactDir / ver
		(dir / "$artifactId-$ver.jar").isFile && (dir / "$artifactId-$ver.pom").isFile
	} ?: return null

	return ResolvedBinaryModule(moduleName, group, artifactId, matchedVersion, "mavenLocal", "$group:$artifactId:$matchedVersion", artifactDir / matchedVersion / "$artifactId-$matchedVersion.jar", emptyMap())
}

internal fun resolveFromBuildLibs(searchLibsDirs: List<File>, moduleName: String, group: String, artifactId: String, requestedVersion: String?, allowWorktreeVersions: Boolean): ResolvedBinaryModule? {
	val prefix = "$artifactId-"
	data class Candidate(val version: String, val jar: File, val libsDir: File)
	val candidates = mutableListOf<Candidate>()

	searchLibsDirs.filter { it.isDirectory }.forEach { libsDir ->
		libsDir.childFiles.forEach { file ->
			if (!file.name.startsWith(prefix) || !file.name.endsWith(".jar") || IGNORED_JAR_SUFFIXES.any { file.name.endsWith(it) }) return@forEach
			val ver = file.name.removePrefix(prefix).removeSuffix(".jar")
			if (ver.isBlank() || (requestedVersion != null && ver != requestedVersion)) return@forEach
			if (requestedVersion == null && !allowWorktreeVersions && isWorktreeQualifiedVersion(ver)) return@forEach
			candidates += Candidate(ver, file, libsDir)
		}
	}

	val best = candidates.maxWithOrNull { a, b -> compareReactorVersions(a.version, b.version) } ?: return null
	val recordedDeps = parseRecordedModuleDeps(readPropertiesFile(best.libsDir / "$artifactId-${best.version}$ARTIFACT_METADATA_SUFFIX")["deps"])
	return ResolvedBinaryModule(moduleName, group, artifactId, best.version, best.libsDir.absolutePath, null, best.jar, recordedDeps)
}

internal fun findTestArtifactJar(searchLibsDirs: List<File>, mavenLocalDir: File, group: String, artifactId: String, version: String): File? {
	val expectedName = "$artifactId-$version-tests.jar"
	return searchLibsDirs.firstNotNullOfOrNull { (it / expectedName).ifFile() } ?: (mavenLocalArtifactDir(mavenLocalDir, group, artifactId) / "$version/$expectedName").ifFile()
}

private fun Jar.registerArtifactMetadata(
	libsDirProvider: Provider<Directory>,
	moduleName: String,
	groupProp: Property<String>,
	artifactIdProp: Property<String>,
	versionProp: Property<String>,
	moduleDepsProp: MapProperty<String, String>,
	isTestJar: Boolean
) {
	val archiveName = archiveFileName
	val metadataFile = libsDirProvider.zip(artifactIdProp.zip(versionProp) { id, ver -> "$id-$ver$ARTIFACT_METADATA_SUFFIX" }) { dir, fileName -> dir.file(fileName) }
	localState.register(metadataFile)
	doLast {
		writeReactorArtifactMetadata(
			libsDirProvider.file,
			moduleName,
			groupProp.get(),
			artifactIdProp.get(),
			versionProp.get(),
			if (isTestJar) null else archiveName.orNull,
			if (isTestJar) archiveName.orNull else null,
			moduleDepsProp.get()
		)
	}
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
		groupProp.set(project.group.toString()); groupProp.finalizeValue()
		artifactIdProp.set(project.publishedArtifactId()); artifactIdProp.finalizeValue()
		versionProp.set(project.version.toString()); versionProp.finalizeValue()
		moduleDepsProp.set(directMainProjectDependencies().associate { it.name to it.version.toString() }); moduleDepsProp.finalizeValue()
	}

	afterEvaluate {
		val hasShadeBundle = configurations.findByName("shadeBundle")?.dependencies?.isNotEmpty() == true
		tasks.withType(Jar::class.java).configureEach {
			when (name) {
				"jar" -> registerArtifactMetadata(libsDirProvider, moduleName, groupProp, artifactIdProp, versionProp, moduleDepsProp, isTestJar = false)
				"shadowJar" -> if (hasShadeBundle) registerArtifactMetadata(libsDirProvider, moduleName, groupProp, artifactIdProp, versionProp, moduleDepsProp, isTestJar = false)
				"testJar" -> registerArtifactMetadata(libsDirProvider, moduleName, groupProp, artifactIdProp, versionProp, moduleDepsProp, isTestJar = true)
			}
		}
	}

	if (tasks.findByName("publishDepsToMavenLocal") == null) {
		val publishDeps = tasks.register("publishDepsToMavenLocal") {
			group = "publishing"
			description = "Publishes all transitive reactor project dependencies of this module to mavenLocal (and builds their testJar when enabled)."
		}
		publishDeps.configure {
			dependsOn(provider {
				val visited = LinkedHashSet<String>()
				fun collectDeps(proj: Project) {
					proj.configurations.forEach { cfg ->
						cfg.dependencies.withType(ProjectDependency::class.java).forEach { dep ->
							val target = rootProject.findProject(dep.path) ?: return@forEach
							if (target.path != project.path && visited.add(target.path)) collectDeps(target)
						}
					}
				}
				collectDeps(project)
				visited.flatMap { depPath ->
					val depProject = rootProject.findProject(depPath) ?: return@flatMap emptyList()
					buildList {
						if (depProject.tasks.findByName("publishToMavenLocal") != null) add("$depPath:publishToMavenLocal")
						if (depProject.tasks.findByName("testJar") != null) add("$depPath:testJar")
					}
				}
			})
		}
	}
}

/// Substitutes upstream `project(":dep")` dependencies with pre-built JARs when `reactor.deps.binary` is set.
fun Project.configureReactorBinaryDependencies() {
	if (path != ":") return
	val config = getReactorConfig()
	val spec = config.binaryDeps?.let(::parseBinaryDepSpec)?.takeUnless { it.isEmpty() } ?: return
	val allowWorktree = config.boolean(ReactorConfig.KEY_DEPS_BINARY_ALLOW_WORKTREE)
	val mavenLocalDir = resolveMavenLocalDir()
	val backingReactorModulesDir = ViewManifest.readOrNull(rootDir)?.resolvedReactorModulesDir()
	val protectedTargets = gradle.startParameter.taskNames.mapNotNull { modulePrefixOf(it.trim()) }.toSet().ifEmpty { parseCsvSet(config.value(ReactorConfig.KEY_VIEW)) }

	gradle.projectsEvaluated {
		BinaryDependencyResolver(this@configureReactorBinaryDependencies, config, spec, allowWorktree, mavenLocalDir, backingReactorModulesDir, protectedTargets).substituteAll()
	}
}

private class BinaryDependencyResolver(
	private val rootProject: Project,
	private val config: ReactorConfig,
	private val spec: BinaryDepSpec,
	private val allowWorktree: Boolean,
	private val mavenLocalDir: File,
	private val backingReactorModulesDir: File?,
	private val protectedTargets: Set<String>
) {
	private val subprojectsByName = rootProject.subprojects.associateBy { it.name }
	private val resolvedCache = LinkedHashMap<String, ResolvedBinaryModule>()
	private val globalMavenSubstitutions = LinkedHashMap<String, ResolvedBinaryModule>()

	fun substituteAll() {
		rootProject.subprojects.forEach { consumer ->
			EDITABLE_BINARY_CONFIGS.forEach { cfgName ->
				val cfg = consumer.configurations.findByName(cfgName) ?: return@forEach
				if (cfg.state == Configuration.State.UNRESOLVED) substituteConfig(consumer, cfgName, cfg)
			}
		}
		if (globalMavenSubstitutions.isNotEmpty()) applyMavenSubstitutions()
	}

	private fun substituteConfig(consumer: Project, cfgName: String, cfg: Configuration) {
		cfg.dependencies.withType(ProjectDependency::class.java).toList().forEach { projDep ->
			val depName = projDep.path.removePrefix(":")
			if (!spec.includes(depName, protectedTargets)) return@forEach
			val resolved = resolveModule(depName, null)
			when {
				projDep.targetConfiguration == "testArtifacts" -> substituteTestArtifacts(consumer, cfgName, cfg, projDep, depName, resolved)
				resolved.mavenCoordinate != null -> globalMavenSubstitutions[depName] = resolved
				else -> substituteBuildLibs(consumer, cfgName, cfg, projDep, resolved)
			}
		}
	}

	private fun substituteTestArtifacts(consumer: Project, cfgName: String, cfg: Configuration, projDep: ProjectDependency, depName: String, resolved: ResolvedBinaryModule) {
		val testJar = findTestArtifactJar(libsDirsFor(depName), mavenLocalDir, resolved.group, resolved.artifactId, resolved.version)
			?: fail("Binary testArtifacts JAR '${resolved.artifactId}-${resolved.version}-tests.jar' for ':$depName' not found.\nBuild it first with './gradlew :$depName:testJar'.")
		cfg.dependencies.remove(projDep)
		consumer.dependencies.add(cfgName, consumer.files(testJar))
		rootProject.logger.lifecycle("[binary-dep] :{} (testArtifacts) -> {}", depName, testJar.name)
	}

	private fun substituteBuildLibs(consumer: Project, cfgName: String, cfg: Configuration, projDep: ProjectDependency, resolved: ResolvedBinaryModule) {
		val jars = LinkedHashSet<File>()
		val extPlatforms = mutableListOf<ExternalModuleDependency>()
		val extCompile = mutableListOf<ExternalModuleDependency>()
		val extRuntime = mutableListOf<ExternalModuleDependency>()
		collectTransitiveBuildLibs(resolved, jars, extPlatforms, extCompile, extRuntime, LinkedHashSet())
		cfg.dependencies.remove(projDep)
		consumer.dependencies.add(cfgName, consumer.files(jars))
		val runtimeCfg = if (cfgName.startsWith("test")) "testRuntimeOnly" else "runtimeOnly"
		val hasRuntimeCfg = consumer.configurations.findByName(runtimeCfg) != null
		val copyPlatformsToRuntime = hasRuntimeCfg && (cfgName == "compileOnly" || cfgName == "testCompileOnly")
		val seenPlatforms = LinkedHashSet<String>()
		extPlatforms.forEach { dep ->
			val category = dep.attributes.getAttribute(Category.CATEGORY_ATTRIBUTE)?.name.orEmpty()
			if (!seenPlatforms.add("${dep.group}:${dep.name}:${dep.version}:$category")) return@forEach
			consumer.dependencies.add(cfgName, dep.copy())
			if (copyPlatformsToRuntime) consumer.dependencies.add(runtimeCfg, dep.copy())
		}
		extCompile.forEach { consumer.dependencies.add(cfgName, it.copy()) }
		if (hasRuntimeCfg) extRuntime.forEach { consumer.dependencies.add(runtimeCfg, it.copy()) }
	}

	private fun applyMavenSubstitutions() {
		rootProject.subprojects.forEach { consumer ->
			consumer.configurations.configureEach {
				if (state != Configuration.State.UNRESOLVED || !isCanBeResolved) return@configureEach
				resolutionStrategy.dependencySubstitution {
					globalMavenSubstitutions.forEach { (depName, resolved) -> substitute(project(":$depName")).using(module(resolved.mavenCoordinate!!)) }
				}
			}
		}
	}

	private fun libsDirsFor(depName: String): List<File> = buildList {
		subprojectsByName[depName]?.let { add(it.layout.buildDirectory.dir("libs").file) }
		backingReactorModulesDir?.let { dir ->
			val backing = dir / "$depName/build/libs"
			if (none { it.canonicalFile == backing.canonicalFile }) add(backing)
		}
	}

	private fun resolveModule(depName: String, pinnedOverride: String?): ResolvedBinaryModule {
		resolvedCache[depName]?.let { return it }
		val depProj = subprojectsByName[depName] ?: fail("Binary dependency '$depName' in ${ReactorConfig.KEY_DEPS_BINARY} is not an included reactor module.")
		val group = depProj.group.toString().ifBlank { config.value(ReactorConfig.KEY_GROUP) }
		val artifactId = depProj.publishedArtifactId()
		val requested = pinnedOverride ?: spec.requestedVersion(depName)
		val libsDirs = libsDirsFor(depName)

		val resolved = resolveFromMavenLocal(mavenLocalDir, depName, group, artifactId, requested, allowWorktree)
			?: resolveFromBuildLibs(libsDirs, depName, group, artifactId, requested, allowWorktree)
			?: fail("Binary dependency ':$depName' (${if (requested != null) "$artifactId:$requested" else "latest $artifactId"}) not found.\nChecked mavenLocal (${mavenLocalDir.absolutePath}) and build/libs (${libsDirs.joinToString { it.absolutePath }}).\nBuild it first with './gradlew :$depName:jar' or './gradlew :$depName:publishToMavenLocal'.")
		resolvedCache[depName] = resolved
		rootProject.logger.lifecycle("[binary-dep] :{} -> {}:{} ({})", depName, resolved.artifactId, resolved.version, resolved.source)
		return resolved
	}

	private fun collectTransitiveBuildLibs(
		rootResolved: ResolvedBinaryModule,
		jars: MutableSet<File>,
		externalPlatforms: MutableList<ExternalModuleDependency>,
		externalCompile: MutableList<ExternalModuleDependency>,
		externalRuntime: MutableList<ExternalModuleDependency>,
		visited: MutableSet<String>
	) {
		if (!visited.add(rootResolved.module)) return
		rootResolved.jarFile?.let { jars += it }
		val depProj = subprojectsByName[rootResolved.module]
		if (depProj != null) {
			depProj.configurations.findByName("api")?.dependencies?.withType(ExternalModuleDependency::class.java)?.forEach { dep ->
				if (dep.isPlatformDependency()) externalPlatforms += dep else externalCompile += dep
			}
			listOf("implementation", "runtimeOnly").forEach { name ->
				depProj.configurations.findByName(name)?.dependencies?.withType(ExternalModuleDependency::class.java)?.forEach { dep ->
					if (dep.isPlatformDependency()) externalPlatforms += dep else externalRuntime += dep
				}
			}
			listOf("compileOnly", "compileOnlyApi", ReactorConfig.CONFIG_BOM_PLATFORM).forEach { name ->
				depProj.configurations.findByName(name)?.dependencies?.withType(ExternalModuleDependency::class.java)?.forEach { dep ->
					if (dep.isPlatformDependency()) externalPlatforms += dep
				}
			}
		}
		val transitiveModules = rootResolved.moduleDeps.ifEmpty {
			depProj?.directMainProjectDependencies()?.filter { it.name in subprojectsByName }?.associate { it.name to null }.orEmpty()
		}
		transitiveModules.forEach { (transName, transVersion) -> collectTransitiveBuildLibs(resolveModule(transName, transVersion), jars, externalPlatforms, externalCompile, externalRuntime, visited) }
	}
}
