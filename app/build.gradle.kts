import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val rustProjectDir = file("src/main/rust/hoshiepub")
val sharedRustDir = rootProject.file("shared/sui-study-core")
val boundaryAssetsDir = layout.buildDirectory.dir("generated/assets/japaneseBoundary")
val stageJapaneseBoundary by tasks.registering {
    val source = sharedRustDir.resolve("swift-dictionary/JapaneseBoundary.bin")
    val target = boundaryAssetsDir.map { it.file(source.name) }
    inputs.file(source)
    outputs.file(target)
    doLast {
        val bytes = source.readBytes()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(bytes.size == 65536 && hash == "814cb6135cce85b25899fb3d269759fd8729b423597e95f84b10007c09ed785c") {
            "Unexpected Japanese boundary model. Check the shared/sui-study-core checkout."
        }
        val output = target.get().asFile
        output.parentFile.mkdirs()
        output.writeBytes(bytes)
    }
}
val uniffiOutDir = layout.buildDirectory.dir("generated/source/uniffi/main/kotlin").get().asFile
val rustDebugJniLibsDir = layout.buildDirectory.dir("jniLibs/debug").get().asFile
val rustReleaseJniLibsDir = layout.buildDirectory.dir("jniLibs/release").get().asFile
val cargo = System.getenv("HOME") + "/.cargo/bin/cargo"
// ANDROID_NDK_HOME wins; otherwise the newest NDK installed in the SDK (local.properties sdk.dir,
// then ANDROID_HOME / ANDROID_SDK_ROOT), so a plain `./gradlew` builds without exporting it.
val androidNdkHome: String = System.getenv("ANDROID_NDK_HOME")?.takeIf { file(it).isDirectory }
    ?: run {
        val localSdk = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties"))
            .asText.orNull
            ?.lineSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("sdk.dir=") }
            ?.substringAfter("=")
            ?.trim()
        val versionParts = { name: String -> name.split('.').map { it.toIntOrNull() ?: 0 } }
        val newestFirst = Comparator<File> { a, b ->
            val left = versionParts(a.name)
            val right = versionParts(b.name)
            (0 until maxOf(left.size, right.size))
                .map { (right.getOrElse(it) { 0 }).compareTo(left.getOrElse(it) { 0 }) }
                .firstOrNull { it != 0 } ?: 0
        }
        listOfNotNull(localSdk, System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"))
            .asSequence()
            .mapNotNull { sdk -> file("$sdk/ndk").listFiles()?.filter { it.isDirectory }?.sortedWith(newestFirst)?.firstOrNull() }
            .firstOrNull()
            ?.path
    }
    ?: "/opt/homebrew/share/android-ndk"
val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_FILE").orNull
val releaseKeystorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull
val releaseVersionName = providers.gradleProperty("releaseVersionName").orNull
val releaseVersionCode = providers.gradleProperty("releaseVersionCode").orNull?.toIntOrNull()
// One app, two editions with the same package, key and version: -PvideoPlayer=false builds the
// smaller one without libVLC and without anything about video.
val videoPlayer = providers.gradleProperty("videoPlayer").orNull?.toBooleanStrict() ?: true
// Short git commit of the build, surfaced in-app (Settings) so a build can be identified at a
// glance — e.g. to confirm a new APK actually installed over an old one.
val gitSha: String = runCatching {
    providers.exec {
        commandLine("git", "rev-parse", "--short=10", "HEAD")
    }.standardOutput.asText.get().trim()
}.getOrDefault("unknown")
if (providers.gradleProperty("releaseVersionCode").isPresent && releaseVersionCode == null) {
    throw GradleException("releaseVersionCode must be an integer.")
}
val releaseSigningValues = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val isReleaseSigningRequested = releaseSigningValues.any { !it.isNullOrBlank() }
val isReleaseSigningConfigured = releaseSigningValues.all { !it.isNullOrBlank() } &&
    releaseKeystorePath?.let { file(it).isFile } == true

if (isReleaseSigningRequested && !isReleaseSigningConfigured) {
    throw GradleException(
        "Release signing requires ANDROID_KEYSTORE_FILE, ANDROID_KEYSTORE_PASSWORD, " +
            "ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD, and the keystore file must exist."
    )
}

val hostLibExtension = when {
    System.getProperty("os.name").lowercase().contains("mac") -> "dylib"
    System.getProperty("os.name").lowercase().contains("win") -> "dll"
    else -> "so"
}

