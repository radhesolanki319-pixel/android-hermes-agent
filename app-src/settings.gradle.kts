// Android Hermes Agent — project settings.
// Ek hi module hai: :app. Package/naam ka faisla FINAL_PLAN §1 ke hisaab se
// abhi khula hai — badalna ho toh app/build.gradle.kts me namespace +
// applicationId ek saath badalna hai.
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
    }
}

rootProject.name = "HermesAgent"
include(":app")
