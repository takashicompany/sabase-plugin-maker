// sabase-plugin-maker を単体でビルド・テストするための設定（開発用）。
// 隣に sabase のリポジトリ（../sabase）を置いておく。アプリでは、アプリの settings.gradle.kts が
// ":sabase" と ":sabase-plugin-maker" の場所を指定する。
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://sdk.sabera.glass/maven")
    }
}

rootProject.name = "sabase-plugin-maker-dev"

val sabaseDir = providers.gradleProperty("sabaseDir").orNull ?: "../sabase"
include(":sabase")
project(":sabase").projectDir = file("$sabaseDir/core")

include(":sabase-plugin-maker")
project(":sabase-plugin-maker").projectDir = file("library")
