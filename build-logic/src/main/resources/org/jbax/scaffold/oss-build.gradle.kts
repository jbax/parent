plugins { id("org.jbax.internal-conventions") }
ext["isOss"] = true

dependencies {
	// Add reactor dependencies explicitly, for example:
	// api(project(":base"))
	// implementation(libs.commons.io)
}