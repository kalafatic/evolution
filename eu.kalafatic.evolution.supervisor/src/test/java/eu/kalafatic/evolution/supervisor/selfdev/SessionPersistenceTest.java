package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SessionPersistenceTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void sessionMetadataAndStateRoundTrip() throws Exception {
        File dir = tempFolder.newFolder("session-a");
        SelfDevSession session = SelfDevSession.create(dir, "/home/petr/git/evo");
        session.setBaselineCommit("base-1");
        session.setLastAcceptedCommit("accepted-1");
        session.setBranch("master");
        session.setBaselineFailures(List.of("C#t1"));
        session.setLastAcceptedFailures(List.of("C#t1"));
        session.incrementIterationCounter();
        session.incrementAcceptedIterations();
        session.incrementRejectedIterations();
        session.incrementRollbackCount();
        session.setConsecutiveFailures(1);
        session.setState(SessionState.PAUSED.name());
        session.setStateReason("paused in test");
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("objective", "queued work");
        session.getTaskQueue().add(task);
        session.getLimits().setMaxIterations(4);
        session.save();

        SelfDevSession loaded = SelfDevSession.load(dir);
        assertEquals("/home/petr/git/evo", loaded.getSourceRepository());
        assertEquals("base-1", loaded.getBaselineCommit());
        assertEquals("accepted-1", loaded.getLastAcceptedCommit());
        assertEquals("master", loaded.getBranch());
        assertEquals(SessionState.PAUSED, loaded.stateEnum());
        assertEquals("paused in test", loaded.getStateReason());
        assertEquals(1, loaded.getIterationCounter());
        assertEquals(1, loaded.getAcceptedIterations());
        assertEquals(1, loaded.getRejectedIterations());
        assertEquals(1, loaded.getRollbackCount());
        assertEquals(1, loaded.getConsecutiveFailures());
        assertEquals(List.of("C#t1"), loaded.getBaselineFailures());
        assertEquals(List.of("C#t1"), loaded.getLastAcceptedFailures());
        assertEquals(1, loaded.getTaskQueue().size());
        assertEquals(4, loaded.getLimits().getMaxIterations());
        assertNotNull(loaded.getUpdatedAt());
    }

    @Test
    public void handoverIdentitySurvivesReload() throws Exception {
        File dir = tempFolder.newFolder("session-handover");
        SelfDevSession session = SelfDevSession.create(dir, "/home/petr/git/evo");
        session.setEvoHandover(4242L, 29280, "java -jar evo.jar --port=29280");
        session.setBaselineOutcomes(Map.of("C#t0", "PASS", "C#t1", "FAILURE"));
        session.setLastAcceptedOutcomes(Map.of("C#t0", "PASS", "C#t1", "FAILURE",
                "C#t2", "PASS"));
        session.save();

        SelfDevSession loaded = SelfDevSession.load(dir);
        DeploymentLifecycle.EvoProcessHint hint = loaded.evoHint();
        assertNotNull("the handover EVO identity must survive a Supervisor restart", hint);
        assertEquals(4242L, hint.pid());
        assertEquals(29280, hint.port());
        assertEquals("java -jar evo.jar --port=29280", hint.commandLine());
        assertEquals("FAILURE", loaded.getBaselineOutcomes().get("C#t1"));
        assertEquals("PASS", loaded.getLastAcceptedOutcomes().get("C#t2"));
    }

    @Test
    public void eventJournalContinuesSequenceAfterReload() throws Exception {
        File dir = tempFolder.newFolder("session-b");
        SelfDevSession.create(dir, "/home/petr/git/evo");
        EventJournal journal = new EventJournal(dir, dir.getName());
        journal.append(SessionEventType.SESSION_CREATED, "INFO", "created");
        journal.append(SessionEventType.WORKSPACE_CREATED, "INFO", "workspace");
        long last = journal.getLastSequence();
        assertTrue(last >= 2);

        EventJournal reloaded = new EventJournal(dir, dir.getName());
        assertEquals(last, reloaded.getLastSequence());
        SessionEvent appended = reloaded.append(SessionEventType.LOOP_STARTED, "INFO", "loop");
        assertEquals(last + 1, appended.getSequence());
        List<Map<String, Object>> events = reloaded.read(0, 100);
        assertEquals(3, events.size());
        assertEquals("SESSION_CREATED", events.get(0).get("type"));
        assertNotNull(events.get(0).get("eventId"));
        assertNotNull(events.get(0).get("timestamp"));
        assertEquals(dir.getName(), events.get(0).get("sessionId"));
    }

    @Test
    public void commandStoreIsIdempotentAndRecoversIncompleteCommands() throws Exception {
        File dir = tempFolder.newFolder("session-c");
        SelfDevSession.create(dir, "/home/petr/git/evo");
        EventJournal journal = new EventJournal(dir, dir.getName());
        CommandStore store = new CommandStore(dir);

        SelfDevCommand submitted = SelfDevCommand.create(dir.getName(),
                SelfDevCommand.Type.SUBMIT_TASK, Map.of("objective", "x"), "key-1");
        submitted.setStatus(SelfDevCommand.Status.COMPLETED);
        submitted.setMessage("done");
        store.save(submitted);

        assertNotNull(store.findById(submitted.getCommandId()));
        assertEquals(submitted.getCommandId(),
                store.findByIdempotencyKey("key-1").getCommandId());

        SelfDevCommand incomplete = SelfDevCommand.create(dir.getName(),
                SelfDevCommand.Type.PAUSE, Map.of(), "key-2");
        incomplete.setStatus(SelfDevCommand.Status.ACCEPTED);
        store.save(incomplete);

        CommandStore reloaded = new CommandStore(dir);
        reloaded.recoverIncomplete(journal);
        SelfDevCommand recovered = reloaded.findById(incomplete.getCommandId());
        assertEquals(SelfDevCommand.Status.FAILED, recovered.getStatus());
        assertTrue(recovered.getMessage().contains("restarted"));
        assertEquals(SelfDevCommand.Status.COMPLETED,
                reloaded.findById(submitted.getCommandId()).getStatus());
        assertFalse(reloaded.list().isEmpty());
    }
}
