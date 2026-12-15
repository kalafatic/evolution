package eu.kalafatic.evolution.controller.orchestration.selfdev;

import eu.kalafatic.evolution.controller.orchestration.AiService;
import eu.kalafatic.evolution.controller.orchestration.IterationManager;
import eu.kalafatic.evolution.controller.orchestration.OrchestratorResponse;
import eu.kalafatic.evolution.controller.orchestration.PlatformType;
import eu.kalafatic.evolution.controller.orchestration.ResultType;
import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.TaskRequest;
import eu.kalafatic.evolution.controller.orchestration.intent.EvolutionAssessment;

/**
 * Chat Engine implementation. Inherits all core evolutionary loop
 * and state-machine logic from ADarwinEngine.
 */
public class ChatEngine extends ADarwinEngine {

	public ChatEngine(TaskContext context, IterationMemoryService memoryService,
			SystemStateSignalProvider stateProvider) {
		super(context, memoryService, stateProvider, PlatformType.SIMPLE_CHAT);
	}

	/**
	 * The authoritative kernel entry point. For read-only analysis this must not
	 * delegate to the inherited evolutionary loop (which initializes Git and
	 * explores variants). The Supervisor requested a proposal, not an iteration.
	 */
	@Override
	public OrchestratorResponse orchestrateEvolution(TaskRequest taskRequest,
			IterationManager iterationManager) throws Exception {
		if (Boolean.TRUE.equals(context.getMetadata().get("analysisOnly"))
				|| Boolean.TRUE.equals(context.getMetadata().get("readOnly"))) {
			return evolve(taskRequest == null ? "" : taskRequest.getPrompt(),
					iterationManager, null);
		}
		return super.orchestrateEvolution(taskRequest, iterationManager);
	}

	/**
	 * Read-only analysis/planning must not run the inherited Darwin/Git
	 * orchestration. The Supervisor asks for a proposal; it owns Git and the
	 * decision. A direct bounded LLM request is the correct execution for this
	 * mode, not an evolutionary iteration.
	 */
	@Override
	public OrchestratorResponse evolve(String request, IterationManager iterationManager,
			EvolutionAssessment initialAssessment) throws Exception {
		if (Boolean.TRUE.equals(context.getMetadata().get("analysisOnly"))
				|| Boolean.TRUE.equals(context.getMetadata().get("readOnly"))) {
			context.log("[CHAT][ANALYSIS] Read-only analysis request; bypassing Darwin/Git orchestration.");
			eu.kalafatic.evolution.controller.orchestration.llm.LlmResponse llm =
					aiService.sendLlmRequest(context.getOrchestrator(), request, 0.2f,
							null, context, null);
			String answer = llm != null ? llm.getFinalContent() : "";
			OrchestratorResponse response = new OrchestratorResponse();
			response.setResultType(ResultType.CHAT);
			response.setSummary(answer);
			response.setContent(answer);
			if (llm != null && llm.getInferenceProvenance() != null) {
				context.getOrchestrationState().getMetadata()
						.put("currentInferenceProvenance", llm.getInferenceProvenance());
			}
			return response;
		}
		return super.evolve(request, iterationManager, initialAssessment);
	}

	@Override
	protected String getAgentInstructions() {
		return "Role: Darwin Engine. Strategy: Lineage-driven evolutionary mutation.\n" + "EVOLUTIONARY MANDATE:\n"
				+ "- You are a materializer of architectural lineages.\n"
				+ "- You do NOT invent new dimensions or discover recursion depth.\n"
				+ "- You MUST materialize the EXACT blueprint provided by the orchestrator.\n"
				+ "- Preserve lineage continuity: every mutation MUST inherit from the surviving ancestor.\n"
				+ "- Address identified evolutionary pressures (reliability, extensibility, etc.) in your implementation.";
	}

	@Override
	protected String getFooterInstructions() {
		return "CRITICAL: Return a valid JSON object for the requested Darwin evolutionary trajectory.";
	}

	@Override
	public void setAiService(AiService aiService) {
		super.setAiService(aiService);
		rejectionAnalyzer.setAiService(aiService);
	}

	@Override
	public String getCapabilityId() {
		return "capability.mutation";
	}
}
