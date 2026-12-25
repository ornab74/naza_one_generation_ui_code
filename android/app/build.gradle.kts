import java.io.FileInputStream
import java.util.Properties
import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("dev.flutter.flutter-gradle-plugin")
}

val keystoreProperties = Properties()

val keystorePropertiesFile =
    rootProject.file("key.properties")

if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(
        FileInputStream(
            keystorePropertiesFile
        )
    )
}

fun requireSigning(
    source: String,
    values: Map<String, String?>,
): Map<String, String> {
    val missing =
        values
            .filterValues {
                it.isNullOrBlank()
            }
            .keys

    if (missing.isNotEmpty()) {
        throw GradleException(
            "$source missing ${missing.joinToString(", ")}"
        )
    }

    return values.mapValues {
        checkNotNull(it.value).trim()
    }
}

val localSigning =
    if (
        keystorePropertiesFile.exists()
    ) {
        requireSigning(
            "key.properties",
            mapOf(
                "storeFile" to
                    keystoreProperties
                        .getProperty(
                            "storeFile"
                        ),

                "storePassword" to
                    keystoreProperties
                        .getProperty(
                            "storePassword"
                        ),

                "keyAlias" to
                    keystoreProperties
                        .getProperty(
                            "keyAlias"
                        ),

                "keyPassword" to
                    keystoreProperties
                        .getProperty(
                            "keyPassword"
                        ),
            )
        )
    } else {
        null
    }

val environmentValues =
    mapOf(
        "storeFile" to
            System.getenv(
                "NAZA_ANDROID_KEYSTORE_PATH"
            ),

        "storePassword" to
            System.getenv(
                "NAZA_ANDROID_KEYSTORE_PASSWORD"
            ),

        "keyAlias" to
            System.getenv(
                "NAZA_ANDROID_KEY_ALIAS"
            ),

        "keyPassword" to
            System.getenv(
                "NAZA_ANDROID_KEY_PASSWORD"
            ),
    )

val hasEnvironmentSigning =
    environmentValues.values.any {
        !it.isNullOrBlank()
    }

val releaseSigning =
    localSigning
        ?: if (
            hasEnvironmentSigning
        ) {
            requireSigning(
                "Android signing environment",
                environmentValues
            )
        } else {
            null
        }

val releaseStore =
    releaseSigning
        ?.getValue("storeFile")
        ?.let(rootProject::file)

if (
    releaseStore != null &&
    !releaseStore.isFile
) {
    throw GradleException(
        "Release keystore not found"
    )
}

android {
    namespace =
        "com.qroadscan.nazacam"

    compileSdk =
        flutter.compileSdkVersion

    ndkVersion =
        flutter.ndkVersion

    compileOptions {
        sourceCompatibility =
            JavaVersion.VERSION_17

        targetCompatibility =
            JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId =
            "com.qroadscan.nazacam"

        minSdk =
            26

        targetSdk =
            flutter.targetSdkVersion

        versionCode =
            flutter.versionCode

        versionName =
            flutter.versionName

        ndk {
            abiFilters +=
                "arm64-v8a"
        }
    }

    signingConfigs {
        if (
            releaseSigning != null
        ) {
            create("release") {
                keyAlias =
                    releaseSigning
                        .getValue(
                            "keyAlias"
                        )

                keyPassword =
                    releaseSigning
                        .getValue(
                            "keyPassword"
                        )

                storeFile =
                    checkNotNull(
                        releaseStore
                    )

                storePassword =
                    releaseSigning
                        .getValue(
                            "storePassword"
                        )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled =
                true

            isShrinkResources =
                true

            if (
                releaseSigning != null
            ) {
                signingConfig =
                    signingConfigs
                        .getByName(
                            "release"
                        )
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget =
            org.jetbrains.kotlin.gradle.dsl
                .JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}
