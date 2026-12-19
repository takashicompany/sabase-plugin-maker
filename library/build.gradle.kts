// sabase-plugin-maker: sabase の拡張（Claude でプラグインを作る）。Kotlin Multiplatform のライブラリ。
// sabase（":sabase"）は、使う側のビルド（アプリか、このリポジトリの開発用設定）が用意する。
plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val ktor = "3.6.3"

// 端末テストで使う sabera.js（テストの APK には同梱のファイルが無いので、ソースに入れて配る）
val generateTestSdk by tasks.registering {
    val src = project(":sabase").projectDir.parentFile.resolve("sdk/sabera.js")
    val out = layout.buildDirectory.dir("generated/testSdk")
    inputs.file(src)
    outputs.dir(out)
    doLast {
        val text = src.readText().replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("\n", "\\n")
        val f = out.get().file("glass/sabase/pluginmaker/testrun/TestSdk.kt").asFile
        f.parentFile.mkdirs()
        f.writeText("package glass.sabase.pluginmaker.testrun\n\ninternal const val TEST_SABERA_JS: String = \"" + text + "\"\n")
    }
}

// sabase の sdk/sabera.js から、Claude に渡す API の説明を作る（手で写さない）
val generateApiReference by tasks.registering {
    val src = project(":sabase").projectDir.parentFile.resolve("sdk/sabera.js")
    val out = layout.buildDirectory.dir("generated/apiReference")
    inputs.file(src)
    outputs.dir(out)
    doLast {
        val js = src.readText()
        val start = js.indexOf("const sabera = {")
        val end = js.indexOf("global.sabera = sabera")
        require(start >= 0 && end > start) { "sabera.js の形が変わった（const sabera = { ... } が見つからない）" }
        val api = js.substring(start, end).trimEnd()
        val escaped = api.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("\n", "\\n")
        val f = out.get().file("glass/sabase/pluginmaker/agent/SaberaApiReference.kt").asFile
        f.parentFile.mkdirs()
        f.writeText(
            "package glass.sabase.pluginmaker.agent\n\n" +
                "/** sabase の sdk/sabera.js から作った API の説明（ビルドのたびに作り直す） */\n" +
                "internal const val SABERA_API_REFERENCE: String = \"" + escaped + "\"\n",
        )
    }
}

kotlin {
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }
    androidTarget {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    iosArm64()
    iosSimulatorArm64()
    sourceSets {
        commonMain {
            kotlin.srcDir(generateApiReference)
            dependencies {
                api(project(":sabase"))
                implementation("io.ktor:ktor-client-core:$ktor")
                implementation("io.ktor:ktor-client-websockets:$ktor")
            }
        }
        androidMain.dependencies {
            implementation("io.ktor:ktor-client-okhttp:$ktor")
        }
        androidInstrumentedTest.get().kotlin.srcDir(generateTestSdk)
        androidInstrumentedTest.dependencies {
            implementation("androidx.test:runner:1.6.2")
            implementation("androidx.test.ext:junit:1.2.1")
            implementation(kotlin("test-junit"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
        }
        iosMain.dependencies {
            implementation("io.ktor:ktor-client-darwin:$ktor")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
            implementation("com.squareup.okio:okio-fakefilesystem:3.18.2")
            implementation("io.ktor:ktor-client-mock:$ktor")
        }
    }
}

android {
    namespace = "glass.sabase.pluginmaker"
    compileSdk = 37
    defaultConfig {
        minSdk = 31
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
