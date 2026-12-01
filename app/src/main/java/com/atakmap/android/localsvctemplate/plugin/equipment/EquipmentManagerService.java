package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.util.Log;

import com.atakmap.android.localsvctemplate.plugin.BuildConfig;
import com.atakmap.android.localsvctemplate.plugin.localsvc.AllowPackages;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The equipment manager: what each radio can be set to, its live status, and setting it, for the
 * plugin UI, over AIDL
 * (IEquipmentManager). Declared in AndroidManifest.xml with android:process=":equipment", so it
 * runs in its own process: if the radio code crashes, only this process dies - not ATAK, and not
 * the plugin. Android starts it again the next time the plugin binds (EquipmentLink).
 * <p>
 * This class is only the AIDL front: who may call, and passing status out to listeners. The radio
 * work is in {@link StandInRadios} - replace that with the real radio code (keep its methods:
 * capability, status, apply, shutdown).
 * <p>
 * Like LocalServiceHost, this process has no ATAK classes: never use com.atakmap.* here other
 * than this plugin's own packages.
 */
public class EquipmentManagerService extends Service {

    private static final String TAG = "EquipmentManager";

    private StandInRadios radios;
    private AllowPackages callers;

    // Each listener with the ids it asked for. RemoteCallbackList drops a listener whose process
    // dies, so a crashed ATAK doesn't leave dead listeners behind.
    private final RemoteCallbackList<IRadioStatusListener> listeners = new RemoteCallbackList<>();

    @Override
    public void onCreate() {
        super.onCreate();
        callers = new AllowPackages(this, BuildConfig.ATAK_PACKAGE_NAME, getPackageName());
        radios = new StandInRadios(this::broadcast);
        Log.i(TAG, "equipment manager started");
    }

    @Override
    public void onDestroy() {
        radios.shutdown();
        listeners.kill();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    /** Tells every listener that asked for this radio. Called on the radios' thread only. */
    private void broadcast(RadioStatus status) {
        int n = listeners.beginBroadcast();
        try {
            for (int i = 0; i < n; i++) {
                @SuppressWarnings("unchecked")
                Set<String> ids = (Set<String>) listeners.getBroadcastCookie(i);
                if (!ids.contains(status.equipmentId))
                    continue;
                try {
                    listeners.getBroadcastItem(i).onStatus(status);
                } catch (RemoteException e) {
                    // that listener's process went away; RemoteCallbackList removes it
                }
            }
        } finally {
            listeners.finishBroadcast();
        }
    }

    /** Only ATAK (where the plugin UI runs) and this plugin may call in. */
    private void checkCaller() {
        int uid = Binder.getCallingUid();
        if (!callers.checkAuthorization(uid).isOk())
            throw new SecurityException("uid " + uid + " may not use the equipment manager");
    }

    private final IEquipmentManager.Stub binder = new IEquipmentManager.Stub() {
        @Override
        public List<RadioCapability> getCapabilities(List<String> equipmentIds) {
            checkCaller();
            List<RadioCapability> out = new ArrayList<>();
            for (String id : equipmentIds) {
                RadioCapability c = radios.capability(id);
                if (c != null)
                    out.add(c);
            }
            return out;
        }

        @Override
        public List<RadioStatus> getStatus(List<String> equipmentIds) {
            checkCaller();
            List<RadioStatus> out = new ArrayList<>();
            for (String id : equipmentIds) {
                RadioStatus s = radios.status(id);
                if (s != null)
                    out.add(s);
            }
            return out;
        }

        @Override
        public String apply(List<RadioConfig> configs) {
            checkCaller();
            return radios.apply(configs);
        }

        @Override
        public void register(List<String> equipmentIds, IRadioStatusListener listener) {
            checkCaller();
            listeners.register(listener, new HashSet<>(equipmentIds));
        }

        @Override
        public void unregister(IRadioStatusListener listener) {
            checkCaller();
            listeners.unregister(listener);
        }
    };
}
