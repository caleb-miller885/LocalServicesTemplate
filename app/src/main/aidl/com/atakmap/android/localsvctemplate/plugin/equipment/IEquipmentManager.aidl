package com.atakmap.android.localsvctemplate.plugin.equipment;

import com.atakmap.android.localsvctemplate.plugin.equipment.IRadioStatusListener;
import com.atakmap.android.localsvctemplate.plugin.equipment.RadioCapability;
import com.atakmap.android.localsvctemplate.plugin.equipment.RadioConfig;
import com.atakmap.android.localsvctemplate.plugin.equipment.RadioStatus;

// The equipment manager, running in its own process (EquipmentManagerService, ":equipment").
// The plugin UI binds to it from ATAK's process. Every call can throw RemoteException if that
// process has died; EquipmentLink deals with it.
interface IEquipmentManager {
    // What each radio can be set to: its settings, each a list, a range or a bool. Ids that
    // aren't radios this manager knows are left out.
    List<RadioCapability> getCapabilities(in List<String> equipmentIds);

    // Each radio's status now: connected, and the value of each setting.
    List<RadioStatus> getStatus(in List<String> equipmentIds);

    // Sets the settings named in each config (others are left as they are). Checked first; all
    // or nothing. Returns null if accepted, otherwise why not. Accepted means sent to the radios:
    // their new values arrive later as status.
    String apply(in List<RadioConfig> configs);

    // Status changes for these ids, until unregistered (or the caller's process dies).
    void register(in List<String> equipmentIds, IRadioStatusListener listener);
    void unregister(IRadioStatusListener listener);
}
