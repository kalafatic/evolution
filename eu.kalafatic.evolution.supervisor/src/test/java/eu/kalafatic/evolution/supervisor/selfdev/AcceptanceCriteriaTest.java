package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AcceptanceCriteriaTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void requiredAndForbiddenPathsAreEnforced() throws Exception {
        File workspace = tempFolder.newFolder("criteria-a");
        AcceptanceCriteria criteria = AcceptanceCriteria.fromMap(Map.of(
                "requiredPaths", List.of("src/App.java"),
                "forbiddenPaths", List.of("pom.xml")));

        assertTrue(criteria.evaluate(workspace, List.of("src/App.java"), "diff")
                .isPassed());

        AcceptanceCriteria.Evaluation missing = criteria.evaluate(workspace,
                List.of("src/Other.java"), "diff");
        assertFalse(missing.isPassed());
        assertTrue(missing.getReasons().toString().contains("required path"));

        AcceptanceCriteria.Evaluation forbidden = criteria.evaluate(workspace,
                List.of("src/App.java", "pom.xml"), "diff");
        assertFalse(forbidden.isPassed());
        assertTrue(forbidden.getReasons().toString().contains("forbidden path"));
    }

    @Test
    public void requiredTextIsCheckedAgainstTheReviewedDiff() throws Exception {
        File workspace = tempFolder.newFolder("criteria-b");
        AcceptanceCriteria criteria = AcceptanceCriteria.fromMap(Map.of(
                "requiredText", List.of("public class App")));
        assertTrue(criteria.evaluate(workspace, List.of("src/App.java"),
                "+public class App {}\n").isPassed());
        assertFalse(criteria.evaluate(workspace, List.of("src/App.java"), "unrelated")
                .isPassed());
    }

    @Test
    public void freeTextCriteriaRequireManualAcceptance() throws Exception {
        File workspace = tempFolder.newFolder("criteria-c");
        AcceptanceCriteria criteria = AcceptanceCriteria.fromMap(Map.of(
                "acceptanceCriteria", "The feature must be semantically correct"));
        assertTrue(criteria.isManualAcceptance());
        AcceptanceCriteria.Evaluation evaluation = criteria.evaluate(workspace,
                List.of("src/App.java"), "diff");
        assertTrue(evaluation.isManualRequired());
        assertFalse(evaluation.isPassed());
        assertTrue(evaluation.getReasons().toString().contains("manual acceptance"));
    }

    @Test
    public void declaredManualAcceptanceIsNeverAutomaticallyPassed() throws Exception {
        File workspace = tempFolder.newFolder("criteria-d");
        AcceptanceCriteria criteria = AcceptanceCriteria.fromMap(Map.of(
                "manualAcceptance", true, "manualReason", "review"));
        assertTrue(criteria.evaluate(workspace, List.of("x"), "diff").isManualRequired());
    }
}
