// Pure Java, no Android dependencies, so it can be reused for iOS-side ports (via a rewrite or J2ObjC),
// desktop footage processing, or dashcam firmware tooling.
plugins { `java-library` }

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

tasks.register<JavaExec>("coreTests") {
    group = "verification"
    description = "Runs the dependency-free core tests"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.silbato.core.CoreTests")
}
