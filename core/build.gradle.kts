// Platform-neutral sync engine shared by the Android app and the Nuvio Desktop patch.
plugins { id("org.jetbrains.kotlin.jvm") }

kotlin { jvmToolchain(17) }
java { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
}

sourceSets {
    main { kotlin.srcDir("src") }
    test { kotlin.srcDir("test") }
}

/** Two simulated devices syncing over real localhost TCP: `./gradlew :core:simTest` */
tasks.register<JavaExec>("simTest") {
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("app.duosync.core.SimTest")
}
