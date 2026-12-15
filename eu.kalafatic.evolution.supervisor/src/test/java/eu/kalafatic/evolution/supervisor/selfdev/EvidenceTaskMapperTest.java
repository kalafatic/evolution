package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Evidence categories drive the development category and the verification
 * contract. Only genuine problems produce work.
 */
public class EvidenceTaskMapperTest {

    private final EvidenceTaskMapper mapper = new EvidenceTaskMapper();

    @Test
    public void buildFailureBecomesBlockingStabilizationWork() {
        EvidenceReport report = report();
        report.add(item(EvidenceType.BUILD_FAILURE, "CRITICAL", "BUILD|x", "build failed",
                Map.of("historical", false)));

        DevelopmentTask task = only(report, new AutonomyStrategy());

        assertEquals(DevelopmentCategory.STABILIZATION, task.getCategory());
        assertEquals("CRITICAL", task.getSeverity());
        assertTrue(Boolean.TRUE.equals(task.getMetadata().get("buildBlocking")));
    }

    @Test
    public void testAndDefectEvidenceBecomeCorrectnessWork() {
        EvidenceReport report = report();
        report.add(item(EvidenceType.SUREFIRE_FAILURE, "HIGH", "TEST|C#t0", "failing test",
                Map.of("module", "module")));
        report.add(item(EvidenceType.DEFECT_REGISTER, "HIGH", "DEFECT|D1", "known defect",
                Map.of("document", "docs/defects.md")));

        List<DevelopmentTask> tasks = mapper.map(report, new AutonomyStrategy());

        assertEquals(2, tasks.size());
        for (DevelopmentTask task : tasks) {
            assertEquals(DevelopmentCategory.CORRECTNESS, task.getCategory());
            assertTrue(task.getVerificationStrategy().toLowerCase().contains("regression"));
        }
    }

    @Test
    public void refactoringMarkerIsJustifiedAndRequiresManualReview() {
        EvidenceReport report = report();
        report.add(item(EvidenceType.TODO_MARKER, "LOW", "TODO|src/A.java|h1",
                "TODO: refactor the parser", Map.of("marker", "TODO")));

        DevelopmentTask task = only(report, new AutonomyStrategy());

        assertEquals(DevelopmentCategory.REFACTORING, task.getCategory());
        assertTrue(Boolean.TRUE.equals(task.getMetadata().get("justified")));
        assertEquals(Boolean.TRUE, task.getAcceptanceSpec().get("manualAcceptance"));
    }

    @Test
    public void measuredPerformanceRegressionBecomesOptimizationWork() {
        EvidenceReport report = report();
        report.add(item(EvidenceType.PERFORMANCE_MEASUREMENT, "MEDIUM", "PERF|docs/perf.md",
                "p99 latency regression exceeds 500ms", Map.of("document", "docs/perf.md")));

        DevelopmentTask task = only(report, new AutonomyStrategy());

        assertEquals(DevelopmentCategory.OPTIMIZATION, task.getCategory());
        assertTrue(Boolean.TRUE.equals(task.getMetadata().get("measured")));
        assertEquals(Boolean.TRUE, task.getAcceptanceSpec().get("manualAcceptance"));
    }

    @Test
    public void benignAndNonProblemEvidenceProducesNoWork() {
        EvidenceReport report = report();
        report.add(item(EvidenceType.MISSING_SOURCE, "INFO", "MISSING|logs", "no logs",
                Map.of()));
        report.add(item(EvidenceType.ITERATION_REJECTION, "MEDIUM", "REJECT|it-1", "rejected",
                Map.of()));
        report.add(item(EvidenceType.BUILD_FAILURE, "CRITICAL", "BUILD|old", "historical",
                Map.of("historical", true)));
        report.add(item(EvidenceType.PERFORMANCE_MEASUREMENT, "LOW", "PERF|docs/ok.md",
                "p50 latency 12ms; stable", Map.of()));

        assertTrue(mapper.map(report, new AutonomyStrategy()).isEmpty());
    }

    @Test
    public void discoveryIsBoundedAndOrderedByPriority() {
        EvidenceReport report = report();
        report.add(item(EvidenceType.TODO_MARKER, "LOW", "TODO|src/A.java|a", "TODO: a",
                Map.of()));
        report.add(item(EvidenceType.SUREFIRE_FAILURE, "HIGH", "TEST|C#t0", "failing",
                Map.of("module", "m")));
        report.add(item(EvidenceType.BUILD_FAILURE, "CRITICAL", "BUILD|x", "failed",
                Map.of("historical", false)));

        AutonomyStrategy strategy = new AutonomyStrategy();
        strategy.setMaxDiscoveredTasksPerCycle(2);
        List<DevelopmentTask> tasks = mapper.map(report, strategy);

        assertEquals(2, tasks.size());
        assertEquals(DevelopmentCategory.STABILIZATION, tasks.get(0).getCategory());
        assertEquals(DevelopmentCategory.CORRECTNESS, tasks.get(1).getCategory());
    }

    private static DevelopmentTask only(EvidenceReport report, AutonomyStrategy strategy) {
        List<DevelopmentTask> tasks = new EvidenceTaskMapper().map(report, strategy);
        assertEquals(1, tasks.size());
        return tasks.get(0);
    }

    private static EvidenceReport report() {
        return EvidenceReport.empty("/workspace");
    }

    private static EvidenceItem item(EvidenceType type, String severity, String fingerprint,
                                     String summary, Map<String, Object> attributes) {
        return EvidenceItem.of(type, severity, "fixture", "src/A.java", summary, summary,
                fingerprint, "hash", new LinkedHashMap<>(attributes));
    }
}
