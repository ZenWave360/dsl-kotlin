plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.kotlinx.kover)
}

mavenPublishing {
    pom {
        name.set("ZenWave DSL Docs")
        description.set("Markdown documentation from ZDL, ZFL, OpenAPI and AsyncAPI files, for Kotlin Multiplatform (JVM and JS)")
    }
}

kotlin {
    // JVM and JS targets are declared in the root build; only module specifics here.
    js(IR) {
        browser {
            testTask {
                // Fixtures are read from the filesystem, so the common tests run on Node only.
                // The browser run checks that the library loads without a Node runtime.
                filter.includeTestsMatching("io.zenwave360.language.docs.JsBrowserSmokeTest")
            }
        }
        // Not published to npm yet: the npm packaging of dsl-kotlin, dsl-views and dsl-docs is still open.
        binaries.library()
    }
    sourceSets {
        commonMain {
            dependencies {
                // Diagrams and model views come from dsl-views (and dsl-kotlin through it).
                api(project(":dsl-views"))
                // The event models that the use cases of a dossier link to.
                implementation(project(":dsl-eventmodeling"))
                implementation("it.krzeminski:snakeyaml-engine-kmp:4.0.1")
                // Needed on the compile classpath to name MermaidSequenceRenderMode, a serializable enum of dsl-views.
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

// Arcadia snapshots parse several ZDL files and render every page: more than Mocha's default 2s when a full build keeps Node busy.
tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>()
    .matching { it.name == "jsNodeTest" }
    .configureEach {
        useMocha {
            timeout = "20s"
        }
    }

// Developer regeneration of real projects' documentation (test scope, not shipped), for example:
//   ./gradlew -q :dsl-docs:devDocs -Pargs="--zdl a.zdl,b.zdl --api openapi.yml --out build/docs/x [--title t] [--base dir] [--check]"
val jvmTestCompilation = kotlin.jvm().compilations.getByName("test")
tasks.register<JavaExec>("devDocs") {
    group = "documentation"
    description = "Regenerates documentation with the test-scope DevDocs tool, arguments in -Pargs"
    classpath = jvmTestCompilation.output.allOutputs + jvmTestCompilation.runtimeDependencyFiles!!
    mainClass.set("io.zenwave360.language.docs.DevDocsKt")
    workingDir = rootProject.projectDir
    // Words split on spaces; "double quoted" or 'single quoted' text stays one argument.
    args(Regex("\"[^\"]*\"|'[^']*'|\\S+").findAll(providers.gradleProperty("args").getOrElse("")).map { it.value.removeSurrounding("\"").removeSurrounding("'") }.toList())
}
