package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SessionLockTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void aSecondOwnerCannotStartTheSameSessionWorkspace() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-lock"));
        File base = tempFolder.newFolder("base-lock");
        File sessionDir = new File(base, "self-dev-run/sessions/session-lock");
        SelfDevSession session = SelfDevSession.create(sessionDir, source.getAbsolutePath());
        EventJournal journal = new EventJournal(sessionDir, session.getSessionId());
        CommandStore commands = new CommandStore(sessionDir);
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-lock"), 1, List.of());
        SessionTestHarness.MutableBuild build = new SessionTestHarness.MutableBuild();
        build.reset(passing);
        SessionTestHarness.MutableDelivery delivery = new SessionTestHarness.MutableDelivery();
        SelfDevSessionEngine engine = new SelfDevSessionEngine(session, journal, commands,
                build, delivery);

        try (SessionLock held = SessionLock.tryAcquire(sessionDir)) {
            engine.start();
            assertFalse("a second owner must not start the session", engine.isAlive());
            assertTrue("ownership denial must be reported",
                    Boolean.TRUE.equals(engine.status().get("ownershipDenied")));
        }

        engine.start();
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline
                && !SessionState.READY.name().equals(engine.status().get("state"))) {
            Thread.sleep(100);
        }
        assertTrue("after the lock is released the session must start",
                engine.isAlive());
        assertTrue(Boolean.TRUE.equals(engine.status().get("lockHeld")));

        session.setState(SessionState.STOPPED.name());
        session.saveQuietly();
    }
}