android {
    namespace = "moe.antimony.hoshi"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "moe.antimony.hoshi"
        minSdk = 28
        targetSdk = 36
        versionCode = 10311
        versionName = "1.2.10"
        releaseVersionCode?.let { versionCode = it }
        releaseVersionName?.let { versionName = it }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
        buildConfigField("boolean", "VIDEO_PLAYER", "$videoPlayer")
        manifestPlaceholders["videoPlayer"] = "$videoPlayer"
        externalNativeBuild {
            cmake {
                targets += "hoshidicts_jni"
                targets += "hoshi_llama_jni"
            }
        }
    }

    if (isReleaseSigningConfigured) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    testOptions {
        // Failure paths log through android.util.Log; a stubbed Log must not turn a real
        // sync error into "Method not mocked" inside a JVM unit test.
        unitTests.isReturnDefaultValues = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "Seiun Debug"
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            manifestPlaceholders["appLabel"] = "Seiun"
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
            if (isReleaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                // No official release keystore was provided. Rather than emit an
                // uninstallable unsigned APK, produce an installable *fork* build: carry
                // the `.debug` applicationId suffix and sign with the universal Android
                // debug keystore. It is still a real release build (minified, resource-
                // shrunk, not debuggable), but shares the package name and signing key of
                // a debug build of this fork, so it installs as an in-place update over
                // one — keeping the user's library, reading progress and dictionaries.
                applicationIdSuffix = ".debug"
                signingConfig = signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        generateLocaleConfig = true
    }
    packaging {
        // Keep the standalone APK small without dropping VLC codecs. Android extracts
        // these libraries on install instead of mapping them directly from the APK.
        jniLibs.useLegacyPackaging = true
        resources.merges += setOf(
            "META-INF/LICENSE.md",
            "META-INF/NOTICE.md",
            "META-INF/CONTRIBUTORS.md",
        )
    }
    lint {
        disable += "DirectSystemCurrentTimeMillisUsage"
        // The fork's EPUB strip collapses two distinct import code paths into the same
        // user-visible message (e.g. "Failed to import manga." for both single-file and
        // multi-file flows). The AnkiDroid plugin's DuplicateCrowdInStrings check is meant
        // for translator-confusion prevention; here the duplication is intentional.
        disable += "DuplicateCrowdInStrings"
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    sourceSets["main"].java.directories.add(sharedRustDir.resolve("android/java").absolutePath)
    sourceSets["main"].kotlin.directories.add(sharedRustDir.resolve("android/kotlin").absolutePath)
    sourceSets["test"].kotlin.directories.add(sharedRustDir.resolve("tests/book-sync/kotlin").absolutePath)
    sourceSets["main"].assets.directories.add(sharedRustDir.resolve("review/dist").absolutePath)
    sourceSets["main"].assets.directories.add(boundaryAssetsDir.get().asFile.absolutePath)
    sourceSets["main"].java.directories.add(uniffiOutDir.absolutePath)
    sourceSets["debug"].jniLibs.directories.add(rustDebugJniLibsDir.absolutePath)
    sourceSets["release"].jniLibs.directories.add(rustReleaseJniLibsDir.absolutePath)
    // Share one tracked iOS ZIP64 fixture between JVM and Android tests.
    sourceSets["androidTest"].assets.srcDir("src/test/resources")
    sourceSets["androidTest"].assets.directories.add(sharedRustDir.resolve("fixtures").absolutePath)
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.exoplayer)
    // Compile-only still builds the player's sources, but packages nothing. R8 then drops the
    // video screens, which BuildConfig.VIDEO_PLAYER makes unreachable.
    if (videoPlayer) implementation(libs.videolan.libvlc) else compileOnly(libs.videolan.libvlc)
    // Bundled Japanese OCR keeps paused frames local, including on offline devices.
    val frameOcr = "com.google.mlkit:text-recognition-japanese:16.0.1"
    if (videoPlayer) implementation(frameOcr) else compileOnly(frameOcr)
    implementation(libs.okhttp)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.ankidroid.api)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    implementation(libs.kuromoji.ipadic)
    implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    // JVM WebView message tests exercise Android JSON parsing and callback dispatch.
    testRuntimeOnly("org.json:json:20240303")
    testImplementation(libs.junit)
    testRuntimeOnly("net.java.dev.jna:jna:${libs.versions.jna.get()}@jar")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation("org.nanohttpd:nanohttpd:2.3.1")
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

val buildRustHost by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    inputs.file(sharedRustDir.resolve("Cargo.toml"))
    inputs.dir(sharedRustDir.resolve("src"))
    inputs.dir(sharedRustDir.resolve("native"))
    inputs.dir(sharedRustDir.resolve("apple/Resources"))
    inputs.file(sharedRustDir.resolve("build.rs"))
    outputs.file(rustProjectDir.resolve("target/debug/libhoshiepub.$hostLibExtension"))

    commandLine(cargo, "build", "--locked", "--lib")
}

