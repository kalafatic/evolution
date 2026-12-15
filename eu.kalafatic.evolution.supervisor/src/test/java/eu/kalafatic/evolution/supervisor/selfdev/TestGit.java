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

    /**
     * Creates a synthetic but structurally realistic reactor workspace:
     * root pom with one module, an eclipse-test-plugin module pom, coherent
     * Surefire reports and a complete BUILD SUCCESS reactor log.
     */
    static File surefire(File workspace, int tests, List<String> failingTestNames) throws IOException {
        File reports = new File(workspace, "module/target/surefire-reports");
        Files.createDirectories(reports.toPath());
        File rootPom = new File(workspace, "pom.xml");
        if (!rootPom.exists()) {
            Files.writeString(rootPom.toPath(),
                    "<project><modelVersion>4.0.0</modelVersion>"
                            + "<groupId>fixture</groupId><artifactId>fixture-aggregator</artifactId>"
                            + "<version>1</version><packaging>pom</packaging>"
                            + "<modules><module>module</module></modules></project>",
                    StandardCharsets.UTF_8);
        }
        File modulePom = new File(workspace, "module/pom.xml");
        if (!modulePom.exists()) {
            Files.createDirectories(modulePom.getParentFile().toPath());
            Files.writeString(modulePom.toPath(),
                    "<project><modelVersion>4.0.0</modelVersion>"
                            + "<groupId>fixture</groupId><artifactId>module</artifactId>"
                            + "<version>1</version><packaging>eclipse-test-plugin</packaging>"
                            + "</project>",
                    StandardCharsets.UTF_8);
        }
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
        File log = new File(workspace, "build.log");
        Files.writeString(log.toPath(),
                "[INFO] --- tycho-surefire:5.0.4:test (default-test) @ module ---\n"
                        + "Tests run: " + tests + ", Failures: " + failingTestNames.size()
                        + ", Errors: 0, Skipped: 0\n"
                        + "[INFO] Reactor Summary for fixture-aggregator 1:\n"
                        + "[INFO] \n"
                        + "[INFO] fixture-aggregator ............................... SUCCESS [  0.001 s]\n"
                        + "[INFO] module ............................................ SUCCESS [  0.001 s]\n"
                        + "[INFO] ------------------------------------------------------------------------\n"
                        + "[INFO] BUILD SUCCESS\n"
                        + "[INFO] ------------------------------------------------------------------------\n"
                        + "[INFO] Total time:  0.001 s\n",
                StandardCharsets.UTF_8);
        return workspace;
    }

    static BuildTestEvidence evidence(File workspace) {
        return BuildTestEvidence.capture(workspace, new File(workspace, "build.log"),
                "mvn clean verify", BuildTestEvidence.Status.COMPLETED, 0, 1L);
    }
}
