package org.jbax.plan

import org.jbax.*
import org.jbax.view.*
import java.io.*
import java.time.*

/// One repository that must be checked out to build a plan.
data class PlanParticipant(val name: String, val kind: String, val repo: String, val git: Boolean, val module: String? = null) {
	internal fun toJsonDocument(includeModule: Boolean = false): JsonDocument = JsonDocument.create()
		.set(FIELD_NAME, name)
		.set(FIELD_KIND, kind)
		.set(FIELD_REPO, repo)
		.set("git", git)
		.apply { if (includeModule) setIfNotNull(FIELD_MODULE, module) }
}

/// Deterministic, serializable result of a reactor view plan.
data class ReactorViewPlan(
	val view: String,
	val targets: List<String>,
	val mode: String,
	val modules: List<String>,
	val edges: Map<String, List<String>>,
	val order: List<String>,
	val cycles: List<List<String>>,
	val participants: List<PlanParticipant>,
	val unversioned: List<String>,
	val planHash: String,
	val schema: Int = SCHEMA
) {
	fun toJson(): String = JsonDocument.create()
		.set(FIELD_SCHEMA, schema)
		.set(FIELD_VIEW, view)
		.set(FIELD_TARGETS, targets)
		.set(FIELD_MODE, mode)
		.set(FIELD_MODULES, modules)
		.setObject("edges") { edges.toSortedMap().forEach { (key, values) -> set(key, values.sorted()) } }
		.set(FIELD_ORDER, order)
		.set(FIELD_CYCLES, cycles)
		.set(FIELD_PARTICIPANTS, participants.map { it.toJsonDocument() })
		.set("unversioned", unversioned)
		.set(FIELD_PLAN_HASH, planHash)
		.render()

	companion object {
		const val SCHEMA = 1
	}
}

/// Manifest written by `createView` for a shared plain view.
data class PlainViewManifest(
	val view: String,
	val targets: List<String>,
	val mode: String,
	val modulesDir: String,
	val modules: List<String>,
	val participants: List<PlanParticipant> = emptyList(),
	val order: List<String>,
	val cycles: List<List<String>>,
	val planHash: String,
	val createdAt: String = OffsetDateTime.now().toString(),
	val kind: String = ReactorViewKind.SHARED.id,
	val schema: Int = ReactorViewPlan.SCHEMA
) {
	fun toJson(): String = JsonDocument.create()
		.set(FIELD_SCHEMA, schema)
		.set(FIELD_KIND, kind)
		.set(FIELD_VIEW, view)
		.set(FIELD_TARGETS, targets)
		.set(FIELD_MODE, mode)
		.set(FIELD_MODULES_DIR, modulesDir)
		.set(FIELD_MODULES, modules)
		.set(FIELD_PARTICIPANTS, participants.map { it.toJsonDocument(includeModule = true) })
		.set(FIELD_ORDER, order)
		.set(FIELD_CYCLES, cycles)
		.set(FIELD_PLAN_HASH, planHash)
		.set(FIELD_CREATED_AT, createdAt)
		.render()
}

/// `release-dependencies.toml` committed with a module release tag.
data class ReleaseManifest(
	val module: String,
	val version: String,
	val jdk: Int,
	val tag: String,
	val parent: String,
	val dependencies: Map<String, String>,
	val testDependencies: Map<String, String> = emptyMap(),
	val tagFormat: String? = null
) {
	init {
		require(module.isNotBlank()) { "release module is blank" }
		require(version.isNotBlank()) { "release version is blank" }
		val expectedTag = GitRepo.releaseTag(module, jdk, version, tagFormat)
		require(tag == expectedTag) { "release tag '$tag' does not match module/jdk/version (expected '$expectedTag')" }
		require(dependencies.keys.none { it == module }) { "release manifest cannot depend on itself" }
		require(testDependencies.keys.none { it == module || it in dependencies }) { "release manifest testDependencies cannot duplicate module or main dependencies" }
		require('-' !in version) { "release version '$version' must not carry a qualifier" }
	}

	fun toToml(): String = TomlDocument.create()
		.section("release")
		.set("module", module)
		.set("version", version)
		.set("jdk", jdk)
		.set("tag", tag)
		.setIfNotBlank("tagFormat", tagFormat)
		.set("parent", parent)
		.section("dependencies")
		.setAll(dependencies)
		.apply { if (testDependencies.isNotEmpty()) section("test-dependencies").setAll(testDependencies) }
		.render()
}

/// Module metadata supplied by the Gradle adapter to the pure planner.
data class PlanModule(val name: String, val repo: File, val nestedBuild: Boolean = false, val hasGit: Boolean = true)

object ReactorViewPlanner {
	const val MODE_DEPENDENCIES = "dependencies"
	const val MODE_DEPENDENTS = "dependents"

