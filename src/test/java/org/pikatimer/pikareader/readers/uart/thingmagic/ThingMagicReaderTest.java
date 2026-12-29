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
package org.pikatimer.pikareader.readers.uart.thingmagic;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.pikatimer.pikareader.readers.profiles.ProfileManager;
import org.pikatimer.pikareader.readers.uart.UartReader;
import org.pikatimer.pikareader.readers.uart.UartReaderTestBase;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.Reply;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.StartForm;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.Stats;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.TagReport;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The expected commands were captured from ThingMagic's own C API (1.37.4.8),
 * and the replies are ones it reads the same way.
 */
class ThingMagicReaderTest extends UartReaderTestBase {

    private static final String EPC_1 = "300833B2DDD9014000000001";
    private static final String EPC_2 = "300833B2DDD9014000000002";

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static Reply reply(String hex) {
        byte[] b = HexFormat.of().parseHex(hex);
        var decoder = new MercuryProtocol.Decoder();
        decoder.add(b, b.length);
        byte[] frame = decoder.next();
        assertNotNull(frame, "checksum");
        return Reply.of(frame);
    }

    /*
     * Protocol
     */
    @Test
    void encodesCommandsLikeTheVendor() {
        assertEquals("ff00031d0c", hex(MercuryProtocol.command(MercuryProtocol.VERSION)));
        assertEquals("ff0197084bb5", hex(MercuryProtocol.command(MercuryProtocol.SET_REGION, 8)));
        assertEquals("ff02920a8c4bd5", hex(MercuryProtocol.command(MercuryProtocol.SET_READ_POWER, 0x0A, 0x8C)));
        assertEquals("ff016105bdb8", hex(MercuryProtocol.command(MercuryProtocol.GET_ANTENNAS, 5)));
        assertEquals("ff02930005517d", hex(MercuryProtocol.command(MercuryProtocol.SET_PROTOCOL, 0, MercuryProtocol.GEN2)));
        assertEquals("ff039a010c00a35d", hex(MercuryProtocol.command(MercuryProtocol.SET_READER_OPTION, 1, MercuryProtocol.OPTION_READ_FILTER, 0)));
        assertEquals("ff049b0518015821bd", hex(MercuryProtocol.command(MercuryProtocol.SET_PROTOCOL_PARAM, 5, MercuryProtocol.G2_RF_MODE, 1, 0x58)));
        assertEquals("ff049b05160104c02f", hex(MercuryProtocol.command(MercuryProtocol.SET_PROTOCOL_PARAM, 5, MercuryProtocol.G2_INITIAL_Q, 1, 4)));
        assertEquals("ff152f000001220000050c228810051b00fa000000570b00c2b5", hex(MercuryProtocol.startCommand(250, StartForm.WITH_STATS)));
        assertEquals("ff032f0000025e86", hex(MercuryProtocol.stopCommand()));
    }

    @Test
    void decodesTagReports() {
        TagReport t = (TagReport) MercuryProtocol.parseStreamed(
                reply("ff212200008810051b00570101c402000000640500803000300833b2ddd9014000000002abcd38be"));
        assertEquals(EPC_2, hex(t.epc()).toUpperCase());
        assertEquals(2, t.antenna());
        assertEquals(-60, t.rssi());
    }

    @Test
    void decodesAReportWithEveryKindOfMetadata() {
        // A real report from a Nano, from the notes in SparkFun's library
        TagReport t = (TagReport) MercuryProtocol.parseStreamed(
                reply("ff2822000010001b01ff0101c4110e16400000012700000500000f00803000000000000000000000001545e94a561d"));
        assertEquals("000000000000000000001545", hex(t.epc()));
        assertEquals(0x11, t.antenna());
        assertEquals(-60, t.rssi());
    }

    @Test
    void decodesAntennaStatistics() {
        Stats s = (Stats) MercuryProtocol.parseStreamed(reply("ff1b2200008800051b02960082000129840002020290000801010201030104004036"));
        assertEquals(Map.of(1, true, 2, true, 3, true, 4, false), s.connected());
        assertEquals(41, s.temperature());
    }

    @Test
    void findsFramesInAnyStream() {
        String good = "ff212200008810051b00570101c402000000640500803000300833b2ddd9014000000002abcd38be";
        String end = "ff0022040084e0";
        byte[] damaged = HexFormat.of().parseHex(good);
        damaged[20] ^= 4;
        // A false start (ff 02), then good, damaged and good frames
        byte[] stream = HexFormat.of().parseHex("00ff02" + good + hex(damaged) + end + good);
        for (int chunk = 1; chunk <= stream.length; chunk++) {
            var decoder = new MercuryProtocol.Decoder();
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
            assertEquals(good + " " + end + " " + good + " ", found.toString(), "in pieces of " + chunk);
        }
    }

