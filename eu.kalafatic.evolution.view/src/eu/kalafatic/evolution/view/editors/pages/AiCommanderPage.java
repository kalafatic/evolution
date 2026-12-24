package eu.kalafatic.evolution.view.editors.pages;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.FileLocator;
import org.eclipse.core.runtime.Path;
import org.eclipse.jface.bindings.keys.KeyStroke;
import org.eclipse.jface.dialogs.IDialogSettings;
import org.eclipse.jface.dialogs.InputDialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.fieldassist.ContentProposalAdapter;
import org.eclipse.jface.fieldassist.IContentProposal;
import org.eclipse.jface.fieldassist.IContentProposalProvider;
import org.eclipse.jface.fieldassist.IControlContentAdapter;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.jface.window.Window;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.events.DisposeEvent;
import org.eclipse.swt.events.DisposeListener;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.ui.IFileEditorInput;
import org.eclipse.ui.dialogs.ElementListSelectionDialog;
import org.eclipse.ui.forms.widgets.FormToolkit;
import org.eclipse.ui.ide.IDE;
import org.osgi.framework.Bundle;
import org.osgi.framework.FrameworkUtil;

import eu.kalafatic.evolution.controller.manager.EnvironmentSuggestionService;
import eu.kalafatic.evolution.controller.manager.NeuronService;
import eu.kalafatic.evolution.controller.manager.OllamaManager;
import eu.kalafatic.evolution.controller.manager.OllamaService;
import eu.kalafatic.evolution.controller.orchestration.ConversationOutputController;
import eu.kalafatic.evolution.controller.orchestration.MessagePriority;
import eu.kalafatic.evolution.controller.orchestration.SessionContainer;
import eu.kalafatic.evolution.controller.orchestration.SessionContext;
import eu.kalafatic.evolution.controller.orchestration.SessionManager;
import eu.kalafatic.evolution.controller.orchestration.ModeRouter;
import eu.kalafatic.evolution.controller.orchestration.OrchestratorServiceImpl;
import eu.kalafatic.evolution.controller.orchestration.PlatformMode;
import eu.kalafatic.evolution.controller.orchestration.PlatformType;
import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.TaskRequest;
import eu.kalafatic.evolution.controller.orchestration.llm.LlmRouter;
import eu.kalafatic.evolution.controller.orchestration.llm.LocalModelDescriptor;
import eu.kalafatic.evolution.controller.orchestration.llm.ProviderLifecycle;
import eu.kalafatic.evolution.controller.orchestration.llm.ProviderLifecycleRegistry;
import eu.kalafatic.evolution.forge.model.target.ForgeTarget;
import eu.kalafatic.evolution.forge.model.target.ForgeTargetDetector;
import eu.kalafatic.evolution.forge.model.target.ForgeTargetType;
import eu.kalafatic.evolution.controller.orchestration.selfdev.ADarwinEngine;
import eu.kalafatic.evolution.controller.orchestration.selfdev.DarwinEngineRegistry;
import eu.kalafatic.evolution.controller.workflow.RuntimeEventType;
import eu.kalafatic.evolution.controller.workflow.WorkflowStatus;
import eu.kalafatic.evolution.controller.workflow.WorkflowStep;
import eu.kalafatic.evolution.model.orchestration.AiMode;
import eu.kalafatic.evolution.model.orchestration.ChatMessage;
import eu.kalafatic.evolution.model.orchestration.ChatSession;
import eu.kalafatic.evolution.model.orchestration.FeedbackLevel;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;
import eu.kalafatic.evolution.model.orchestration.Task;
import eu.kalafatic.evolution.view.application.Activator;
import eu.kalafatic.evolution.view.dialogs.ProjectSetupWizardDialog;
import eu.kalafatic.evolution.view.editors.MultiPageEditor;
import eu.kalafatic.evolution.view.editors.pages.aichat.ChatGroup;
import eu.kalafatic.evolution.view.editors.pages.aichat.ChatMgmtGroup;
import eu.kalafatic.evolution.view.editors.pages.aichat.FeedbackGroup;
import eu.kalafatic.evolution.view.editors.pages.aichat.ForgeStatusGroup;
import eu.kalafatic.evolution.view.editors.pages.aichat.GpuDiagnosticsGroup;
import eu.kalafatic.evolution.view.editors.pages.aichat.InstructionsGroup;
import eu.kalafatic.evolution.view.editors.pages.aichat.SystemStatusGroup;
import eu.kalafatic.evolution.view.editors.pages.development.InteractiveWorkflowGroup;
import eu.kalafatic.evolution.view.projection.ProjectionService;
import eu.kalafatic.evolution.view.projection.RuntimeProjection;

/**
 * @evo:16:A reason=darwin-mode-sync
 */
public class AiCommanderPage extends AEvoPage {
	private boolean isUpdating = false;
	private boolean isWaitingForModel = false;
	private String lastAttemptedRequest = "";
	private Label modeIndicatorLabel;
	private ContentProposalAdapter assistAdapter;
	private OllamaService ollamaService;
	private ChatSession currentSession;
	private Composite content;
	private long lastStatusUpdate = 0;

	private ChatMgmtGroup chatMgmtGroup;
	private InstructionsGroup instructionsGroup;
	private ChatGroup chatGroup;
	private SystemStatusGroup systemStatusGroup;
	private ForgeStatusGroup forgeStatusGroup;
	private GpuDiagnosticsGroup gpuDiagnosticsGroup;
	private FeedbackGroup feedbackGroup;
	
	private ConversationOutputController outputController;
	private String currentTurnId;

	private int editingMessageIndex = -1;
	private String editingVariantId = null;

	private final java.util.function.Consumer<RuntimeProjection> chatProjectionObserver = projection -> {
		if (isDisposed()) return;
		if (projection.getSessionId().equals(getCurrentSessionName())) {
			// Handle special view updates from projection (like token requests)
			projection.getEvents().stream()
				.filter(e -> e.getType() == RuntimeEventType.VIEW_UPDATED && "TokenRequest".equals(e.getSource()))
				.reduce((first, second) -> second) // get last
				.ifPresent(e -> {
					Object[] payload = (Object[]) e.getPayload();
					String provider = (String) payload[0];
					@SuppressWarnings("unchecked")
					java.util.concurrent.CompletableFuture<String> future = (java.util.concurrent.CompletableFuture<String>) payload[1];
					if (!future.isDone()) {
						Display.getDefault().asyncExec(() -> {
							String token = requestToken(provider);
							if (token != null) {
								java.util.Map<String, Object> settings = new java.util.HashMap<>();
								settings.put("token_" + provider, token);
								OrchestratorServiceImpl.getInstance().updateConfiguration(getCurrentSessionName(), settings);
								future.complete(token);
							} else {
								future.completeExceptionally(new Exception("Token request cancelled by user."));
							}
						});
					}
				});
		}
	};



	private final java.util.function.Consumer<ChatMessage> messageSubscriber = msg -> {
		if (isDisposed()) return;
		Display.getDefault().asyncExec(() -> {
			if (isDisposed()) return;
			String turnId = msg.getTurnId();
			if (turnId == null) return;

			String sid;
			if (turnId.contains("__")) {
				sid = turnId.substring(0, turnId.lastIndexOf("__"));
			} else if (turnId.contains("_")) {
				sid = turnId.substring(0, turnId.lastIndexOf("_"));
			} else {
				sid = getCurrentSessionName();
			}
			chatGroup.addMessageToSession(sid, msg);
			if (msg.isIsTerminal() || "final-response".equals(msg.getAgentType()) || (msg.getAgentType() != null && msg.getAgentType().contains("approved"))) {
				chatGroup.refreshGitStatus();
			}
		});
	};

	public AiCommanderPage(Composite parent, MultiPageEditor editor, Orchestrator orchestrator) {
		super(parent, editor, orchestrator);
		
		this.outputController = ConversationOutputController.getInstance();
		this.outputController.subscribe(messageSubscriber);
		createControl();
		ProjectionService.getInstance().subscribe(chatProjectionObserver);
		addDisposeListener(new DisposeListener() {
			@Override
			public void widgetDisposed(DisposeEvent e) {
				ProjectionService.getInstance().unsubscribe(chatProjectionObserver);
				if (outputController != null) outputController.unsubscribe(messageSubscriber);

				// Shut down all sessions associated with this page/orchestrator
				if (orchestrator != null && orchestrator.getAiChat() != null) {
					orchestrator.getAiChat().getSessions().forEach(s -> {
						if (s.getId() != null) {
							OrchestratorServiceImpl.getInstance().shutdownSession(s.getId());
						}
					});
				}
				if (chatFont != null && !chatFont.isDisposed()) chatFont.dispose();
				if (bannerFont != null && !bannerFont.isDisposed()) bannerFont.dispose();
				if (colorWaiting != null && !colorWaiting.isDisposed()) colorWaiting.dispose();
				if (colorLightOrange != null && !colorLightOrange.isDisposed()) colorLightOrange.dispose();
			}
		});
	}


	private void createControl() {
		content = toolkit.createComposite(this);
		content.setLayout(new GridLayout(1, false));
		this.setContent(content);

		modeIndicatorLabel = new Label(content, SWT.CENTER);
		modeIndicatorLabel.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
		modeIndicatorLabel.setFont(bannerFont);
		setTextSafe(modeIndicatorLabel, "INITIALIZING...");

		systemStatusGroup = new SystemStatusGroup(toolkit, content, editor, orchestrator);
		chatMgmtGroup = new ChatMgmtGroup(toolkit, content, editor, orchestrator, this);

		// Forge training status + actions, fed by the authoritative
		// ForgeSessionManager state (real backend telemetry only).
		forgeStatusGroup = new ForgeStatusGroup(toolkit, content, editor, orchestrator,
				() -> {
					if (chatMgmtGroup != null) chatMgmtGroup.openForgeSettingsDialog();
				});

		// GPU diagnostics (CUDA backend + real Forge GPU training verification),
		// shared with the Forge page and the Settings Hardware panel services.
		gpuDiagnosticsGroup = new GpuDiagnosticsGroup(toolkit, content, editor, orchestrator);

		// Main horizontal split sash
		SashForm horizontalSash = new SashForm(content, SWT.HORIZONTAL | SWT.SMOOTH);
		GridData horizontalSashGd = new GridData(GridData.FILL_BOTH);
		horizontalSashGd.heightHint = 800; // Give it a reasonable initial size
		horizontalSash.setLayoutData(horizontalSashGd);

		// Left side: Main resizable chat area
		SashForm mainSash = new SashForm(horizontalSash, SWT.VERTICAL | SWT.SMOOTH);
		GridData sashGd = new GridData(GridData.FILL_BOTH);
		mainSash.setLayoutData(sashGd);

		chatGroup = new ChatGroup(toolkit, mainSash, editor, orchestrator, chatFont, this);
		chatGroup.setEditCallback((index, oldText) -> {
			Display.getDefault().asyncExec(() -> {
				InputDialog dlg = new InputDialog(getShell(), "Edit Message", "Modify the message content:", oldText, null);
				if (dlg.open() == Window.OK) {
					chatGroup.updateMessage(index, dlg.getValue());
					editor.setDirty(true);
				}
			});
		});

		// Composite for the resizable instructions prompt
		Composite promptContainer = toolkit.createComposite(mainSash);
		promptContainer.setLayout(new FillLayout());

		// Footer container for instruction buttons and feedback
		Composite footerContainer = toolkit.createComposite(mainSash);
		footerContainer.setLayout(new GridLayout(1, false));

		instructionsGroup = new InstructionsGroup(toolkit, promptContainer, footerContainer, this, orchestrator);
		feedbackGroup = new FeedbackGroup(toolkit, footerContainer, editor, orchestrator, this);

		mainSash.setWeights(new int[] { 50, 20, 30 });

		//horizontalSash.setWeights(new int[] { 65, 35 });

		initializeSessions();

		Runnable timer = new Runnable() {
			public void run() {
				Display.getDefault().asyncExec(() -> {
					if (!content.isDisposed()) {
						String sid = getCurrentSessionName();
						eu.kalafatic.evolution.controller.orchestration.SessionContainer session = eu.kalafatic.evolution.controller.orchestration.SessionManager.getInstance().getSession(sid);
						if (session != null) {
							double progress = session.getStatusManager().getProgress(sid);
							String status = session.getStatusManager().getStatus(sid);
							systemStatusGroup.updateProgress(status, (int) (progress * 100));
						}
						if (forgeStatusGroup != null) {
							forgeStatusGroup.updateForgeStatus();
						}
						Display.getDefault().timerExec(500, this);
					}
				});
			}
		};
		Display.getDefault().asyncExec(() -> {
			if (!content.isDisposed()) {
				Display.getDefault().timerExec(500, timer);
			}
		});

		updateStatusInfo();
		updateModeDisplay();
		updateScrolledContent();

		if (lastStatusUpdate == 0) Display.getDefault().asyncExec(() -> checkEnvironment());
		
		content.getParent().layout(true);
	}

	private void checkEnvironment() {
		if (orchestrator == null) return;
		File projectRoot = getProjectRoot();
		List<EnvironmentSuggestionService.Suggestion> suggestions = EnvironmentSuggestionService.getSuggestions(orchestrator, projectRoot);

		boolean hasCriticalMissing = suggestions.stream().anyMatch(s -> s.isMissing);

		if (hasCriticalMissing) {
			ProjectSetupWizardDialog dialog = new ProjectSetupWizardDialog(getShell(), suggestions);
			if (dialog.open() == Window.OK) {
				List<EnvironmentSuggestionService.Suggestion> selected = dialog.getSelectedSuggestions();
				EnvironmentSuggestionService.applySetup(orchestrator, selected);

				// Handle Git Init if selected
				if (selected.stream().anyMatch(s -> "Git".equals(s.field))) {
					handleGitInit();
				}

				editor.setDirty(true);
				updateUI();
			}
		}
	}

