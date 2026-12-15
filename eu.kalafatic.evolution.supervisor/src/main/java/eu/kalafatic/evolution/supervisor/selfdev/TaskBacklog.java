package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
import eu.kalafatic.evolution.supervisor.TaskStatus;

/**
 * Durable, deduplicated, evidence-linked development backlog.
 *
 * <p>Persisted as {@code backlog.json}. A task is identified by its normalized
 * evidence fingerprint, so repeated observations of the same problem merge
 * instead of creating duplicates. A completed task whose evidence is still
 * present is not recreated on every observation cycle (that would loop); it is
 * only reopened after the evidence has been observed absent once and then
 * reappears. A rejected task is not selected again until new evidence arrives.</p>
 */
public final class TaskBacklog {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FILE_NAME = "backlog.json";

    private final File file;
    private final File sessionDir;
    private final List<DevelopmentTask> tasks = new ArrayList<>();
    private final Object lock = new Object();
    private int sequence;

    private TaskBacklog(File sessionDir) {
        this.sessionDir = sessionDir;
        this.file = sessionDir == null ? null : new File(sessionDir, FILE_NAME);
    }

    public static TaskBacklog load(File sessionDir) {
        TaskBacklog backlog = new TaskBacklog(sessionDir);
        backlog.read();
        return backlog;
    }

    public File getFile() {
        return file;
    }

