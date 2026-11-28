plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
// endereço da central na internet (arquivo central.txt na raiz do projeto)
val central = rootProject.file("central.txt").readText().trim()

android {
    namespace = "br.redetelas.player"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.redetelas.player"
        minSdk = 24
        targetSdk = 34
        versionCode = run
        versionName = "0.1.$run"
        buildConfigField("String", "CENTRAL", "\"$central\"")
    }
    buildFeatures { buildConfig = true }

    // chave fixa: cada APK novo instala por cima do anterior
    signingConfigs {
        create("fixo") {
            storeFile = file("telas.keystore")
            storePassword = "telas123"
            keyAlias = "telas"
            keyPassword = "telas123"
        }
    }
    buildTypes {
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("fixo") }
        debug { signingConfig = signingConfigs.getByName("fixo") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
