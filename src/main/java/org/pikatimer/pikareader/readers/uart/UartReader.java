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
package org.pikatimer.pikareader.readers.uart;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.pikatimer.pikareader.conf.PikaConfig;
import org.pikatimer.pikareader.readers.RFIDReader;
import org.pikatimer.pikareader.readers.profiles.ProfileManager;
import org.pikatimer.pikareader.readers.profiles.ReaderProfile;
import org.pikatimer.pikareader.tags.TagRead;
import org.pikatimer.pikareader.tags.TagReadProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Base class for RFID modules on a serial port ("Device" in the config).
 *
 * One thread per reader owns the port. It connects, sets up the module, reads
 * and reconnects. The public methods only leave a request for that thread and
 * wait a limited time for it, so subclasses need no locking around their
 * commands: every abstract method below is called from the reader's thread.
 *
 * Reads are stamped with the time their bytes arrived here. The modules' own
 * timestamps are relative to something undocumented, so there is no reader
 * clock to set.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
public abstract class UartReader implements RFIDReader {

    private static final Logger logger = LoggerFactory.getLogger(UartReader.class);

    public static final String CONNECTED = "Connected";
    public static final String DISCONNECTED = "Disconnected";
    public static final String DISABLED = "Disabled";
    /** A port nothing has shown to be connected or disconnected yet */
    public static final String UNKNOWN = "Unknown";

    /**
     * How long things take. The tests use shorter times.
     *
     * @param reconnectMs wait before trying to connect again
     * @param idleCheckMs how often to check an idle module is still there
     * @param silenceMs how long a reading module may say nothing
     * @param retryMs wait before starting again after a refused start
     * @param hotMs pause for a module that is too hot
     * @param portRetryMs how often to check a port that lost its antenna, and
     * all ports of an idle module that has to transmit to check them
     */
    public record Timing(long reconnectMs, long idleCheckMs, long silenceMs, long retryMs, long hotMs, long portRetryMs) {

        public static final Timing DEFAULT = new Timing(5000, 5000, 10000, 10000, 30000, 30000);
    }

    private static final long START_WAIT_MS = 8000;
    private static final long STOP_WAIT_MS = 6000;
    private static final long PROFILE_WAIT_MS = 10000;
    // Repeat an unchanged connect error this often
    private static final int LOG_EVERY = 60;

    // Configuration
    private Integer readerID = -1;
    private String device = "";
    private Integer configuredBaud = null;
    protected JSONObject readerConfig = new JSONObject();
    protected Timing timing = Timing.DEFAULT;
    private final Set<Integer> disabledAntennas = new HashSet<>();
    private SerialLink.Opener opener = SttySerialLink::open;
    private Consumer<TagRead> sink;

    // Shared with the other threads
    private final Object stateLock = new Object();
    private volatile boolean running = true;
    private volatile boolean connected = false;
    private volatile boolean reading = false;
    private volatile boolean wantReading = false;
    private boolean profileRequested = false; // guarded by stateLock
    private int startAttempts = 0; // guarded by stateLock
    private volatile long startNotBefore = 0;
    private volatile UartProfile profile = null;
    private volatile Integer appliedMode = null;
    private volatile Double appliedDbm = null;
    private volatile List<String> moduleWarnings = List.of();
    private final Map<Integer, String> antennaStatus = new ConcurrentHashMap<>();
    private Thread thread;

    // Used only by the reader's thread
    private SerialLink link;
    private FrameDecoder decoder;
    private final byte[] chunk = new byte[4096];
    private long arrivalMillis = 0;
    private long lastFrameNanos = 0;
    private Integer lastGoodBaud = null;
    private String lastConnectError = null;
    private int connectFailures = 0;
    private String lastPause = null;

    /*
     * What each kind of module does
     */
    /** A new decoder for the module's frames. */
    protected abstract FrameDecoder newDecoder();

    /** The speeds to try when the config has no "Baud", best guess first. */
    protected abstract List<Integer> defaultBauds();

    /** The module's table in reader-profiles.json. */
    protected abstract String profileTable();

    /**
     * Stop whatever the module is doing (it may still be streaming reads from
     * before PikaReader restarted) and find out if it answers at this speed.
     *
     * @return false if nothing sensible comes back
     */
    protected abstract boolean identify(int baud) throws IOException;

    /**
     * Finish connecting to a module that answered: read what it is, and call
     * setPorts(). May change the speed of the link.
     */
    protected abstract void setUp() throws IOException, ModuleException;

