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
package org.pikatimer.pikareader.readers.uart.chafon;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.pikatimer.pikareader.readers.uart.UartReader;
import org.pikatimer.pikareader.readers.uart.UartReaderTestBase;
import org.pikatimer.pikareader.readers.uart.chafon.ChafonProtocol.Info;
import org.pikatimer.pikareader.readers.uart.chafon.ChafonProtocol.Reply;
import org.pikatimer.pikareader.readers.uart.chafon.ChafonProtocol.Tag;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The inventory replies are from real readers, from the tests of
 * github.com/wabson/chafon-rfid (MIT licence).
 */
class ChafonReaderTest extends UartReaderTestBase {

    private static final String EPC_1 = "300833B2DDD9014000000001";
    private static final String EPC_2 = "300833B2DDD9014000000002";

    private static final String ONE_TAG = "1500010301010c0000000000000000000003136bb1a5";
    private static final String ANTENNA_3 = "1500010304010c49440000000000000a0003346425c0";
    private static final String TWO_TAGS = "2300010301020c0000000000000000000003136b0c0000000000000000000003146c70f2";
    private static final String NO_TAGS = "0700010101001e4b";

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static Reply reply(String hex) {
        byte[] b = HexFormat.of().parseHex(hex);
        var decoder = new ChafonProtocol.Decoder();
        decoder.add(b, b.length);
        byte[] frame = decoder.next();
        assertNotNull(frame, "checksum");
        return Reply.of(frame);
    }

    /*
     * Protocol
     */
    @Test
    void encodesTheReaderInfoCommand() {
        assertEquals("04ff211995", hex(ChafonProtocol.command(ChafonProtocol.BROADCAST, ChafonProtocol.READER_INFO)));
    }

    @Test
    void decodesRealInventoryReplies() {
        Reply r = reply(ONE_TAG);
        assertEquals(ChafonProtocol.INVENTORY, r.command());
        assertEquals(ChafonProtocol.S_MORE, r.status());
        List<Tag> tags = ChafonProtocol.tags(r);
        assertEquals(1, tags.size());
        assertEquals("000000000000000000000313", hex(tags.getFirst().epc()));
        assertEquals(0x6B, tags.getFirst().rssi());

        assertEquals("49440000000000000a000334", hex(ChafonProtocol.tags(reply(ANTENNA_3)).getFirst().epc()));

        tags = ChafonProtocol.tags(reply(TWO_TAGS));
        assertEquals(2, tags.size());
        assertEquals("000000000000000000000314", hex(tags.get(1).epc()));
        assertEquals(0x6C, tags.get(1).rssi());

        assertEquals(ChafonProtocol.S_DONE, reply(NO_TAGS).status());
        assertTrue(ChafonProtocol.tags(reply(NO_TAGS)).isEmpty());
    }

    @Test
    void findsFramesInAnyStream() {
        byte[] damaged = HexFormat.of().parseHex(TWO_TAGS);
        damaged[12] ^= 0x20;
        // There is no start byte, so the garbage claims a length
        byte[] stream = HexFormat.of().parseHex("09ff" + ONE_TAG + hex(damaged) + NO_TAGS + TWO_TAGS);
        for (int chunk = 1; chunk <= stream.length; chunk++) {
            var decoder = new ChafonProtocol.Decoder();
            StringBuilder found = new StringBuilder();
            byte[] f;
            for (int i = 0; i < stream.length; i += chunk) {
                byte[] part = Arrays.copyOfRange(stream, i, Math.min(stream.length, i + chunk));
                decoder.add(part, part.length);
                while ((f = decoder.next()) != null) {
                    found.append(hex(f)).append(' ');
                }
            }
            while ((f = decoder.nextAfterIdle()) != null) {
                found.append(hex(f)).append(' ');
            }
            assertEquals(ONE_TAG + " " + NO_TAGS + " " + TWO_TAGS + " ", found.toString(), "in pieces of " + chunk);
        }
    }

