package io.github.tokitaari.omb.bridge;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import org.apache.camel.Exchange;
import org.apache.camel.LoggingLevel;
import org.apache.camel.component.file.GenericFile;
import org.apache.camel.component.file.GenericFileEndpoint;
import org.apache.camel.component.file.GenericFileExclusiveReadLockStrategy;
import org.apache.camel.component.file.GenericFileOperations;

/**
 * The read lock of an SMB source: the bridge reads a file only when its size and time stayed the
 * same for stable-for. The timer of the bridge measures the time.
 * <p>
 * The read lock "changed" of Camel compares the file time of the server with the clock of the
 * bridge. When the clock of the bridge is behind the server, each file looks too young. The
 * bridge does not read it until its clock catches up. In the 12-hour test, the clock of the VM was
 * 3.4 hours behind, and each message waited 3.4 hours. This read lock compares the file only with
 * itself, so a clock difference has no effect.
 * <p>
 * The read lock does not wait. It records a new or changed file and skips it. The source looks at
 * the folder again after 1 s and reads the file when the wait is over.
 */
public class StableForReadLock implements GenericFileExclusiveReadLockStrategy<FileIdBothDirectoryInformation> {

    /** A file that the source did not see for this time is removed from the list (for example, deleted by a user). */
    static final long FORGET_AFTER_NANOS = TimeUnit.MINUTES.toNanos(10);

    private final long stableForNanos;
    private final LongSupplier nanoTime;
    private final Map<String, Seen> files = new ConcurrentHashMap<>();

    /** The size and time of a file when the source first saw them, and when it last saw the file. */
    private record Seen(long length, long lastModified, long since, long lastSeen) {
    }

    public StableForReadLock(Duration stableFor) {
        this(stableFor, System::nanoTime);
    }

    StableForReadLock(Duration stableFor, LongSupplier nanoTime) {
        this.stableForNanos = stableFor.toNanos();
        this.nanoTime = nanoTime;
    }

    /** The registry name of the read lock of a route. */
    public static String beanName(String routeId) {
        return "ombStableFor-" + routeId;
    }

    @Override
    public boolean acquireExclusiveReadLock(GenericFileOperations<FileIdBothDirectoryInformation> operations,
            GenericFile<FileIdBothDirectoryInformation> file, Exchange exchange) {
        if (stableForNanos <= 0) {
            return true;
        }
        long now = nanoTime.getAsLong();
        forgetOldFiles(now);
        String key = file.getAbsoluteFilePath();
        Seen seen = files.get(key);
        if (seen == null || seen.length() != file.getFileLength() || seen.lastModified() != file.getLastModified()) {
            files.put(key, new Seen(file.getFileLength(), file.getLastModified(), now, now));
            return false;
        }
        files.put(key, new Seen(seen.length(), seen.lastModified(), seen.since(), now));
        return now - seen.since() >= stableForNanos;
    }

    private void forgetOldFiles(long now) {
        files.values().removeIf(seen -> now - seen.lastSeen() > FORGET_AFTER_NANOS);
    }

    private void forget(GenericFile<FileIdBothDirectoryInformation> file) {
        files.remove(file.getAbsoluteFilePath());
    }

    /** The number of files that the read lock remembers. */
    int watchedFiles() {
        return files.size();
    }

    @Override
    public void releaseExclusiveReadLockOnAbort(GenericFileOperations<FileIdBothDirectoryInformation> operations,
            GenericFile<FileIdBothDirectoryInformation> file, Exchange exchange) {
        // Camel aborts each file that the read lock skips. The file must stay in the list, or its
        // wait starts again at each look.
    }

    @Override
    public void releaseExclusiveReadLockOnRollback(GenericFileOperations<FileIdBothDirectoryInformation> operations,
            GenericFile<FileIdBothDirectoryInformation> file, Exchange exchange) {
        forget(file);
    }

    @Override
    public void releaseExclusiveReadLockOnCommit(GenericFileOperations<FileIdBothDirectoryInformation> operations,
            GenericFile<FileIdBothDirectoryInformation> file, Exchange exchange) {
        forget(file);
    }

    @Override
    public void prepareOnStartup(GenericFileOperations<FileIdBothDirectoryInformation> operations,
            GenericFileEndpoint<FileIdBothDirectoryInformation> endpoint) {
        // Nothing to prepare: the read lock writes no files on the share.
    }

    @Override
    public void setTimeout(long timeout) {
        // Not used: the read lock does not wait.
    }

    @Override
    public void setCheckInterval(long checkInterval) {
        // Not used: the poll delay of the source is the check interval.
    }

    @Override
    public void setReadLockLoggingLevel(LoggingLevel readLockLoggingLevel) {
        // Not used: a skipped file is normal and is not logged.
    }

    @Override
    public void setMarkerFiler(boolean markerFile) {
        // Not used: the read lock writes no marker files.
    }

    @Override
    public void setDeleteOrphanLockFiles(boolean deleteOrphanLockFiles) {
        // Not used: the read lock writes no lock files.
    }
}
