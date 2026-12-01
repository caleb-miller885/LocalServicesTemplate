package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.atakmap.android.localsvctemplate.plugin.model.NodeDto;
import com.atakmap.android.localsvctemplate.plugin.ui.Picker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A node's radios, live, in one dialog: one row per radio, one cell per setting.
 *
 * <pre>
 * ● VHF manpack  rf01-vhf-radio-a                                   live
 *   Frequency (MHz)   Power (dBm)      Bandwidth (kHz)
 *   [45.125]          [37 → 40]        [25]
 * ○ Mesh radio  rf01-mesh-radio                       last seen 2 min ago
 *   ...greyed out: disconnected radios can't be set
 * </pre>
 *
 * <ul>
 * <li>Everything comes from the equipment manager (EquipmentLink, AIDL): what each radio can be
 *     set to (RadioCapability), and its live status (RadioStatus), which keeps arriving while
 *     the dialog is open.</li>
 * <li>A cell shows the radio's live value. Tap it to change it: a list opens buttons, a range a
 *     slider (both {@link Picker}), and a bool just toggles. A change shows as "live → wanted"
 *     and stays highlighted until the radio reports the new value - so the user sees it land,
 *     not just that Apply was pressed.</li>
 * <li>Apply sends one RadioConfig per changed radio, with only the changed settings.</li>
 * <li>If the equipment manager goes away (it runs in its own process and may crash), the cells
 *     go grey and come back when it does; edits not yet sent are kept.</li>
 * </ul>
 */
public class EquipmentDialog {

    private static final int CONNECTED = 0xFF66BB6A, DISCONNECTED = 0xFF757575;
    private static final int PER_ROW = 4;            // setting cells to a row
    private static final long LIVE_MS = 15_000;      // reported this recently: "live"
    private static final long TICK_MS = 10_000;      // how often "last seen" is redrawn

    private final Context ctx;   // ATAK's
    private final NodeDto node;
    private final EquipmentLink link;
    private final Map<String, Row> rows = new LinkedHashMap<>();   // by equipment id
    private final Set<String> noSettings = new LinkedHashSet<>();

    private AlertDialog dialog;
    private LinearLayout content;
    private TextView message;     // at the top: loading, link down, sent, errors
    private Button apply;
    private boolean linkUp;

    public static void show(Context atakContext, Context pluginContext, NodeDto node) {
        new EquipmentDialog(atakContext, pluginContext, node).open();
    }

    private EquipmentDialog(Context ctx, Context pluginContext, NodeDto node) {
        this.ctx = ctx;
        this.node = node;
        this.link = new EquipmentLink(pluginContext, ctx, node.equipment, callback);
    }

    private void open() {
        content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(8));
        message = text("", 14, false, 0.8f);
        content.addView(message);
        ScrollView scroll = new ScrollView(ctx);   // only for a node with many radios
        scroll.addView(content);

        dialog = new AlertDialog.Builder(ctx)
                .setTitle("Equipment: " + node.callsign())
                .setView(scroll)
                .setPositiveButton("Apply", null)   // set on show, so Apply doesn't close it
                .setNegativeButton("Close", null)
                .create();
        dialog.setOnShowListener(d -> {
            apply = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            apply.setOnClickListener(v -> apply());
            updateApply();
        });
        dialog.setOnDismissListener(d -> {
            message.removeCallbacks(tick);
            link.close();
        });
        dialog.show();
        if (dialog.getWindow() != null)   // wide enough for a row of cells
            dialog.getWindow().setLayout(Math.round(ctx.getResources().getDisplayMetrics().widthPixels
                    * (landscape() ? 0.75f : 0.95f)), ViewGroup.LayoutParams.WRAP_CONTENT);

