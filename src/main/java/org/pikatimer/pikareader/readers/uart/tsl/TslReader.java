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
package org.pikatimer.pikareader.readers.uart.tsl;

import com.google.auto.service.AutoService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.pikatimer.pikareader.readers.RFIDReader;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;
import org.pikatimer.pikareader.readers.uart.ModuleException;
import org.pikatimer.pikareader.readers.uart.UartProfile;
import org.pikatimer.pikareader.readers.uart.UartReader;
import org.pikatimer.pikareader.readers.uart.tsl.StormProtocol.Command;
import org.pikatimer.pikareader.readers.uart.tsl.StormProtocol.Field;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pikatimer.pikareader.readers.uart.tsl.StormProtocol.*;

/**
 * TSL 3N1X modules: 3113, 3115, 3117, 3119 (one port), 3417 and 3419 (four).
 *
 * Each antenna gets one of the module's command banks. With several antennas
 * the banks run as a repeating sequence until the abort byte. With one, or if
 * the module rejects the sequence, PikaReader starts the banks one by one
 * ("stepping"), which leaves short gaps.
 *
 * A tag report doesn't say which antenna read it. That comes from the bank
 * header sent before it.
 *
 * There is no antenna detect command. The module refuses to transmit into a
 * port without a (well matched) antenna, so an idle module is checked with a
 * short, low power inventory on each port, and while reading a port whose
 * round fails is left out and checked again every 30 seconds.
 *
 * Nothing is written to the module's non-volatile settings (the "sy"
 * command), such as its region.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
@AutoService(RFIDReader.class)
public class TslReader extends UartReader {

    private static final Logger logger = LoggerFactory.getLogger(TslReader.class);

    private static final long COMMAND_MS = 1000;
    private static final int PROBE_BANK = 9;
    private static final int MAX_ANTENNAS = PROBE_BANK;
    private static final int MIN_POWER_CDBM = 100;
    private static final int MAX_POWER_CDBM = 3000;
    // A port is given up on after this many failed rounds in a row
    private static final int MAX_FAILED_ROUNDS = 3;
    // Every antenna in the sequence should have had a turn by then
    private static final long SEQUENCE_CHECK_MS = 5000;

    // What the module said it is
    private String moduleType = "";
    private Integer regionCode = null;
    private int maxPowerCdbm = MAX_POWER_CDBM;
    private int antennaCount = 1;

    // Configuration sent to the module
    private int modeIndex = 0;
    private final Map<Integer, Integer> bankOf = new TreeMap<>(); // antenna -> bank

    // While reading
    private boolean running = false; // an inventory has started and not ended
    private boolean stepping = false;
    private boolean sequenceRejected = false;
    private List<Integer> active = List.of(); // the antennas in use
    private int step = 0;
    private int currentAntenna = 1;
    private long startedAt = 0;
    private final Map<Integer, Integer> turns = new HashMap<>(); // bank headers seen per antenna
    private final Map<Integer, Integer> failedRounds = new HashMap<>();
    private final Map<Integer, Long> retryAt = new HashMap<>(); // failed ports
    private int lastStopReason = 0;

    @Override
    public String getType() {
        return "TSL";
    }

    @Override
    protected UartReader newInstance() {
        return new TslReader();
    }

    @Override
    protected FrameDecoder newDecoder() {
        return new Decoder();
    }

    @Override
    protected List<Integer> defaultBauds() {
        return List.of(921600, 115200, 460800, 230400);
    }

    @Override
    protected String profileTable() {
        return "tsl_storm";
    }

    /*
     * Commands
     */
    /**
     * Send a command and collect the response up to its end marker.
     */
    private List<Field> execute(byte[] command, long timeoutMs) throws IOException, ModuleException {
        write(command);
        List<Field> response = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            byte[] frame = readFrame(100);
            if (frame == null) {
                continue;
            }
            for (Field f : parse(frame)) {
                if (f.token() == END) {
                    int code = (int) f.number();
                    if (code != OK) {
                        throw new ModuleException(error(code), code);
                    }
                    return response;
                }
                response.add(f);
            }
        }
        throw new IOException("the module didn't answer command '" + (char) command[3] + "'");
    }

    /*
     * Connecting
     */
    @Override
    protected boolean identify(int baud) throws IOException {
        // The first try can be eaten by a command that was cut off halfway
        for (int attempt = 0; attempt < 2; attempt++) {
            running = false;
            write(ABORT);
            drain(150, 1500);
            discardInput();
            try {
                describe(execute(new Command(MODULE_INFO).build(), 400));
                return true;
            } catch (ModuleException ex) {
                logger.debug("Reader {}: module info refused: {}", getID(), ex.getMessage());
            } catch (IOException ex) {
                // Nothing at this speed. If the port itself is gone, the next
                // write or read says so.
                logger.debug("Reader {}: nothing at {} baud", getID(), baud);
            }
        }
        return false;
    }

    private void describe(List<Field> info) {
        String firmware = "";
        String serial = "";
        moduleType = "";
        regionCode = null;
        maxPowerCdbm = MAX_POWER_CDBM;
        Integer count = null;
        for (Field f : info) {
            switch (f.token()) {
                case MODULE_TYPE ->
                    moduleType = f.text();
                case SERIAL ->
                    serial = f.text();
                case FIRMWARE ->
                    firmware = String.join(".", Arrays.stream(f.array(1)).mapToObj(Long::toString).toList());
                case REGION ->
                    regionCode = (int) f.number();
                case REGION_MAX_POWER ->
                    maxPowerCdbm = (int) f.number();
                case ANTENNA_COUNT ->
                    count = (int) f.number();
                default -> {
                }
            }
        }
        // Firmware before 1.1 doesn't report the count
        antennaCount = count != null && count > 0 ? count : (moduleType + serial).contains("34") ? 4 : 1;
        logger.info("Reader {}: TSL module {}, serial {}, firmware {}, {} antenna port(s), region {}, up to {} dBm", getID(),
                moduleType, serial, firmware, antennaCount, regionCode, maxPowerCdbm / 100.0);
    }

    @Override
    protected void setUp() {
        if (antennaCount > MAX_ANTENNAS) {
            logger.warn("Reader {}: only the first {} of its {} antennas can be used", getID(), MAX_ANTENNAS, antennaCount);
        }
        List<Integer> ports = new ArrayList<>();
        for (int i = 1; i <= Math.min(antennaCount, MAX_ANTENNAS); i++) {
            ports.add(i);
        }
        setPorts(ports);
        sequenceRejected = false;
        retryAt.clear();
    }

    /** Families for the module's region codes (protocol section on "sy -rr"). */
    static String regionFamily(Integer code) {
        if (code == null) {
            return null;
        }
        return switch (code) {
            case 0 ->
                "fcc";
            case 7, 17 -> // ETSI lower band; India is 865-867 MHz
                "etsi_lb";
            case 29 ->
                "etsi_hb";
            case 25 ->
                "japan";
            case 3, 4, 8, 9, 10, 12, 13, 14, 15, 16, 18, 19, 21, 23, 24, 27 ->
                "global_other";
            default ->
                null;
        };
    }

    @Override
    protected String detectedRegion() {
        return regionFamily(regionCode);
    }

    @Override
    protected String regionDescription() {
        return "TSL region code " + regionCode;
    }

    /*
     * Settings
     */
    @Override
    protected void configure(UartProfile p) throws IOException, ModuleException {
        modeIndex = 0;
        configureBanks(p);
    }

    /** Set up the banks with the first RF mode, from modeIndex on, that the module takes. */
    private void configureBanks(UartProfile p) throws IOException, ModuleException {
        int power = powerCdbm(p.powerDbm());
        List<Integer> antennas = enabledPorts();
        if (antennas.isEmpty()) {
            throw new ModuleException("every antenna port is disabled in \"Antenna Config\"", -1);
        }
        while (true) {
            int mode = p.rfModes().get(modeIndex);
            try {
                bankOf.clear();
                for (int i = 0; i < antennas.size(); i++) {
                    execute(new Command(BANK).number(BA_BANK, i).flag(BA_RESET).build(), COMMAND_MS);
                    execute(inventory(p, i, antennas.get(i), mode, power,
                            p.inventory(antennas.size() == 1 ? "single_antenna_dwell_ms" : "dwell_ms")), COMMAND_MS);
                    bankOf.put(antennas.get(i), i);
                }
                applied(mode, power / 100.0);
                return;
            } catch (ModuleException ex) {
                rejected(p, mode, ex); // throws if it was the last one
            }
        }
    }

    /** Move on to the next RF mode, or give up if there isn't one. */
    private void rejected(UartProfile p, int mode, ModuleException ex) throws ModuleException {
        logger.warn("Reader {}: mode {} not accepted: {}", getID(), p.describeMode(mode), ex.getMessage());
        if (modeIndex + 1 >= p.rfModes().size()) {
            throw ex;
        }
        modeIndex++;
    }

    private int powerCdbm(double dbm) {
        int max = Math.min(maxPowerCdbm, MAX_POWER_CDBM);
        return Math.max(MIN_POWER_CDBM, Math.min(max, (int) Math.round(dbm * 100)));
    }

    /** The settings for one bank, as in TSL's Continuous Inventory example. */
    static byte[] inventory(UartProfile p, int bank, int antenna, int mode, int powerCdbm, int durationMs) {
        return new Command(INVENTORY)
                .number(IR_BANK, bank)
                .number(IR_INITIAL_Q, p.initialQ())
                .number(IR_MAX_Q, p.inventory("max_q"))
                .number(IR_MIN_Q, p.inventory("min_q"))
                .number(IR_MIN_Q_CYCLES, p.inventory("min_q_cycles"))
                .number(IR_FIXED_Q, 0)
                .number(IR_SESSION, p.session())
                .number(IR_SELECT, 0)
                .number(IR_TARGET, 0)
                .number(IR_DUAL_TARGET, 1)
                .number(IR_MAX_QUERIES, p.inventory("max_queries_since_epc"))
                .number(IR_ANTENNA, antenna)
                .number(IR_RF_MODE, mode)
                .number(IR_POWER, powerCdbm)
                .number(IR_REPORTS, REPORT_EPC | REPORT_RSSI | REPORT_BANK_HEADER | REPORT_SUMMARY)
                .number(IR_STOP_TAGS, 0)
                .number(IR_STOP_ROUNDS, 0)
                .number(IR_STOP_MS, durationMs)
                .build();
    }

    private static boolean isSettingsError(int code) {
        return code == E_PARAMETER || code == 7 || code == E_NOT_PERMITTED;
    }

    /*
     * Reading
     */
    @Override
    protected void startInventory() throws IOException, ModuleException {
        List<Integer> ports = new ArrayList<>(bankOf.keySet());
        ports.removeIf(retryAt::containsKey);
        if (ports.isEmpty()) {
            // Every port has failed. Try them all again.
            retryAt.clear();
            ports.addAll(bankOf.keySet());
        }
        active = List.copyOf(ports);
        step = 0;
        currentAntenna = active.getFirst();
        turns.clear();
        failedRounds.clear();
        startedAt = System.currentTimeMillis();
        lastStopReason = 0;
        stepping = active.size() == 1 || sequenceRejected;
        if (!stepping) {
            byte[] banks = new byte[active.size()];
            for (int i = 0; i < banks.length; i++) {
                banks[i] = bankOf.get(active.get(i)).byteValue();
            }
            try {
                execute(new Command(BANK).bytes(BA_SEQUENCE, banks).number(BA_REPEAT, 1).number(BA_STOP_ROUNDS, 0)
                        .number(BA_STOP_TAGS, 0).number(BA_STOP_MS, 0).build(), COMMAND_MS);
                write(new Command(BANK).flag(BA_GO_SEQUENCE).build());
                running = true;
            } catch (ModuleException ex) {
                stepInstead("the module doesn't accept the bank sequence: " + ex.getMessage());
            }
        }
        if (stepping) {
            goStep();
        }
    }

    private void stepInstead(String why) {
        logger.warn("Reader {}: {}. Starting each antenna's round from here instead.", getID(), why);
        sequenceRejected = true;
        stepping = true;
    }

    private void goStep() throws IOException {
        currentAntenna = active.get(step % active.size());
        lastStopReason = 0;
        write(new Command(BANK).number(BA_BANK, bankOf.get(currentAntenna)).flag(BA_GO).build());
        running = true;
    }

    @Override
    protected void pollInventory() throws IOException, ModuleException {
        byte[] frame = readFrame(100);
        if (frame != null) {
            Integer end = handle(parse(frame));
            if (end != null) {
                ended(end);
            }
        }
        if (!isReading()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (retryAt.values().stream().anyMatch(t -> now >= t)) {
            retryFailedPorts(now);
        } else if (!stepping && now - startedAt > SEQUENCE_CHECK_MS && turns.size() < active.size() && !turns.isEmpty()
                && turns.values().stream().anyMatch(n -> n > 10)) {
            // Its idea of the sequence isn't ours
            stopInventory();
            stepInstead("only antennas " + turns.keySet() + " of " + active + " are being read");
            startInventory();
        }
    }

    /**
     * Handle one frame sent while reading.
     *
     * @return the end code if the inventory has ended, otherwise null
     */
    private Integer handle(List<Field> fields) {
        Integer end = null;
        byte[] epc = null;
        double rssi = -100;
        for (Field f : fields) {
            switch (f.token()) {
                case BANK_HEADER -> {
                    long[] h = f.array(2);
                    if (h.length > 1 && bankOf.containsKey((int) h[1])) {
                        currentAntenna = (int) h[1];
                        turns.merge(currentAntenna, 1, Integer::sum);
                    }
                }
                case TAG -> {
                    reportTag(epc, currentAntenna, rssi);
                    epc = null;
                    rssi = -100;
                }
                case EPC ->
                    epc = f.value();
                case RSSI ->
                    // cdBm, a signed 16-bit value
                    rssi = (short) f.number() / 100.0;
                case SUMMARY -> {
                    long[] s = f.array(4);
                    if (s.length > 3) {
                        roundEnded((int) s[3]);
                    }
                }
                case MESSAGE ->
                    logger.info("Reader {}: message from the module: {}", getID(), f.text());
                case END ->
                    end = (int) f.number();
                default -> {
                }
            }
        }
        reportTag(epc, currentAntenna, rssi);
        return end;
    }

    /** A round on the current antenna is over. */
    private void roundEnded(int reason) {
        lastStopReason = reason;
        if (isRfError(reason)) {
            int failures = failedRounds.merge(currentAntenna, 1, Integer::sum);
            logger.debug("Reader {} antenna {}: round failed, reason {}", getID(), currentAntenna, reason);
            if (failures == MAX_FAILED_ROUNDS) {
                logger.warn("Reader {} antenna {}: {} rounds in a row failed (reason {})", getID(), currentAntenna, failures, reason);
                setAntennaConnected(currentAntenna, false);
            }
        } else if (reason != STOP_TOO_HOT) {
            // It could transmit
            failedRounds.remove(currentAntenna);
            setAntennaConnected(currentAntenna, true);
        }
    }

    private static boolean isRfError(int reason) {
        return reason >= STOP_RF_ERROR && reason <= STOP_DEVICE_ERROR || reason >= STOP_RF_PACKET && reason <= STOP_RF_NO_RESPONSE;
    }

    /** The module has stopped by itself. Decide how to go on. */
    private void ended(int code) throws IOException, ModuleException {
        running = false;
        if (lastStopReason == STOP_TOO_HOT) {
            pauseReading("the module is too hot", timing.hotMs());
        } else if (code == E_RF_START) {
            if (!stepping && !turns.containsKey(currentAntenna)) {
                stepInstead("unable to tell which antenna of the sequence failed");
                goStep();
            } else {
                portFailed(currentAntenna);
            }
        } else if (isSettingsError(code)) {
            // It took the settings, but won't run with them
            rejected(profile(), appliedMode(), new ModuleException(error(code), code));
            configureBanks(profile());
            startInventory();
        } else if (code != OK) {
            pauseReading(error(code) + (code == E_NO_REGION ? ". Set the module's region with TSL's own software" : ""), timing.retryMs());
        } else if (failedRounds.getOrDefault(currentAntenna, 0) >= MAX_FAILED_ROUNDS) {
            portFailed(currentAntenna);
        } else if (stepping) {
            if (isRfError(lastStopReason)) {
                pause(100); // don't hammer a module in trouble
            }
            step++;
            goStep();
        } else {
            logger.debug("Reader {}: the sequence ended by itself (reason {}). Starting it again.", getID(), lastStopReason);
            pause(100);
            startInventory();
        }
    }

    /** Leave a port out until it is time to try it again. */
    private void portFailed(int antenna) throws IOException, ModuleException {
        setAntennaConnected(antenna, false);
        retryAt.put(antenna, System.currentTimeMillis() + timing.portRetryMs());
        if (retryAt.keySet().containsAll(bankOf.keySet())) {
            pauseReading("no antenna port can transmit. Check the antennas and cables", timing.retryMs());
            return;
        }
        startInventory();
    }

    /** Check the failed ports that are due, which interrupts reading. */
    private void retryFailedPorts(long now) throws IOException, ModuleException {
        stopInventory();
        for (int antenna : List.copyOf(retryAt.keySet())) {
            if (now >= retryAt.get(antenna)) {
                if (probe(antenna)) {
                    retryAt.remove(antenna);
                } else {
                    retryAt.put(antenna, now + timing.portRetryMs());
                }
            }
        }
        startInventory();
    }

    @Override
    protected void stopInventory() throws IOException {
        for (int attempt = 0; running && attempt < 2; attempt++) {
            write(ABORT);
            long deadline = System.currentTimeMillis() + COMMAND_MS;
            while (running && System.currentTimeMillis() < deadline) {
                byte[] frame = readFrame(100);
                if (frame != null && handle(parse(frame)) != null) {
                    running = false;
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
        if (!portsDue) {
            execute(new Command(MODULE_INFO).build(), COMMAND_MS);
            return;
        }
        for (int antenna : List.copyOf(bankOf.keySet())) {
            probe(antenna);
        }
    }

    /**
     * Try a short, low power round on a port. It uses session 0, so it doesn't
     * mark the tags as read for the real session.
     *
     * @return false if the module couldn't transmit
     */
    private boolean probe(int antenna) throws IOException, ModuleException {
        UartProfile p = profile();
        try {
            execute(new Command(BANK).number(BA_BANK, PROBE_BANK).flag(BA_RESET).build(), COMMAND_MS);
            execute(new Command(INVENTORY)
                    .number(IR_BANK, PROBE_BANK)
                    .number(IR_SESSION, 0)
                    .number(IR_DUAL_TARGET, 0)
                    .number(IR_ANTENNA, antenna)
                    .number(IR_RF_MODE, p.rfModes().getLast())
                    .number(IR_POWER, powerCdbm(p.inventory("probe_power_dbm")))
                    .number(IR_REPORTS, REPORT_SUMMARY)
                    .number(IR_STOP_MS, p.inventory("probe_ms"))
                    .build(), COMMAND_MS);
            for (Field f : execute(new Command(BANK).number(BA_BANK, PROBE_BANK).flag(BA_GO).build(), COMMAND_MS)) {
                if (f.token() == SUMMARY) {
                    long[] s = f.array(4);
                    if (s.length > 3 && (isRfError((int) s[3]) || s[3] == STOP_TOO_HOT)) {
                        logger.debug("Reader {} antenna {}: check failed, reason {}", getID(), antenna, s[3]);
                        return false; // no evidence either way about the antenna
                    }
                }
            }
            setAntennaConnected(antenna, true);
            return true;
        } catch (ModuleException ex) {
            if (ex.getCode() != E_RF_START) {
                throw ex;
            }
            setAntennaConnected(antenna, false);
            return false;
        }
    }
}
