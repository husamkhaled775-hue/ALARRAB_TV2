plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.alarrabtv2.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.alarrabtv2.app"
        minSdk = 24
        targetSdk = 34
        // رقم النسخة يجي من CI (رقم تشغيلة GitHub Actions) حتى يزيد تلقائيًا بكل بناء
        // ويقدر التطبيق يقارن نفسه بآخر نسخة منشورة (ميزة "التحقق من تحديث" بالإعدادات).
        // ببناء محلي عادي (بدون تمرير الخاصية)، يضل 1 كما كان.
        val ciVersionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 1
        versionCode = ciVersionCode
        versionName = "1.0.$ciVersionCode"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}

tasks.configureEach {
    if (name.endsWith("AarMetadata")) enabled = false
}
