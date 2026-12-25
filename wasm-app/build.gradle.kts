plugins { kotlin("multiplatform") }

kotlin {
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmWasi {
        binaries.executable()
    }
    sourceSets {
        // The same workload as kronos-app, and Glyph11 compiled from Kronos's sources: it is not built for Wasm.
        commonMain {
            kotlin.srcDir("../shared/src")
            kotlin.srcDir("../vendor/kron/glyph11/src/commonMain/kotlin")
        }
    }
}
