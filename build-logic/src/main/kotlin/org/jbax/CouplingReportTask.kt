package org.jbax

import com.sun.net.httpserver.*
import groovy.json.*
import org.gradle.api.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import java.io.*
import java.net.*

/// Structural coupling report across JPMS modules in the reactor.
abstract class CouplingReportTask : DefaultTask() {
	@get:Input @get:Optional var maxWeakTypesValue: String? = null
	@get:Input @get:Optional var maxConsumersValue: String? = null
	@get:Input @get:Optional var baseKeywordsValue: String? = null
	@get:Input @get:Optional var outputValue: String? = null
	@get:Internal lateinit var rootDir: File
	@get:Internal var modulesDir: File? = null
	@get:Internal var ignoredDirs: Set<String>? = null
	@get:Input var basePackage: String = ReactorConfig.DEFAULT_BASE_PACKAGE
	@get:Input @get:Optional var reactorNameValue: String? = null

	@Option(option = "max-weak-types", description = "Maximum type usages for a weak dependency.")
	fun setMaxWeakTypes(value: String) { maxWeakTypesValue = value }
	@Option(option = "max-consumers", description = "Maximum consumers for base exclusivity.")
	fun setMaxConsumers(value: String) { maxConsumersValue = value }
	@Option(option = "base-keywords", description = "Comma-separated base module keywords.")
	fun setBaseKeywords(value: String) { baseKeywordsValue = value }
	@Option(option = "output", description = "Report directory.")
	fun setOutput(value: String) { outputValue = value }

	private data class Module(
		val dirName: String,
		val dir: File,
		val name: String,
		val requires: MutableSet<String> = linkedSetOf(),
		val transitive: MutableSet<String> = linkedSetOf(),
		val api: MutableSet<String> = linkedSetOf(),
		val implementation: MutableSet<String> = linkedSetOf()
	)

	private data class SourceFile(val module: Module, val relative: String, val ownPkg: String, val text: String)

	private data class ActionEdge(
		val from: String,
		val to: String,
		val countLabel: String,
		val items: List<String>,
		val files: List<String> = emptyList(),
		val numericCount: Int = 0
	) {
		fun toJsonMap(): Map<String, Any> = linkedMapOf("from" to from, "to" to to, "count" to countLabel, "types" to items, "files" to files)
	}

	@TaskAction
	fun analyze() {
		val report = outputValue.trimmedOrNull()?.let { resolvePath(rootDir, it) } ?: (rootDir / REPORT_DIR)
		val ignoredFile = report / IGNORED_FILE
		if (!ignoredFile.isFile) ignoredFile.writeUtf8("")
		CouplingRun(
			reactor = modulesDir ?: rootDir.parentFile,
			report = report,
			ignoredKeys = readIgnoredEntries(ignoredFile),
			weakLimit = maxWeakTypesValue?.toIntOrNull() ?: 3,
			consumerLimit = maxConsumersValue?.toIntOrNull() ?: 1,
			keywords = parseCsvList(baseKeywordsValue ?: "base,common,core,util").map { it.lowercase() },
			basePkg = basePackage,
			skipDirs = (ignoredDirs ?: reactorIgnoredDirectories) + "_archive",
			reactorName = reactorNameValue
		).execute()
		logger.lifecycle("coupling report: {}", report.absolutePath)
	}

