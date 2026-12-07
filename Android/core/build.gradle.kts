import org.gradle.api.tasks.bundling.Zip

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    id("com.google.protobuf") version "0.9.4"
}

val bcprovSource = configurations.create("bcprovSource") {
    isCanBeConsumed = false
    isCanBeResolved = true
}
val filteredBcprovJar = layout.buildDirectory.file("intermediates/bftBcprov/bcprov-jdk18on-bft.jar")
val filteredBcprov = tasks.register<Zip>("filterBftBcprov") {
    from(providers.provider { zipTree(bcprovSource.singleFile) })
    exclude("META-INF/services/java.security.Provider")
    archiveFileName.set("bcprov-jdk18on-bft.jar")
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/bftBcprov"))
}

// Клиентские контракты; серверные proto (federation, bots, settings_setup) клиенту не нужны.
// Список повторён в CLIENTS['android'] в .github/scripts/ci_plan.py.
val sharedProtoFiles = listOf(
    "shared.proto", "beacon_api.proto", "calls_api.proto", "configuration_api.proto",
    "developers_api.proto", "fast_auth_api.proto", "files_api.proto", "identity_api.proto",
    "messages_api.proto", "navigator_api.proto", "onliner_api.proto", "updates_api.proto",
    "users_api.proto",
)

android {
    namespace = "com.barkfluff.client.core"
    compileSdk = 36

    defaultConfig {
        // Берём минимальный из двух приложений (V1 = 31), чтобы ядро годилось обоим.
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        providers.gradleProperty("bftAndroidTestClass").orNull?.let {
            testInstrumentationRunnerArguments["class"] = it
        }
        providers.gradleProperty("bftConnectionFile").orNull?.let { connectionFile ->
            val connection = file(connectionFile).readText().trim()
            require(connection.startsWith("bft://")) { "bftConnectionFile must contain one BFT connection string" }
            testInstrumentationRunnerArguments["bftConnection"] = connection
        }
    }

    compileOptions {
        // libsignal-android 0.86+ использует Java records (Java 16+) → 17 + desugaring.
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources {
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
    // Контракт берётся напрямую из Shared/BarkFluff.Proto, без копии в модуле.
    (sourceSets.getByName("main") as ExtensionAware).extensions
        .getByName<SourceDirectorySet>("proto").apply {
            srcDir(rootProject.file("../Shared/BarkFluff.Proto"))
            include(sharedProtoFiles)
        }
    sourceSets.getByName("test").java.srcDir("src/testSupport/java")
    sourceSets.getByName("test").resources.srcDir("src/testSupport/resources")
    sourceSets.getByName("test").resources.srcDir(rootProject.file("../Docs/bft"))
    sourceSets.getByName("androidTest").java.srcDir("src/testSupport/java")
    sourceSets.getByName("androidTest").assets.srcDir("src/testSupport/resources")
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("../Docs/bft"))
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:3.25.1"
    }
    plugins {
        create("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:1.60.0"
        }
        create("grpckt") {
            artifact = "io.grpc:protoc-gen-grpc-kotlin:1.4.1:jdk8@jar"
        }
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java") {
                    option("lite")
                }
            }
            task.plugins {
                create("grpc") {
                    option("lite")
                }
                create("grpckt") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // BFT uses BC lightweight X25519 classes, not its JCA provider registry.
    compileOnly(libs.bouncycastle.crypto)
    bcprovSource(libs.bouncycastle.crypto)
    implementation(files(filteredBcprovJar).builtBy(filteredBcprov))

    // gRPC — типы stub'ов и proto-сообщений присутствуют в публичном API ядра → api(...)
    api("io.grpc:grpc-okhttp:1.60.0")
    api("io.grpc:grpc-protobuf-lite:1.60.0")
    api("io.grpc:grpc-stub:1.60.0")
    api("io.grpc:grpc-kotlin-stub:1.4.1")
    api("com.google.protobuf:protobuf-javalite:3.25.1")

    // Coroutines — Flow/SharedFlow в публичном API RealtimeService → api(...)
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // gRPC Kotlin stub codegen
    compileOnly("org.apache.tomcat:annotations-api:6.0.53")

    // Зашифрованное хранилище токенов (GlobalParam)
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // E2E: Signal Double Ratchet (секретные чаты) + Argon2id (приватные чаты).
    // libsignal — api(): app-слой (E2EBootstrap) напрямую конструирует IdentityKeyPair/PreKeyRecord.
    api(libs.libsignal.android)
    implementation(libs.argon2kt)

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.conscrypt:conscrypt-openjdk-uber:2.5.2")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
}