    @Test
    void knowsTheBands() {
        // US: 902.75 + n * 0.5 MHz, channels 0 to 49
        Info us = new Info(0, "2.20", 0, 2, 0, 49, false);
        assertEquals("fcc", us.regionFamily());
        assertEquals(914750, us.middleKhz());
        Info eu = new Info(0, "2.20", 0, 4, 0, 14, false);
        assertEquals("etsi_lb", eu.regionFamily());
        assertEquals(866500, eu.middleKhz());
        assertNull(new Info(0, "2.20", 0, 5, 0, 14, false).middleKhz());
    }

    /*
     * With a module
     */
    private FakeChafon module() {
        FakeChafon m = new FakeChafon(4, 115200);
        m.tags.put(1, EPC_1);
        m.tags.put(2, EPC_2);
        return m;
    }

    @Test
    void readsOnEveryAntennaAndStops() {
        FakeChafon m = module();
        connect(new ChafonReader(), m, config("CHAFON"));
        assertEquals(53, m.mode);
        assertEquals("fcc", reader.getProfileSettings().getString("region"));
        assertTrue(m.antennaCheck);
        assertEquals(Set.of(1, 2, 3, 4), reader.getAntennaStatus().keySet());

        reader.startReading();
        assertTrue(reader.isReading());
        waitForRead(EPC_1, 1);
        waitForRead(EPC_2, 2);
        waitFor("both targets", () -> m.targets.equals(Set.of(0, 1)));
        assertFalse(read(EPC_1, 2) || read(EPC_2, 1), "antennas mixed up");
        assertEquals(2, m.session);
        assertEquals(4, m.q);
        assertEquals(75.0 - 129, reads.getFirst().getPeakRSSI());

        reader.stopReading();
        assertFalse(reader.isReading());
        int count = reads.size();
        assertDoesNotThrow(() -> Thread.sleep(100));
        assertEquals(count, reads.size());
    }

