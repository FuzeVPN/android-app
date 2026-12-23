@file:Suppress("UnstableApiUsage")

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuildConfigField

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("dev.flutter.flutter-gradle-plugin")
}

// Maven is a debug-only development fallback. Every other build type requires
// explicit selection of the approved local AAR and verification before use.
val usePatchedWireGuardAar = providers.gradleProperty("fuzevpn.usePatchedWireGuardAar")
    .map { value -> value.equals("true", ignoreCase = true) }
    .orElse(false)
val patchedWireGuardAar = rootProject.file(
    "third_party/wireguard-android/dist/tunnel-1.0.20260102-fuzevpn-fgs.aar",
)
// Debug builds only: the Dart client's FUZEVPN_API_BASE_URL override must also reach the native
// requests. Flutter passes each --dart-define base64-encoded in "dart-defines". Read only when a
// debug BuildConfig is generated: an address native code cannot follow stops that build.
val debugApiBaseUrl = providers.gradleProperty("dart-defines").orElse("")
    .map { defines -> com.fuzevpn.build.DebugApiBaseUrl.fromDartDefines(defines) }
// The stealth engine (Xray-core) is linked into the patched AAR's libwg-go. Its version, read from
// that AAR's metadata (xrayCore.engineVersion), is what Flutter offers and the API is told; an AAR
// built before the engine has no such member: no engine, an empty version.
val stealthEngineVersion = providers.fileContents(
    rootProject.layout.projectDirectory.file("third_party/wireguard-android/dist/tunnel-1.0.20260102-fuzevpn-fgs.metadata.json"),
).asText.map { text ->
    val xrayCore = (groovy.json.JsonSlurper().parseText(text) as Map<*, *>)["xrayCore"] as? Map<*, *>
    if (xrayCore == null || !xrayCore.containsKey("engineVersion")) return@map ""
    // Embedded in a Java string literal, and sent as engine_version: three numbers, as the API reads them.
    (xrayCore["engineVersion"] as? String)?.takeIf { Regex("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}").matches(it) }
        ?: throw GradleException("xrayCore.engineVersion of the patched WireGuard AAR is not three numbers")
}.orElse("")
val nativeBundleRoot = file("src/main/cpp/third_party")
val nativeBundleManifest = rootProject.file("native-provenance/bundle.sha256")
val verifyNativeBundle = tasks.register("verifyNativeBundle") {
    group = "verification"
    description = "Verify every reviewed OpenVPN/native file before building"
    // No outputs and no up-to-date exemption: changed native archives must be
    // rejected even when CMake configuration or compilation would be up-to-date.
    doLast {
        com.fuzevpn.build.NativeBundlePolicy.verify(nativeBundleRoot.toPath(), nativeBundleManifest.toPath())
    }
}
tasks.configureEach {
    if (name.matches(Regex("pre.*Build|generate.*BuildConfig")) ||
        name.startsWith("configureCMake") || name.startsWith("buildCMake") ||
        name.startsWith("externalNativeBuild")) {
        dependsOn(verifyNativeBundle)
    }
}

android {
    namespace = "com.fuzevpn.android"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.fuzevpn"
        testApplicationId = "com.fuzevpn.test"
        manifestPlaceholders["fuzevpnSupportsAlwaysOn"] = usePatchedWireGuardAar.get().toString()
        minSdk = 26
        targetSdk = 36
        versionCode = flutter.versionCode
        versionName = flutter.versionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Match all native dependencies to Flutter's selected targets for
        // bundles and universal APKs. Flutter's default filter includes x86_64
        // even when --target-platform requests only ARM. ABI splits perform
        // their own filtering and cannot be combined with NDK abiFilters.
        val splitPerAbi = providers.gradleProperty("split-per-abi")
            .map { it.toBoolean() }.orElse(false).get()
        val targetPlatforms = providers.gradleProperty("target-platform").orNull
        if (!splitPerAbi && targetPlatforms != null) {
            val targetAbis = targetPlatforms.split(",").map { platform ->
                when (platform) {
                    "android-arm" -> "armeabi-v7a"
                    "android-arm64" -> "arm64-v8a"
                    "android-x64" -> "x86_64"
                    else -> throw GradleException("Unsupported Android target: $platform")
                }
            }
            ndk.abiFilters.clear()
            ndk.abiFilters.addAll(targetAbis)
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    // Core and OpenSSL are imported in src/main/cpp/third_party.
                    // OpenVPN's upstream XKey provider delegates P-256 ECDSA
                    // signatures to the non-exportable Android Keystore key.
                    "-DFUZEVPN_ENABLE_OPENVPN3_CORE=ON",
                )
                cppFlags += "-std=c++20"
            }
        }
    }

    // Helpers of the instrumented tests which the JVM tests also exercise.
    sourceSets {
        for (name in listOf("test", "androidTest")) getByName(name).java.srcDir("src/sharedTest/kotlin")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    // Notifications and the quick-settings tile follow the in-app locale.
    // Keep every translated Android resource in the base install so this
    // continues to work for APKs and future app bundles without Play Core.
    bundle {
        language {
            enableSplit = false
        }
    }

    lint {
        // AGP 9.3's CommentDetector crashes while inspecting the current
        // url_launcher Android source on JDK 17 (List.removeLast linkage).
        // These non-security comment-only checks are the two detectors named
        // by lint itself; all relevant Android/VPN lint checks remain active.
        disable += setOf("EasterEgg", "StopShip")
        // This project deliberately pins the SDK/toolchain matrix requested
        // for the product. Version-availability checks are not code defects
        // and would make offline/reproducible validation contact repositories.
        disable += setOf(
            "OldTargetApi",
            "AndroidGradlePluginVersion",
            "GradleDependency",
            "NewerVersionAvailable",
            // Flutter regenerates the ignored local.properties file using a
            // Windows path form that AGP's PropertyEscape detector rejects.
            // It is never packaged and cannot affect the shipped APK.
            "PropertyEscape",
        )
    }

    packaging {
        jniLibs {
            pickFirsts += "lib/**/libc++_shared.so"
            // GoBackend loads only libwg-go. The AAR's wireguard-tools executables
            // (GPL-2.0, netlink LGPL-2.1) serve only WgQuickBackend and its root shell,
            // which this app never uses, so they are not shipped (A17-supply-chain-05).
            excludes += setOf("lib/**/libwg.so", "lib/**/libwg-quick.so")
        }
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        }
    }
}

