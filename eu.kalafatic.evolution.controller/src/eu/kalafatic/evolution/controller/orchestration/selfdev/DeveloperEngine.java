package eu.kalafatic.evolution.controller.orchestration.selfdev;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import eu.kalafatic.evolution.controller.harness.CodingHarnessAdapter;
import eu.kalafatic.evolution.controller.harness.HarnessEvent;
import eu.kalafatic.evolution.controller.harness.HarnessSupervisor;
import eu.kalafatic.evolution.controller.mediation.model.TargetRealityModel;
import eu.kalafatic.evolution.controller.mediation.model.TargetSnapshot;
import eu.kalafatic.evolution.controller.mediation.scanner.TargetClassificationDetector;
import eu.kalafatic.evolution.controller.mediation.scanner.TargetClassificationDetector.ClassificationResult;
import eu.kalafatic.evolution.controller.mediation.scanner.TargetScanner;
import eu.kalafatic.evolution.controller.orchestration.EvolutionProgressPublisher;
import eu.kalafatic.evolution.controller.orchestration.EvolutionStage;
import eu.kalafatic.evolution.controller.orchestration.FileChangeTracker;
import eu.kalafatic.evolution.controller.orchestration.IterationManager;
import eu.kalafatic.evolution.controller.orchestration.OrchestratorResponse;
import eu.kalafatic.evolution.controller.orchestration.PlatformType;
import eu.kalafatic.evolution.controller.orchestration.ResultType;
import eu.kalafatic.evolution.controller.orchestration.SystemState;
import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.TaskRequest;
import eu.kalafatic.evolution.controller.orchestration.intent.EvolutionAssessment;
import eu.kalafatic.evolution.controller.review.service.PeerReviewService;
import eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool;
import eu.kalafatic.evolution.controller.vcs.GitVersionControlProvider;
import eu.kalafatic.evolution.controller.workflow.MediatedExportManager;
import eu.kalafatic.evolution.model.orchestration.ChatSession;
import eu.kalafatic.evolution.model.orchestration.EvaluationResult;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;

/**
 * Developer Engine implementation.
 * Autonomous coding Darwin instance specialized in working directly on a resolved target
 * (Git Repository, Project, or Folder) with a 5-phase workflow (Discover, Understand,
 * Implement, Verify, Complete) and publishing results to the shared Mediated output pipeline.
 */
public class DeveloperEngine extends CodingEngine {

	private final GitVersionControlProvider gitVcsProvider = new GitVersionControlProvider();
	private final DeveloperContextProvider contextProvider = new DeveloperContextProvider();

	public DeveloperEngine(TaskContext context, IterationMemoryService memoryService,
			SystemStateSignalProvider stateProvider) {
		super(context, memoryService, stateProvider);
		this.platformType = PlatformType.DEVELOPER;
	}

	public DeveloperContextProvider getContextProvider() {
		return contextProvider;
	}

	@Override
	public PlatformType getPlatformType() {
		return PlatformType.DEVELOPER;
	}

	/**
	 * The authoritative kernel entry point. In a supervisor-owned workspace the
	 * inherited evolutionary orchestration must not run: it initializes Git and
	 * explores variants, both of which belong to the Supervisor. Delegate directly
	 * to the harness iteration instead.
	 */
	@Override
	public OrchestratorResponse orchestrateEvolution(TaskRequest taskRequest,
			IterationManager iterationManager) throws Exception {
		if (Boolean.TRUE.equals(context.getMetadata().get("supervisorOwnedGit"))) {
			return evolve(taskRequest == null ? "" : taskRequest.getPrompt(),
					iterationManager, null);
		}
		return super.orchestrateEvolution(taskRequest, iterationManager);
	}