    @Test
    void savesNothingInTheModule() {
        FakeChafon m = module();
        connect(new ChafonReader(), m, config("CHAFON"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        assertEquals(List.of("power", "mode"), m.log);
    }

    @Test
    void takesASignedRssiAsDbm() {
        FakeChafon m = module();
        m.rssi = 0xC4;
        connect(new ChafonReader(), m, config("CHAFON"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        assertEquals(-60.0, reads.getFirst().getPeakRSSI());
    }

    @Test
    void takesOverAModuleThatReadsByItself() {
        FakeChafon m = module();
        m.readsByItself = true;
        connect(new ChafonReader(), m, config("CHAFON"));
        assertFalse(m.readsByItself);
        reader.startReading();
        waitForRead(EPC_1, 1);
        assertTrue(reads.stream().noneMatch(r -> r.getEPC().equals("BBBB")), "reads PikaReader didn't ask for");
    }

    @Test
    void raisesASlowModulesSpeed() {
        FakeChafon m = new FakeChafon(4, 57600);
        m.tags.put(1, EPC_1);
        connect(new ChafonReader(), m, config("CHAFON"));
        assertTrue(m.log.contains("baud 6"));
        reader.startReading();
        waitForRead(EPC_1, 1);
    }

    @Test
    void leavesAConfiguredSpeedAlone() {
        FakeChafon m = new FakeChafon(4, 57600);
        m.tags.put(1, EPC_1);
        connect(new ChafonReader(), m, config("CHAFON").put("Baud", 57600));
        assertFalse(m.log.contains("baud 6"));
        reader.startReading();
        waitForRead(EPC_1, 1);
    }

    @Test
    void worksWithOlderFirmware() {
        FakeChafon m = module();
        m.onlyShortForm = true;
        m.unknownCommands.addAll(List.of(0x51, 0x66, 0x6E, 0x77, 0x94));
        m.rejectedModes.add(53);
        connect(new ChafonReader(), m, config("CHAFON"));
        assertEquals(15, m.mode);
        assertEquals(Set.of(1, 2, 3, 4), reader.getAntennaStatus().keySet(), "counted by return loss");
        reader.startReading();
        waitForRead(EPC_1, 1);
        waitForRead(EPC_2, 2);
        assertEquals(2, m.session);
        assertEquals(4, m.q);
    }

    @Test
    void onePortModule() {
        FakeChafon m = new FakeChafon(1, 115200);
        m.tags.put(1, EPC_1);
        connect(new ChafonReader(), m, config("CHAFON"));
        assertEquals(Set.of(1), reader.getAntennaStatus().keySet());
        reader.startReading();
        waitForRead(EPC_1, 1);
    }

    @Test
    void limitsTheRegionsModes() {
        FakeChafon m = module();
        m.band = FakeChafon.BAND_EU;
        connect(new ChafonReader(), m, config("CHAFON"));
        assertEquals("etsi_lb", reader.getProfileSettings().getString("region"));
        assertEquals(5, m.mode);
    }

    @Test
    void anUnknownRegionStillReads() {
        FakeChafon m = module();
        m.band = FakeChafon.BAND_UKRAINE;
        connect(new ChafonReader(), m, config("CHAFON"));
        assertFalse(reader.getProfileSettings().getJSONArray("warnings").isEmpty());
        reader.startReading();
        waitForRead(EPC_1, 1);
    }

    @Test
    void showsAntennasWhileIdle() {
        FakeChafon m = module();
        m.missingAntennas.add(4);
        connect(new ChafonReader(), m, config("CHAFON"));
        waitForAntenna(4, UartReader.DISCONNECTED);
        waitForAntenna(1, UartReader.CONNECTED);
        m.missingAntennas.clear();
        m.missingAntennas.add(1);
        waitForAntenna(4, UartReader.CONNECTED);
        waitForAntenna(1, UartReader.DISCONNECTED);
    }

    @Test
    void showsAntennasWhileReading() {
        FakeChafon m = module();
        connect(new ChafonReader(), m, config("CHAFON"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.missingAntennas.add(1);
        waitForAntenna(1, UartReader.DISCONNECTED);
        reads.clear();
        waitForRead(EPC_2, 2);
        assertTrue(reader.isReading());
        m.missingAntennas.clear();
        waitForAntenna(1, UartReader.CONNECTED);
        waitForRead(EPC_1, 1);
    }

    @Test
    void leavesOutADisabledPort() {
        FakeChafon m = module();
        JSONObject c = config("CHAFON").put("Antenna Config", new JSONObject().put("1", "Disabled"));
        connect(new ChafonReader(), m, c);
        reader.startReading();
        waitForRead(EPC_2, 2);
        assertFalse(reads.stream().anyMatch(r -> r.getReaderAntenna() == 1));
        assertEquals("Disabled", reader.getAntennaStatus().get(1));
    }

    @Test
    void pausesWhenTheModuleKeepsFailing() {
        FakeChafon m = module();
        connect(new ChafonReader(), m, config("CHAFON"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.fault = ChafonProtocol.S_COMMAND_FAILED;
        waitFor("a pause", () -> !reader.isReading());
        m.fault = -1;
        reads.clear();
        waitForRead(EPC_1, 1);
    }

    @Test
    void stoppingWhilePausedOrDisconnectedIsFinal() throws InterruptedException {
        FakeChafon m = module();
        connect(new ChafonReader(), m, config("CHAFON"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.fault = ChafonProtocol.S_COMMAND_FAILED;
        waitFor("a pause", () -> !reader.isReading());
        reader.stopReading();
        m.fault = -1;
        reads.clear();
        Thread.sleep(400);
        assertFalse(reader.isReading());
        assertTrue(reads.isEmpty());

        reader.startReading();
        waitForRead(EPC_1, 1);
        m.unplug();
        waitFor("disconnect", () -> !reader.isConnected());
        reader.stopReading();
        reads.clear();
        m.plugIn();
        waitFor("reconnect", reader::isConnected);
        Thread.sleep(300);
        assertFalse(reader.isReading());
        assertTrue(reads.isEmpty());
    }

    @Test
    void resumesAfterTheModuleLosesPower() {
        FakeChafon m = module();
        connect(new ChafonReader(), m, config("CHAFON"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.unplug();
        waitFor("disconnect", () -> !reader.isConnected());
        reads.clear();
        m.plugIn();
        waitForRead(EPC_1, 1);
        assertEquals(53, m.mode, "set again");
        assertTrue(m.antennaCheck);
    }

    @Test
    void appliesAProfileChangeWhileConnected() {
        FakeChafon m = module();
        connect(new ChafonReader(), m, config("CHAFON"));
        profile("start_side_panels");
        reader.applyProfile();
        assertEquals(7, m.mode);
    }
}
