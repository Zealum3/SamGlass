pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // Legacy Xposed API artifact mirror (works with LSPosed, which implements
        // the classic Xposed API for compatibility).
        maven { url = uri("https://api.xposed.info/") }
    }
}

rootProject.name = "SamGlass"
include(":app")