    /** The region family the module is set to, or null if unknown. */
    protected abstract String detectedRegion();

    /** What the module says about its region, for the log. */
    protected abstract String regionDescription();

    /** Send the profile's settings to the module. It isn't reading. */
    protected abstract void configure(UartProfile p) throws IOException, ModuleException;

    /** Start reading. */
    protected abstract void startInventory() throws IOException, ModuleException;

    /**
     * Handle what the module sends while reading, for about 100 ms. May call
     * pauseReading().
     */
    protected abstract void pollInventory() throws IOException, ModuleException;

    /** Stop reading, passing on the reads still on their way. */
    protected abstract void stopInventory() throws IOException;

    /**
     * Called every idleCheckMs while connected and not reading. Must throw an
     * IOException if the module no longer answers, and may update the antenna
     * ports.
     *
     * @param portsDue true when it is time to check the ports in a way that
     * transmits (every portRetryMs)
     */
    protected abstract void idleCheck(boolean portsDue) throws IOException, ModuleException;

    /** A new reader of the same type, for create(). */
    protected abstract UartReader newInstance();

    /*
     * Setup
     */
    @Override
    public RFIDReader create(JSONObject config) {
        UartReader r = newInstance();
        TagReadProcessor processor = TagReadProcessor.getInstance();
        r.init(config, SttySerialLink::open, processor::processTagRead, Timing.DEFAULT);
        logger.warn("Reader {}: support for {} modules is EXPERIMENTAL. Test it with your own module and antennas before using it at a race.",
                r.readerID, r.getType());
        r.startThread();
        return r;
    }

    /** Everything create() does short of connecting. For create() and the tests. */
    public void init(JSONObject config, SerialLink.Opener opener, Consumer<TagRead> sink, Timing timing) {
        this.readerConfig = config;
        this.opener = opener;
        this.sink = sink;
        this.timing = timing;
        readerID = config.optInt("Index", 1);
        device = config.optString("Device", "").strip();
        if (config.has("Baud")) {
            int baud = config.optInt("Baud", 0);
            if (baud > 0) {
                configuredBaud = baud;
            } else {
                logger.warn("Reader {}: \"Baud\" must be a number such as 115200. Finding the speed instead.", readerID);
            }
        }
        ProfileManager.getInstance().checkReaderConfig(config, readerID, UartProfile.OVERRIDE_KEYS);

        JSONObject antennaConfig = config.optJSONObject("Antenna Config", new JSONObject());
        for (String k : antennaConfig.keySet()) {
            if (antennaConfig.optString(k).toLowerCase(Locale.ROOT).startsWith("disable")) {
                try {
                    disabledAntennas.add(Integer.valueOf(k.trim()));
                } catch (NumberFormatException ex) {
                    logger.warn("Ignoring Antenna Config entry '{}' for reader {}: not a port number", k, readerID);
                }
            }
        }
        logger.info("Created new {} reader with the following config: {}", getType(), config.toString(4));
    }

    public final void startThread() {
        // A platform thread: file reads would pin a virtual thread's carrier
        thread = Thread.ofPlatform().daemon().name(getType() + "-" + readerID).start(this::run);
    }

    /** Disconnect for good. For the tests. */
    public final void shutDown() throws InterruptedException {
        running = false;
        wake();
        if (thread != null) {
            thread.join(10000);
        }
    }

    /*
     * RFIDReader
     */
    @Override
    public final boolean usesSerialPort() {
        return true;
    }

    @Override
    public final Integer getID() {
        return readerID;
    }

    /** The serial device, since there is no IP address. */
    @Override
    public final String getIP() {
        return device;
    }

    @Override
    public final Boolean isReading() {
        return reading;
    }

    @Override
    public final Boolean isConnected() {
        return connected;
    }

    @Override
    public final String getStatus() {
        return reading ? "Reading" : connected ? CONNECTED : DISCONNECTED;
    }

    /** Nothing to set: reads are stamped here. */
    @Override
    public final void setClock() {
    }

    @Override
    public final Map<Integer, String> getAntennaStatus() {
        return new TreeMap<>(antennaStatus);
    }

    /** The reader's thread goes back to reading after a reconnect. */
    @Override
    public final boolean resumesReading() {
        return true;
    }

