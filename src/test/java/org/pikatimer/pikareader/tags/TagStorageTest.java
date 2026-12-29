/*
 * Copyright (C) 2026 John Garner <segfaultcoredump@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.pikatimer.pikareader.tags;

import org.pikatimer.pikareader.util.DiskSpace;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Counting, compacting and removing the reads of a DB laid out as TagDB writes
 * it. "Now" is noon in Chicago on 2026-06-20 unless a test moves it.
 */
class TagStorageTest {

    private static final ZoneId CHICAGO = ZoneId.of("America/Chicago");
    private static final DateTimeFormatter FILE = DateTimeFormatter.ofPattern("yyyy/MM/dd/HH/HH-mm-ss.SSS'.dat'");
    private static final long SECOND = 1_000L;
    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final BooleanSupplier STOPPED = () -> false;

    @TempDir
    Path db;

    private final List<TagRead> memory = new ArrayList<>();
    private long now = ms("2026-06-20T17:00:00Z");
    private DiskSpace disk = new DiskSpace(1000, 600, 60.0, 10.0);
    private int chip = 1000;
    private final Object writeLock = new Object();

    private static long ms(String instant) {
        return Instant.parse(instant).toEpochMilli();
    }

    private TagStorage storage(ZoneId labelZone) {
        return new TagStorage(db, CHICAGO, labelZone, writeLock, () -> {
        }, before -> memory.removeIf(r -> r.getEpochMilli() < before)) {
            @Override
            long now() {
                return now;
            }

            @Override
            DiskSpace diskSpace() {
                return disk;
            }
        };
    }

    private TagRead read(long epochMs) {
        Instant at = Instant.ofEpochMilli(epochMs);
        TagRead r = new TagRead();
        r.setEPC(Integer.toHexString(chip++));
        r.setReaderID(1);
        r.setReaderAntenna(1);
        r.setPeakRSSI(-50.0);
        r.setEpochMilli(epochMs);
        r.setTimestamp(LocalDateTime.ofInstant(at, CHICAGO));
        r.setTZOffset(CHICAGO.getRules().getOffset(at).toString());
        return r;
    }

    /** Store reads in one file, written 2 s after the first of them. */
    private Path store(TagRead... reads) throws IOException {
        long written = reads[0].getEpochMilli() + 2 * SECOND;
        Path f;
        do {
            f = db.resolve(LocalDateTime.ofInstant(Instant.ofEpochMilli(written++), CHICAGO).format(FILE));
        } while (Files.exists(f));
        Files.createDirectories(f.getParent());
        StringBuilder data = new StringBuilder();
        for (TagRead r : reads) {
            data.append(r.toJSON()).append('\n');
        }
        Files.writeString(f, data);
        return f;
    }

    /** A file with two reads every step from from (inclusive) to to (exclusive). */
    private void storeEvery(long from, long to, long step) throws IOException {
        for (long t = from; t < to; t += step) {
            store(read(t), read(t + 100));
        }
    }

    private List<String> rewind() {
        return TagFiles.between(db, CHICAGO, Long.MAX_VALUE, a -> {
        }, 0, Long.MAX_VALUE).stream().map(TagRead::toJSON).toList();
    }

