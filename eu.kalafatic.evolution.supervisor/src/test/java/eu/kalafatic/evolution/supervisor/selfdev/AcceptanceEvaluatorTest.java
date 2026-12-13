package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Baseline failures are distinguished from newly introduced regressions, and an
 * uncertain verification is never accepted.
 */
public class AcceptanceEvaluatorTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void unchangedPreExistingFailureIsNotARegression() throws Exception {
        BuildTestEvidence baseline = evidence("baseline-ok", 3, List.of("t1"));
        BuildTestEvidence acceptance = evidence("acceptance-ok", 3, List.of("t1"));

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(
                baseline, acceptance, List.of("src/App.java"));
        assertTrue(decision.describe(), decision.isAccepted());
        assertTrue(decision.getNewFailures().isEmpty());
    }

    @Test
    public void newlyIntroducedFailureRejectsAcceptance() throws Exception {
        BuildTestEvidence baseline = evidence("baseline-2", 3, List.of());
        BuildTestEvidence acceptance = evidence("acceptance-2", 3, List.of("t2"));

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(
                baseline, acceptance, List.of("src/App.java"));
        assertFalse(decision.isAccepted());
        assertTrue(decision.getNewFailures().contains("C#t2"));
    }

    @Test
    public void resolvedBaselineFailureIsReported() throws Exception {
        BuildTestEvidence baseline = evidence("baseline-3", 3, List.of("t1"));
        BuildTestEvidence acceptance = evidence("acceptance-3", 3, List.of());

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(
                baseline, acceptance, List.of("src/App.java"));
        assertTrue(decision.describe(), decision.isAccepted());
        assertTrue(decision.getResolvedFailures().contains("C#t1"));
    }

    @Test
    public void unexecutedAcceptanceTestsAreRejected() throws Exception {
        BuildTestEvidence baseline = evidence("baseline-4", 3, List.of());
        File noReports = tempFolder.newFolder("acceptance-no-reports");
        BuildTestEvidence acceptance = BuildTestEvidence.capture(noReports, null, "mvn verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(
                baseline, acceptance, List.of("src/App.java"));
        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("tests were not executed"));
    }

    @Test
    public void timedOutAcceptanceIsRejected() throws Exception {
        BuildTestEvidence baseline = evidence("baseline-5", 3, List.of());
        File workspace = tempFolder.newFolder("acceptance-timeout");
        TestGit.surefire(workspace, 3, List.of());
        BuildTestEvidence acceptance = BuildTestEvidence.capture(workspace, null, "mvn verify",
                BuildTestEvidence.Status.TIMED_OUT, -1, 1L);

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(
                baseline, acceptance, List.of("src/App.java"));
        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("did not complete"));
    }

    @Test
    public void unknownBaselineIsRejected() throws Exception {
        File baselineWorkspace = tempFolder.newFolder("baseline-unknown");
        BuildTestEvidence baseline = BuildTestEvidence.capture(baselineWorkspace, null, "mvn verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
        BuildTestEvidence acceptance = evidence("acceptance-6", 3, List.of());

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(
                baseline, acceptance, List.of("src/App.java"));
        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("baseline tests were not executed"));
    }

    @Test
    public void noWorkspaceChangesAreRejected() throws Exception {
        BuildTestEvidence baseline = evidence("baseline-7", 3, List.of());
        BuildTestEvidence acceptance = evidence("acceptance-7", 3, List.of());

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(
                baseline, acceptance, List.of());
        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("no changes"));
    }

    private BuildTestEvidence evidence(String name, int tests, List<String> failing) throws Exception {
        File workspace = tempFolder.newFolder(name);
        TestGit.surefire(workspace, tests, failing);
        return TestGit.evidence(workspace);
    }
}
