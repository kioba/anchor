plugins {
  alias(libs.plugins.android.application).apply(false)
  alias(libs.plugins.android.library).apply(false)

  alias(libs.plugins.android.multiplatformLibrary).apply(false)

  alias(libs.plugins.kotlinMultiplatform).apply(false)
  alias(libs.plugins.kotlinx.benchmark).apply(false)

  alias(libs.plugins.compose.multiplatform).apply(false)
  alias(libs.plugins.compose.compiler).apply(false)

  alias(libs.plugins.vaniktechMavenPublish).apply(false)

  alias(libs.plugins.dokka)
}

dependencies {
  dokka(projects.anchor)
  dokka(projects.anchorCompose)
  dokka(projects.anchorTest)
}

dokka {
  moduleName.set("Anchor")
}
