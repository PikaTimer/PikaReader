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

import org.pikatimer.pikareader.tags.TagFiles.HourDir;
import org.pikatimer.pikareader.util.DiskSpace;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What the reads on disk take up, and the two jobs a user can start from the
 * Settings page: compacting old reads into fewer files, and removing them.
 * Nothing here ever removes a read on its own.
 *
 * Everything runs on one background thread, one job at a time. A job works
 * through the hour folders and stops between two of them if the readers start
 * reading.
 */
public class TagStorage {

    private static final Logger logger = LoggerFactory.getLogger(TagStorage.class);

    /** Reads are left alone by compacting until their hour ended this long ago. */
    static final long COMPACT_AGE_MS = 24 * 3_600_000L;
    /** Compacting leaves one file for each of these. */
    private static final int COMPACT_MINUTES = 5;
    /** Count again when the page is opened and the last count is older. */
    private static final long ESTIMATE_MAX_AGE_MS = 5 * 60_000L;
    /** How much of a file to read to find the average length of a read. */
    private static final int SAMPLE_BYTES = 64 * 1024;

    /**
     * Where hour folders are built and swapped, inside the DB folder so that
     * moving them is a rename. It only exists while a job is running, or
     * after one was cut off (see recover()).
     */
    static final String WORK_DIR = ".compact";

    // The names TagDB gives its files
    private static final Pattern READ_FILE = Pattern.compile("(\\d{2})-(\\d{2})-\\d{2}\\.\\d{3}\\.dat");

    private final Path db;
    private final ZoneId dirZone;
    private final ZoneId labelZone;
    private final Object writeLock;
    private final Runnable flush;
    private final LongConsumer forget;