	private void handleGitInit() {
		final File projectRoot = getProjectRoot();
		new Thread(() -> {
			try {
				eu.kalafatic.evolution.controller.tools.ShellTool shell = new eu.kalafatic.evolution.controller.tools.ShellTool();
				shell.execute("git init", projectRoot, null);
				Display.getDefault().asyncExec(() -> processLogEntry("Evo: Git repository initialized successfully."));
			} catch (Exception e) {
				Display.getDefault().asyncExec(() -> processLogEntry("Error initializing git: " + e.getMessage()));
			}
		}).start();
	}

	public void updateScrolledContent() {
		if (content == null || content.isDisposed()) return;
		content.layout(true);
		this.setMinSize(content.computeSize(SWT.DEFAULT, SWT.DEFAULT));
	}

	public void updateModeDisplay() {
		if (modeIndicatorLabel == null || modeIndicatorLabel.isDisposed()) return;

		AiMode mode = getSelectedAiMode();
		String modelName = getSelectedModelName();
		if (modelName == null || modelName.isEmpty()) modelName = "NOT SET";

		File projectRoot = getProjectRoot();
		String targetPath = projectRoot != null ? projectRoot.getAbsolutePath() : "UNKNOWN";
		String clientTag = (currentSession != null && "REMOTE_CLIENT".equals(currentSession.getTargetType())) ? "[REMOTE CLIENT] " : "";

		setTextSafe(modeIndicatorLabel, clientTag + mode.getName().toUpperCase() + " - " + modelName.toUpperCase() + " - " + targetPath);
		setForegroundSafe(modeIndicatorLabel, Display.getDefault().getSystemColor(SWT.COLOR_BLACK));

		Color targetBg = lightGreen;
		switch (mode) {
			case LOCAL: targetBg = colorLocal; break;
			case HYBRID: targetBg = colorHybrid; break;
			case REMOTE: targetBg = colorRemote; break;
			case MEDIATED: targetBg = colorHybrid; break;
			case DREAM: targetBg = colorHybrid; break;
		}
		setBackgroundSafe(modeIndicatorLabel, targetBg);
	}

	public void saveLastUsedSettings() {
		if (orchestrator == null || Activator.getDefault() == null) return;
		IDialogSettings settings = Activator.getDefault().getDialogSettings();
		if (settings == null) return;
		IDialogSettings section = settings.getSection("AiChatSettings");
		if (section == null) section = settings.addNewSection("AiChatSettings");

		// Execution mode (AiMode) is session-specific and intentionally NOT persisted in
		// the "last used" global preferences: a new session must never inherit the mode
		// of a previous session (e.g. a completed FORGE run).
		if (orchestrator.getLocalModel() != null) section.put("LocalModel", orchestrator.getLocalModel());
		if (orchestrator.getRemoteModel() != null) section.put("RemoteModel", orchestrator.getRemoteModel());
		if (chatMgmtGroup != null && chatMgmtGroup.getRemoteToken() != null) section.put("RemoteToken_" + orchestrator.getRemoteModel(), chatMgmtGroup.getRemoteToken());
		if (chatMgmtGroup != null && chatMgmtGroup.getRemoteUrl() != null) section.put("RemoteUrl_" + orchestrator.getRemoteModel(), chatMgmtGroup.getRemoteUrl());
		if (chatMgmtGroup != null && chatMgmtGroup.getSelectedModelSize() != null) section.put("ModelSize", chatMgmtGroup.getSelectedModelSize());
		if (chatMgmtGroup != null && chatMgmtGroup.getInferenceEngine() != null) section.put("InferenceEngine", chatMgmtGroup.getInferenceEngine());

		RuntimeProjection currentProj = ProjectionService.getInstance().getProjection(getCurrentSessionName());
		if (currentProj != null && currentProj.getConfiguration() != null) {
			Object ep = currentProj.getConfiguration().get("epochs");
			if (ep != null) section.put("epochs", String.valueOf(ep));
			Object lt = currentProj.getConfiguration().get("lossThreshold");
			if (lt != null) section.put("lossThreshold", String.valueOf(lt));
		}

		if (currentSession != null) {
			section.put("iterativeMode", currentSession.isIterativeMode());
			section.put("selfIterativeMode", currentSession.isSelfIterativeMode());
			section.put("darwinMode", currentSession.isDarwinMode());
			section.put("gitAutomation", currentSession.isGitAutomation());
			section.put("maxIterations", currentSession.getMaxIterations());
			section.put("stepMode", currentSession.isStepMode());
			section.put("autoApprove", currentSession.isAutoApprove());
			section.put("expansion", currentSession.getExpansion());
		}
	}

	public void loadLastUsedSettings() {
		if (orchestrator == null || Activator.getDefault() == null) return;
		IDialogSettings settings = Activator.getDefault().getDialogSettings();
		if (settings == null) return;
		IDialogSettings section = settings.getSection("AiChatSettings");
		if (section == null) return;

		// Execution mode (AiMode) is session-specific and intentionally NOT restored from
		// the "last used" global preferences here; a new session starts in LOCAL.
		String localModel = section.get("LocalModel");
		if (localModel != null) {
			orchestrator.setLocalModel(localModel);
			if (orchestrator.getOllama() != null) orchestrator.getOllama().setModel(localModel);
		}

		String remoteModel = section.get("RemoteModel");
		if (remoteModel != null) {
			orchestrator.setRemoteModel(remoteModel);
			String token = section.get("RemoteToken_" + remoteModel);
			if (token != null) {
				eu.kalafatic.evolution.controller.security.TokenSecurityService.getInstance()
					.updateToken(orchestrator, remoteModel, token);
			}
			String url = section.get("RemoteUrl_" + remoteModel);
			if (url != null) {
				if (orchestrator.getAiChat() == null) orchestrator.setAiChat(OrchestrationFactory.eINSTANCE.createAiChat());
				orchestrator.getAiChat().setUrl(url);
			}
		}

		String modelSize = section.get("modelSize") != null ? section.get("modelSize") : section.get("ModelSize");
		String savedEpochs = section.get("epochs");
		String savedLossThresh = section.get("lossThreshold");
		String savedEngine = section.get("InferenceEngine");

		if (modelSize != null || savedEpochs != null || savedLossThresh != null || savedEngine != null) {
			java.util.Map<String, Object> sizeSettings = new java.util.HashMap<>();
			if (modelSize != null) sizeSettings.put("modelSize", modelSize);
			if (savedEpochs != null) sizeSettings.put("epochs", savedEpochs);
			if (savedLossThresh != null) sizeSettings.put("lossThreshold", savedLossThresh);
			if (savedEngine != null) sizeSettings.put("inferenceEngine", savedEngine);
			updateConfiguration(sizeSettings);
		}

		if (currentSession != null) {
			if (section.get("iterativeMode") != null) currentSession.setIterativeMode(section.getBoolean("iterativeMode"));
			if (section.get("selfIterativeMode") != null) currentSession.setSelfIterativeMode(section.getBoolean("selfIterativeMode"));
			if (section.get("darwinMode") != null) currentSession.setDarwinMode(section.getBoolean("darwinMode"));
			if (section.get("gitAutomation") != null) currentSession.setGitAutomation(section.getBoolean("gitAutomation"));
			try { if (section.get("maxIterations") != null) currentSession.setMaxIterations(section.getInt("maxIterations")); } catch (NumberFormatException e) {}
			if (section.get("stepMode") != null) currentSession.setStepMode(section.getBoolean("stepMode"));
			if (section.get("autoApprove") != null) currentSession.setAutoApprove(section.getBoolean("autoApprove"));
			try { if (section.get("expansion") != null) currentSession.setExpansion(section.getInt("expansion")); } catch (NumberFormatException e) {}

			// Also update orchestrator fields if they exist and match
			orchestrator.setDarwinMode(currentSession.isDarwinMode());
			if (currentSession.getAiMode() != null) orchestrator.setAiMode(currentSession.getAiMode());
			if (currentSession.getLocalModel() != null) orchestrator.setLocalModel(currentSession.getLocalModel());
			if (currentSession.getRemoteModel() != null) orchestrator.setRemoteModel(currentSession.getRemoteModel());
		}
	}


	public void handleSend() throws IOException {
		if (currentSession == null) initializeSessions();
		instructionsGroup.resetBackground();
		String request = instructionsGroup.getRequest();
		String currentSessionId = getCurrentSessionName();
		RuntimeProjection projection = ProjectionService.getInstance().getProjection(currentSessionId);

		// Check for active steps in Step Mode - allow resumption even if command is already running
		eu.kalafatic.evolution.controller.orchestration.SessionContainer session = eu.kalafatic.evolution.controller.orchestration.SessionManager.getInstance().getSession(currentSessionId);
		WorkflowStep activeStep = (session != null) ? session.getWorkflowRegistry().getActiveStepForSession(currentSessionId) : null;
		if (activeStep != null && activeStep.getStatus() == WorkflowStatus.WAITING_USER) {
			String lower = request.toLowerCase().trim();
			WorkflowStatus targetStatus = WorkflowStatus.COMPLETED;
			if (lower.equals("retry")) targetStatus = WorkflowStatus.RETRY;
			else if (lower.equals("skip")) targetStatus = WorkflowStatus.SKIPPED;

			instructionsGroup.setOrchestrationRunning(true);
			OrchestratorServiceImpl.getInstance().resumeStep(currentSessionId, activeStep.getId(), targetStatus);
			instructionsGroup.setRequest("");
			return;
		}

		// Check if we are waiting for user input or approval and unblock via chat if possible
		boolean isWaiting = projection.isRunning() && projection.isWaitingForUser();

		if (isWaiting) {
			String lower = request.toLowerCase().trim();

			if (editingVariantId != null && request.toUpperCase().startsWith("EDIT PROPOSAL")) {
				provideInput(request);
				chatGroup.handleApproveDarwinVariant(editingMessageIndex, editingVariantId);
				editingVariantId = null;
				editingMessageIndex = -1;
				instructionsGroup.setRequest("");
				return;
			}

			boolean isApproval = projection.isWaitingForUser();

			if (isApproval) {
				if (lower.matches("^(yes|y|ok|okay|approve|proceed|go ahead|yep|sure)$") || lower.contains("approve variant")) {
					provideApproval(true);
					instructionsGroup.setRequest("");
					return;
				} else if (lower.matches("^(no|n|reject|stop|cancel|abort)$")) {
					provideApproval(false);
					instructionsGroup.setRequest("");
					return;
				}
			}

			provideInput(request);
			instructionsGroup.setRequest("");
			return;
		}

		if (projection.isRunning()) return; // Prevent duplicate sessions for same ID

		if (request.isEmpty() && isWaitingForModel && hasValidModel()) {
			request = lastAttemptedRequest;
		}

		// Validate LLM selection before starting task
		AiMode mode = getSelectedAiMode();
		String modelName = getSelectedModelName();

		if (modelName == null || modelName.isEmpty() || "NOT SET".equals(modelName)) {
			isWaitingForModel = true;
			lastAttemptedRequest = request;
			outputController.submitMessage(currentSessionId, currentSessionId + "__" + System.currentTimeMillis(), "Evo", "No LLM model is selected for " + mode.getName() + " mode. Please select a model in the settings or Chat Management section before proceeding.", "ai waiting", MessagePriority.USER_ACTION_REQUIRED, false);
			return;
		}

		isWaitingForModel = false;

		AiMode selectedMode = getSelectedAiMode();
		boolean isTargetValidFolder = false;
		if (currentSession != null && currentSession.getTargetPath() != null && !currentSession.getTargetPath().isEmpty()) {
			File targetFile = new File(currentSession.getTargetPath());
			if (targetFile.exists() && targetFile.isDirectory()) {
				isTargetValidFolder = true;
			}
		}

		if (request.isEmpty()) {
			if (selectedMode == AiMode.MEDIATED) {
				if (isTargetValidFolder) {
					request = loadPromptFile("mediated.md");
				} else {
					processLogEntry("Evo: Target is not a valid folder. Mediated mode requires a valid target directory.");
					return;
				}
			} else if (selectedMode == AiMode.FORGE) {
				String modelSizeStr = chatMgmtGroup != null ? chatMgmtGroup.getSelectedModelSize() : "SMALL";
				// Forge uiState is keyed by the GLOBAL EVO session (the same id the Darwin
				// engine reads), not the chat session id nor the seeded "Self-Evo Forging"
				// demo session. Bind/select the global session explicitly.
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager fsm =
						eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance();
				eu.kalafatic.evolution.model.orchestration.ForgeSession forgeSession =
						fsm.getOrCreateForgeSession(getCurrentSessionId());
				if (forgeSession != null) {
					fsm.updateUiState(forgeSession.getSessionId(), "modelSize", modelSizeStr);
				}

				String targetPathStr = currentSession != null ? currentSession.getTargetPath() : null;
				if (targetPathStr != null && !targetPathStr.trim().isEmpty()) {
					ForgeTarget detectedTarget = ForgeTargetDetector.detect(targetPathStr.trim());
					if (detectedTarget.isValid()) {
						if (detectedTarget.getType() == ForgeTargetType.EVO_MODEL || detectedTarget.getType() == ForgeTargetType.EVO_WORKSPACE) {
							request = "Forge local EVO LLM model (" + modelSizeStr + ") from parent " + detectedTarget.getType().name() + ": " + targetPathStr;
						} else {
							request = "Train local EVO LLM model (" + modelSizeStr + ") on target data: " + targetPathStr;
						}
					} else {
						processLogEntry("Evo: Selected target path is not valid. Forge mode requires a valid target file, directory, or pretrained .evo model.");
						return;
					}
				} else {
					request = "Train local EVO LLM model (" + modelSizeStr + ") on configured dataset training sources.";
				}
			} else if (selectedMode == AiMode.INTENT) {
				request = loadPromptFile("intent.md");
			} else if (selectedMode == AiMode.DREAM) {
				request = "dream";
			} else {
				processLogEntry("Evo: Request is empty. Please enter a valid instruction or question.");
				return;
			}
		}

		// --- FAST MODE ROUTING: Determine if this is a simple chat request before starting Self-Dev/Darwin ---
		ModeRouter modeRouter = new ModeRouter();
		PlatformMode detectedMode = modeRouter.routeFast(request, orchestrator);
		boolean isSimpleChat = (detectedMode != null && detectedMode.getType() == PlatformType.SIMPLE_CHAT);
		boolean isDeveloper = (detectedMode != null && detectedMode.getType() == PlatformType.DEVELOPER);
		boolean isMediated = (detectedMode != null && detectedMode.getType() == PlatformType.HYBRID_MANUAL_EXPORT) || (orchestrator != null && orchestrator.getAiMode() == AiMode.MEDIATED);

		// AUTOMATIC TARGETING FOR SELF-DEV
		if (isMediated && detectedMode != null && detectedMode.getType() == PlatformType.SELF_DEV_MODE) {
			String evoRepo = eu.kalafatic.evolution.controller.manager.ProjectModelManager.getInstance().findEvolutionRepository();
			if (evoRepo != null && currentSession != null) {
				currentSession.setTargetPath(evoRepo);
				processLogEntry("Evo: Self-Development detected. Automatically targeted local evolution repository: " + evoRepo);
			}
		}

		// Start Self-Dev Supervisor if (Self-Development OR Darwin mode is enabled) AND it's NOT a simple chat.
		// Darwin is now the unified basic flow for all implementation requests.
		boolean isSelfDev = (boolean) projection.getConfiguration().getOrDefault("selfIterativeMode",
				currentSession != null ? currentSession.isSelfIterativeMode() :
				(orchestrator != null && orchestrator.getAiChat() != null && orchestrator.getAiChat().getPromptInstructions() != null && orchestrator.getAiChat().getPromptInstructions().isSelfIterativeMode()));

		boolean isDarwin = (boolean) projection.getConfiguration().getOrDefault("darwinMode",
				currentSession != null ? currentSession.isDarwinMode() :
				(orchestrator != null && orchestrator.isDarwinMode()));

		if (!isSimpleChat && (isSelfDev || isDarwin || isDeveloper)) {
			startSelfDevAction(request);
			return;
		}
		
		if (assistAdapter != null) assistAdapter.closeProposalPopup();

		String sessionId = getCurrentSessionName();
		currentTurnId = sessionId + "__" + System.currentTimeMillis();

		outputController.submitMessage(sessionId, currentTurnId, "You", request, "user", MessagePriority.NORMAL, false);
		instructionsGroup.setRequest("");
		chatGroup.resetLogCount();

		TaskRequest taskRequest = new TaskRequest(request, getProjectRoot());
		taskRequest.getContext().put("orchestrator", orchestrator);
		taskRequest.getContext().put("sessionId", sessionId);
		taskRequest.getContext().put("turnId", currentTurnId);
		taskRequest.getContext().put("userMessageHandled", Boolean.TRUE);
		applyProviderSelection(taskRequest);

		// Provider availability gate: if the explicitly selected provider has an
		// availability/startup lifecycle (ENR, Ollama), verify it is running before
		// submitting; offer to start it when it is not. Other providers (llama.cpp)
		// submit directly.
		String provider = (chatMgmtGroup != null) ? chatMgmtGroup.getInferenceEngine() : "";
		ProviderLifecycle lifecycle = ProviderLifecycleRegistry.getInstance().forKey(provider);
		if (lifecycle == null) {
			outputController.submitMessage(sessionId, currentTurnId, "Evo", "Initializing orchestration...", "ai", MessagePriority.PROGRESS, false);
			OrchestratorServiceImpl.getInstance().submit(sessionId, taskRequest);
		} else {
			ensureProviderAvailableThenSubmit(lifecycle, sessionId, currentTurnId, taskRequest);
		}
	}

