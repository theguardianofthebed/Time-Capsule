import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.google.services) apply false
}

// Apply google-services plugin conditionally.
// Debug builds allow credential-free local development when no google-services.json is provided.
// Release builds strictly require root (app/google-services.json) or Release (app/src/release/google-services.json) config.
// Debug-only configuration (app/src/debug/google-services.json) does NOT qualify for Release builds.
val hasRootGoogleServices = file("google-services.json").exists()
val hasDebugGoogleServices = file("src/debug/google-services.json").exists()
val hasReleaseGoogleServices = file("src/release/google-services.json").exists()

val hasValidReleaseConfig = hasRootGoogleServices || hasReleaseGoogleServices
val hasValidDebugConfig = hasRootGoogleServices || hasDebugGoogleServices
val enableCloudPush = providers.gradleProperty("enableCloudPush").orNull == "true"
val approvedPushTestProjectId = providers.gradleProperty("approvedPushTestProjectId").orNull.orEmpty()
if (enableCloudPush) {
    require(approvedPushTestProjectId.matches(Regex("[a-z][a-z0-9-]{4,28}[a-z0-9]"))) {
        "Set approvedPushTestProjectId to the team-approved Firebase test project ID."
    }
    val expectedProjectId = approvedPushTestProjectId
    // Select the same variant-specific file as google-services, falling back to the root.
    for (variant in listOf("debug", "release")) {
        val suffix = variant.replaceFirstChar { it.uppercase() }
        val variantConfig = file("src/$variant/google-services.json")
        val rootConfig = file("google-services.json")
        val checkProject = tasks.register("validate${suffix}PushProject") {
            inputs.files(variantConfig, rootConfig)
            inputs.property("expectedProjectId", expectedProjectId)
            doLast {
                val selected = if (variantConfig.isFile) variantConfig else rootConfig
                require(selected.isFile) { "Cloud push requires Firebase configuration for $variant." }
                val config = JsonSlurper().parse(selected) as? Map<*, *>
                val info = config?.get("project_info") as? Map<*, *>
                require(info?.get("project_id") == expectedProjectId) {
                    "The $variant Firebase project does not match approvedPushTestProjectId."
                }
            }
        }
        tasks.matching { it.name == "pre${suffix}Build" }.configureEach { dependsOn(checkProject) }
    }
}

if (hasValidReleaseConfig || hasValidDebugConfig) {
    apply(plugin = "com.google.gms.google-services")
}

// Configuration-cache-compatible Release configuration safety task.
val validateReleaseGoogleServices = tasks.register("validateReleaseGoogleServices") {
    val rootExists = file("google-services.json").exists()
    val releaseExists = file("src/release/google-services.json").exists()
    val debugExists = file("src/debug/google-services.json").exists()
    val isValidRelease = rootExists || releaseExists

    inputs.property("isValidRelease", isValidRelease)
    inputs.property("debugExists", debugExists)

    doLast {
        if (!isValidRelease) {
            val causeMsg = if (debugExists) {
                "Debug-only configuration (app/src/debug/google-services.json) is not permitted for Release builds."
            } else {
                "No Release Firebase configuration found."
            }
            throw GradleException(
                "Release build requires google-services.json in app/ or app/src/release/. $causeMsg " +
                "Provide production Firebase configuration before building Release artifacts."
            )
        }
    }
}

// Attach validation to all Release tasks and tasks that trigger Release builds.
tasks.configureEach {
    if (name.contains("Release", ignoreCase = true) && name != "validateReleaseGoogleServices") {
        dependsOn(validateReleaseGoogleServices)
    }
}

android {
    namespace = "com.example.timecapsule"
    compileSdk = 37

    defaultConfig {
        buildConfigField("boolean", "CLOUD_PUSH_ENABLED", enableCloudPush.toString())
        buildConfigField("String", "APPROVED_PUSH_PROJECT_ID", if (enableCloudPush) "\"$approvedPushTestProjectId\"" else "\"\"")
        applicationId = "com.example.timecapsule"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        val mapsApiKey = project.findProperty("MAPS_API_KEY") as? String ?: "DEFAULT_MAPS_API_KEY"
        manifestPlaceholders["MAPS_API_KEY"] = mapsApiKey

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.kotlinx.coroutines.play.services)

    implementation(libs.coil)

    // Firebase platform BoM and main modules
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)
    implementation(libs.firebase.firestore)
    implementation(libs.firebase.storage)
    implementation(libs.firebase.messaging)

    // Maps & Location
    implementation(libs.play.services.maps)
    implementation(libs.play.services.location)

    // DataStore Preferences
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.exifinterface)

    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.0")
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation("androidx.fragment:fragment-testing:1.6.2")
    debugImplementation("androidx.fragment:fragment-testing-manifest:1.6.2")
}
