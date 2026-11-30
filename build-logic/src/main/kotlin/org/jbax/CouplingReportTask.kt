package org.jbax

import groovy.json.*
import org.gradle.api.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import java.io.*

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

	private data class ActionEdge(
		val from: String,
		val to: String,
		val countLabel: String,
		val items: List<String>,
		val files: List<String> = emptyList(),
		val numericCount: Int = 0
	) {
		fun toJsonMap(): Map<String, Any> = linkedMapOf(
			"from" to from, "to" to to, "count" to countLabel, "types" to items, "files" to files
		)
	}

	@TaskAction
	fun analyze() {
		val report = outputValue?.takeIf { it.isNotBlank() }?.let { resolvePath(rootDir, it) } ?: File(rootDir, REPORT_DIR)
		val ignoredFile = File(report, IGNORED_FILE)
		if (!ignoredFile.isFile) {
			ignoredFile.parentFile.mkdirs()
			ignoredFile.writeText("")
		}
		val run = CouplingRun(
			reactor = modulesDir ?: rootDir.parentFile,
			report = report,
			ignoredKeys = ignoredFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet(),
			weakLimit = maxWeakTypesValue?.toIntOrNull() ?: 3,
			consumerLimit = maxConsumersValue?.toIntOrNull() ?: 1,
			keywords = parseCsvList(baseKeywordsValue ?: "base,common,core,util").map { it.lowercase() },
			basePkg = basePackage,
			skipDirs = (ignoredDirs ?: reactorIgnoredDirectories) + "_archive"
		)
		run.execute()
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
		private val skipDirs: Set<String>
	) {
		private val modules = discover()
		private val sortedModules = modules.sortedBy { it.name }
		private val byName = modules.associateBy { it.name }
		private val direct: Map<String, Set<String>>
		private val typeUsage = mutableMapOf<String, MutableMap<String, MutableSet<String>>>()
		private val fileUsage = mutableMapOf<String, MutableMap<String, MutableSet<String>>>()
		private val baseConsumers = mutableMapOf<String, MutableSet<String>>()
		private val snippets = linkedMapOf<String, String>()
		private val levels = linkedMapOf<String, Int>()
		private val lowConsumerTypes = sortedMapOf<String, MutableMap<List<String>, MutableList<String>>>()

		init {
			if (modules.isEmpty()) throw GradleException("No JPMS modules found under $reactor")
			val byDir = modules.associateBy { it.dirName }
			fun normalize(target: MutableSet<String>) {
				val mapped = target.map { byDir[it]?.name ?: it }
				target.clear()
				target.addAll(mapped)
			}
			modules.forEach { m -> normalize(m.api); normalize(m.implementation) }
			direct = modules.associate { m -> m.name to (m.requires + m.api + m.implementation).filter { it in byName && it != m.name }.toSet() }
		}

		fun execute() {
			scanJavaUsages()
			val weak = computeWeak()
			val redundant = computeRedundant()
			val unused = computeUnused()
			val exclusivity = computeExclusivity()
			sortedModules.forEach { m -> levels[m.name] = computeLevel(m.name, mutableMapOf(), mutableSetOf()) }
			val transitiveDeps = sortedModules.associate { it.name to transitiveDeps(it.name) }

			report.mkdirs()
			File(report, "coupling_summary.txt").writeText(buildSummaryAndSnippets(weak, redundant, unused))
			writeDot(File(report, "action1_weak_dependencies.dot"), "WeakDependencies", weak) { it.items.joinToString("\\n") { t -> t.substringAfterLast('.') } }
			writeDot(File(report, "action2_redundant_transitives.dot"), "RedundantTransitives", redundant) { it.items.joinToString("\\n") }
			writeDot(File(report, "action3_unused_dependencies.dot"), "UnusedDependencies", unused, labelOverride = "unused") { it.items.joinToString("\\n") }
			writeDot(File(report, "action4_module_exclusivity.dot"), "ModuleExclusivity", exclusivity) { it.items.joinToString("\\n") { t -> t.substringAfterLast('.') } }
			writeHierarchy(File(report, "module_hierarchy.dot"))
			writeBundle(File(report, "coupling_data.js"), weak, redundant, unused, exclusivity, transitiveDeps)
			javaClass.getResourceAsStream("/org/jbax/coupling/viewer.html")?.use { input ->
				File(report, VIEWER_FILE).outputStream().use { input.copyTo(it) }
			}
		}

		private fun allowed(action: String, from: String, to: String): Boolean =
			"$action:$from->$to" !in ignoredKeys && "$from->$to" !in ignoredKeys

		private fun scanJavaUsages() {
			val packageTypes = mutableMapOf<String, MutableSet<String>>()
			val packageModule = linkedMapOf<String, String>()
			val baseModules = modules.filter { m -> keywords.any { it in m.name.lowercase() } }.map { it.name }.toSet()
			val sources = mutableListOf<Triple<Module, File, File>>()
			sortedModules.forEach { module ->
				val java = File(module.dir, "src/main/java")
				if (!java.isDirectory) return@forEach
				java.walkTopDown()
					.filter { it.isFile && it.name.endsWith(".java") && it.name != "module-info.java" }
					.sortedBy { it.path }
					.forEach { file ->
						val text = file.readText()
						val pkg = PACKAGE_REGEX.find(text)?.groupValues?.get(1).orEmpty()
						if (pkg.isNotEmpty()) {
							packageModule[pkg] = module.name
							val declared = TYPE_DECL_REGEX.findAll(COMMENT_REGEX.replace(text, " ")).map { it.groupValues[1] }.filter { it !in JAVA_KEYWORDS }
							packageTypes.getOrPut(pkg) { linkedSetOf() }.addAll(declared)
						}
						sources += Triple(module, java, file)
					}
			}
			val sortedPkgs = packageModule.keys.sortedByDescending { it.length }
			fun record(sourceMod: String, targetMod: String, fqn: String, relativeFile: String) {
				typeUsage.getOrPut(sourceMod) { linkedMapOf() }.getOrPut(targetMod) { linkedSetOf() }.add(fqn)
				fileUsage.getOrPut(sourceMod) { linkedMapOf() }.getOrPut(targetMod) { linkedSetOf() }.add(relativeFile)
				if (targetMod in baseModules) baseConsumers.getOrPut("$targetMod:$fqn") { linkedSetOf() }.add(sourceMod)
			}
			sources.forEach { (module, java, file) ->
				val text = file.readText()
				val relative = file.relativeTo(java).path.removeSuffix(".java").replace(File.separatorChar, '.')
				val bodyTokens = TOKEN_REGEX.findAll(text).map { it.value }.toSet()
				IMPORT_REGEX.findAll(text).forEach { match ->
					val prefix = match.groupValues[1]
					val target = match.groupValues[2]
					if (target == "*") {
						val knownTypes = packageTypes[prefix] ?: return@forEach
						val targetModule = packageModule[prefix] ?: return@forEach
						if (targetModule == module.name) return@forEach
						knownTypes.forEach { t ->
							if (t in bodyTokens && t !in JAVA_KEYWORDS) record(module.name, targetModule, "$prefix.$t", relative)
						}
					} else if (target !in JAVA_KEYWORDS) {
						val matchedPkg = sortedPkgs.firstOrNull { prefix == it || prefix.startsWith("$it.") } ?: return@forEach
						val targetModule = packageModule[matchedPkg] ?: return@forEach
						if (targetModule != module.name) record(module.name, targetModule, "$prefix.$target", relative)
					}
				}
			}
		}

		private fun computeWeak(): List<ActionEdge> = buildList {
			typeUsage.keys.sorted().forEach { source ->
				typeUsage[source].orEmpty().keys.sorted().forEach { target ->
					if (!allowed("action1", source, target) || target !in direct[source].orEmpty()) return@forEach
					val types = typeUsage[source]?.get(target).orEmpty()
					if (types.size <= weakLimit) {
						add(ActionEdge(source, target, types.size.toString(), types.sorted(), fileUsage[source]?.get(target).orEmpty().sorted(), types.size))
					}
				}
			}
		}.sortedWith(compareBy<ActionEdge> { it.numericCount }.thenBy { it.from }.thenBy { it.to })

		private fun computeRedundant(): List<ActionEdge> = byName.keys.sorted().flatMap { modName ->
			val module = byName.getValue(modName)
			val inherited = transitiveReadability(modName)
			(module.requires intersect inherited).sorted()
				.filter { allowed("action2", modName, it) }
				.map { dep ->
					val providers = module.requires.filter { dep in byName[it]?.transitive.orEmpty() }.sorted()
					ActionEdge(modName, dep, "transitive", providers)
				}
		}

		private fun computeUnused(): List<ActionEdge> = byName.keys.sorted().flatMap { modName ->
			val module = byName.getValue(modName)
			val usedMods = typeUsage[modName].orEmpty().keys
			direct[modName].orEmpty()
				.filter { it in byName && it !in usedMods && allowed("action3", modName, it) }
				.sorted()
				.map { dep ->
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
				if (consumers.size in 1..consumerLimit) {
					lowConsumerTypes.getOrPut(itemKey.substringBefore(':')) { linkedMapOf() }
						.getOrPut(consumers.sorted()) { mutableListOf() }
						.add(itemKey.substringAfter(':'))
				}
			}
			return buildList {
				lowConsumerTypes.forEach { (bMod, groups) ->
					groups.entries.sortedWith(compareBy(LIST_COMPARATOR) { it.key }).forEach { (consumers, types) ->
						val sortedTypes = types.sorted()
						consumers.forEach { c ->
							if (allowed("action4", bMod, c)) add(ActionEdge(bMod, c, sortedTypes.size.toString(), sortedTypes, numericCount = sortedTypes.size))
						}
					}
				}
			}
		}

		private fun discover(): List<Module> = reactor.listFiles().orEmpty()
			.filter { it.isDirectory && it.name !in skipDirs }
			.mapNotNull { dir ->
				val name = jpmsModuleName(dir) ?: return@mapNotNull null
				val text = File(dir, ReactorConfig.FILE_MODULE_INFO).readText()
				val module = Module(dir.name, dir, name)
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
				listOf(ReactorConfig.FILE_BUILD, "build.gradle").forEach { fileName ->
					File(dir, fileName).takeIf { it.isFile }?.readLines()?.forEach { line ->
						val trimmed = line.trim()
						if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) return@forEach
						GRADLE_DEP_REGEX.findAll(line).forEach { match ->
							val target = match.groupValues[2].trimStart(':')
							if (match.groupValues[1] == "api") module.api += target else module.implementation += target
						}
					}
				}
				module
			}

		private fun transitiveDeps(name: String): List<String> {
			val result = linkedSetOf<String>()
			val stack = direct[name].orEmpty().toMutableList()
			while (stack.isNotEmpty()) {
				val current = stack.removeLast()
				if (result.add(current)) stack += direct[current].orEmpty()
			}
			return result.sorted()
		}

		private fun transitiveReadability(name: String): Set<String> {
			val result = linkedSetOf<String>()
			val stack = byName[name]?.requires?.toMutableList() ?: return result
			val seen = mutableSetOf<String>()
			while (stack.isNotEmpty()) {
				val current = stack.removeLast()
				if (!seen.add(current)) continue
				byName[current]?.transitive?.forEach { result += it; stack += it }
			}
			return result
		}

		private fun computeLevel(name: String, memo: MutableMap<String, Int>, visiting: MutableSet<String>): Int {
			memo[name]?.let { return it }
			if (!visiting.add(name)) return 0
			val deps = direct[name].orEmpty()
			val level = if (deps.isEmpty()) 0 else 1 + (deps.maxOfOrNull { computeLevel(it, memo, visiting) } ?: -1)
			visiting.remove(name)
			memo[name] = level
			return level
		}

		private fun groupedSection(header: String, actionKey: String, edges: List<ActionEdge>, formatLine: (ActionEdge) -> String): List<String> {
			val lines = mutableListOf(header)
			var currentMod: String? = null
			edges.forEach { e ->
				if (e.from != currentMod) {
					currentMod = e.from
					lines.add("Module '${e.from}':")
				}
				val line = formatLine(e)
				lines.add(line)
				snippets["$actionKey:${e.from}->${e.to}"] = "Module '${e.from}':\n$line"
			}
			return lines
		}

		private fun buildSummaryAndSnippets(weak: List<ActionEdge>, redundant: List<ActionEdge>, unused: List<ActionEdge>): String {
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
			val s2 = groupedSection("--- [ACTION 2: REDUNDANT 'requires' IN module-info.java (ALREADY TRANSITIVE)] ---", "action2", redundant) { r ->
				val provStr = if (r.items.isNotEmpty()) r.items.joinToString(", ") else "transitive upstream"
				"    - DROP: requires ${r.to}; (Supplied by: $provStr)"
			}
			val s3 = groupedSection("--- [ACTION 3: UNUSED DECLARED DEPENDENCIES (ZERO COMPILE-TIME USAGE)] ---", "action3", unused) { u ->
				"    - REMOVE: ${u.to} [${u.items.joinToString(", ")}]"
			}
			val s4 = mutableListOf("--- [ACTION 4: 'BASE' MODULE EXCLUSIVITY (CONSUMED BY <= $consumerLimit MODULE(S))] ---")
			lowConsumerTypes.forEach { (bMod, groups) ->
				groups.entries.sortedWith(compareBy(LIST_COMPARATOR) { it.key }).forEach { (consumers, types) ->
					val snippet = buildList {
						add("Base Module: $bMod -> Consumer(s): ${consumers.joinToString(", ")}")
						types.sorted().forEach { add("    - Migrate out: $it") }
					}.joinToString("\n")
					consumers.forEach { c -> snippets["action4:$bMod->$c"] = snippet }
					s4.add("$snippet\n")
				}
			}
			return buildString {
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
		}

		private fun writeDot(file: File, graphName: String, edges: List<ActionEdge>, labelOverride: String? = null, tooltip: (ActionEdge) -> String) {
			file.writeText(buildString {
				append("digraph $graphName {\n  rankdir=LR;\n")
				edges.forEach { e ->
					append("  \"${e.from}\" -> \"${e.to}\" [label=\"${labelOverride ?: e.countLabel}\", tooltip=\"${tooltip(e)}\"];\n")
				}
				append("}\n")
			})
		}

		private fun writeHierarchy(file: File) {
			val levelGroups = levels.entries.groupBy({ it.value }, { it.key }).toSortedMap()
			file.writeText(buildString {
				append("digraph ModuleHierarchy {\n  rankdir=TB;\n  nodesep=0.5;\n  ranksep=1.0;\n")
				append("  node [shape=box, style=\"rounded,filled\", fontname=\"Helvetica\", fontsize=10, fillcolor=\"#FFFFFF\", color=\"#B0BEC5\"];\n")
				append("  edge [fontname=\"Helvetica\", fontsize=8, color=\"#78909C\", arrowsize=0.7];\n\n")
				levelGroups.forEach { (lvl, mods) ->
					append("  subgraph level_$lvl {\n    rank=same;\n")
					mods.sorted().forEach { mod ->
						val shortName = mod.replace("$basePkg.", "")
						val color = if (lvl == 0) "#E8F5E9" else if (keywords.any { it in mod.lowercase() }) "#FFF3E0" else "#FFFFFF"
						val border = if (lvl == 0) "#4CAF50" else "#B0BEC5"
						append("    \"$mod\" [label=\"$shortName\\n[Tier $lvl]\", fillcolor=\"$color\", color=\"$border\"];\n")
					}
					append("  }\n")
				}
				sortedModules.forEach { m ->
					direct[m.name].orEmpty().sorted().forEach { tgt -> append("  \"${m.name}\" -> \"$tgt\";\n") }
				}
				append("}\n")
			})
		}

		private fun actionPayload(title: String, dotFile: String, edges: List<ActionEdge>): Map<String, Any> =
			linkedMapOf("title" to title, "dot_file" to dotFile, "edges" to edges.map(ActionEdge::toJsonMap))

		private fun writeBundle(
			file: File,
			weak: List<ActionEdge>,
			redundant: List<ActionEdge>,
			unused: List<ActionEdge>,
			exclusivity: List<ActionEdge>,
			transitive: Map<String, List<String>>
		) {
			val payload = linkedMapOf<String, Any?>(
				"parameters" to linkedMapOf("max_weak_types" to weakLimit, "max_consumers" to consumerLimit, "base_keywords" to keywords.joinToString(",")),
				"snippets" to snippets,
				"ignored" to ignoredKeys.sorted(),
				"hierarchy" to linkedMapOf(
					"modules" to sortedModules.map {
						linkedMapOf("name" to it.name, "level" to (levels[it.name] ?: 0), "direct_deps_count" to direct[it.name].orEmpty().size, "is_base" to keywords.any { k -> k in it.name.lowercase() })
					},
					"direct_deps" to sortedModules.associate { it.name to direct[it.name].orEmpty().sorted() },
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
			file.writeText("window.COUPLING_BASE_PACKAGE = ${JsonOutput.toJson(basePkg)};\nwindow.COUPLING_DATA = ${JsonOutput.toJson(payload)};\n")
		}
	}

	companion object {
		const val REPORT_DIR = "build/reports/coupling"
		const val IGNORED_FILE = "ignored_entries.txt"
		const val VIEWER_FILE = "coupling_viewer.html"

		private val LIST_COMPARATOR = Comparator<List<String>> { a, b ->
			val min = minOf(a.size, b.size)
			for (i in 0 until min) {
				val cmp = a[i].compareTo(b[i])
				if (cmp != 0) return@Comparator cmp
			}
			a.size.compareTo(b.size)
		}

		private val JAVA_KEYWORDS = setOf(
			"class", "for", "while", "if", "else", "switch", "case", "default", "break", "continue",
			"return", "try", "catch", "finally", "throw", "throws", "new", "this", "super", "instanceof",
			"package", "import", "public", "protected", "private", "abstract", "static", "final", "native",
			"strictfp", "transient", "volatile", "synchronized", "interface", "void", "enum", "record",
			"permits", "sealed", "non-sealed", "yield", "var"
		)

		private val REQ_TRANS_REGEX = Regex("""(?m)^\s*requires\s+transitive\s+([a-zA-Z0-9_.-]+);""")
		private val REQ_PLAIN_REGEX = Regex("""(?m)^\s*requires\s+(?:static\s+)?([a-zA-Z0-9_.-]+);""")
		private val GRADLE_DEP_REGEX = Regex("""(api|implementation)\s*(?:\(\s*)?(?:project\s*\(\s*(?:path\s*=\s*)?)?['"](?::)?([a-zA-Z0-9_.-]+)['"]""")
		private val PACKAGE_REGEX = Regex("""(?m)^\s*package\s+([a-zA-Z0-9_.]+);""")
		private val TYPE_DECL_REGEX = Regex("""\b(?:class|interface|enum|record|@interface)\s+([A-Z][A-Za-z0-9_]*)\b""")
		private val COMMENT_REGEX = Regex("""(?s)/\*.*?\*/|//[^\n]*""")
		private val IMPORT_REGEX = Regex("""(?m)^\s*import\s+(?:static\s+)?([a-zA-Z0-9_.]+)\.([A-Za-z0-9_*]+);""")
		private val TOKEN_REGEX = Regex("""\b[A-Za-z0-9_]+\b""")
	}
}
