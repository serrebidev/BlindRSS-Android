// Bleeding edge on purpose: every plugin and library takes its newest version, prereleases included.
plugins {
    id("com.android.application") version "+" apply false
    id("com.android.library") version "+" apply false
    // AGP 9 compiles Kotlin itself; kept here so the Kotlin version matches the Compose compiler plugin.
    id("org.jetbrains.kotlin.android") version "+" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "+" apply false
    id("com.google.devtools.ksp") version "+" apply false
}
