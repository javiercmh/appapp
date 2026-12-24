import java.util.Properties
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
}

val chimeraInput = providers.gradleProperty("chimeraInput").orNull?.let(::file)
if (chimeraInput != null) {
    layout.buildDirectory.set(chimeraInput.resolve("build"))
}
val chimeraProps = Properties().apply {
    chimeraInput?.resolve("build.properties")?.inputStream()?.use { load(it) }
}

fun buildSetting(key: String, defaultValue: String): String =
    chimeraProps.getProperty(key)?.takeIf { it.isNotBlank() } ?: defaultValue

val appIdValue = buildSetting("applicationId", "com.wynh.chimera.demo")
val appVersionCode = buildSetting("versionCode", "1").toIntOrNull()?.coerceAtLeast(1) ?: 1
val appVersionName = buildSetting("versionName", "1.0.0")
val appNameValue = buildSetting("appName", "Chimera")
val appLinkSchemeValue = buildSetting("appLinkScheme", "chimera-app")
val screenOrientationValue = buildSetting("screenOrientation", "unspecified")
val signingPrefix = chimeraProps.getProperty("signingPrefix")?.trim().orEmpty()

fun signingValue(suffix: String): String? {
    providers.environmentVariable("CHIMERA_SIGNING_" + suffix).orNull?.takeIf { it.isNotBlank() }?.let { return it }
    if (signingPrefix.isEmpty()) return null
    val key = signingPrefix + suffix
    return providers.gradleProperty(key).orNull?.takeIf { it.isNotBlank() }
        ?: System.getenv(key)?.takeIf { it.isNotBlank() }
}

val releaseStoreFile = signingValue("STORE_FILE")
val releaseStorePassword = signingValue("STORE_PASSWORD")
val releaseKeyAlias = signingValue("KEY_ALIAS")
val releaseKeyPassword = signingValue("KEY_PASSWORD")
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

abstract class PrepareStarterDemo : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations
    @get:InputFile abstract val generator: RegularFileProperty
    @get:InputDirectory abstract val template: DirectoryProperty
    @get:Input abstract val revision: Property<String>
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction
    fun generate() {
        execOperations.exec { commandLine("python3", generator.get().asFile, assets.get().asFile) }
    }
}

val starterDemoAssets = tasks.register<PrepareStarterDemo>("prepareStarterDemo") {
    assets.set(layout.buildDirectory.dir("starter-demo/assets"))
    generator.set(rootProject.layout.projectDirectory.file("scripts/prepare-chimera-demo.py"))
    template.set(rootProject.layout.projectDirectory.dir("app/src/main/assets/starter_template"))
    revision.set(providers.exec {
        workingDir(rootProject.projectDir)
        commandLine("git", "rev-parse", "HEAD")
    }.standardOutput.asText.map(String::trim))
}

android {
    namespace = "com.wynh.chimera"
    compileSdk = 37

    defaultConfig {
        applicationId = appIdValue
        minSdk = 26
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
        manifestPlaceholders["appName"] = appNameValue
        manifestPlaceholders["appLinkScheme"] = appLinkSchemeValue
        manifestPlaceholders["appIcon"] = buildSetting("appIcon", "@mipmap/ic_launcher")
        manifestPlaceholders["appRoundIcon"] = buildSetting("appIcon", "@mipmap/ic_launcher_round")
        manifestPlaceholders["screenOrientation"] = screenOrientationValue
        buildConfigField("String", "APP_LINK_SCHEME", "\"$appLinkSchemeValue\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(checkNotNull(releaseStoreFile))
                storePassword = checkNotNull(releaseStorePassword)
                keyAlias = checkNotNull(releaseKeyAlias)
                keyPassword = checkNotNull(releaseKeyPassword)
            }
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("github") { dimension = "distribution" }
        create("store") { dimension = "distribution" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    if (chimeraInput != null) {
        sourceSets.getByName("main").assets.directories.add(chimeraInput.resolve("assets").absolutePath)
        sourceSets.getByName("main").res.directories.add(chimeraInput.resolve("res").absolutePath)
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    doFirst {
        check(chimeraInput != null) { "Build release payloads with chimera/chimera build --release." }
        check(hasReleaseSigning) {
            val prefix = signingPrefix.ifEmpty { "CHIMERA_RELEASE_" }
            "Release signing is not configured. Set ${prefix}STORE_FILE, " +
                "${prefix}STORE_PASSWORD, ${prefix}KEY_ALIAS, and ${prefix}KEY_PASSWORD."
        }
    }
}
tasks.matching { it.name in setOf("preGithubReleaseBuild", "preStoreReleaseBuild") }.configureEach {
    dependsOn(verifyReleaseSigning)
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":runtime"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.gson)
    implementation(libs.nimbus.jose.jwt)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.lifecycle.runtime)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso)
}

androidComponents {
    onVariants { variant ->
        chimeraInput?.resolve("AndroidManifest.xml")?.takeIf { it.isFile }?.let {
            variant.sources.manifests.addStaticManifestFile(it.absolutePath)
        }
        if (chimeraInput == null && variant.buildType == "debug") {
            variant.sources.assets?.addGeneratedSourceDirectory(starterDemoAssets, PrepareStarterDemo::assets)
        }
        variant.androidTest?.sources?.kotlin?.addStaticSourceDirectory("../runtime/device-tests")
    }
}
