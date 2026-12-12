plugins {
    id("com.android.application") version "8.13.0"
    id("org.jetbrains.kotlin.android") version "2.2.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

android {
    namespace = "dev.pocket.workbench"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "dev.pocket.workbench"
        minSdk = 30
        targetSdk = 35
        versionCode = 8
        versionName = "1.3.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.srcDirs("src")
        res.srcDirs("res")
        assets.srcDirs("assets")
        jniLibs.srcDirs("native")
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/toolingAssets"))
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    signingConfigs.getByName("debug") {
        storeFile = file(".local/debug.jks")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
    }
    buildTypes.getByName("release") {
        isDebuggable = false
    }
    packaging {
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/BCKEY.DSA", "META-INF/BCKEY.SF")
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val bundleTooling by tasks.registering(Copy::class) {
    from("tooling") {
        include("package.json", "pnpm-lock.yaml", "*.mjs", "toolchain.json", "install_bun.py")
        into("tooling")
    }
    from(".") {
        include("LICENSE", "NOTICE")
        into("licenses/workbench")
    }
    into(layout.buildDirectory.dir("generated/toolingAssets"))
}
val buildGhostty by tasks.registering(Exec::class) {
    workingDir(rootDir)
    commandLine("bash", "native-src/build-ghostty.sh")
}
tasks.named("preBuild") { dependsOn(bundleTooling) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.00"))
    implementation("androidx.compose.material3:material3:1.5.0-alpha01")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("io.github.Rosemoe.sora-editor:editor:0.23.6")
    implementation("io.github.Rosemoe.sora-editor:language-textmate:0.23.6")
    implementation("io.github.Rosemoe.sora-editor:editor-lsp:0.23.6")
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j:0.24.0")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("androidx.appcompat:appcompat:1.7.1")
}
