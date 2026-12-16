package org.jbax.view

import org.gradle.api.initialization.*
import org.jbax.*
import java.io.*

/// Compiled build-definition auto-refresh for generated reactor views.
/// Reads `reactor.view.parent.dir` from `gradle.view.properties` and synchronizes `gradle/`, wrappers,
/// `build.gradle.kts`, `gradle.properties`, and `settings.gradle.kts` from the live parent reactor
/// while pointing `includeBuild(...)` directly at `<realParent>/build-logic` (zero-copy `build-logic`).
internal object ViewRefreshSync {
	private const val STATE_FILE = ".view-build.sha256"
	private const val EXTRA_SYNCED_PREFIX = "org.jbax.view.refreshed:"

	/// Runs [syncViewDirectory] at most once per `(Gradle, rootDir)` evaluation.
	fun syncIfNeeded(settings: Settings) {
		val key = "$EXTRA_SYNCED_PREFIX${settings.rootDir.canonicalPath}"
		val extra = settings.gradle.extensions.extraProperties
		if (extra.has(key)) return
		extra[key] = true
		syncViewDirectory(settings.rootDir)
	}

	/// Checks `reactor.view.parent.dir` in `viewDir/gradle.view.properties`, removes any legacy copied `build-logic/`,
	/// refreshes stale `gradle/` / wrapper / settings files from the live parent, and aligns `includeBuild(...)`.
	fun syncViewDirectory(viewDir: File) {
		val viewProps = readPropertiesFile(viewDir.viewPropsFile)
		val parentPath = viewProps.trimmed(ReactorConfig.KEY_VIEW_PARENT_DIR)
		if (parentPath == null) {
			alignScaffoldBuildLogic(viewDir)
			return
		}
		val realParent = resolvePath(viewDir, parentPath).ifDir()
		if (realParent == null || realParent.canonicalFile == viewDir.canonicalFile) {
			alignScaffoldBuildLogic(viewDir)
			return
		}

		// Clean up any stale copied build-logic directory from legacy views now that views point at realParent/build-logic.
		if (realParent.buildLogicDir.isDirectory && viewDir.buildLogicDir.toPath().existsNoFollow()) {
			viewDir.buildLogicDir.deleteTree()
		}

		val settingsHash = buildHash(listOfNotNull(realParent.settingsFile.ifFile()), realParent)
		val otherHash = buildHash(
			collectBuildFiles(realParent.gradleDir) + listOfNotNull(
				realParent.buildFile.ifFile(),
				realParent.gradlePropsFile.ifFile(),
				(realParent / "gradlew").ifFile(),
				(realParent / "gradlew.bat").ifFile()
			),
			realParent
		)

		val stateFile = viewDir / STATE_FILE
		val currentHashes = listOf(settingsHash, otherHash)
		val storedHashes = stateFile.ifFile()?.readUtf8()?.nonBlankLines().orEmpty()

		if (storedHashes != currentHashes) {
			syncBuildTree(realParent.gradleDir, viewDir.gradleDir)
			copyWrappers(realParent, viewDir, onlyIfChanged = true)
			realParent.buildFile.ifFile()?.copyIfChangedTo(viewDir.buildFile)

			val parentScaffold = viewDir / DIR_PARENT_SCAFFOLD
			if (parentScaffold.isDirectory) {
				syncBuildTree(realParent.gradleDir, parentScaffold.gradleDir)
				copyWrappers(realParent, parentScaffold, onlyIfChanged = true)
				realParent.gradlePropsFile.ifFile()?.copyIfChangedTo(parentScaffold.gradlePropsFile)
				linkScaffoldBuildLogic(viewDir, realParent.buildLogicDir.ifDir())
			}

			val heap = readPropertiesFile(viewDir.gradlePropsFile).trimmed("org.gradle.jvmargs").orEmpty()
			writeViewGradleProperties(realParent, viewDir, heap)
			val settingsDiskChanged = writeViewSettings(realParent, viewDir)

			val settingsChanged = settingsDiskChanged || (storedHashes.isNotEmpty() && storedHashes.getOrNull(0) != settingsHash)
			stateFile.writeUtf8(currentHashes.joinToString("\n") + "\n")

			if (settingsChanged) {
				throw IllegalStateException(
					"View build definition changed in ${realParent.absolutePath} and was refreshed. " +
						"Run the build/sync again to use the new definition."
				)
			} else if (storedHashes.isEmpty()) {
				println("View build definition tracked from ${realParent.absolutePath}")
			} else {
				println("View build definition refreshed from ${realParent.absolutePath}; continuing.")
			}
		}

		alignScaffoldBuildLogic(viewDir)
	}