    /** Every file under the DB, with what is in it. */
    private SortedMap<String, String> contents() throws IOException {
        SortedMap<String, String> all = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(db)) {
            walk.filter(Files::isRegularFile).forEach(f -> {
                try {
                    all.put(db.relativize(f).toString().replace('\\', '/'), Files.readString(f));
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
        }
        return all;
    }

    private JSONObject finish(TagStorage s) throws InterruptedException {
        for (int i = 0; i < 1000; i++) {
            JSONObject status = s.status();
            boolean running = status.has("job") && status.getJSONObject("job").getString("state").equals("running");
            if (!running && !status.getBoolean("scanning")) {
                return status;
            }
            Thread.sleep(10);
        }
        return fail("The job didn't finish");
    }

    private JSONObject compact(BooleanSupplier reading) throws InterruptedException {
        TagStorage s = storage(CHICAGO);
        s.startCompact(reading);
        return finish(s);
    }

    private static String state(JSONObject status) {
        return status.getJSONObject("job").getString("state");
    }

    @Test
    void estimatesTheReadsOfEachDay() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T16:00:00Z"), 10 * SECOND);
        storeEvery(ms("2026-06-20T15:00:00Z"), ms("2026-06-20T15:10:00Z"), 10 * SECOND);
        JSONObject status = finish(storage(CHICAGO));
        JSONObject e = status.getJSONObject("estimate");
        assertEquals(840, e.getLong("reads"), 5);
        assertEquals(420, e.getInt("files"));
        assertEquals(2, e.getJSONArray("days").length());
        JSONObject day = e.getJSONArray("days").getJSONObject(0);
        assertEquals("2026-06-10", day.getString("date"));
        assertEquals(360, day.getInt("files"));
        assertEquals(720, day.getLong("reads"), 5);
        assertEquals("2026-06-20", status.getString("today"));

        // Only the older day can be compacted
        assertTrue(status.getJSONObject("compact").getBoolean("offered"));
        assertEquals(360, status.getJSONObject("compact").getInt("from"));
        assertEquals(12, status.getJSONObject("compact").getInt("to"));
        assertEquals("inodes", status.getJSONObject("disk").getString("limitedBy"));
        assertEquals(10.0, status.getJSONObject("disk").getDouble("availablePercent"));
    }

    @Test
    void anEmptyDbHasNoReads() throws Exception {
        JSONObject status = finish(storage(CHICAGO));
        assertEquals(0, status.getJSONObject("estimate").getInt("files"));
        assertFalse(status.getJSONObject("compact").getBoolean("offered"));
    }

    @Test
    void compactingIsOnlyOfferedWhenInodesAreTheLimit() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T16:00:00Z"), 10 * SECOND);
        // More inodes than space left, and Windows (no inode figure)
        for (DiskSpace d : List.of(new DiskSpace(1000, 100, 10.0, 60.0), new DiskSpace(1000, 100, 10.0, null))) {
            disk = d;
            TagStorage s = storage(CHICAGO);
            JSONObject status = finish(s);
            assertFalse(status.getJSONObject("compact").getBoolean("offered"));
            assertEquals("space", status.getJSONObject("disk").getString("limitedBy"));
            assertEquals(d.inodePercent() != null, status.getJSONObject("disk").has("inodePercent"));
            assertThrows(IllegalStateException.class, () -> s.startCompact(STOPPED));
        }
        assertEquals(360, contents().size());
    }

    @Test
    void compactingKeepsEveryReadInOneFilePerFiveMinutes() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T17:00:00Z"), 5 * SECOND);
        // Left as they are after a power loss: no final newline, and empty
        Path cut = store(read(ms("2026-06-10T15:02:01Z")));
        Files.writeString(cut, Files.readString(cut).strip());
        Files.createFile(db.resolve("2026/06/10/10/10-07-01.500.dat"));
        Files.writeString(db.resolve("2026/06/10/10/notes.txt"), "not a read");
        List<String> before = rewind();
        assertEquals(2 * 1440 + 1, before.size());

        JSONObject status = compact(STOPPED);
        assertEquals("done", state(status), status.toString());
        assertEquals(before, rewind());
        List<String> names = new ArrayList<>(contents().keySet());
        // 15:00Z is 10:00 in Chicago. The last file of each slot is written 2 s later, in the next one or the next hour.
        assertEquals(12 + 1 + 12, names.size(), names.toString());
        assertEquals("2026/06/10/10/10-00-00.000.dat", names.get(0));
        assertEquals("2026/06/10/10/10-05-00.000.dat", names.get(1));
        assertEquals("not a read", contents().get("2026/06/10/10/notes.txt"));
        assertFalse(Files.exists(db.resolve(TagStorage.WORK_DIR)));
        assertFalse(status.getJSONObject("compact").getBoolean("offered"));

