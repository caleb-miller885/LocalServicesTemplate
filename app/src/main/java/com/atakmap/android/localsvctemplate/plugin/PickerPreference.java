package com.atakmap.android.localsvctemplate.plugin;

import android.content.Context;
import android.preference.Preference;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.atakmap.android.localsvctemplate.plugin.ui.Picker;
import com.example.calc.proto.Parameter;

import java.math.BigDecimal;

/**
 * A settings row holding a {@link Picker}: buttons for a LIST parameter, a slider for a RANGE.
 * The value is stored as text, as the service takes it ("20000", "swap").
 *
 * Android reuses settings rows as the screen scrolls, so the picker is built again from the
 * stored value each time the row is shown (onBindView), and every change is stored at once.
 */
class PickerPreference extends Preference {

    private final Parameter parameter;

    PickerPreference(Context c, Parameter parameter) {
        super(c);
        this.parameter = parameter;
        setDefaultValue(parameter.getDefaultValue());
        setSelectable(false);   // the row itself does nothing; its picker does
    }

    /** Stores the default the first time, as Android's own preferences do. */
    @Override
    protected void onSetInitialValue(boolean restore, Object defaultValue) {
        if (!restore && defaultValue != null)
            persistString(defaultValue.toString());
    }

    @Override
    protected View onCreateView(ViewGroup parent) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * getContext().getResources().getDisplayMetrics().density);
        row.setPadding(pad, pad / 2, pad, pad / 2);
        return row;
    }

    @Override
    protected void onBindView(View view) {
        LinearLayout row = (LinearLayout) view;
        row.removeAllViews();
        Context c = row.getContext();

        TextView title = new TextView(c);
        title.setText(getTitle());
        title.setTextSize(18);
        row.addView(title);
        if (getSummary() != null && getSummary().length() > 0) {
            TextView summary = new TextView(c);
            summary.setText(getSummary());
            summary.setTextSize(14);
            summary.setAlpha(0.7f);
            row.addView(summary);
        }

        String stored = getPersistedString(parameter.getDefaultValue());
        row.addView(parameter.getKind() == Parameter.Kind.RANGE
                ? Picker.slider(c, parameter.getRange().getMin(), parameter.getRange().getMax(),
                        parameter.getRange().getStep(), parse(stored), PickerPreference::text,
                        v -> persistString(text(v))).view()
                : Picker.buttons(c, parameter.getChoicesList(), stored, v -> v,
                        this::persistString).view());
    }

    /** 20000, 0.5: no trailing zeros, so a whole number is stored "20000", not "20000.0". */
    static String text(double v) {
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private static double parse(String s) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException | NullPointerException e) {
            return Double.NaN;   // the slider starts at its first step
        }
    }
}
