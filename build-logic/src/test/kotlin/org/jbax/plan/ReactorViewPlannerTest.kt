package org.jbax.plan

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.io.*

class ReactorViewPlannerTest {

	private fun module(name: String, nested: Boolean = false, git: Boolean = true) =
		PlanModule(name = name, repo = File("/tmp/reactor/$name"), nestedBuild = nested, hasGit = git)

	private fun plan(
		targets: List<String> = listOf("text"),
		mode: String = ReactorViewPlanner.MODE_DEPENDENCIES,
		modules: List<PlanModule> = listOf(module("functional"), module("base"), module("text")),
		edges: Map<String, Set<String>> = mapOf(
			"text" to setOf("base"),
			"base" to setOf("functional"),
			"functional" to emptySet()
		)
	) = ReactorViewPlanner.plan("text", targets, mode, modules, edges)

	@Test
	fun `dependency closure is complete and dependencies come first`() {
		val result = plan()
		assertEquals(listOf("base", "functional", "text"), result.modules)
		assertEquals(listOf("functional", "base", "text"), result.order)
		assertEquals(listOf("base"), result.edges.getValue("text"))
		assertTrue(result.cycles.isEmpty())
		assertTrue(result.participants.all { it.kind == "module" })
	}

	@Test
	fun `dependents closure includes dependents and their dependencies`() {
		val modules = listOf(module("a"), module("b"), module("c"))
		val edges = mapOf(
			"a" to emptySet<String>(),
			"b" to setOf("a"),
			"c" to setOf("b")
		)
		val result = ReactorViewPlanner.plan("a", listOf("a"), ReactorViewPlanner.MODE_DEPENDENTS, modules, edges)
		assertEquals(listOf("a", "b", "c"), result.modules)
		assertEquals(listOf("a", "b", "c"), result.order)
	}

	@Test
	fun `cycles are retained in deterministic order instead of failing`() {
		val modules = listOf(module("a"), module("b"), module("c"))
		val edges = mapOf(
			"a" to setOf("b"),
			"b" to setOf("a"),
			"c" to setOf("b")
		)
		val result = ReactorViewPlanner.plan("c", listOf("c"), ReactorViewPlanner.MODE_DEPENDENCIES, modules, edges)
		assertEquals(listOf("a", "b", "c"), result.modules)
		assertEquals(listOf("a", "b", "c"), result.order)
		assertEquals(listOf(listOf("a", "b")), result.cycles)
	}

	@Test
	fun `hash is stable and sensitive to plan inputs`() {
		val first = plan()
		val second = plan()
		assertEquals(first.planHash, second.planHash)
		assertTrue(first.planHash.startsWith("sha256:"))
		assertEquals(71, first.planHash.length)
		assertNotEquals(first.planHash, plan(targets = listOf("base")).planHash)
		assertNotEquals(first.planHash, plan(mode = ReactorViewPlanner.MODE_DEPENDENTS).planHash)
	}

	@Test
	fun `unknown targets and modes are rejected`() {
		assertThrows(IllegalArgumentException::class.java) {
			plan(targets = listOf("missing"))
		}
		assertThrows(IllegalArgumentException::class.java) {
			plan(mode = "sideways")
		}
	}

	@Test
	fun `participants expose nested and unversioned state`() {
		val modules = listOf(module("monorepo", nested = true), module("text", git = false))
		val result = ReactorViewPlanner.plan(
			"text", listOf("text"), ReactorViewPlanner.MODE_DEPENDENCIES, modules,
			mapOf("text" to emptySet(), "monorepo" to emptySet())
		)
		assertEquals(listOf("text"), result.modules)
		assertEquals("module", result.participants.single().kind)
		assertEquals(listOf("text"), result.unversioned)

		val nested = ReactorViewPlanner.plan(
			"monorepo", listOf("monorepo"), ReactorViewPlanner.MODE_DEPENDENCIES, modules,
			mapOf("text" to emptySet(), "monorepo" to emptySet())
		)
		assertEquals("nested-build", nested.participants.single().kind)
	}

	@Test
	fun `json contains all fields and escapes strings`() {
		val json = plan(targets = listOf("text"), modules = listOf(module("text")))
			.copy(view = "text \"quoted\"").toJson()
		assertTrue(json.contains("\"schema\": 1"))
		assertTrue(json.contains("\"view\": \"text \\\"quoted\\\"\""))
		assertTrue(json.contains("\"planHash\": \"sha256:"))
		assertTrue(json.contains("\"cycles\": []"))
		assertTrue(json.contains("\"participants\": ["))
		assertFalse(json.contains("\r"))
	}
}
