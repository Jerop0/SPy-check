plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

// Used by tools/tun_test.py to run the relay against a real Linux network stack.
tasks.register("harnessClasspath") {
    dependsOn("testClasses")
    val cp = sourceSets["test"].runtimeClasspath
    doLast { println("CLASSPATH=" + cp.asPath) }
}
