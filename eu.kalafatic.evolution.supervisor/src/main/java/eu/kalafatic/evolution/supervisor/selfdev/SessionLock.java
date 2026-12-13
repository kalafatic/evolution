package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;

/**
 * Exclusive cross-process lock for a persistent SELF-DEV session.
 *
 * <p>Only one Supervisor may own a session workspace at a time. A second
 * process (or a second engine in the same process) is denied rather than
 * operating concurrently on the same clone and state.</p>
 */
final class SessionLock implements AutoCloseable {

    private final FileChannel channel;
    private final FileLock lock;

    private SessionLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    /** Returns null when another owner holds the session lock. */
    static SessionLock tryAcquire(File sessionDir) throws IOException {
        File lockFile = new File(sessionDir, "session.lock");
        FileChannel channel = FileChannel.open(lockFile.toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                return null;
            }
            return new SessionLock(channel, lock);
        } catch (OverlappingFileLockException e) {
            channel.close();
            return null;
        } catch (IOException e) {
            channel.close();
            throw e;
        }
    }

    @Override
    public void close() {
        try {
            lock.release();
        } catch (Exception ignored) {
        }
        try {
            channel.close();
        } catch (Exception ignored) {
        }
    }
}
