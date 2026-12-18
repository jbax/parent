package org.jbax

import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import java.io.*
import java.lang.classfile.*
import java.lang.constant.*
import java.lang.reflect.*
import java.nio.channels.*
import java.nio.file.*

private class ApiMethodGroup(val name: String, val signatures: MutableList<String> = mutableListOf())

private class ApiTypeEntry(
	val pkg: String,
	val displayName: String,
	val kind: String,
	val summary: String,
	val staticMethods: List<ApiMethodGroup>,
	val instanceMethods: List<ApiMethodGroup>,
	val publicStaticCount: Int
)

private val CATALOG_OBJECT_METHODS = setOf(
	"<init>", "<clinit>", "equals", "hashCode", "toString", "getClass",
	"notify", "notifyAll", "wait", "clone", "finalize",
	"values", "valueOf", "ordinal", "name", "compareTo", "describeConstable"
)
private val CATALOG_HEADER_MODULE_REGEX = Regex("""`([^`]+)`\) - Live API Catalog""")
private val CATALOG_WHITESPACE_REGEX = Regex("""\s+""")

/// Generates a compact, deterministic Markdown API catalog for this module from compiled bytecode
/// (`java.lang.classfile.ClassFile`, zero classloading) and first-line `///` Javadoc summaries.
/// Writes `<dir>/<module>.md` (`reactor.api-catalog.dir`, defaulting to `<module>/build/api-catalog`) and,
/// when `reactor.api-catalog.index.file` is set, updates its bounded marker block under an exclusive file lock.
abstract class GenerateApiCatalogTask : DefaultTask() {
	@get:Input abstract val moduleName: Property<String>
	@get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val classesFiles: ConfigurableFileCollection
	@get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sourceFiles: ConfigurableFileCollection
	@get:Internal abstract val classesDir: DirectoryProperty
	@get:Internal abstract val sourceDir: DirectoryProperty
	@get:OutputFile abstract val catalogFile: RegularFileProperty
	@get:Internal abstract val indexFile: RegularFileProperty
	@get:Input abstract val indexStartMarker: Property<String>
	@get:Input abstract val indexEndMarker: Property<String>
	@get:Internal abstract val lockFile: RegularFileProperty

