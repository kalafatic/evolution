package eu.kalafatic.evolution.controller.orchestration.develop.agent;

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import eu.kalafatic.evolution.controller.harness.HarnessEvent;
import eu.kalafatic.evolution.controller.harness.HarnessSupervisor;
import eu.kalafatic.evolution.controller.orchestration.develop.DevelopPermissions;
import eu.kalafatic.evolution.controller.orchestration.develop.DevelopResult;
import eu.kalafatic.evolution.controller.orchestration.develop.DevelopSession;
import eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask;
import eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskStatus;
import eu.kalafatic.evolution.controller.orchestration.develop.tools.DevelopTool;
import eu.kalafatic.evolution.controller.orchestration.develop.tools.RunBuildTool;
import eu.kalafatic.evolution.controller.orchestration.develop.tools.RunTestsTool;

/**
 * Autonomous Develop Agent orchestrating the task lifecycle. The implementation (coding)
 * step is delegated to the selected external coding harness via {@link HarnessSupervisor};
 * EVO owns the git lifecycle, workspace association, independent build/test verification,
 * and result assembly — it never implements its own coding agent.
 */
public class DevelopAgent {

    private final RunBuildTool buildTool = new RunBuildTool();
    private final RunTestsTool testsTool = new RunTestsTool();

    public DevelopAgent() {
        this(5);
    }

    public DevelopAgent(int maxDevelopmentIterations) {
        // The external harness owns its own iteration/rework loop; the local iteration
        // budget is retained only for API compatibility with earlier callers.
    }

    public DevelopResult executeTask(DevelopSession session) {
        DevelopTask task = session.getTask();
        DevelopResult result = task.getResult();

        try {
            if (session.isCancelled()) return handleCancellation(session);

            // 1. PREPARING: Repository preparation & branch setup
            task.setStatus(DevelopTaskStatus.PREPARING);
            session.addLog("Preparing workspace repository...");

            File repoDir = session.getRepositoryDir();
            DevelopPermissions perms = task.getPermissions();

            if (perms.canRead() && task.getRepository() != null && !task.getRepository().trim().isEmpty()) {
                session.getGitService().cloneRepository(task.getRepository(), task.getBranch(), repoDir);
            } else {
                session.getGitService().ensureInitialCommit(repoDir);
            }

            String branchName = sanitizeBranchName("develop/" + task.getId() + "-" + task.getTitle());
            session.getGitService().createAndCheckoutBranch(repoDir, branchName);
            session.addLog("Switched to branch: " + branchName);

            if (session.isCancelled()) return handleCancellation(session);

            // 2. CODING: delegate implementation to the selected external coding harness.
            //    EVO does not implement its own coding agent here; the harness owns its
            //    agent loop, tools and internal context. EVO supervises the execution.
            task.setStatus(DevelopTaskStatus.CODING);
            session.addLog("Delegating implementation to the external coding harness...");
            boolean buildPassed = false;
            boolean testsPassed = false;

            HarnessSupervisor.Supervision supervision;
            try {
                supervision = HarnessSupervisor.supervise(
                        repoDir,
                        task.getTitle(),
                        task.getDescription() != null && !task.getDescription().trim().isEmpty()
                                ? task.getDescription() : task.getTitle(),
                        session::addLog,
                        event -> session.addLog("[HARNESS][" + event.type() + "] " + event.message()),
                        session::isCancelled,
                        java.time.Duration.ofMinutes(30));
            } catch (RuntimeException ex) {
                task.setStatus(DevelopTaskStatus.FAILED);
                result.setStatus(DevelopTaskStatus.FAILED);
                result.setError(ex.getMessage());
                session.addLog("Harness delegation failed: " + ex.getMessage());
                return result;
            }
            session.addLog("Harness execution finished (" + supervision.harnessName() + ").");

            if (supervision.result().cancelled()) {
                return handleCancellation(session);
            }
            if (!supervision.result().success()) {
                task.setStatus(DevelopTaskStatus.FAILED);
                result.setStatus(DevelopTaskStatus.FAILED);
                result.setError(supervision.result().errorMessage());
                session.addLog("Harness execution failed: " + supervision.result().errorMessage());
                return result;
            }

            // Harness self-reported build/test completion (informational; EVO re-verifies below).
            buildPassed = supervision.events().stream()
                    .anyMatch(e -> e.type() == HarnessEvent.Type.BUILD_COMPLETED);
            testsPassed = supervision.events().stream()
                    .anyMatch(e -> e.type() == HarnessEvent.Type.TESTS_COMPLETED);

            // 3. EVO independent verification of the harness's changes.
            if (perms.canExecute()) {
                task.setStatus(DevelopTaskStatus.BUILDING);
                session.addLog("EVO verifying harness changes with a build...");
                DevelopTool.ToolResult buildRes = buildTool.execute(session, new DevelopTool.ToolInput(""));
                result.setBuildResult(buildRes.getOutput() + "\n" + buildRes.getError());
                buildPassed = buildRes.isSuccess();
                if (buildPassed) {
                    task.setStatus(DevelopTaskStatus.TESTING);
                    session.addLog("EVO verifying harness changes with tests...");
                    DevelopTool.ToolResult testRes = testsTool.execute(session, new DevelopTool.ToolInput(""));
                    result.setTestResult(testRes.getOutput() + "\n" + testRes.getError());
                    testsPassed = testRes.isSuccess();
                }
            }

            if (session.isCancelled()) return handleCancellation(session);

            // 5. Diff Generation
            task.setDeliveryStage(eu.kalafatic.evolution.controller.orchestration.develop.DeliveryStage.IMPLEMENTATION_COMPLETE);
            session.addLog("Generating change diff...");
            String diff = session.getDiff();
            List<String> changedFiles = session.getChangedFiles();

            result.setDiff(diff);
            result.setChangedFiles(changedFiles);

            if (buildPassed) {
                task.setDeliveryStage(eu.kalafatic.evolution.controller.orchestration.develop.DeliveryStage.BUILD_VERIFIED);
            }
            if (testsPassed) {
                task.setDeliveryStage(eu.kalafatic.evolution.controller.orchestration.develop.DeliveryStage.TESTS_VERIFIED);
            }

            // 6. Committing & Delivery (if authorized and requested)
            if (perms.canWrite() && !changedFiles.isEmpty()) {
                task.setStatus(DevelopTaskStatus.COMMITTING);
                String commitMsg = "develop: " + task.getTitle();
                session.commit(commitMsg);
                task.setDeliveryStage(eu.kalafatic.evolution.controller.orchestration.develop.DeliveryStage.COMMIT_CREATED);
                result.setCommitResult("Committed as branch " + branchName);

                if (perms.canPush()) {
                    try {
                        session.push();
                        task.setDeliveryStage(eu.kalafatic.evolution.controller.orchestration.develop.DeliveryStage.BRANCH_PUSHED);
                        result.setCommitResult(result.getCommitResult() + " (pushed)");

                        // Prepare Pull Request URL
                        String prUrl = session.getGitService().createPullRequest(
                                repoDir, branchName, task.getBranch(), task.getTitle(), task.getDescription(), null);
                        if (prUrl != null && !prUrl.isEmpty()) {
                            result.setPullRequestUrl(prUrl);
                            task.setDeliveryStage(eu.kalafatic.evolution.controller.orchestration.develop.DeliveryStage.PULL_REQUEST_CREATED);
                            session.addLog("Pull request ready: " + prUrl);
                        }
                    } catch (Exception pushEx) {
                        session.addLog("Remote push/PR failed (local commit preserved): " + pushEx.getMessage());
                    }
                }
            } else {
                task.setStatus(DevelopTaskStatus.READY_FOR_REVIEW);
            }

            task.setStatus(DevelopTaskStatus.COMPLETED);
            result.setStatus(DevelopTaskStatus.COMPLETED);
            result.setSummary("Task completed successfully (delegated to external coding harness).");
            session.addLog("Task completed successfully.");

        } catch (Exception ex) {
            task.setStatus(DevelopTaskStatus.FAILED);
            result.setStatus(DevelopTaskStatus.FAILED);
            result.setError(ex.getMessage());
            session.addLog("Task execution failed: " + ex.getMessage());
        }

        return result;
    }

