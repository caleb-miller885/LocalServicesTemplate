package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.os.Parcel;
import android.os.Parcelable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What to set on a radio: a value for each setting to change, by key (RadioSetting.key). Settings
 * not named are left as they are. Sent to the equipment manager.
 */
public final class RadioConfig implements Parcelable {

    public final String equipmentId;
    public final Map<String, String> values;   // setting key -> new value as text

    public RadioConfig(String equipmentId, Map<String, String> values) {
        this.equipmentId = equipmentId;
        this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    private RadioConfig(Parcel in) {
        this(in.readString(), Values.read(in));
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeString(equipmentId);
        Values.write(out, values);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<RadioConfig> CREATOR = new Creator<RadioConfig>() {
        @Override
        public RadioConfig createFromParcel(Parcel in) {
            return new RadioConfig(in);
        }

        @Override
        public RadioConfig[] newArray(int size) {
            return new RadioConfig[size];
        }
    };
}
