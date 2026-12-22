import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult

/**
 * Locks the dependency graphs that consumers of a published module receive, so that a change to them fails the
 * build until it is accepted on purpose.
 *
 * The locked configurations are the runtime classpath of each platform the module publishes for. Their lock state is
 * kept in `dependency-surface.lockfile` next to the module's build file. The name is deliberately not
 * `gradle.lockfile`: Dependabot rewrites files with that name, and a human should see every change to what consumers
 * receive. `checkDependencySurface` runs in `check` and resolves the locked graphs; a graph that differs from the
 * lock state fails the task with the lock violation. To accept a change, run
 * `./gradlew checkDependencySurface --write-locks`, commit the lockfiles and note the change in the release notes
 * (CHANGELOG.md once plan 027 adds it).
 *
 * Only the dependency graph is resolved, not the artifacts: Android runtime classpaths cannot select a single
 * artifact variant of a sibling project without an artifact view, and the graph is what the lock covers.
 */
val surfaceConfigurations: List<String> =
  listOf(
    "desktopRuntimeClasspath",
    "androidRuntimeClasspath",
    "iosArm64CompileKlibraries",
    "iosSimulatorArm64CompileKlibraries",
  )

dependencyLocking {
  lockFile.set(layout.projectDirectory.file("dependency-surface.lockfile"))
  lockMode.set(LockMode.STRICT)
}

configurations.configureEach {
  if (name in surfaceConfigurations) {
    resolutionStrategy.activateDependencyLocking()
  }
}

tasks.register("checkDependencySurface") {
  group = LifecycleBasePlugin.VERIFICATION_GROUP
  description = "Resolves the dependency graphs consumers receive and fails when they differ from the lockfile."
  val roots: Map<String, Provider<ResolvedComponentResult>> =
    surfaceConfigurations.associateWith { configurations.named(it).get().incoming.resolutionResult.rootComponent }
  doLast {
    /**
     * Walks [root] and fails with every unresolved dependency, which is where Gradle reports lock violations. Kept
     * local to the action so that the task does not capture the script object, which the configuration cache rejects.
     */
    fun verifyGraph(configuration: String, root: ResolvedComponentResult) {
      val seen = mutableSetOf<ResolvedComponentResult>()
      val pending = ArrayDeque(listOf(root))
      val failures = mutableListOf<String>()
      while (pending.isNotEmpty()) {
        val component = pending.removeFirst()
        if (!seen.add(component)) continue
        for (dependency in component.dependencies) {
          when (dependency) {
            is UnresolvedDependencyResult -> failures += "${dependency.attempted}: ${dependency.failure.message}"
            else -> pending.addLast((dependency as ResolvedDependencyResult).selected)
          }
        }
      }
      if (failures.isNotEmpty()) {
        throw GradleException(
          "Dependency surface of $configuration differs from dependency-surface.lockfile:\n" +
            failures.distinct().joinToString("\n") { "  - $it" },
        )
      }
    }
    roots.forEach { (name, root) -> verifyGraph(name, root.get()) }
    logger.lifecycle("Dependency surface matches dependency-surface.lockfile ({} graphs).", roots.size)
  }
}

tasks.named("check") { dependsOn("checkDependencySurface") }
