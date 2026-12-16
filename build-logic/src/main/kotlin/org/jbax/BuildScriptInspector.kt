package org.jbax

import com.github.javaparser.*
import com.github.javaparser.ast.*
import com.github.javaparser.ast.modules.*
import java.io.*
import java.util.concurrent.*

/// Reference to a sibling project extracted from a Gradle build script (`project(":x")` / `testArtifacts(":x")` or `*Modules("x")`).
internal data class ProjectDepRef(val token: String, val isHelper: Boolean)

/// Token-parsed metadata from a module's `settings.gradle.kts`.
internal data class SettingsDescriptor(
	val isNestedBuild: Boolean,
	val settingsHealth: ModuleSettingsHealth
)

/// Token-parsed metadata from a module's `src/main/java/module-info.java`.
internal data class ModuleInfoDescriptor(
	val jpmsName: String?,
	val jpmsRequires: Set<String>,
	val jpmsRequiresTransitive: Set<String>
)

/// Token-parsed metadata from a module's `build.gradle(.kts)` and local `apply(from = ...)` scripts.
internal data class BuildFileDescriptor(
	val appliedPlugins: Set<String>,
	val declaresOss: Boolean,
	val mainApiProjects: List<ProjectDepRef>,
	val mainImplProjects: List<ProjectDepRef>,
	val testProjects: List<ProjectDepRef>,
	val customTasks: List<String>,
	val usesWholeReactorBlocks: Boolean
) {
	fun resolveDeps(refs: List<ProjectDepRef>, moduleDir: File, knownModules: Collection<String>?, reactorName: String?): List<String> =
		resolveProjectDepRefs(refs, moduleDir, knownModules, reactorName)

	fun mainProjectDependencies(moduleDir: File, knownModules: Collection<String>? = null, reactorName: String? = null): List<String> =
		resolveDeps(mainApiProjects + mainImplProjects, moduleDir, knownModules, reactorName)

	fun allProjectDependencies(moduleDir: File, knownModules: Collection<String>? = null, reactorName: String? = null): List<String> =
		resolveDeps(mainApiProjects + mainImplProjects + testProjects, moduleDir, knownModules, reactorName)
}

internal fun resolveProjectDepRefs(refs: List<ProjectDepRef>, moduleDir: File, knownModules: Collection<String>?, reactorName: String?): List<String> {
	if (refs.isEmpty()) return emptyList()
	val hasHelpers = refs.any { it.isHelper }
	val effectiveKnown = if (hasHelpers) knownModules ?: moduleDir.parentFile?.childDirs?.map { it.name }.orEmpty() else emptyList()
	return refs.mapNotNull { ref ->
		val clean = ref.token.trim().removePrefix(":")
		if (clean.isEmpty()) null
		else if (ref.isHelper) resolveSiblingModuleNameOrNull(clean, effectiveKnown, reactorName, callerName = moduleDir.name) ?: clean
		else clean
	}.distinct()
}

/// Cached token-aware inspector with per-concern file caches so `settings.gradle.kts`, `module-info.java`,
/// and `build.gradle(.kts)` are read and watched independently.
internal object BuildScriptInspector {
	private enum class TokenKind { IDENT, STRING, SYMBOL }
	private data class Token(val kind: TokenKind, val text: String) {
		fun isSym(s: String): Boolean = kind == TokenKind.SYMBOL && text == s
		fun isIdent(s: String): Boolean = kind == TokenKind.IDENT && text == s
	}

	private val settingsCache = ConcurrentHashMap<String, CachedEntry<SettingsDescriptor>>()
	private val moduleInfoCache = ConcurrentHashMap<String, CachedEntry<ModuleInfoDescriptor>>()
	private val buildCache = ConcurrentHashMap<String, CachedEntry<BuildFileDescriptor>>()

