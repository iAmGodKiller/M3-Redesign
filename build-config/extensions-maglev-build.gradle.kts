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
        minSdk = 24
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

tasks.withType<JavaCompile>().configureEach {
    doLast {
        // Keep only standalone Maglev add-on extension classes in extensions/maglevm3e.mpe
        val destDir = destinationDirectory.get().asFile
        destDir.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .filter {
                !it.relativeTo(destDir).invariantSeparatorsPath
                    .startsWith("app/morphe/extension/maglev/patches/m3nav/")
            }
            .forEach { it.delete() }
    }
}
