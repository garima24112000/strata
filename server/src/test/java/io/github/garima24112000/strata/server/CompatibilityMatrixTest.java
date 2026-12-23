package io.github.garima24112000.strata.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * ADR-010, section 9: the command table in docs/compatibility.md against the code. Every command the codec knows has one row, every
 * row names one it knows, and every compat case and test a row names exists. It does not judge whether they are
 * the right ones, except that a compat case must send the row's command.
 */
@Tag("layer-independent")
class CompatibilityMatrixTest {
    private static final Path ROOT = Path.of(System.getProperty("strata.root"));
    private static final List<String> HEADER =
            List.of("Command", "Status", "Differences from Redis", "Compat cases", "Jedis", "redis-py", "Strata's tests");
    private static final List<String> TEST_DIRS =
            List.of("engine/src/test/java/io/github/garima24112000/strata/engine/", "server/src/test/java/io/github/garima24112000/strata/server/");
    private static final Pattern CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)\\]\\(\\.\\./([^)#]+)\\)");

    private static Set<String> commands() {
        return Arrays.stream(CommandCodec.Name.values()).map(Enum::name).collect(Collectors.toCollection(TreeSet::new));
    }

    private static String document() throws IOException {
        return Files.readString(ROOT.resolve("docs/compatibility.md"));
    }

    @Test
    void theTableMatchesTheCode() throws IOException {
        List<String> problems = problems(document(), commands(), CompatCompare.sentByCase());
        assertEquals(List.of(), problems, String.join("\n", problems));
    }

    /** The check itself: each kind of mistake in the table is reported, and only it. */
    @Test
    void everyKindOfMistakeIsReported() throws IOException {
        String good = document();
        Map<String, String> cases = CompatCompare.sentByCase();
        String row = good.lines().filter(l -> l.startsWith("| `HLEN key`")).findFirst().orElseThrow();
        List<String> cells = cells(row);

        Set<String> more = commands();
        more.add("SADD");
        expect("SADD has no row", problems(good, more, cases));
        expect("HLEN has no row", problems(good.replace(row + "\n", ""), commands(), cases));
        expect("SADD: a row for a command the codec does not know", problems(good.replace(row, row + "\n" + row.replace("`HLEN key`", "`SADD key`")
                .replace(cells.get(3), "`hash-arity`")), commands(), Map.of()).stream().filter(p -> p.startsWith("SADD: a row")).toList());
        expect("HLEN has 2 rows", problems(good.replace(row, row + "\n" + row), commands(), cases));
        expect("HLEN: no such compat case: nosuch", problems(good.replace(row, row.replace(cells.get(3), "`nosuch`")), commands(), cases));
        expect("HLEN: compat case ping does not send it", problems(good.replace(row, row.replace(cells.get(3), "`ping`")), commands(), cases));
        for (int column = 3; column < HEADER.size(); column++) {
            expect("HLEN: " + HEADER.get(column) + " is empty", problems(good.replace(row, with(cells, column, "")), commands(), cases));
        }
        expect("HLEN: no such test: JedisSuiteTest.nosuch",
                problems(good.replace(row, with(cells, 4, "`JedisSuiteTest.nosuch`")), commands(), cases));
        expect("HLEN: no such test: test_hashes.py::test_nosuch",
                problems(good.replace(row, with(cells, 5, "`test_hashes.py::test_nosuch`")), commands(), cases));
        expect("HLEN: no such test: NoSuchTest", problems(good.replace(row, with(cells, 6, "`NoSuchTest`")), commands(), cases));
        expect("HLEN: no such file: server/Nowhere.java",
                problems(good.replace(row, with(cells, 6, "[HashTest](../server/Nowhere.java)")), commands(), cases));
        expect("HLEN: unknown status: Perhaps", problems(good.replace(row, with(cells, 1, "Perhaps")), commands(), cases));
    }

    private static void expect(String problem, List<String> problems) {
        assertEquals(List.of(problem), problems);
    }

    private static String with(List<String> cells, int column, String text) {
        List<String> changed = new ArrayList<>(cells);
        changed.set(column, text);
        return "| " + String.join(" | ", changed) + " |";
    }

    private static List<String> cells(String row) {
        String[] parts = row.split("(?<!\\\\)\\|", -1);
        return Stream.of(parts).skip(1).limit(parts.length - 2L).map(String::strip).toList();
    }

    private static List<String> problems(String document, Set<String> commands, Map<String, String> sentByCase) throws IOException {
        List<String> lines = document.lines().toList();
        int at = 0;
        while (at < lines.size() && !(lines.get(at).startsWith("|") && cells(lines.get(at)).equals(HEADER))) {
            at++;
        }
        assertTrue(at < lines.size(), "no table with the columns " + HEADER);
        List<String> problems = new ArrayList<>();
        Map<String, Integer> rows = new TreeMap<>();
        for (at += 2; at < lines.size() && lines.get(at).startsWith("|"); at++) {
            List<String> cells = cells(lines.get(at));
            Matcher name = Pattern.compile("`([A-Z]+)( [^`]*)?`").matcher(cells.get(0));
            if (cells.size() != HEADER.size() || !name.matches()) {
                problems.add("not a row of one command: " + lines.get(at));
                continue;
            }
            String command = name.group(1);
            rows.merge(command, 1, Integer::sum);
            if (!commands.contains(command)) {
                problems.add(command + ": a row for a command the codec does not know");
            }
            if (!Set.of("Supported", "Partial").contains(cells.get(1))) {
                problems.add(command + ": unknown status: " + cells.get(1));
            }
            for (int c = 3; c < HEADER.size(); c++) {
                if (!CODE.matcher(cells.get(c)).find() && !LINK.matcher(cells.get(c)).find()) {
                    problems.add(command + ": " + HEADER.get(c) + " is empty");
                }
            }
            for (String compatCase : found(CODE, cells.get(3))) {
                String sent = sentByCase.get(compatCase);
                if (sent == null) {
                    problems.add(command + ": no such compat case: " + compatCase);
                } else if (!Pattern.compile("\\b" + command + "\\b").matcher(sent).find()) {
                    problems.add(command + ": compat case " + compatCase + " does not send it");
                }
            }
            for (int c = 4; c < HEADER.size(); c++) {
                List<String> tests = new ArrayList<>(found(CODE, cells.get(c)));
                tests.addAll(found(LINK, cells.get(c)));
                for (String test : tests) {
                    if (!exists(test)) {
                        problems.add(command + ": no such test: " + test);
                    }
                }
                Matcher link = LINK.matcher(cells.get(c));
                while (link.find()) {
                    if (!Files.exists(ROOT.resolve(link.group(2)))) {
                        problems.add(command + ": no such file: " + link.group(2));
                    }
                }
            }
        }
        for (String command : commands) {
            int n = rows.getOrDefault(command, 0);
            if (n != 1) {
                problems.add(command + (n == 0 ? " has no row" : " has " + n + " rows"));
            }
        }
        return problems;
    }

    private static List<String> found(Pattern pattern, String cell) {
        return pattern.matcher(cell).results().map(r -> r.group(1)).toList();
    }

    /** {@code test_x.py::test_name}, {@code SomeTest} or {@code SomeTest.method}. */
    private static boolean exists(String test) throws IOException {
        if (test.contains("::")) {
            String[] parts = test.split("::", 2);
            Path file = ROOT.resolve("compat/redis-py/suite").resolve(parts[0]);
            return Files.exists(file) && Pattern.compile("(?m)^def " + Pattern.quote(parts[1]) + "\\(").matcher(Files.readString(file)).find();
        }
        String[] parts = test.split("\\.", 2);
        for (String dir : TEST_DIRS) {
            Path file = ROOT.resolve(dir + parts[0] + ".java");
            if (Files.exists(file)) {
                return parts.length == 1 || Pattern.compile("@Test\\s[^;{]*\\bvoid " + Pattern.quote(parts[1]) + "\\(")
                        .matcher(Files.readString(file, StandardCharsets.UTF_8)).find();
            }
        }
        return false;
    }

    @Test
    void theNamesOfTheCasesInTheKnownDifferencesAreCases() throws IOException {
        Set<String> names = CompatCompare.sentByCase().keySet();
        List<String> unknown = Files.readAllLines(ROOT.resolve("scripts/compat/known-differences.tsv")).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("#")).map(l -> l.substring(0, l.indexOf('\t')).toLowerCase(Locale.ROOT))
                .filter(n -> !names.contains(n)).toList();
        assertEquals(List.of(), unknown);
    }
}
