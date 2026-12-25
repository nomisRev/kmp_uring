pluginManagement {
    repositories { gradlePluginPortal(); mavenCentral() }
}
dependencyResolutionManagement { repositories { mavenCentral() } }

rootProject.name = "uring-bench"

// Kronos is not published: build it from the pinned clone that scripts/fetch-kron.sh makes.
includeBuild("vendor/kron") {
    dependencySubstitution {
        substitute(module("io.github.mda2av:kronos")).using(project(":kronos"))
        substitute(module("io.github.mda2av:glyph11")).using(project(":glyph11"))
    }
}

include("kronos-app", "netty-app", "wasm-app", "uring", "uring-http", "uring-app", "uring-example")
