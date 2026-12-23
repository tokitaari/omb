package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import org.apache.camel.component.file.GenericFile;
import org.apache.camel.component.file.GenericFileOperations;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * An SMB source reads a file only when its size and time stayed the same for {@code stable-for},
 * measured with the timer of the bridge. The clock of the file server has no effect. An older file
 * that waits stops the newer files of the same poll, so the order stays.
 * A known older file that one listing skips still stops the newer files (T-319).
 * See docs/testing/test-catalog.md (T-250, T-278, T-279, T-319, T-320).
 */
class StableForReadLockTest {

    private static final long HOUR = TimeUnit.HOURS.toMillis(1);

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final StableForReadLock lock = new StableForReadLock(Duration.ofSeconds(1), nanos::get);

    private static GenericFile<FileIdBothDirectoryInformation> file(String name, long length, long lastModified) {
        GenericFile<FileIdBothDirectoryInformation> file = new GenericFile<>();
        file.setAbsoluteFilePath("in/" + name);
        file.setFileLength(length);
        file.setLastModified(lastModified);
        return file;
    }

    private void pass(long millis) {
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    @SuppressWarnings("unchecked")
    private final GenericFileOperations<FileIdBothDirectoryInformation> share = Mockito.mock(GenericFileOperations.class);

    private boolean acquire(GenericFile<FileIdBothDirectoryInformation> file) throws Exception {
        return lock.acquireExclusiveReadLock(share, file, null);
    }

    @Test
    void aNewFileIsReadOnlyAfterItStayedTheSameForStableFor() throws Exception {
        long now = System.currentTimeMillis();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        pass(999);
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        pass(1);
        assertThat(acquire(file("a.txt", 10, now))).isTrue();
    }

    @Test
    void aFileServerClockThatIsHoursAheadDoesNotBlockTheFile() throws Exception {
        // The VM of the 12-hour test was 3.4 hours behind the file server. Before the correction,
        // each file looked younger than stable-for until the clock of the bridge caught up.
        long future = System.currentTimeMillis() + 3 * HOUR;
        assertThat(acquire(file("a.txt", 10, future))).isFalse();
        pass(1_000);
        assertThat(acquire(file("a.txt", 10, future))).isTrue();
    }

    @Test
    void aFileServerClockThatIsHoursBehindDoesNotSkipTheWait() throws Exception {
        long past = System.currentTimeMillis() - 3 * HOUR;
        assertThat(acquire(file("a.txt", 10, past))).isFalse();
        pass(500);
        assertThat(acquire(file("a.txt", 10, past))).isFalse();
    }

    @Test
    void aChangeInSizeOrTimeStartsTheWaitAgain() throws Exception {
        long now = System.currentTimeMillis();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        pass(800);
        assertThat(acquire(file("a.txt", 20, now))).isFalse();
        pass(800);
        assertThat(acquire(file("a.txt", 20, now + 1))).isFalse();
        pass(800);
        assertThat(acquire(file("a.txt", 20, now + 1))).isFalse();
        pass(200);
        assertThat(acquire(file("a.txt", 20, now + 1))).isTrue();
    }

    @Test
    void eachFileHasItsOwnWait() throws Exception {
        long now = System.currentTimeMillis();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        pass(600);
        assertThat(acquire(file("b.txt", 10, now))).isFalse();
        pass(400);
        assertThat(acquire(file("a.txt", 10, now))).isTrue();
        assertThat(acquire(file("b.txt", 10, now))).isFalse();
    }

    @Test
    void aFileIsForgottenAfterTheBridgeMovedItOrGaveUp() throws Exception {
        long now = System.currentTimeMillis();
        GenericFile<FileIdBothDirectoryInformation> a = file("a.txt", 10, now);
        acquire(a);
        pass(1_000);
        assertThat(acquire(a)).isTrue();
        lock.releaseExclusiveReadLockOnCommit(null, a, null);
        assertThat(lock.watchedFiles()).isZero();

        // A new file with the same name must wait again.
        assertThat(acquire(a)).isFalse();
        lock.releaseExclusiveReadLockOnRollback(null, a, null);
        assertThat(lock.watchedFiles()).isZero();
    }

    @Test
    void aSkippedFileKeepsItsWait() throws Exception {
        // Camel calls the abort of the read lock for each file that it skips.
        long now = System.currentTimeMillis();
        GenericFile<FileIdBothDirectoryInformation> a = file("a.txt", 10, now);
        assertThat(acquire(a)).isFalse();
        lock.releaseExclusiveReadLockOnAbort(null, a, null);
        pass(1_000);
        assertThat(acquire(a)).isTrue();
    }

    @Test
    void filesThatWereNotSeenForALongTimeAreForgotten() throws Exception {
        long now = System.currentTimeMillis();
        acquire(file("gone.txt", 10, now));
        pass(TimeUnit.MINUTES.toMillis(11));
        acquire(file("new.txt", 10, now));
        assertThat(lock.watchedFiles()).isEqualTo(1);
    }

    @Test
    void stableForZeroReadsAFileAtOnce() throws Exception {
        StableForReadLock noWait = new StableForReadLock(Duration.ZERO, nanos::get);
        assertThat(noWait.acquireExclusiveReadLock(null, file("a.txt", 10, 0), null)).isTrue();
    }

    /** T-278 */
    @Test
    void anOlderFileThatChangedStopsTheNewerFilesOfThePoll() throws Exception {
        long now = System.currentTimeMillis();
        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        assertThat(acquire(file("c.txt", 10, now + 2))).isFalse();
        pass(1_000);

        // The burst file a.txt looks changed. b.txt and c.txt are ready, but they must wait for it.
        lock.startPoll();
        assertThat(acquire(file("a.txt", 11, now))).isFalse();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        assertThat(acquire(file("c.txt", 10, now + 2))).isFalse();
        pass(1_000);

        // In the next poll, all three are read in their order.
        lock.startPoll();
        assertThat(acquire(file("a.txt", 11, now))).isTrue();
        assertThat(acquire(file("b.txt", 10, now + 1))).isTrue();
        assertThat(acquire(file("c.txt", 10, now + 2))).isTrue();
    }

    /** T-278 */
    @Test
    void aNewOlderFileStopsTheNewerFilesOfThePoll() throws Exception {
        long now = System.currentTimeMillis();
        lock.startPoll();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        pass(1_000);

        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        pass(1_000);

        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isTrue();
        assertThat(acquire(file("b.txt", 10, now + 1))).isTrue();
    }

    /** T-278 */
    @Test
    void theStopEndsWithThePollEvenWhenTheWaitingFileIsGone() throws Exception {
        long now = System.currentTimeMillis();
        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        pass(1_000);

        // A user deleted a.txt before the next poll.
        lock.startPoll();
        assertThat(acquire(file("b.txt", 10, now + 1))).isTrue();
        Mockito.verify(share).existsFile("in/a.txt");
    }

    /** T-319 */
    @Test
    void aKnownOlderFileThatOneListingSkipsStillStopsTheNewerFiles() throws Exception {
        long now = System.currentTimeMillis();
        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        pass(1_000);

        // The listing skips a.txt, but the file is still on the share. b.txt must wait for it.
        Mockito.when(share.existsFile("in/a.txt")).thenReturn(true);
        lock.startPoll();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        pass(1_000);

        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isTrue();
        lock.releaseExclusiveReadLockOnCommit(share, file("a.txt", 10, now), null);
        assertThat(acquire(file("b.txt", 10, now + 1))).isTrue();
    }

    /** T-319 */
    @Test
    void theShareIsAskedOnlyForAKnownOlderFileThatTheListingSkips() throws Exception {
        long now = System.currentTimeMillis();
        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isFalse();
        assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
        assertThat(acquire(file("c.txt", 10, now + 2))).isFalse();
        pass(1_000);

        lock.startPoll();
        assertThat(acquire(file("a.txt", 10, now))).isTrue();
        lock.releaseExclusiveReadLockOnCommit(share, file("a.txt", 10, now), null);
        assertThat(acquire(file("b.txt", 10, now + 1))).isTrue();
        lock.releaseExclusiveReadLockOnCommit(share, file("b.txt", 10, now + 1), null);
        assertThat(acquire(file("c.txt", 10, now + 2))).isTrue();
        Mockito.verifyNoInteractions(share);
    }

    /** T-320 */
    @Test
    void aNewerFileThatFailedGivesNoWarningForAnOlderFile() throws Exception {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StableForReadLock.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines =
                new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            long now = System.currentTimeMillis();
            lock.startPoll();
            assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
            pass(1_000);
            lock.startPoll();
            assertThat(acquire(file("b.txt", 10, now + 1))).isTrue();
            // The link is down: the bridge puts b.txt back.
            lock.releaseExclusiveReadLockOnRollback(share, file("b.txt", 10, now + 1), null);

            lock.startPoll();
            assertThat(acquire(file("a.txt", 10, now))).isFalse();
            assertThat(lines.list).noneSatisfy(e -> assertThat(e.getLevel().toString()).isEqualTo("WARN"));
        } finally {
            logger.detachAppender(lines);
        }
    }

    /** T-279 */
    @Test
    void aFileThatAppearsAfterNewerFilesWereReadGivesAWarning() throws Exception {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StableForReadLock.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines =
                new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            long now = System.currentTimeMillis();
            lock.startPoll();
            assertThat(acquire(file("b.txt", 10, now + 1))).isFalse();
            pass(1_000);
            lock.startPoll();
            assertThat(acquire(file("b.txt", 10, now + 1))).isTrue();
            lock.releaseExclusiveReadLockOnCommit(null, file("b.txt", 10, now + 1), null);

            lock.startPoll();
            assertThat(acquire(file("a.txt", 10, now))).isFalse();
            assertThat(acquire(file("c.txt", 10, now + 2))).isFalse();
            pass(1_000);
            lock.startPoll();
            assertThat(acquire(file("a.txt", 20, now))).isFalse();

            assertThat(lines.list).extracting(e -> e.getLevel() + " " + e.getFormattedMessage())
                    .anySatisfy(line -> assertThat(line).startsWith("WARN").contains("in/a.txt", "in/b.txt"))
                    .anySatisfy(line -> assertThat(line).startsWith("INFO").contains("in/a.txt", "changed", "10", "20"));
        } finally {
            logger.detachAppender(lines);
        }
    }
}
