package ch.orenta.maintainer;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Which maintainer of the pair a/b may act. Both mount the same shared folder; only the one that holds
 * the lock on {@code leader.lock} changes anything on the host, the other only observes. The lock is an
 * fcntl lock of the kernel, so it ends with the process: if the leader stops, the other takes over at
 * its next round.
 */
final class Leader implements AutoCloseable {

    static final String LOCK_FILE = "leader.lock";

    private final Path file;
    private final String id;
    private FileChannel channel;
    private FileLock lock;

    Leader(Path sharedDir, String id) {
        this.file = sharedDir.resolve(LOCK_FILE);
        this.id = id;
    }

    /** Tries to take the lock if not held yet; returns whether this maintainer leads now. */
    synchronized boolean tryLead() {
        if (lock != null && lock.isValid()) {
            return true;
        }
        try {
            Files.createDirectories(file.getParent());
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                channel = null;
                return false;
            }
            channel.truncate(0);
            channel.write(java.nio.ByteBuffer.wrap((id + "\n").getBytes(StandardCharsets.UTF_8)));
            channel.force(true);
            return true;
        } catch (OverlappingFileLockException e) {
            return false;
        } catch (IOException e) {
            closeQuietly();
            return false;
        }
    }

    synchronized boolean leads() {
        return lock != null && lock.isValid();
    }

    String id() {
        return id;
    }

    @Override
    public synchronized void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            if (lock != null) {
                lock.release();
            }
        } catch (IOException ignored) {
            // the lock ends with the channel anyway
        }
        try {
            if (channel != null) {
                channel.close();
            }
        } catch (IOException ignored) {
            // nothing to do
        }
        lock = null;
        channel = null;
    }
}
