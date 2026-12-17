import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.toolchain.JavaLanguageVersion
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

/** SHA-256 hex of a file. Fails configuration when the file is absent. */
fun sha256File(f: java.io.File): String {
    if (!f.isFile) error("SHA-256 input is not a file: ${f.path}")
    val md = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { inp ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = inp.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { b -> "%02x".format(b) }
}

// versionCode policy (orchestration-example android-gradle kit, canon 5147fc3; see play-publish):
// app/versionCode.txt is the base; store versionCode = base*10 + digit (0 Play AAB, 1 armeabi-v7a,
// 2 arm64-v8a, 3 x86_64, 4-9 reserved). ./build_app --play takes the next base from
// play-publish --next-base. The F-Droid metadata (fdroid/com.davidlang.vehicleexpensesautomated.yml)
// gives each ABI build entry the same code; its CurrentVersionCode is the x86_64 code (highest).
val versionBase = file("versionCode.txt").readText().trim().toInt()
require(versionBase in 1..210_000_000) { "app/versionCode.txt base $versionBase is out of range" }

android {
    namespace = "com.davidlang.vehicleexpensesautomated"
    compileSdk = 36

    dependenciesInfo {
        // F-Droid rejects APKs with AGP's Google-encrypted DependencyInfoBlock (0x504b4453).
        // Disabling both is standard for dual Play Store + F-Droid apps and blocks neither store.
        includeInApk = false
        includeInBundle = false
    }

    defaultConfig {
        applicationId = "com.davidlang.vehicleexpensesautomated"
        minSdk = 26
        targetSdk = 36
        versionCode = versionBase * 10          // digit 0: the Play AAB; each ABI flavor below adds its digit
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // versionName: the build kit's rule (android-build-info version-name): git describe of the
        // newest commit that changed a build input, so docs/TODO/recipe-only commits keep the name;
        // the same on any branch, detached, after a merge and in F-Droid's clone.
        val described = providers.exec {
            workingDir = project.rootDir
            isIgnoreExitValue = true
            commandLine("python3", "android-build-info", "version-name")
        }
        val describeResult = described.result.get()
        if (describeResult.exitValue != 0) {
            val describeErr = described.standardError.asText.get().trim()
            error("versionName: android-build-info version-name failed" + if (describeErr.isEmpty()) "" else "\n$describeErr")
        }
        val rawVersion = described.standardOutput.asText.get().trim()
        if (rawVersion.isEmpty()) {
            error("versionName: android-build-info version-name printed nothing")
        }

        // Fingerprint product paddle light SOs for internal BuildConfig fields so QA
        // reports and debug dumps self-describe the native library under test.
        // Format: so<8> where <8> is sha256 of "abi=sha|..." over all shipped ABIs.
        // Paddle natives come straight from the pin artifact dir (single source of truth).
        val jniRoot = rootProject.file("third_party/paddle/artifact/jni")
        val soAbis = listOf("x86_64", "arm64-v8a", "armeabi-v7a")
        val soShaByAbi = soAbis.associateWith { abi ->
            val soFile = file("$jniRoot/$abi/libpaddle_light_api_shared.so")
            if (soFile.isFile) sha256File(soFile) else "absent"
        }
        if (soShaByAbi.values.all { it == "absent" }) {
            error("No Paddle light SOs found under $jniRoot (run ./third_party/fetch-deps build paddle)")
        }
        val soJoin = soAbis.joinToString("|") { abi -> "$abi=${soShaByAbi[abi]}" }
        val soStamp8 = MessageDigest.getInstance("SHA-256")
            .digest(soJoin.toByteArray(Charsets.UTF_8))
            .joinToString("") { b -> "%02x".format(b) }
            .take(8)
        // versionName matches raw git describe (standard build_app / F-Droid metadata contract).
        // PADDLE_SO_* fingerprint fields live in BuildConfig only for QA / debug reporting.
        // Per-ABI shas are recorded in third_party/paddle/libpin.toml ([[artifact]] sha256).
        versionName = rawVersion
        buildConfigField("String", "VERSION_NAME", "\"${rawVersion}\"")
        buildConfigField("String", "PADDLE_SO_STAMP", "\"so$soStamp8\"")
        buildConfigField("String", "PADDLE_SO_X86_64", "\"${soShaByAbi["x86_64"]}\"")
        buildConfigField("String", "PADDLE_SO_ARM64_V8A", "\"${soShaByAbi["arm64-v8a"]}\"")
        buildConfigField("String", "PADDLE_SO_ARMEABI_V7A", "\"${soShaByAbi["armeabi-v7a"]}\"")
        val googleOAuthClientId = providers.gradleProperty("veGoogleOAuthClientId").orElse("").get()
        val microsoftOAuthClientId = providers.gradleProperty("veMicrosoftOAuthClientId").orElse("").get()
        buildConfigField("String", "GOOGLE_OAUTH_CLIENT_ID", "\"${googleOAuthClientId}\"")
        buildConfigField("String", "MICROSOFT_OAUTH_CLIENT_ID", "\"${microsoftOAuthClientId}\"")

        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_shared"
                // 16KB page size (Android 15+ / Play): explicit for all ABIs including armv7
                // (NDK r28 defaults 16KB on 64-bit; armv7 still needs the linker flag).
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
    }
    // One APK per device ABI. That ABI's .nb files are inside libpaddle_models.so.
    flavorDimensions += "abi"
    productFlavors {
        create("arm64") {
            dimension = "abi"
            versionCode = versionBase * 10 + 2
            ndk { abiFilters += "arm64-v8a" }
        }
        create("armv7") {
            dimension = "abi"
            versionCode = versionBase * 10 + 1
            ndk { abiFilters += "armeabi-v7a" }
        }
        create("x86_64") {
            dimension = "abi"
            versionCode = versionBase * 10 + 3
            ndk { abiFilters += "x86_64" }
        }
        // Play bundle only (./build_app --bundle runs bundlePlayRelease): all three ABIs in one AAB.
        // Play splits lib/<abi>/, including libpaddle_models.so. Models are not assets.
        // armeabi-v7a stays a product flavor for the standard build and is in this bundle.
        create("play") {
            dimension = "abi"
            versionCode = versionBase * 10 + 0
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        }
    }
    // Default aapt ignore plus timestamped model leftovers (*.nb.bak.*).
    // localeFilters are resource qualifiers. "en" is values/. No hand-written locales_config.xml.
    androidResources {
        generateLocaleConfig = true
        localeFilters += listOf(
            "en",
            "af", "am", "as", "az", "b+ceb", "b+en+001", "b+es+419", "b+sr+Latn",
            "be", "bg", "bn", "bs", "ca", "cs", "cy", "da", "de", "el",
            "en-rAU", "en-rCA", "en-rGB", "en-rIN",
            "es", "es-rUS", "et", "eu", "fi", "fo", "fr", "fr-rCA", "fy", "ga", "gd", "gl", "gu",
            "ha", "hi", "hr", "hu", "hy", "ig", "in", "is", "it", "ja", "jv", "ka", "kk", "km", "kn",
            "ko", "ku", "ky", "lb", "lo", "lt", "lv", "mg", "mi", "mk", "ml", "mn", "mr", "ms", "mt",
            "my", "nb", "ne", "nl", "nn", "or", "pa", "pl", "pt", "pt-rPT", "qu", "ro", "rm", "ru",
            "rw", "si", "sk", "sl", "so", "sq", "sr", "su", "sv", "sw", "ta", "te", "tg", "th", "tk",
            "tl", "tr", "tt", "uk", "uz", "vi", "xh", "yo", "zh-rCN", "zh-rHK", "zh-rTW", "zu",
        )
        ignoreAssetsPattern =
            "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:*.bak*"
    }
    // debug: the real app. qa: side-by-side test app. release matches debug.
    testBuildType = "qa"
    buildTypes {
        getByName("debug") {
            externalNativeBuild {
                cmake {
                    arguments += "-DVE_EMBED_EXP_DET=OFF"
                }
            }
            buildConfigField("boolean", "TEST_BUILD", "false")
            buildConfigField("String", "APP_SCHEME", "\"vehicleexpenses\"")
            manifestPlaceholders["appLabel"] = "VehicleExpenses"
            manifestPlaceholders["appScheme"] = "vehicleexpenses"
            manifestPlaceholders["appAuthRedirectScheme"] = "com.davidlang.vehicleexpensesautomated"
        }
        create("qa") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".test"
            versionNameSuffix = "-test"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "TEST_BUILD", "true")
            buildConfigField("String", "APP_SCHEME", "\"vehicleexpensestest\"")
            manifestPlaceholders["appLabel"] = "VE Test"
            manifestPlaceholders["appScheme"] = "vehicleexpensestest"
            manifestPlaceholders["appAuthRedirectScheme"] = "com.davidlang.vehicleexpensesautomated.test"
            externalNativeBuild {
                cmake {
                    // initWith(debug) copies OFF. qa embeds the experiment det; debug and release do not.
                    arguments.clear()
                    arguments += "-DVE_EMBED_EXP_DET=ON"
                }
            }
        }
        release {
            // Play dex scores need R8. debug and qa stay unminified.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            buildConfigField("boolean", "TEST_BUILD", "false")
            buildConfigField("String", "APP_SCHEME", "\"vehicleexpenses\"")
            manifestPlaceholders["appLabel"] = "VehicleExpenses"
            manifestPlaceholders["appScheme"] = "vehicleexpenses"
            manifestPlaceholders["appAuthRedirectScheme"] = "com.davidlang.vehicleexpensesautomated"
            externalNativeBuild {
                cmake {
                    arguments += "-DVE_EMBED_EXP_DET=OFF"
                }
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        jvmToolchain(17)
        compilerOptions {
            freeCompilerArgs.addAll(listOf("-opt-in=androidx.compose.material3.ExperimentalMaterial3Api"))
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    sourceSets {
        getByName("main") {
            // Paddle and OpenCV .so files come straight from pin artifact dirs (single source of truth).
            // (fetch-deps build paddle, fetch-deps build opencv).
            jniLibs.srcDir(rootProject.file("third_party/paddle/artifact/jni"))
            jniLibs.srcDir(rootProject.file("third_party/opencv/artifact/jni"))
            kotlin.srcDir(rootProject.file("build/generated/i18n/kotlin"))
        }
        // Tips: the arm64, armv7 and x86_64 flavors (F-Droid and sideload) share the PayPal/Zelle section.
        for (abiFlavor in listOf("arm64", "armv7", "x86_64")) {
            getByName(abiFlavor) { kotlin.srcDir("src/fdroid/java") }
        }
    }
    packaging {
        jniLibs {
            // Uncompressed + zipaligned natives required for 16KB page devices (AGP 8.5.1+).
            useLegacyPackaging = false
            // ANDROID_STL=c++_shared: AGP packages NDK libc++_shared.so per ABI.
            // pickFirst if more than one dependency also embeds it.
            pickFirsts += "**/libc++_shared.so"
            excludes += "**/*.bak"
            excludes += "**/*.bak.*"
            excludes += "**/*.fat.bak"
        }
        resources {
            excludes.add("META-INF/DEPENDENCIES")
            excludes.add("META-INF/INDEX.LIST")
            // android-mail + android-activation both ship these
            excludes.add("META-INF/LICENSE.md")
            excludes.add("META-INF/NOTICE.md")
            excludes.add("META-INF/LICENSE.txt")
            excludes.add("META-INF/NOTICE.txt")
        }
    }
}

// The play flavor is release-only (playDebug and playQa disabled). ABI flavors stay.
androidComponents {
    beforeVariants { variant ->
        val isPlay = variant.productFlavors.any { it.first == "abi" && it.second == "play" }
        if (isPlay && variant.buildType != "release") {
            variant.enable = false
        }
    }
}

// Catalog -> gitignored strings.xml and the S() resource map, before resources are compiled.
val generateI18nStrings = tasks.register<Exec>("generateI18nStrings") {
    workingDir = rootProject.projectDir
    commandLine("python3", "scripts/i18n_generate_resources.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
}
tasks.matching { task ->
    val n = task.name
    n != "generateI18nStrings" && (
        n == "preBuild" ||
            n.contains("Kotlin") ||
            (n.contains("Resources") && (
                n.startsWith("merge") || n.startsWith("parse") || n.startsWith("process") ||
                    n.startsWith("package") || n.startsWith("generate")
                ))
        )
}.configureEach { dependsOn(generateI18nStrings) }

// Hilt's javac task does not inherit kotlin.jvmToolchain; pin all JavaCompile to JDK 17 via Foojay.
val java17Compiler = javaToolchains.compilerFor {
    languageVersion.set(JavaLanguageVersion.of(17))
}
tasks.withType<JavaCompile>().configureEach {
    javaCompiler.set(java17Compiler)
}

dependencies {
    // OpenCV and Paddle jar bindings straight from pin artifact dirs (single source of truth).
    implementation(files(rootProject.file("third_party/opencv/artifact/opencv-java.jar")))
    // PaddlePredictor.jar straight from the paddle pin artifact dir.
    implementation(files(rootProject.file("third_party/paddle/artifact/PaddlePredictor.jar")))
    implementation("androidx.core:core-ktx:1.13.1")
    // AppCompat locales (AppCompatDelegate.setApplicationLocales) for in-app language packs
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-metadata-jvm:0.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.10.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    // Material Icons (BOM-aligned) — required for Icons.Default.* at runtime
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("net.openid:appauth:0.11.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // Coil for image thumbnails
    implementation("io.coil-kt:coil-compose:2.6.0")
    // Vico charts (Reports Lab) — pin 3.2.3; do NOT use compose-m3 (pulls material3 1.4
    // via JetBrains CMP and breaks ExposedDropdownMenuBox ABI vs Compose BOM 2024.10 / 1.3.x)
    implementation("com.patrykandpatrick.vico:compose:3.2.3")


    // Room DB
    val roomVersion = "2.7.0"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")
    // Hilt
    implementation("com.google.dagger:hilt-android:2.59.2")
    ksp("com.google.dagger:hilt-compiler:2.59.2")
    implementation("androidx.hilt:hilt-navigation-compose:1.3.0")
    implementation("androidx.hilt:hilt-work:1.3.0")
    ksp("androidx.hilt:hilt-compiler:1.3.0")
    // Material Components
    implementation("com.google.android.material:material:1.12.0")
    // Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    ksp("org.jetbrains.kotlinx:kotlinx-metadata-jvm:0.9.0")
    // Google Sheets API for bidirectional sync
    implementation("com.google.api-client:google-api-client:2.5.0")
    implementation("com.google.http-client:google-http-client-gson:1.44.1")
    implementation("com.google.apis:google-api-services-sheets:v4-rev20220927-2.0.0")
    // Google Drive API for photo upload
    implementation("com.google.apis:google-api-services-drive:v3-rev20240509-2.0.0")
    // First-party libraries (third_party pins)
    implementation(files("../third_party/remotetable/artifact/remotetable.aar"))
    implementation(files("../third_party/extractmail/artifact/extractmail.aar"))
    // rclone photo-curated librclone AAR (gomobile; pin under third_party/rclone)
    implementation(files("../third_party/rclone/artifact/librclone.aar"))
    // IMAP (generic folder fetch for email fuel receipts)
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
    // Encrypted prefs for IMAP app passwords
    implementation("androidx.security:security-crypto:1.0.0")
    // CameraX for the new fillup screen.
    // 1.4+ / 1.5+ ship 16KB-aligned libimage_processing_util_jni (unlike OpenCV prebuilts).
    val camerax = "1.6.1"
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    // OpenCV Java bindings (natives and jar: third_party/opencv pin artifact).
    // Natives are pin-built fat libopencv_java4.so (core+imgproc+imgcodecs, 16KB pages).
    // Jar is built from source by the pin build recipe.
    // Do not re-add Maven org.opencv:opencv AAR — it ships full multi-ABI natives and would
    // override / bloat the pin .so.
    // Google Play Billing tips: play flavor only, so the F-Droid flavors have no billing library.
    "playImplementation"("com.android.billingclient:billing-ktx:8.0.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.0.21")
    testImplementation("org.json:json:20240303")

    // Instrumented OCR functional gate (paddle angle→deskew→det→crop→rec)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