	/// Stateful analysis owner eliminating parameter-passing across summary, DOT, and bundle writers.
	private inner class CouplingRun(
		private val reactor: File,
		private val report: File,
		private val ignoredKeys: Set<String>,
		private val weakLimit: Int,
		private val consumerLimit: Int,
		private val keywords: List<String>,
		private val basePkg: String,
		private val skipDirs: Set<String>,
		private val reactorName: String?
	) {
		private val modules = discover()
		private val sortedModules = modules.sortedBy { it.name }
		private val byName = modules.associateBy { it.name }
		private val direct: Map<String, Set<String>>
		private val typeUsage = mutableMapOf<String, MutableMap<String, MutableSet<String>>>()
		private val fileUsage = mutableMapOf<String, MutableMap<String, MutableSet<String>>>()
		private val baseConsumers = mutableMapOf<String, MutableSet<String>>()
		private val levels = linkedMapOf<String, Int>()
		private val lowConsumerTypes = sortedMapOf<String, MutableMap<List<String>, MutableList<String>>>()

		init {
			if (modules.isEmpty()) fail("No modules found under $reactor")
			val byDir = modules.associateBy { it.dirName }
			fun normalize(target: MutableSet<String>) { val mapped = target.map { byDir[it]?.name ?: it }; target.clear(); target.addAll(mapped) }
			modules.forEach { m -> normalize(m.api); normalize(m.implementation) }
			direct = modules.associate { m -> m.name to (m.requires + m.api + m.implementation).filter { it in byName && it != m.name }.toSet() }
		}

		private fun directOf(name: String): Set<String> = direct[name].orEmpty()
		private fun usageOf(source: String): Map<String, Set<String>> = typeUsage[source].orEmpty()

		fun execute() {
			scanJavaUsages()
			val weak = computeWeak()
			val redundant = computeRedundant()
			val unused = computeUnused()
			val exclusivity = computeExclusivity()
			sortedModules.forEach { m -> levels[m.name] = computeLevel(m.name, mutableMapOf(), mutableSetOf()) }
			val transitiveDeps = sortedModules.associate { it.name to transitiveDeps(it.name) }

			report.ensureDir()
			val (summary, builtSnippets) = buildSummaryAndSnippets(weak, redundant, unused)
			(report / "coupling_summary.txt").writeUtf8(summary)
			writeDot(report / "action1_weak_dependencies.dot", "WeakDependencies", weak, simpleNames = true)
			writeDot(report / "action2_redundant_transitives.dot", "RedundantTransitives", redundant)
			writeDot(report / "action3_unused_dependencies.dot", "UnusedDependencies", unused, labelOverride = "unused")
			writeDot(report / "action4_module_exclusivity.dot", "ModuleExclusivity", exclusivity, simpleNames = true)
			writeHierarchy(report / "module_hierarchy.dot")
			writeBundle(report / "coupling_data.js", builtSnippets, weak, redundant, unused, exclusivity, transitiveDeps)
			(report / VIEWER_FILE).writeBytes(readClasspathResourceBytes(javaClass, "/org/jbax/coupling/viewer.html", "Missing coupling viewer resource: /org/jbax/coupling/viewer.html"))
		}

		private fun isBaseModule(name: String): Boolean = keywords.any { it in name.lowercase() }

		private fun sortedExclusivityGroups(): Sequence<Triple<String, List<String>, List<String>>> = sequence {
			lowConsumerTypes.forEach { (bMod, groups) ->
				groups.entries.sortedWith(compareBy(LIST_COMPARATOR) { it.key }).forEach { (consumers, types) -> yield(Triple(bMod, consumers, types.sorted())) }
			}
		}

		private fun allowed(action: String, from: String, to: String): Boolean = "$action:$from->$to" !in ignoredKeys && "$from->$to" !in ignoredKeys

		private fun scanJavaUsages() {
			val packageTypes = mutableMapOf<String, MutableSet<String>>()
			val packageModule = linkedMapOf<String, String>()
			val typeModule = linkedMapOf<String, String>()
			val baseModules = modules.filter { isBaseModule(it.name) }.map { it.name }.toSet()
			val sources = mutableListOf<SourceFile>()
			sortedModules.forEach { module ->
				val java = (module.dir / "src/main/java").ifDir() ?: return@forEach
				java.walkTopDown().filter { it.isFile && it.name.endsWith(".java") && it.name != "module-info.java" }.sortedBy { it.path }.forEach { file ->
					val text = file.readUtf8()
					val pkg = PACKAGE_REGEX.find(text)?.groupValues?.get(1).orEmpty()
					if (pkg.isNotEmpty()) {
						packageModule.putIfAbsent(pkg, module.name)
						val declared = TYPE_DECL_REGEX.findAll(stripJavaComments(text)).map { it.groupValues[1] }.filter { it !in JAVA_KEYWORDS }.toList()
						packageTypes.getOrPut(pkg) { linkedSetOf() }.addAll(declared)
						declared.forEach { t -> typeModule["$pkg.$t"] = module.name }
					}
					sources += SourceFile(module, file.relativeTo(java).path.removeSuffix(".java").replace(File.separatorChar, '.'), pkg, text)
				}
			}
			val sortedPkgs = packageModule.keys.sortedByDescending { it.length }
			fun resolveTargetModule(prefix: String, target: String): String? {
				typeModule["$prefix.$target"]?.let { return it }
				typeModule[prefix]?.let { return it }
				val matchedPkg = sortedPkgs.firstOrNull { prefix == it || prefix.startsWith("$it.") } ?: return null
				return packageModule[matchedPkg]
			}
			fun record(sourceMod: String, targetMod: String, fqn: String, relativeFile: String) {
				typeUsage.getOrPut(sourceMod) { linkedMapOf() }.getOrPut(targetMod) { linkedSetOf() }.add(fqn)
				fileUsage.getOrPut(sourceMod) { linkedMapOf() }.getOrPut(targetMod) { linkedSetOf() }.add(relativeFile)
				if (targetMod in baseModules) baseConsumers.getOrPut("$targetMod:$fqn") { linkedSetOf() }.add(sourceMod)
			}
			sources.forEach { (module, relative, ownPkg, text) ->
				val imports = IMPORT_REGEX.findAll(text).toList()
				val bodyTokens by lazy { TOKEN_REGEX.findAll(stripJavaComments(text)).map { it.value }.toSet() }
				imports.forEach { match ->
					val prefix = match.groupValues[1]
					val target = match.groupValues[2]
					if (target == "*") {
						val staticOwner = typeModule[prefix]
						if (staticOwner != null) {
							if (staticOwner != module.name) record(module.name, staticOwner, prefix, relative)
						} else {
							val knownTypes = packageTypes[prefix] ?: return@forEach
							knownTypes.forEach { t ->
								if (t in bodyTokens && t !in JAVA_KEYWORDS) {
									val targetModule = typeModule["$prefix.$t"] ?: packageModule[prefix] ?: return@forEach
									if (targetModule != module.name) record(module.name, targetModule, "$prefix.$t", relative)
								}
							}
						}
					} else if (target !in JAVA_KEYWORDS) {
						val targetModule = resolveTargetModule(prefix, target) ?: return@forEach
						if (targetModule != module.name) record(module.name, targetModule, "$prefix.$target", relative)
					}
				}
				if (ownPkg.isNotEmpty()) {
					packageTypes[ownPkg]?.forEach { t ->
						if (t in bodyTokens && t !in JAVA_KEYWORDS) {
							val ownerMod = typeModule["$ownPkg.$t"]
							if (ownerMod != null && ownerMod != module.name) record(module.name, ownerMod, "$ownPkg.$t", relative)
						}
					}
				}
			}
		}

		private fun computeWeak(): List<ActionEdge> = buildList {
			typeUsage.keys.sorted().forEach { source ->
				usageOf(source).keys.sorted().forEach { target ->
					if (!allowed("action1", source, target) || target !in directOf(source)) return@forEach
					val types = usageOf(source)[target].orEmpty()
					if (types.size <= weakLimit) add(ActionEdge(source, target, types.size.toString(), types.sorted(), fileUsage[source]?.get(target).orEmpty().sorted(), types.size))
				}
			}
		}.sortedWith(compareBy<ActionEdge> { it.numericCount }.thenBy { it.from }.thenBy { it.to })

		private fun computeRedundant(): List<ActionEdge> = byName.keys.sorted().flatMap { modName ->
			val module = byName.getValue(modName)
			(module.requires intersect transitiveReadability(modName)).sorted().filter { allowed("action2", modName, it) }.map { dep ->
				ActionEdge(modName, dep, "transitive", module.requires.filter { dep in byName[it]?.transitive.orEmpty() }.sorted())
			}
		}

		private fun computeUnused(): List<ActionEdge> = byName.keys.sorted().flatMap { modName ->
			val module = byName.getValue(modName)
			val usedMods = usageOf(modName).keys
			directOf(modName).filter { it in byName && it !in usedMods && allowed("action3", modName, it) }.sorted().map { dep ->
				val sourcesList = buildList {
					if (dep in module.requires) add("module-info: requires")
					if (dep in module.api) add("gradle: api")
					if (dep in module.implementation) add("gradle: implementation")
				}
				ActionEdge(modName, dep, "0 use", sourcesList)
			}
		}

		private fun computeExclusivity(): List<ActionEdge> {
			baseConsumers.forEach { (itemKey, consumers) ->
				if (consumers.size in 1..consumerLimit) lowConsumerTypes.getOrPut(itemKey.substringBefore(':')) { linkedMapOf() }.getOrPut(consumers.sorted()) { mutableListOf() }.add(itemKey.substringAfter(':'))
			}
			return buildList {
				sortedExclusivityGroups().forEach { (bMod, consumers, sortedTypes) ->
					consumers.forEach { c -> if (allowed("action4", bMod, c)) add(ActionEdge(bMod, c, sortedTypes.size.toString(), sortedTypes, numericCount = sortedTypes.size)) }
				}
			}
		}

		private fun discover(): List<Module> {
			val candidateDirs = reactor.childDirs.filter { it.name !in skipDirs }
			val allDirNames = candidateDirs.map { it.name }.toSet()
			return candidateDirs.mapNotNull { dir ->
				val jpmsName = jpmsModuleName(dir)
				val hasBuildFile = dir.buildFile.isFile || (dir / "build.gradle").isFile
				val hasSources = (dir / "src/main/java").isDirectory || (dir / "src/main/kotlin").isDirectory
				if (jpmsName == null && !(hasBuildFile && hasSources)) return@mapNotNull null
				val module = Module(dir.name, dir, jpmsName ?: dir.name)
				if (jpmsName != null) {
					val text = dir.moduleInfoFile.readUtf8()
					fun addRequires(regex: Regex, isTransitive: Boolean) {
						regex.findAll(text).forEach { match ->
							val target = match.groupValues[1]
							if (!target.startsWith("java.") && !target.startsWith("jdk.")) {
								module.requires += target
								if (isTransitive) module.transitive += target
							}
						}
					}
					addRequires(REQ_TRANS_REGEX, isTransitive = true)
					addRequires(REQ_PLAIN_REGEX, isTransitive = false)
				}
				listOf(ReactorConfig.FILE_BUILD, "build.gradle").forEach { fileName ->
					(dir / fileName).ifFile()?.let { buildFile ->
						val stripped = stripJavaComments(buildFile.readUtf8())
						stripped.lineSequence().forEach { line ->
							GRADLE_DEP_REGEX.findAll(line).forEach { match ->
								val target = match.groupValues[2].trimStart(':')
								if (match.groupValues[1] in setOf("api", "optionalApi", "compileOnlyApi")) module.api += target else module.implementation += target
							}
						}
						parseModuleHelperCalls(stripped).forEach { (helper, token) ->
							val resolved = resolveSiblingModuleNameOrNull(token, allDirNames, reactorName, callerName = dir.name) ?: return@forEach
							when (helper) {
								"apiModules", "optionalApiModules" -> module.api += resolved
								"implementationModules", "compileOnlyModules", "optionalModules" -> module.implementation += resolved
							}
						}
					}
				}
				module
			}
		}

		private fun walkReachable(seeds: Collection<String>, includeSeeds: Boolean, next: (String) -> Collection<String>): Set<String> {
			val result = linkedSetOf<String>()
			val seen = mutableSetOf<String>()
			val stack = seeds.toMutableList()
			while (stack.isNotEmpty()) {
				val current = stack.removeLast()
				if (!seen.add(current)) continue
				if (includeSeeds) result += current
				next(current).forEach { if (!includeSeeds) result += it; stack += it }
			}
			return result
		}

		private fun transitiveDeps(name: String): List<String> = walkReachable(directOf(name), includeSeeds = true, ::directOf).sorted()

		private fun transitiveReadability(name: String): Set<String> =
			byName[name]?.requires?.let { walkReachable(it, includeSeeds = false) { cur -> byName[cur]?.transitive.orEmpty() } }.orEmpty()

		private fun computeLevel(name: String, memo: MutableMap<String, Int>, visiting: MutableSet<String>): Int {
			memo[name]?.let { return it }
			if (!visiting.add(name)) return 0
			val deps = directOf(name)
			val level = if (deps.isEmpty()) 0 else 1 + (deps.maxOfOrNull { computeLevel(it, memo, visiting) } ?: -1)
			visiting.remove(name)
			memo[name] = level
			return level
		}

		private fun groupedSection(header: String, actionKey: String, edges: List<ActionEdge>, snippets: MutableMap<String, String>, formatLine: (ActionEdge) -> String): List<String> {
			val lines = mutableListOf(header)
			var currentMod: String? = null
			edges.forEach { e ->
				if (e.from != currentMod) { currentMod = e.from; lines.add("Module '${e.from}':") }
				val line = formatLine(e)
				lines.add(line)
				snippets["$actionKey:${e.from}->${e.to}"] = "Module '${e.from}':\n$line"
			}
			return lines
		}

		private fun buildSummaryAndSnippets(weak: List<ActionEdge>, redundant: List<ActionEdge>, unused: List<ActionEdge>): Pair<String, Map<String, String>> {
			val snippets = linkedMapOf<String, String>()
			val s1 = mutableListOf("--- [ACTION 1: WEAK DIRECT DEPENDENCIES (<= $weakLimit TYPES, EXPLICIT REQUIRES ONLY)] ---")
			weak.forEach { e ->
				val snippet = buildList {
					add("[${e.numericCount} TYPE USAGE(S)] ${e.from} -> ${e.to}")
					e.items.forEach { add("    - $it") }
					add("  Used in ${e.files.size} file(s):")
					e.files.take(5).forEach { add("      in $it") }
				}.joinToString("\n")
				snippets["action1:${e.from}->${e.to}"] = snippet
				s1.add("$snippet\n")
			}
			val s2 = groupedSection("--- [ACTION 2: REDUNDANT 'requires' IN module-info.java (ALREADY TRANSITIVE)] ---", "action2", redundant, snippets) { r ->
				"    - DROP: requires ${r.to}; (Supplied by: ${if (r.items.isNotEmpty()) r.items.csv() else "transitive upstream"})"
			}
			val s3 = groupedSection("--- [ACTION 3: UNUSED DECLARED DEPENDENCIES (ZERO COMPILE-TIME USAGE)] ---", "action3", unused, snippets) { u ->
				"    - REMOVE: ${u.to} [${u.items.csv()}]"
			}
			val s4 = mutableListOf("--- [ACTION 4: 'BASE' MODULE EXCLUSIVITY (CONSUMED BY <= $consumerLimit MODULE(S))] ---")
			sortedExclusivityGroups().forEach { (bMod, consumers, sortedTypes) ->
				val snippet = buildList {
					add("Base Module: $bMod -> Consumer(s): ${consumers.csv()}")
					sortedTypes.forEach { add("    - Migrate out: $it") }
				}.joinToString("\n")
				consumers.forEach { c -> snippets["action4:$bMod->$c"] = snippet }
				s4.add("$snippet\n")
			}
			val summary = buildString {
				append("================================================================================\n")
				append(" MODULAR TRIMMING & WEAK-EDGE AUDIT REPORT\n")
				append("================================================================================\n")
				append("Total Discovered Modules:    ${sortedModules.size}\n")
				append("Ignored/Resolved Pairs:      ${ignoredKeys.size}\n\n")
				append(s1.joinToString("\n")).append("\n\n")
				append(s2.joinToString("\n")).append("\n\n")
				append(s3.joinToString("\n")).append("\n\n")
				append(s4.joinToString("\n")).append("\n")
			}
			return summary to snippets
		}

		private fun writeDot(file: File, graphName: String, edges: List<ActionEdge>, labelOverride: String? = null, simpleNames: Boolean = false) {
			file.writeUtf8(buildString {
				append("digraph $graphName {\n  rankdir=LR;\n")
				edges.forEach { e ->
					val tooltip = e.items.joinToString("\\n") { if (simpleNames) it.substringAfterLast('.') else it }
					append("  \"${e.from}\" -> \"${e.to}\" [label=\"${labelOverride ?: e.countLabel}\", tooltip=\"$tooltip\"];\n")
				}
				append("}\n")
			})
		}

		private fun writeHierarchy(file: File) {
			val levelGroups = levels.entries.groupBy({ it.value }, { it.key }).toSortedMap()
			file.writeUtf8(buildString {
				append("digraph ModuleHierarchy {\n  rankdir=TB;\n  nodesep=0.5;\n  ranksep=1.0;\n")
				append("  node [shape=box, style=\"rounded,filled\", fontname=\"Helvetica\", fontsize=10, fillcolor=\"#FFFFFF\", color=\"#B0BEC5\"];\n")
				append("  edge [fontname=\"Helvetica\", fontsize=8, color=\"#78909C\", arrowsize=0.7];\n\n")
				levelGroups.forEach { (lvl, mods) ->
					append("  subgraph level_$lvl {\n    rank=same;\n")
					mods.sorted().forEach { mod ->
						val color = if (lvl == 0) "#E8F5E9" else if (isBaseModule(mod)) "#FFF3E0" else "#FFFFFF"
						val border = if (lvl == 0) "#4CAF50" else "#B0BEC5"
						append("    \"$mod\" [label=\"${mod.replace("$basePkg.", "")}\\n[Tier $lvl]\", fillcolor=\"$color\", color=\"$border\"];\n")
					}
					append("  }\n")
				}
				sortedModules.forEach { m -> directOf(m.name).sorted().forEach { tgt -> append("  \"${m.name}\" -> \"$tgt\";\n") } }
				append("}\n")
			})
		}

		private fun actionPayload(title: String, dotFile: String, edges: List<ActionEdge>): Map<String, Any> =
			linkedMapOf("title" to title, "dot_file" to dotFile, "edges" to edges.map(ActionEdge::toJsonMap))

		private fun writeBundle(file: File, snippets: Map<String, String>, weak: List<ActionEdge>, redundant: List<ActionEdge>, unused: List<ActionEdge>, exclusivity: List<ActionEdge>, transitive: Map<String, List<String>>) {
			val payload = linkedMapOf<String, Any?>(
				"parameters" to linkedMapOf("max_weak_types" to weakLimit, "max_consumers" to consumerLimit, "base_keywords" to keywords.csv(",")),
				"snippets" to snippets,
				"ignored" to ignoredKeys.sorted(),
				"hierarchy" to linkedMapOf(
					"modules" to sortedModules.map { linkedMapOf("name" to it.name, "level" to (levels[it.name] ?: 0), "direct_deps_count" to directOf(it.name).size, "is_base" to isBaseModule(it.name)) },
					"direct_deps" to sortedModules.associate { it.name to directOf(it.name).sorted() },
					"transitive_deps" to transitive,
					"module_levels" to levels,
					"type_usages" to typeUsage.toSortedMap().mapValues { (_, targets) -> targets.toSortedMap().mapValues { (_, types) -> types.sorted() } }
				),
				"actions" to linkedMapOf(
					"action1" to actionPayload("Action 1: Weak Dependencies", "action1_weak_dependencies.dot", weak),
					"action2" to actionPayload("Action 2: Redundant Transitives", "action2_redundant_transitives.dot", redundant),
					"action3" to actionPayload("Action 3: Unused Dependencies", "action3_unused_dependencies.dot", unused),
					"action4" to actionPayload("Action 4: Module Exclusivity", "action4_module_exclusivity.dot", exclusivity)
				)
			)
			file.writeUtf8("window.COUPLING_BASE_PACKAGE = ${JsonOutput.toJson(basePkg)};\nwindow.COUPLING_DATA = ${JsonOutput.toJson(payload)};\n")
		}
	}