    /*
     * With a module
     */
    private FakeThingMagic module(int hardware) {
        FakeThingMagic m = new FakeThingMagic(hardware);
        m.tags.put(1, EPC_1);
        m.tags.put(2, EPC_2);
        return m;
    }

    private static JSONObject config() {
        return config("THINGMAGIC").put("Module Region", "NA");
    }

    @Test
    void m7eReadsOnEveryAntennaAndStops() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config());
        assertEquals(1, m.region);
        assertFalse(m.readFilter, "the module's duplicate filter must be off");
        assertEquals(344, m.gen2.get(MercuryProtocol.G2_RF_MODE));
        assertEquals(2, m.gen2.get(MercuryProtocol.G2_SESSION));
        assertEquals(0, m.gen2.get(MercuryProtocol.G2_TARGET));
        assertEquals(List.of("baud 921600"), m.log);
        assertEquals("fcc", reader.getProfileSettings().getString("region"));

        reader.startReading();
        assertTrue(reader.isReading());
        assertEquals(List.of(1, 2, 3, 4), m.searchList);
        waitForRead(EPC_1, 1);
        waitForRead(EPC_2, 2);
        assertFalse(read(EPC_1, 2) || read(EPC_2, 1), "antennas mixed up");
        assertEquals(-60.0, reads.getFirst().getPeakRSSI());

        reader.stopReading();
        assertFalse(reader.isReading());
        assertFalse(m.isReading());
    }

    @Test
    void m6eUsesItsOwnSettingsAndAntennaPairs() {
        FakeThingMagic m = module(FakeThingMagic.M6E);
        connect(new ThingMagicReader(), m, config());
        assertNull(m.gen2.get(MercuryProtocol.G2_RF_MODE));
        assertEquals(2, m.gen2.get(MercuryProtocol.G2_TAG_ENCODING)); // M4
        assertEquals(0, m.gen2.get(MercuryProtocol.G2_LINK_FREQUENCY)); // 250 kHz
        assertEquals(0, m.gen2.get(MercuryProtocol.G2_TARI)); // 25 us
        reader.startReading();
        assertEquals(List.of(1, 2, 3, 4), m.searchList);
        waitForRead(EPC_1, 1);
        waitForRead(EPC_2, 2);
        assertFalse(read(EPC_1, 2) || read(EPC_2, 1), "antennas mixed up");
    }

    @Test
    void takesOverAModuleThatIsStillReading() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.startReadingAlready();
        connect(new ThingMagicReader(), m, config());
        assertFalse(m.isReading());
        assertTrue(reads.isEmpty(), "reads from before PikaReader connected");
    }

    @Test
    void neverTransmitsWithoutARegion() throws InterruptedException {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config("THINGMAGIC"));
        reader.startReading();
        assertFalse(reader.isReading());
        Thread.sleep(300);
        assertEquals(0, m.starts);
        assertEquals("Connected", reader.getStatus());
        assertEquals(UartReader.UNKNOWN, reader.getAntennaStatus().get(1), "checking the antennas transmits too");
    }

    @Test
    void aMisspelledRegionIsNotReplacedByAnother() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.savedRegion = 1;
        m.region = 1;
        connect(new ThingMagicReader(), m, config("THINGMAGIC").put("Module Region", "AUS"));
        reader.startReading();
        assertFalse(reader.isReading());
        assertEquals(0, m.starts);
    }

    @Test
    void usesTheRegionSavedInTheModule() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.region = 8; // EU3
        connect(new ThingMagicReader(), m, config("THINGMAGIC"));
        assertEquals(8, m.region);
        assertEquals("etsi_lb", reader.getProfileSettings().getString("region"));
        assertEquals(241, m.gen2.get(MercuryProtocol.G2_RF_MODE));
        reader.startReading();
        waitForRead(EPC_1, 1);
    }

    @Test
    void aRejectedRegionMeansNoReading() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.rejectedRegions.add(11);
        m.region = 1;
        connect(new ThingMagicReader(), m, config("THINGMAGIC").put("Module Region", "AU"));
        reader.startReading();
        assertFalse(reader.isReading(), "the module's own region isn't the one asked for");
        assertEquals(0, m.starts);
    }

    @Test
    void fallsBackToAModeTheModuleAccepts() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.rejectedModes.add(344);
        connect(new ThingMagicReader(), m, config());
        assertEquals(241, m.gen2.get(MercuryProtocol.G2_RF_MODE));
    }

    @Test
    void worksWithoutStatistics() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.streamsStats = false;
        connect(new ThingMagicReader(), m, config());
        reader.startReading();
        assertTrue(reader.isReading());
        waitForRead(EPC_1, 1);
    }

    @Test
    void worksWithOldFirmware() {
        FakeThingMagic m = module(FakeThingMagic.M6E);
        m.onlyOldForm = true;
        connect(new ThingMagicReader(), m, config());
        reader.startReading();
        assertTrue(reader.isReading());
        waitForRead(EPC_2, 2);
        assertFalse(read(EPC_1, 2) || read(EPC_2, 1), "antennas mixed up");
    }

    @Test
    void m6eShowsItsAntennasWhileIdle() {
        FakeThingMagic m = module(FakeThingMagic.M6E);
        m.missingAntennas.add(4);
        connect(new ThingMagicReader(), m, config("THINGMAGIC")); // a DC check, so no region needed
        waitForAntenna(4, UartReader.DISCONNECTED);
        waitForAntenna(1, UartReader.CONNECTED);
        m.missingAntennas.clear();
        m.missingAntennas.add(1);
        waitForAntenna(4, UartReader.CONNECTED);
        waitForAntenna(1, UartReader.DISCONNECTED);
    }

    @Test
    void showsAntennasWhileReadingAndKeepsUsingThem() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config());
        reader.startReading();
        waitForAntenna(1, UartReader.CONNECTED);
        m.missingAntennas.add(1);
        waitForAntenna(1, UartReader.DISCONNECTED);
        assertEquals(1, m.starts, "it needn't restart");
        m.missingAntennas.clear();
        waitForAntenna(1, UartReader.CONNECTED);
        reads.clear();
        waitForRead(EPC_1, 1);
    }

    @Test
    void dropsAPortTheModuleRefusesUntilItIsBack() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.refusesMissingAntennas = true;
        connect(new ThingMagicReader(), m, config());
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.missingAntennas.add(1);
        waitForAntenna(1, UartReader.DISCONNECTED);
        waitFor("reading on the others", () -> m.searchList.equals(List.of(2, 3, 4)) && reader.isReading());
        reads.clear();
        waitForRead(EPC_2, 2);
        m.missingAntennas.clear();
        waitFor("every port", () -> m.searchList.equals(List.of(1, 2, 3, 4)));
        waitForRead(EPC_1, 1);
        assertEquals(UartReader.CONNECTED, reader.getAntennaStatus().get(1));
    }

    @Test
    void unknownUntilATagIsReadIfItCantDetect() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.detectsAntennas = false;
        m.streamsStats = false;
        connect(new ThingMagicReader(), m, config());
        assertEquals(Set.of(1, 2, 3, 4), reader.getAntennaStatus().keySet());
        reader.startReading();
        waitForRead(EPC_1, 1);
        waitForAntenna(1, UartReader.CONNECTED);
        assertEquals(UartReader.UNKNOWN, reader.getAntennaStatus().get(3));
    }

    @Test
    void restartsAfterItsBufferFills() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config());
        reader.startReading();
        waitForRead(EPC_1, 1);
        long before = System.currentTimeMillis();
        m.fault = MercuryProtocol.S_BUFFER_FULL;
        waitFor("a restart", () -> m.starts == 2);
        assertTrue(System.currentTimeMillis() - before < 1000, "sooner than the silence check");
        reads.clear();
        waitForRead(EPC_1, 1);
    }

    @Test
    void waitsForAHotModule() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config());
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.hot = true;
        waitFor("a pause", () -> !reader.isReading());
        m.hot = false;
        reads.clear();
        waitForRead(EPC_1, 1);
    }

    @Test
    void resumesAfterTheModuleRestartsOrLosesPower() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config());
        reader.startReading();
        waitForRead(EPC_1, 1);

        m.restart();
        waitFor("a new start", () -> m.starts == 2);
        assertEquals(1, m.region, "set again");
        reads.clear();
        waitForRead(EPC_1, 1);

        m.unplug();
        waitFor("disconnect", () -> !reader.isConnected());
        reads.clear();
        m.plugIn();
        waitForRead(EPC_1, 1);
        assertFalse(m.readFilter);
    }

    @Test
    void startsTheFirmwareFromTheBootloader() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        m.bootloader = true;
        connect(new ThingMagicReader(), m, config());
        assertFalse(m.bootloader);
        reader.startReading();
        waitForRead(EPC_1, 1);
    }

    @Test
    void leavesAConfiguredSpeedAlone() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config().put("Baud", 115200));
        assertTrue(m.log.isEmpty(), "a configured speed isn't changed: " + m.log);
        reader.startReading();
        waitForRead(EPC_1, 1);
    }

    @Test
    void appliesAProfileChange() {
        FakeThingMagic m = module(FakeThingMagic.M7E);
        connect(new ThingMagicReader(), m, config());
        profile("finish_side_panels");
        reader.applyProfile();
        assertEquals(241, m.gen2.get(MercuryProtocol.G2_RF_MODE));
        assertEquals("finish_side_panels", ProfileManager.getInstance().getCurrent().id());
    }
}
