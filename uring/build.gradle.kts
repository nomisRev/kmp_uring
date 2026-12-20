plugins { kotlin("multiplatform") }

// The io_uring core: rings, provided buffers, TCP, and a coroutine dispatcher that is the ring's event loop. Common
// Kotlin over two platform pieces, a syscall and plain loads and stores of native memory: FFM on the JVM, cinterop
// on Kotlin/Native.
kotlin {
    jvm()
    jvmToolchain(25)
    for (target in listOf(linuxX64(), linuxArm64())) {
        target.compilations.getByName("main").cinterops.create("sys") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/sys.def"))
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