    @Override
    public final void startReading() {
        int attempts;
        synchronized (stateLock) {
            wantReading = true;
            startNotBefore = 0;
            attempts = startAttempts;
            stateLock.notifyAll();
        }
        if (!connected) {
            logger.info("Reader {} ({}) isn't connected. It starts reading once it is.", readerID, device);
            return;
        }
        // Also returns once the module has refused to start
        await(() -> reading || !connected || startAttempts != attempts, START_WAIT_MS);
    }

    @Override
    public final void stopReading() {
        wantReading = false;
        wake();
        if (!await(() -> !reading, STOP_WAIT_MS)) {
            logger.warn("Reader {} ({}) is taking a long time to stop", readerID, device);
        }
    }

    @Override
    public final void applyProfile() {
        synchronized (stateLock) {
            if (!connected) {
                return; // it is applied on the next connect
            }
            profileRequested = true;
            stateLock.notifyAll();
        }
        if (!await(() -> !profileRequested || !connected, PROFILE_WAIT_MS)) {
            logger.warn("Reader {} ({}) is taking a long time to apply the profile", readerID, device);
        }
    }

    @Override
    public final JSONObject getProfileSettings() {
        UartProfile p = profile;
        if (p == null) {
            return new JSONObject();
        }
        JSONObject o = p.toJSON(appliedMode, appliedDbm);
        o.put("experimental", true);
        List<String> warnings = new ArrayList<>(p.warnings());
        warnings.addAll(moduleWarnings);
        o.put("warnings", warnings);
        return o;
    }