	/// Writes `gradle.properties` (filtered from `realParent` with view `heap`) and `settings.gradle.kts`
	/// pointing directly at `<realParent>/build-logic` (or the nested-build scaffold link when present).
	internal fun writeViewBuildFiles(realParent: File, viewDir: File, heap: String) {
		writeViewGradleProperties(realParent, viewDir, heap)
		writeViewSettings(realParent, viewDir)
	}

	private fun collectBuildFiles(root: File): List<File> =
		if (!root.isDirectory) emptyList()
		else root.walkTopDown()
			.onEnter { it.name !in COPY_EXCLUDED_DIRS }
			.filter { it.isFile && !it.isNoiseFile() }
			.toList()

	private fun buildHash(files: List<File>, base: File): String = sha256Hex { digest ->
		files.map { it to it.relativeTo(base).unixPath }.sortedBy { it.second }.forEach { (file, rel) ->
			digest.update(rel.utf8Bytes())
			digest.update(0)
			digest.update(file.readBytes())
			digest.update(0)
		}
	}

	private fun syncBuildTree(from: File, to: File): Boolean {
		if (!from.isDirectory) return false
		var changed = false
		collectBuildFiles(from).forEach { src ->
			if (src.copyIfChangedTo(to / src.relativeTo(from).path)) changed = true
		}
		collectBuildFiles(to)
			.filter { !it.name.endsWith(".local.properties") && !(from / it.relativeTo(to).path).exists() }
			.forEach { if (it.delete()) changed = true }
		return changed
	}

	private fun viewBuildDirName(viewDir: File): String {
		val merged = linkedMapOf<String, String>()
		reactorPropertyFileNames.forEach { rel -> merged.putAll(readPropertiesFile(viewDir / rel)) }
		return merged.trimmed(ReactorConfig.KEY_BUILD_DIR) ?: ReactorConfig.DEFAULT_BUILD_DIR
	}

	private fun writeViewGradleProperties(realParent: File, viewDir: File, heap: String) {
		val rendered = loadPropertiesConfig(realParent.gradlePropsFile).apply {
			keys.asSequence().toList().filter { it.startsWith("reactor.") || it == "org.gradle.jvmargs" }.forEach(::clearProperty)
			if (heap.isNotBlank()) setProperty("org.gradle.jvmargs", heap)
		}.renderProperties()
		viewDir.gradlePropsFile.writeUtf8IfChanged(rendered)
	}

	private fun writeViewSettings(realParent: File, viewDir: File): Boolean {
		val realSettings = realParent.settingsFile.ifFile()?.readUtf8() ?: return false
		return viewDir.settingsFile.writeUtf8IfChanged(rewriteViewBuildLogicInclude(realParent, viewDir, realSettings))
	}

	private fun alignScaffoldBuildLogic(viewDir: File) {
		pointViewAtScaffoldBuildLogic(viewDir, viewBuildDirName(viewDir))
	}

	private fun rewriteViewBuildLogicInclude(realParent: File, viewDir: File, text: String): String {
		val buildDirName = viewBuildDirName(viewDir)
		val scaffoldTarget = "${ReactorConfig.DIR_MODULES}/$buildDirName/${ReactorConfig.DIR_BUILD_LOGIC}"
		return when {
			(viewDir / "${ReactorConfig.DIR_MODULES}/$buildDirName").buildLogicDir.isDirectory -> rewriteBuildLogicInclude(text, scaffoldTarget)
			realParent.buildLogicDir.isDirectory -> rewriteBuildLogicInclude(text, realParent.buildLogicDir.canonicalFile.unixPath)
			else -> text
		}
	}
}