	@TaskAction
	fun generate() {
		val modName = moduleName.get()
		val classesRoot = classesDir.get().asFile
		if (!classesRoot.isDirectory) {
			logger.lifecycle("generateApiCatalog: skipping {} (no compiled main classes at {})", modName, classesRoot)
			return
		}
		val srcRoot = sourceDir.get().asFile
		val outFile = catalogFile.get().asFile
		val outDir = outFile.parentFile

		val cf = ClassFile.of()
		val moduleInfoClass = classesRoot / "module-info.class"
		var jpmsName = modName
		val exportedPackages = linkedSetOf<String>()
		val hasModuleInfo = moduleInfoClass.isFile
		if (hasModuleInfo) {
			cf.parse(moduleInfoClass.toPath()).findAttribute(Attributes.module()).ifPresent { modAttr ->
				jpmsName = modAttr.moduleName().name().stringValue()
				modAttr.exports().forEach { exp ->
					if (exp.exportsTo().isEmpty()) {
						exportedPackages += exp.exportedPackage().name().stringValue().replace('/', '.')
					}
				}
			}
		}

		fun simpleTypeName(desc: ClassDesc): String = when {
			desc.isPrimitive -> desc.displayName()
			desc.isArray -> simpleTypeName(desc.componentType()) + "[]"
			else -> desc.displayName().substringAfterLast('.')
		}

		fun formatParams(mt: MethodTypeDesc): String =
			(0 until mt.parameterCount()).joinToString(", ") { i -> simpleTypeName(mt.parameterType(i)) }

		val docSummaryCache = mutableMapOf<String, String>()
		fun readTopLevelSummary(pkg: String, topSimpleName: String): String = docSummaryCache.getOrPut("$pkg.$topSimpleName") {
			val javaFile = srcRoot / "${pkg.replace('.', '/')}/$topSimpleName.java"
			if (!javaFile.isFile) return@getOrPut ""
			val lines = javaFile.readUtf8Lines()
			val declPattern = Regex("""\b(class|interface|enum|record)\s+${Regex.escape(topSimpleName)}\b""")
			val declIdx = lines.indexOfFirst { ln ->
				val t = ln.trim()
				!t.startsWith("//") && !t.startsWith("*") && declPattern.containsMatchIn(t)
			}
			if (declIdx <= 0) return@getOrPut ""
			var i = declIdx - 1
			while (i >= 0 && (lines[i].trim().startsWith("@") || lines[i].trim().isEmpty())) i--
			val docLines = mutableListOf<String>()
			while (i >= 0 && lines[i].trim().startsWith("///")) {
				docLines.add(0, lines[i].trim().removePrefix("///").trim())
				i--
			}
			val first = docLines.firstOrNull { it.isNotBlank() && !it.startsWith("@") }.orEmpty()
			val clean = first.replace("|", "\\|").replace(CATALOG_WHITESPACE_REGEX, " ").trim()
			if (clean.length > 140) clean.take(137) + "..." else clean
		}

		val entriesByPkg = sortedMapOf<String, MutableList<ApiTypeEntry>>()
		var totalTypes = 0
		var totalStaticMethods = 0
		var totalUniqueStaticNames = 0

		classesRoot.walkTopDown()
			.filter { it.isFile && it.extension == "class" && it.name != "module-info.class" && it.name != "package-info.class" }
			.sortedBy { it.path }
			.forEach { classFile ->
				val rel = classFile.relativeTo(classesRoot).unixPath.removeSuffix(".class")
				val pkg = rel.substringBeforeLast('/', "").replace('/', '.')
				if (pkg.isEmpty()) return@forEach
				if (hasModuleInfo && pkg !in exportedPackages) return@forEach

				val binarySimple = rel.substringAfterLast('/')
				if ('$' in binarySimple && binarySimple.substringAfter('$').firstOrNull()?.isDigit() == true) return@forEach

				val model = cf.parse(classFile.toPath())
				val flags = model.flags().flagsMask()
				if ((flags and AccessFlag.PUBLIC.mask()) == 0 || (flags and AccessFlag.SYNTHETIC.mask()) != 0) return@forEach

				if ('$' in binarySimple) {
					val innerAttr = model.findAttribute(Attributes.innerClasses()).orElse(null)
					val selfInfo = innerAttr?.classes()?.firstOrNull { it.innerClass().asInternalName() == rel }
					if (selfInfo != null && (selfInfo.flagsMask() and AccessFlag.PUBLIC.mask()) == 0) return@forEach
				}

				val isInterface = (flags and AccessFlag.INTERFACE.mask()) != 0
				val isEnum = (flags and AccessFlag.ENUM.mask()) != 0
				if ((flags and AccessFlag.ANNOTATION.mask()) != 0) return@forEach
				val isSealed = model.findAttribute(Attributes.permittedSubclasses()).isPresent
				val kind = when {
					isEnum -> "enum"
					isInterface && isSealed -> "sealed interface"
					isInterface -> "interface"
					isSealed -> "sealed class"
					(flags and AccessFlag.ABSTRACT.mask()) != 0 -> "abstract class"
					else -> "class"
				}

				val staticGroups = linkedMapOf<String, ApiMethodGroup>()
				val instanceGroups = linkedMapOf<String, ApiMethodGroup>()
				var staticMethodCount = 0

				model.methods().forEach { m ->
					val mFlags = m.flags().flagsMask()
					if ((mFlags and AccessFlag.PUBLIC.mask()) == 0) return@forEach
					if ((mFlags and AccessFlag.SYNTHETIC.mask()) != 0 || (mFlags and AccessFlag.BRIDGE.mask()) != 0) return@forEach
					val mName = m.methodName().stringValue()
					if (mName in CATALOG_OBJECT_METHODS) return@forEach
					val sig = "$mName(${formatParams(m.methodTypeSymbol())})"
					if ((mFlags and AccessFlag.STATIC.mask()) != 0) {
						staticMethodCount++
						staticGroups.getOrPut(mName) { ApiMethodGroup(mName) }.signatures += sig
					} else {
						instanceGroups.getOrPut(mName) { ApiMethodGroup(mName) }.signatures += sig
					}
				}

				val displayName = binarySimple.replace('$', '.')
				val summary = if ('$' !in binarySimple) readTopLevelSummary(pkg, binarySimple) else ""
				val entry = ApiTypeEntry(
					pkg = pkg,
					displayName = displayName,
					kind = kind,
					summary = summary,
					staticMethods = staticGroups.values.sortedBy { it.name },
					instanceMethods = instanceGroups.values.sortedBy { it.name },
					publicStaticCount = staticMethodCount
				)
				entriesByPkg.getOrPut(pkg) { mutableListOf() } += entry
				totalTypes++
				totalStaticMethods += staticMethodCount
				totalUniqueStaticNames += staticGroups.size
			}

		fun formatMethodList(groups: List<ApiMethodGroup>, maxItems: Int = Int.MAX_VALUE): String {
			if (groups.isEmpty()) return ""
			val shown = groups.take(maxItems).map { g ->
				val distinctSigs = g.signatures.distinct()
				if (distinctSigs.size == 1) "`${distinctSigs[0]}`" else "`${g.name}` (x${distinctSigs.size})"
			}
			val suffix = if (groups.size > maxItems) ", ... (+${groups.size - maxItems} more)" else ""
			return shown.joinToString(", ") + suffix
		}

		val content = buildString {
			append("# `").append(modName).append("` (`").append(jpmsName).append("`) - Live API Catalog\n\n")
			append("<!-- Generated by ./gradlew :").append(modName).append(":generateApiCatalog -->\n")
			append("- **Module:** `").append(jpmsName).append("` (`").append(modName).append("/src/main/java/`)\n")
			append("- **Scope:** ").append(entriesByPkg.size).append(" exported package(s), ")
				.append(totalTypes).append(" public type(s), ")
				.append(totalStaticMethods).append(" public static method(s) (")
				.append(totalUniqueStaticNames).append(" unique names)\n\n")

			entriesByPkg.forEach { (pkg, types) ->
				append("## `").append(pkg).append("`\n\n")
				types.sortedBy { it.displayName }.forEach { t ->
					append("- **`").append(t.displayName).append("`**")
					if (t.kind != "class") append(" (*").append(t.kind).append("*)")
					if (t.summary.isNotEmpty()) append(" - ").append(t.summary)
					append("\n")
					if (t.staticMethods.isNotEmpty()) {
						append("  - static: ").append(formatMethodList(t.staticMethods)).append("\n")
					}
					if (t.instanceMethods.isNotEmpty() && (t.staticMethods.isEmpty() || t.instanceMethods.size <= 8)) {
						append("  - methods: ").append(formatMethodList(t.instanceMethods, maxItems = 12)).append("\n")
					}
				}
				append("\n")
			}
		}

		val targetIndex = indexFile.orNull?.asFile
		val startMarker = indexStartMarker.get()
		val endMarker = indexEndMarker.get()
		val lock = lockFile.get().asFile
		lock.parentFile?.ensureDir()
		val lockKey = lock.canonicalPath.intern()
		synchronized(lockKey) {
			FileChannel.open(lock.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
				channel.lock().use {
					writeFileAtomically(outFile, content)
					if (targetIndex != null && targetIndex.isFile) {
						updateCatalogIndex(targetIndex, outDir, startMarker, endMarker)
					}
				}
			}
		}

		logger.lifecycle(
			"generateApiCatalog: wrote {} ({} packages, {} types, {} static methods / {} unique names)",
			outFile.absolutePath, entriesByPkg.size, totalTypes, totalStaticMethods, totalUniqueStaticNames
		)
	}

