// Versiones fijadas y compatibles entre sí:
// Gradle 8.7 + AGP 8.6.1 + Kotlin 2.2.21 (RootEncoder 2.8.2 trae metadata Kotlin 2.2) + JDK 17.
// AGP 8.6.1 (compatible con Gradle 8.7 del workflow) + compileSdk 35:
// RootEncoder 2.8.2 exige compileSdk 35+ (checkDebugAarMetadata).
plugins {
    id("com.android.application") version "8.6.1" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
}
