plugins { kotlin("multiplatform") }

kotlin {
    for (target in listOf(linuxArm64(), linuxX64())) {
        target.binaries.executable {
            entryPoint = "bench.main"
        }
        // A signal handler in C, so that no Kotlin runs in it.
        target.compilations.getByName("main").cinterops.create("signals") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/signals.def"))
        }
    }
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22) }
    jvmToolchain(25)
    sourceSets {
        commonMain.dependencies { implementation(project(":uring-http")) }
    }
}

tasks.register<Jar>("jvmFatJar") {
    archiveBaseName.set("uring-app")
    archiveClassifier.set("all")
    archiveVersion.set("")
    manifest { attributes("Main-Class" to "bench.MainKt", "Enable-Native-Access" to "ALL-UNNAMED") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val jvmJar = tasks.named<Jar>("jvmJar")
    dependsOn(jvmJar)
    from(jvmJar.map { zipTree(it.archiveFile) })
    from(configurations.named("jvmRuntimeClasspath").map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } })
}

tasks.withType<JavaCompile>().configureEach { options.release.set(22) }