	/**
	 * Checks the selected provider's availability off the SWT thread; submits directly
	 * when it is available, otherwise prompts the user to start it (or attaches to an
	 * already-running startup). The original request (session, turn, mode, provider,
	 * model, config) is preserved and submitted exactly once when startup completes.
	 */
	private void ensureProviderAvailableThenSubmit(ProviderLifecycle lifecycle,
			String sessionId, String turnId, TaskRequest taskRequest) {
		new Thread(() -> {
			boolean available = lifecycle.isAvailable(orchestrator);
			Display.getDefault().asyncExec(() -> {
				if (isDisposed()) return;
				if (available) {
					submitAfterProviderReady(lifecycle, sessionId, turnId, taskRequest);
				} else if (ProviderLifecycleRegistry.getInstance()
						.isStarting(lifecycle.providerKey())) {
					// A startup is already in progress: attach to it, no duplicate dialog.
					startProviderAndContinue(lifecycle, sessionId, turnId, taskRequest);
				} else {
					promptStartProvider(lifecycle, sessionId, turnId, taskRequest);
				}
			});
		}, "provider-availability-check").start();
	}

	private void promptStartProvider(ProviderLifecycle lifecycle, String sessionId,
			String turnId, TaskRequest taskRequest) {
		String name = lifecycle.displayName();
		MessageDialog dialog = new MessageDialog(getShell(), name + " provider is not running.", null,
				name + " inference service is currently unavailable.\n\nDo you want to start " + name + " now?",
				MessageDialog.QUESTION, new String[] { "Start " + name, "Cancel" }, 0);
		int result = dialog.open();
		if (result != 0) {
			// Cancel: keep the session intact, do not fall back to another provider.
			outputController.submitMessage(sessionId, turnId, "Evo",
					name + " is not running. Request cancelled — no provider fallback.", "ai",
					MessagePriority.NORMAL, false);
			return;
		}
		outputController.submitMessage(sessionId, turnId, "Evo",
				"Starting " + name + " service...", "ai", MessagePriority.PROGRESS, false);
		startProviderAndContinue(lifecycle, sessionId, turnId, taskRequest);
	}

	/**
	 * Starts (or attaches to the shared startup of) the provider, then validates the
	 * selected model and resumes the original request exactly once. Cancellation of one
	 * chat request never cancels the shared provider startup used by other requests.
	 */
	private void startProviderAndContinue(ProviderLifecycle lifecycle, String sessionId,
			String turnId, TaskRequest taskRequest) {
		String name = lifecycle.displayName();
		ProviderLifecycleRegistry.getInstance()
				.ensureAvailable(lifecycle.providerKey(), orchestrator, progress -> {
					if (progress != null) {
						Display.getDefault().asyncExec(() -> outputController.submitMessage(
								sessionId, turnId, "Evo", progress, "ai", MessagePriority.PROGRESS, false));
					}
				})
				.whenComplete((lc, t) -> Display.getDefault().asyncExec(() -> {
					if (isDisposed()) return;
					if (t != null) {
						outputController.submitMessage(sessionId, turnId, "Evo",
								name + " startup failed: " + t.getMessage(), "ai error",
								MessagePriority.FINAL, true);
						return;
					}
					submitAfterProviderReady(lifecycle, sessionId, turnId, taskRequest);
				}));
	}

	private void submitAfterProviderReady(ProviderLifecycle lifecycle, String sessionId,
			String turnId, TaskRequest taskRequest) {
		new Thread(() -> {
			String selectedModel = (chatMgmtGroup != null) ? chatMgmtGroup.getLocalModelId() : "";
			boolean modelAvailable = true;
			String error = null;
			try {
				List<LocalModelDescriptor> models = lifecycle.discoverModels(orchestrator);
				if (selectedModel != null && !selectedModel.isBlank()) {
					modelAvailable = isModelInList(selectedModel, models);
				}
			} catch (Exception e) {
				modelAvailable = false;
				error = e.getMessage();
			}
			final boolean ok = modelAvailable;
			final String err = error;
			Display.getDefault().asyncExec(() -> {
				if (isDisposed()) return;
				if (!ok) {
					outputController.submitMessage(sessionId, turnId, "Evo",
							"Selected model '" + selectedModel + "' is not available from "
									+ lifecycle.displayName()
									+ (err != null ? " (" + err + ")" : "") + ".",
							"ai error", MessagePriority.FINAL, true);
					return;
				}
				outputController.submitMessage(sessionId, turnId, "Evo", "Initializing orchestration...", "ai", MessagePriority.PROGRESS, false);
				OrchestratorServiceImpl.getInstance().submit(sessionId, taskRequest);
			});
		}, "provider-model-validation").start();
	}

	/**
	 * Canonical, case-insensitive model match by provider-prefixed inference ID or plain
	 * name — never relies on display labels alone.
	 */
	private static boolean isModelInList(String selectedModel, List<LocalModelDescriptor> models) {
		String plain = LocalModelDescriptor.plainName(selectedModel);
		String selectedLower = selectedModel.toLowerCase();
		String plainLower = plain.toLowerCase();
		for (LocalModelDescriptor m : models) {
			String id = m.id();
			String name = m.name();
			if (selectedModel.equals(id) || selectedModel.equals(name)
					|| plain.equals(id) || plain.equals(name)
					|| (id != null && selectedLower.equals(id.toLowerCase()))
					|| (name != null && selectedLower.equals(name.toLowerCase()))
					|| (id != null && plainLower.equals(id.toLowerCase()))
					|| (name != null && plainLower.equals(name.toLowerCase()))) {
				return true;
			}
		}
		return false;
	}

	public void handlePause() {
		RuntimeProjection projection = ProjectionService.getInstance().getProjection(getCurrentSessionName());
		OrchestratorServiceImpl.getInstance().setPaused(getCurrentSessionName(), !projection.isPaused());
	}

	public void handleStop() {
		instructionsGroup.resetBackground();
		isWaitingForModel = false;
		String sessionId = getCurrentSessionName();
		if (sessionId != null) {
			OrchestratorServiceImpl.getInstance().cancelExecution(sessionId);
		}
	}

	private String requestToken(String provider) {
		InputDialog dlg = new InputDialog(getShell(), "API Token Required", "Please enter the API token for " + provider + ":", "", null);
		if (dlg.open() == Window.OK) return dlg.getValue();
		return null;
	}

	private void initializeSessions() {
		if (orchestrator.getAiChat() == null) {
			orchestrator.setAiChat(OrchestrationFactory.eINSTANCE.createAiChat());
		}
		List<ChatSession> sessionList = orchestrator.getAiChat().getSessions();
		if (sessionList.isEmpty()) {
			ChatSession defaultSession = OrchestrationFactory.eINSTANCE.createChatSession();
			defaultSession.setId("Default");
			defaultSession.setGlobalSessionId(assignGlobalSessionId());
			defaultSession.setIterativeMode(true);
			defaultSession.setDarwinMode(true);
			defaultSession.setAutoApprove(true);
			sessionList.add(defaultSession);
		} else {
			// Backfill the globally unique session identity for any session created before
			// the global-session architecture existed. The UUID is generated exactly once
			// here and then persisted with the EMF model, so it is stable across restarts.
			for (ChatSession cs : sessionList) {
				if (cs != null && (cs.getGlobalSessionId() == null || cs.getGlobalSessionId().trim().isEmpty())) {
					cs.setGlobalSessionId(assignGlobalSessionId());
				}
			}
		}
		currentSession = sessionList.get(0);
		chatGroup.setSession(currentSession);
		updateSessionCombo();
		propagateGlobalSessionId();
	}

	/**
	 * Publishes the current global EVO session UUID to the Forge / Training Monitor
	 * infrastructure so every EVO page consumes the same globally selected session.
	 */
	private void propagateGlobalSessionId() {
		try {
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance()
					.setCurrentGlobalSessionId(getCurrentSessionId());
		} catch (Exception ignored) {
			// ForgeSessionManager is optional at this point; the Forge page re-propagates it.
		}
	}

	/**
	 * Generates a fresh, globally unique EVO session UUID. This is the single identity
	 * shared across the EVO family (Chat, AI Commander, DARWIN, Coding, Mediated, Forge,
	 * Training Monitor). It is independent of the human-readable session id/name and never
	 * changes when switching execution modes, applications or UI pages.
	 */
	private String assignGlobalSessionId() {
		return java.util.UUID.randomUUID().toString();
	}

	public void updateSessionCombo() {
		if (orchestrator == null || orchestrator.getAiChat() == null || chatMgmtGroup == null) return;
		String[] ids = orchestrator.getAiChat().getSessions().stream()
				.map(ChatSession::getId).toArray(String[]::new);
		String currentId = currentSession != null ? currentSession.getId() : (ids.length > 0 ? ids[0] : "Default");
		chatMgmtGroup.updateSessionCombo(ids, currentId);
	}

	public void createNewSession() {
		InputDialog dlg = new InputDialog(getShell(), "New Chat Session", "Enter session description:", "task", null);
		if (dlg.open() == Window.OK) {
			String taskName = dlg.getValue();
			createNewSession(taskName);
		}
	}

