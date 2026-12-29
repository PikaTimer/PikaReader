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
package org.pikatimer.pikareader.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How much room is left on the filesystem that holds a folder.
 *
 * A filesystem can run out of space or, with a lot of small files, out of
 * inodes (one per file or folder). ext4 sets the number of inodes when it is
 * formatted, so PikaReader's small read files can use them all up with most of
 * the space still free.
 *
 * Inodes are only looked at on Linux and macOS. Windows has nothing like them,
 * and some Linux filesystems (btrfs, vfat) have no limit; then only the space
 * counts and inodePercent is null.
 *
 * @param totalBytes the size of the filesystem
 * @param freeBytes the space PikaReader can still use
 * @param spacePercent the free space, in % (as df works it out)
 * @param inodePercent the free inodes, in %, or null if there is no limit
 */
public record DiskSpace(long totalBytes, long freeBytes, double spacePercent, Double inodePercent) {

    private static final Logger logger = LoggerFactory.getLogger(DiskSpace.class);

    private static final int DF_TIMEOUT_S = 5;

    /** Runs "df -i" on a folder and returns what it printed. */
    @FunctionalInterface
    interface Df {

        String run(Path path) throws IOException;
    }

    public static DiskSpace of(Path path) throws IOException {
        return of(path, System.getProperty("os.name", ""), DiskSpace::runDf);
    }

    static DiskSpace of(Path path, String osName, Df df) throws IOException {
        FileStore store = Files.getFileStore(path);
        long total = store.getTotalSpace();
        long usable = store.getUsableSpace();
        // Like df: the space kept back for root counts as neither used nor free
        long used = total - store.getUnallocatedSpace();
        double spacePercent = percent(usable, used + usable);

        Double inodePercent = null;
        if (hasInodes(osName)) {
            try {
                inodePercent = parseDf(df.run(path));
            } catch (IOException ex) {
                logger.debug("Unable to read the free inodes of {}", path, ex);
            }
        }
        return new DiskSpace(total, usable, spacePercent, inodePercent);
    }

    /** True if the inodes will run out before the space does. */
    public boolean inodeLimited() {
        return inodePercent != null && inodePercent < spacePercent;
    }

    /** What is left, in %: the lower of the free space and the free inodes. */
    public double availablePercent() {
        return inodeLimited() ? inodePercent : spacePercent;
    }

    private static double percent(long free, long total) {
        return total <= 0 ? 0 : 100.0 * free / total;
    }

    static boolean hasInodes(String osName) {
        String os = osName.toLowerCase(Locale.ROOT);
        return os.startsWith("linux") || os.startsWith("mac");
    }

    /**
     * The free inodes in %, from the output of "df -i", or null if there are
     * no figures. Linux and macOS order the columns differently, so they are
     * found by name.
     */
    static Double parseDf(String output) {
        List<String> lines = output.lines().filter(l -> !l.isBlank()).toList();
        if (lines.size() < 2) {
            return null;
        }
        List<String> header = Arrays.asList(lines.get(0).strip().toLowerCase(Locale.ROOT).split("\\s+"));
        int usedColumn = header.indexOf("iused");
        int freeColumn = header.indexOf("ifree");
        // Some versions wrap the line after a long device name
        String[] values = String.join(" ", lines.subList(1, lines.size())).strip().split("\\s+");
        if (usedColumn < 0 || freeColumn < 0 || Math.max(usedColumn, freeColumn) >= values.length) {
            return null;
        }
        try {
            long used = Long.parseLong(values[usedColumn]);
            long free = Long.parseLong(values[freeColumn]);
            return used + free <= 0 ? null : percent(free, used + free);
        } catch (NumberFormatException ex) {
            return null; // "-" where there is no figure
        }
    }

    private static String runDf(Path path) throws IOException {
        ProcessBuilder command = new ProcessBuilder("df", "-i", path.toAbsolutePath().toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        command.environment().put("LC_ALL", "C"); // the column names in English
        Process p = command.start();
        try {
            p.getOutputStream().close();
            // df only writes a line or two, which fits in the pipe
            if (!p.waitFor(DF_TIMEOUT_S, TimeUnit.SECONDS)) {
                throw new IOException("df didn't finish");
            }
            return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running df", ex);
        } finally {
            p.destroyForcibly();
        }
    }
}
