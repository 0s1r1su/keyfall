plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    androidLibrary {
        namespace = "com.keyfall.shared"
        compileSdk = 36
        minSdk = 26

        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            commonWebpackConfig {
                outputFileName = "keyfall-pwa.js"
            }
        }
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.mp.runtime)
            implementation(libs.compose.mp.foundation)
            implementation(libs.compose.mp.ui)
            implementation(libs.compose.mp.material3)
            implementation(libs.compose.mp.ui.tooling.preview)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }

        androidMain.dependencies {
            implementation(libs.androidx.core.ktx)
        }

        wasmJsMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-browser:0.3.1")
            implementation(npm("onnxruntime-web", "1.22.0"))
        }
    }
}

val bundlePwaExtras by tasks.registering {
    val distDir = layout.buildDirectory.dir("dist/wasmJs/productionExecutable")
    val modelFile = rootProject.file("app/src/main/assets/models/keyfall_net_v1.onnx")
    val licenseFile = rootProject.file("app/src/main/assets/models/BEAT_THIS_LICENSE.txt")
    val rootBuildDir = rootProject.layout.buildDirectory

    doLast {
        val out = distDir.get().asFile
        if (!out.exists()) out.mkdirs()

        // Strip source maps from production PWA dist to save ~1.7 MB
        out.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".map", ignoreCase = true) }
            .forEach { it.delete() }

        // Empty .nojekyll so GitHub Pages serves dotfiles and raw .wasm/.mjs cleanly
        out.resolve(".nojekyll").writeText("")

        // Copy bundled Keyfall-Net ONNX model & license
        val modelsDir = out.resolve("models").apply { mkdirs() }
        if (modelFile.exists()) {
            modelFile.copyTo(modelsDir.resolve("keyfall_net_v1.onnx"), overwrite = true)
        } else {
            throw org.gradle.api.GradleException("Missing required ONNX model at ${modelFile.absolutePath}")
        }
        if (licenseFile.exists()) {
            licenseFile.copyTo(modelsDir.resolve("BEAT_THIS_LICENSE.txt"), overwrite = true)
        }

        // Copy self-hosted onnxruntime-web runtime assets from Gradle npm cache
        val ortFiles = setOf(
            "ort.wasm.min.js",
            "ort-wasm-simd-threaded.mjs",
            "ort-wasm-simd-threaded.wasm",
        )
        val ortDir = out.resolve("ort").apply { mkdirs() }
        val searchRoot = rootBuildDir.get().asFile
        val found = mutableSetOf<String>()
        if (searchRoot.exists()) {
            searchRoot.walkTopDown()
                .filter { it.isFile && it.name in ortFiles && it.path.contains("onnxruntime-web") && it.parentFile.name == "dist" }
                .forEach { src ->
                    if (found.add(src.name)) {
                        src.copyTo(ortDir.resolve(src.name), overwrite = true)
                    }
                }
        }
        val missing = ortFiles - found
        if (missing.isNotEmpty()) {
            throw org.gradle.api.GradleException("Required onnxruntime-web dist files not found in ${searchRoot.absolutePath}: $missing")
        }
    }
}

tasks.matching { it.name == "wasmJsBrowserDistribution" }.configureEach {
    finalizedBy(bundlePwaExtras)
}
