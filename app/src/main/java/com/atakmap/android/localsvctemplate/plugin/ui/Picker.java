package com.atakmap.android.localsvctemplate.plugin.ui;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.atakmap.android.maps.MapView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Picks one value: buttons for a list, a slider for a range.
 *
 * <pre>
 * Picker&lt;String&gt; move  = Picker.buttons(ctx, List.of("reverse", "swap"), "swap", v -&gt; v, v -&gt; save(v));
 * Picker&lt;Double&gt; power = Picker.slider(ctx, 0, 33, 1, current, v -&gt; v + " dBm", v -&gt; changed());
 * layout.addView(power.view());
 * double chosen = power.value();
 * </pre>
 *
 * ATAK's own look: the buttons use ATAK's {@code darkButton} style (the chosen one is drawn
 * selected, like ATAK's toggle buttons), and the slider is the plain SeekBar ATAK's screens use,
 * with ATAK's tick marks when it has few steps. ATAK's resources only resolve in ATAK's context,
 * so the views are always built in it, whichever context is passed.
 * <p>
 * It always holds a value that's offered: the starting value is matched to one (for numbers, the
 * nearest). onChange gets each new value the user picks. The value is kept here, not in the
 * view, so the view can leave a layout and come back.
 */
public final class Picker<T> {

    private static final int MAX_PER_ROW = 5;  // buttons to a row; more split into even rows
    private static final int MAX_TICKS = 20;   // tick marks on a slider with this many steps or fewer

    private final View view;
    private T value;

    public View view() {
        return view;
    }

    public T value() {
        return value;
    }

    /** One button per value, up to 5 to a row (more: even rows); the chosen one is selected. */
    public static <T> Picker<T> buttons(Context ctx, List<T> values, T initial,
            Function<T, String> label, Consumer<T> onChange) {
        return new Picker<>(ctx, values, initial, label, onChange, false);
    }

    /** A slider from min to max in steps of step (0: 100 even steps), the value beside it. */
    public static Picker<Double> slider(Context ctx, double min, double max, double step,
            double initial, Function<Double, String> label, Consumer<Double> onChange) {
        return new Picker<>(ctx, steps(min, max, step), initial, label, onChange, true);
    }

    /** min, min + step, ... max. Rounded, so 0.1 steps give 0.3 and not 0.30000000000000004. */
    static List<Double> steps(double min, double max, double step) {
        if (step <= 0)
            step = (max - min) / 100;   // any value: a smooth slider
        int n = step > 0 ? (int) Math.round((max - min) / step) : 0;
        List<Double> out = new ArrayList<>();
        for (int i = 0; i <= n; i++)
            out.add(Math.round((min + i * step) * 1e6) / 1e6);
        return out;
    }

    /** Where initial is in the list; for a number not in it, the nearest; otherwise the first. */
    static int indexOf(List<?> values, Object initial) {
        int i = values.indexOf(initial);
        if (i >= 0 || !(initial instanceof Double) || values.isEmpty() || !(values.get(0) instanceof Double))
            return Math.max(i, 0);
        double v = (Double) initial;
        int best = 0;
        for (int k = 1; k < values.size(); k++)
            if (Math.abs((Double) values.get(k) - v) < Math.abs((Double) values.get(best) - v))
                best = k;
        return best;
    }

    private Picker(Context ctx, List<T> values, T initial, Function<T, String> label,
            Consumer<T> onChange, boolean slider) {
        ctx = atak(ctx);
        int start = indexOf(values, initial);
        value = values.isEmpty() ? null : values.get(start);
        view = slider ? slider(ctx, values, start, label, onChange)
                : buttons(ctx, values, label, onChange);
    }

    private View slider(Context ctx, List<T> values, int start, Function<T, String> label,
            Consumer<T> onChange) {
        TextView shown = new TextView(ctx);
        shown.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        shown.setMinWidth(dp(ctx, 72));
        shown.setText(value == null ? "" : label.apply(value));
        SeekBar bar = new SeekBar(ctx);
        bar.setMax(Math.max(0, values.size() - 1));
        if (values.size() - 1 <= MAX_TICKS)
            bar.setTickMark(ctx.getDrawable(com.atakmap.app.R.drawable.tickmark));
        bar.setProgress(start);   // before the listener, so building it isn't a change
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int i, boolean fromUser) {
                value = values.get(i);
                shown.setText(label.apply(value));
                onChange.accept(value);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        LinearLayout row = new LinearLayout(ctx);   // the bar, then its value on the right
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(bar, new LinearLayout.LayoutParams(0, dp(ctx, 44), 1));
        row.addView(shown);
        return row;
    }

    private View buttons(Context ctx, List<T> values, Function<T, String> label, Consumer<T> onChange) {
        LinearLayout grid = new LinearLayout(ctx);
        grid.setOrientation(LinearLayout.VERTICAL);
        List<Button> all = new ArrayList<>();
        int n = values.size();
        int rows = (n + MAX_PER_ROW - 1) / MAX_PER_ROW;
        int perRow = Math.max(1, (n + rows - 1) / Math.max(1, rows));   // 6 -> 3 + 3, not 5 + 1
        LinearLayout row = null;
        for (int i = 0; i < n; i++) {
            if (i % perRow == 0) {
                row = new LinearLayout(ctx);
                grid.addView(row);
            }
            T v = values.get(i);
            Button b = new Button(ctx, null, 0, com.atakmap.app.R.style.darkButton);
            b.setText(label.apply(v));
            b.setAllCaps(false);
            b.setMaxLines(2);
            b.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8));
            b.setMinHeight(dp(ctx, 44));
            b.setMinimumHeight(dp(ctx, 44));
            b.setOnClickListener(x -> {
                value = v;
                for (Button o : all)
                    o.setSelected(o == x);   // btn_gray draws the selected state highlighted
                onChange.accept(value);
            });
            b.setSelected(i == indexOf(values, value));
            all.add(b);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            lp.setMargins(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4));
            row.addView(b, lp);
        }
        // pad the last row so its buttons are as wide as the others
        while (row != null && row.getChildCount() < perRow && rows > 1)
            row.addView(new View(ctx), new LinearLayout.LayoutParams(0, 0, 1));
        return grid;
    }

    /** ATAK's context: the one ATAK's styles and drawables resolve in. */
    private static Context atak(Context ctx) {
        MapView mv = MapView.getMapView();
        return mv == null || ctx.getPackageName().equals(mv.getContext().getPackageName())
                ? ctx : mv.getContext();
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
