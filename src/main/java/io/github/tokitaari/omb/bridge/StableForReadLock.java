package io.github.tokitaari.omb.bridge;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import org.apache.camel.Consumer;
import org.apache.camel.Endpoint;
import org.apache.camel.Exchange;
import org.apache.camel.LoggingLevel;
import org.apache.camel.spi.PollingConsumerPollStrategy;
import org.apache.camel.support.DefaultPollingConsumerPollStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * <p>
 * The source sorts the files of each poll by time and name. When a file waits, the read lock also
 * skips the newer files of the same poll, so the order stays. In the 12-hour test, single files of
 * a burst arrived after newer files, because they waited and the newer files did not. A file that
 * changed while it waited is logged, and also a file that appears after newer files were read.
 */
public class StableForReadLock implements GenericFileExclusiveReadLockStrategy<FileIdBothDirectoryInformation> {

    private static final Logger LOG = LoggerFactory.getLogger(StableForReadLock.class);

    /** A file that the source did not see for this time is removed from the list (for example, deleted by a user). */
    static final long FORGET_AFTER_NANOS = TimeUnit.MINUTES.toNanos(10);

    private final long stableForNanos;
    private final LongSupplier nanoTime;
    private final Map<String, Seen> files = new ConcurrentHashMap<>();
    private final PollingConsumerPollStrategy pollStrategy = new PollStart();

    /** The first file of the current poll that waits. Newer files of the poll wait too. */
    private volatile Order waiting;
    /** The last file that the read lock gave free. */
    private volatile Order lastRead;

    /** The size and time of a file when the source first saw them, and when it last saw the file. */
    private record Seen(long length, long lastModified, long since, long lastSeen, boolean changeLogged) {
    }

    /** The position of a file in the sort order of the source: time, then name. */
    private record Order(long lastModified, String name, String path) implements Comparable<Order> {

        static Order of(GenericFile<?> file) {
            String name = file.getFileName() != null ? file.getFileName() : file.getAbsoluteFilePath();
            return new Order(file.getLastModified(), name, file.getAbsoluteFilePath());
        }

        @Override
        public int compareTo(Order other) {
            int byTime = Long.compare(lastModified, other.lastModified);
            return byTime != 0 ? byTime : name.compareTo(other.name);
        }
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

    /** The registry name of the poll strategy of a route, which tells the read lock when a poll starts. */
    public static String pollStrategyBeanName(String routeId) {
        return "ombStableForPoll-" + routeId;
    }

    /** The poll strategy for the source: it starts a new poll of the read lock. */
    public PollingConsumerPollStrategy pollStrategy() {
        return pollStrategy;
    }

    /** Starts a new poll: a file that waited in the last poll no longer stops other files. */
    void startPoll() {
        waiting = null;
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
        Order order = Order.of(file);
        Order stop = waiting;
        if (stop != null && (stop.path().equals(key) || order.compareTo(stop) <= 0)) {
            // The source sorts each poll. The waiting file itself, or a file before it, starts a new poll.
            stop = null;
            waiting = null;
        }
        Seen seen = files.get(key);
        if (seen == null) {
            Order read = lastRead;
            if (read != null && order.compareTo(read) < 0) {
                LOG.warn("SMB file {} appeared after the newer file {} was read. The order of these files is"
                        + " not kept", key, read.path());
            }
            files.put(key, new Seen(file.getFileLength(), file.getLastModified(), now, now, false));
            return wait(order, stop);
        }
        if (seen.length() != file.getFileLength() || seen.lastModified() != file.getLastModified()) {
            if (!seen.changeLogged()) {
                LOG.info("SMB file {} changed while it waited (size {} to {}, time {} to {}). It and newer files"
                        + " wait again", key, seen.length(), file.getFileLength(), seen.lastModified(),
                        file.getLastModified());
            }
            files.put(key, new Seen(file.getFileLength(), file.getLastModified(), now, now, true));
            return wait(order, stop);
        }
        files.put(key, new Seen(seen.length(), seen.lastModified(), seen.since(), now, seen.changeLogged()));
        if (now - seen.since() < stableForNanos) {
            return wait(order, stop);
        }
        if (stop != null) {
            // An older file of this poll waits. Read this file after it.
            return false;
        }
        lastRead = order;
        return true;
    }

    /** Skips a file. If it is the first file of the poll that waits, the newer files wait too. */
    private boolean wait(Order order, Order stop) {
        if (stop == null) {
            waiting = order;
        }
        return false;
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

    /** Tells the read lock that a poll starts, and otherwise acts as the default poll strategy of Camel. */
    private final class PollStart extends DefaultPollingConsumerPollStrategy {

        @Override
        public boolean begin(Consumer consumer, Endpoint endpoint) {
            startPoll();
            return super.begin(consumer, endpoint);
        }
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
