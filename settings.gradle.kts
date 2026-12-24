pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter {
                includeGroup("com.github.nuitsjp.muse-gadget-android")
                includeModule("com.github.gkonovalov.android-vad", "webrtc")
            }
        }
    }
}

rootProject.name = "echo-muse"
include(":app")