        if (node.equipment.isEmpty()) {
            say("No equipment reported for this node.");
            return;
        }
        say("Connecting to the equipment manager…");
        link.open();
        message.postDelayed(tick, TICK_MS);
    }

    // ---- from the equipment manager (UI thread) -------------------------------------------------

    private final EquipmentLink.Callback callback = new EquipmentLink.Callback() {
        @Override
        public void onCapabilities(List<RadioCapability> radios) {
            noSettings.addAll(node.equipment);
            for (RadioCapability c : radios) {
                noSettings.remove(c.equipmentId);
                if (!rows.containsKey(c.equipmentId)) {   // first time, not after a reconnect
                    Row row = new Row(c);
                    rows.put(c.equipmentId, row);
                    content.addView(row.view);
                }
            }
            if (!noSettings.isEmpty() && content.findViewWithTag(NO_SETTINGS) == null) {
                TextView rest = text("No settings: " + String.join(", ", noSettings), 12, false, 0.6f);
                rest.setTag(NO_SETTINGS);
                rest.setPadding(0, dp(12), 0, 0);
                content.addView(rest);
            }
            if (rows.isEmpty())
                say("None of this node's equipment has settings.");
        }

        @Override
        public void onStatus(RadioStatus s) {
            Row row = rows.get(s.equipmentId);
            if (row == null)
                return;
            row.live = s;
            // a wanted value the radio now reports has landed
            row.wanted.entrySet().removeIf(e -> RadioSetting.same(e.getValue(), s.values.get(e.getKey())));
            if (row.wanted.isEmpty())
                row.sent = false;
            row.bind();
            if (waiting && !anySent())
                say("The radios report the new settings.");
            updateApply();
        }

        @Override
        public void onLink(boolean up) {
            linkUp = up;
            if (!up)
                say("The equipment manager isn't running. Reconnecting…");
            else if (!waiting)
                say(null);
            for (Row r : rows.values())
                r.bind();
            updateApply();
        }
    };

    private static final String NO_SETTINGS = "noSettings";
    private boolean waiting;   // sent; the message says so until the radios report

    // ---- Apply ------------------------------------------------------------------------------------

    private void apply() {
        List<RadioConfig> configs = new ArrayList<>();
        List<Row> sending = new ArrayList<>();
        for (Row r : rows.values()) {
            if (r.editable() && !r.wanted.isEmpty() && !r.sent) {
                configs.add(new RadioConfig(r.cap.equipmentId, r.wanted));
                sending.add(r);
            }
        }
        if (configs.isEmpty())
            return;
        apply.setEnabled(false);
        link.apply(configs, error -> {
            if (error != null) {
                say("Not applied: " + error);
            } else {
                for (Row r : sending) {
                    r.sent = true;
                    r.bind();
                }
                say(String.format(Locale.US, "Sent to %d radio(s). Waiting for them to report…",
                        sending.size()));
                waiting = true;
            }
            updateApply();
        });
    }

    /** "Apply 2": the radios with changes not yet sent. */
    private void updateApply() {
        if (apply == null)
            return;
        int n = 0;
        for (Row r : rows.values())
            if (r.editable() && !r.wanted.isEmpty() && !r.sent)
                n++;
        apply.setText(n == 0 ? "Apply" : "Apply " + n);
        apply.setEnabled(n > 0);
    }

    private boolean anySent() {
        for (Row r : rows.values())
            if (r.sent)
                return true;
        return false;
    }

    // ---- one radio's row --------------------------------------------------------------------------

    /** The header (status dot, name, id, last seen) and a cell per setting. */
    private final class Row {
        final RadioCapability cap;
        final Map<String, String> wanted = new LinkedHashMap<>();   // setting key -> new value
        final Map<String, Button> cells = new LinkedHashMap<>();
        final View view;
        final TextView dot, seen;
        RadioStatus live;   // null until the first status
        boolean sent;       // wanted has been sent; waiting for the radio to report it

        Row(RadioCapability cap) {
            this.cap = cap;
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(0, dp(10), 0, dp(4));

            LinearLayout header = new LinearLayout(ctx);
            header.setGravity(Gravity.CENTER_VERTICAL);
            dot = text("●", 16, false, 1f);
            header.addView(dot);
            header.addView(text("  " + cap.name + "   ", 15, true, 1f));
            header.addView(text(cap.equipmentId, 12, false, 0.6f),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            seen = text("", 12, false, 0.7f);
            header.addView(seen);
            box.addView(header);

            LinearLayout line = null;
            for (int i = 0; i < cap.settings.size(); i++) {
                if (i % PER_ROW == 0) {
                    line = new LinearLayout(ctx);
                    box.addView(line);
                }
                RadioSetting s = cap.settings.get(i);
                LinearLayout cell = new LinearLayout(ctx);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setPadding(dp(4), dp(4), dp(4), 0);
                cell.addView(text(s.unit.isEmpty() ? s.label : s.label + " (" + s.unit + ")",
                        12, false, 0.7f));
                // ATAK's own button style (as Picker uses); selected = a change in progress
                Button b = new Button(ctx, null, 0, com.atakmap.app.R.style.darkButton);
                b.setAllCaps(false);
                b.setSingleLine(true);
                b.setMinHeight(dp(44));
                b.setMinimumHeight(dp(44));
                b.setPadding(dp(10), dp(6), dp(10), dp(6));
                b.setOnClickListener(v -> change(s));
                cell.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                cells.put(s.key, b);
                line.addView(cell, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            }
            // keep the last line's cells as wide as the full lines' above
            while (line != null && line.getChildCount() < PER_ROW && cap.settings.size() > PER_ROW)
                line.addView(new View(ctx), new LinearLayout.LayoutParams(0, 0, 1));
            view = box;
            bind();
        }

        /** Can be set: the manager is reachable, and the radio is connected. */
        boolean editable() {
            return linkUp && live != null && live.connected;
        }

        /** Draws the row from live, wanted and the link. */
        void bind() {
            boolean on = live != null && live.connected;
            dot.setTextColor(on ? CONNECTED : DISCONNECTED);
            seen.setText(live == null ? "" : on && age() < LIVE_MS ? "live"
                    : (on ? "" : "disconnected, ") + "last seen " + ago(age()));
            for (RadioSetting s : cap.settings) {
                Button b = cells.get(s.key);
                String now = live == null ? null : live.values.get(s.key);
                String want = wanted.get(s.key);
                b.setText(now == null ? "–"
                        : want == null ? show(s, now)
                        : show(s, now) + " → " + show(s, want) + (sent ? " …" : ""));
                b.setSelected(want != null);
                b.setEnabled(editable() && !sent);
            }
        }

        private long age() {
            return System.currentTimeMillis() - live.updatedMs;
        }

        /** A bool toggles; a list or a range opens a picker. */
        private void change(RadioSetting s) {
            String now = live.values.get(s.key);
            String current = wanted.containsKey(s.key) ? wanted.get(s.key) : now;
            if (s.kind == RadioSetting.BOOL) {
                set(s, now, String.valueOf(!"true".equals(current)));
                return;
            }
            Picker<?> picker = s.kind == RadioSetting.LIST
                    ? Picker.buttons(ctx, s.choices, current, v -> label(s, v), v -> { })
                    : Picker.slider(ctx, s.min, s.max, s.step, parse(current),
                            v -> label(s, RadioSetting.number(v)), v -> { });
            LinearLayout pad = new LinearLayout(ctx);
            pad.setPadding(dp(16), dp(8), dp(16), 0);
            pad.addView(picker.view(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            new AlertDialog.Builder(ctx)
                    .setTitle(cap.name + ": " + s.label)
                    .setView(pad)
                    .setPositiveButton("OK", (d, w) -> {
                        Object v = picker.value();
                        if (v != null)
                            set(s, now, v instanceof Double ? RadioSetting.number((Double) v) : v.toString());
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }

        /** Wants value for the setting; choosing the live value again undoes the change. */
        private void set(RadioSetting s, String now, String value) {
            if (RadioSetting.same(value, now))
                wanted.remove(s.key);
            else
                wanted.put(s.key, value);
            bind();
            updateApply();
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    /** Redraws "last seen" while the dialog is open. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            for (Row r : rows.values())
                r.bind();
            message.postDelayed(this, TICK_MS);
        }
    };

    /** A value in a cell (the unit is in the cell's label): "45.125", "On". */
    private static String show(RadioSetting s, String v) {
        return s.kind == RadioSetting.BOOL ? ("true".equals(v) ? "On" : "Off") : v;
    }

    /** A value in a picker, with its unit, and watts for dBm: "37 dBm (5 W)". */
    private static String label(RadioSetting s, String v) {
        String text = s.unit.isEmpty() ? v : v + " " + s.unit;
        if (s.unit.equals("dBm")) {
            try {
                text += " (" + watts(Double.parseDouble(v)) + ")";
            } catch (NumberFormatException ignored) {
            }
        }
        return text;
    }

    /** dBm as watts: 37 -> "5 W", 27 -> "0.5 W", 20 -> "100 mW". */
    static String watts(double dbm) {
        double w = Math.pow(10, (dbm - 30) / 10);
        return w >= 1 ? String.format(Locale.US, "%.0f W", w)
                : w >= 0.1 ? String.format(Locale.US, "%.1f W", w)
                : String.format(Locale.US, "%.0f mW", w * 1000);
    }

    private static String ago(long ms) {
        long s = Math.max(0, ms / 1000);
        return s < 60 ? s + " s ago" : s < 3600 ? s / 60 + " min ago" : s / 3600 + " h ago";
    }

    private static double parse(String s) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException | NullPointerException e) {
            return Double.NaN;
        }
    }

    /** The message at the top; null hides it. Any new message ends "waiting". */
    private void say(String text) {
        waiting = false;
        message.setText(text == null ? "" : text);
        message.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    private boolean landscape() {
        return ctx.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private TextView text(String s, int sp, boolean bold, float alpha) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setAlpha(alpha);
        tv.setTextColor(Color.WHITE);
        if (bold)
            tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
