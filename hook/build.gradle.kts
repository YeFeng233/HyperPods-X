plugins { id("com.android.library") }
android {
    namespace = "com.hyper.podsrx.hook"
    compileSdk = 37
    ndkVersion = "27.1.12297006"
    defaultConfig {
        minSdk = 36
        externalNativeBuild {
            cmake {
                abiFilters += "arm64-v8a"
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}
dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation(project(":core:wire"))
    // The module runs from the app's APK, whose dex already carries these and the Kotlin stdlib.
    implementation(project(":core:protocol"))
}
