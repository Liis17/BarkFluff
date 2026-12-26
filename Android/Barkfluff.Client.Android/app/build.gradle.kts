import com.android.ide.common.vectordrawable.Svg2Vector
import java.io.ByteArrayOutputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.compose.compiler)
    id("com.google.gms.google-services")
}

private fun versionCodeFrom(versionName: String): Int {
    val parts = versionName.substringBefore(' ').split('.')
    require(parts.size == 3 && parts.all { it.toIntOrNull() != null }) {
        "appVersionName must use MAJOR.MINOR.PATCH format: $versionName"
    }

    val code = parts[0].toLong() * 1_000_000L +
        parts[1].toLong() * 1_000L +
        parts[2].toLong()
    require(code in 1..Int.MAX_VALUE) {
        "appVersionName produces an invalid Android versionCode: $versionName"
    }
    return code.toInt()
}

// CI passes -PappVersionName; local builds use the development fallback.
val appVersionName = providers.gradleProperty("appVersionName").orNull ?: "0.0.1"

fun getSigningProp(envKey: String, propKey: String): String? {
    return System.getenv(envKey) ?: run {
        val f = rootProject.file("local.properties")
        if (f.exists()) {
            Properties().apply { load(f.inputStream()) }[propKey] as? String
        } else null
    }
}

/**
 * Копирует локализованные markdown-версии юридических документов из WebServer в assets/legal.
 * Источник — единственный: Backend/Barkfluff.WebServer/html/legal, тот же, что отдаёт сайт.
 * Пустой результат — ошибка сборки: APK без актуальных соглашений выпускать нельзя.
 */
abstract class CopyLegalDocsTask : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection

    @get:Input
    abstract val sourceDescription: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun run() {
        val docs = sourceFiles.files.filter { it.isFile }
        if (docs.isEmpty()) {
            throw GradleException(
                "Не найдены legal-документы в ${sourceDescription.get()}. " +
                    "Сборка остановлена: APK не должен уходить без актуальных соглашений."
            )
        }

        val target = outputDirectory.get().asFile.resolve("legal")
        target.deleteRecursively()
        target.mkdirs()
        docs.forEach { it.copyTo(target.resolve(it.name), overwrite = true) }
        logger.lifecycle("legal: скопировано ${docs.size} документов в assets/legal")
    }
}

/**
 * Резервный CA сервера обновлений (storage.barkfluff.com) — уезжает в APK строкой BuildConfig и
 * разворачивается в сертификат в UpdateServerTls только после неудачной системной TLS-проверки.
 * Источник — переменная окружения STORAGE_CA_PEM_B64 (в CI это секрет
 * CLOUDFLARE_ORIGIN_CA_BUNDLE_B64, тот же, которым воркфлоу ходит на storage через curl
 * --cacert). Без переменной резервная попытка недоступна, но публичный сертификат через
 * системное хранилище продолжает работать.
 * Пробелы и переносы строк вырезаются, чтобы значение безопасно вставлялось в строковый литерал.
 */
val storageCaPemB64: String = (System.getenv("STORAGE_CA_PEM_B64") ?: "")
    .filterNot { it.isWhitespace() }

val legalSourceDir = rootProject.layout.projectDirectory.dir("../Backend/Barkfluff.WebServer/html/legal")

val copyLegalDocs = tasks.register<CopyLegalDocsTask>("copyLegalDocs") {
    description = "Копирует локализованные legal-markdown из WebServer в assets"
    sourceFiles.from(legalSourceDir.asFileTree.matching {
        include("TERMS_OF_SERVICE.*.md", "PRIVACY_POLICY.*.md")
    })
    sourceDescription.set(legalSourceDir.asFile.path)
    // outputDirectory назначает сам AGP через addGeneratedSourceDirectory ниже.
}

/**
 * Конвертирует общие SVG из корневой папки Icons/ (тот же источник, что у веба) в vector drawable
 * `icon_<имя>` — так новые и изменённые иконки попадают в APK при каждой сборке.
 * currentColor заменяется белым, а цвет задаёт android:tint (по умолчанию colorControlNormal,
 * переопределяется app:tint/ImageView.setImageTintList). Ошибка конвертации останавливает сборку.
 */
