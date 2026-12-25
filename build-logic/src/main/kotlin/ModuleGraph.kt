import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction

/**
 * The permitted dependencies between Strata modules. A module may depend on a module listed here;
 * it declares only the ones its code uses now. Changing this table is a design decision and is
 * recorded in docs/decision-log.md.
 *
 * Rules:
 * - protocol and storage depend on no other Strata module.
 * - faults is never on a production module's runtime classpath. Any module's tests may use it.
 * - No cycles.
 */
object ModuleGraph {
    const val FAULTS = ":faults"

    val allowed: Map<String, Set<String>> = mapOf(
        ":protocol" to setOf(),
        ":storage" to setOf(),
        ":engine" to setOf(":storage"),
        ":replication" to setOf(":engine", ":storage"),
        ":server" to setOf(":protocol", ":engine", ":replication"),
        ":bench" to setOf(":server", ":engine", ":storage", ":protocol"),
        ":demo" to setOf(":server"),
        ":faults" to setOf(":storage"),
    )

    fun isTestConfiguration(name: String): Boolean = name.startsWith("test")
}

/** Fails the build if a module declares a dependency the table does not permit. */
abstract class VerifyModuleGraph : DefaultTask() {
    @get:Input
    abstract val modulePath: Property<String>

    /** Declared project dependencies, as "configuration -> :path". */
    @get:Input
    abstract val declaredEdges: ListProperty<String>

    /** Every Strata module on this module's resolved runtimeClasspath, transitively. */
    @get:Input
    abstract val runtimeModules: ListProperty<String>

    @TaskAction
    fun verify() {
        val self = modulePath.get()
        val permitted = ModuleGraph.allowed[self]
            ?: throw GradleException("$self is missing from the allowed-edge table in ModuleGraph.kt")
        val problems = mutableListOf<String>()
        for (edge in declaredEdges.get()) {
            val (configuration, target) = edge.split(" -> ")
            // A module's own source sets depending on each other (for example its tests on its test
            // fixtures, which java-test-fixtures declares as a project dependency) is not an edge
            // between modules.
            if (target == self) continue
            val ok = target in permitted ||
                (target == ModuleGraph.FAULTS && ModuleGraph.isTestConfiguration(configuration))
            if (!ok) problems += "$self -> $target (in '$configuration') is not in the allowed-edge table"
        }
        if (self != ModuleGraph.FAULTS && ModuleGraph.FAULTS in runtimeModules.get()) {
            problems += "$self has ${ModuleGraph.FAULTS} on its production runtimeClasspath"
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Module graph violations:\n" + problems.joinToString("\n") { "  - $it" })
        }
    }
}

/** Collects the project paths of all components reachable from [root], excluding root itself. */
fun projectPathsReachableFrom(root: ResolvedComponentResult): List<String> {
    val seen = mutableSetOf<ResolvedComponentResult>()
    val paths = sortedSetOf<String>()
    val queue = ArrayDeque(listOf(root))
    while (queue.isNotEmpty()) {
        val component = queue.removeFirst()
        if (!seen.add(component)) continue
        val id = component.id
        if (component != root && id is ProjectComponentIdentifier) paths += id.projectPath
        component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { queue += it.selected }
    }
    return paths.toList()
}
