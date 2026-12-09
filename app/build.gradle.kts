import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}
val keystoreProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.callradar.app"
    compileSdk = 36
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    signingConfigs {
        create("release") {
            storeFile = file("../callradar-release.jks")
            storePassword = keystoreProps.getProperty("RELEASE_STORE_PASSWORD") ?: System.getenv("RELEASE_STORE_PASSWORD") ?: ""
            keyAlias = "callradar"
            keyPassword = keystoreProps.getProperty("RELEASE_KEY_PASSWORD") ?: System.getenv("RELEASE_KEY_PASSWORD") ?: ""
        }
    }
    defaultConfig {
        applicationId = "com.callradar.app"
        minSdk = 24
        targetSdk = 36
        /* [2026-11-27] 136 은 비공개 테스트(Alpha)에 올라갔다. Play 는 트랙이 달라도
         *  버전 코드가 앱 전체에서 유일해야 해서, 같은 내용을 프로덕션에 올리려면
         *  코드를 하나 더 써야 한다. versionName 은 3.3.9 그대로 둔다 —
         *  내용이 같은 빌드이고, 서버의 업데이트 하한 비교도 버전명으로 하기 때문이다. */
        versionCode = 156
        versionName = "3.6.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // [v22] 카카오맵 네이티브 앱 키 — local.properties의 KAKAO_NATIVE_KEY 사용(코드/깃에 하드코딩 X)
        buildConfigField("String", "KAKAO_NATIVE_KEY", "\"${keystoreProps.getProperty("KAKAO_NATIVE_KEY") ?: ""}\"")
        // [v43] 카카오 네이티브 로그인 SDK 리다이렉트 스킴(kakao{네이티브키}://oauth) 매니페스트 치환값
        manifestPlaceholders["KAKAO_NATIVE_KEY"] = keystoreProps.getProperty("KAKAO_NATIVE_KEY") ?: ""
    }
    // [스토어 분기] 접근성 서비스(NaviIntentReceiver) 등록은 각 flavor 매니페스트에서만 병합된다.
    //  ※ [2026-11-08 정정] 예전 주석이 'play = 접근성 OFF' 라고 적혀 있었는데 **사실과 다르다.**
    //    2026-08-28 결정으로 play flavor 에도 접근성이 선언돼 있다(app/src/play/AndroidManifest.xml 참조).
    //    그 주석 하나 때문에 "플레이는 반쪽 앱"이라는 잘못된 진단을 한 번 했다. 코드를 보고 말할 것.
    flavorDimensions += "store"
    /* ★ [2026-12-09 대표] 대표 개인 APK 전용 코드는 src/owner 에만 있다. 스토어 빌드는 src/ownerstub(빈 껍데기).
     *  "스토어에 올리는 건 이런 흔적조차도 없게." 개인용: gradlew -PownerBuild=true :app:assembleOnestoreRelease */
    val ownerBuild = project.findProperty("ownerBuild") == "true"
    val ownerSrc = if (ownerBuild) "src/owner/java" else "src/ownerstub/java"
    sourceSets.getByName("main").java.srcDir(ownerSrc)
    sourceSets.getByName("main").kotlin.srcDir(ownerSrc)
    if (ownerBuild) sourceSets.maybeCreate("onestoreRelease").manifest.srcFile("src/owner/AndroidManifest.xml")
    // 개인 빌드만: 접근성 제스처 허용(우버 필터 버튼 좌표 탭). 스토어 빌드의 접근성 신고 범위는 그대로.
    if (ownerBuild) sourceSets.maybeCreate("onestoreRelease").res.srcDir("src/owner/res")
    productFlavors {
        create("play") {
            dimension = "store"
        }
        create("onestore") {
            dimension = "store"
            versionNameSuffix = "-onestore"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        // [v92] 디버그도 릴리스 키로 서명한다.
        //  릴리스 빌드는 R8 때문에 매번 6~8분이 걸려서 UI 한 줄 고칠 때마다 그 시간을 다시 치른다.
        //  그렇다고 기본 디버그 키로 빌드하면 서명이 달라 재설치 때 앱을 지워야 하고,
        //  그러면 로컬 데이터(노하우 노트·설정)가 통째로 날아간다. 실제로 한 번 날렸다.
        //  같은 키로 서명하면 `install -r`로 덮어써져서 데이터가 유지되고 빌드는 2분이면 끝난다.
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}
dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-korean:16.0.1")
    implementation("com.google.zxing:core:3.5.3")   // [v19] 명함 QR(vCard) 생성
    implementation("androidx.fragment:fragment:1.8.9")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.kakao.maps.open:android:2.13.2")   // [v22] 카카오맵 SDK v2 (내 운행 지도)
    implementation("com.kakao.sdk:v2-user:2.23.2")          // [v43] 카카오 네이티브 로그인(1탭·토큰유지)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