	companion object {
		const val REPORT_DIR = "build/reports/coupling"
		const val IGNORED_FILE = "ignored_entries.txt"
		const val VIEWER_FILE = "coupling_viewer.html"

		internal fun readIgnoredEntries(file: File): Set<String> = file.ifFile()?.readUtf8()?.nonBlankLines("#")?.toSet().orEmpty()

		private val LIST_COMPARATOR = Comparator<List<String>> { a, b ->
			for (i in 0 until minOf(a.size, b.size)) {
				val cmp = a[i].compareTo(b[i])
				if (cmp != 0) return@Comparator cmp
			}
			a.size.compareTo(b.size)
		}

		private val JAVA_KEYWORDS = setOf("class", "for", "while", "if", "else", "switch", "case", "default", "break", "continue", "return", "try", "catch", "finally", "throw", "throws", "new", "this", "super", "instanceof", "package", "import", "public", "protected", "private", "abstract", "static", "final", "native", "strictfp", "transient", "volatile", "synchronized", "interface", "void", "enum", "record", "permits", "sealed", "non-sealed", "yield", "var")
		private val REQ_TRANS_REGEX = Regex("""(?m)^\s*requires\s+transitive\s+([a-zA-Z0-9_.-]+);""")
		private val REQ_PLAIN_REGEX = Regex("""(?m)^\s*requires\s+(?:static\s+)?([a-zA-Z0-9_.-]+);""")
		private val GRADLE_DEP_REGEX = Regex("""\b(api|implementation|optionalApi|optionalImplementation|compileOnly|compileOnlyApi)\s*(?:\(\s*)?(?:project\s*\(\s*(?:path\s*=\s*)?)?['"](?::)?([a-zA-Z0-9_.-]+)['"]""")
		private val PACKAGE_REGEX = Regex("""(?m)^\s*package\s+([a-zA-Z0-9_.]+);""")
		private val TYPE_DECL_REGEX = Regex("""\b(?:class|interface|enum|record|@interface)\s+([A-Z][A-Za-z0-9_]*)\b""")
		private val IMPORT_REGEX = Regex("""(?m)^\s*import\s+(?:static\s+)?([a-zA-Z0-9_.]+)\.([A-Za-z0-9_*]+);""")
		private val TOKEN_REGEX = Regex("""\b[A-Za-z0-9_]+\b""")
	}
}