	private val CUSTOM_TASK_CALL_NAMES = setOf("register", "create", "maybeCreate", "replace")
	private val CUSTOM_TASK_DELEGATE_NAMES = setOf("registering", "creating")
	private val MAIN_API_CONFIGS = setOf("api", "optionalApi", "compileOnlyApi")
	private val MAIN_IMPL_CONFIGS = setOf("implementation", "optionalImplementation", "compileOnly", "runtimeOnly")
	private val TEST_CONFIGS = setOf("testImplementation", "testCompileOnly", "testRuntimeOnly", "testApi", "testCompile", "testFixtures", "testFixturesApi", "testFixturesImplementation", "testFixturesCompileOnly", "testFixturesRuntimeOnly", "jmhImplementation", "jmhCompileOnly", "jmhRuntimeOnly", "jmh")
	private val ALL_DEP_CONFIGS = MAIN_API_CONFIGS + MAIN_IMPL_CONFIGS + TEST_CONFIGS
	private val MAIN_API_HELPERS = setOf("apiModules", "optionalApiModules")
	private val MAIN_IMPL_HELPERS = setOf("implementationModules", "compileOnlyModules", "optionalModules")
	private val TEST_HELPERS = setOf("testModules", "testFixturesModules", "jmhModules")

	private fun canonicalDirOf(moduleDir: File): File = runCatching { moduleDir.canonicalFile }.getOrDefault(moduleDir)

	private fun <T : Any> cachedByFiles(cache: ConcurrentHashMap<String, CachedEntry<T>>, key: String, compute: () -> Pair<List<File>, T>): T {
		cache[key]?.let { entry ->
			if (fileStatFingerprint(entry.watchedFiles) == entry.fingerprint) return entry.value
		}
		val (watched, value) = compute()
		cache[key] = CachedEntry(fileStatFingerprint(watched), watched, value)
		return value
	}

	/// Reads and watches only `settings.gradle.kts` for `moduleDir`.
	fun inspectSettings(moduleDir: File): SettingsDescriptor {
		val canonicalDir = canonicalDirOf(moduleDir)
		return cachedByFiles(settingsCache, canonicalDir.path) {
			val settingsFile = canonicalDir.settingsFile
			listOf(settingsFile) to parseSettingsFile(settingsFile)
		}
	}

	/// Reads and watches only `src/main/java/module-info.java` for `moduleDir`.
	fun inspectModuleInfo(moduleDir: File): ModuleInfoDescriptor {
		val canonicalDir = canonicalDirOf(moduleDir)
		return cachedByFiles(moduleInfoCache, canonicalDir.path) {
			val infoFile = canonicalDir.moduleInfoFile
			listOf(infoFile) to parseModuleInfoFile(infoFile)
		}
	}

	/// Reads and watches only `build.gradle(.kts)` and local `apply(from = ...)` scripts for `moduleDir`.
	fun inspectBuild(moduleDir: File): BuildFileDescriptor {
		val canonicalDir = canonicalDirOf(moduleDir)
		return cachedByFiles(buildCache, canonicalDir.path) {
			val watched = LinkedHashSet<File>().apply {
				add(canonicalDir.buildFile)
				add(canonicalDir / "build.gradle")
			}
			val descriptor = parseBuildFiles(canonicalDir, watched)
			watched.toList() to descriptor
		}
	}

	/// True when `moduleDir` declares an OSS library (excluding BOM modules and nested builds).
	fun isPublishedOssLibrary(moduleDir: File): Boolean {
		val build = inspectBuild(moduleDir)
		return build.declaresOss && "org.jbax.bom-conventions" !in build.appliedPlugins && !inspectSettings(moduleDir).isNestedBuild
	}

	/// Scans a standalone Gradle build script (and any local `apply(from = ...)` scripts) for custom task registrations.
	fun findCustomTasks(file: File, visited: MutableSet<File> = mutableSetOf(), watched: MutableSet<File>? = null): List<String> {
		val canonical = canonicalDirOf(file)
		watched?.add(canonical)
		if (!canonical.isFile || !visited.add(canonical)) return emptyList()
		val tokens = tokenize(canonical.readUtf8())
		val found = mutableListOf<String>()
		collectCustomTasks(tokens, canonical, visited, watched, found)
		return found.distinct()
	}