	@Override
	public OrchestratorResponse evolve(String request, IterationManager iterationManager,
			EvolutionAssessment initialAssessment) throws Exception {
		context.log("[DEVELOPER] Starting autonomous developer evolution for request: " + request);
		File targetRoot = resolveDevelopmentTarget();

		// Persist the request for the iteration-level delegation path.
		context.getOrchestrationState().getMetadata().put("developerRequest", request);

		// Inject progressive task-oriented context
		String devContext = contextProvider.buildInitialContext(targetRoot, context, request);
		context.getOrchestrationState().getMetadata().put("projectStructure", devContext);
		context.log("[DEVELOPER] Injected progressive target context:\n" + devContext);

		// Supervisor-owned workspace: the Supervisor is the sole Git authority.
		// Skiping the outer Darwin Git/variant orchestration is required, not an
		// optimization: ensureInitialCommit/branch/commit are forbidden in the EVO
		// worker process. Developer Mode delegates the change to the harness and the
		// Supervisor independently verifies and commits it.
		if (Boolean.TRUE.equals(context.getMetadata().get("supervisorOwnedGit"))) {
			context.log("[DEVELOPER] Supervisor-owned workspace: bypassing Darwin Git"
					+ " orchestration and mediated export; delegating to the harness.");
			EvaluationResult harnessResult = runDarwinIteration(context, iterationManager);
			OrchestratorResponse response = new OrchestratorResponse();
			boolean success = harnessResult != null && harnessResult.isSuccess();
			String summary;
			if (harnessResult == null) {
				summary = "Developer iteration produced no result";
			} else if (success) {
				summary = "Developer harness completed the requested change";
			} else {
				summary = String.join("; ", harnessResult.getErrors());
				if (summary.isBlank()) {
					summary = "Developer harness failed";
				}
			}
			response.setResultType(success ? ResultType.CODE : ResultType.ERROR);
			response.setSummary(summary);
			response.setContent(summary);
			response.getMetadata().put("supervisorOwnedGit", Boolean.TRUE);
			response.getMetadata().put("developerHarnessId",
					context.getOrchestrationState().getMetadata().get("developerHarnessId"));
			return response;
		}

		// Execute core Darwin evolutionary loop
		OrchestratorResponse response = super.evolve(request, iterationManager, initialAssessment);

		// Publish changes to shared Mediated output pipeline
		publishToMediatedOutput(request, iterationManager);

		return response;
	}

	/**
	 * Resolves development target from session configuration or project root.
	 * Enforces explicit validation: never silently substitutes another directory or project root.
	 */
	public File resolveDevelopmentTarget() {
		File targetRoot = null;
		if (context.getOrchestrator() != null && context.getOrchestrator().getAiChat() != null) {
			String sessionId = context.getSessionId();
			ChatSession session = context.getOrchestrator().getAiChat().getSessions().stream()
					.filter(s -> s != null && s.getId() != null && s.getId().equals(sessionId))
					.findFirst().orElse(null);
			if (session != null && session.getTargetPath() != null && !session.getTargetPath().trim().isEmpty()) {
				File configuredTarget = new File(session.getTargetPath().trim());
				if (!configuredTarget.exists()) {
					throw new IllegalStateException("Developer Target does not exist: " + configuredTarget.getAbsolutePath());
				}
				if (!configuredTarget.canRead()) {
					throw new IllegalStateException("Developer Target is not readable: " + configuredTarget.getAbsolutePath());
				}
				targetRoot = configuredTarget;
				context.setProjectRoot(targetRoot);
				context.log("[DEVELOPER] Resolved target from session configuration: " + targetRoot.getAbsolutePath()
						+ " (Type: " + session.getTargetType() + ")");
			}
		}

		if (targetRoot == null) {
			targetRoot = context.getProjectRoot();
		}

		if (targetRoot == null || !targetRoot.exists()) {
			throw new IllegalStateException("No valid development target configured or target does not exist: "
					+ (targetRoot != null ? targetRoot.getAbsolutePath() : "null"));
		}

		return targetRoot;
	}

	/**
	 * Resolves the currently selected, available external coding harness, or {@code null}
	 * when none is usable. Availability is verified against the real binary/endpoint.
	 */
	private CodingHarnessAdapter resolveSelectedHarness() {
		try {
			return HarnessSupervisor.resolveHarness().orElse(null);
		} catch (Throwable t) {
			context.log("[DEVELOPER][HARNESS] Harness resolution failed: " + t.getMessage());
			return null;
		}
	}

