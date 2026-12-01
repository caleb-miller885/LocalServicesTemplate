package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.os.Parcel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A key -> value map in a Parcel, as two string lists. Not Parcel.writeMap / a Bundle: those look
 * classes up by name when reading, which fails inside ATAK's process (the plugin's classes come
 * from a different class loader). Strings need no lookup.
 */
final class Values {

    private Values() {
    }

    static void write(Parcel out, Map<String, String> values) {
        out.writeStringList(new ArrayList<>(values.keySet()));
        out.writeStringList(new ArrayList<>(values.values()));
    }

    static Map<String, String> read(Parcel in) {
        List<String> keys = in.createStringArrayList(), values = in.createStringArrayList();
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < keys.size() && i < values.size(); i++)
            m.put(keys.get(i), values.get(i));
        return m;
    }
}