abstract class GenerateSharedIconsTask : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun run() {
        val svgs = sourceFiles.files.filter { it.isFile }.sortedBy { it.name }
        if (svgs.isEmpty()) throw GradleException("Не найдены SVG в Icons/")

        val target = outputDirectory.get().asFile.resolve("drawable")
        target.deleteRecursively()
        target.mkdirs()
        val tmp = temporaryDir.resolve("icon.svg")

        val names = mutableMapOf<String, String>()
        svgs.forEach { svg ->
            val name = "icon_" + svg.nameWithoutExtension.lowercase().replace(Regex("[^a-z0-9_]"), "_")
            names.put(name, svg.name)?.let {
                throw GradleException("Иконки ${svg.name} и $it дают одинаковое имя ресурса $name")
            }

            tmp.writeText(svg.readText().replace("currentColor", "#FFFFFF"))
            val out = ByteArrayOutputStream()
            val errors = Svg2Vector.parseSvgToXml(tmp.toPath(), out)
            if (errors.isNotBlank() || out.size() == 0) {
                throw GradleException("Не удалось сконвертировать Icons/${svg.name}: $errors")
            }
            val xml = out.toString(Charsets.UTF_8).replaceFirst(
                "<vector ",
                "<vector android:tint=\"?attr/colorControlNormal\" "
            )
            target.resolve("$name.xml").writeText(xml)
        }
        logger.lifecycle("icons: сгенерировано ${svgs.size} vector drawable из Icons/")
    }
}

val generateSharedIcons = tasks.register<GenerateSharedIconsTask>("generateSharedIcons") {
    description = "Конвертирует SVG из корневой папки Icons/ в vector drawable icon_*"
    sourceFiles.from(rootProject.layout.projectDirectory.dir("../Icons").asFileTree.matching {
        include("*.svg")
    })
    // outputDirectory назначает сам AGP через addGeneratedSourceDirectory ниже.
}