	/**
	 * Delegates the coding task to the selected external harness and converts the supervised
	 * result into an {@link EvaluationResult} for the Darwin iteration loop. Developer Mode
	 * never implements the change itself: with no harness available, a failed result with a
	 * clear diagnostic is returned (never a silent internal fallback).
	 */
	private EvaluationResult delegateToHarness(TaskContext context, IterationManager manager,
			File targetRoot, String request) {
		CodingHarnessAdapter adapter = resolveSelectedHarness();
		EvaluationResult result = OrchestrationFactory.eINSTANCE.createEvaluationResult();
		if (adapter == null) {
			String message = "Developer Mode requires a connected coding harness. No harness is "
					+ "selected or available — register and select one (EVO-Code is the default).";
			context.log("[DEVELOPER][HARNESS] " + message);
			result.setSuccess(false);
			result.getErrors().add(message);
			result.setDecision(eu.kalafatic.evolution.model.orchestration.SelfDevDecision.STOP);
			return result;
		}

		context.log("[DEVELOPER][HARNESS] Selected harness: " + adapter.getApplicationName()
				+ " (" + adapter.getApplicationId() + ")");

		HarnessSupervisor.Supervision supervision = HarnessSupervisor.supervise(
				targetRoot, request, request,
				context::log,
				event -> publishHarnessEvent(context, adapter, event),
				context::isCancelled,
				java.time.Duration.ofMinutes(30));

		result.setSuccess(supervision.result().success());
		if (supervision.result().timedOut()) {
			result.getErrors().add("Coding harness timed out: " + supervision.result().errorMessage());
		} else if (supervision.result().cancelled()) {
			result.getErrors().add("Coding harness cancelled: " + supervision.result().errorMessage());
		} else if (!supervision.result().success()) {
			result.getErrors().add("Coding harness failed: " + supervision.result().errorMessage());
		}
		result.setDecision(eu.kalafatic.evolution.model.orchestration.SelfDevDecision.STOP);

		// Persist supervision outcome for the UI and audit trail.
		context.getOrchestrationState().getMetadata().put("developerHarnessId", supervision.harnessId());
		context.getOrchestrationState().getMetadata().put("developerHarnessName", supervision.harnessName());
		context.getOrchestrationState().getMetadata().put("developerHarnessEvents", supervision.events());
		context.getOrchestrationState().getMetadata().put("developerHarnessModifiedFiles",
				supervision.result().modifiedFiles());
		return result;
	}

	/**
	 * Relays a normalized harness event to the Darwin log so the user can see live harness
	 * activity (planning, progress, file changes, build/test results, approval requests).
	 * EVO only observes — it never takes over the harness's execution loop.
	 */
	private void publishHarnessEvent(TaskContext context, CodingHarnessAdapter adapter, HarnessEvent event) {
		context.log("[DEVELOPER][HARNESS:" + adapter.getApplicationId() + "][" + event.type() + "] "
				+ event.message());
	}

