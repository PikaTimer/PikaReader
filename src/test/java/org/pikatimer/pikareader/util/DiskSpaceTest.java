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
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class DiskSpaceTest {

    private static final String LINUX = """
            Filesystem      Inodes  IUsed   IFree IUse% Mounted on
            /dev/mmcblk0p2 1000000 900000  100000   90% /
            """;

    @TempDir
    Path dir;

    @Test
    void readsTheFreeInodesOnLinuxAndMacOS() {
        assertEquals(10.0, DiskSpace.parseDf(LINUX), 0.001);
        assertEquals(75.0, DiskSpace.parseDf("""
                Filesystem   512-blocks       Used Available Capacity iused      ifree %iused  Mounted on
                /dev/disk3s5 1942700360 1033413672 860296424    55%     250        750    25%   /System/Volumes/Data
                """), 0.001);
        // A long device name can push the figures onto the next line
        assertEquals(10.0, DiskSpace.parseDf("""
                Filesystem      Inodes  IUsed   IFree IUse% Mounted on
                /dev/mapper/a-very-long-volume-name
                               1000000 900000  100000   90% /
                """), 0.001);
    }

    @Test
    void noInodeFiguresMeansNoLimit() {
        // btrfs, and vfat
        assertNull(DiskSpace.parseDf("""
                Filesystem     Inodes IUsed IFree IUse% Mounted on
                /dev/sda1           0     0     0     - /data
                """));
        assertNull(DiskSpace.parseDf("""
                Filesystem     Inodes IUsed IFree IUse% Mounted on
                /dev/sda1           -     -     -     - /data
                """));
        assertNull(DiskSpace.parseDf(""));
        assertNull(DiskSpace.parseDf("Filesystem 512-blocks Used Available Capacity Mounted on\n/dev/sda1 1 1 1 1% /\n"));
    }

    @Test
    void theLowerOfTheTwoIsTheLimit() {
        DiskSpace inodes = new DiskSpace(1000, 600, 60.0, 10.0);
        assertTrue(inodes.inodeLimited());
        assertEquals(10.0, inodes.availablePercent());

        DiskSpace space = new DiskSpace(1000, 100, 10.0, 60.0);
        assertFalse(space.inodeLimited());
        assertEquals(10.0, space.availablePercent());

        DiskSpace noInodes = new DiskSpace(1000, 100, 10.0, null);
        assertFalse(noInodes.inodeLimited());
        assertEquals(10.0, noInodes.availablePercent());
    }

    @Test
    void inodesAreOnlyCheckedOnLinuxAndMacOS() throws IOException {
        AtomicInteger runs = new AtomicInteger();
        DiskSpace.Df df = p -> {
            runs.incrementAndGet();
            return LINUX;
        };
        for (String os : new String[]{"Windows 11", "Windows Server 2022", "FreeBSD", ""}) {
            DiskSpace d = DiskSpace.of(dir, os, df);
            assertNull(d.inodePercent(), os);
            assertFalse(d.inodeLimited(), os);
            assertEquals(d.spacePercent(), d.availablePercent(), os);
        }
        assertEquals(0, runs.get());

        assertEquals(10.0, DiskSpace.of(dir, "Linux", df).inodePercent(), 0.001);
        assertEquals(10.0, DiskSpace.of(dir, "Mac OS X", df).inodePercent(), 0.001);
        assertEquals(2, runs.get());
    }

    @Test
    void onlySpaceCountsIfDfFails() throws IOException {
        DiskSpace d = DiskSpace.of(dir, "Linux", p -> {
            throw new IOException("no df");
        });
        assertNull(d.inodePercent());
        assertTrue(d.totalBytes() > 0);
        assertTrue(d.spacePercent() > 0 && d.spacePercent() <= 100);
    }

    @Test
    void readsThisComputer() throws IOException {
        DiskSpace d = DiskSpace.of(dir);
        assertTrue(d.freeBytes() > 0 && d.freeBytes() <= d.totalBytes());
        if (System.getProperty("os.name").startsWith("Mac")) {
            assertNotNull(d.inodePercent());
        }
    }
}