android {
    namespace = "com.barkfluff.client"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
        targetSdk = 36
        // Android uses versionCode, rather than versionName, to order upgrades.
        versionCode = versionCodeFrom(appVersionName)
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "STORAGE_CA_PEM_B64", "\"$storageCaPemB64\"")

        ndk {
            // Только arm64-v8a. minSdk = 31 (Android 12, 2021+) — все такие устройства уже 64-bit ARM.
            // armeabi-v7a добавил бы ~70 МБ libsignal_jni.so без какого-либо охвата реальных пользователей.
            abiFilters += "arm64-v8a"
        }
    }

    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")

    /**
     * Каналы обновлений. Каждый — отдельный applicationId, поэтому сборки разных каналов
     * ставятся на устройство рядом. Стабильный канал называется stable, а не release:
     * имя release занято buildType, и Gradle не разрешает их совпадение.
     * UPDATE_CHANNEL — имя канала в ClientStorage, по нему UpdateChecker выбирает,
     * за какой веткой обновлений следить.
     */
    flavorDimensions += "channel"
    productFlavors {
        create("stable") {
            dimension = "channel"
            applicationId = "com.barkfluff.client"
            buildConfigField("String", "UPDATE_CHANNEL", "\"release\"")
        }
        create("dev") {
            dimension = "channel"
            applicationId = "com.barkfluff.dev"
            buildConfigField("String", "UPDATE_CHANNEL", "\"dev\"")
        }
        create("nightly") {
            dimension = "channel"
            applicationId = "com.barkfluff.nightly"
            buildConfigField("String", "UPDATE_CHANNEL", "\"nightly\"")
        }
    }

    signingConfigs {
        create("release") {
            val storeFilePath = getSigningProp("RELEASE_STORE_FILE", "RELEASE_STORE_FILE")
            if (storeFilePath != null) {
                storeFile = file(storeFilePath)
                storePassword = getSigningProp("RELEASE_STORE_PASSWORD", "RELEASE_STORE_PASSWORD")
                keyAlias = getSigningProp("RELEASE_KEY_ALIAS", "RELEASE_KEY_ALIAS")
                keyPassword = getSigningProp("RELEASE_KEY_PASSWORD", "RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // R8 включён: shrink + optimize + obfuscate (см. proguard-rules.pro + core/consumer-rules.pro).
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
        }
    }
    compileOptions {
        // libsignal-android 0.86+ использует Java records (Java 16+) и требует
        // sourceCompatibility = 17 + core library desugaring.
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
        compose = true
    }
    packaging {
        dex {
            useLegacyPackaging = true
        }
        resources {
            // libsignal-client desktop JAR кладёт desktop-нативки в корень JAR; выпиливаем их из APK.
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "libsignal_jni*.dylib",
                "libsignal_jni*.so",
                "signal_jni*.dll",
                "libsignal_jni_testing*.so",
                "libsignal_jni_testing*.dylib",
                "signal_jni_testing*.dll"
            )
        }
        jniLibs {
            // Уменьшаем APK для прямого скачивания. Android распакует .so при установке.
            useLegacyPackaging = true

            // libsignal-android.aar кладёт в jni/<abi>/ libsignal_jni_testing.so (~75 МБ/ABI) — не нужен в production.
            excludes += "**/libsignal_jni_testing.so"
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            copyLegalDocs,
            CopyLegalDocsTask::outputDirectory
        )
        variant.sources.res?.addGeneratedSourceDirectory(
            generateSharedIcons,
            GenerateSharedIconsTask::outputDirectory
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    // Общий не-UI слой (gRPC, репозитории, крипто, proto, хранилище). Транзитивно отдаёт
    // gRPC/protobuf/coroutines-core (api), а также libsignal/argon2 native в APK.
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.window)
    implementation(libs.material)
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.fragment)


    // Offline-first chat cache: Room with SQLCipher encryption.
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.sqlite)
    implementation("net.zetetic:sqlcipher-android:4.15.0@aar")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // ProcessLifecycleOwner — foreground/background tracking + RealtimeService resume/pause.
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    // ViewModel + viewModelScope (ChatViewModel/ChatsViewModel) и by viewModels().
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.9")

    // WorkManager — периодическое обновление App Widget'ов.
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // Coroutines for UI (Dispatchers.Main / lifecycleScope). coroutines-core приходит через :core api.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Image cropping for avatar
    implementation("com.github.yalantis:ucrop:2.2.8")

    // Image loading and caching
    implementation("io.coil-kt:coil:2.7.0")
    implementation("io.coil-kt:coil-gif:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.k2fsa:sherpa-onnx-static-link-onnxruntime:2.0.4@aar")

    // Image viewer: pinch-to-zoom + swipe between images
    implementation("com.github.chrisbanes:PhotoView:2.3.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")

    // ExoPlayer for video/audio playback
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-session:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")

    // Media3 Transformer + Effects for video transcoding (480p compress + trim)
    implementation("androidx.media3:media3-transformer:1.3.1")
    implementation("androidx.media3:media3-effect:1.3.1")
    implementation("androidx.media3:media3-common:1.3.1")

    // CameraX
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")

    // LiveKit media engine for calls.
    implementation("io.livekit:livekit-android:2.26.0")
    implementation("io.livekit:livekit-android-camerax:2.26.0")

    // ML Kit Barcode Scanning
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    // firebase
    implementation(platform("com.google.firebase:firebase-bom:34.10.0"))
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-messaging")

    // androidx.dynamicanimation — spring physics (SpringAnimation) для M3 Expressive motion (SpringPress).
    implementation(libs.androidx.dynamic.animation)

    // DI: Hilt (KSP2) — composition root вместо ручной сборки в BarkFluffApplication.
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    // Compose pilot for the standalone SearchActivity. The rest of V1 remains Views/XML.
    implementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    androidTestImplementation(libs.androidx.junit)
    // Compose UI test 1.11 still declares Espresso 3.5 transitively; pin the
    // Android 17-compatible runner explicitly (API 37 removed its old reflection path).
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("androidx.work:work-testing:2.9.1")
    // Android-овский org.json в JVM-тестах — заглушка; нужна настоящая реализация для round-trip кэша стикеров.
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.room:room-testing:2.7.1")
    androidTestImplementation("androidx.work:work-testing:2.9.1")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty(
        "androidUiCheckerScript",
        rootProject.file("tools/check_android_ui.py").absolutePath,
    )
}

tasks.configureEach {
    if ((name.startsWith("install") || name.startsWith("uninstall")) && name.endsWith("Benchmark")) {
        doFirst {
            check(!System.getenv("ANDROID_SERIAL").isNullOrBlank()) {
                "Refusing to run $name without ANDROID_SERIAL. Use a verified benchmark device."
            }
        }
    }
}
