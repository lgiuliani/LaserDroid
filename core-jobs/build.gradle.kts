plugins {
    id("java-library")
    alias(libs.plugins.jetbrains.kotlin.jvm)
}
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}
kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
    }
}
dependencies {
    api(project(":core-gcode"))
    api(project(":core-streaming"))
    implementation(project(":core-machine"))
    implementation(project(":controllers-api"))

    implementation(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(project(":controllers-grbl"))
    testImplementation(project(":communication-api"))
    testImplementation(project(":simulator"))
}

tasks.test {
    useJUnitPlatform()
}