    private boolean await(BooleanSupplier done, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        synchronized (stateLock) {
            while (!done.getAsBoolean()) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0) {
                    return false;
                }
                try {
                    stateLock.wait(left);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }

    private void wake() {
        synchronized (stateLock) {
            stateLock.notifyAll();
        }
    }

    /*
     * The reader's thread
     */
    private void run() {
        while (running) {
            try {
                connect();
                serve();
            } catch (InterruptedException ex) {
                return;
            } catch (IOException | ModuleException ex) {
                linkFailed(ex);
            } catch (RuntimeException ex) {
                logger.error("Reader {} ({}): unexpected error. Reconnecting.", readerID, device, ex);
            } finally {
                disconnect();
            }
            if (running) {
                await(() -> !running, timing.reconnectMs());
            }
        }
    }

    private void linkFailed(Exception ex) {
        if (connected) {
            logger.warn("Reader {} ({}) disconnected: {}", readerID, device, ex.getMessage());
            return;
        }
        String message = String.valueOf(ex.getMessage());
        if (!message.equals(lastConnectError) || connectFailures % LOG_EVERY == 0) {
            logger.warn("Unable to connect to reader {} ({}): {} Retrying every {} seconds.", readerID, device,
                    message.endsWith(".") ? message : message + ".", timing.reconnectMs() / 1000);
            lastConnectError = message;
            connectFailures = 0;
        }
        connectFailures++;
    }

    private void disconnect() {
        if (link != null) {
            link.close();
            link = null;
        }
        synchronized (stateLock) {
            connected = false;
            reading = false;
            profileRequested = false;
            stateLock.notifyAll();
        }
        // What was known about the antennas may no longer be true
        antennaStatus.replaceAll((port, status) -> DISABLED.equals(status) ? status : UNKNOWN);
    }

    private void connect() throws IOException, ModuleException {
        List<Integer> bauds = new ArrayList<>(configuredBaud != null ? List.of(configuredBaud) : defaultBauds());
        if (lastGoodBaud != null) {
            bauds.remove(lastGoodBaud);
            bauds.addFirst(lastGoodBaud);
        }
        logger.debug("Connecting to {} reader {} on {}", getType(), readerID, device);
        decoder = newDecoder();
        link = opener.open(device, bauds.getFirst());

        Integer found = null;
        for (Integer baud : bauds) {
            if (!baud.equals(bauds.getFirst())) {
                link.setBaud(baud);
            }
            decoder.clear();
            if (identify(baud)) {
                found = baud;
                break;
            }
        }
        if (found == null) {
            lastGoodBaud = null;
            throw new IOException("No answer from the " + getType() + " module at " + bauds
                    + " baud. Check its power, the enable (EN) line, and that TX and RX aren't swapped.");
        }
        lastGoodBaud = found;
        lastPause = null;
        moduleWarnings = List.of();
        setUp();
        applyCurrentProfile();
        lastConnectError = null;
        connectFailures = 0;
        lastFrameNanos = System.nanoTime();
        synchronized (stateLock) {
            startNotBefore = 0;
            connected = true;
            stateLock.notifyAll();
        }
        logger.info("Reader {} ({}) connected at {} baud", readerID, device, lastGoodBaud);
    }

    private void applyCurrentProfile() throws IOException, ModuleException {
        ProfileManager profiles = ProfileManager.getInstance();
        ReaderProfile current = profiles.getCurrent();
        UartProfile p = UartProfile.resolve(profiles, current, readerConfig, readerID, profileTable(), detectedRegion(), regionDescription());
        profile = p;
        configure(p);
        logger.info("Reader {}: {} profile applied. Mode {}, session {}, Q {}, {} dBm.", readerID, current.name(),
                p.describeMode(appliedMode), p.session(), p.initialQ(), appliedDbm);
    }

    private void serve() throws IOException, ModuleException, InterruptedException {
        long nextIdleCheck = 0;
        long nextPortCheck = 0;
        while (running) {
            boolean apply;
            synchronized (stateLock) {
                apply = profileRequested;
            }
            if (apply && !reading) {
                try {
                    applyCurrentProfile();
                } finally {
                    synchronized (stateLock) {
                        profileRequested = false;
                        stateLock.notifyAll();
                    }
                }
            }

            if (wantReading && !reading && System.currentTimeMillis() >= startNotBefore) {
                tryToStart();
            } else if (!wantReading && reading) {
                stopInventory();
                setReading(false);
                logger.info("Reader {} ({}) stopped reading", readerID, device);
                // Straight after a stop would delay a quick restart
                nextIdleCheck = System.currentTimeMillis() + timing.idleCheckMs();
            }

            if (reading) {
                pollInventory();
                if (reading && silentForMs() > timing.silenceMs()) {
                    logger.warn("Reader {} ({}) has been silent for {} seconds while reading. Restarting it.", readerID, device,
                            timing.silenceMs() / 1000);
                    stopInventory(); // throws if the module doesn't answer
                    lastFrameNanos = System.nanoTime();
                    startInventory();
                }
                continue;
            }

            long now = System.currentTimeMillis();
            if (!wantReading && now >= nextIdleCheck) {
                boolean portsDue = now >= nextPortCheck;
                try {
                    idleCheck(portsDue);
                } catch (ModuleException ex) {
                    logger.debug("Reader {}: idle check refused: {}", readerID, ex.getMessage());
                }
                now = System.currentTimeMillis();
                nextIdleCheck = now + timing.idleCheckMs();
                if (portsDue) {
                    nextPortCheck = now + timing.portRetryMs();
                }
            }
            synchronized (stateLock) {
                if (running && !profileRequested && !(wantReading && now >= startNotBefore)) {
                    stateLock.wait(100);
                }
            }
        }
        if (reading) {
            stopInventory();
        }
    }

    private void tryToStart() throws IOException {
        try {
            lastFrameNanos = System.nanoTime();
            startInventory();
            lastPause = null;
            setReading(true);
            logger.info("Reader {} ({}) is reading", readerID, device);
        } catch (ModuleException ex) {
            pauseReading("it refused to start: " + ex.getMessage(), timing.retryMs());
        }
        synchronized (stateLock) {
            startAttempts++;
            stateLock.notifyAll();
        }
    }

    private void setReading(boolean r) {
        synchronized (stateLock) {
            reading = r;
            stateLock.notifyAll();
        }
    }

    /*
     * For the subclasses
     */
    protected final Integer configuredBaud() {
        return configuredBaud;
    }

    /** The speed the module answered at. */
    protected final int currentBaud() {
        return lastGoodBaud;
    }

    /** Change the speed of both the port and what a reconnect tries first. */
    protected final void switchBaud(int baud) throws IOException {
        link.setBaud(baud);
        decoder.clear();
        lastGoodBaud = baud;
    }

    protected final void write(byte[] data) throws IOException {
        if (logger.isTraceEnabled()) {
            logger.trace("Reader {} >> {}", readerID, HexFormat.of().formatHex(data));
        }
        link.write(data);
    }

    /**
     * The next frame, or null if none arrives in time. The port is read about
     * 100 ms at a time, so the wait can be that much longer.
     */
    protected final byte[] readFrame(long timeoutMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            byte[] frame = decoder.next();
            if (frame != null) {
                return received(frame);
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            int n = link.read(chunk);
            if (n > 0) {
                arrivalMillis = System.currentTimeMillis();
                decoder.add(chunk, n);
            } else {
                frame = decoder.nextAfterIdle();
                if (frame != null) {
                    return received(frame);
                }
            }
        }
    }

    private byte[] received(byte[] frame) {
        lastFrameNanos = System.nanoTime();
        if (logger.isTraceEnabled()) {
            logger.trace("Reader {} << {}", readerID, HexFormat.of().formatHex(frame));
        }
        return frame;
    }

    /**
     * Read and drop frames until the module has been quiet for a while.
     *
     * @return how many frames there were
     */
    protected final int drain(long quietMs, long maxMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxMs);
        int frames = 0;
        while (System.nanoTime() < deadline && readFrame(quietMs) != null) {
            frames++;
        }
        return frames;
    }

