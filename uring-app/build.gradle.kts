plugins { kotlin("multiplatform") }

kotlin {
    for (target in listOf(linuxArm64(), linuxX64())) {
        target.binaries.executable {
            entryPoint = "bench.main"
        }
    }
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    jvmToolchain(25)
    sourceSets {
        commonMain.dependencies { implementation(project(":uring-http")) }
    }
}

tasks.register<Jar>("jvmFatJar") {
    archiveBaseName.set("uring-app")
    archiveClassifier.set("all")
    archiveVersion.set("")
    manifest { attributes("Multi-Release" to "true", "Main-Class" to "bench.MainKt", "Enable-Native-Access" to "ALL-UNNAMED") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val jvmJar = tasks.named<Jar>("jvmJar")
    dependsOn(jvmJar)
    from(jvmJar.map { zipTree(it.archiveFile) })
    from(configurations.named("jvmRuntimeClasspath").map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } })
}

tasks.withType<JavaCompile>().configureEach { options.release.set(17) }
