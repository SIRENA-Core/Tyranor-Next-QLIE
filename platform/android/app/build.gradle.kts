plugins { id("com.android.application") }

// Release signing material comes from the environment so CI can sign without
// committing a keystore. Local builds without these variables stay unsigned.
val ciKeystoreFile = System.getenv("ANDROID_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val ciKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val ciKeyAlias = System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val ciKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasReleaseSigning = listOf(
    ciKeystoreFile,
    ciKeystorePassword,
    ciKeyAlias,
    ciKeyPassword,
).all { !it.isNullOrBlank() }

android {
    namespace = "com.tyranor.next.qlie"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tyranor.next.qlie"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += (project.findProperty("crysirrorAbis") as String? ?: "arm64-v8a").split(',')
        }
        manifestPlaceholders["qlieAppLabel"] = "Tyranor Next QLIE"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("ciRelease") {
                storeFile = file(ciKeystoreFile!!)
                storePassword = ciKeystorePassword
                keyAlias = ciKeyAlias
                keyPassword = ciKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val suffix = (project.findProperty("crysirrorReleaseIdSuffix") as String?)?.trim().orEmpty()
            if (suffix.isNotEmpty()) {
                applicationIdSuffix = suffix
            }
            val label = (project.findProperty("crysirrorReleaseLabel") as String?)?.trim().orEmpty()
            if (label.isNotEmpty()) {
                manifestPlaceholders["qlieAppLabel"] = label
            }
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("ciRelease")
            } else if (project.findProperty("crysirrorReleaseSign") == "debug") {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("../../../target/platform/android/jniLibs")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