    // Rewinds hold the read side while they go through the files. Always taken
    // before writeLock, so new reads never wait for a rewind to finish.
    private final ReadWriteLock files = new ReentrantReadWriteLock();

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "TagStorageThread");
        t.setDaemon(true);
        return t;
    });

    private volatile Estimate estimate;
    private volatile long lastScan;   // when it was last tried (epoch ms)
    private boolean scanning = false; // guarded by this
    private Job job;                  // guarded by this

    /** One day's reads. The date is in the configured Timezone. */
    record Day(LocalDate date, long reads, long files, long bytes) {

    }

    /**
     * What is on disk.
     *
     * @param at when it was counted (epoch ms)
     * @param compactFrom the files that compacting would combine
     * @param compactTo the files they would be combined into
     */
    record Estimate(long at, List<Day> days, long compactFrom, long compactTo) {

    }

    private record Entry(String name, long size, boolean isFile) {

    }

    /** A job's progress, in hour folders. */
    private static final class Job {

        private final String type;
        private volatile String state = "running"; // running, done, stopped or failed
        private volatile int done = 0;
        private volatile int total = 0;
        private volatile String message = "";

        Job(String type) {
            this.type = type;
        }

        boolean isRunning() {
            return state.equals("running");
        }

        void finish(String state, String message) {
            this.message = message;
            this.state = state;
            logger.info("Storage job '{}' {}: {}", type, state, message);
        }

        JSONObject toJSON() {
            return new JSONObject().put("type", type).put("state", state)
                    .put("done", done).put("total", total).put("message", message);
        }
    }

    @FunctionalInterface
    private interface Work {

        void run(Job job) throws IOException;
    }

    /**
     * @param db the DB folder
     * @param dirZone the zone the DB's folders are named in
     * @param labelZone the configured Timezone, which the user's dates are in
     * @param writeLock held while a file of new reads is written
     * @param flush writes out the reads that aren't on disk yet
     * @param forget drops the reads in memory from before a time (epoch ms)
     */
    TagStorage(Path db, ZoneId dirZone, ZoneId labelZone, Object writeLock, Runnable flush, LongConsumer forget) {
        this.db = db;
        this.dirZone = dirZone;
        this.labelZone = labelZone;
        this.writeLock = writeLock;
        this.flush = flush;
        this.forget = forget;
    }

    // Tests replace these two
    long now() {
        return System.currentTimeMillis();
    }

    DiskSpace diskSpace() throws IOException {
        return DiskSpace.of(db);
    }

    /** Hold this while going through the DB's files. */
    Lock readLock() {
        return files.readLock();
    }

    /**
     * What the Settings page shows. Counting the reads can take a while on an
     * SD card, so that is done in the background: "scanning" is true during
     * a count, and "estimate" is missing until one has worked.
     */
    public JSONObject status() {
        if (now() - lastScan > ESTIMATE_MAX_AGE_MS) {
            requestScan();
        }
        Estimate e = estimate;
        JSONObject o = new JSONObject();
        o.put("today", LocalDate.ofInstant(Instant.ofEpochMilli(now()), labelZone).toString());
        if (e != null) {
            o.put("estimate", toJSON(e));
        }

        DiskSpace disk = null;
        try {
            disk = diskSpace();
            JSONObject d = new JSONObject();
            d.put("availablePercent", round(disk.availablePercent()));
            d.put("limitedBy", disk.inodeLimited() ? "inodes" : "space");
            d.put("spacePercent", round(disk.spacePercent()));
            d.put("freeBytes", disk.freeBytes());
            d.put("totalBytes", disk.totalBytes());
            if (disk.inodePercent() != null) {
                d.put("inodePercent", round(disk.inodePercent()));
            }
            o.put("disk", d);
        } catch (IOException ex) {
            logger.warn("Unable to read the free space of {}: {}", db, ex.toString());
        }

        JSONObject compact = new JSONObject();
        compact.put("offered", disk != null && disk.inodeLimited() && e != null && e.compactFrom() > 0);
        if (e != null) {
            compact.put("from", e.compactFrom()).put("to", e.compactTo());
        }
        o.put("compact", compact);

        synchronized (this) {
            o.put("scanning", scanning);
            if (job != null) {
                o.put("job", job.toJSON());
            }
        }
        return o;
    }

    private static double round(double percent) {
        return Math.round(percent * 10) / 10.0;
    }

    private JSONObject toJSON(Estimate e) {
        JSONObject o = new JSONObject();
        JSONArray days = new JSONArray();
        e.days().forEach(d -> days.put(new JSONObject().put("date", d.date().toString())
                .put("reads", d.reads()).put("files", d.files()).put("bytes", d.bytes())));
        o.put("days", days);
        o.put("reads", e.days().stream().mapToLong(Day::reads).sum());
        o.put("files", e.days().stream().mapToLong(Day::files).sum());
        o.put("bytes", e.days().stream().mapToLong(Day::bytes).sum());
        o.put("at", LocalDateTime.ofInstant(Instant.ofEpochMilli(e.at()), labelZone).withNano(0).toString());
        return o;
    }

    /**
     * Combine the reads older than a day into one file per 5 minutes.
     *
     * @param reading whether the readers are reading, checked during the job
     * @throws IllegalStateException with the reason if it can't start
     */
    public void startCompact(BooleanSupplier reading) {
        requireStopped(reading);
        boolean inodeLimited;
        try {
            inodeLimited = diskSpace().inodeLimited();
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to read the free space: " + ex.getMessage());
        }
        if (!inodeLimited) {
            throw new IllegalStateException("There is no need to compact the reads: disk space is the limit, not the number of files");
        }
        start("compact", reading, j -> compact(j, reading));
    }

    /**
     * Remove every read, including today's.
     *
     * @throws IllegalStateException with the reason if it can't start
     */
    public void startRemoveAll(BooleanSupplier reading) {
        start("remove", reading, j -> remove(j, Long.MAX_VALUE, reading));
    }

    /**
     * Remove the reads from before a date, which is in the configured Timezone.
     *
     * @throws IllegalStateException with the reason if it can't start
     */
    public void startRemoveBefore(LocalDate date, BooleanSupplier reading) {
        long before = date.atStartOfDay(labelZone).toInstant().toEpochMilli();
        start("remove", reading, j -> remove(j, before, reading));
    }

    private synchronized void start(String type, BooleanSupplier reading, Work work) {
        requireStopped(reading);
        if (job != null && job.isRunning()) {
            throw new IllegalStateException("Still busy with the last request. Try again when it is done");
        }
        Job j = new Job(type);
        job = j;
        worker.execute(() -> {
            // Runs after this job, on the same thread. Asked for now so that
            // "scanning" is already set when the job shows as done.
            requestScan();
            try {
                logger.info("Storage job '{}' started", type);
                work.run(j);
            } catch (IOException | RuntimeException ex) {
                logger.error("Storage job '{}' failed", type, ex);
                j.finish("failed", failure(ex));
            }
        });
    }

    private static void requireStopped(BooleanSupplier reading) {
        if (reading.getAsBoolean()) {
            throw new IllegalStateException("Stop the reader first");
        }
    }

    private static String failure(Exception ex) {
        if (String.valueOf(ex.getMessage()).contains("No space left")) {
            return "There isn't enough room left to work in. Remove some old reads first. No reads were lost.";
        }
        return "Stopped by an error: " + ex;
    }

    // ---- Counting ----

    private synchronized void requestScan() {
        if (scanning) {
            return;
        }
        scanning = true;
        worker.execute(() -> {
            try {
                estimate = scan();
            } catch (IOException | RuntimeException ex) {
                logger.error("Unable to count the reads in {}", db, ex);
            } finally {
                lastScan = now();
                synchronized (this) {
                    scanning = false;
                }
            }
        });
    }

    private static final class DayTotal {

        private long files;
        private long bytes;
        private Path largest;
        private long largestSize = 0;
    }

    /**
     * Count the files and add up their sizes. The reads are estimated from the
     * average length of a read in each day's largest file, since opening every
     * file would take minutes on an SD card.
     */
    Estimate scan() throws IOException {
        long at = now();
        SortedMap<LocalDate, DayTotal> totals = new TreeMap<>();
        long from = 0;
        long to = 0;
        for (HourDir hour : TagFiles.allHours(db, dirZone)) {
            List<Entry> entries = list(hour.path());
            DayTotal day = totals.computeIfAbsent(
                    LocalDate.ofInstant(Instant.ofEpochMilli(hour.start()), labelZone), d -> new DayTotal());
            for (Entry e : entries) {
                if (e.isFile()) {
                    day.files++;
                    day.bytes += e.size();
                    if (e.size() > day.largestSize) {
                        day.largestSize = e.size();
                        day.largest = hour.path().resolve(e.name());
                    }
                }
            }
            if (isOld(hour)) {
                SortedMap<String, List<String>> slots = slots(entries);
                from += slots.values().stream().mapToLong(List::size).sum();
                to += slots.size();
            }
        }
        List<Day> days = new ArrayList<>();
        for (var t : totals.entrySet()) {
            DayTotal day = t.getValue();
            if (day.files > 0) {
                long reads = day.largest == null ? 0 : Math.round(day.bytes / averageLine(day.largest));
                days.add(new Day(t.getKey(), reads, day.files, day.bytes));
            }
        }
        return new Estimate(at, List.copyOf(days), from, to);
    }

    private static double averageLine(Path file) throws IOException {
        byte[] sample;
        try (InputStream in = Files.newInputStream(file)) {
            sample = in.readNBytes(SAMPLE_BYTES);
        }
        int lines = 0;
        int end = 0;
        for (int i = 0; i < sample.length; i++) {
            if (sample[i] == '\n') {
                lines++;
                end = i + 1;
            }
        }
        return lines == 0 ? Math.max(1, sample.length) : (double) end / lines;
    }

    /** What is in an hour folder, by name. */
    private static List<Entry> list(Path dir) throws IOException {
        List<Entry> entries = new ArrayList<>();
        Files.walkFileTree(dir, Set.of(), 1, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) {
                entries.add(new Entry(f.getFileName().toString(), attrs.size(), attrs.isRegularFile()));
                return FileVisitResult.CONTINUE;
            }
        });
        entries.sort(Comparator.comparing(Entry::name));
        return entries;
    }

    // ---- Compacting ----

    private boolean isOld(HourDir hour) {
        return hour.end() <= now() - COMPACT_AGE_MS;
    }

    /**
     * The files to combine, in order, by the name of the file they go in. Empty
     * if the folder is already compact, or has a folder in it that PikaReader
     * didn't make.
     */
    private static SortedMap<String, List<String>> slots(List<Entry> entries) {
        SortedMap<String, List<String>> slots = new TreeMap<>();
        for (Entry e : entries) {
            if (!e.isFile()) {
                return new TreeMap<>();
            }
            Matcher m = READ_FILE.matcher(e.name());
            if (m.matches()) {
                int minute = Integer.parseInt(m.group(2)) / COMPACT_MINUTES * COMPACT_MINUTES;
                slots.computeIfAbsent(String.format(Locale.ROOT, "%s-%02d-00.000.dat", m.group(1), minute), k -> new ArrayList<>()).add(e.name());
            }
        }
        return slots.values().stream().allMatch(l -> l.size() == 1) ? new TreeMap<>() : slots;
    }

    private void compact(Job j, BooleanSupplier reading) throws IOException {
        recover();
        List<HourDir> hours = TagFiles.allHours(db, dirZone).stream().filter(this::isOld).toList();
        j.total = hours.size();
        long from = 0;
        long to = 0;
        boolean stopped = false;
        try {
            for (HourDir hour : hours) {
                if (reading.getAsBoolean()) {
                    stopped = true;
                    break;
                }
                List<Entry> entries = list(hour.path());
                SortedMap<String, List<String>> slots = slots(entries);
                if (!slots.isEmpty() && compactHour(hour.path(), entries, slots)) {
                    from += slots.values().stream().mapToLong(List::size).sum();
                    to += slots.size();
                }
                j.done++;
            }
        } finally {
            // Clears the work folder. After an error this also puts back a
            // folder that was being swapped.
            recover();
        }
        String result = from == 0 ? "There was nothing to compact."
                : String.format("Combined %,d files into %,d.", from, to);
        if (stopped) {
            j.finish("stopped", result + " Stopped because the readers started reading. Run it again to do the rest.");
        } else {
            j.finish("done", result);
        }
    }

    /**
     * Combine the files of one hour folder. The new folder is built on the
     * side and then swapped in, so wherever the power is pulled either the old
     * folder or the new one is there in full, and never both.
     *
     * @return false if the folder was left alone because it changed meanwhile
     */
    private boolean compactHour(Path hour, List<Entry> entries, SortedMap<String, List<String>> slots) throws IOException {
        Path rel = db.relativize(hour);
        Path fresh = db.resolve(WORK_DIR).resolve("new").resolve(rel);
        Path old = db.resolve(WORK_DIR).resolve("old").resolve(rel);
        Files.createDirectories(fresh);
        Files.createDirectories(old.getParent());

        for (var slot : slots.entrySet()) {
            join(hour, slot.getValue(), fresh.resolve(slot.getKey()));
        }
        // Anything else in the folder is kept as it is
        for (Entry e : entries) {
            if (!READ_FILE.matcher(e.name()).matches()) {
                join(hour, List.of(e.name()), fresh.resolve(e.name()));
            }
        }
        TagFiles.syncDirectory(fresh);

        files.writeLock().lock();
        try {
            synchronized (writeLock) {
                // A unit without a clock battery can start in the past and
                // write new reads into an old folder
                if (!list(hour).equals(entries)) {
                    logger.warn("Not compacting {}: it has new reads", hour);
                    deleteAll(fresh);
                    return false;
                }
                Files.move(hour, old, StandardCopyOption.ATOMIC_MOVE);
                Files.move(fresh, hour, StandardCopyOption.ATOMIC_MOVE);
                // On disk before the old folder is deleted
                TagFiles.syncDirectory(hour.getParent());
                TagFiles.syncDirectory(old.getParent());
                TagFiles.syncDirectory(fresh.getParent());
            }
        } finally {
            files.writeLock().unlock();
        }
        deleteAll(old);
        return true;
    }

    /** Join files byte for byte, so even a line that can't be read is kept. */
    private static void join(Path dir, List<String> names, Path target) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        try (FileOutputStream out = new FileOutputStream(target.toFile())) {
            for (String name : names) {
                int last = '\n';
                try (InputStream in = Files.newInputStream(dir.resolve(name))) {
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        out.write(buffer, 0, n);
                        last = buffer[n - 1];
                    }
                }
                // A file cut short mustn't run into the next one
                if (last != '\n' && names.size() > 1) {
                    out.write('\n');
                }
            }
            out.getFD().sync();
        }
    }

    /**
     * Finish or undo a swap that was cut off (by a power loss, or an error),
     * and clear the work folder. Run at startup before any reads are loaded,
     * and before each job.
     *
     * The new folder leaves "new" in the second step of the swap. So if it is
     * still there, or the hour folder is missing, the old folder is the one to
     * keep; otherwise the swap was done and only the clean-up is left.
     */
    void recover() throws IOException {
        Path work = db.resolve(WORK_DIR);
        if (!Files.isDirectory(work)) {
            return;
        }
        files.writeLock().lock();
        try {
            synchronized (writeLock) {
                Path oldRoot = work.resolve("old");
                for (HourDir h : TagFiles.allHours(oldRoot, dirZone)) {
                    Path rel = oldRoot.relativize(h.path());
                    Path hour = db.resolve(rel);
                    if (!Files.exists(hour)) {
                        logger.warn("Putting back {}: compacting it was cut off", hour);
                        Files.createDirectories(hour.getParent());
                        Files.move(h.path(), hour, StandardCopyOption.ATOMIC_MOVE);
                        TagFiles.syncDirectory(hour.getParent());
                    } else if (Files.exists(work.resolve("new").resolve(rel))) {
                        // New reads were written to the hour while it was
                        // missing. Fails, keeping both, if a name is taken.
                        for (Entry e : list(h.path())) {
                            Files.move(h.path().resolve(e.name()), hour.resolve(e.name()));
                        }
                        TagFiles.syncDirectory(hour);
                    }
                }
                deleteAll(work);
            }
        } finally {
            files.writeLock().unlock();
        }
    }

    // ---- Removing ----

    private void remove(Job j, long before, BooleanSupplier reading) throws IOException {
        flush.run();
        recover();
        List<HourDir> hours = TagFiles.allHours(db, dirZone).stream().filter(h -> h.end() <= before).toList();
        j.total = hours.size();
        long removed = 0;
        long left = 0;
        long done = Long.MIN_VALUE;
        boolean stopped = false;
        for (HourDir hour : hours) {
            if (reading.getAsBoolean()) {
                stopped = true;
                break;
            }
            files.writeLock().lock();
            try {
                synchronized (writeLock) {
                    long[] counts = delete(hour.path());
                    removed += counts[0];
                    left += counts[1];
                    // Then the day, month and year folders if they are empty
                    Path dir = hour.path().getParent();
                    while (!dir.equals(db) && deleteIfEmpty(dir)) {
                        dir = dir.getParent();
                    }
                    TagFiles.syncDirectory(dir);
                }
            } finally {
                files.writeLock().unlock();
            }
            done = hour.end();
            j.done++;
        }
        // The reads in memory go too, or a rewind would still send them
        forget.accept(stopped ? done : before);

        String result = String.format("Removed %,d files.", removed);
        if (left > 0) {
            result += String.format(" %,d files could not be removed (another program may be using them). Run it again to remove them.", left);
        }
        if (stopped) {
            j.finish("stopped", result + " Stopped because the readers started reading. Run it again to do the rest.");
        } else {
            j.finish(left > 0 ? "failed" : "done", result);
        }
    }

    /** False if the folder has something in it, or can't be deleted. */
    private static boolean deleteIfEmpty(Path dir) {
        try {
            Files.delete(dir);
            return true;
        } catch (DirectoryNotEmptyException ex) {
            return false;
        } catch (IOException ex) {
            logger.warn("Unable to remove the folder {}: {}", dir, ex.toString());
            return false;
        }
    }

    /** Delete a folder and everything in it, or fail. */
    private static void deleteAll(Path dir) throws IOException {
        long left = delete(dir)[1];
        if (left > 0) {
            throw new IOException("Unable to delete " + left + " files in " + dir);
        }
    }

    /**
     * Delete a folder and as much of what is in it as possible. Windows won't
     * delete a file that another program has open.
     *
     * @return how many files were deleted, and how many could not be
     */
    private static long[] delete(Path dir) throws IOException {
        long[] counts = new long[2];
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) {
                try {
                    Files.delete(f);
                    counts[0]++;
                } catch (NoSuchFileException ex) {
                    // already gone
                } catch (IOException ex) {
                    counts[1]++;
                    logger.warn("Unable to delete {}: {}", f, ex.toString());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException ex) {
                deleteIfEmpty(d);
                return FileVisitResult.CONTINUE;
            }
        });
        return counts;
    }
}
