// SPDX-License-Identifier: GPL-3.0-or-later
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing material lives outside the repository (see README, "Release signing").
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) keystorePropertiesFile.inputStream().use { load(it) }
}

android {
    namespace = "com.fearmikey.takwave"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.fearmikey.takwave"
        minSdk = 29
        targetSdk = 35
        versionCode = 8
        versionName = "0.5.0-rc1"
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // Test builds install next to the release as "TAKwave Test".
        debug {
            applicationIdSuffix = ".test"
            versionNameSuffix = "-test"
        }
        release {
            optimization {
                enable = true
            }
            // Keep local Git metadata out of the APK so F-Droid can reproduce the build.
            vcsInfo {
                include = false
            }
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = false
    }
    dependenciesInfo {
        // The dependency metadata block is encrypted with a Google key; F-Droid rejects it.
        includeInApk = false
        includeInBundle = false
    }
    packaging {
        resources {
            excludes += setOf("META-INF/*.version", "META-INF/versions/9/OSGI-INF/MANIFEST.MF", "DebugProbesKt.bin")
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":usbserial"))
    implementation(project(":xmlparser"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
}

/**
 * FOSS guard: fails the build when a Google Play Services, Firebase, ML Kit or Play Billing
 * artifact appears anywhere in a resolved runtime classpath. Required by AGENTS.md.
 */
abstract class ForbiddenDependencyCheck : DefaultTask() {
    @get:Input
    abstract val coordinates: ListProperty<String>

    @get:Input
    abstract val forbiddenPrefixes: ListProperty<String>

    @TaskAction
    fun check() {
        val bad = coordinates.get().filter { c -> forbiddenPrefixes.get().any { c.startsWith(it) } }.distinct()
        if (bad.isNotEmpty()) {
            throw GradleException(
                "Forbidden non-FOSS dependencies in the resolved graph:\n" + bad.joinToString("\n") { "  $it" },
            )
        }
        logger.lifecycle("FOSS dependency check passed (${coordinates.get().size} artifacts inspected).")
    }
}

val checkFossDependencies = tasks.register<ForbiddenDependencyCheck>("checkFossDependencies") {
    group = "verification"
    description = "Fails if any Google Play Services / Firebase / ML Kit artifact is in the dependency graph."
    forbiddenPrefixes.set(
        listOf(
            "com.google.android.gms:",
            "com.google.firebase:",
            "com.google.mlkit:",
            "com.android.billingclient:",
            "com.google.android.play:",
            "com.android.installreferrer:",
        ),
    )
    coordinates.set(
        provider {
            configurations
                .filter { it.isCanBeResolved && it.name.endsWith("RuntimeClasspath") }
                .flatMap { cfg ->
                    cfg.incoming.resolutionResult.allComponents.mapNotNull { c ->
                        c.moduleVersion?.let { "${it.group}:${it.name}:${it.version}" }
                    }
                }
                .distinct()
                .sorted()
        },
    )
}

tasks.named("preBuild") {
    dependsOn(checkFossDependencies)
}

/**
 * In-app "What's new" notes (DECISIONS 186): copies the fastlane store changelogs
 * (`changelogs/<versionCode>.txt`) into the assets as `whatsnew/<versionCode>.txt` and writes
 * `whatsnew/index.txt`, one "<versionCode> <versionName>" line per changelog in code order, with
 * the names from `whatsnew-versions.txt`. Byte-for-byte copies, stable order, no timestamps or
 * paths, so the APK stays reproducible. Fails when a changelog has no name, or when the
 * current versionCode's name differs from versionName (a release step was missed).
 */
abstract class GenerateWhatsNew : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val changelogs: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val names: RegularFileProperty

    @get:Input
    abstract val currentCode: Property<Int>

    @get:Input
    abstract val currentName: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val nameOf = names.get().asFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { line ->
                val parts = line.split(Regex("\\s+"))
                val code = parts[0].toIntOrNull()
                if (parts.size != 2 || code == null || code <= 0) {
                    throw GradleException("${names.get().asFile.name}: expected \"<versionCode> <versionName>\", got \"$line\"")
                }
                code to parts[1]
            }
        val notes = changelogs.files
            .mapNotNull { f -> Regex("([1-9][0-9]*)\\.txt").matchEntire(f.name)?.let { it.groupValues[1].toInt() to f } }
            .sortedBy { it.first }
        val missing = notes.map { it.first }.filter { it !in nameOf }
        if (missing.isNotEmpty()) {
            throw GradleException("Add the versionName of versionCode ${missing.joinToString()} to app/whatsnew-versions.txt")
        }
        val current = currentCode.get()
        if (notes.any { it.first == current } && nameOf[current] != currentName.get()) {
            throw GradleException(
                "app/whatsnew-versions.txt names versionCode $current \"${nameOf[current]}\", but versionName is \"${currentName.get()}\"",
            )
        }
        val root = outputDir.get().asFile
        root.deleteRecursively()
        val dir = root.resolve("whatsnew").apply { mkdirs() }
        for ((code, file) in notes) file.copyTo(dir.resolve("$code.txt"))
        dir.resolve("index.txt").writeText(notes.joinToString("") { "${it.first} ${nameOf.getValue(it.first)}\n" }, Charsets.UTF_8)
    }
}

androidComponents {
    onVariants { variant ->
        val code = android.defaultConfig.versionCode
        val name = android.defaultConfig.versionName
        val task = tasks.register<GenerateWhatsNew>("generate${variant.name.replaceFirstChar { it.uppercase() }}WhatsNew") {
            changelogs.from(rootProject.fileTree("fastlane/metadata/android/en-US/changelogs") { include("*.txt") })
            names.set(layout.projectDirectory.file("whatsnew-versions.txt"))
            currentCode.set(code)
            currentName.set(name)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, GenerateWhatsNew::outputDir)
    }
}
