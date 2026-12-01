package com.atakmap.android.localsvctemplate.plugin.equipment;

import com.atakmap.android.localsvctemplate.plugin.equipment.RadioStatus;

// Told whenever a radio's status changes. oneway: the equipment manager never waits on the UI.
oneway interface IRadioStatusListener {
    void onStatus(in RadioStatus status);
}