	private fun skipBlockComment(source: String, start: Int): Int {
		var depth = 1
		var i = start + 2
		val n = source.length
		while (i < n && depth > 0) {
			when {
				source.startsWith("/*", i) -> { depth++; i += 2 }
				source.startsWith("*/", i) -> { depth--; i += 2 }
				else -> i++
			}
		}
		return i
	}

	private fun skipSingleQuoted(source: String, start: Int, out: StringBuilder, rawLiteral: Boolean): Int {
		val n = source.length
		if (rawLiteral) out.append('\'')
		var i = start + 1
		while (i < n && source[i] != '\'') {
			if (source[i] == '\\' && i + 1 < n) {
				if (rawLiteral) out.append(source, i, i + 2) else out.append(source[i + 1])
				i += 2
			} else {
				out.append(source[i])
				i++
			}
		}
		if (i < n) {
			if (rawLiteral) out.append('\'')
			i++
		}
		return i
	}

	private fun skipTemplateBrace(source: String, start: Int, out: StringBuilder): Int {
		val n = source.length
		var i = start + 2
		out.append("\${")
		var depth = 1
		while (i < n && depth > 0) {
			val ch = source[i]
			when {
				source.startsWith("//", i) -> {
					val end = source.indexOf('\n', i + 2).let { if (it < 0) n else it }
					out.append(source, i, end)
					i = end
				}
				source.startsWith("/*", i) -> {
					val end = skipBlockComment(source, i)
					out.append(source, i, end)
					i = end
				}
				source.startsWith("\"\"\"", i) -> {
					out.append("\"\"\"")
					i = skipTripleQuoted(source, i, out)
					out.append("\"\"\"")
				}
				ch == '"' -> {
					out.append('"')
					i = skipDoubleQuoted(source, i, out)
					out.append('"')
				}
				ch == '\'' -> i = skipSingleQuoted(source, i, out, rawLiteral = true)
				ch == '{' -> { depth++; out.append(ch); i++ }
				ch == '}' -> { depth--; out.append(ch); i++ }
				else -> { out.append(ch); i++ }
			}
		}
		return i
	}

	private fun skipTripleQuoted(source: String, start: Int, out: StringBuilder): Int {
		val n = source.length
		var i = start + 3
		while (i < n) {
			when {
				source.startsWith("\"\"\"", i) -> return i + 3
				source.startsWith("\${", i) -> i = skipTemplateBrace(source, i, out)
				else -> { out.append(source[i]); i++ }
			}
		}
		return n
	}

	private fun skipDoubleQuoted(source: String, start: Int, out: StringBuilder): Int {
		val n = source.length
		var i = start + 1
		while (i < n && source[i] != '"') {
			when {
				source[i] == '\\' && i + 1 < n -> { out.append(source[i + 1]); i += 2 }
				source.startsWith("\${", i) -> i = skipTemplateBrace(source, i, out)
				else -> { out.append(source[i]); i++ }
			}
		}
		return if (i < n) i + 1 else n
	}

	/// Tokenizes Kotlin/Groovy Gradle scripts into identifiers, string literals, and punctuation while skipping comments
	/// and balancing `${ ... }` template expressions inside double- and triple-quoted strings.
	private fun tokenize(source: String): List<Token> {
		val tokens = mutableListOf<Token>()
		var i = 0
		val n = source.length
		while (i < n) {
			val c = source[i]
			when {
				c.isWhitespace() -> i++
				source.startsWith("//", i) -> i = source.indexOf('\n', i + 2).let { if (it < 0) n else it }
				source.startsWith("/*", i) -> i = skipBlockComment(source, i)
				source.startsWith("\"\"\"", i) -> {
					val buf = StringBuilder()
					i = skipTripleQuoted(source, i, buf)
					tokens += Token(TokenKind.STRING, buf.toString())
				}
				c == '"' -> {
					val buf = StringBuilder()
					i = skipDoubleQuoted(source, i, buf)
					tokens += Token(TokenKind.STRING, buf.toString())
				}
				c == '\'' -> {
					val buf = StringBuilder()
					i = skipSingleQuoted(source, i, buf, rawLiteral = false)
					tokens += Token(TokenKind.STRING, buf.toString())
				}
				Character.isJavaIdentifierStart(c) -> {
					val start = i
					i++
					while (i < n && Character.isJavaIdentifierPart(source[i])) i++
					tokens += Token(TokenKind.IDENT, source.substring(start, i))
				}
				else -> {
					tokens += Token(TokenKind.SYMBOL, c.toString())
					i++
				}
			}
		}
		return tokens
	}

