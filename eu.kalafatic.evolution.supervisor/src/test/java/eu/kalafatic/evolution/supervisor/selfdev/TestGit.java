package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Shared fixture helpers: disposable Git repositories created under the JUnit
 * temporary folder. No production repository is ever used.
 */
final class TestGit {

    private TestGit() {
    }

    static File initRepo(File directory) throws Exception {
        Files.createDirectories(directory.toPath());
        run(directory, "git", "init", "-q");
        run(directory, "git", "config", "user.email", "fixture@example.invalid");
        run(directory, "git", "config", "user.name", "Fixture");
        run(directory, "git", "config", "commit.gpgsign", "false");
        Files.writeString(new File(directory, "README.md").toPath(), "seed\n", StandardCharsets.UTF_8);
        Files.createDirectories(new File(directory, "src").toPath());
        Files.writeString(new File(directory, "src/App.java").toPath(),
                "public class App { public static void main(String[] a) {} }\n", StandardCharsets.UTF_8);
        run(directory, "git", "add", ".");
        run(directory, "git", "commit", "-qm", "seed");
        return directory;
    }

    static String head(File repo) throws Exception {
        return run(repo, "git", "rev-parse", "HEAD").trim();
    }

    static List<String> status(File repo) throws Exception {
        String output = run(repo, "git", "status", "--porcelain=v1", "-uall");
        List<String> lines = new ArrayList<>();
        for (String line : output.split("\\R")) {
            if (!line.isBlank()) {
                lines.add(line);
            }
        }
        return lines;
    }

    static String run(File directory, String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(directory);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!finished) {
            process.destroyForcibly();
            fail("Command timed out: " + String.join(" ", command));
        }
        if (process.exitValue() != 0) {
            fail("Command failed (" + process.exitValue() + "): " + String.join(" ", command)
                    + "\n" + output);
        }
        return output;
    }

    /** Creates a synthetic Surefire report tree and returns the workspace root. */
    static File surefire(File workspace, int tests, List<String> failingTestNames) throws IOException {
        File reports = new File(workspace, "module/target/surefire-reports");
        Files.createDirectories(reports.toPath());
        StringBuilder xml = new StringBuilder();
        xml.append("<testsuite tests=\"").append(tests)
                .append("\" failures=\"").append(failingTestNames.size())
                .append("\" errors=\"0\" skipped=\"0\">");
        for (int i = 0; i < tests; i++) {
            String name = "t" + i;
            xml.append("<testcase classname=\"C\" name=\"").append(name).append("\">");
            if (failingTestNames.contains(name)) {
                xml.append("<failure message=\"boom\"/>");
            }
            xml.append("</testcase>");
        }
        xml.append("</testsuite>");
        Files.writeString(new File(reports, "TEST-C.xml").toPath(), xml.toString(), StandardCharsets.UTF_8);
        return workspace;
    }

    static BuildTestEvidence evidence(File workspace) {
        return BuildTestEvidence.capture(workspace, null, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
    }
}
