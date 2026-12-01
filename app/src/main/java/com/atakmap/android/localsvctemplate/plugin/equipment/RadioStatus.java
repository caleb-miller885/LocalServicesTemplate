package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.os.Parcel;
import android.os.Parcelable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A radio as it is now: whether it's connected, when it last reported, and the value of each
 * setting by key (RadioSetting.key). From the equipment manager.
 */
public final class RadioStatus implements Parcelable {

    public final String equipmentId;
    public final boolean connected;
    public final long updatedMs;              // when the radio last reported (currentTimeMillis)
    public final Map<String, String> values;  // setting key -> value as text

    public RadioStatus(String equipmentId, boolean connected, long updatedMs, Map<String, String> values) {
        this.equipmentId = equipmentId;
        this.connected = connected;
        this.updatedMs = updatedMs;
        this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    private RadioStatus(Parcel in) {
        this(in.readString(), in.readInt() != 0, in.readLong(), Values.read(in));
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeString(equipmentId);
        out.writeInt(connected ? 1 : 0);
        out.writeLong(updatedMs);
        Values.write(out, values);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<RadioStatus> CREATOR = new Creator<RadioStatus>() {
        @Override
        public RadioStatus createFromParcel(Parcel in) {
            return new RadioStatus(in);
        }

        @Override
        public RadioStatus[] newArray(int size) {
            return new RadioStatus[size];
        }
    };
}