	private fun parseBuildFiles(moduleDir: File, watched: MutableSet<File>): BuildFileDescriptor {
		val appliedPlugins = LinkedHashSet<String>()
		var explicitOss: Boolean? = null
		val mainApi = mutableListOf<ProjectDepRef>()
		val mainImpl = mutableListOf<ProjectDepRef>()
		val testDeps = mutableListOf<ProjectDepRef>()
		val customTasks = mutableListOf<String>()
		var wholeReactor = false
		val visitedApplied = mutableSetOf<File>()

		listOf(moduleDir.buildFile, moduleDir / "build.gradle").filter { it.isFile }.forEach { script ->
			val canonicalScript = canonicalDirOf(script)
			visitedApplied.add(canonicalScript)
			val tokens = tokenize(canonicalScript.readUtf8())
			inspectBuildTokens(
				tokens = tokens,
				scriptFile = canonicalScript,
				visitedApplied = visitedApplied,
				watched = watched,
				appliedPlugins = appliedPlugins,
				onExplicitOss = { explicitOss = it },
				mainApi = mainApi,
				mainImpl = mainImpl,
				testDeps = testDeps,
				customTasks = customTasks,
				onWholeReactor = { wholeReactor = true }
			)
		}

		val declaresOss = explicitOss ?: ("org.jbax.publishing-conventions" in appliedPlugins || "org.jbax.bom-conventions" in appliedPlugins)
		return BuildFileDescriptor(
			appliedPlugins = appliedPlugins,
			declaresOss = declaresOss,
			mainApiProjects = mainApi.distinct(),
			mainImplProjects = mainImpl.distinct(),
			testProjects = testDeps.distinct(),
			customTasks = customTasks.distinct(),
			usesWholeReactorBlocks = wholeReactor
		)
	}

	private fun parseSettingsFile(settingsFile: File): SettingsDescriptor {
		if (!settingsFile.isFile) return SettingsDescriptor(false, ModuleSettingsHealth.MISSING_SETTINGS)
		val tokens = tokenize(settingsFile.readUtf8())
		var isNested = false
		var hasRootName = false
		var braceDepth = 0
		var pluginMgmtDepth = -1

		for (i in tokens.indices) {
			val tok = tokens[i]
			if (tok.isSym("{")) {
				braceDepth++
				if (pluginMgmtDepth < 0 && tokens.getOrNull(i - 1)?.isIdent("pluginManagement") == true) pluginMgmtDepth = braceDepth
				continue
			}
			if (tok.isSym("}")) {
				if (braceDepth == pluginMgmtDepth) pluginMgmtDepth = -1
				braceDepth = (braceDepth - 1).coerceAtLeast(0)
				continue
			}
			if (tok.isIdent("rootProject") && tokens.getOrNull(i + 1)?.isSym(".") == true && tokens.getOrNull(i + 2)?.isIdent("name") == true) {
				hasRootName = true
			}
			if (pluginMgmtDepth < 0 && (tok.isIdent("include") || tok.isIdent("includeBuild")) && tokens.getOrNull(i - 1)?.isSym(".") != true) {
				val next = tokens.getOrNull(i + 1)
				if (next != null && (next.isSym("(") || next.kind == TokenKind.STRING)) isNested = true
			}
		}

		val health = when {
			isNested -> ModuleSettingsHealth.NESTED
			hasRootName -> ModuleSettingsHealth.OK
			else -> ModuleSettingsHealth.MISSING_ROOT_NAME
		}
		return SettingsDescriptor(isNested, health)
	}