/// Serves the generated coupling viewer over a loopback HTTP server.
abstract class CouplingUiTask : DefaultTask() {
	@get:Internal lateinit var rootDir: File
	@get:Input var port: String = ""

	@Option(option = "port", description = "Loopback HTTP port; 0 picks a free port.")
	fun setPortOption(value: String) { port = value }

	@TaskAction
	fun serve() {
		val rawPort = port.trimmedOrNull() ?: failMissingSetting(ReactorConfig.KEY_COUPLING_UI_PORT, "couplingUi", "${ReactorConfig.KEY_COUPLING_UI_PORT}=8080", "--port=<N> / -P${ReactorConfig.KEY_COUPLING_UI_PORT}=<N>")
		val parsedPort = parseBoundedInt(rawPort, "coupling UI port", min = 0, max = 65535)
		val report = rootDir / CouplingReportTask.REPORT_DIR
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", parsedPort), 0)
		server.createContext("/") { exchange -> handle(exchange, report) }
		server.start()
		logger.lifecycle("Coupling viewer: http://127.0.0.1:${server.address.port}/${CouplingReportTask.VIEWER_FILE}")
		logger.lifecycle("Press Ctrl-C to stop.")
		Thread.currentThread().join()
	}

	private fun parseJsonBody(exchange: HttpExchange): JsonDocument =
		exchange.requestBody.readUtf8().trim().let { if (it.isEmpty()) JsonDocument.create() else JsonDocument.parse(it) }

