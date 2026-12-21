plugins { kotlin("multiplatform") }

// A server on the uring core with Arrow's SuspendApp as its edge. `example.main` is the example, `example.scenarios.main` the
// app that scripts/check-example.sh puts through its scenarios.
kotlin {
    for (target in listOf(linuxArm64(), linuxX64())) {
        target.compilations.getByName("main").cinterops.create("signals") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/signals.def"))
        }
        target.binaries.executable { entryPoint = "example.main" }
        target.binaries.executable("scenarios") { entryPoint = "example.scenarios.main" }
    }
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22) }
    jvmToolchain(25)
    sourceSets {
        commonMain.dependencies {
            implementation(project(":uring-http"))
            implementation("io.arrow-kt:suspendapp:2.4.0")
            implementation("io.arrow-kt:arrow-fx-coroutines:2.4.0")
        }
    }
}

tasks.register<Jar>("jvmFatJar") {
    archiveBaseName.set("uring-example")
    archiveClassifier.set("all")
    archiveVersion.set("")
    manifest { attributes("Main-Class" to "example.MainKt", "Enable-Native-Access" to "ALL-UNNAMED") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val jvmJar = tasks.named<Jar>("jvmJar")
    dependsOn(jvmJar)
    from(jvmJar.map { zipTree(it.archiveFile) })
    from(configurations.named("jvmRuntimeClasspath").map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } })
}

tasks.withType<JavaCompile>().configureEach { options.release.set(22) }