	/// Computes the closure, deterministic order, participants, and content hash.
	fun plan(view: String, targets: List<String>, mode: String, allModules: List<PlanModule>, dependencies: Map<String, Set<String>>): ReactorViewPlan {
		require(mode == MODE_DEPENDENCIES || mode == MODE_DEPENDENTS) { "Unknown plan mode '$mode' (expected $MODE_DEPENDENCIES or $MODE_DEPENDENTS)." }
		require(targets.isNotEmpty()) { "A plan needs at least one target module." }

		val byName = allModules.associateBy { it.name }
		val known = byName.keys
		val unknownTargets = targets.filter { it !in known }
		require(unknownTargets.isEmpty()) { "Unknown target module(s): ${unknownTargets.csv()}. Available: ${known.sorted().csv()}" }
		val direct = known.associateWith { module -> dependencies[module].orEmpty().filter { it in known && it != module }.toSet() }
		val reverse = known.associateWith { module -> direct.filterValues { module in it }.keys }

		val closure = LinkedHashSet<String>()
		fun walk(seeds: Iterable<String>, next: (String) -> Iterable<String>) {
			val pending = ArrayDeque<String>().apply { seeds.forEach(::add) }
			val visited = mutableSetOf<String>()
			while (pending.isNotEmpty()) {
				val module = pending.removeFirst()
				if (!visited.add(module) || module !in known) continue
				closure.add(module)
				next(module).sorted().forEach { if (it !in visited) pending.add(it) }
			}
		}
		walk(targets) { if (mode == MODE_DEPENDENTS) reverse.getValue(it) else direct.getValue(it) }
		walk(closure.toList()) { direct.getValue(it) }

		val modules = closure.sorted()
		val moduleSet = modules.toSet()
		val edges = modules.associateWith { module -> direct.getValue(module).filter { it in moduleSet }.sorted() }
		val (order, cycles) = orderedWithCycles(modules, edges)
		val participants = modules.map { module ->
			val entry = byName.getValue(module)
			PlanParticipant(module, if (entry.nestedBuild) ViewParticipant.KIND_NESTED_BUILD else ViewParticipant.KIND_MODULE, entry.repo.absolutePath, entry.hasGit)
		}
		val unversioned = participants.filterNot { it.git }.map { it.name }
		val hash = planHash(view, targets, mode, modules, edges, order, cycles, participants, unversioned)
		return ReactorViewPlan(view, targets.distinct(), mode, modules, edges, order, cycles, participants, unversioned, hash)
	}

	private fun orderedWithCycles(modules: List<String>, edges: Map<String, List<String>>): Pair<List<String>, List<List<String>>> {
		val index = HashMap<String, Int>()
		val low = HashMap<String, Int>()
		val onStack = HashSet<String>()
		val stack = ArrayDeque<String>()
		val components = mutableListOf<List<String>>()
		var next = 0

		fun strongConnect(node: String) {
			index[node] = next
			low[node] = next++
			stack.addLast(node)
			onStack.add(node)
			for (dep in edges.getValue(node)) {
				if (dep !in index) {
					strongConnect(dep)
					low[node] = minOf(low.getValue(node), low.getValue(dep))
				} else if (dep in onStack) {
					low[node] = minOf(low.getValue(node), index.getValue(dep))
				}
			}
			if (low.getValue(node) == index.getValue(node)) {
				val component = mutableListOf<String>()
				while (true) {
					val member = stack.removeLast()
					onStack.remove(member)
					component.add(member)
					if (member == node) break
				}
				components.add(component.sorted())
			}
		}
		modules.sorted().forEach { if (it !in index) strongConnect(it) }

		val componentOf = HashMap<String, Int>()
		components.forEachIndexed { idx, members -> members.forEach { componentOf[it] = idx } }
		val componentDeps = components.indices.associateWith { idx ->
			components[idx].flatMap { module -> edges.getValue(module).map { componentOf.getValue(it) } }.filter { it != idx }.toSet()
		}
		val remaining = components.indices.toMutableSet()
		val orderedComponents = mutableListOf<Int>()
		while (remaining.isNotEmpty()) {
			val ready = remaining.filter { idx -> componentDeps.getValue(idx).none { it in remaining } }.sortedBy { components[it].first() }
			check(ready.isNotEmpty()) { "Internal error: cyclic condensation of reactor components." }
			ready.forEach { orderedComponents.add(it); remaining.remove(it) }
		}
		val order = orderedComponents.flatMap { components[it] }
		val cycles = components.filter { it.size > 1 || edges.getValue(it.single()).contains(it.single()) }
		return order to cycles
	}

	private fun planHash(view: String, targets: List<String>, mode: String, modules: List<String>, edges: Map<String, List<String>>, order: List<String>, cycles: List<List<String>>, participants: List<PlanParticipant>, unversioned: List<String>): String {
		val canonical = buildString {
			append("schema=").append(ReactorViewPlan.SCHEMA).append('\n')
			append("view=").append(view).append('\n')
			append("targets=").append(targets.csv(",")).append('\n')
			append("mode=").append(mode).append('\n')
			append("modules=").append(modules.csv(",")).append('\n')
			edges.toSortedMap().forEach { (module, deps) -> append("edge=").append(module).append("->").append(deps.sorted().csv(",")).append('\n') }
			append("order=").append(order.csv(",")).append('\n')
			append("cycles=").append(cycles.joinToString(";") { it.csv(",") }).append('\n')
			participants.forEach { append("participant=").append(it.name).append(':').append(it.kind).append(':').append(it.git).append('\n') }
			append("unversioned=").append(unversioned.csv(","))
		}
		return "sha256:" + sha256Hex(canonical)
	}
}