	private fun handle(exchange: HttpExchange, report: File) {
		val path = exchange.requestURI.path
		try {
			if (exchange.requestMethod == "POST" && (path == "/api/ignore" || path == "/api/run")) {
				val payload = parseJsonBody(exchange)
				if (path == "/api/ignore") {
					payload.string("entry")?.let { entry ->
						val ignoredFile = report / CouplingReportTask.IGNORED_FILE
						if (entry !in CouplingReportTask.readIgnoredEntries(ignoredFile)) { ignoredFile.parentFile?.ensureDir(); ignoredFile.appendText("$entry\n") }
					}
				}
				runAnalysis(payload.string("max_weak_types", "3"), payload.string("max_consumers", "1"), payload.string("base_keywords"))
				respond(exchange, 200, "application/json", """{"status":"ok"}""")
			} else {
				val relative = URLDecoder.decode(path.removePrefix("/"), Charsets.UTF_8).ifBlank { CouplingReportTask.VIEWER_FILE }
				val file = (report / relative).canonicalFile
				if (!file.toPath().startsWith(report.canonicalFile.toPath()) || !file.isFile) respond(exchange, 404, "text/plain", "not found")
				else respond(exchange, 200, mime(file.name), file.readBytes())
			}
		} catch (e: Exception) {
			respond(exchange, 500, "text/plain", e.message ?: "error")
		}
	}

	private fun runAnalysis(weak: String, consumers: String, keywords: String?) {
		val command = listOfNotNull(wrapperFile(rootDir).path, "-p", rootDir.path, "--console=plain", "analyzeCoupling", "--max-weak-types=$weak", "--max-consumers=$consumers", keywords?.let { "--base-keywords=$it" })
		runCommandOrFail(rootDir, command, inheritIo = true, label = "analyzeCoupling")
	}

	private fun respond(exchange: HttpExchange, status: Int, type: String, body: String) = respond(exchange, status, type, body.utf8Bytes())

	private fun respond(exchange: HttpExchange, status: Int, type: String, body: ByteArray) {
		exchange.responseHeaders.add("Content-Type", type)
		exchange.sendResponseHeaders(status, body.size.toLong())
		exchange.responseBody.use { it.write(body) }
	}

	private fun mime(name: String) = when (name.substringAfterLast('.')) {
		"html" -> "text/html; charset=utf-8"
		"js" -> "application/javascript; charset=utf-8"
		"css" -> "text/css; charset=utf-8"
		"json" -> "application/json"
		"dot" -> "text/vnd.graphviz"
		else -> "application/octet-stream"
	}
}
