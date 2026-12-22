plugins { kotlin("multiplatform") }

// The io_uring core: rings, provided buffers, TCP, TLS, and a coroutine dispatcher that is the ring's event loop.
// Common Kotlin over two platform pieces, a syscall and native memory, and the system's libssl, loaded at run time:
// FFM on the JVM (Java 22+), cinterop on Kotlin/Native.
kotlin {
    jvm { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_22) }
    jvmToolchain(25)
    for (target in listOf(linuxX64(), linuxArm64())) {
        target.compilations.getByName("main").cinterops.create("sys") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/sys.def"))
        }
        // libssl is loaded at run time, so only dlopen is linked.
        target.compilations.getByName("main").cinterops.create("ssl") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/ssl.def"))
        }
    }
    compilerOptions {
        freeCompilerArgs.addAll("-Xexpect-actual-classes")
        optIn.addAll("kotlin.concurrent.atomics.ExperimentalAtomicApi")
    }
    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
        }
        matching { it.name.startsWith("native") || it.name.startsWith("linux") }.all {
            languageSettings.optIn("kotlinx.cinterop.ExperimentalForeignApi")
            languageSettings.optIn("kotlin.experimental.ExperimentalNativeApi")
        }
    }
}

tasks.withType<JavaCompile>().configureEach { options.release.set(22) }

tasks.register<Jar>("linuxChecksJar") {
    archiveClassifier.set("linux-checks")
    from(kotlin.targets.getByName("jvm").compilations.getByName("test").output.allOutputs)
}
