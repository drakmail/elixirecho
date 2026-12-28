plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
    id("com.google.devtools.ksp") version "2.3.16"
}

android {
    namespace = "org.echolinux.android"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    ndkVersion = "29.0.14206865"
    System.getenv("ANDROID_NDK_ROOT")?.let { ndkPath = it }
    defaultConfig {
        applicationId = "cloud.aiomi.echo"
        resValue("string", "app_name", "Echo")
        // Echo's own server, see services/turn. An empty setting means the default too, so that
        // nobody builds an APK without TURN by accident. That takes the word "none".
        val turnEndpoint =
            listOf(findProperty("echoTurnEndpoint") as String?, System.getenv("ECHO_TURN_ENDPOINT"))
                .firstOrNull { !it.isNullOrBlank() }
                ?.trim() ?: "https://turn.aiomi.cloud/v1/turn"
        require(turnEndpoint == "none" || turnEndpoint.startsWith("https://")) {
            "echoTurnEndpoint must be an https:// URL or none"
        }
        resValue("string", "turn_endpoint", if (turnEndpoint == "none") "" else turnEndpoint)
        // The relays of all clients, see Wire.
        val relays =
            rootProject.file("../shared-native/relays.txt").readLines().filterNot {
                it.isBlank() || it.startsWith("#")
            }
        buildConfigField(
            "String[]",
            "RELAYS",
            relays.joinToString(prefix = "{", postfix = "}") { "\"$it\"" },
        )
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk.abiFilters += listOf("arm64-v8a", "x86_64")
    }
    buildFeatures {
        buildConfig = true
        compose = true
        resValues = true
    }
    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            resValue("string", "app_name", "Echo Dev")
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        create("staging") {
            initWith(getByName("release"))
            applicationIdSuffix = ".staging"
            resValue("string", "app_name", "Echo Test")
            versionNameSuffix = "-test"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].jniLibs.directories.add(
        layout.buildDirectory.dir("jniLibs").get().asFile.absolutePath
    )
    // The list of emoji for all clients.
    val sharedAssets = rootProject.file("../shared-native/assets")
    sourceSets["main"].res.directories.add(sharedAssets.path)
    // The licences of everything in the APK, the app shows them in its settings.
    val licenses =
        listOf("licenses", "../shared-native/licenses").map { rootProject.file(it).path }
    sourceSets["main"].assets.directories.addAll(licenses)
    testOptions.unitTests.all {
        it.inputs.dir("src/main/res")
        it.inputs.dir(sharedAssets)
        it.inputs.files("build.gradle.kts", licenses.map(::fileTree))
        // WebTest runs the web client.
        it.inputs.files("../../bots/deno.json", "../../shared-native/relays.txt")
        it.inputs.files(fileTree("../../shared-native/web"), fileTree("../../web/app/src"))
        it.systemProperty(
            "java.library.path",
            rootProject.file("build/android-host").absolutePath,
        )
        it.systemProperty("echo.peer", rootProject.file("build/android-host/peer").absolutePath)
    }
    packaging.jniLibs.useLegacyPackaging = true
    packaging.resources.excludes += setOf("META-INF/LICENSE*.md", "META-INF/NOTICE*.md")
}

// Keep the Android ABI outputs under build/ so clean removes them. Gradle
// must never silently produce an APK missing the protocol or embedded Tor.
val buildNative =
    tasks.register<Exec>("buildNative") {
        val root = rootProject.projectDir.parentFile
        workingDir = root
        inputs.files(
            fileTree("../native"),
            file("../tools/native"),
            root.resolve("rust-toolchain.toml"),
            fileTree(root.resolve("shared-native")) {
                exclude("build/**", "tests/**", "web/**", "tor/target/**")
                // The parts of other clients.
                exclude("tor/bindgen/**", "tor/socks/**", "tor/swift/**")
            },
        )
        outputs.files(
            listOf("arm64-v8a", "x86_64").map { abi ->
                layout.buildDirectory.file("jniLibs/$abi/libecho.so")
            }
        )
        commandLine("bash", "android-native/tools/native", "arm64-v8a", "x86_64")
    }

tasks
    .matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach {
        dependsOn(buildNative)
    }

ksp { arg("room.schemaLocation", file("schemas").path) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("net.zetetic:sqlcipher-android:4.22.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.google.zxing:core:3.6.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("org.unifiedpush.android:connector:3.3.6")
    implementation("org.unifiedpush.android:embedded-fcm-distributor:3.1.0")
    implementation("com.google.crypto.tink:tink:1.24.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("org.json:json:20261213")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