	private fun updateCatalogIndex(indexFile: File, catalogDir: File, startMarker: String, endMarker: String) {
		val current = indexFile.readUtf8()
		val startIdx = current.indexOf(startMarker)
		val endIdx = current.indexOf(endMarker)
		if (startIdx < 0 || endIdx <= startIdx) return

		val indexParent = indexFile.parentFile.canonicalFile
		val catalogFiles = catalogDir.childFiles { it.extension == "md" }
		val indexLines = catalogFiles.map { f ->
			val mod = f.nameWithoutExtension
			val headerLines = f.readUtf8Lines().take(6)
			val jpms = CATALOG_HEADER_MODULE_REGEX.find(headerLines.firstOrNull().orEmpty())?.groupValues?.get(1) ?: mod
			val scope = headerLines.firstOrNull { it.startsWith("- **Scope:**") }?.removePrefix("- **Scope:**")?.trim().orEmpty()
			val rel = indexParent.relativeUnixPathTo(f).let { if (it.startsWith("../") || it.startsWith("./")) it else "./$it" }
			"- **[`$mod`]($rel)** (`$jpms`) - $scope"
		}
		val block = buildString {
			append(startMarker).append("\n")
			if (indexLines.isEmpty()) {
				append("_No generated module catalogs yet. Run `./gradlew :<module>:generateApiCatalog`._\n")
			} else {
				indexLines.forEach { append(it).append("\n") }
			}
			append(endMarker)
		}
		val updated = current.substring(0, startIdx) + block + current.substring(endIdx + endMarker.length)
		if (updated != current) writeFileAtomically(indexFile, updated)
	}
}

