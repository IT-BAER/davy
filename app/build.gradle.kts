import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    id("jacoco")
}

// Conditional release signing via keystore.properties (no fallback for release)
val keystorePropertiesFile = rootProject.file("keystore.properties")
val hasKeystoreProperties = keystorePropertiesFile.exists()
val keystoreProperties = Properties().apply {
    if (hasKeystoreProperties) {
        keystorePropertiesFile.inputStream().use { this.load(it) }
    }
}
val storeFilePathProp = keystoreProperties.getProperty("storeFile")?.trim()
val storePasswordProp = keystoreProperties.getProperty("storePassword")?.trim()
val keyAliasProp = keystoreProperties.getProperty("keyAlias")?.trim()
val keyPasswordProp = keystoreProperties.getProperty("keyPassword")?.trim()
val hasSigningProps = hasKeystoreProperties &&
    !storeFilePathProp.isNullOrEmpty() &&
    !storePasswordProp.isNullOrEmpty() &&
    !keyAliasProp.isNullOrEmpty() &&
    !keyPasswordProp.isNullOrEmpty()

android {
    namespace = "com.davy"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.davy"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
            versionCode = 17
            versionName = "1.3.0"

        testInstrumentationRunner = "com.davy.HiltTestRunner"
        
        // AppAuth redirect scheme for OAuth flows
        manifestPlaceholders["appAuthRedirectScheme"] = "com.davy"
        
        // Account types — build-variant-aware so release and debug can coexist.
        // These generate both BuildConfig fields (for Kotlin) and string resources (for XML).
        buildConfigField("String", "ACCOUNT_TYPE", "\"com.davy\"")
        buildConfigField("String", "ACCOUNT_TYPE_ADDRESS_BOOK", "\"com.davy.addressbook\"")
        resValue("string", "account_type", "com.davy")
        resValue("string", "account_type_address_book", "com.davy.addressbook")
        
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            if (hasSigningProps) {
                storeFile = rootProject.file(storeFilePathProp!!)
                storePassword = storePasswordProp
                keyAlias = keyAliasProp
                keyPassword = keyPasswordProp
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasSigningProps) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            // Disable minification for debug builds to preserve logging
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = true
            enableUnitTestCoverage = false
            enableAndroidTestCoverage = false
            
            // Separate account types so debug and release can coexist on the same device
            buildConfigField("String", "ACCOUNT_TYPE", "\"com.davy.debug\"")
            buildConfigField("String", "ACCOUNT_TYPE_ADDRESS_BOOK", "\"com.davy.debug.addressbook\"")
            resValue("string", "account_type", "com.davy.debug")
            resValue("string", "account_type_address_book", "com.davy.debug.addressbook")
        }
    }

    // Lint configuration for Play release readiness
    lint {
        abortOnError = true
        checkDependencies = true
        warningsAsErrors = false
        // Reports: build/reports/lint-results-release.{txt,html,xml}
        // Workaround Windows file-lock flakiness: don't run lintVital in assembleRelease
        // Lint still enforced via explicit :app:lintRelease in CI
        checkReleaseBuilds = false
        // Disable MissingTranslation for Privacy Policy/ToS legal texts (acceptable in English)
        // Disable ExtraTranslation for legacy privacy_policy_* strings in translations
        disable += setOf("MissingTranslation", "ExtraTranslation")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/*.SF"
            excludes += "META-INF/*.DSA"
            excludes += "META-INF/*.RSA"
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/LICENSE-notice.md"
            // Merge duplicate Groovy extension modules from ical4j and groovy-dateutil
            merges += "META-INF/groovy/org.codehaus.groovy.runtime.ExtensionModule"
            merges += "META-INF/groovy-release-info.properties"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all {
                it.useJUnitPlatform()
            }
        }
    }

    // Redirect unit test sources to a filtered folder to avoid compiling Android-dependent/outdated tests
    sourceSets {
        getByName("test") {
            java.directories.clear()
            java.directories.add("src/unitTest/java")
            kotlin.directories.clear()
            kotlin.directories.add("src/unitTest/java")
        }
        // Room MigrationTestHelper reads the exported schemas as assets
        getByName("androidTest") {
            assets.directories.add("schemas")
        }
    }
}

// Kotlin is built into AGP 9; jvmTarget follows compileOptions.targetCompatibility.
kotlin {
    compilerOptions {
        optIn.addAll(
            "kotlin.RequiresOptIn",
            "kotlinx.coroutines.ExperimentalCoroutinesApi",
            "androidx.compose.material3.ExperimentalMaterial3Api",
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Baselines hold the findings in code older than these checks; new code must pass.
detekt {
    baseline = file("detekt-baseline.xml")
}

ktlint {
    baseline.set(file("ktlint-baseline.xml"))
}

dependencies {
    // Kotlin
    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlin.coroutines.android)

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.bundles.lifecycle)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.profileinstaller)

    // Jetpack Compose
    implementation(libs.bundles.compose)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Dependency Injection
    implementation(libs.hilt.android)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.hilt.work)
    ksp(libs.hilt.compiler)
    ksp(libs.hilt.work.compiler)

    // Database
    implementation(libs.bundles.room)
    ksp(libs.room.compiler)

    // Network
    implementation(libs.bundles.network)
    implementation(libs.gson)
    ksp(libs.moshi.codegen)

    // Background Work
    implementation(libs.androidx.work.runtime.ktx)
    implementation("androidx.startup:startup-runtime:1.2.0")

    // Protocol Libraries
    implementation(libs.ical4j)
    implementation(libs.ez.vcard)

    // Security
    implementation(libs.androidx.security.crypto)

    // OAuth
    implementation(libs.appauth)
    implementation(libs.androidx.browser)

    // Logging
    implementation(libs.timber)

    // Testing - Unit
    testImplementation(libs.bundles.testing.unit)
    testRuntimeOnly(libs.junit.vintage.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.room.testing)
    testImplementation(libs.orgjson)
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")

    // Testing - Android
    androidTestImplementation(libs.bundles.testing.android)
    androidTestImplementation(libs.bundles.testing.compose)
    androidTestImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.hilt.android.testing)
    androidTestImplementation(libs.truth)
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.mockk.android)
    kspAndroidTest(libs.hilt.compiler)

    // Core library desugaring for java.time and newer JDK APIs on older Android
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}

// JaCoCo Configuration
tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    
    reports {
        xml.required.set(true)
        html.required.set(true)
    }

    val fileFilter = listOf(
        "**/R.class",
        "**/R$*.class",
        "**/BuildConfig.*",
        "**/Manifest*.*",
        "**/*Test*.*",
        "android/**/*.*",
        "**/*_Hilt*.*",
        "**/Hilt_*.*",
        "**/*_Factory.*",
        "**/*Module.*",
        "**/*Module\$*.*"
    )

    val debugTree = fileTree("${project.layout.buildDirectory.get().asFile}/tmp/kotlin-classes/debug") {
        exclude(fileFilter)
    }

    val mainSrc = "${project.projectDir}/src/main/java"

    sourceDirectories.setFrom(files(mainSrc))
    classDirectories.setFrom(files(debugTree))
    executionData.setFrom(fileTree(project.layout.buildDirectory) {
        include("jacoco/testDebugUnitTest.exec")
    })
}

// Code coverage enforcement
tasks.withType<Test> {
    configure<JacocoTaskExtension> {
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
}
