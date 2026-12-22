plugins {
  id("dev.kioba.kmp-library")
  id("dev.kioba.publish")
  alias(libs.plugins.kotlinx.benchmark)
}

kotlin {
  jvm("desktop") {
    compilations.create("benchmark") {
      associateWith(this@jvm.compilations.getByName("main"))
    }
  }

  sourceSets {
    commonMain {
      dependencies {
        implementation(libs.kotlin.coroutinesCore)
        implementation(libs.lifecycle.viewmodel.core)
      }
    }

    commonTest {
      dependencies {
        implementation(libs.kotlin.test)
        implementation(libs.kotlin.coroutinesTest)
      }
    }

    named("desktopBenchmark") {
      dependencies {
        implementation(libs.kotlinx.benchmark.runtime)
      }
    }
  }
}

benchmark {
  targets {
    register("desktopBenchmark")
  }
  configurations {
    named("main") {
      warmups = 3
      iterations = 5
      iterationTime = 300
      iterationTimeUnit = "ms"
      mode = "avgt"
      outputTimeUnit = "ns"
    }
    register("smoke") {
      warmups = 1
      iterations = 1
      iterationTime = 100
      iterationTimeUnit = "ms"
      mode = "avgt"
      outputTimeUnit = "ns"
    }
  }
}

tasks.named("check") {
  dependsOn("compileBenchmarkKotlinDesktop")
}