	@Override
	public EvaluationResult runDarwinIteration(TaskContext context, IterationManager manager) throws Exception {
		File targetRoot = resolveDevelopmentTarget();
		context.log("[DEVELOPER] Executing autonomous iteration on target: " + targetRoot.getAbsolutePath());

		// -----------------------------------------------------------------
		// PHASE 1: DISCOVER - inspect target, tech stack, and architecture
		// -----------------------------------------------------------------
		EvolutionProgressPublisher.updateStage(context, EvolutionStage.ANALYZE_PARENT);
		context.log("[DEVELOPER][PHASE-1] Discovering target structure and architecture...");
		ClassificationResult classification = TargetClassificationDetector.detect(targetRoot);
		context.log("[DEVELOPER][PHASE-1] Target Category: " + classification.getCategory()
				+ ", Confidence: " + classification.getConfidence());

		TargetScanner scanner = new TargetScanner();
		TargetSnapshot.TargetType snapshotType = classification.getCategory();
		TargetSnapshot snapshot = scanner.scanToSnapshot(targetRoot, snapshotType);
		context.getOrchestrationState().getMetadata().put("developerSnapshot", snapshot);

		// Git safety inspection: Record pre-existing uncommitted changes so we never overwrite them
		List<String> preExistingChanges = Collections.emptyList();
		boolean isGit = EclipseGitEvoTool.isGitRepository(targetRoot);
		if (isGit) {
			try {
				preExistingChanges = gitVcsProvider.getChangedFiles(targetRoot, "HEAD");
				context.log("[DEVELOPER][GIT-SAFETY] Detected " + preExistingChanges.size()
						+ " pre-existing uncommitted changes. These will be preserved.");
			} catch (Exception e) {
				context.log("[DEVELOPER][GIT-SAFETY] Note: could not inspect git status: " + e.getMessage());
			}
		}
		context.getOrchestrationState().getMetadata().put("preExistingGitChanges", preExistingChanges);

		// -----------------------------------------------------------------
		// PHASE 2 & 3: UNDERSTAND & IMPLEMENT — delegate to the selected external
		// coding harness (Developer Mode does not implement its own coding agent).
		// EVO supervises: harness resolution, availability, task submission, event
		// reception, cancellation and result collection.
		// -----------------------------------------------------------------
		context.log("[DEVELOPER][PHASE-2 & 3] Delegating implementation to the external coding harness...");
		String request = context.getOrchestrationState().getMetadata().get("developerRequest") != null
				? String.valueOf(context.getOrchestrationState().getMetadata().get("developerRequest"))
				: "Implement the requested change in the target";
		EvaluationResult evalResult = delegateToHarness(context, manager, targetRoot, request);

		// -----------------------------------------------------------------
		// PHASE 4: VERIFY - Retrieve fresh diagnostics and run relevant checks
		// -----------------------------------------------------------------
		context.log("[DEVELOPER][PHASE-4] Verifying implementation via compiler diagnostics & tests...");
		try {
			// Retrieve fresh Java compiler diagnostics post-modification
			eu.kalafatic.evolution.controller.tools.ITool diagTool = eu.kalafatic.evolution.controller.tools.ToolFactory.getTool("java.get_diagnostics");
			if (diagTool != null) {
				try {
					String diagOut = diagTool.execute("", targetRoot, context);
					context.log("[DEVELOPER][PHASE-4] Fresh compiler diagnostics retrieved: " + diagOut);
					context.getOrchestrationState().getMetadata().put("latestCompilerDiagnostics", diagOut);
				} catch (Throwable dt) {
					context.log("[DEVELOPER][PHASE-4] Note: compiler diagnostics check: " + dt.getMessage());
				}
			}

			if (Boolean.TRUE.equals(context.getMetadata().get("supervisorOwnedGit"))) {
				context.log("[DEVELOPER][PHASE-4] Supervisor-owned workspace: internal Maven"
						+ " fitness build skipped; the Supervisor performs independent verification.");
			} else {
				EvaluationResult buildTestResult = manager.getFitnessEngine().evaluate(targetRoot, context,
						eu.kalafatic.evolution.controller.orchestration.selfdev.RealityLevel.HEAVY);
				if (buildTestResult != null && !buildTestResult.isSuccess()) {
					String failureMsg = String.join("; ", buildTestResult.getErrors());
					context.log("[DEVELOPER][PHASE-4] Verification found build or test issues: " + failureMsg);
					if (evalResult != null) {
						evalResult.getErrors().addAll(buildTestResult.getErrors());
						evalResult.setSuccess(false);
						evalResult.setDecision(eu.kalafatic.evolution.model.orchestration.SelfDevDecision.CONTINUE);
					}
					// Feed verification failure directly back into the Darwin context for repair in next iteration
					context.getOrchestrationState().getMetadata().put("lastVerificationFailure", failureMsg);
					if (context.getOrchestrator() != null && context.getOrchestrator().getTasks() != null) {
						for (eu.kalafatic.evolution.model.orchestration.Task t : context.getOrchestrator().getTasks()) {
							if (t != null) {
								t.setFeedback("Verification failure requiring repair: " + failureMsg);
							}
						}
					}
				} else {
					context.log("[DEVELOPER][PHASE-4] Verification passed successfully.");
					context.getOrchestrationState().getMetadata().remove("lastVerificationFailure");
				}
			}
		} catch (Throwable t) {
			context.log("[DEVELOPER][PHASE-4] Warning during verification: " + t.getMessage());
		}

		// -----------------------------------------------------------------
		// PHASE 5: COMPLETE - Report actual changes & preserve Git state
		// -----------------------------------------------------------------
		context.log("[DEVELOPER][PHASE-5] Completed development iteration.");
		return evalResult;
	}

