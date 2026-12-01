package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.os.Parcel;
import android.os.Parcelable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One setting a radio offers, and what it may be set to: a LIST of values, a RANGE (min..max in
 * steps of step), or a BOOL. Values travel as text ("45.125", "true", "AES"), so a list can hold
 * numbers or words. The UI picks the control from the kind: buttons, a slider, or a toggle.
 */
public final class RadioSetting implements Parcelable {

    public static final int LIST = 0, RANGE = 1, BOOL = 2;

    public final String key;      // the key in RadioStatus / RadioConfig values, e.g. "power"
    public final String label;    // shown to the user, e.g. "Power"
    public final String unit;     // e.g. "dBm"; "" for none
    public final int kind;
    public final List<String> choices;   // LIST
    public final double min, max, step;  // RANGE (step 0 = any value)

    private RadioSetting(String key, String label, String unit, int kind, List<String> choices,
            double min, double max, double step) {
        this.key = key;
        this.label = label;
        this.unit = unit;
        this.kind = kind;
        this.choices = Collections.unmodifiableList(new ArrayList<>(choices));
        this.min = min;
        this.max = max;
        this.step = step;
    }

    public static RadioSetting list(String key, String label, String unit, String... choices) {
        List<String> l = new ArrayList<>();
        Collections.addAll(l, choices);
        return new RadioSetting(key, label, unit, LIST, l, 0, 0, 0);
    }

    public static RadioSetting range(String key, String label, String unit, double min, double max,
            double step) {
        return new RadioSetting(key, label, unit, RANGE, Collections.emptyList(), min, max, step);
    }

    public static RadioSetting bool(String key, String label) {
        return new RadioSetting(key, label, "", BOOL, Collections.emptyList(), 0, 0, 0);
    }

    /** The value before anything is set: the first choice, the bottom of the range, or off. */
    public String first() {
        return kind == LIST ? (choices.isEmpty() ? "" : choices.get(0))
                : kind == RANGE ? number(min) : "false";
    }

    /** Whether a value is one this setting allows. */
    public boolean allows(String value) {
        if (value == null)
            return false;
        if (kind == BOOL)
            return value.equals("true") || value.equals("false");
        if (kind == LIST) {
            for (String c : choices)
                if (same(c, value))
                    return true;
            return false;
        }
        double v;
        try {
            v = Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return false;
        }
        if (v < min - 1e-6 || v > max + 1e-6)
            return false;
        if (step <= 0)
            return true;
        double steps = (v - min) / step;
        return Math.abs(steps - Math.rint(steps)) < 1e-4;
    }

    /** Two values are the same if equal as text, or as numbers ("37" and "37.0"). */
    public static boolean same(String a, String b) {
        if (a == null || b == null)
            return a == b;
        if (a.equals(b))
            return true;
        try {
            return Double.parseDouble(a) == Double.parseDouble(b);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** A number as a value: 37, 45.125 (no trailing zeros). */
    public static String number(double v) {
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private RadioSetting(Parcel in) {
        this(in.readString(), in.readString(), in.readString(), in.readInt(),
                in.createStringArrayList(), in.readDouble(), in.readDouble(), in.readDouble());
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeString(key);
        out.writeString(label);
        out.writeString(unit);
        out.writeInt(kind);
        out.writeStringList(choices);
        out.writeDouble(min);
        out.writeDouble(max);
        out.writeDouble(step);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<RadioSetting> CREATOR = new Creator<RadioSetting>() {
        @Override
        public RadioSetting createFromParcel(Parcel in) {
            return new RadioSetting(in);
        }

        @Override
        public RadioSetting[] newArray(int size) {
            return new RadioSetting[size];
        }
    };
}
