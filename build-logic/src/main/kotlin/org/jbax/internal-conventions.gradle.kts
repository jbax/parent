package org.jbax

plugins {
	id("org.jbax.java-conventions")
	id("org.jbax.publishing-conventions")
	id("org.jbax.shading-conventions")
	id("org.jbax.static-analysis-conventions")
	id("org.jbax.testing-conventions")
	id("org.jbax.versioning-conventions")
}

applyReactorExtensions("modules")
registerReactorProfiles(isRoot = project.path == ":")
configureModuleBinaryMetadata()