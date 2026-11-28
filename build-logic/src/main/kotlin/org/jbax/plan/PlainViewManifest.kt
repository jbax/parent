package org.jbax.plan

import org.jbax.*
import org.jbax.view.*
import java.time.*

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
		.set(ViewManifest.FIELD_SCHEMA, schema)
		.set(ViewManifest.FIELD_KIND, kind)
		.set(ViewManifest.FIELD_VIEW, view)
		.set(ViewManifest.FIELD_TARGETS, targets)
		.set(ViewManifest.FIELD_MODE, mode)
		.set(ViewManifest.FIELD_MODULES_DIR, modulesDir)
		.set(ViewManifest.FIELD_MODULES, modules)
		.set(ViewManifest.FIELD_PARTICIPANTS, participants.map { it.toJsonDocument(includeModule = true) })
		.set(ViewManifest.FIELD_ORDER, order)
		.set(ViewManifest.FIELD_CYCLES, cycles)
		.set(ViewManifest.FIELD_PLAN_HASH, planHash)
		.set(ViewManifest.FIELD_CREATED_AT, createdAt)
		.render()
}