	/**
	 * @evo:17:A reason=reusable-thread-creation
	 */
	public void createNewSession(String taskName) {
		if (taskName != null && !taskName.trim().isEmpty()) {
			String dateStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"));
			String id = dateStr + "_" + taskName.trim();

			ChatSession newSession = OrchestrationFactory.eINSTANCE.createChatSession();
			newSession.setId(id);
			// The global EVO session UUID is generated exactly once at creation and is
			// preserved across mode/application/page switches and application restarts.
			newSession.setGlobalSessionId(assignGlobalSessionId());

			// A new session always starts in the neutral LOCAL mode. Execution mode
			// (aiMode) and the Forge training target (targetPath/targetType) are
			// session-specific and MUST NEVER be inherited from a previous session — a
			// completed FORGE training run must not implicitly activate FORGE here.
			newSession.setAiMode(eu.kalafatic.evolution.model.orchestration.AiMode.LOCAL);
			eu.kalafatic.evolution.controller.log.Log.log("[AI-COMMANDER] sessionId=" + id
					+ " selectedMode=LOCAL persistedMode=LOCAL");

			// Copy only GENERAL workflow preferences from the current session.
			if (currentSession != null) {
				newSession.setIterativeMode(currentSession.isIterativeMode());
				newSession.setSelfIterativeMode(currentSession.isSelfIterativeMode());
				newSession.setDarwinMode(currentSession.isDarwinMode());
				newSession.setGitAutomation(currentSession.isGitAutomation());
				newSession.setMaxIterations(currentSession.getMaxIterations());
				newSession.setStepMode(currentSession.isStepMode());
				newSession.setAutoApprove(currentSession.isAutoApprove());
				newSession.setLocalModel(currentSession.getLocalModel());
				newSession.setRemoteModel(currentSession.getRemoteModel());
				newSession.setExpansion(currentSession.getExpansion());
			}

			orchestrator.getAiChat().getSessions().add(newSession);
			currentSession = newSession;

			// Propagate the global EVO session identity to Forge / Training Monitor.
			propagateGlobalSessionId();

			// Pre-select model from last used settings (and other general settings)
			loadLastUsedSettings();
			scheduleRefresh();
			chatGroup.setSession(currentSession);
			updateSessionCombo();

			editor.setDirty(true);
		}
	}

	public void switchSession(String sessionId) {
		orchestrator.getAiChat().getSessions().stream()
				.filter(t -> t.getId().equals(sessionId))
				.findFirst()
				.ifPresent(t -> {
					currentSession = t;
					chatGroup.setSession(currentSession);

					// Propagate the global EVO session identity to the Forge / Training
					// Monitor consumers so every page follows this selection immediately.
					propagateGlobalSessionId();

					RuntimeProjection projection = ProjectionService.getInstance().getProjection(sessionId);

					instructionsGroup.setOrchestrationRunning(projection.isRunning());
					instructionsGroup.setPaused(projection.isPaused());
					chatGroup.setThinking(projection.isRunning() && !projection.isPaused());

					// Reset progress panel for new session
					if (chatGroup.isDisposed()) return;
					chatGroup.getControl().getDisplay().asyncExec(() -> {
						if (chatGroup.isDisposed()) return;
						// We clear the progress panel by sending an empty/reset message if no active progress event exists
						// For now, let's just trigger a browser refresh which will naturally handle the message state
						chatGroup.refreshUI();
					});

					// Synchronize model with session settings
					if (t.getAiMode() != null) orchestrator.setAiMode(t.getAiMode());
					if (t.getLocalModel() != null) orchestrator.setLocalModel(t.getLocalModel());
					if (t.getRemoteModel() != null) orchestrator.setRemoteModel(t.getRemoteModel());

					updateModeDisplay();
					updateScrolledContent();

					// Force UI groups to reload from the new session object
					if (chatMgmtGroup != null) chatMgmtGroup.scheduleRefresh();
					if (instructionsGroup != null) instructionsGroup.scheduleRefresh();
					
				});
	}

	public void selectSessionByDate() {
		List<ChatSession> sortedSessions = orchestrator.getAiChat().getSessions().stream()
				.sorted((t1, t2) -> t2.getId().compareTo(t1.getId()))
				.collect(Collectors.toList());

		if (sortedSessions.isEmpty()) return;

		String[] items = sortedSessions.stream().map(ChatSession::getId).toArray(String[]::new);
		LabelProvider lp = new LabelProvider();
		ElementListSelectionDialog dialog = new ElementListSelectionDialog(getShell(), lp);
		dialog.setElements(items);
		dialog.setTitle("Select Session by Date");
		dialog.setMessage("Select a thread to load (sorted by date):");
		if (dialog.open() == Window.OK) {
			String selected = (String) dialog.getFirstResult();
			if (selected != null) {
				chatMgmtGroup.setSessionSelection(selected);
				switchSession(selected);
			}
		}
	}

	public void identifyLlmAndProcess() {
		// 1. Create a special session
		createNewSession("Identify_Model");

		// 2. We will generate the agent report
		String sessionId = currentSession.getId();
		String turnId = sessionId + "__" + System.currentTimeMillis();

		// Submit the User message starting the identification
		outputController.submitMessage(sessionId, turnId, "You", "Identify current LLM and system processes.", "user", MessagePriority.NORMAL, false);

		// Submit an initial Progress message from the Agent
		outputController.submitMessage(sessionId, turnId, "Evo Agent", "Scanning system processes, Ollama service, and active model configuration...", "ai progress", MessagePriority.PROGRESS, false);

		// Detect Ollama and Model details (on SWT UI Thread before spawning background thread)
		final String localModel = chatMgmtGroup != null ? chatMgmtGroup.getLocalModel() : (orchestrator != null ? orchestrator.getLocalModel() : "Not Set");
		final String remoteModel = chatMgmtGroup != null ? chatMgmtGroup.getRemoteModel() : (orchestrator != null ? orchestrator.getRemoteModel() : "Not Set");

		AiMode tempActiveMode = AiMode.LOCAL;
		if (chatMgmtGroup != null && chatMgmtGroup.getAiModeCombo() != null) {
			int selIdx = chatMgmtGroup.getAiModeCombo().getSelectionIndex();
			if (selIdx >= 0) tempActiveMode = AiMode.get(selIdx);
		} else if (orchestrator != null) {
			tempActiveMode = orchestrator.getAiMode();
		}
		final AiMode activeMode = tempActiveMode;

		String tempOllamaUrl = eu.kalafatic.evolution.controller.resource.ResourceManager.getInstance().getService("INFERENCE").getUrl();
		if (orchestrator != null && orchestrator.getOllama() != null && orchestrator.getOllama().getUrl() != null) {
			tempOllamaUrl = orchestrator.getOllama().getUrl();
		}
		final String ollamaUrl = tempOllamaUrl;
		final String currentEngineStr = chatMgmtGroup != null ? chatMgmtGroup.getInferenceEngine() : "ollama";

		// Run the detection in a separate thread to keep SWT UI completely responsive
		new Thread(() -> {
			try {
				boolean isOllamaOnline = false;
				String ollamaVer = "Unknown";
				try {
					java.net.URL url = new java.net.URL(ollamaUrl);
					java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
					conn.setRequestMethod("GET");
					conn.setConnectTimeout(1500);
					conn.setReadTimeout(1500);
					int respCode = conn.getResponseCode();
					if (respCode == 200) {
						isOllamaOnline = true;
						// Also try /api/version if possible
						try {
							java.net.URL verUrl = new java.net.URL(ollamaUrl + "/api/version");
							java.net.HttpURLConnection verConn = (java.net.HttpURLConnection) verUrl.openConnection();
							verConn.setRequestMethod("GET");
							verConn.setConnectTimeout(1000);
							if (verConn.getResponseCode() == 200) {
								try (java.io.InputStream in = verConn.getInputStream()) {
									String verJson = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
									org.json.JSONObject obj = new org.json.JSONObject(verJson);
									ollamaVer = obj.optString("version", "Unknown");
								}
							}
						} catch (Exception e) {}
					}
				} catch (Exception ex) {}

				// Query local model details using OllamaModelInfo
				eu.kalafatic.evolution.controller.orchestration.util.OllamaModelInfo infoExtractor = new eu.kalafatic.evolution.controller.orchestration.util.OllamaModelInfo();
				eu.kalafatic.evolution.controller.orchestration.util.ModelInfo modelInfo = infoExtractor.getModelInfo(localModel);

				// System Processes & Environment
				boolean isOllamaProcessRunning = false;
				try {
					isOllamaProcessRunning = ProcessHandle.allProcesses()
						.anyMatch(ph -> ph.info().command().orElse("").toLowerCase().contains("ollama"));
				} catch (Throwable t) {}

				String osName = System.getProperty("os.name");
				String osVersion = System.getProperty("os.version");
				String osArch = System.getProperty("os.arch");

				String javaVersion = System.getProperty("java.version");
				String javaVendor = System.getProperty("java.vendor");
				String javaVm = System.getProperty("java.vm.name");

				long maxMem = Runtime.getRuntime().maxMemory() / (1024 * 1024);
				long totalMem = Runtime.getRuntime().totalMemory() / (1024 * 1024);
				long freeMem = Runtime.getRuntime().freeMemory() / (1024 * 1024);

				String gitVersion = runCommand("git", "--version");
				String pythonVersion = runCommand("python", "--version");
				if (pythonVersion.startsWith("Not found") || pythonVersion.isEmpty()) {
					pythonVersion = runCommand("python3", "--version");
				}
				String nodeVersion = runCommand("node", "--version");

				// EVO Native Model Protocol Validation
				eu.kalafatic.evolution.forge.model.protocol.EvoModelIntegrity protocolIntegrity = null;
				java.io.File evoArtifactFile = null;
				try {
					evoArtifactFile = eu.kalafatic.evolution.controller.orchestration.llm.OllamaProvider.resolveEvoArtifactPath(localModel);
					if (evoArtifactFile == null || !evoArtifactFile.exists()) {
						evoArtifactFile = eu.kalafatic.evolution.controller.manager.LlamaService.resolveEvoModelPath(localModel);
					}
					if (evoArtifactFile != null && evoArtifactFile.exists()) {
						protocolIntegrity = eu.kalafatic.evolution.forge.model.inference.EvoModelValidator.validateEvoFile(evoArtifactFile.toPath());
					}
				} catch (Throwable t) {}

				// Build Markdown report
				StringBuilder sb = new StringBuilder();
				sb.append("### 🕵️ Agent Environmental & LLM Diagnostic Report\n\n");

				sb.append("**1. Active AI Configuration**\n");
				sb.append("- **Active AI Mode:** `").append(activeMode != null ? activeMode.getName() : "Not Set").append("`\n");
				sb.append("- **Inference Engine:** `").append(currentEngineStr).append("`\n");
				sb.append("- **Selected Local Model:** `").append(localModel).append("`\n");
				sb.append("- **Selected Remote Model:** `").append(remoteModel).append("`\n");
				sb.append("- **Ollama Service URL:** `").append(ollamaUrl).append("`\n");
				sb.append("- **Ollama Connection:** ").append(isOllamaOnline ? "🟢 **Online** (Version: `" + ollamaVer + "`)" : "🔴 **Offline/Unreachable**").append("\n");
				sb.append("- **Ollama Process Running:** ").append(isOllamaProcessRunning ? "🟢 **Yes**" : "⚪ **No/Undetected in local VM**").append("\n\n");

				if (protocolIntegrity != null || "EVO Native".equalsIgnoreCase(currentEngineStr) || localModel.toLowerCase().contains("evo")) {
					sb.append("**2. EVO Native Model Protocol Validation Result**\n");
					if (evoArtifactFile != null && evoArtifactFile.exists()) {
						sb.append("- **Artifact Location:** `").append(evoArtifactFile.getAbsolutePath()).append("`\n");
					}
					if (protocolIntegrity != null) {
						boolean isPass = protocolIntegrity.isValid();
						sb.append("- **Protocol Validation Status:** ").append(isPass ? "🟢 **PASS**" : "🔴 **FAIL**").append("\n");

						if (!protocolIntegrity.getChecksPassed().isEmpty()) {
							sb.append("- **Passed Checks (").append(protocolIntegrity.getChecksPassed().size()).append("):**\n");
							for (String passCheck : protocolIntegrity.getChecksPassed()) {
								sb.append("  - `[PASS]` ").append(passCheck).append("\n");
							}
						}

						if (!protocolIntegrity.getErrors().isEmpty()) {
							sb.append("- **Failed Checks / Validation Errors (").append(protocolIntegrity.getErrors().size()).append("):**\n");
							for (eu.kalafatic.evolution.forge.model.protocol.EvoModelIntegrity.ValidationError err : protocolIntegrity.getErrors()) {
								sb.append("  - 🔴 `[FAIL]` [").append(err.getSection()).append("] Target: `").append(err.getTarget()).append("` - ").append(err.getMessage()).append("\n");
							}
						}
					} else {
						sb.append("- **Protocol Validation Status:** ⚠️ *No native .evo protocol file resolved for validation.*\n");
					}
					sb.append("\n");
				}

				sb.append("**3. Detailed Model Information (Local Model)**\n");
				if (modelInfo != null && modelInfo.success) {
					sb.append("- **Model Name:** `").append(modelInfo.modelName).append("`\n");
					sb.append("- **Family:** `").append(modelInfo.modelFamily).append("`\n");
					sb.append("- **Parameter Size:** `").append(modelInfo.parameterSizeDisplay).append("` (").append(modelInfo.parameterCount).append(" parameters)\n");
					sb.append("- **Quantization:** `").append(modelInfo.quantization != null && !modelInfo.quantization.isEmpty() ? modelInfo.quantization : "None/Full").append("` (Is Quantized: `").append(modelInfo.isQuantized).append("`)\n");
					sb.append("- **Last Modified:** `").append(modelInfo.modifiedAt).append("`\n");
					sb.append("- **Model Capabilities:**\n");
					sb.append("  - Complex JSON Support: `").append(modelInfo.canHandleComplexJson()).append("`\n");
					sb.append("  - Code Generation Aptitude: `").append(modelInfo.canHandleCodeGeneration()).append("`\n");
					sb.append("  - Abstract Reasoning Support: `").append(modelInfo.canHandleAbstractReasoning()).append("`\n");

					if (modelInfo.system != null && !modelInfo.system.trim().isEmpty()) {
						sb.append("- **System Instructions:**\n```\n").append(modelInfo.system.trim()).append("\n```\n");
					}
					if (modelInfo.parameters != null && !modelInfo.parameters.trim().isEmpty()) {
						sb.append("- **Model Parameters:**\n```\n").append(modelInfo.parameters.trim()).append("\n```\n");
					}
				} else {
					sb.append("⚠️ *Could not retrieve detailed metadata for local model '").append(localModel).append("' via Ollama API.*");
					if (modelInfo != null && modelInfo.error != null) {
						sb.append(" (Error: ").append(modelInfo.error).append(")");
					}
					sb.append("\n");
				}
				sb.append("\n");

				sb.append("**4. System Environment & Processes**\n");
				sb.append("- **Operating System:** `").append(osName).append("` (Version: `").append(osVersion).append("`, Arch: `").append(osArch).append("`)\n");
				sb.append("- **Java Runtime:** `").append(javaVersion).append("` (Vendor: `").append(javaVendor).append("`, VM: `").append(javaVm).append("`)\n");
				sb.append("- **JVM Memory:** Allocated `").append(totalMem).append(" MB` / Free `").append(freeMem).append(" MB` (Max allowed: `").append(maxMem).append(" MB`)\n");
				sb.append("- **Git Client:** `").append(gitVersion).append("`\n");
				sb.append("- **Python Runtime:** `").append(pythonVersion).append("`\n");
				sb.append("- **Node.js Runtime:** `").append(nodeVersion).append("`\n");

				String report = sb.toString();

				// Submit the final output
				outputController.submitMessage(sessionId, turnId, "Evo Agent", report, "ai final-response", MessagePriority.FINAL, true);

			} catch (Exception ex) {
				outputController.submitMessage(sessionId, turnId, "Evo Agent", "Error during identification: " + ex.getMessage(), "ai error", MessagePriority.FINAL, true);
			}
		}).start();
	}

