package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.os.Parcel;
import android.os.Parcelable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** What one radio can be set to: its name and its settings, in the order to show them. */
public final class RadioCapability implements Parcelable {

    public final String equipmentId;
    public final String name;              // e.g. "VHF manpack"
    public final List<RadioSetting> settings;

    public RadioCapability(String equipmentId, String name, List<RadioSetting> settings) {
        this.equipmentId = equipmentId;
        this.name = name;
        this.settings = Collections.unmodifiableList(new ArrayList<>(settings));
    }

    public RadioSetting setting(String key) {
        for (RadioSetting s : settings)
            if (s.key.equals(key))
                return s;
        return null;
    }

    private RadioCapability(Parcel in) {
        // typed list: read with RadioSetting.CREATOR, so no class loader is needed (see EquipmentLink)
        this(in.readString(), in.readString(), in.createTypedArrayList(RadioSetting.CREATOR));
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        out.writeString(equipmentId);
        out.writeString(name);
        out.writeTypedList(settings);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<RadioCapability> CREATOR = new Creator<RadioCapability>() {
        @Override
        public RadioCapability createFromParcel(Parcel in) {
            return new RadioCapability(in);
        }

        @Override
        public RadioCapability[] newArray(int size) {
            return new RadioCapability[size];
        }
    };
}
