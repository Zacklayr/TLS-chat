plugins {
    id("com.android.application")
}

android {
    namespace = "kz.zacklayr.tlschat.android"
    compileSdk = 35

    flavorDimensions += "client"
    productFlavors {
        create("admin") {
            dimension = "client"
            manifestPlaceholders["appLabel"] = "TLS Chat Admin"
        }
        create("chat") {
            dimension = "client"
            applicationIdSuffix = ".chat"
            manifestPlaceholders["appLabel"] = "TLS Chat"
        }
    }

    defaultConfig {
        applicationId = "kz.zacklayr.tlschat.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation("org.java-websocket:Java-WebSocket:1.5.7")
}