	private String runCommand(String... cmd) {
		try {
			Process p = new ProcessBuilder(cmd).start();
			try (java.io.InputStream in = p.getInputStream();
				 java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(in))) {
				String output = reader.lines().collect(Collectors.joining("\n")).trim();
				if (output.isEmpty()) {
					// Check error stream just in case
					try (java.io.InputStream err = p.getErrorStream();
						 java.io.BufferedReader errReader = new java.io.BufferedReader(new java.io.InputStreamReader(err))) {
						output = errReader.lines().collect(Collectors.joining("\n")).trim();
					}
				}
				return output.isEmpty() ? "Unknown version/No output" : output;
			}
		} catch (Exception e) {
			return "Not found / Not installed";
		}
	}

	public void cleanChat() {
		chatGroup.clear();
		editor.setDirty(true);
	}

	private void startSelfDevAction(String request) {
		RuntimeProjection projection = ProjectionService.getInstance().getProjection(getCurrentSessionName());
		if (projection.isRunning()) return;

		instructionsGroup.resetBackground();
		if (request == null || request.isEmpty()) request = "Analyze the project and suggest improvements.";

		final String finalRequest = request;
	
		boolean isSelfDev = (boolean) projection.getConfiguration().getOrDefault("selfIterativeMode",
				currentSession != null ? currentSession.isSelfIterativeMode() :
				(orchestrator != null && orchestrator.getAiChat() != null && orchestrator.getAiChat().getPromptInstructions() != null && orchestrator.getAiChat().getPromptInstructions().isSelfIterativeMode()));

		boolean isDarwin = (boolean) projection.getConfiguration().getOrDefault("darwinMode",
				currentSession != null ? currentSession.isDarwinMode() :
				(orchestrator != null && orchestrator.isDarwinMode()));

		final String modeLabel = isDarwin ? "DARWIN" : (isSelfDev ? "SELF-DEV" : "EVO");
		String idPrefix = isSelfDev ? "selfdev-" : (isDarwin ? "darwin-" : "chat-");

		if (orchestrator != null) {
			orchestrator.setDarwinMode(isDarwin);
			if (orchestrator.getAiChat() == null) orchestrator.setAiChat(OrchestrationFactory.eINSTANCE.createAiChat());
			if (orchestrator.getLlm() == null) orchestrator.setLlm(OrchestrationFactory.eINSTANCE.createLLM());
			NeuronService.getInstance().train(orchestrator, finalRequest, "coding", 5);
			if (orchestrator.getId() == null || orchestrator.getId().isEmpty()) orchestrator.setId(idPrefix + System.currentTimeMillis());
		}

		String sessionId = getCurrentSessionName();
		currentTurnId = sessionId + "__" + System.currentTimeMillis();

		outputController.submitMessage(sessionId, currentTurnId, "User [" + modeLabel + "]", finalRequest, "user", MessagePriority.NORMAL, false);
		String loopSuffix = (isSelfDev) ? " Supervisor loop" : " loop";
		outputController.submitMessage(sessionId, currentTurnId, "Evo", "Initializing " + modeLabel + loopSuffix + "...", "ai", MessagePriority.PROGRESS, false);

		// Initialize progress panel in webview
		org.json.JSONObject progressInit = new org.json.JSONObject();
		progressInit.put("iterationCount", 0);
		progressInit.put("generation", 1);
		progressInit.put("lineage", "initial");
		progressInit.put("stage", "ITERATION_START");
		progressInit.put("autoApprove", currentSession != null ? currentSession.isAutoApprove() : true);
		progressInit.put("gitAutomation", currentSession != null ? currentSession.isGitAutomation() : false);
		progressInit.put("maxIterations", currentSession != null ? currentSession.getMaxIterations() : 1);
		progressInit.put("startTime", System.currentTimeMillis());
		progressInit.put("currentTask", finalRequest);
		outputController.submitMessage(sessionId, currentTurnId, "Evo", progressInit.toString(), "evolution-progress", MessagePriority.PROGRESS, false);
		instructionsGroup.setRequest("");

		TaskRequest taskRequest = new TaskRequest(finalRequest, getProjectRoot());
		taskRequest.getContext().put("orchestrator", orchestrator);
		taskRequest.getContext().put("sessionId", sessionId);
		taskRequest.getContext().put("turnId", currentTurnId);
		taskRequest.getContext().put("userMessageHandled", Boolean.TRUE);
		applyProviderSelection(taskRequest);

		OrchestratorServiceImpl.getInstance().submit(sessionId, taskRequest);
	}

	/**
	 * Carries the AI Commander provider selection (Ollama / ENR / LLAMA-CPP /
	 * EVO Native) into the task request so the orchestration layer routes the
	 * turn through the provider the user selected.
	 */
	private void applyProviderSelection(TaskRequest taskRequest) {
		if (chatMgmtGroup != null && taskRequest != null && taskRequest.getContext() != null) {
			String engine = chatMgmtGroup.getInferenceEngine();
			if (engine != null && !engine.isBlank()) {
				taskRequest.getContext().put("inferenceEngine", engine);
			}
			// Persist local model usage for the most-used combo section; remote
			// modes do not use the local model selection.
			AiMode mode = getSelectedAiMode();
			if (mode != AiMode.REMOTE) {
				chatMgmtGroup.recordSelectedModelUsage();
			}
		}
	}

	public File getProjectRoot() {
		if (currentSession != null) {
			String targetPath = currentSession.getTargetPath();
			if (targetPath != null && !targetPath.isEmpty()) {
				File targetFile = new File(targetPath);
				if (targetFile.exists() && targetFile.isDirectory()) {
					return targetFile;
				}
			}
		}

		File projectRoot = null;
		if (editor.getEditorInput() instanceof IFileEditorInput) {
			projectRoot = ((IFileEditorInput) editor.getEditorInput()).getFile().getProject().getLocation().toFile();
		} else if (orchestrator != null && orchestrator.eResource() != null) {
			org.eclipse.emf.common.util.URI uri = orchestrator.eResource().getURI();
			if (uri.isPlatformResource()) {
				String path = uri.toPlatformString(true);
				projectRoot = ResourcesPlugin.getWorkspace().getRoot().getFile(new Path(path)).getProject().getLocation().toFile();
			}
		}
		return projectRoot != null ? projectRoot : new File(System.getProperty("java.io.tmpdir"));
	}

	public void saveChatToFile() {
		org.eclipse.swt.widgets.FileDialog dialog = new org.eclipse.swt.widgets.FileDialog(getShell(), SWT.SAVE);
		dialog.setFilterExtensions(new String[] { "*.txt", "*.*" });
		dialog.setFileName(currentSession + ".txt");
		eu.kalafatic.utils.application.FileUtils.configureDialogFilterPath(dialog, null);
		String path = dialog.open();
		if (path != null) {
			try (FileWriter writer = new FileWriter(path)) { writer.write(chatGroup.getText()); }
			catch (Exception e) { chatGroup.appendText("\nError saving file: " + e.getMessage(), colorError, SWT.BOLD); }
		}
	}

	public void copyConversationToClipboard() {
		String fullText = chatGroup.getText();
		if (fullText != null && !fullText.isEmpty()) {
			org.eclipse.swt.dnd.Clipboard cb = new org.eclipse.swt.dnd.Clipboard(getDisplay());
			cb.setContents(new Object[] { fullText }, new org.eclipse.swt.dnd.Transfer[] { org.eclipse.swt.dnd.TextTransfer.getInstance() });
			cb.dispose();
		}
	}

	public void updateStatusInfo() {
		RuntimeProjection projection = ProjectionService.getInstance().getProjection(getCurrentSessionName());
		String model;
		if (chatMgmtGroup != null) {
			model = chatMgmtGroup.getLocalModel(); // plain name, origin prefix stripped
		} else {
			model = eu.kalafatic.evolution.controller.orchestration.llm.LocalModelDescriptor
					.plainName(String.valueOf(projection.getConfiguration().getOrDefault("localModel", "")));
		}
		if (model == null || model.isEmpty()) {
			model = "Not Configured";
		}
		String url = (orchestrator != null && orchestrator.getOllama() != null && orchestrator.getOllama().getUrl() != null) ? orchestrator.getOllama().getUrl() : eu.kalafatic.evolution.controller.resource.ResourceManager.getInstance().getService("INFERENCE").getUrl();

		ollamaService = OllamaManager.getInstance().getService(url);
		systemStatusGroup.updateModelStatus(model != null ? model : "Not Configured");
		new Thread(() -> {
			boolean isOnline = ollamaService.ping();
			Display.getDefault().asyncExec(() -> {
				if (!systemStatusGroup.isDisposed()) {
					systemStatusGroup.updateOllamaStatus((isOnline ? "Online (" : "Offline (") + url + ")", Display.getDefault().getSystemColor(isOnline ? SWT.COLOR_DARK_GREEN : SWT.COLOR_RED));
				}
			});
		}).start();
	}

	@Override
	public void setOrchestrator(Orchestrator orchestrator) {
		super.setOrchestrator(orchestrator);
		this.ollamaService = null;
		if (instructionsGroup != null) {
			instructionsGroup.setOrchestrator(orchestrator);
		}
		if (chatMgmtGroup != null) {
			chatMgmtGroup.setOrchestrator(orchestrator);
		}
		if (chatGroup != null) {
			chatGroup.setOrchestrator(orchestrator);
		}
		if (systemStatusGroup != null) {
			systemStatusGroup.setOrchestrator(orchestrator);
		}
		if (feedbackGroup != null) {
			feedbackGroup.setOrchestrator(orchestrator);
		}

	}

	@Override
	protected void refreshUI() {
		if (chatMgmtGroup != null && !isUpdating) {
			isUpdating = true;
			try {
				RuntimeProjection projection = ProjectionService.getInstance().getProjection(getCurrentSessionName());

				chatMgmtGroup.updateUI();
				instructionsGroup.updateUI();
				if (feedbackGroup != null) feedbackGroup.updateUI();
				updateStatusInfo();

				// Update based on projection
				if (projection.isWaitingForUser()) {
					setTextSafe(modeIndicatorLabel, "WAITING FOR USER...");
					setBackgroundSafe(modeIndicatorLabel, colorWaiting);
				} else {
					updateModeDisplay();
				}

				instructionsGroup.setOrchestrationRunning(projection.isRunning());
				instructionsGroup.setPaused(projection.isPaused());
				chatGroup.setThinking(projection.isRunning() && !projection.isPaused());

				// Centralize layout at the end of refresh
				updateScrolledContent();
			} finally {
				isUpdating = false;
			}
		}
	}

	/**
	 * Refreshes provider/model selection controls after the model registry changed
	 * outside this page (Properties → Models add, rename or removal).
	 */
	public void refreshModelSelections() {
		if (chatMgmtGroup != null) {
			org.eclipse.swt.widgets.Composite groupControl = chatMgmtGroup.getGroup();
			if (groupControl != null && !groupControl.isDisposed()) {
				chatMgmtGroup.refreshModelsFromRegistry();
			}
		}
	}

	public void updateUI() {
		scheduleRefresh();
	}

	private AiMode getSelectedAiMode() {
		if (chatMgmtGroup != null && chatMgmtGroup.getAiModeCombo() != null && !chatMgmtGroup.getAiModeCombo().isDisposed()) {
			int selection = chatMgmtGroup.getAiModeCombo().getSelectionIndex();
			if (selection >= 0) return AiMode.get(selection);
		}

		if (currentSession != null && currentSession.getAiMode() != null) return currentSession.getAiMode();
		if (orchestrator != null) return orchestrator.getAiMode();

		RuntimeProjection projection = ProjectionService.getInstance().getProjection(getCurrentSessionName());
		java.util.Map<String, Object> config = projection.getConfiguration();
		int modeVal = (int) config.getOrDefault("aiMode", 0);
		return AiMode.get(modeVal);
	}

	private String getSelectedModelName() {
		AiMode mode = getSelectedAiMode();

		if (chatMgmtGroup != null) {
			String val = (mode == AiMode.REMOTE) ? chatMgmtGroup.getRemoteModel() : chatMgmtGroup.getLocalModel();
			if (val != null && !val.isEmpty() && !"NOT SET".equals(val)) return val;

			// Fallback to the other combo if the primary one is empty, especially for MEDIATED/HYBRID
			if (mode != AiMode.REMOTE) {
				val = chatMgmtGroup.getRemoteModel();
				if (val != null && !val.isEmpty() && !"NOT SET".equals(val)) return val;
			} else {
				val = chatMgmtGroup.getLocalModel();
				if (val != null && !val.isEmpty() && !"NOT SET".equals(val)) return val;
			}
		}

		String modelName = null;
		if (mode == AiMode.REMOTE) {
			if (currentSession != null && currentSession.getRemoteModel() != null && !currentSession.getRemoteModel().isEmpty()) modelName = currentSession.getRemoteModel();
			else if (orchestrator != null && orchestrator.getRemoteModel() != null && !orchestrator.getRemoteModel().isEmpty()) modelName = orchestrator.getRemoteModel();
			else if (orchestrator != null && orchestrator.getOpenAiModel() != null && !orchestrator.getOpenAiModel().isEmpty()) modelName = orchestrator.getOpenAiModel();
		} else {
			if (currentSession != null && currentSession.getLocalModel() != null && !currentSession.getLocalModel().isEmpty()) modelName = currentSession.getLocalModel();
			else if (orchestrator != null && orchestrator.getLocalModel() != null && !orchestrator.getLocalModel().isEmpty()) modelName = orchestrator.getLocalModel();
			else if (orchestrator != null && orchestrator.getOllama() != null && orchestrator.getOllama().getModel() != null && !orchestrator.getOllama().getModel().isEmpty()) modelName = orchestrator.getOllama().getModel();
			else if (orchestrator != null && orchestrator.getHybridModel() != null && !orchestrator.getHybridModel().isEmpty()) modelName = orchestrator.getHybridModel();
		}

		// Absolute fallback: try ANY model field in orchestrator if still empty
		if (modelName == null || modelName.isEmpty() || "NOT SET".equals(modelName)) {
			if (orchestrator != null) {
				if (orchestrator.getRemoteModel() != null && !orchestrator.getRemoteModel().isEmpty()) modelName = orchestrator.getRemoteModel();
				else if (orchestrator.getLocalModel() != null && !orchestrator.getLocalModel().isEmpty()) modelName = orchestrator.getLocalModel();
				else if (orchestrator.getOpenAiModel() != null && !orchestrator.getOpenAiModel().isEmpty()) modelName = orchestrator.getOpenAiModel();
			}
		}

		if (modelName == null || modelName.isEmpty() || "NOT SET".equals(modelName)) {
			RuntimeProjection projection = ProjectionService.getInstance().getProjection(getCurrentSessionName());
			java.util.Map<String, Object> config = projection.getConfiguration();
			modelName = (String) config.get(mode == AiMode.REMOTE ? "remoteModel" : "localModel");
			if (modelName == null || modelName.isEmpty()) modelName = (String) config.get(mode == AiMode.REMOTE ? "localModel" : "remoteModel");
		}

		return modelName;
	}

	private boolean hasValidModel() {
		String modelName = getSelectedModelName();
		return modelName != null && !modelName.isEmpty() && !"NOT SET".equals(modelName);
	}

	/**
	 * Resume approval with user-selected variant.
	 * Called when user selects a variant from the UI.
	 */
	public void resumeApproval(String variantId) {
	    String sessionId = getCurrentSessionName();
	    if (sessionId == null || sessionId.isEmpty()) {
	        return;
	    }
	    
	    ADarwinEngine engine = DarwinEngineRegistry.get(sessionId);
	    if (engine != null && engine.isWaitingForApproval()) {
	        log("[APPROVAL] User selected variant: " + variantId);
	        engine.resumeApproval(variantId);
	    } else {
	        log("[APPROVAL] No pending approval found.");
	    }
	}

	/**
	 * Resume approval with auto-approve.
	 * Called when Auto-Approve checkbox is toggled ON.
	 * @param autoApprove 
	 */
	public void resumeAutoApprove(boolean autoApprove) {
		String sessionId = getCurrentSessionName();
		if (sessionId == null || sessionId.isEmpty()) {
			return;
		}

		ADarwinEngine engine = DarwinEngineRegistry.get(sessionId);

		if (autoApprove) {
			if (engine != null) {
				log("[APPROVAL] Auto-approve triggered.");
				engine.resumeAutoApprove();
			} else {
				log("[APPROVAL] No pending approval found for auto-approve.");
			}
		} else {
			if (engine != null) {
				log("[APPROVAL] Auto-approve triggered.");
				engine.disableAutoApprove();
				;
			} else {
				log("[APPROVAL] No pending approval found for auto-approve.");
			}
		}
	}
	
	/**
     * Log a message to the chat.
     */
    public void log(String message) {
        if (message == null || message.isEmpty()) return;
        String sessionId = getCurrentSessionName();
        if (sessionId == null) sessionId = "Default";
        String turnId = sessionId + "__" + System.currentTimeMillis();
        outputController.submitMessage(sessionId, turnId, "Evo", message, "system", MessagePriority.NORMAL, false);
    }

	/**
	 * Check if the engine is waiting for approval.
	 */
	public boolean isWaitingForApproval() {
	    String sessionId = getCurrentSessionName();
	    if (sessionId == null || sessionId.isEmpty()) {
	        return false;
	    }
	    
	    ADarwinEngine engine = DarwinEngineRegistry.get(sessionId);
	    if (engine != null) {
	        return engine.isWaitingForApproval();
	    }
	    return false;
	}
	

	public void submitFeedback(int satisfaction, String comments) {
		if (orchestrator != null) {
			if (orchestrator.getSelfDevSession() != null) {
				if (orchestrator.getSelfDevSession().getIterations().isEmpty()) orchestrator.getSelfDevSession().getIterations().add(OrchestrationFactory.eINSTANCE.createIteration());
				eu.kalafatic.evolution.model.orchestration.Iteration last = orchestrator.getSelfDevSession().getIterations().get(orchestrator.getSelfDevSession().getIterations().size() - 1);
				if (last.getEvaluationResult() == null) last.setEvaluationResult(OrchestrationFactory.eINSTANCE.createEvaluationResult());
				last.getEvaluationResult().setUserSatisfaction(satisfaction); last.setComments(comments);
			}

			boolean isDarwin = currentSession != null ? currentSession.isDarwinMode() : orchestrator.isDarwinMode();
			boolean isSelfDev = currentSession != null ? currentSession.isSelfIterativeMode() : (orchestrator.getAiChat() != null && orchestrator.getAiChat().getPromptInstructions() != null && orchestrator.getAiChat().getPromptInstructions().isSelfIterativeMode());
			String category = (isSelfDev || isDarwin) ? "coding" : "chat";

			// Centralized Feedback Persistence
			eu.kalafatic.evolution.controller.services.FeedbackService.getInstance().recordFeedback(orchestrator, category, satisfaction);

			eu.kalafatic.evolution.controller.manager.NeuronService.getInstance().train(orchestrator, comments, category, satisfaction);
			editor.setDirty(true); 
			updateModeDisplay();
			scheduleRefresh();
			MessageBox mb = new MessageBox(getShell(), SWT.ICON_INFORMATION | SWT.OK); mb.setText("Thank You"); mb.setMessage("Your feedback has been recorded and will be used to improve the AI."); mb.open();
		}
	}

	public void provideApproval(boolean approved) {
		provideApproval(getCurrentSessionName(), approved);
	}

	public void provideApproval(String sessionId, boolean approved) {
		if (sessionId.equals(getCurrentSessionName())) {
			if (approved) {
				chatGroup.markLastWaitingAsApproved();
				instructionsGroup.resetBackground();
			}
			outputController.submitMessage(sessionId, currentTurnId != null ? currentTurnId : sessionId, "You", approved ? "Approved" : "Rejected", "user", MessagePriority.NORMAL, false);
		}

		String taskId = sessionId != null ? sessionId : orchestrator.getId();
		OrchestratorServiceImpl.getInstance().provideApproval(taskId, approved);

		if (sessionId.equals(getCurrentSessionName())) {
			updateModeDisplay();
			scheduleRefresh();

			if (isWaitingForModel && approved && hasValidModel()) {
				Display.getDefault().asyncExec(() -> {
					try {
						handleSend();
					} catch (IOException e) {
						e.printStackTrace();
					}
				});
			}
		}
	}

	public void handleReview() {
		editor.showApprovalPage();
	}

	public void handleClarify() {
		instructionsGroup.focusAndHighlight(colorLightOrange, null);
		chatGroup.focusWaitingMessage();
		expandFeedbackSection();
	}

	public void expandFeedbackSection() {
		if (feedbackGroup != null && !feedbackGroup.getGroup().isDisposed()) {
			org.eclipse.ui.forms.widgets.Section section = (org.eclipse.ui.forms.widgets.Section) feedbackGroup.getGroup().getParent();
			if (!section.isExpanded()) {
				section.setExpanded(true);
				updateScrolledContent();
			}
		}
	}

	public void handleQuote(String text) {
		if (text == null || text.isEmpty()) return;
		String current = instructionsGroup.getRequest();
		String quote = "> " + text.replace("\n", "\n> ") + "\n\n";
		instructionsGroup.setRequest(current + (current.isEmpty() ? "" : "\n\n") + quote);
		instructionsGroup.focusAndHighlight(colorWhite, null);
		instructionsGroup.setCaretToEnd();
	}

	private IFile findIFile(File file, String origPath) {
		if (file == null) return null;
		IFile iFile = ResourcesPlugin.getWorkspace().getRoot().getFileForLocation(new Path(file.getAbsolutePath()));
		if (iFile == null) {
			try {
				IFile[] workspaceFiles = ResourcesPlugin.getWorkspace().getRoot().findFilesForLocationURI(file.toURI());
				if (workspaceFiles != null && workspaceFiles.length > 0) {
					iFile = workspaceFiles[0];
				}
			} catch (Exception e) {
				// Ignore
			}
		}
		if (iFile == null) {
			// Find relative to any project in the workspace
			String rel = null;
			File projectRoot = getProjectRoot();
			if (projectRoot != null) {
				try {
					String canonicalFile = file.getCanonicalPath().replace('\\', '/');
					String canonicalRoot = projectRoot.getCanonicalPath().replace('\\', '/');
					if (canonicalFile.startsWith(canonicalRoot)) {
						rel = canonicalFile.substring(canonicalRoot.length());
						if (rel.startsWith("/")) rel = rel.substring(1);
					}
				} catch (Exception e) {
					// Fallback
				}
			}
			if (rel == null && origPath != null) {
				int srcIndex = origPath.replace('\\', '/').indexOf("/src/");
				if (srcIndex != -1) {
					rel = origPath.substring(srcIndex + 1);
				} else {
					rel = origPath;
				}
			}
			if (rel != null) {
				if (rel.startsWith("/")) rel = rel.substring(1);
				for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
					IFile candidate = project.getFile(new Path(rel));
					if (candidate.exists()) {
						iFile = candidate;
						break;
					}
				}
			}
		}
		return iFile;
	}

	public void handleOpenDiff(String path) {
		if (path == null || path.isEmpty()) return;

		String origPath = path;

		if (path.startsWith("file://") && !path.startsWith("file:///")) {
			path = path.replaceFirst("file://", "file:///");
		}

		if (path.startsWith("file:")) {
			try {
				path = new java.net.URI(path).getPath();
			} catch (Exception e) {
				path = path.replaceFirst("^file:/+", "");
			}
		}

		if (path.startsWith("/") && path.length() > 2 && path.charAt(2) == ':') {
			path = path.substring(1);
		}

		// Strip status prefix if present (e.g. "M src/File.java" -> "src/File.java")
		if (path.length() > 2 && (path.startsWith("M ") || path.startsWith("A ") || path.startsWith("D "))) {
		    path = path.substring(2);
		}

		File projectRoot = getProjectRoot();
		File file = new File(path);
		if (!file.isAbsolute()) {
			file = new File(projectRoot, path);
		}

		// Ensure workspace is in sync before looking for the file
		try {
			ResourcesPlugin.getWorkspace().getRoot().refreshLocal(org.eclipse.core.resources.IResource.DEPTH_INFINITE, null);
		} catch (org.eclipse.core.runtime.CoreException e1) {
			// Ignore
		}

		if (file.exists()) {
			IFile iFile = findIFile(file, origPath);
			if (iFile != null) {
				final String finalPath = path;
				final IFile finalIFile = iFile;
				Display.getDefault().asyncExec(() -> {
					if (isDisposed()) return;
					editor.refreshNavigator(finalIFile);

					// Open the actual file editor
					try {
						IDE.openEditor(editor.getSite().getPage(), finalIFile);
					} catch (Exception e) {
						// Fallback if editor cannot be opened
					}

					editor.showComparePage(finalIFile);
					chatGroup.selectFile(finalPath);
				});
			}
		}
	}

	public void handleOpenMediatedEditor(String path) {
		if (path == null || path.isEmpty()) return;

		String origPath = path;

		if (path.startsWith("file://") && !path.startsWith("file:///")) {
			path = path.replaceFirst("file://", "file:///");
		}

		if (path.startsWith("file:")) {
			try {
				path = new java.net.URI(path).getPath();
			} catch (Exception e) {
				path = path.replaceFirst("^file:/+", "");
			}
		}

		if (path.startsWith("/") && path.length() > 2 && path.charAt(2) == ':') {
			path = path.substring(1);
		}

		File projectRoot = getProjectRoot();
		File file = new File(path);
		if (!file.isAbsolute()) {
			file = new File(projectRoot, path);
		}

		if (file.exists()) {
			IFile iFile = findIFile(file, origPath);
			if (iFile != null) {
				final IFile finalIFile = iFile;
				Display.getDefault().asyncExec(() -> {
					if (isDisposed()) return;
					try {
						editor.refreshNavigator(finalIFile);
						IDE.openEditor(editor.getSite().getPage(), finalIFile, eu.kalafatic.evolution.view.editors.MediatedEditor.ID);
					} catch (Exception e) {
						e.printStackTrace();
					}
				});
			}
		}
	}

	public void handleOpenAllFiles(String pathsCsv) {
		if (pathsCsv == null || pathsCsv.isEmpty()) return;
		String[] paths = pathsCsv.split(",");
		List<IFile> files = new ArrayList<>();
		File projectRoot = getProjectRoot();

		for (String path : paths) {
			String origPath = path;
			if (path.startsWith("file://") && !path.startsWith("file:///")) {
				path = path.replaceFirst("file://", "file:///");
			}

			if (path.startsWith("file:")) {
				try {
					path = new java.net.URI(path).getPath();
				} catch (Exception e) {
					path = path.replaceFirst("^file:/+", "");
				}
			}

			if (path.startsWith("/") && path.length() > 2 && path.charAt(2) == ':') {
				path = path.substring(1);
			}

			File file = new File(path);
			if (!file.isAbsolute()) {
				file = new File(projectRoot, path);
			}

			if (file.exists()) {
				IFile iFile = findIFile(file, origPath);
				if (iFile != null) files.add(iFile);
			}
		}

		if (!files.isEmpty()) {
			Display.getDefault().asyncExec(() -> {
				try {
					IDE.openEditor(editor.getSite().getPage(),
						new eu.kalafatic.evolution.view.editors.FileCollectionEditorInput(files, "Collection of " + files.size() + " files"),
						eu.kalafatic.evolution.view.editors.FileCollectionEditor.ID);
				} catch (Exception e) {
					e.printStackTrace();
				}
			});
		}
	}

	public void handleSimpleSolution() throws IOException {
		String sid = getCurrentSessionName();
		RuntimeProjection projection = ProjectionService.getInstance().getProjection(sid);
		if (projection.isRunning() && projection.isWaitingForUser()) {
			provideInput(sid, "Execute the simplest working solution.");
		} else {
			handleExecuteProposal("Execute the simplest working solution.");
		}
	}

	public void handleForceSolution() throws IOException {
		String sid = getCurrentSessionName();
		RuntimeProjection projection = ProjectionService.getInstance().getProjection(sid);
		if (projection.isRunning() && projection.isWaitingForUser()) {
			provideInput(sid, "Force Solution");
		} else {
			handleExecuteProposal("Force Solution");
		}
	}

	public void handleEditDarwinVariant(int index, String variantId, String text) {
		this.editingMessageIndex = index;
		this.editingVariantId = variantId;
		instructionsGroup.setRequest(text);
		instructionsGroup.focusAndHighlight(colorLightOrange, null);
		instructionsGroup.setCaretToEnd();
	}

	public void handleExecuteProposal(String request) throws IOException {
		instructionsGroup.setRequest(request);
		handleSend();
	}

	public void updateConfiguration(java.util.Map<String, Object> settings) {
		OrchestratorServiceImpl.getInstance().updateConfiguration(getCurrentSessionName(), settings);
		if (isWaitingForModel && hasValidModel()) {
			Display.getDefault().asyncExec(() -> {
				try {
					handleSend();
				} catch (IOException e) {
					e.printStackTrace();
				}
			});
		}
	}

	public void handleFeedbackLevelChange(FeedbackLevel level) {
		if (orchestrator != null) {
			List<eu.kalafatic.evolution.model.orchestration.Task> tasks = orchestrator.getTasks();
			if (!tasks.isEmpty()) {
				tasks.get(0).setFeedbackLevel(level);
			}
			chatGroup.setFeedbackLevel(level);
			editor.setDirty(true);
			scheduleRefresh();
		}
	}

	private String getSessionId(eu.kalafatic.evolution.model.orchestration.Task task) {
		if (task == null) return "Default";
		if (task.eContainer() instanceof eu.kalafatic.evolution.model.orchestration.Task) {
			return getSessionId((eu.kalafatic.evolution.model.orchestration.Task) task.eContainer());
		}
		return task.getId() != null ? task.getId() : "Default";
	}

	public void runTask(Task task) throws IOException {
		if (task == null) return;

		// 1. Switch to thread or create one
		String sessionId = getSessionId(task);
		boolean exists = orchestrator.getAiChat().getSessions().stream()
				.anyMatch(t -> t.getId().equals(sessionId));
		if (!exists) {
			ChatSession newSession = OrchestrationFactory.eINSTANCE.createChatSession();
			newSession.setId(sessionId);
			// Every chat session carries the globally unique EVO identity immediately;
			// without it, consumers fall back to the chat id and leak it into the
			// UUID-based Forge namespace.
			newSession.setGlobalSessionId(assignGlobalSessionId());
			newSession.setAutoApprove(true);
			orchestrator.getAiChat().getSessions().add(newSession);
		}
		switchSession(sessionId);
		updateSessionCombo();

		// 2. Set instructions
		String prompt = task.getPrompt();
		if (prompt == null || prompt.isEmpty()) prompt = task.getDescription();
		if (prompt == null || prompt.isEmpty()) prompt = task.getName();
		instructionsGroup.setRequest(prompt);

		// 3. Set mode
		instructionsGroup.setIterative(task.isIterativeMode());
		instructionsGroup.setSelfIterative(task.isSelfIterativeMode());
		instructionsGroup.setDarwin(task.isDarwinMode());
		instructionsGroup.setGitAutomation(task.isGitAutomation());
		instructionsGroup.setMaxIterations(task.getMaxIterations());
		instructionsGroup.setAutoApprove(!task.isApprovalRequired());

		if ("SELF_DEV_MODE".equals(task.getType())) {
			instructionsGroup.setSelfIterative(true);
		} else if ("DARWIN_MODE".equals(task.getType())) {
			instructionsGroup.setDarwin(true);
		} else if ("DREAM_MODE".equals(task.getType())) {
			instructionsGroup.setDarwin(true);
			instructionsGroup.setDream(true);
		} else if ("MEDIATED_MODE".equals(task.getType())) {
			instructionsGroup.setIterative(true);
			instructionsGroup.setDarwin(true);
		} else if ("INTENT_MODE".equals(task.getType())) {
			instructionsGroup.setDarwin(true);
		} else if ("ASSISTED_CODING".equals(task.getType())) {
			instructionsGroup.setIterative(true);
		}
		instructionsGroup.updateModel();

		// 4. Send
		handleSend();
	}

	public void provideInput(String input) {
		provideInput(getCurrentSessionName(), input);
	}

	public void provideInput(String sessionId, String input) {
		if (sessionId.equals(getCurrentSessionName())) {
			if (assistAdapter != null) assistAdapter.closeProposalPopup();
			instructionsGroup.resetBackground();
			clearWaitingMessages();
			outputController.submitMessage(sessionId, currentTurnId != null ? currentTurnId : sessionId, "You", input, "user", MessagePriority.NORMAL, false);
		}

		String taskId = sessionId != null ? sessionId : orchestrator.getId();
		OrchestratorServiceImpl.getInstance().provideInput(taskId, input);

		if (sessionId.equals(getCurrentSessionName())) {
			updateModeDisplay();
			scheduleRefresh();
		}
	}

	private void clearWaitingMessages() {
		if (currentSession != null) {
			currentSession.getMessages().forEach(m -> {
				String agentType = m.getAgentType();
				if (agentType != null && agentType.contains("waiting")) {
					m.setAgentType(agentType.replace("waiting", "response").trim());
				}
			});
			chatGroup.scheduleRefresh();
		}
	}

	private void processLogEntry(String log) {
		processLogEntry(log, getCurrentSessionName());
	}

	public void handleLegacyLog(String sessionId, String log, Color color, int style) {
		processLogEntry(log, sessionId);
	}

	private void processLogEntry(String log, String sessionId) {
		if (log == null || log.isEmpty()) return;
		
		String trimmedText = log.trim();

		// Robust cleaning of contamination from standard Java/Evolution logs
		trimmedText = trimmedText.replaceAll("^[A-Z][a-z]{2} \\d{2}, \\d{4} \\d{1,2}:\\d{2}:\\d{2} [AP]M .*$", "") // Date markers
				.replaceAll("^INFO: ", "")
				.replaceAll("^WARNING: ", "")
				.replaceAll("^SEVERE: ", "")
				.trim();

		// Strip leading [Default], [KERNEL], etc. repeated tags that contaminate the sender detection
		while (trimmedText.startsWith("[") && trimmedText.contains("]")) {
			int end = trimmedText.indexOf("]");
			String tag = trimmedText.substring(1, end);
			if (tag.equals("Default") || tag.equals("KERNEL") || tag.equals("CONTEXT") || tag.equals("MEMORY") || tag.equals("PIPELINE") || tag.equals("LOOP")) {
				trimmedText = trimmedText.substring(end + 1).trim();
			} else {
				break;
			}
		}

		if (trimmedText.isEmpty()) return;

        String sender = "Evo";
        String content = trimmedText;
        String agentType = "ai";
        MessagePriority priority = MessagePriority.PROGRESS;

        java.util.regex.Pattern logPattern = java.util.regex.Pattern.compile("^([A-Z][A-Z0-9-]*)(?:\\s+\\[(.*?)\\])?(?:\\s+\\(\\d{2}:\\d{2}:\\d{2}\\))?:\\s*([\\s\\S]*)$", java.util.regex.Pattern.CASE_INSENSITIVE);
        java.util.regex.Matcher matcher = logPattern.matcher(trimmedText);

        if (matcher.find()) {
            sender = matcher.group(1);
            String extra = matcher.group(2);
            content = matcher.group(3);

            String senderUpper = sender.toUpperCase();
            if (senderUpper.startsWith("USER")) agentType = "user";
            else if (senderUpper.startsWith("EVO")) agentType = "ai";
            else if (senderUpper.startsWith("TOOL")) agentType = "tool";
            else if (senderUpper.startsWith("LLMROUTER")) agentType = "orchestrator";

            String agentSource = (sender + (extra != null ? "-" + extra : "")).toLowerCase();
            if (agentSource.contains("planner")) agentType = "planner";
            else if (agentSource.contains("architect")) agentType = "architect";
            else if (agentSource.contains("javadev")) agentType = "javadev";
            else if (agentSource.contains("tester")) agentType = "tester";
            else if (agentSource.contains("reviewer")) agentType = "reviewer";
            else if (agentSource.contains("analytic") || agentSource.contains("analysis")) agentType = "analytic";
            else if (agentSource.contains("general")) agentType = "general";
            else if (agentSource.contains("terminal")) agentType = "terminal";
            else if (agentSource.contains("file")) agentType = "file";
            else if (agentSource.contains("maven")) agentType = "maven";
            else if (agentSource.contains("git")) agentType = "git";
            else if (agentSource.contains("structure")) agentType = "structure";
            else if (agentSource.contains("websearch")) agentType = "websearch";
            else if (agentSource.contains("quality")) agentType = "quality";
            else if (agentSource.contains("orchestrator")) agentType = "orchestrator";
            else if (agentSource.contains("darwinengine")) agentType = "darwin";

            if (agentSource.contains("thinking") || (content != null && content.contains("<think>"))) {
                agentType = "thinking";
            } else if (agentSource.contains("response") && !agentType.equals("darwin")) {
		agentType = "response";
		priority = MessagePriority.NORMAL;
            }
        } else if (trimmedText.startsWith("Final Response: ")) {
            String modelName = null;
            try {
                SessionContainer session = SessionManager.getInstance().getSession(sessionId);
                TaskContext context = (session instanceof SessionContext) ? ((SessionContext)session).getTaskContext() : null;
                if (context != null && context.getOrchestrator() != null && context.getOrchestrator().getOllama() != null) {
                    modelName = context.getOrchestrator().getOllama().getModel();
                }
            } catch (Exception e) {}
            if (modelName == null && this.orchestrator != null && this.orchestrator.getOllama() != null) {
                modelName = this.orchestrator.getOllama().getModel();
            }
            if (modelName != null && !modelName.isEmpty()) {
                sender = "Final Response (" + modelName + ")";
            } else {
                sender = "Final Response";
            }
            content = trimmedText.substring(16);
            agentType = "final-response";
            priority = MessagePriority.FINAL;
        } else if (trimmedText.startsWith("Error: ")) {
            sender = "Error";
            content = trimmedText.substring(7);
            agentType = "error";
            priority = MessagePriority.FINAL;
        } else if (trimmedText.startsWith("Result Summary: ")) {
            sender = "Result Summary";
            content = trimmedText.substring(16);
            agentType = "result-summary";
            priority = MessagePriority.FINAL;
        }

        if (content.contains("[DARWIN_BRANCHES]")) {
            agentType = "darwin-branches waiting";
            // NOTE: We no longer strip [DARWIN_BRANCHES] here because renderer.js needs it to accurately
            // separate descriptive text from the JSON data payload.
            priority = MessagePriority.USER_ACTION_REQUIRED;
        }

        java.util.regex.Pattern approvedPattern = java.util.regex.Pattern.compile("\\[(APPROVED|REJECTED|KEPT):([^]]+)\\]");
        java.util.regex.Matcher approvedMatcher = approvedPattern.matcher(content);
        if (approvedMatcher.find()) {
            String status = approvedMatcher.group(1).toLowerCase();
            String variantId = approvedMatcher.group(2);
            if (!agentType.contains(status)) {
                agentType = agentType.replace("waiting", "").trim();
                if (agentType.isEmpty()) agentType = "ai";
                agentType += " " + status + ":" + variantId;
            }
            content = content.replace(approvedMatcher.group(0), "").trim();

            // If this was a darwin-branches message that is now resolved,
            // we strip the JSON to keep the history clean, as the UI already rendered the selection.
            if (agentType.contains("darwin-branches")) {
                 content = content.replaceAll("\\[[\\s\\S]*\\]", "").trim();
                 if (content.isEmpty()) content = "Variant " + variantId + " " + status + ".";
            }

            priority = MessagePriority.NORMAL;
        }

        boolean needsApproval = (content.toLowerCase().contains("waiting for user") ||
                content.toLowerCase().contains("guidance?") ||
                content.toLowerCase().contains("clarify") ||
                content.toLowerCase().contains("clarification") ||
                content.contains("[PROPOSAL:") ||
                content.toLowerCase().contains("ambiguous") ||
                content.toLowerCase().contains("approve") ||
                content.toLowerCase().contains("approval") ||
                content.toLowerCase().contains("proceed?")) &&
                !content.contains("AUTO_INFER") &&
                !content.contains("BRANCH_PARALLEL") &&
                !content.contains("Interpretation State: CLEAR");

        if (needsApproval && !agentType.contains("user")) {
		if (!agentType.contains("waiting")) agentType += " waiting";
            priority = MessagePriority.USER_ACTION_REQUIRED;
        }

        // Clean up technical markers for human-readability
        content = content.replaceAll("\\[KERNEL\\]", "")
                        .replaceAll("\\[STRATEGY\\]", "")
                        .replaceAll("\\[ANALYSIS\\]", "")
                        .replaceAll("\\[DIAGNOSIS\\]", "")
                        .replaceAll("\\[SUPERVISOR\\]", "")
                        .replaceAll("\\[EVO\\]", "")
                        .replaceAll("\\[DARWIN\\]", "")
                        .replaceAll("\\[DARWINENGINE\\]", "")
                        .replaceAll("\\[THINKING\\]", "")
                        .replaceAll("\\[ORCHESTRATOR\\]", "")
                        .trim();

        outputController.submitMessage(sessionId, currentTurnId != null ? currentTurnId : sessionId, sender, content, agentType, priority, priority == MessagePriority.FINAL);
	}

	public String getCurrentSessionName() { return currentSession != null ? currentSession.getId() : "Default"; }

	/**
	 * The authoritative global EVO session identity (UUID) of the currently selected
	 * session. This is the single id shared across the EVO family. Falls back to the
	 * human-readable id only for sessions that predate the global-session architecture
	 * and have not yet been backfilled.
	 */
	public String getCurrentSessionId() {
		if (currentSession != null) {
			String global = currentSession.getGlobalSessionId();
			if (global != null && !global.trim().isEmpty()) {
				return global;
			}
			// Cross-page consumers (Forge, Training Monitor, Darwin) require the global
			// EVO UUID. Never expose the human-readable chat id (e.g. the legacy
			// "Default") as a cross-namespace identity: lazily assign the global UUID.
			String assigned = assignGlobalSessionId();
			currentSession.setGlobalSessionId(assigned);
			propagateGlobalSessionId();
			return assigned;
		}
		return null;
	}

	public ChatSession getCurrentSession() { return currentSession; }

	public MultiPageEditor getEditor() { return editor; }

	public FormToolkit getToolkit() { return toolkit; }

	/**
	 * @evo:14:A reason=categorized-assist
	 */
	private String getCategory() {
		if (instructionsGroup != null && instructionsGroup.getGroup() != null && !instructionsGroup.getGroup().isDisposed()) {
			if (instructionsGroup.isSelfIterative() || instructionsGroup.isIterative() || instructionsGroup.isDarwin()) return "coding";
		} else if (currentSession != null) {
			if (currentSession.isSelfIterativeMode() || currentSession.isIterativeMode() || currentSession.isDarwinMode()) return "coding";
		} else if (orchestrator != null) {
			if (orchestrator.isDarwinMode()) return "coding";
		}
		return "chat";
	}

	public void setupContextAssist(StyledText text) {
		// Ensure NeuronService is initialized early
		NeuronService.getInstance();

		if (orchestrator != null && orchestrator.getNeuronAI() == null) {
			orchestrator.setNeuronAI(eu.kalafatic.evolution.model.orchestration.OrchestrationFactory.eINSTANCE.createNeuronAI());
		}

		IContentProposalProvider proposalProvider = (contents, position) -> {
			String prefix = contents.substring(0, position);
			int lastSpace = prefix.lastIndexOf(' '); if (lastSpace != -1) prefix = prefix.substring(lastSpace + 1);
			String finalPrefix = prefix;

			List<String> allProposals = new java.util.ArrayList<>();

			// Magic Commands
			if (contents.startsWith("/")) {
				allProposals.add("/create class ");
				allProposals.add("/create test for ");
				allProposals.add("/fix all warnings");
				allProposals.add("/analyze project structure");
				allProposals.add("/refactor ");
				allProposals.add("/explain ");
				allProposals.add("/apply best practices");
				allProposals.add("/generate javadoc");
				allProposals.add("/optimize imports");
				allProposals.add("/find security vulnerabilities");
				allProposals.add("/help");
			}

			// Neuron Proposals
			String category = getCategory();
			String[] neuronProposals = NeuronService.getInstance().getProposals(orchestrator, finalPrefix, category);
			for (String p : neuronProposals) {
				if (!allProposals.contains(p)) allProposals.add(p);
			}

			IContentProposal[] result = new IContentProposal[allProposals.size()];
			for (int i = 0; i < allProposals.size(); i++) {
				final String proposal = allProposals.get(i);
				result[i] = new IContentProposal() {
					@Override public String getContent() { return proposal; }
					@Override public int getCursorPosition() { return proposal.length(); }
					@Override public String getLabel() { return proposal; }
					@Override public String getDescription() { return null; }
				};
			}
			return result;
		};
		IControlContentAdapter contentAdapter = new IControlContentAdapter() {
			@Override public void setControlContents(org.eclipse.swt.widgets.Control control, String contents, int cursorPosition) {
				StyledText st = (StyledText) control;
				st.setText(contents);
				st.setSelection(cursorPosition);
			}
			@Override public void insertControlContents(org.eclipse.swt.widgets.Control control, String contents, int cursorPosition) {
				StyledText st = (StyledText) control;
				String textContent = st.getText();
				int selectionStart = st.getCaretOffset();
				int wordStart = selectionStart;
				while (wordStart > 0 && !Character.isWhitespace(textContent.charAt(wordStart - 1))) {
					wordStart--;
				}
				st.replaceTextRange(wordStart, selectionStart - wordStart, contents);
				st.setSelection(wordStart + cursorPosition);
				st.setFocus();
			}
			@Override public String getControlContents(org.eclipse.swt.widgets.Control control) { return ((StyledText) control).getText(); }
			@Override public int getCursorPosition(org.eclipse.swt.widgets.Control control) { return ((StyledText) control).getCaretOffset(); }
			@Override public org.eclipse.swt.graphics.Rectangle getInsertionBounds(org.eclipse.swt.widgets.Control control) { return ((StyledText) control).getBounds(); }
			@Override public void setCursorPosition(org.eclipse.swt.widgets.Control control, int index) { ((StyledText) control).setSelection(index); }
		};
		KeyStroke ks = null; try { ks = KeyStroke.getInstance("Ctrl+Space"); } catch (Exception e) {}
		assistAdapter = new ContentProposalAdapter(text, contentAdapter, proposalProvider, ks, null);
		assistAdapter.setProposalAcceptanceStyle(ContentProposalAdapter.PROPOSAL_INSERT);
		assistAdapter.setAutoActivationDelay(100);
		assistAdapter.setAutoActivationCharacters("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ/".toCharArray());
	}


	public void testAiConnectionRemote(int modeIndex, String remoteModel, String token, String apiUrl) {
		new Thread(() -> {
			try {
				Orchestrator tempOrch = OrchestrationFactory.eINSTANCE.createOrchestrator();
				tempOrch.setAiMode(AiMode.get(modeIndex)); tempOrch.setRemoteModel(remoteModel); tempOrch.setOpenAiToken(token);

				// Copy custom providers for resolution during test
				if (orchestrator != null) {
				    tempOrch.getAiProviders().addAll(org.eclipse.emf.ecore.util.EcoreUtil.copyAll(orchestrator.getAiProviders()));
				}

				tempOrch.setAiChat(OrchestrationFactory.eINSTANCE.createAiChat()); tempOrch.getAiChat().setUrl(apiUrl);
				tempOrch.setLlm(OrchestrationFactory.eINSTANCE.createLLM());
				tempOrch.setHybridModel(orchestrator.getHybridModel()); tempOrch.setLocalModel(orchestrator.getLocalModel());
				if (orchestrator.getOllama() != null) {
					tempOrch.setOllama(OrchestrationFactory.eINSTANCE.createOllama());
					tempOrch.getOllama().setUrl(orchestrator.getOllama().getUrl()); tempOrch.getOllama().setModel(orchestrator.getOllama().getModel());
				}
				LlmRouter router = new LlmRouter();
				float temp = orchestrator.getLlm() != null ? orchestrator.getLlm().getTemperature() : 0.7f;
				String proxyUrl = (orchestrator.getAiChat() != null) ? orchestrator.getAiChat().getProxyUrl() : null;
				TaskContext context = new TaskContext(tempOrch, null);
				context.addTokenRequestListener((provider, future) -> Display.getDefault().asyncExec(() -> {
					String newToken = requestToken(provider);
					if (newToken != null) {
					    eu.kalafatic.evolution.controller.security.TokenSecurityService.getInstance().updateToken(orchestrator, provider, newToken);
					    future.complete(newToken);
					} else future.completeExceptionally(new Exception("Token request cancelled by user."));
				}));
				String response = router.testConnection(tempOrch, temp, proxyUrl, context);
				Display.getDefault().asyncExec(() -> {
					if (isDisposed()) return;
					orchestrator.setAiMode(AiMode.get(modeIndex)); orchestrator.setRemoteModel(remoteModel); orchestrator.setOpenAiToken(token);
					if (orchestrator.getAiChat() == null) orchestrator.setAiChat(OrchestrationFactory.eINSTANCE.createAiChat());
					orchestrator.getAiChat().setUrl(apiUrl);
					if (orchestrator.getLlm() == null) orchestrator.setLlm(OrchestrationFactory.eINSTANCE.createLLM());
					editor.setDirty(true); updateModeDisplay(); updateStatusInfo();
					saveLastUsedSettings();
					MessageBox mb = new MessageBox(getShell(), SWT.ICON_INFORMATION | SWT.OK); mb.setText("AI Connection Success"); mb.setMessage("Connected to AI provider successfully and settings saved.\nResponse: " + response); mb.open();
				});
			} catch (Exception ex) {
				Display.getDefault().asyncExec(() -> { if (isDisposed()) return; MessageBox mb = new MessageBox(getShell(), SWT.ICON_ERROR | SWT.OK); mb.setText("AI Connection Failed"); mb.setMessage("Error connecting to AI provider (settings NOT saved): " + ex.getMessage()); mb.open(); });
			}
		}).start();
	}

	private String loadPromptFile(String fileName) {
		try {
			Bundle bundle = FrameworkUtil.getBundle(AiCommanderPage.class);
			if (bundle != null) {
				URL url = bundle.getEntry("prompts/" + fileName);
				if (url != null) {
					try (InputStream in = url.openStream()) {
						return new String(in.readAllBytes(), StandardCharsets.UTF_8);
					}
				}
			}
		} catch (Exception e) {
			// Fallback to local files
		}
		// Fallback to filesystem if not in OSGi environment (e.g. tests)
		try {
			java.nio.file.Path localPath = java.nio.file.Path.of("prompts", fileName);
			if (Files.exists(localPath)) {
				return Files.readString(localPath, StandardCharsets.UTF_8);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		// Another fallback, try inside current bundle directory or root project folders
		try {
			java.nio.file.Path viewPath = java.nio.file.Path.of("eu.kalafatic.evolution.view", "prompts", fileName);
			if (Files.exists(viewPath)) {
				return Files.readString(viewPath, StandardCharsets.UTF_8);
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return "";
	}
}
