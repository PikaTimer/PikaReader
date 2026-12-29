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

import com.google.auto.service.AutoService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.json.JSONObject;
import org.pikatimer.pikareader.readers.RFIDReader;
import org.pikatimer.pikareader.readers.profiles.ProfileManager;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;
import org.pikatimer.pikareader.readers.uart.ModuleException;
import org.pikatimer.pikareader.readers.uart.UartProfile;
import org.pikatimer.pikareader.readers.uart.UartReader;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.Reply;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.StartForm;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.Stats;
import org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.TagReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pikatimer.pikareader.readers.uart.thingmagic.MercuryProtocol.*;

/**
 * ThingMagic Mercury modules: the M6e, M6e-i, M6e Micro and M6e Nano, and the
 * M7e Pico, Deka, Hecto, Mega and Tera.
 *
 * The module reads continuously and streams each read. Its own duplicate
 * filter is turned off, since PikaReader needs every read to find the peak.
 *
 * It only transmits once it has a region, which it forgets when it is turned
 * off unless one was saved in it. In order: "Module Region" in the reader's
 * config, the region saved in the module, and the config's "Region". Without
 * any of them it doesn't read.
 *
 * The antenna ports come from the module's antenna detection: a command while
 * idle, and statistics streamed with the reads. The M6e family only sees
 * antennas with a DC path to ground, so ports it calls disconnected are still
 * read on, unless the module itself refuses to.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
@AutoService(RFIDReader.class)
public class ThingMagicReader extends UartReader {

    private static final Logger logger = LoggerFactory.getLogger(ThingMagicReader.class);

    private static final String MODULE_REGION = "Module Region";

    private static final long COMMAND_MS = 1000;
    private static final long STOP_MS = 3000;
    // Starting the firmware from the bootloader takes about 650 ms
    private static final long BOOT_MS = 3000;
    /** Reads take about 40 bytes each, so 115200 allows some 300 a second */
    private static final int FAST_BAUD = 921600;

    // Version reply, byte 4
    private static final int M6E = 0x18;
    private static final int M6E_I = 0x19;
    private static final int M6E_MICRO = 0x20;
    private static final int M6E_NANO = 0x30;
    private static final int M7E = 0x38;

    /** Where the version reply says which M7e it is */
    private static final int M7E_VARIANT = 6;

    // What the module said it is
    private Reply version = null;
    private int model = 0;
    private int region = 0; // 0 = none
    private int minPowerCdbm = 0;
    private int maxPowerCdbm = 3000;
    private boolean canDetectAntennas = true;

    // While reading
    private boolean running = false;
    private StartForm form = StartForm.WITH_STATS;
    private Set<Integer> excluded = Set.of(); // ports the module refuses to use
    private long retryAt = 0;

    @Override
    public String getType() {
        return "THINGMAGIC";
    }

    @Override
    protected UartReader newInstance() {
        return new ThingMagicReader();
    }

    @Override
    protected FrameDecoder newDecoder() {
        return new Decoder();
    }

    @Override
    protected List<Integer> defaultBauds() {
        return List.of(115200, FAST_BAUD, 460800, 230400, 57600, 38400, 19200, 9600);
    }

    @Override
    protected String profileTable() {
        return isM6eFamily() ? "thingmagic_m6e" : "thingmagic_m7e";
    }

    private boolean isM6eFamily() {
        return model == M6E || model == M6E_I || model == M6E_MICRO || model == M6E_NANO;
    }

    /** The code for a "Module Region" name, or null. */
    static Integer moduleRegion(String s) {
        return REGIONS.get(s.strip().toUpperCase(Locale.ROOT));
    }

    /*
     * Commands
     */
    private Reply execute(int opcode, int... data) throws IOException, ModuleException {
        return execute(COMMAND_MS, opcode, data);
    }

    private Reply execute(long timeoutMs, int opcode, int... data) throws IOException, ModuleException {
        write(command(opcode, data));
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            byte[] frame = readFrame(100);
            if (frame == null) {
                continue;
            }
            Reply r = Reply.of(frame);
            if (r.opcode() == opcode) {
                if (r.status() != S_OK) {
                    throw new ModuleException(error(r.status()), r.status());
                }
                return r;
            }
            checkForReboot(r);
        }
        throw new IOException(String.format("the module didn't answer command 0x%02X", opcode));
    }

    private static void checkForReboot(Reply r) throws IOException {
        if (r.opcode() == BOOT_FIRMWARE) {
            throw new IOException("the module restarted. Check its power supply");
        }
    }

    private static int[] u32(long v) {
        return new int[]{(int) (v >> 24) & 0xFF, (int) (v >> 16) & 0xFF, (int) (v >> 8) & 0xFF, (int) v & 0xFF};
    }

    /*
     * Connecting
     */
    @Override
    protected boolean identify(int baud) throws IOException {
        running = false;
        write(stopCommand());
        drain(150, 1500);
        discardInput();
        return readVersion(300);
    }

    private boolean readVersion(long timeoutMs) {
        try {
            Reply r = execute(timeoutMs, VERSION);
            if (r.data().length < 20) {
                return false;
            }
            version = r;
            model = r.u8(4);
            return true;
        } catch (ModuleException | IOException ex) {
            logger.debug("Reader {}: no version: {}", getID(), ex.getMessage());
            return false;
        }
    }

    @Override
    protected void setUp() throws IOException, ModuleException {
        if (version.u32(16) == 0) {
            // It supports no protocols, so this is the bootloader talking
            logger.info("Reader {}: starting the module's firmware", getID());
            execute(BOOT_MS, BOOT_FIRMWARE);
            drain(100, 500);
            if (!readVersion(COMMAND_MS) || version.u32(16) == 0) {
                throw new IOException("the module's firmware didn't start. It may need a firmware update");
            }
        }
        logger.info("Reader {}: ThingMagic {}, firmware {}", getID(), modelName(), String.format("%02X.%02X.%02X.%02X",
                version.u8(12), version.u8(13), version.u8(14), version.u8(15)));
        raiseBaud();

        execute(SET_PROTOCOL, 0, GEN2);
        try {
            execute(SET_READER_OPTION, 1, OPTION_READ_FILTER, 0);
        } catch (ModuleException ex) {
            warnOnce("Reader " + getID() + ": unable to turn off the module's duplicate filter: " + ex.getMessage()
                    + ". It may send too few reads to find when a tag was closest.");
        }
        Reply power = execute(GET_READ_POWER, 1);
        maxPowerCdbm = power.s16(3);
        minPowerCdbm = power.s16(5);

        setRegion();

        canDetectAntennas = true;
        form = StartForm.WITH_STATS;
        excluded = Set.of();
        setPorts(IntStream.rangeClosed(1, portCount()).boxed().toList());
        if (isM6eFamily()) {
            detectAntennas();
        }
        logger.info("Reader {}: {} antenna port(s), region {}, {} to {} dBm", getID(), getAntennaStatus().size(), regionName(region),
                minPowerCdbm / 100.0, maxPowerCdbm / 100.0);
    }

    private String modelName() {
        return switch (model) {
            case M6E ->
                "M6e";
            case M6E_I ->
                "M6e-i";
            case M6E_MICRO ->
                "M6e Micro";
            case M6E_NANO ->
                "M6e Nano";
            case M7E ->
                "M7e " + switch (version.u8(M7E_VARIANT)) {
                    case 0 ->
                        "Pico";
                    case 1 ->
                        "Deka";
                    case 2 ->
                        "Hecto";
                    case 3 ->
                        "Mega";
                    case 4 ->
                        "Tera";
                    default ->
                        "(variant " + version.u8(M7E_VARIANT) + ")";
                };
            default ->
                String.format("model 0x%02X (not a known one)", model);
        };
    }

    /** How many ports the model has. Antenna detection corrects it. */
    private int portCount() {
        return switch (model) {
            case M6E, M6E_I ->
                4;
            case M6E_MICRO ->
                2;
            case M7E ->
                switch (version.u8(M7E_VARIANT)) {
                    case 3 ->
                        2;
                    case 4 ->
                        4;
                    default ->
                        1;
                };
            default ->
                1;
        };
    }

    /** The module goes back to its saved speed when it is turned off. */
    private void raiseBaud() throws IOException, ModuleException {
        Integer baud = currentBaud();
        if (configuredBaud() != null || baud >= FAST_BAUD) {
            return;
        }
        try {
            execute(SET_BAUD, u32(FAST_BAUD)); // answered at the old speed
        } catch (ModuleException ex) {
            logger.warn("Reader {}: staying at {} baud: {}", getID(), baud, ex.getMessage());
            return;
        }
        switchBaud(FAST_BAUD);
        if (readVersion(COMMAND_MS)) {
            return;
        }
        // It may have changed speed even though nothing usable comes back
        write(command(SET_BAUD, u32(baud)));
        switchBaud(baud);
        if (!readVersion(COMMAND_MS)) {
            throw new IOException("the module stopped answering at " + FAST_BAUD + " baud. Set \"Baud\": " + baud + " for this reader");
        }
        logger.warn("Reader {}: the link doesn't work at {} baud. Staying at {}, which limits it to a few hundred reads a second.",
                getID(), FAST_BAUD, baud);
    }

    /*
     * Region
     */
    private void setRegion() throws IOException, ModuleException {
        region = execute(GET_REGION).u8(0);
        String configured = readerConfig.optString(MODULE_REGION, "").strip();
        Integer wanted = configured.isEmpty() ? null : moduleRegion(configured);
        if (wanted == null && !configured.isEmpty()) {
            // Don't guess which rules a misspelled region was meant to be
            region = 0;
            warnOnce("Reader " + getID() + ": unknown \"" + MODULE_REGION + "\" '" + configured + "', so it can't read. Regions: " + REGIONS.keySet());
            return;
        }
        if (wanted == null && region == 0) {
            wanted = forFamily(ProfileManager.getInstance().getConfiguredRegion());
        }
        if (wanted != null && wanted != region) {
            try {
                execute(SET_REGION, wanted);
                region = wanted;
            } catch (ModuleException ex) {
                region = 0;
                Reply r = execute(GET_REGIONS);
                List<String> available = IntStream.range(0, r.data().length).mapToObj(i -> regionName(r.u8(i))).toList();
                logger.error("Reader {}: unable to set the module to region {}: {}. It supports {}", getID(), regionName(wanted),
                        ex.getMessage(), available);
            }
        }
        if (region == 0) {
            warnOnce("Reader " + getID() + ": the module has no region, so it can't read. Set \"Region\" to fcc, etsi_lb or etsi_hb, or set "
                    + "\"" + MODULE_REGION + "\" for this reader, for example \"AU\".");
        }
    }

    /** Only the families that stand for a single set of rules. */
    private static Integer forFamily(String family) {
        return family == null ? null : switch (family) {
            case "fcc" ->
                REGIONS.get("NA");
            case "etsi_lb" ->
                REGIONS.get("EU3");
            case "etsi_hb" ->
                REGIONS.get("EU4");
            default ->
                null;
        };
    }

    static String regionName(int code) {
        return REGIONS.entrySet().stream().filter(e -> e.getValue() == code).map(Map.Entry::getKey).findFirst()
                .orElse(code == 0 ? "none" : "number " + code);
    }

    @Override
    protected String detectedRegion() {
        return switch (regionName(region)) {
            case "none", "OPEN" ->
                null;
            case "NA", "NA2", "NA3", "NA4" ->
                "fcc";
            case "EU", "EU2", "EU3", "IN" ->
                "etsi_lb";
            case "EU4" ->
                "etsi_hb";
            case "JP", "JP2", "JP3" ->
                "japan";
            case String s when REGIONS.containsKey(s) ->
                "global_other";
            default ->
                null;
        };
    }

    @Override
    protected String regionDescription() {
        return "module region " + regionName(region);
    }

    /*
     * Settings
     */
    @Override
    protected void configure(UartProfile p) throws IOException, ModuleException {
        if (enabledPorts().isEmpty()) {
            throw new ModuleException("every antenna port is disabled in \"Antenna Config\"", -1);
        }
        gen2(G2_SESSION, p.session());
        gen2(G2_TARGET, 0, 0); // A until no tags are left, then B
        gen2(G2_Q, 0); // dynamic
        try {
            gen2(G2_INITIAL_Q, 1, p.initialQ());
        } catch (ModuleException ex) {
            logger.debug("Reader {}: no initial Q setting: {}", getID(), ex.getMessage());
        }

        Integer applied = null;
        for (Integer mode : p.rfModes()) {
            try {
                setMode(p, mode);
                applied = mode;
                break;
            } catch (ModuleException ex) {
                logger.warn("Reader {}: mode {} not accepted: {}", getID(), p.describeMode(mode), ex.getMessage());
            }
        }
        if (applied == null) {
            warnOnce("Reader " + getID() + ": the module accepted none of the profile's reader modes, so it uses its own.");
        }

        int power = Math.max(minPowerCdbm, Math.min(maxPowerCdbm, (int) Math.round(p.powerDbm() * 100)));
        execute(SET_READ_POWER, power >> 8 & 0xFF, power & 0xFF);
        applied(applied, power / 100.0);
    }

    private void gen2(int parameter, int... value) throws IOException, ModuleException {
        int[] data = new int[value.length + 2];
        data[0] = GEN2;
        data[1] = parameter;
        System.arraycopy(value, 0, data, 2, value.length);
        execute(SET_PROTOCOL_PARAM, data);
    }

    private void setMode(UartProfile p, int mode) throws IOException, ModuleException {
        if (!isM6eFamily()) {
            gen2(G2_RF_MODE, mode >> 8, mode & 0xFF);
            return;
        }
        JSONObject link = p.data().getJSONObject("link_settings").optJSONObject(Integer.toString(mode));
        if (link == null) {
            throw new ModuleException("reader-profiles.json has no such mode for this module", -1);
        }
        gen2(G2_LINK_FREQUENCY, link.getInt("blf"));
        gen2(G2_TAG_ENCODING, link.getInt("tag_encoding"));
        gen2(G2_TARI, link.getInt("tari"));
    }

    /*
     * Reading
     */
    @Override
    protected void startInventory() throws IOException, ModuleException {
        if (region == 0) {
            throw new ModuleException("the module has no region set", -1);
        }
        List<Integer> ports = new ArrayList<>(enabledPorts());
        ports.removeAll(excluded);
        if (ports.isEmpty()) {
            excluded = Set.of();
            ports.addAll(enabledPorts());
        }
        // The M6e family takes pairs of transmit and receive ports
        List<Integer> list = new ArrayList<>();
        list.add(isM6eFamily() ? 0x02 : 0x82);
        for (Integer port : ports) {
            list.add(port);
            if (isM6eFamily()) {
                list.add(port);
            }
        }
        execute(SET_ANTENNAS, list.stream().mapToInt(Integer::intValue).toArray());

        while (true) {
            try {
                start();
                return;
            } catch (ModuleException ex) {
                // From 0x0400 on it isn't about the command
                if (form == StartForm.OLD || ex.getCode() >= S_NO_TAGS) {
                    throw ex;
                }
                form = StartForm.values()[form.ordinal() + 1];
                logger.info("Reader {}: the module refuses to start reading: {}. Trying the command's {} form.", getID(), ex.getMessage(), form);
            }
        }
    }

    private void start() throws IOException, ModuleException {
        write(startCommand(profile().inventory("on_time_ms"), form));
        running = true;
        long deadline = System.currentTimeMillis() + COMMAND_MS;
        while (System.currentTimeMillis() < deadline) {
            byte[] frame = readFrame(100);
            if (frame == null) {
                continue;
            }
            Reply r = Reply.of(frame);
            if (r.opcode() == MULTI_PROTOCOL_OP) {
                if (r.status() != S_OK) {
                    running = false;
                    throw new ModuleException(error(r.status()), r.status());
                }
                return;
            }
            checkForReboot(r);
            handleStreamed(r);
        }
        throw new IOException("the module didn't start reading when asked");
    }

    @Override
    protected void pollInventory() throws IOException, ModuleException {
        byte[] frame = readFrame(100);
        if (frame != null) {
            Reply r = Reply.of(frame);
            checkForReboot(r);
            if (r.opcode() == MULTI_PROTOCOL_OP) {
                if (r.status() != S_OK || isStopped(r)) {
                    logger.warn("Reader {}: the module stopped reading by itself. Status 0x{}. Starting it again.", getID(),
                            Integer.toHexString(r.status()));
                    running = false;
                    startInventory();
                }
                return;
            }
            switch (handleStreamed(r)) {
                case S_TOO_HOT -> {
                    stopInventory();
                    pauseReading(error(S_TOO_HOT), timing.hotMs());
                    return;
                }
                case S_BUFFER_FULL -> { // this ends the stream
                    logger.warn("Reader {}: {}. Starting it again.", getID(), error(r.status()));
                    stopInventory();
                    startInventory();
                    return;
                }
                case S_NO_ANTENNA, S_HIGH_RETURN_LOSS, S_BAD_ANTENNA_CONFIG -> {
                    antennaRefused(r.status());
                    return;
                }
                default -> {
                }
            }
        }
        if (!excluded.isEmpty() && System.currentTimeMillis() >= retryAt) {
            stopInventory();
            detectAntennas();
            excluded = missingPorts();
            retryAt = System.currentTimeMillis() + timing.portRetryMs();
            startInventory();
        }
    }

    private static boolean isStopped(Reply r) {
        return r.data().length > 0 && r.u8(0) == 2;
    }

    /**
     * Handle a frame sent while reading.
     *
     * @return its status
     */
    private int handleStreamed(Reply r) {
        if (r.opcode() != READ_MULTIPLE) {
            return S_OK;
        }
        if (r.status() != S_OK) {
            if (r.status() != S_NO_TAGS) {
                logger.debug("Reader {}: {}", getID(), error(r.status()));
            }
            return r.status();
        }
        try {
            switch (parseStreamed(r)) {
                case TagReport t ->
                    reportTag(t.epc(), port(t.antenna()), t.rssi());
                case Stats s ->
                    s.connected().forEach(this::portDetected);
                default -> {
                }
            }
        } catch (IndexOutOfBoundsException ex) {
            logger.warn("Reader {}: unable to read a tag report", getID(), ex);
        }
        return S_OK;
    }

    /** The M6e family sends the transmit port in the high four bits, 0 = 16. */
    private int port(int antenna) {
        if (!isM6eFamily()) {
            return antenna;
        }
        int tx = antenna >> 4;
        return tx == 0 ? 16 : tx;
    }

    private void portDetected(int port, boolean detected) {
        if (getAntennaStatus().containsKey(port)) {
            setAntennaConnected(port, detected);
        }
    }

    private Set<Integer> missingPorts() {
        Map<Integer, String> status = getAntennaStatus();
        return Set.copyOf(enabledPorts().stream().filter(p -> DISCONNECTED.equals(status.get(p))).toList());
    }

    /** The module won't transmit on one of the ports, but not which one. */
    private void antennaRefused(int status) throws IOException, ModuleException {
        stopInventory();
        detectAntennas();
        Set<Integer> missing = missingPorts();
        if (missing.isEmpty() || missing.equals(excluded) || missing.size() == enabledPorts().size()) {
            excluded = Set.of();
            pauseReading(error(status), timing.retryMs());
            return;
        }
        logger.warn("Reader {}: {}. Reading without port(s) {}.", getID(), error(status), missing);
        excluded = missing;
        retryAt = System.currentTimeMillis() + timing.portRetryMs();
        startInventory();
    }

    @Override
    protected void stopInventory() throws IOException {
        for (int attempt = 0; running && attempt < 2; attempt++) {
            write(stopCommand());
            long deadline = System.currentTimeMillis() + STOP_MS / 2;
            while (running && System.currentTimeMillis() < deadline) {
                byte[] frame = readFrame(100);
                if (frame == null) {
                    continue;
                }
                Reply r = Reply.of(frame);
                checkForReboot(r);
                if (r.opcode() == MULTI_PROTOCOL_OP && (r.status() != S_OK || isStopped(r))) {
                    running = false; // every read has been sent by now
                } else {
                    handleStreamed(r);
                }
            }
        }
        if (running) {
            throw new IOException("the module didn't stop reading when asked");
        }
    }

    /*
     * Antenna checks
     */
    @Override
    protected void idleCheck(boolean portsDue) throws IOException, ModuleException {
        // The M6e family checks with a DC current. The M7e transmits, so it
        // needs a region and is checked less often.
        if (canDetectAntennas && (isM6eFamily() || portsDue && region != 0)) {
            detectAntennas();
        } else {
            execute(VERSION);
        }
    }

    private void detectAntennas() throws IOException {
        if (!canDetectAntennas) {
            return;
        }
        try {
            Reply r = execute(GET_ANTENNAS, 5);
            List<Integer> ports = new ArrayList<>();
            for (int i = 1; i + 1 < r.data().length; i += 2) {
                ports.add(r.u8(i));
            }
            if (ports.isEmpty()) {
                return;
            }
            setPorts(ports);
            for (int i = 1; i + 1 < r.data().length; i += 2) {
                setAntennaConnected(r.u8(i), r.u8(i + 1) == 1);
            }
        } catch (ModuleException ex) {
            logger.info("Reader {}: this module can't detect antennas: {}. A port shows as connected once it reads a tag.", getID(), ex.getMessage());
            canDetectAntennas = false;
        }
    }
}