        // Nothing is left to do the second time
        SortedMap<String, String> compacted = contents();
        assertEquals("done", state(compact(STOPPED)));
        assertEquals(compacted, contents());
    }

    @Test
    void compactingKeepsBothPassesOfTheFallBackHour() throws Exception {
        now = ms("2026-11-20T18:00:00Z");
        // 01:00-02:00 on 2026-11-01 happens twice in Chicago, in one folder
        storeEvery(ms("2026-11-01T05:30:00Z"), ms("2026-11-01T08:30:00Z"), 30 * SECOND);
        List<String> before = rewind();
        assertEquals("done", state(compact(STOPPED)));
        assertEquals(before, rewind());
        try (Stream<Path> files = Files.list(db.resolve("2026/11/01/01"))) {
            assertEquals(12, files.count());
        }
        // A rewind of just the second pass still gets only that
        assertEquals(240, TagFiles.between(db, CHICAGO, Long.MAX_VALUE, a -> {
        }, ms("2026-11-01T07:00:00Z"), ms("2026-11-01T08:00:00Z")).size());
    }

    @Test
    void readsLessThanADayOldAreNotCompacted() throws Exception {
        // Now is 12:00 on the 20th: the hour from 11:00 on the 19th has just
        // passed the limit, the one from 12:00 hasn't
        storeEvery(ms("2026-06-19T16:00:00Z"), ms("2026-06-19T18:00:00Z") - 10 * SECOND, 10 * SECOND);
        assertEquals("done", state(compact(STOPPED)));
        try (Stream<Path> files = Files.list(db.resolve("2026/06/19/11"))) {
            assertEquals(12, files.count());
        }
        try (Stream<Path> files = Files.list(db.resolve("2026/06/19/12"))) {
            assertTrue(files.count() > 300);
        }
    }

    /** What is on disk at each point where the power can be pulled in a swap. */
    @Test
    void aCutOffSwapNeitherLosesNorDoublesReads() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T15:50:00Z"), 10 * SECOND);
        List<String> reads = rewind();
        String rel = "2026/06/10/10";
        Path hour = db.resolve(rel);
        Path fresh = db.resolve(TagStorage.WORK_DIR).resolve("new").resolve(rel);
        Path old = db.resolve(TagStorage.WORK_DIR).resolve("old").resolve(rel);

        // Building the new folder
        Files.createDirectories(fresh);
        Files.createDirectories(old.getParent());
        Files.writeString(fresh.resolve("10-00-00.000.dat"), "{\"half a li");
        storage(CHICAGO).recover();
        assertEquals(reads, rewind());
        assertFalse(Files.exists(db.resolve(TagStorage.WORK_DIR)));

        // Between the two moves: the hour is missing
        Files.createDirectories(fresh);
        Files.createDirectories(old.getParent());
        Files.writeString(fresh.resolve("10-00-00.000.dat"), String.join("\n", reads));
        Files.move(hour, old);
        assertEquals(List.of(), rewind());
        storage(CHICAGO).recover();
        assertEquals(reads, rewind());
        assertFalse(Files.exists(db.resolve(TagStorage.WORK_DIR)));

        // The same, but new reads were written to the hour meanwhile
        Files.createDirectories(fresh);
        Files.createDirectories(old.getParent());
        Files.move(hour, old);
        store(read(ms("2026-06-10T15:55:00Z")));
        storage(CHICAGO).recover();
        assertEquals(reads, rewind().subList(0, reads.size()));
        assertEquals(reads.size() + 1, rewind().size());
        assertFalse(Files.exists(db.resolve(TagStorage.WORK_DIR)));

        // After the second move, with the old folder half deleted
        reads = rewind();
        Files.createDirectories(fresh);
        Files.createDirectories(old.getParent());
        Files.writeString(fresh.resolve("10-00-00.000.dat"), String.join("\n", reads));
        Files.move(hour, old);
        Files.move(fresh, hour);
        try (Stream<Path> files = Files.list(old)) {
            for (Path f : files.sorted().limit(100).toList()) {
                Files.delete(f);
            }
        }
        storage(CHICAGO).recover();
        assertEquals(reads, rewind());
        assertFalse(Files.exists(db.resolve(TagStorage.WORK_DIR)));
    }

    /**
     * A unit whose clock starts in the past writes into old folders, and the
     * timing app can rewind at any time.
     */
    @Test
    void newReadsAndRewindsDuringCompactingAreSafe() throws Exception {
        long start = ms("2026-06-10T15:00:00Z");
        storeEvery(start, start + HOUR - MINUTE, 10 * SECOND);
        int stored = rewind().size();
        int added = 300;
        TagStorage s = storage(CHICAGO);
        AtomicInteger written = new AtomicInteger();
        List<String> problems = Collections.synchronizedList(new ArrayList<>());
        Thread writer = new Thread(() -> {
            try {
                for (int i = 0; i < added; i++) {
                    synchronized (writeLock) {
                        store(read(start + i * 11 * SECOND + 7));
                    }
                    written.incrementAndGet();
                    Thread.sleep(2);
                }
            } catch (Exception ex) {
                problems.add(ex.toString());
            }
        });
        Thread rewinder = new Thread(() -> {
            while (writer.isAlive()) {
                int least = stored + written.get();
                s.readLock().lock();
                try {
                    int got = rewind().size();
                    if (got < least) {
                        problems.add("A rewind got " + got + " reads of " + least);
                    }
                } finally {
                    s.readLock().unlock();
                }
            }
        });
        writer.start();
        rewinder.start();
        int jobs = 0;
        while (writer.isAlive()) {
            s.startCompact(STOPPED);
            assertEquals("done", state(finish(s)));
            jobs++;
        }
        writer.join();
        rewinder.join();
        assertTrue(jobs > 1);
        assertEquals(List.of(), problems);
        s.startCompact(STOPPED);
        assertEquals("done", state(finish(s)));
        List<String> after = rewind();
        assertEquals(stored + added, after.size());
        assertEquals(after.size(), new HashSet<>(after).size());
        assertEquals(12, contents().keySet().stream().filter(n -> n.startsWith("2026/06/10/10/")).count());
    }

    /** As when another program has a file open on Windows. */
    @Test
    void filesThatCantBeRemovedAreReported() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T15:10:00Z"), MINUTE);
        storeEvery(ms("2026-06-11T15:00:00Z"), ms("2026-06-11T15:10:00Z"), MINUTE);
        Path locked = db.resolve("2026/06/10/10");
        // Folders can't be locked this way on Windows, or for root
        assumeTrue(locked.toFile().setWritable(false) && !Files.isWritable(locked));
        try {
            TagStorage s = storage(CHICAGO);
            s.startRemoveAll(STOPPED);
            JSONObject status = finish(s);
            assertEquals("failed", state(status));
            String message = status.getJSONObject("job").getString("message");
            assertTrue(message.startsWith("Removed 10 files. 10 files could not be removed"), message);
            assertEquals(10, contents().size());

            assertTrue(locked.toFile().setWritable(true));
            s.startRemoveAll(STOPPED);
            assertEquals("done", state(finish(s)));
            assertEquals(0, contents().size());
        } finally {
            locked.toFile().setWritable(true);
        }
    }

    @Test
    void jobsNeedTheReadersToBeStopped() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T18:00:00Z"), 10 * SECOND);
        TagStorage s = storage(CHICAGO);
        SortedMap<String, String> before = contents();
        assertThrows(IllegalStateException.class, () -> s.startCompact(() -> true));
        assertThrows(IllegalStateException.class, () -> s.startRemoveAll(() -> true));
        assertThrows(IllegalStateException.class, () -> s.startRemoveBefore(LocalDate.of(2026, 6, 20), () -> true));
        finish(s);
        assertEquals(before, contents());
    }

    @Test
    void aJobStopsWhenReadingStarts() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T18:00:00Z") - 10 * SECOND, 10 * SECOND);
        List<String> before = rewind();
        // Two checks before the job starts, then one before each hour
        AtomicInteger checks = new AtomicInteger();
        JSONObject status = compact(() -> checks.incrementAndGet() > 3);
        assertEquals("stopped", state(status), status.toString());
        assertEquals(1, status.getJSONObject("job").getInt("done"));
        assertEquals(before, rewind());
        assertEquals(12, contents().keySet().stream().filter(n -> n.startsWith("2026/06/10/10/")).count());
        assertEquals(360, contents().keySet().stream().filter(n -> n.startsWith("2026/06/10/11/")).count());

        checks.set(0);
        TagStorage s = storage(CHICAGO);
        s.startRemoveAll(() -> checks.incrementAndGet() > 2);
        assertEquals("stopped", state(finish(s)));
        assertFalse(Files.exists(db.resolve("2026/06/10/10")));
        assertTrue(Files.exists(db.resolve("2026/06/10/11")));
    }

    @Test
    void removesTheReadsFromBeforeADate() throws Exception {
        storeEvery(ms("2025-12-31T20:00:00Z"), ms("2025-12-31T21:00:00Z"), MINUTE);
        storeEvery(ms("2026-06-10T20:00:00Z"), ms("2026-06-10T21:00:00Z"), MINUTE);
        // Midnight in Chicago is 05:00Z
        storeEvery(ms("2026-06-20T04:00:00Z"), ms("2026-06-20T06:00:00Z"), MINUTE);
        for (long t = ms("2026-06-20T04:00:00Z"); t < ms("2026-06-20T06:00:00Z"); t += MINUTE) {
            memory.add(read(t));
        }
        TagStorage s = storage(CHICAGO);
        s.startRemoveBefore(LocalDate.of(2026, 6, 20), STOPPED);
        JSONObject status = finish(s);
        assertEquals("done", state(status), status.toString());
        assertEquals("Removed 180 files.", status.getJSONObject("job").getString("message"));

        // Empty folders go too
        assertFalse(Files.exists(db.resolve("2025")));
        assertFalse(Files.exists(db.resolve("2026/06/10")));
        assertFalse(Files.exists(db.resolve("2026/06/19")));
        assertEquals(120, rewind().size());
        assertEquals(60, memory.size());
        assertEquals(ms("2026-06-20T05:00:00Z"), memory.get(0).getEpochMilli());
        assertEquals(60, status.getJSONObject("estimate").getInt("files"));
    }

    @Test
    void theDateIsInTheConfiguredTimezone() throws Exception {
        // Timezone = UTC, folders in Chicago time (UTC-5)
        storeEvery(ms("2026-06-19T22:00:00Z"), ms("2026-06-20T02:00:00Z"), MINUTE);
        TagStorage s = storage(ZoneOffset.UTC);
        JSONObject days = finish(s).getJSONObject("estimate");
        assertEquals("2026-06-19", days.getJSONArray("days").getJSONObject(0).getString("date"));
        assertEquals(120, days.getJSONArray("days").getJSONObject(0).getInt("files"));
        assertEquals(120, days.getJSONArray("days").getJSONObject(1).getInt("files"));

        s.startRemoveBefore(LocalDate.of(2026, 6, 20), STOPPED);
        assertEquals("done", state(finish(s)));
        List<Long> left = TagFiles.between(db, CHICAGO, Long.MAX_VALUE, a -> {
        }, 0, Long.MAX_VALUE).stream().map(TagRead::getEpochMilli).toList();
        assertEquals(240, left.size());
        assertEquals(ms("2026-06-20T00:00:00Z"), left.get(0));
    }

    @Test
    void removesEverything() throws Exception {
        storeEvery(ms("2026-06-10T20:00:00Z"), ms("2026-06-10T21:00:00Z"), MINUTE);
        storeEvery(now - HOUR, now, MINUTE);
        // Written while the unit's clock was wrong
        store(read(ms("2036-01-01T12:00:00Z")));
        memory.add(read(now));
        // Not PikaReader's
        Files.writeString(db.resolve("keep.txt"), "keep");

        TagStorage s = storage(CHICAGO);
        s.startRemoveAll(STOPPED);
        JSONObject status = finish(s);
        assertEquals("done", state(status), status.toString());
        assertEquals(List.of("keep.txt"), List.copyOf(contents().keySet()));
        assertEquals(List.of(), memory);
        assertEquals(0, status.getJSONObject("estimate").getLong("reads"));
        assertTrue(Files.isDirectory(db));
    }

    @Test
    void removedReadsDontComeBackFromACutOffSwap() throws Exception {
        storeEvery(ms("2026-06-10T15:00:00Z"), ms("2026-06-10T15:50:00Z"), 10 * SECOND);
        Path old = db.resolve(TagStorage.WORK_DIR).resolve("old/2026/06/10/10");
        Files.createDirectories(old.getParent());
        Files.move(db.resolve("2026/06/10/10"), old);
        TagStorage s = storage(CHICAGO);
        s.startRemoveAll(STOPPED);
        assertEquals("done", state(finish(s)));
        storage(CHICAGO).recover();
        assertEquals(List.of(), List.copyOf(contents().keySet()));
    }

    @Test
    void theRetentionSettingIsDropped() {
        JSONObject config = new JSONObject().put("Path", "/tmp/db").put("Retention", 180);
        assertTrue(TagDB.updateConfig(config));
        assertEquals("{\"Path\":\"/tmp/db\"}", config.toString());
        assertFalse(TagDB.updateConfig(config));

        config = new JSONObject();
        assertTrue(TagDB.updateConfig(config));
        assertTrue(config.has("Path"));
        assertFalse(config.has("Retention"));
    }
}
