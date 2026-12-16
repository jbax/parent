package org.jbax

import org.gradle.api.*
import org.gradle.api.provider.*

/// Typed module-level DSL extension (`reactorModule { ... }`) replacing ad-hoc `ext[...]` magic strings
/// while preserving 100% backward compatibility with legacy `ext[...]` assignments through lazy conventions.
abstract class ReactorModuleExtension {
	abstract val oss: Property<Boolean>
	val isOss: Property<Boolean> get() = oss
	abstract val automaticModuleName: Property<String>
	abstract val forceModulePath: Property<Boolean>
	abstract val buildTestJar: Property<Boolean>
	abstract val revision: Property<String>
	abstract val versionFormat: Property<String>
	abstract val bundledLicenseName: Property<String>
	abstract val bundledLicenseUrl: Property<String>
	abstract val bundledLicenseComments: Property<String>
	abstract val shade: Property<Boolean>
	abstract val shadedJarName: Property<String>
	abstract val mainClass: Property<String>
	abstract val agentClass: Property<String>
	abstract val canRetransform: Property<Boolean>
	abstract val canRedefine: Property<Boolean>
	abstract val relocationPrefix: Property<String>
	abstract val allowQualifiedVersion: Property<Boolean>
	abstract val disableSigning: Property<Boolean>

	companion object {
		const val EXTENSION_NAME = "reactorModule"
	}
}

/// Returns (or registers on first access) this project's typed [ReactorModuleExtension], wired with legacy `ext[...]` fallbacks.
fun Project.reactorModuleExtension(): ReactorModuleExtension {
	extensions.findByType(ReactorModuleExtension::class.java)?.let { return it }
	return extensions.create(ReactorModuleExtension.EXTENSION_NAME, ReactorModuleExtension::class.java).apply {
		fun stringExt(key: String): Provider<String> = provider { extraString(key).trimmedOrNull() }
		fun boolExt(key: String): Provider<Boolean> = provider { extraBoolean(key) }
		fun flagPresenceExt(key: String): Provider<Boolean> = provider {
			extensions.extraProperties.has(key) && extraPropertyOrNull(key) != false
		}

		oss.convention(boolExt("isOss"))
		automaticModuleName.convention(stringExt("automaticModuleName"))
		forceModulePath.convention(boolExt("forceModulePath"))
		buildTestJar.convention(boolExt("buildTestJar"))
		revision.convention(stringExt("revision"))
		versionFormat.convention(stringExt("versionFormat"))
		bundledLicenseName.convention(stringExt("bundledLicenseName"))
		bundledLicenseUrl.convention(stringExt("bundledLicenseUrl"))
		bundledLicenseComments.convention(stringExt("bundledLicenseComments"))
		shade.convention(boolExt("shade"))
		shadedJarName.convention(stringExt("shadedJarName"))
		mainClass.convention(stringExt("mainClass"))
		agentClass.convention(stringExt("agentClass"))
		canRetransform.convention(flagPresenceExt("canRetransform"))
		canRedefine.convention(flagPresenceExt("canRedefine"))
		relocationPrefix.convention(stringExt("relocationPrefix"))
		allowQualifiedVersion.convention(boolExt("reactor.publish.allowQualifiedVersion"))
		disableSigning.convention(boolExt("reactor.publish.disableSigning"))
	}
}

/// True when this module is configured as open-source via `reactorModule { isOss.set(true) }`, `ext["isOss"] = true`, or `org.jbax.publishing-conventions`.
internal fun Project.isModuleOss(): Boolean = reactorModuleExtension().isOss.get()