val generateUniffiKotlin by tasks.registering(Exec::class) {
    dependsOn(buildRustHost)
    workingDir = rustProjectDir

    val hostLibPath = rustProjectDir.resolve("target/debug/libhoshiepub.$hostLibExtension")

    inputs.file(hostLibPath)
    inputs.file(rustProjectDir.resolve("uniffi.toml"))
    inputs.file(rustProjectDir.resolve("Cargo.toml"))
    inputs.file(rustProjectDir.resolve("Cargo.lock"))
    outputs.dir(uniffiOutDir)

    commandLine(
        cargo,
        "run",
        "--locked",
        "--features",
        "bindgen",
        "--bin",
        "uniffi-bindgen",
        "--",
        "generate",
        "--library",
        hostLibPath.absolutePath,
        "--config",
        rustProjectDir.resolve("uniffi.toml").absolutePath,
        "--language",
        "kotlin",
        "--out-dir",
        uniffiOutDir.absolutePath,
        "--no-format",
    )
}

val buildRustAndroidDebug by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    environment("ANDROID_NDK_HOME", androidNdkHome)
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    inputs.file(sharedRustDir.resolve("Cargo.toml"))
    inputs.dir(sharedRustDir.resolve("src"))
    inputs.dir(sharedRustDir.resolve("native"))
    inputs.dir(sharedRustDir.resolve("apple/Resources"))
    inputs.file(sharedRustDir.resolve("build.rs"))
    inputs.property("androidNdkHome", androidNdkHome)
    outputs.files(
        rustDebugJniLibsDir.resolve("arm64-v8a/libhoshiepub.so"),
        rustDebugJniLibsDir.resolve("x86_64/libhoshiepub.so"),
        rustDebugJniLibsDir.resolve("arm64-v8a/libc++_shared.so"),
        rustDebugJniLibsDir.resolve("x86_64/libc++_shared.so"),
    )

    commandLine(
        cargo,
        "ndk",
        "--link-libcxx-shared",
        "-t",
        "arm64-v8a",
        "-t",
        "x86_64",
        "-o",
        rustDebugJniLibsDir.absolutePath,
        "build",
        "--locked",
        "--lib",
    )
}

val buildRustAndroidRelease by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    environment("ANDROID_NDK_HOME", androidNdkHome)
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    inputs.file(sharedRustDir.resolve("Cargo.toml"))
    inputs.dir(sharedRustDir.resolve("src"))
    inputs.dir(sharedRustDir.resolve("native"))
    inputs.dir(sharedRustDir.resolve("apple/Resources"))
    inputs.file(sharedRustDir.resolve("build.rs"))
    inputs.property("androidNdkHome", androidNdkHome)
    outputs.files(
        rustReleaseJniLibsDir.resolve("arm64-v8a/libhoshiepub.so"),
        rustReleaseJniLibsDir.resolve("arm64-v8a/libc++_shared.so"),
    )

    commandLine(
        cargo,
        "ndk",
        "--link-libcxx-shared",
        "-t",
        "arm64-v8a",
        "-o",
        rustReleaseJniLibsDir.absolutePath,
        "build",
        "--locked",
        "--lib",
        "--release",
    )
}

tasks.named("preBuild") {
    dependsOn(generateUniffiKotlin, stageJapaneseBoundary)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(generateUniffiKotlin)
    source(uniffiOutDir)
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(buildRustHost)
    // Core logic can change without changing the generated Kotlin bindings.
    inputs.file(rustProjectDir.resolve("target/debug/libhoshiepub.$hostLibExtension"))
    systemProperty("jna.library.path", rustProjectDir.resolve("target/debug").absolutePath)
    inputs.file(sharedRustDir.resolve("tests/fixtures/statistics_merge_android.json"))
    inputs.dir(sharedRustDir.resolve("fixtures"))
    // Opting into external deployment tests changes coverage; never reuse a result from
    // a differently configured invocation. The release gate explicitly sets this to 0.
    val liveSyncOptIn = providers.environmentVariable("HOSHI_ENABLE_LIVE_SYNC_TESTS").orElse("0")
    inputs.property("liveSyncOptIn", liveSyncOptIn)
    environment("HOSHI_ENABLE_LIVE_SYNC_TESTS", liveSyncOptIn.get())
    if (liveSyncOptIn.get() == "1") {
        // The opted-in server and its temporary credentials belong to this invocation.
        // A cached Test environment can point to the previous run's stopped server.
        notCompatibleWithConfigurationCache("Live Book Sync tests require the current server environment")
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("The external server state can change independently of the test inputs") { true }
    }
    // NewsPublisherInteropTest executes these Python sources and fixtures. A Python-only
    // edit must invalidate the JVM test result just like a Kotlin test-source edit does.
    inputs.files(rootProject.fileTree("tools") {
        include("news/**/*.py", "news/**/*.json", "news/tutor-prompt.md", "sync-test-server/*.py")
    }).withPropertyName("pythonIntegrationSources").withPathSensitivity(PathSensitivity.RELATIVE)
}

afterEvaluate {
    tasks.named("preDebugBuild") {
        dependsOn(buildRustAndroidDebug)
    }
    tasks.named("preReleaseBuild") {
        dependsOn(buildRustAndroidRelease)
    }
}
