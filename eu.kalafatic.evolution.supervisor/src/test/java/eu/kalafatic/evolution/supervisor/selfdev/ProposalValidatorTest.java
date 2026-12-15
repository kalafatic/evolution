package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * The Supervisor validates EVO proposals; EVO cannot approve its own work.
 */
public class ProposalValidatorTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private final ProposalValidator validator = new ProposalValidator();

    @Test
    public void acceptsCompleteProposalWithMachineCriteria() throws Exception {
        File workspace = temp.newFolder("workspace");
        DevelopmentTask task = task(DevelopmentCategory.CORRECTNESS, "TODO|src/A.java|abc");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setMachineAcceptance(Map.of("requiredPaths", List.of("src/A.java")));

        ProposalValidator.Decision decision = validator.validate(task, proposal, workspace);

        assertTrue(decision.getReasons().toString(), decision.isAccepted());
        assertFalse(decision.isManualAcceptance());
        assertTrue(decision.getMachineAcceptance().containsKey("requiredPaths"));
    }

    @Test
    public void rejectsMissingSolution() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.CORRECTNESS, "TODO|x");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setSolution(null);
        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("solution"));
    }

    @Test
    public void optimizationRequiresMeasurementPlan() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.OPTIMIZATION, "PERF|x");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setMeasurementPlan(null);
        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("measurementPlan"));
    }

    @Test
    public void refactoringRequiresBehaviourPreservationPlan() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.REFACTORING, "TODO|refactor|abc");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setBehaviourPreservationPlan(null);
        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("behaviourPreservationPlan"));
    }

    @Test
    public void correctnessRequiresRegressionTestPlan() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.CORRECTNESS, "TEST|x");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setRegressionTestPlan(null);
        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertFalse(decision.isAccepted());
        assertTrue(decision.getReasons().toString().contains("regressionTestPlan"));
    }

    @Test
    public void rejectsComponentsAndCriteriaThatEscapeTheWorkspace() throws Exception {
        File workspace = temp.newFolder("workspace-escape");
        DevelopmentTask task = task(DevelopmentCategory.CORRECTNESS, "TODO|escape");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setComponents(List.of("../outside"));
        proposal.setMachineAcceptance(Map.of("requiredPaths", List.of("/etc/passwd")));

        ProposalValidator.Decision decision = validator.validate(task, proposal, workspace);

        assertFalse(decision.isAccepted());
        String reasons = decision.getReasons().toString();
        assertTrue(reasons.contains("escape") || reasons.contains("relative"));
    }

    @Test
    public void rejectsProposalForAnotherTaskOrFingerprint() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.CORRECTNESS, "TODO|expected");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setTaskId("task-other");
        proposal.setFingerprint("TODO|other");
        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertFalse(decision.isAccepted());
        String reasons = decision.getReasons().toString();
        assertTrue(reasons.contains("requested task"));
        assertTrue(reasons.contains("fingerprint"));
    }

    @Test
    public void selfApprovalFieldsAreIgnoredButDoNotForceRejection() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.CORRECTNESS, "TODO|self");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setMachineAcceptance(Map.of("requiredPaths", List.of("src/A.java")));
        proposal.setRaw("{\"approved\":true,\"accepted\":true,\"decision\":\"approved\"}");

        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertTrue(decision.isAccepted());
        assertTrue(decision.isSelfApprovalIgnored());
        assertTrue(decision.toMap().get("decisionSource").equals("SUPERVISOR"));
    }

    @Test
    public void freeTextOnlyCriteriaRequireManualAcceptance() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.CORRECTNESS, "TODO|manual");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setMachineAcceptance(new LinkedHashMap<>());

        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertTrue(decision.isAccepted());
        assertTrue(decision.isManualAcceptance());
        assertTrue(Boolean.TRUE.equals(decision.getMachineAcceptance().get("manualAcceptance")));
    }

    @Test
    public void evidenceBackedLowRiskImprovementDoesNotRequireManualAcceptance() throws Exception {
        DevelopmentTask task = task(DevelopmentCategory.IMPROVEMENT, "TODO|src/A.java|abc");
        DevelopmentProposal proposal = validProposal(task);
        proposal.setMachineAcceptance(new LinkedHashMap<>());

        ProposalValidator.Decision decision = validator.validate(task, proposal, temp.newFolder());

        assertTrue(decision.isAccepted());
        assertFalse("a TODO improvement has an objective evidence-resolution signal",
                decision.isManualAcceptance());
        assertFalse(Boolean.TRUE.equals(decision.getMachineAcceptance().get("manualAcceptance")));
    }

    private static DevelopmentTask task(DevelopmentCategory category, String fingerprint) {
        DevelopmentTask task = new DevelopmentTask("task-1", "Fix the observed problem");
        task.setCategory(category);
        task.setFingerprint(fingerprint);
        task.setSeverity("HIGH");
        task.setAcceptanceSpec(new LinkedHashMap<>());
        return task;
    }

    private static DevelopmentProposal validProposal(DevelopmentTask task) {
        DevelopmentProposal proposal = new DevelopmentProposal();
        proposal.setTaskId(task.getId());
        proposal.setFingerprint(task.getFingerprint());
        proposal.setSolution("Apply a minimal change to the affected component");
        proposal.setComponents(new ArrayList<>(List.of("src/A.java")));
        proposal.setRisks(new ArrayList<>(List.of("Regression risk in adjacent paths")));
        proposal.setDependencies(new ArrayList<>());
        proposal.setImplementationSteps(new ArrayList<>(List.of("Inspect", "Change", "Verify")));
        proposal.setAcceptanceCriteria(new ArrayList<>(List.of("Tests pass")));
        proposal.setMachineAcceptance(new LinkedHashMap<>());
        proposal.setExpectedImprovement("Removes the observed problem");
        proposal.setVerificationStrategy("Build + tests + evidence resolution");
        proposal.setMeasurementPlan("Record before/after measurements");
        proposal.setBehaviourPreservationPlan("Existing tests stay green");
        proposal.setRegressionTestPlan("Add a regression test");
        proposal.setRaw("{}");
        return proposal;
    }
}