	private val JAVA_PARSER_CONFIG: ParserConfiguration = ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE)

	/// Parses a Java source file (including `module-info.java`) via JavaParser, returning `null` on syntax errors or missing files.
	fun parseJavaFile(file: File): CompilationUnit? =
		if (!file.isFile) null else runCatching { JavaParser(JAVA_PARSER_CONFIG).parse(file).result.orElse(null) }.getOrNull()

	private fun parseModuleInfoFile(moduleInfoFile: File): ModuleInfoDescriptor {
		val module = parseJavaFile(moduleInfoFile)?.module?.orElse(null) ?: return ModuleInfoDescriptor(null, emptySet(), emptySet())
		val requires = LinkedHashSet<String>()
		val transitive = LinkedHashSet<String>()
		module.directives.filterIsInstance<ModuleRequiresDirective>().forEach { req ->
			val target = req.nameAsString
			if (!target.startsWith("java.") && !target.startsWith("jdk.")) {
				requires += target
				if (req.isTransitive) transitive += target
			}
		}
		return ModuleInfoDescriptor(module.nameAsString, requires, transitive)
	}

	private fun findMatchingParen(tokens: List<Token>, openIdx: Int): Int {
		var depth = 0
		for (idx in openIdx until tokens.size) {
			if (tokens[idx].isSym("(")) depth++
			else if (tokens[idx].isSym(")") && --depth == 0) return idx
		}
		return tokens.lastIndex
	}

	private fun extractProjectRefFromCall(tokens: List<Token>, openParenIdx: Int, closeParenIdx: Int): String? {
		val first = tokens.getOrNull(openParenIdx + 1) ?: return null
		if (first.kind == TokenKind.STRING && first.text.startsWith(":")) return first.text.removePrefix(":")
		var idx = openParenIdx + 1
		while (idx + 2 < closeParenIdx) {
			if (tokens[idx].isIdent("path") && tokens[idx + 1].isSym("=") && tokens[idx + 2].kind == TokenKind.STRING) {
				val raw = tokens[idx + 2].text
				if (raw.startsWith(":")) return raw.removePrefix(":")
			}
			idx++
		}
		return null
	}

	private fun inspectBuildTokens(
		tokens: List<Token>,
		scriptFile: File,
		visitedApplied: MutableSet<File>,
		watched: MutableSet<File>,
		appliedPlugins: MutableSet<String>,
		onExplicitOss: (Boolean) -> Unit,
		mainApi: MutableList<ProjectDepRef>,
		mainImpl: MutableList<ProjectDepRef>,
		testDeps: MutableList<ProjectDepRef>,
		customTasks: MutableList<String>,
		onWholeReactor: () -> Unit
	) {
		collectCustomTasks(tokens, scriptFile, visitedApplied, watched, customTasks)

		val pluginsBlockDepths = ArrayDeque<Int>()
		var braceDepth = 0
		val consumedProjectCallStarts = HashSet<Int>()

		fun isDepConfigName(name: String): Boolean =
			name in ALL_DEP_CONFIGS || name.startsWith("test") || name.startsWith("jmh")

		fun bucketFor(configName: String): MutableList<ProjectDepRef> = when {
			configName in MAIN_API_CONFIGS || configName in MAIN_API_HELPERS -> mainApi
			configName in TEST_CONFIGS || configName in TEST_HELPERS ||
				configName.startsWith("test") || configName.startsWith("jmh") -> testDeps
			else -> mainImpl
		}

		fun collectProjectsInRange(startIdx: Int, endIdx: Int, defaultBucket: MutableList<ProjectDepRef>) {
			var idx = startIdx
			while (idx < endIdx) {
				val t = tokens[idx]
				if ((t.isIdent("project") || t.isIdent("testArtifacts")) && tokens.getOrNull(idx + 1)?.isSym("(") == true) {
					val close = findMatchingParen(tokens, idx + 1)
					extractProjectRefFromCall(tokens, idx + 1, close)?.let { name ->
						consumedProjectCallStarts += idx
						val target = if (t.isIdent("testArtifacts")) testDeps else defaultBucket
						target += ProjectDepRef(name, isHelper = false)
					}
					idx = close + 1
					continue
				}
				idx++
			}
		}

		fun parseBoolIdent(idx: Int): Boolean? = when {
			tokens.getOrNull(idx)?.isIdent("true") == true -> true
			tokens.getOrNull(idx)?.isIdent("false") == true -> false
			else -> null
		}

		for (i in tokens.indices) {
			val tok = tokens[i]
			if (tok.isSym("{")) {
				braceDepth++
				if (tokens.getOrNull(i - 1)?.isIdent("plugins") == true) pluginsBlockDepths.addLast(braceDepth)
				continue
			}
			if (tok.isSym("}")) {
				if (pluginsBlockDepths.lastOrNull() == braceDepth) pluginsBlockDepths.removeLast()
				braceDepth = (braceDepth - 1).coerceAtLeast(0)
				continue
			}
			val afterDot = tokens.getOrNull(i - 1)?.isSym(".") == true

			// Plugins: id("...") inside plugins { ... }, pluginManager.apply("..."), apply(plugin = "...")
			if (tok.isIdent("id") && pluginsBlockDepths.isNotEmpty() && !afterDot) {
				val next = tokens.getOrNull(i + 1)
				val idTok = if (next?.isSym("(") == true) tokens.getOrNull(i + 2) else next
				if (idTok?.kind == TokenKind.STRING && idTok.text.isNotBlank()) appliedPlugins += idTok.text
			}
			if (tok.isIdent("apply") && tokens.getOrNull(i + 1)?.isSym("(") == true) {
				val close = findMatchingParen(tokens, i + 1)
				if (afterDot && tokens.getOrNull(i - 2)?.isIdent("pluginManager") == true) {
					tokens.getOrNull(i + 2)?.takeIf { it.kind == TokenKind.STRING && it.text.isNotBlank() }?.let { appliedPlugins += it.text }
				} else if (!afterDot) {
					var idx = i + 2
					while (idx + 2 < close) {
						if (tokens[idx].isIdent("plugin") && tokens[idx + 1].isSym("=") && tokens[idx + 2].kind == TokenKind.STRING) {
							appliedPlugins += tokens[idx + 2].text
						}
						idx++
					}
				}
			}

			// Explicit OSS flags: ext["isOss"] = true/false, extra["isOss"] = true/false, isOss = true/false, oss.set(true/false), oss = true/false
			if (tok.kind == TokenKind.STRING && tok.text == "isOss" &&
				tokens.getOrNull(i - 1)?.isSym("[") == true &&
				tokens.getOrNull(i + 1)?.isSym("]") == true &&
				tokens.getOrNull(i + 2)?.isSym("=") == true
			) {
				parseBoolIdent(i + 3)?.let(onExplicitOss)
			} else if ((tok.isIdent("isOss") || tok.isIdent("oss")) && tokens.getOrNull(i + 1)?.isSym("=") == true) {
				parseBoolIdent(i + 2)?.let(onExplicitOss)
			} else if ((tok.isIdent("isOss") || tok.isIdent("oss")) && tokens.getOrNull(i + 1)?.isSym(".") == true &&
				tokens.getOrNull(i + 2)?.isIdent("set") == true && tokens.getOrNull(i + 3)?.isSym("(") == true
			) {
				parseBoolIdent(i + 4)?.let(onExplicitOss)
			}

			// Whole-reactor aggregator keywords
			if (tok.isIdent("subprojects") || tok.isIdent("allprojects")) onWholeReactor()

			// *Modules(...) helper calls
			if (!afterDot && tok.kind == TokenKind.IDENT &&
				(tok.text in MAIN_API_HELPERS || tok.text in MAIN_IMPL_HELPERS || tok.text in TEST_HELPERS) &&
				tokens.getOrNull(i + 1)?.isSym("(") == true
			) {
				val close = findMatchingParen(tokens, i + 1)
				val bucket = bucketFor(tok.text)
				for (idx in (i + 2) until close) {
					val arg = tokens[idx]
					if (arg.kind == TokenKind.STRING && arg.text.isNotBlank()) bucket += ProjectDepRef(arg.text, isHelper = true)
				}
				continue
			}

			// Programmatic dependencies.add("<config>", project(":x")) / add("<config>", project(":x"))
			if (tok.isIdent("add") && (!afterDot || tokens.getOrNull(i - 2)?.isIdent("dependencies") == true) &&
				tokens.getOrNull(i + 1)?.isSym("(") == true
			) {
				val cfgTok = tokens.getOrNull(i + 2)
				if (cfgTok?.kind == TokenKind.STRING && tokens.getOrNull(i + 3)?.isSym(",") == true && isDepConfigName(cfgTok.text)) {
					val close = findMatchingParen(tokens, i + 1)
					collectProjectsInRange(i + 4, close, bucketFor(cfgTok.text))
					continue
				}
			}

			// Quoted configuration calls: "testImplementation"(project(":x")), "jmhImplementation"(project(":x"))
			if (!afterDot && tok.kind == TokenKind.STRING && isDepConfigName(tok.text) && tokens.getOrNull(i + 1)?.isSym("(") == true) {
				val close = findMatchingParen(tokens, i + 1)
				collectProjectsInRange(i + 2, close, bucketFor(tok.text))
				continue
			}

			// Dependency configuration calls: api(...), implementation(...), testImplementation(...), etc. (also Groovy `api project(':x')`)
			if (!afterDot && tok.kind == TokenKind.IDENT && isDepConfigName(tok.text)) {
				val bucket = bucketFor(tok.text)
				if (tokens.getOrNull(i + 1)?.isSym("(") == true) {
					val close = findMatchingParen(tokens, i + 1)
					collectProjectsInRange(i + 2, close, bucket)
				} else if ((tokens.getOrNull(i + 1)?.isIdent("project") == true || tokens.getOrNull(i + 1)?.isIdent("testArtifacts") == true) &&
					tokens.getOrNull(i + 2)?.isSym("(") == true
				) {
					val close = findMatchingParen(tokens, i + 2)
					extractProjectRefFromCall(tokens, i + 2, close)?.let { name ->
						consumedProjectCallStarts += (i + 1)
						val target = if (tokens[i + 1].isIdent("testArtifacts")) testDeps else bucket
						target += ProjectDepRef(name, isHelper = false)
					}
				}
			}
		}

		// Any standalone project(":x") or testArtifacts(":x") outside standard configuration calls
		for (i in tokens.indices) {
			if (i in consumedProjectCallStarts) continue
			val tok = tokens[i]
			if ((tok.isIdent("project") || tok.isIdent("testArtifacts")) && tokens.getOrNull(i + 1)?.isSym("(") == true) {
				val close = findMatchingParen(tokens, i + 1)
				extractProjectRefFromCall(tokens, i + 1, close)?.let { name ->
					val bucket = if (tok.isIdent("testArtifacts")) testDeps else mainImpl
					bucket += ProjectDepRef(name, isHelper = false)
				}
			}
		}
	}

	private fun collectCustomTasks(
		tokens: List<Token>,
		scriptFile: File,
		visited: MutableSet<File>,
		watched: MutableSet<File>?,
		found: MutableList<String>
	) {
		val tasksBlockDepths = ArrayDeque<Int>()
		var braceDepth = 0

		fun sym(idx: Int, s: String): Boolean = tokens.getOrNull(idx)?.isSym(s) == true
		fun ident(idx: Int, s: String): Boolean = tokens.getOrNull(idx)?.isIdent(s) == true
		fun isDelegateName(idx: Int): Boolean = tokens.getOrNull(idx)?.let { it.kind == TokenKind.IDENT && it.text in CUSTOM_TASK_DELEGATE_NAMES } == true

		fun skipTypeArgs(from: Int): Int {
			if (!sym(from, "<")) return from
			var depth = 0
			for (idx in from until tokens.size) {
				if (sym(idx, "<")) depth++
				else if (sym(idx, ">") && --depth == 0) return idx + 1
			}
			return from
		}

		fun extractCallTaskName(openParenIdx: Int): String {
			val first = tokens.getOrNull(openParenIdx + 1) ?: return "<dynamic>"
			if (first.kind == TokenKind.STRING && first.text.isNotEmpty()) return first.text
			if (first.isIdent("name") && sym(openParenIdx + 2, "=") && tokens.getOrNull(openParenIdx + 3)?.kind == TokenKind.STRING) {
				return tokens[openParenIdx + 3].text.ifEmpty { "<dynamic>" }
			}
			return "<dynamic>"
		}

		fun isTasksReceiver(dotIdx: Int): Boolean =
			ident(dotIdx - 1, "tasks") || (sym(dotIdx - 1, ")") && sym(dotIdx - 2, "(") && ident(dotIdx - 3, "getTasks"))

		for (i in tokens.indices) {
			val tok = tokens[i]
			if (tok.isSym("{")) {
				braceDepth++
				if (ident(i - 1, "tasks")) tasksBlockDepths.addLast(braceDepth)
				continue
			}
			if (tok.isSym("}")) {
				if (tasksBlockDepths.lastOrNull() == braceDepth) tasksBlockDepths.removeLast()
				braceDepth = (braceDepth - 1).coerceAtLeast(0)
				continue
			}
			if (tok.kind != TokenKind.IDENT) continue
			val afterDot = sym(i - 1, ".")
			val inTasksBlock = tasksBlockDepths.isNotEmpty()

			when {
				(tok.text in CUSTOM_TASK_CALL_NAMES && ((afterDot && isTasksReceiver(i - 1)) || (inTasksBlock && !afterDot))) ||
					(tok.text == "task" && !afterDot) -> {
					val parenIdx = skipTypeArgs(i + 1)
					if (sym(parenIdx, "(")) found += extractCallTaskName(parenIdx)
				}
				tok.text == "by" -> {
					val isDelegate = (ident(i + 1, "tasks") && sym(i + 2, ".") && isDelegateName(i + 3)) ||
						(inTasksBlock && isDelegateName(i + 1))
					if (isDelegate) {
						var nameIdx = i - 1
						if (sym(nameIdx, ">")) {
							var d = 0
							while (nameIdx >= 0) {
								if (sym(nameIdx, ">")) d++
								else if (sym(nameIdx, "<") && --d == 0) { nameIdx--; break }
								nameIdx--
							}
						}
						while (nameIdx >= 2 && sym(nameIdx - 1, ".")) nameIdx -= 2
						val colonIdx = if (nameIdx >= 1 && sym(nameIdx - 1, ":")) nameIdx - 2 else nameIdx
						found += tokens.getOrNull(colonIdx)?.takeIf { it.kind == TokenKind.IDENT }?.text ?: "<dynamic>"
					}
				}
				tok.text == "apply" && !afterDot && sym(i + 1, "(") -> {
					val close = findMatchingParen(tokens, i + 1)
					var idx = i + 2
					while (idx < close) {
						if (ident(idx, "from") && sym(idx + 1, "=")) {
							val target = tokens.getOrNull(idx + 2)
							if (target?.kind == TokenKind.STRING && target.text.isNotBlank()) {
								val applied = resolvePath(scriptFile.parentFile, target.text)
								if (applied.isFile) found += findCustomTasks(applied, visited, watched) else found += "<apply-from:${target.text}>"
							} else {
								found += "<apply-from>"
							}
						}
						idx++
					}
				}
			}
		}
	}
}
