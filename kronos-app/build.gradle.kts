plugins { kotlin("multiplatform") }

kotlin {
    for (target in listOf(linuxArm64(), linuxX64())) {
        target.binaries.executable {
            entryPoint = "bench.main"
            freeCompilerArgs += listOf("-opt")
        }
    }
    jvm()
    jvmToolchain(25)
    sourceSets {
        commonMain {
            kotlin.srcDir("../shared/src")
        }
        commonMain.dependencies {
            implementation("io.github.mda2av:kronos:0.1.0-SNAPSHOT")
            implementation("io.github.mda2av:glyph11:0.1.0-SNAPSHOT")
        }
    }
}

tasks.register<Jar>("jvmFatJar") {
    archiveBaseName.set("kronos-app")
    archiveClassifier.set("all")
    archiveVersion.set("")
    manifest { attributes("Main-Class" to "bench.MainKt", "Enable-Native-Access" to "ALL-UNNAMED") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val jvmJar = tasks.named<Jar>("jvmJar")
    dependsOn(jvmJar)
    from(jvmJar.map { zipTree(it.archiveFile) })
    from(configurations.named("jvmRuntimeClasspath").map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } })
}
