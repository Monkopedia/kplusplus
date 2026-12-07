plugins {
    `kotlin-dsl`
    alias(libs.plugins.ktlint)
}

gradlePlugin {
    plugins {
        create("featureMatrix") {
            id = "kplusplus.feature-matrix"
            implementationClass = "com.monkopedia.kplusplus.buildlogic.FeatureMatrixPlugin"
        }
    }
}

ktlint {
    version.set(libs.versions.ktlint.cli)
    android.set(true)
}

dependencies {
    testImplementation(kotlin("test"))
}

// The test-evidence gate's committed JUnit fixtures: what FeatureMatrixTest proves countsOf
// and the stamper against.
val fixtures = layout.projectDirectory.dir("../.github/test-evidence-gate/fixtures")

tasks.test {
    useJUnitPlatform()
    inputs.dir(fixtures).withPropertyName("fixtures")
    systemProperty("fixtures", fixtures.asFile.canonicalPath)
}
