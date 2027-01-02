import com.toxicbakery.app.bison.composite.util.configureOptIns

plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinSerialization)
}

android {
    namespace = "com.toxicbakery.app.bison.platform.ssh"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

kotlin {
    configureOptIns()
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.mosh)
    implementation(projects.core.protocol)
    implementation(projects.core.ssh)
    implementation(projects.core.store)

    implementation(libs.arbor)
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.jsch)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.yubikit.core)
    implementation(libs.yubikit.fido)

    testImplementation(projects.core.mosh)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sshd.core)
    testRuntimeOnly(libs.slf4j.nop)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.testExt.junit)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.kotlin.testJunit)
}

// The real mosh-server and real Herdr tests skip when their binaries are absent, and fail when BISON_REQUIRE_MOSH
// is 1 or when BISON_HERDR_BIN / BISON_HERDR_090_BIN are set. These variables and the path of mosh-server on the
// PATH are inputs. Thus a run never uses a cached result of a run that skipped for a different reason.
tasks.withType<Test>().configureEach {
    inputs.property("bisonRequireMosh", providers.environmentVariable("BISON_REQUIRE_MOSH").orElse(""))
    inputs.property("bisonHerdrBin", providers.environmentVariable("BISON_HERDR_BIN").orElse(""))
    inputs.property("bisonHerdr090Bin", providers.environmentVariable("BISON_HERDR_090_BIN").orElse(""))
    inputs.property(
        "moshServerPath",
        providers.environmentVariable("PATH").orElse("").map { path ->
            path.split(File.pathSeparator)
                .map { directory -> File(directory, "mosh-server") }
                .firstOrNull { file -> file.isFile && file.canExecute() }
                ?.absolutePath
                .orEmpty()
        },
    )
}