// Flutter creates profile from debug. Set both the runtime and BuildConfig per
// build type so profile cannot inherit the unpatched development configuration.
val wireGuardChecks = mutableMapOf<String, TaskProvider<Task>>()
android.buildTypes.configureEach {
    val type = name
    val selected = usePatchedWireGuardAar.get()
    val needsPatchedRuntime = type != "debug" || selected
    buildConfigField("boolean", "USE_PATCHED_WIREGUARD_AAR", needsPatchedRuntime.toString())
    buildConfigField("String", "DEBUG_API_BASE_URL", "\"\"")
    // Empty without the patched AAR: the Maven one has no stealth engine.
    buildConfigField("String", "STEALTH_ENGINE_VERSION", "\"${if (needsPatchedRuntime) stealthEngineVersion.get() else ""}\"")
    val verification = tasks.register("verify${type.replaceFirstChar { it.uppercaseChar() }}WireGuardAar") {
        group = "verification"
        description = "Verify the approved WireGuard runtime for $type"
        // No outputs: re-read the artifact on every invocation, including warm builds.
        doLast {
            com.fuzevpn.build.WireGuardAarPolicy.verify(type, selected, patchedWireGuardAar.toPath())
        }
    }
    wireGuardChecks[type] = verification
    if (needsPatchedRuntime) {
        dependencies.add("${type}Implementation", files(patchedWireGuardAar).builtBy(verification))
    } else {
        dependencies.add("${type}Implementation", "com.wireguard.android:tunnel:1.0.20260102")
    }
}

androidComponents.onVariants { variant ->
    if (variant.buildType == "debug") {
        requireNotNull(variant.buildConfigFields).put(
            "DEBUG_API_BASE_URL", debugApiBaseUrl.map { BuildConfigField("String", "\"$it\"", null) },
        )
    }
    val verification = wireGuardChecks.getValue(requireNotNull(variant.buildType))
    val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
    tasks.matching { it.name == "pre${suffix}Build" || it.name == "generate${suffix}BuildConfig" }
        .configureEach { dependsOn(verification) }
    val mergedManifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val permissionCheck = tasks.register("verify${suffix}MergedPermissions") {
        group = "verification"
        description = "Reject unreviewed permissions, exported components and queries in the final $suffix app manifest"
        inputs.file(mergedManifest)
        // Inputs establish the dependency on manifest merging. No outputs keeps
        // the permission check active on warm builds and direct packaging calls.
        doLast {
            com.fuzevpn.build.AndroidManifestPolicy.verify(mergedManifest.get().asFile.toPath(), variant.applicationId.get())
        }
    }
    tasks.matching { it.name in setOf("package$suffix", "package${suffix}Bundle", "bundle$suffix", "assemble$suffix") }
        .configureEach { dependsOn(permissionCheck) }
}

kotlin {
    jvmToolchain(17)
}

flutter {
    source = "../.."
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    // Play Billing: catalog, subscription purchases and restoration; the server verifies each purchase.
    implementation("com.android.billingclient:billing:9.1.0")
    // Google Play's own review card (In-App Review API), asked for by Flutter.
    implementation("com.google.android.play:review:2.0.2")
    // Explicit button flow; consumer R8 rules are supplied by these libraries.
    implementation("androidx.credentials:credentials:1.6.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")
    // Keep these explicit so a locally built WireGuard AAR has the same
    // runtime dependencies as the official Maven publication's POM.
    implementation("androidx.annotation:annotation:1.9.1")
    // collection includes its Kotlin extensions since 1.3; collection-ktx is an empty alias.
    //noinspection KtxExtensionAvailable
    implementation("androidx.collection:collection:1.5.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