    private DevelopResult handleCancellation(DevelopSession session) {
        DevelopTask task = session.getTask();
        task.setStatus(DevelopTaskStatus.CANCELLED);
        DevelopResult res = task.getResult();
        res.setStatus(DevelopTaskStatus.CANCELLED);
        res.setSummary("Task execution cancelled.");
        session.addLog("Task execution cancelled.");
        return res;
    }

    public void parseAndApplyFiles(File baseDir, String response, DevelopSession session) {
        Pattern pattern = Pattern.compile("```file:([^\\r\\n]+)\\r?\\n([\\s\\S]*?)```");
        Matcher matcher = pattern.matcher(response);
        int filesCount = 0;

        while (matcher.find()) {
            String relativePath = matcher.group(1).trim();
            String content = matcher.group(2);

            if (relativePath.contains("..") || relativePath.startsWith("/") || relativePath.startsWith("\\")) {
                continue; // Guard against directory traversal
            }

            try {
                File targetFile = new File(baseDir, relativePath);
                File parent = targetFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                Files.writeString(targetFile.toPath(), content);
                filesCount++;
                if (session != null) {
                    session.addLog("AI modified file: " + relativePath);
                }
            } catch (Exception ex) {
                if (session != null) {
                    session.addLog("Failed to write AI modification to " + relativePath + ": " + ex.getMessage());
                }
            }
        }
        if (filesCount > 0 && session != null) {
            session.addLog("Successfully applied " + filesCount + " file modification(s) from AI.");
        }
    }

    private String sanitizeBranchName(String raw) {
        if (raw == null) return "develop/task";
        String clean = raw.toLowerCase().replaceAll("[^a-z0-9/_-]", "-").replaceAll("-+", "-");
        if (clean.length() > 50) {
            clean = clean.substring(0, 50);
        }
        return clean.endsWith("-") ? clean.substring(0, clean.length() - 1) : clean;
    }
}
