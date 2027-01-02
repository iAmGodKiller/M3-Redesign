import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.tasks.compile.JavaCompile

extension {
    name = "extensions/maglevm3e.mpe"
}

dependencies {
    compileOnly(libs.morphe.extensions.library)
    compileOnly(libs.annotation)
}

configure<ApplicationExtension> {
    defaultConfig {
        minSdk = 26
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Pure Java extension: keep Kotlin stdlib out of maglevm3e.mpe (except for lint itself).
configurations.matching { !it.name.contains("lint", ignoreCase = true) }.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    exclude(group = "org.jetbrains", module = "annotations")
}

tasks.withType<JavaCompile>().configureEach {
    doLast {
        // Keep Maglev adapter and vendored southstar21 shared kit classes in extensions/maglevm3e.mpe
        val destDir = destinationDirectory.get().asFile
        destDir.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .filter {
                val rel = it.relativeTo(destDir).invariantSeparatorsPath
                !rel.startsWith("app/morphe/extension/maglev/patches/m3nav/") &&
                    !rel.startsWith("app/southstar21/extension/shared/")
            }
            .forEach { it.delete() }
    }
}