    protected final void discardInput() {
        decoder.clear();
    }

    /** How long since the last good frame. */
    protected final long silentForMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastFrameNanos);
    }

    /**
     * Stop reading for a while, for example because the module is too hot.
     * Reading resumes by itself. The module must already have stopped.
     */
    protected final void pauseReading(String reason, long ms) {
        if (!reason.equals(lastPause)) {
            logger.error("Reader {} ({}) isn't reading: {}. Trying again every {} seconds.", readerID, device, reason, Math.max(1, ms / 1000));
            lastPause = reason;
        }
        startNotBefore = System.currentTimeMillis() + ms;
        setReading(false);
    }

    /** Wait a moment, on the reader's thread. */
    protected static void pause(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", ex);
        }
    }

    protected final UartProfile profile() {
        return profile;
    }

    protected final Integer appliedMode() {
        return appliedMode;
    }

    /** Record what the module accepted, for the /profile api and the log. */
    protected final void applied(Integer mode, Double dbm) {
        appliedMode = mode;
        appliedDbm = dbm;
    }

    protected final void warnOnce(String warning) {
        if (!moduleWarnings.contains(warning)) {
            logger.warn(warning);
            List<String> w = new ArrayList<>(moduleWarnings);
            w.add(warning);
            moduleWarnings = List.copyOf(w);
        }
    }

    /**
     * Pass on a tag read that just arrived.
     *
     * @param rssi the strength, larger is stronger
     */
    protected final void reportTag(byte[] epc, int antenna, double rssi) {
        if (epc == null || epc.length == 0) {
            return;
        }
        antennaSeen(antenna);
        Instant timestamp = Instant.ofEpochMilli(arrivalMillis);
        ZoneId zone = PikaConfig.getInstance().getTimezoneId();
        TagRead tr = new TagRead();
        tr.setReaderID(readerID);
        tr.setEPC(HexFormat.of().withUpperCase().formatHex(epc));
        tr.setReaderAntenna(antenna);
        tr.setPeakRSSI(rssi);
        tr.setEpochMilli(arrivalMillis);
        tr.setTZOffset(ZonedDateTime.ofInstant(timestamp, zone).getOffset().toString());
        tr.setTimestamp(LocalDateTime.ofInstant(timestamp, zone));
        sink.accept(tr);
    }

    /*
     * Antenna ports
     */
    /** Set which ports the module has. */
    protected final void setPorts(Collection<Integer> ports) {
        antennaStatus.keySet().retainAll(ports);
        for (Integer p : ports) {
            if (disabledAntennas.contains(p)) {
                antennaStatus.put(p, DISABLED);
            } else {
                antennaStatus.putIfAbsent(p, UNKNOWN);
            }
        }
    }

    /** The ports to read on: every one the config doesn't disable. */
    protected final List<Integer> enabledPorts() {
        return antennaStatus.entrySet().stream().filter(e -> !DISABLED.equals(e.getValue())).map(Map.Entry::getKey).sorted().toList();
    }

    protected final void setAntennaConnected(int port, boolean isConnected) {
        updateAntenna(port, isConnected ? CONNECTED : DISCONNECTED);
    }

    /** A tag was read on a port, so it has an antenna. */
    private void antennaSeen(int port) {
        if (!CONNECTED.equals(antennaStatus.get(port))) {
            updateAntenna(port, CONNECTED);
        }
    }

    private void updateAntenna(int port, String status) {
        String was = antennaStatus.get(port);
        if (DISABLED.equals(was) || status.equals(was)) {
            return;
        }
        antennaStatus.put(port, status);
        logger.info("Antenna Status Change: Reader: {} Port: {} State: {}", readerID, port, status);
    }
}
