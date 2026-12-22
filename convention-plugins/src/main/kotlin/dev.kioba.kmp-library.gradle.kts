import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

/**
 * Kotlin Multiplatform library setup shared by the published modules.
 *
 * Enables the Kotlin Gradle plugin's ABI validation for every published module:
 * dumps are committed under `<module>/api/` and `checkKotlinAbi` runs as part of
 * `check`. Declarations annotated with `@InternalAnchorApi` (plan 007, `BINARY`
 * retention) are excluded from the dumps.
 */

plugins {
  id("org.jetbrains.kotlin.multiplatform")
  id("com.android.kotlin.multiplatform.library")
}

kotlin {
  explicitApi()

  @OptIn(ExperimentalAbiValidation::class)
  abiValidation {
    filters {
      exclude {
        annotatedWith.add("dev.kioba.anchor.InternalAnchorApi")
      }
    }
  }

  compilerOptions {
    allWarningsAsErrors.set(true)
  }

  jvm("desktop")

  android {
    namespace = "dev.kioba.${project.name.replace("-", ".")}"
    compileSdk = 37
    minSdk = 23

    withHostTest {}

    compilations.configureEach {
      compileTaskProvider.configure {
        compilerOptions {
          jvmTarget.set(JvmTarget.JVM_17)
        }
      }
    }
  }

  listOf(
    iosArm64(),
    iosSimulatorArm64(),
  ).forEach { iosTarget ->
    iosTarget.binaries {
      framework {
        baseName = project.name
        isStatic = true
        binaryOption("bundleId", "dev.kioba.${project.name}")
        binaryOption("bundleVersion", "2")
      }
    }
  }
}
