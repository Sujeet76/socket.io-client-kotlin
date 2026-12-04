import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Shared by every pure-JVM module: Kotlin 2 with warnings as errors, JVM 17
// bytecode (Android D8 and every supported JDK read it), JUnit Platform tests.
// The main code of published library modules is Java 11 bytecode against the JDK 11 API,
// so an app that targets Java 11 can inline the public inline functions; tests
// stay on 17, which JUnit 6 needs.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jmailen.kotlinter")
    id("dev.detekt")
}

val libs = the<VersionCatalogsExtension>().named("libs")

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
        // Modules of this repository may use each other's internal API.
        if (project.name !in setOf("engineio-parser", "socketio-parser", "parser-parity")) {
            optIn.add("io.github.kaeferfreund.socketio.engineio.InternalSocketIOApi")
        }
    }
}

// Tests drive virtual time with the experimental kotlinx-coroutines-test API.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// socketio-testing, a JVM test harness that uses the JDK 16+ API, stays on 17.
fun Task.isPublishedMain(main: String) =
    name == main && project.pluginManager.hasPlugin("socketio.publish") && project.name != "socketio-testing"

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    val release = if (isPublishedMain("compileKotlin")) 11 else 17
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(release.toString()))
        freeCompilerArgs.add("-Xjdk-release=$release")
    }
}

tasks.withType<JavaCompile>().configureEach {
    // Also sets the published variants' JVM version attribute to 11.
    if (isPublishedMain("compileJava")) options.release.set(11)
}

dependencies {
    "testImplementation"(platform(libs.findLibrary("junit-bom").get()))
    "testImplementation"(libs.findLibrary("junit-jupiter").get())
    "testRuntimeOnly"(libs.findLibrary("junit-platform-launcher").get())
    "testImplementation"(libs.findLibrary("coroutines-test").get())
    "testImplementation"(kotlin("test-junit5"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    maxHeapSize = "1g"
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = providers.gradleProperty("showTestOutput").isPresent
    }
    // A skipped test is never evidence: the parity gate (CI, or
    // check-parity-contracts.py --strict --junit) rejects any skipped or failed
    // test in the JUnit XML. With extension autodetection off, no extension on
    // the classpath can switch tests off unnoticed.
    systemProperty("junit.jupiter.extensions.autodetection.enabled", "false")
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.layout.projectDirectory.file("config/detekt.yml"))
    parallel = true
}
