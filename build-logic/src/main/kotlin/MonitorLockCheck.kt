import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * ADR-002, section 5: on Java 21 a virtual thread that blocks inside `synchronized` or `Object.wait`
 * stays pinned to its carrier. The modules that run on, or are called from, virtual threads use
 * java.util.concurrent instead. This check fails the build if their Java sources use the keyword
 * `synchronized` or call `wait`, `notify` or `notifyAll`. Comments, string and character literals
 * and text blocks are ignored, so the words may be written about.
 */
abstract class VerifyNoMonitorLocks : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val problems = mutableListOf<String>()
        sources.asFileTree.matching { include("**/*.java") }.forEach { file ->
            codeOnly(file.readText()).lines().forEachIndexed { index, line ->
                for (pattern in FORBIDDEN) {
                    if (pattern.containsMatchIn(line)) {
                        problems += "${file.path}:${index + 1}: ${line.trim()}"
                    }
                }
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Monitor locks are not allowed in this module (ADR-002, section 5); " +
                    "use java.util.concurrent instead:\n" + problems.joinToString("\n") { "  - $it" },
            )
        }
    }

    companion object {
        val FORBIDDEN = listOf(
            Regex("""\bsynchronized\b"""),
            Regex("""(?<![\w$])(wait|notify|notifyAll)\s*\("""),
        )

        /** The source with comments and literals replaced by spaces; line breaks are kept. */
        fun codeOnly(text: String): String {
            val out = StringBuilder(text.length)
            var i = 0
            fun blank(c: Char) = out.append(if (c == '\n') '\n' else ' ')
            while (i < text.length) {
                val c = text[i]
                when {
                    text.startsWith("//", i) -> {
                        while (i < text.length && text[i] != '\n') { blank(text[i]); i++ }
                    }
                    text.startsWith("/*", i) -> {
                        val end = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
                        while (i < end) { blank(text[i]); i++ }
                    }
                    text.startsWith("\"\"\"", i) -> {
                        val end = text.indexOf("\"\"\"", i + 3).let { if (it < 0) text.length else it + 3 }
                        while (i < end) { blank(text[i]); i++ }
                    }
                    c == '"' || c == '\'' -> {
                        blank(c); i++
                        while (i < text.length && text[i] != c && text[i] != '\n') {
                            if (text[i] == '\\' && i + 1 < text.length) { blank(text[i]); i++ }
                            blank(text[i]); i++
                        }
                        if (i < text.length) { blank(text[i]); i++ }
                    }
                    else -> { out.append(c); i++ }
                }
            }
            return out.toString()
        }
    }
}
