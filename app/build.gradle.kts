plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val debugKey = rootProject.layout.projectDirectory.file(".local/gphoto-debug.keystore")
val debugJava = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(17) }
val generateDebugKey by tasks.registering(Exec::class) {
    outputs.file(debugKey)
    onlyIf { !debugKey.asFile.exists() }
    doFirst {
        debugKey.asFile.parentFile.mkdirs()
        val keytool = if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool"
        val executable = debugJava.get().metadata.installationPath.file("bin/$keytool").asFile
        commandLine(executable, "-genkeypair", "-noprompt", "-keystore", debugKey.asFile,
            "-storepass", "android", "-keypass", "android", "-alias", "androiddebugkey",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000", "-dname", "CN=gPhoto Debug")
    }
}

tasks.matching { it.name == "validateSigningDebug" }.configureEach { dependsOn(generateDebugKey) }

android {
    namespace = "com.gphoto"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gphoto"
        minSdk = 26
        targetSdk = 36
        versionCode = 22
        versionName = "0.1.21"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs.getByName("debug") {
        storeFile = debugKey.asFile
    }

    sourceSets.getByName("main").assets.srcDir(rootProject.file("licenses"))
    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { jvmToolchain(17) }
}

dependencies {
    implementation(project(":client"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.material3:material3:1.3.1")
    implementation("androidx.compose.material:material-icons-core:1.7.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
