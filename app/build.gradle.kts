import com.android.build.api.artifact.SingleArtifact
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    id("com.android.application")
}

val museGadgetSdkVersion = "v0.4.0"
val personalConfig = providers.environmentVariable("ECHO_FIREBASE_CONFIG")
    .map { file(it) }.orElse(rootProject.file(".echo-muse/google-services.json"))
val personalVersion = providers.gradleProperty("echoVersionCode").orNull?.toInt()
val personalLabel = providers.gradleProperty("echoVersionLabel").orNull ?: "local"
require(personalLabel.matches(Regex("[A-Za-z0-9.-]{1,48}")))

// Only the personal variant requires a client configuration. Keep ordinary builds
// independent even when the local file is missing or belongs to a different app.
val firebaseValues = runCatching {
    val json = JsonSlurper().parse(personalConfig.get()) as Map<*, *>
    val project = json["project_info"] as Map<*, *>
    val client = (json["client"] as List<*>).map { it as Map<*, *> }.single {
        val info = it["client_info"] as Map<*, *>
        (info["android_client_info"] as Map<*, *>)["package_name"] == "dev.hndr.echomuse"
    }
    val info = client["client_info"] as Map<*, *>
    val apiKey = (client["api_key"] as List<*>).first() as Map<*, *>
    mapOf(
        "google_app_id" to info["mobilesdk_app_id"] as String,
        "google_api_key" to apiKey["current_key"] as String,
        "project_id" to project["project_id"] as String,
        "gcm_defaultSenderId" to project["project_number"] as String,
    ).also { require(it.values.none(String::isBlank)) }
}.getOrDefault(emptyMap())

val webChatAssets = layout.buildDirectory.dir("generated/webChat")
val prepareWebChat = tasks.register<Sync>("prepareWebChat") {
    from(rootProject.file("web/dist/android")) {
        include("chat/device.html", "chat/react-license.txt")
    }
    into(webChatAssets)
}

android {
    namespace = "dev.hndr.echomuse"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.hndr.echomuse"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "EXTRA_TOPIC", "\"最近ハマった話\"")
        buildConfigField("String", "NIGHT_TOPIC", "\"おやすみ前の話\"")
        buildConfigField("String", "NIGHT_MESSAGE", "\"\"")
        buildConfigField("String", "TOPIC_IMPORT", "\"\"")
        buildConfigField("String", "MUSE_GADGET_SDK_VERSION", "\"$museGadgetSdkVersion\"")
    }

    buildFeatures {
        buildConfig = true
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        create("personal") {
            // This build is signed outside Gradle, never with the machine's debug key.
            isDebuggable = false
            signingConfig = null
            matchingFallbacks += "release"
            // Local-only topic overrides are opt-in. Distribution builds use the public presets.
            val localTopics = providers.gradleProperty("echoLocalTopics").orNull == "true"
            val importTopics = providers.gradleProperty("echoImportTopics").orNull == "true"
            require(!(localTopics && importTopics)) { "話題の差し替えと取り込みは同時に指定できません" }
            if (localTopics || importTopics) {
                val topics = JsonSlurper().parse(rootProject.file(".echo-muse/opening-topics.json")) as Map<*, *>
                val selected = mutableMapOf<String, String>()
                for ((key, field) in mapOf("extra" to "EXTRA_TOPIC", "night" to "NIGHT_TOPIC", "nightMessage" to "NIGHT_MESSAGE")) {
                    val value = topics[key] as? String ?: continue
                    require(value.isNotBlank() && (key == "nightMessage" || value.length <= 32))
                    if (localTopics) buildConfigField("String", field, JsonOutput.toJson(value))
                    else selected[key] = value
                }
                if (importTopics) buildConfigField("String", "TOPIC_IMPORT", JsonOutput.toJson(JsonOutput.toJson(selected)))
            }
            firebaseValues.forEach { (key, value) -> resValue("string", key, value) }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    sourceSets {
        getByName("debug") {
            kotlin.directories.add("src/standard/kotlin")
            assets.directories.add(webChatAssets.get().asFile.absolutePath)
        }
        getByName("personal").assets.directories.add(webChatAssets.get().asFile.absolutePath)
        getByName("release").kotlin.directories.add("src/standard/kotlin")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("personal")) { variant ->
    variant.outputs.forEach {
        it.versionCode.set(personalVersion ?: 1)
        it.versionName.set("0.1.0-" + personalLabel)
    }

    // The SDK installer extends AppCompatActivity. Inheriting our platform theme crashes it.
    val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val verifyInstaller = tasks.register("verifyPersonalInstallerTheme") {
        inputs.file(manifest)
        doLast {
            val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest.get().asFile)
            val activities = document.getElementsByTagName("activity")
            val installer = (0 until activities.length).map { activities.item(it) as Element }.singleOrNull {
                it.getAttribute("android:name") == "com.google.firebase.appdistribution.impl.InstallActivity"
            }
            check(installer?.getAttribute("android:theme") == "@style/Theme.AppCompat.NoActionBar") {
                "Firebase InstallActivity に AppCompat テーマが必要です"
            }
        }
    }
    tasks.matching { it.name == "assemblePersonal" }.configureEach { dependsOn(verifyInstaller) }
}

val verifyPersonal = tasks.register("verifyPersonal") {
    val configured = firebaseValues.isNotEmpty()
    doLast {
        check(configured) { "本人用の google-services.json を指定してください (ECHO_FIREBASE_CONFIG)" }
        check(personalVersion != null && personalVersion > 0) { "指定が必要です: -PechoVersionCode=<positive integer>" }
    }
}
tasks.matching { it.name == "prePersonalBuild" }.configureEach { dependsOn(verifyPersonal) }
tasks.matching { it.name == "prePersonalBuild" || it.name == "preDebugBuild" }
    .configureEach { dependsOn(prepareWebChat) }

dependencies {
    "personalImplementation"("com.google.firebase:firebase-appdistribution:16.0.0-beta21")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$museGadgetSdkVersion")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$museGadgetSdkVersion")
    implementation("com.github.gkonovalov.android-vad:webrtc:2.0.10")

    androidTestImplementation("androidx.test:runner:1.6.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