/// Registers the opt-in `generateApiCatalog` task on a Java module subproject.
internal fun Project.registerGenerateApiCatalogTask() {
	val config = getReactorConfig()
	val modName = project.name
	val defaultDir = layout.buildDirectory.dir(ReactorConfig.DIR_API_CATALOG).get().asFile
	val outDir = resolveReactorDir(rootDir, config, ReactorConfig.KEY_API_CATALOG_DIR, defaultDir)
	val targetIndex = resolveReactorOptionalPath(rootDir, config, config[ReactorConfig.KEY_API_CATALOG_INDEX_FILE])
	val startMarker = config.value(ReactorConfig.KEY_API_CATALOG_INDEX_START_MARKER, ReactorConfig.DEFAULT_API_CATALOG_START_MARKER)
	val endMarker = config.value(ReactorConfig.KEY_API_CATALOG_INDEX_END_MARKER, ReactorConfig.DEFAULT_API_CATALOG_END_MARKER)
	val classesDirProvider = layout.buildDirectory.dir("classes/java/main")
	val srcDirProvider = layout.projectDirectory.dir("src/main/java")
	val lockFileProvider = rootProject.layout.buildDirectory.file("tmp/generate-api-catalog.lock")

	tasks.register("generateApiCatalog", GenerateApiCatalogTask::class.java) {
		group = "documentation"
		description = "Generates a compact Markdown API catalog (<module>.md) from compiled bytecode and /// Javadoc."
		dependsOn("compileJava")
		moduleName.set(modName)
		classesFiles.from(classesDirProvider)
		sourceFiles.from(srcDirProvider)
		classesDir.set(classesDirProvider)
		sourceDir.set(srcDirProvider)
		catalogFile.set(outDir / "$modName.md")
		if (targetIndex != null) indexFile.set(targetIndex)
		indexStartMarker.set(startMarker)
		indexEndMarker.set(endMarker)
		lockFile.set(lockFileProvider)
	}
}