    // ------------------------------------------------------------------
    // Persistence
    // ------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Document {
        public int version = 1;
        public int sequence;
        public String updatedAt;
        public List<DevelopmentTask> tasks = new ArrayList<>();
    }

    private void read() {
        synchronized (lock) {
            if (file == null || !file.exists()) {
                return;
            }
            try {
                Document document = MAPPER.readValue(file, Document.class);
                tasks.clear();
                if (document != null && document.tasks != null) {
                    tasks.addAll(document.tasks);
                }
                sequence = Math.max(document == null ? 0 : document.sequence, tasks.size());
            } catch (Exception e) {
                System.err.println("[SELF-DEV][BACKLOG] Failed to load backlog: " + e.getMessage());
            }
        }
    }

    public void save() {
        synchronized (lock) {
            try {
                persist();
            } catch (IOException e) {
                throw new IllegalStateException("Could not persist the development backlog: "
                        + e.getMessage(), e);
            }
        }
    }

    public void saveQuietly() {
        synchronized (lock) {
            try {
                persist();
            } catch (IOException e) {
                System.err.println("[SELF-DEV][BACKLOG] Failed to persist backlog: " + e.getMessage());
            }
        }
    }

    private void persist() throws IOException {
        if (sessionDir == null) {
            throw new IOException("Session directory is required to persist the backlog");
        }
        Files.createDirectories(sessionDir.toPath());
        Document document = new Document();
        document.sequence = sequence;
        document.updatedAt = Instant.now().toString();
        document.tasks = new ArrayList<>(tasks);
        Path target = file.toPath();
        Path temp = new File(sessionDir, FILE_NAME + ".tmp").toPath();
        Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(document),
                StandardCharsets.UTF_8);
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ------------------------------------------------------------------
    // Queries
    // ------------------------------------------------------------------

    public List<DevelopmentTask> tasks() {
        synchronized (lock) {
            return new ArrayList<>(tasks);
        }
    }

    public DevelopmentTask find(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        synchronized (lock) {
            for (DevelopmentTask task : tasks) {
                if (taskId.equals(task.getId())) {
                    return task;
                }
            }
            return null;
        }
    }

    public DevelopmentTask findByFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) {
            return null;
        }
        synchronized (lock) {
            for (DevelopmentTask task : tasks) {
                if (fingerprint.equals(task.getFingerprint())) {
                    return task;
                }
            }
            return null;
        }
    }

    public Set<String> completedTaskIds() {
        synchronized (lock) {
            Set<String> completed = new LinkedHashSet<>();
            for (DevelopmentTask task : tasks) {
                if (task.getStatus() == TaskStatus.COMPLETED && task.getId() != null) {
                    completed.add(task.getId());
                }
            }
            return completed;
        }
    }

    public Map<String, Integer> countsByStatus() {
        synchronized (lock) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            for (DevelopmentTask task : tasks) {
                String key = task.getStatus() == null ? "UNKNOWN" : task.getStatus().name();
                counts.merge(key, 1, Integer::sum);
            }
            return counts;
        }
    }

    public int size() {
        synchronized (lock) {
            return tasks.size();
        }
    }

    /** Tasks that depend on the given task (the inverse "blocks" relation). */
    public List<DevelopmentTask> blockedBy(String taskId) {
        List<DevelopmentTask> result = new ArrayList<>();
        if (taskId == null) {
            return result;
        }
        synchronized (lock) {
            for (DevelopmentTask task : tasks) {
                if (task.getDependencies() != null && task.getDependencies().contains(taskId)) {
                    result.add(task);
                }
            }
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Merge / observation
    // ------------------------------------------------------------------

    public enum MergeOutcome {
        CREATED,
        MERGED,
        REOPENED,
        SUPPRESSED_COMPLETED,
        SUPPRESSED_REJECTED
    }

    public record MergeResult(DevelopmentTask task, MergeOutcome outcome) {
    }

    /**
     * Inserts or updates one candidate. The candidate must carry a fingerprint
     * (the mapper derives one when needed).
     */
    public MergeResult merge(DevelopmentTask candidate) {
        if (candidate == null) {
            throw new IllegalArgumentException("candidate is required");
        }
        synchronized (lock) {
            String fingerprint = candidate.getFingerprint();
            if (fingerprint == null || fingerprint.isBlank()) {
                fingerprint = "TASK|" + candidate.categoryOrFallback().name() + "|"
                        + digest(normalize(candidate.effectiveDescription()));
                candidate.setFingerprint(fingerprint);
            }
            DevelopmentTask existing = findLocked(fingerprint);
            if (existing == null) {
                prepareNew(candidate);
                tasks.add(candidate);
                return new MergeResult(candidate, MergeOutcome.CREATED);
            }
            return mergeInto(existing, candidate);
        }
    }

    public List<MergeResult> mergeAll(Collection<DevelopmentTask> candidates) {
        List<MergeResult> results = new ArrayList<>();
        if (candidates == null) {
            return results;
        }
        for (DevelopmentTask candidate : candidates) {
            if (candidate != null) {
                results.add(merge(candidate));
            }
        }
        return results;
    }

    private MergeResult mergeInto(DevelopmentTask existing, DevelopmentTask candidate) {
        TaskStatus status = existing.getStatus();
        if (status == TaskStatus.CREATED) {
            status = TaskStatus.PROPOSED;
            existing.setStatus(status);
        }
        String candidateSignature = signatureOf(candidate);
        boolean absenceConfirmed = Boolean.TRUE.equals(existing.getMetadata().get("absenceConfirmed"));

        if (status == TaskStatus.COMPLETED || status == TaskStatus.SUPERSEDED
                || status == TaskStatus.DUPLICATE || status == TaskStatus.CANCELLED) {
            if (absenceConfirmed) {
                // The problem disappeared and has now been observed again: regression.
                reopen(existing, candidate);
                existing.setLastAttemptOutcome("REOPENED");
                return new MergeResult(existing, MergeOutcome.REOPENED);
            }
            existing.getMetadata().put("lastSeenAt", Instant.now().toString());
            existing.touch();
            return new MergeResult(existing, MergeOutcome.SUPPRESSED_COMPLETED);
        }

        if (status == TaskStatus.REJECTED) {
            String lastHash = existing.getLastAttemptEvidenceHash();
            boolean newEvidence = absenceConfirmed
                    || (lastHash != null && !lastHash.isBlank() && !lastHash.equals(candidateSignature));
            if (!newEvidence) {
                existing.getMetadata().put("lastSeenAt", Instant.now().toString());
                existing.touch();
                return new MergeResult(existing, MergeOutcome.SUPPRESSED_REJECTED);
            }
            reopen(existing, candidate);
            existing.getMetadata().put("absenceConfirmed", false);
            existing.setLastAttemptOutcome("REOPENED_WITH_NEW_EVIDENCE");
            return new MergeResult(existing, MergeOutcome.REOPENED);
        }

        mergeDetails(existing, candidate);
        existing.setStatus(status);
        existing.touch();
        return new MergeResult(existing, MergeOutcome.MERGED);
    }

    private void reopen(DevelopmentTask existing, DevelopmentTask candidate) {
        mergeDetails(existing, candidate);
        existing.setStatus(TaskStatus.PROPOSED);
        existing.setBlockedReason(null);
        existing.setPlanningAttempts(0);
        existing.getMetadata().put("absenceConfirmed", false);
        existing.getMetadata().put("reopenedAt", Instant.now().toString());
        existing.touch();
    }

    private void mergeDetails(DevelopmentTask existing, DevelopmentTask candidate) {
        existing.setEvidenceIds(union(existing.getEvidenceIds(), candidate.getEvidenceIds()));
        existing.setComponents(union(existing.getComponents(), candidate.getComponents()));
        existing.setRisks(union(existing.getRisks(), candidate.getRisks()));
        existing.setRelated(union(existing.getRelated(), candidate.getRelated()));
        existing.setScope(union(existing.getScope(), candidate.getScope()));
        if (candidate.getDescription() != null && !candidate.getDescription().isBlank()) {
            String current = existing.getDescription();
            if (current == null || current.isBlank()
                    || candidate.getDescription().length() > current.length()) {
                existing.setDescription(candidate.getDescription());
            }
        }
        if (candidate.getSeverity() != null) {
            existing.setSeverity(higherSeverity(existing.getSeverity(), candidate.getSeverity()));
        }
        if (candidate.getBenefit() != null && !candidate.getBenefit().isBlank()) {
            existing.setBenefit(candidate.getBenefit());
        }
        if (candidate.getVerificationStrategy() != null
                && !candidate.getVerificationStrategy().isBlank()) {
            existing.setVerificationStrategy(candidate.getVerificationStrategy());
        }
        if (candidate.getAcceptanceSpec() != null && !candidate.getAcceptanceSpec().isEmpty()) {
            existing.getAcceptanceSpec().putAll(candidate.getAcceptanceSpec());
        }
        if (candidate.getMetadata() != null) {
            for (Map.Entry<String, Object> entry : candidate.getMetadata().entrySet()) {
                if (entry.getValue() != null) {
                    existing.getMetadata().put(entry.getKey(), entry.getValue());
                }
            }
        }
        existing.setEvidenceSignature(signatureOf(existing));
        TaskPrioritizer.apply(existing);
    }

    private void prepareNew(DevelopmentTask task) {
        task.touch();
        if (task.getId() == null || task.getId().isBlank()) {
            String hash = digest(task.getFingerprint());
            String id;
            do {
                sequence++;
                id = "task-" + String.format(Locale.ROOT, "%04d", sequence) + "-"
                        + hash.substring(0, 8);
            } while (findLocked(id) != null);
            task.setId(id);
        }
        if (task.getStatus() == null) {
            task.setStatus(TaskStatus.PROPOSED);
        } else if (task.getStatus() == TaskStatus.CREATED) {
            task.setStatus(TaskStatus.PROPOSED);
        }
        if (task.getEvidenceSignature() == null || task.getEvidenceSignature().isBlank()) {
            task.setEvidenceSignature(signatureOf(task));
        }
        if (task.getSeverity() == null || task.getSeverity().isBlank()) {
            task.setSeverity("MEDIUM");
        }
        if (task.getVerificationStrategy() == null || task.getVerificationStrategy().isBlank()) {
            task.setVerificationStrategy(defaultVerification(task.categoryOrFallback()));
        }
        TaskPrioritizer.apply(task);
    }

    private DevelopmentTask findLocked(String key) {
        if (key == null) {
            return null;
        }
        for (DevelopmentTask task : tasks) {
            if (key.equals(task.getId()) || key.equals(task.getFingerprint())) {
                return task;
            }
        }
        return null;
    }

    /**
     * Records which evidence fingerprints were observed in the latest read-only
     * observation pass. Tasks whose evidence has disappeared are marked for
     * later reopen (regression) and open tasks that can no longer be justified
     * are superseded.
     */
    public List<DevelopmentTask> applyObservation(Set<String> observedFingerprints) {
        Set<String> observed = observedFingerprints == null ? Set.of() : observedFingerprints;
        List<DevelopmentTask> changed = new ArrayList<>();
        synchronized (lock) {
            for (DevelopmentTask task : tasks) {
                String fingerprint = task.getFingerprint();
                if (fingerprint == null || fingerprint.isBlank()) {
                    continue;
                }
                if (!Boolean.TRUE.equals(task.getMetadata().get("reobservable"))) {
                    continue;
                }
                boolean present = observed.contains(fingerprint);
                if (present) {
                    if (Boolean.TRUE.equals(task.getMetadata().get("absenceConfirmed"))
                            && task.getStatus() == TaskStatus.PROPOSED) {
                        // Reopened by merge already; keep the flag accurate.
                        task.getMetadata().put("absenceConfirmed", false);
                        changed.add(task);
                    }
                    continue;
                }
                if (task.getStatus() == TaskStatus.COMPLETED
                        || task.getStatus() == TaskStatus.REJECTED) {
                    if (!Boolean.TRUE.equals(task.getMetadata().get("absenceConfirmed"))) {
                        task.getMetadata().put("absenceConfirmed", true);
                        task.getMetadata().put("absentSince", Instant.now().toString());
                        task.touch();
                        changed.add(task);
                    }
                } else if (task.getStatus() == TaskStatus.PROPOSED
                        || task.getStatus() == TaskStatus.APPROVED) {
                    task.setStatus(TaskStatus.SUPERSEDED);
                    task.setBlockedReason("evidence no longer observed");
                    task.getMetadata().put("absenceConfirmed", true);
                    task.touch();
                    changed.add(task);
                }
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // Status transitions
    // ------------------------------------------------------------------

    public boolean markStatus(String taskId, TaskStatus status, String reason) {
        synchronized (lock) {
            DevelopmentTask task = findLocked(taskId);
            if (task == null) {
                return false;
            }
            task.setStatus(status);
            if (reason != null) {
                if (status == TaskStatus.BLOCKED || status == TaskStatus.REJECTED
                        || status == TaskStatus.SUPERSEDED || status == TaskStatus.DEFERRED) {
                    task.setBlockedReason(reason);
                } else {
                    task.setBlockedReason(null);
                }
            }
            task.touch();
            return true;
        }
    }

    public void markSelected(String taskId, String iterationId) {
        synchronized (lock) {
            DevelopmentTask task = findLocked(taskId);
            if (task == null) {
                return;
            }
            task.setStatus(TaskStatus.IN_PROGRESS);
            task.setLastAttemptIterationId(iterationId);
            task.touch();
        }
    }

    public void markAccepted(String taskId, String iterationId) {
        synchronized (lock) {
            DevelopmentTask task = findLocked(taskId);
            if (task == null) {
                return;
            }
            task.setStatus(TaskStatus.COMPLETED);
            task.setLastAttemptOutcome("ACCEPTED");
            task.setLastAttemptIterationId(iterationId);
            task.setBlockedReason(null);
            task.getMetadata().put("absenceConfirmed", false);
            task.touch();
        }
    }

    public void markRejected(String taskId, String iterationId, String reason, String evidenceHash) {
        synchronized (lock) {
            DevelopmentTask task = findLocked(taskId);
            if (task == null) {
                return;
            }
            task.setStatus(TaskStatus.REJECTED);
            task.setFailureReason(reason);
            task.setBlockedReason(reason);
            task.setFailureCount(task.getFailureCount() + 1);
            task.setLastAttemptOutcome("REJECTED");
            task.setLastAttemptIterationId(iterationId);
            if (evidenceHash != null && !evidenceHash.isBlank()) {
                task.setLastAttemptEvidenceHash(evidenceHash);
            }
            task.touch();
        }
    }

    // ------------------------------------------------------------------
    // Eligibility
    // ------------------------------------------------------------------

    public List<DevelopmentTask> eligible(Collection<String> completedTaskIds,
                                          AutonomyStrategy strategy) {
        AutonomyStrategy effective = strategy == null ? new AutonomyStrategy() : strategy;
        Set<String> completed = completedTaskIds == null
                ? Set.of() : new LinkedHashSet<>(completedTaskIds);
        List<DevelopmentTask> eligible = new ArrayList<>();
        synchronized (lock) {
            for (DevelopmentTask task : tasks) {
                if (task.getStatus() != TaskStatus.APPROVED) {
                    continue;
                }
                if (Boolean.TRUE.equals(task.getMetadata().get("requiresEvidence"))
                        && !"USER".equals(String.valueOf(task.getMetadata().get("decisionSource")))) {
                    // Proposal-only work is recorded but not executed until project
                    // evidence appears or the user explicitly approves it.
                    continue;
                }
                DevelopmentCategory category = task.categoryOrFallback();
                if (category == DevelopmentCategory.OPTIMIZATION && !effective.isAllowOptimization()) {
                    continue;
                }
                if (category == DevelopmentCategory.REFACTORING && !effective.isAllowRefactoring()) {
                    continue;
                }
                if (task.getPriority() < effective.getMinimumPriority()) {
                    continue;
                }
                if (task.getFailureCount() >= effective.getMaxTaskAttempts()) {
                    continue;
                }
                if (!dependenciesSatisfied(task, completed)) {
                    continue;
                }
                if (category.requiresMeasurement() && !isMeasured(task)) {
                    continue;
                }
                eligible.add(task);
            }
        }
        eligible.sort(TaskPrioritizer.ORDER);
        return eligible;
    }

    private boolean dependenciesSatisfied(DevelopmentTask task, Set<String> completed) {
        if (task.getDependencies() == null || task.getDependencies().isEmpty()) {
            return true;
        }
        Set<String> known = new LinkedHashSet<>();
        for (DevelopmentTask candidate : tasks) {
            if (candidate.getId() != null) {
                known.add(candidate.getId());
            }
            if (candidate.getFingerprint() != null) {
                known.add(candidate.getFingerprint());
            }
        }
        for (String dependency : task.getDependencies()) {
            if (dependency == null || dependency.isBlank()) {
                continue;
            }
            if (known.contains(dependency) && !completed.contains(dependency)) {
                return false;
            }
        }
        return true;
    }

    public static boolean isMeasured(DevelopmentTask task) {
        if (Boolean.TRUE.equals(task.getMetadata().get("measured"))) {
            return true;
        }
        for (String evidenceId : task.getEvidenceIds()) {
            if (evidenceId != null && evidenceId.startsWith("PERF|")) {
                return true;
            }
        }
        return task.getProposal() != null && task.getProposal().getMeasurementPlan() != null
                && !task.getProposal().getMeasurementPlan().isBlank();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Stable signature of the task's evidence identity. It is deliberately
     * based on evidence fingerprints (not transient evidence IDs) so repeated
     * observation passes do not look like "new evidence".
     */
    public static String signatureOf(DevelopmentTask task) {
        if (task == null) {
            return "";
        }
        return digest(task.getFingerprint() == null ? "" : task.getFingerprint());
    }

    public static String defaultVerification(DevelopmentCategory category) {
        return switch (category) {
            case STABILIZATION -> "Build and tests must pass with no new failures; the observed"
                    + " instability evidence must no longer be present.";
            case CORRECTNESS -> "A regression test must cover the defect and the full test suite"
                    + " must pass with no new failures.";
            case OPTIMIZATION -> "Provide before/after measurements for the same workload;"
                    + " tests must pass; manual acceptance is required.";
            case REFACTORING -> "Behaviour must be preserved; the existing tests must stay green;"
                    + " manual acceptance is required.";
            case IMPROVEMENT -> "The stated capability must be demonstrated and covered by tests.";
        };
    }

    private static List<String> union(List<String> left, List<String> right) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (left != null) {
            result.addAll(left);
        }
        if (right != null) {
            result.addAll(right);
        }
        return new ArrayList<>(result);
    }

    private static String higherSeverity(String left, String right) {
        return severityRank(right) > severityRank(left) ? right : left;
    }

    private static int severityRank(String severity) {
        if (severity == null) {
            return 0;
        }
        return switch (severity.trim().toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 5;
            case "HIGH" -> 4;
            case "MEDIUM" -> 3;
            case "LOW" -> 2;
            case "INFO" -> 1;
            default -> 0;
        };
    }

    private static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.toLowerCase(Locale.ROOT)
                .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "#")
                .replaceAll("\\b\\d+\\b", "#")
                .replaceAll("\\s+", " ")
                .trim();
        return normalized.length() > 200 ? normalized.substring(0, 200) : normalized;
    }

    public static String digest(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(String.valueOf(value).hashCode());
        }
    }
}
