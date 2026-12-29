plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.kotlinx.kover)
}

mavenPublishing {
    pom {
        name.set("ZenWave DSL Event Modeling")
        description.set("Reads event models (Mermaid, Markdown, Emlang) and checks them against ZDL and ZFL models, for Kotlin Multiplatform (JVM and JS)")
    }
}

kotlin {
    // JVM and JS targets are declared in the root build; only module specifics here.
    js(IR) {
        browser {
            testTask {
                // Fixtures are read from the filesystem, so the common tests run on Node only.
                // The browser run checks that the library loads without a Node runtime.
                filter.includeTestsMatching("io.zenwave360.language.eventmodeling.JsBrowserSmokeTest")
            }
        }
        // Not published to npm, as dsl-views and dsl-docs.
        binaries.library()
    }
    sourceSets {
        commonMain {
            dependencies {
                api(project(":dsl-kotlin"))
                // The diagrams of the commands and the events in the navigation map.
                implementation(project(":dsl-views"))
                implementation("it.krzeminski:snakeyaml-engine-kmp:4.0.1")
                // Needed on the JS compile classpath to name Severity, a serializable enum of dsl-kotlin, which has it at runtime already.
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

// Parsing several ZDL files takes more than Mocha's default 2s when a full build keeps Node busy.
tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>()
    .matching { it.name == "jsNodeTest" }
    .configureEach {
        useMocha {
            timeout = "20s"
        }
    }
