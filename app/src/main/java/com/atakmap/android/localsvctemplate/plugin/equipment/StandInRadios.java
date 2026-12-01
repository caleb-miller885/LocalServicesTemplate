package com.atakmap.android.localsvctemplate.plugin.equipment;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * STAND-IN for the real radio code: made-up radios, so the plugin has something live to show.
 * Replace this class; keep its methods (capability, status, apply, shutdown) and call onChange
 * whenever a radio's status changes.
 * <ul>
 * <li>An id with "radio" in it is a radio. "mesh" in the id: a mesh radio; otherwise a VHF
 *     manpack. Between them they use lists and a range (the UI handles bools too).</li>
 * <li>Each setting starts at its first value. A mesh radio starts disconnected and connects after
 *     {@link #CONNECT_AFTER_S} s, so the UI shows both states. Connected radios report every
 *     {@link #HEARTBEAT_S} s.</li>
 * <li>Applied settings take {@link #APPLY_DELAY_MS} ms to show up in the status, as a real radio
 *     takes time to retune.</li>
 * </ul>
 */
final class StandInRadios {

    static final int CONNECT_AFTER_S = 20;
    static final int HEARTBEAT_S = 5;
    static final int APPLY_DELAY_MS = 1500;

    private final Consumer<RadioStatus> onChange;   // called on the radios' thread
    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, RadioStatus> radios = new HashMap<>();
    private final long started = System.currentTimeMillis();

    StandInRadios(Consumer<RadioStatus> onChange) {
        this.onChange = onChange;
        thread.scheduleWithFixedDelay(this::heartbeat, HEARTBEAT_S, HEARTBEAT_S, TimeUnit.SECONDS);
    }

    /** What the radio can be set to; null if the id isn't a radio. Any thread. */
    RadioCapability capability(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        if (!lower.contains("radio"))
            return null;
        if (lower.contains("mesh"))
            return new RadioCapability(id, "Mesh radio", Arrays.asList(
                    RadioSetting.list("frequency", "Frequency", "MHz",
                            "1350", "1365", "1380", "2200", "2250", "2300"),
                    RadioSetting.range("power", "Power", "dBm", 0, 33, 1),
                    RadioSetting.list("bandwidth", "Bandwidth", "kHz",
                            "1250", "2500", "5000", "10000", "20000")));
        return new RadioCapability(id, "VHF manpack", Arrays.asList(
                RadioSetting.list("frequency", "Frequency", "MHz",
                        "30", "35.25", "42.125", "45.125", "51", "60.5", "75.775", "87.975"),
                RadioSetting.list("power", "Power", "dBm", "27", "37", "40"),   // 0.5, 5, 10 W
                RadioSetting.list("bandwidth", "Bandwidth", "kHz", "25")));
    }

    /** A radio's status now; null if the id isn't a radio. Any thread. */
    synchronized RadioStatus status(String id) {
        RadioStatus s = radios.get(id);
        if (s == null) {
            RadioCapability c = capability(id);
            if (c == null)
                return null;
            Map<String, String> values = new LinkedHashMap<>();
            for (RadioSetting setting : c.settings)
                values.put(setting.key, setting.first());
            boolean mesh = id.toLowerCase(Locale.ROOT).contains("mesh");
            s = new RadioStatus(id, !mesh, started, values);
            radios.put(id, s);
        }
        return s;
    }

    /** Checks every config, then (all or nothing) sends them. Null if accepted. Any thread. */
    synchronized String apply(List<RadioConfig> configs) {
        for (RadioConfig c : configs) {
            RadioStatus s = status(c.equipmentId);
            RadioCapability cap = capability(c.equipmentId);
            if (s == null || cap == null)
                return c.equipmentId + " is not a radio";
            if (!s.connected)
                return c.equipmentId + " is not connected";
            for (Map.Entry<String, String> e : c.values.entrySet()) {
                RadioSetting setting = cap.setting(e.getKey());
                if (setting == null)
                    return c.equipmentId + " has no setting " + e.getKey();
                if (!setting.allows(e.getValue()))
                    return c.equipmentId + ": " + setting.label + " " + e.getValue() + " is not offered";
            }
        }
        // the radios take a moment to retune; their new values arrive as status
        thread.schedule(() -> {
            for (RadioConfig c : configs) {
                RadioStatus s = status(c.equipmentId);
                Map<String, String> values = new LinkedHashMap<>(s.values);
                values.putAll(c.values);
                update(new RadioStatus(c.equipmentId, true, System.currentTimeMillis(), values));
            }
        }, APPLY_DELAY_MS, TimeUnit.MILLISECONDS);
        return null;
    }

    void shutdown() {
        thread.shutdownNow();
    }

    /** Connected radios report in; mesh radios connect once CONNECT_AFTER_S has passed. */
    private void heartbeat() {
        long now = System.currentTimeMillis();
        boolean connectNow = now - started >= CONNECT_AFTER_S * 1000L;
        RadioStatus[] all;
        synchronized (this) {
            all = radios.values().toArray(new RadioStatus[0]);
        }
        for (RadioStatus s : all)
            if (s.connected || connectNow)
                update(new RadioStatus(s.equipmentId, true, now, s.values));
    }

    private void update(RadioStatus s) {
        synchronized (this) {
            radios.put(s.equipmentId, s);
        }
        onChange.accept(s);
    }
}