	/**
	 * Publishes all changes into the shared Mediated output pipeline:
	 * generates unified ZIP export, syncs FileChangeTracker, registers with PeerReviewService,
	 * and allows immediate inspection in Mediated Diff View.
	 */
	public void publishToMediatedOutput(String request, IterationManager iterationManager) {
		try {
			File targetRoot = context.getProjectRoot();
			String sessionId = context.getSessionId();
			String outputPath = null;

			if (context.getOrchestrator() != null && context.getOrchestrator().getAiChat() != null) {
				ChatSession session = context.getOrchestrator().getAiChat().getSessions().stream()
						.filter(s -> s != null && s.getId() != null && s.getId().equals(sessionId)).findFirst()
						.orElse(null);
				if (session != null) {
					outputPath = session.getOutputPath();
				}
			}

			context.log("[DEVELOPER] Publishing results to shared Mediated output pipeline...");
			MediatedExportManager exportManager = new MediatedExportManager();

			Object realityModelObj = context.getOrchestrationState().getMetadata().get("targetRealityModel");
			TargetRealityModel model = (realityModelObj instanceof TargetRealityModel)
					? (TargetRealityModel) realityModelObj : new TargetRealityModel();

			Map<String, FileChangeTracker.ChangeType> changes = context.getFileChangeTracker().getChangedFiles();
			model.getSelectedFiles().clear();
			model.getSelectedFiles().addAll(changes.keySet());

			File exportPackage = exportManager.createUnifiedExport(model, MediatedExportManager.ExportProfile.FULL,
					request, targetRoot, outputPath, sessionId);

			if (exportPackage != null && exportPackage.exists()) {
				try {
					String relativeZip = targetRoot.toPath().relativize(exportPackage.toPath()).toString().replace('\\', '/');
					context.getFileChangeTracker().recordChange(relativeZip, FileChangeTracker.ChangeType.NEW);
				} catch (Exception ex) {
					// External output directory on different root/drive: use canonical file name
					context.getFileChangeTracker().recordChange(exportPackage.getName(), FileChangeTracker.ChangeType.NEW);
				}

				// Register active review session in PeerReviewService so Diff View & ComparePage are populated immediately
				try {
					PeerReviewService.getInstance().createSession(targetRoot, "HEAD");
				} catch (Throwable t) {
					// Non-git or standalone fallback
				}

				// Refresh workspace resources if available
				try {
					org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot()
							.refreshLocal(org.eclipse.core.resources.IResource.DEPTH_INFINITE, null);
				} catch (Throwable t) {
					// Non-OSGi / headless environment
				}

				context.log("[DEVELOPER] Output published: " + exportPackage.getAbsolutePath()
						+ " (" + changes.size() + " modified files tracked)");
			} else {
				throw new IllegalStateException("Mediated export package creation returned null or unmaterialized file.");
			}
		} catch (Exception e) {
			context.log("[DEVELOPER] Warning during Mediated output publishing: " + e.getMessage());
		}
	}

	@Override
	public String getAgentInstructions() {
		return "Role: Professional Autonomous Software Development Engineer (Developer Mode).\n"
				+ "MANDATE & CORE WORKING METHODOLOGY:\n"
				+ "1. Understand the user's actual requirement before editing.\n"
				+ "2. Inspect the selected target rather than assume its architecture.\n"
				+ "3. Discover relevant classes, methods, dependencies and configuration.\n"
				+ "4. Understand existing implementation patterns and conventions.\n"
				+ "5. Identify the smallest correct implementation strategy.\n"
				+ "6. Reuse existing APIs and infrastructure.\n"
				+ "7. Preserve public contracts and unrelated functionality.\n"
				+ "8. Avoid unnecessary redesign and duplicate abstractions.\n"
				+ "9. Implement changes in the selected target.\n"
				+ "10. Use available tools to inspect and verify your work.\n"
				+ "11. Run relevant builds and tests.\n"
				+ "12. Analyze compiler errors and test failures.\n"
				+ "13. Correct your own implementation when verification fails.\n"
				+ "14. Report actual results rather than claim success without evidence.\n"
				+ "CODING HARNESS:\n"
				+ "- A connected external coding harness (e.g. OpenCode) is available through the tool\n"
				+ "  'coding_harness_execute' when one is selected and connected. Invoke it with the\n"
				+ "  concrete coding task as the command; it executes inside the resolved development\n"
				+ "  target and returns a summary with the modified files.\n"
				+ "- The harness is an execution capability, not a substitute for verification:\n"
				+ "  still inspect the results, run builds/tests, and report actual evidence.";
	}
}
