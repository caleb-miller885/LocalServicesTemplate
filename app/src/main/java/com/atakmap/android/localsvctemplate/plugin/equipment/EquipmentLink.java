package com.atakmap.android.localsvctemplate.plugin.equipment;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The plugin's connection to the equipment manager (EquipmentManagerService, in its own
 * ":equipment" process), for a list of radios. Everything it reports arrives on the UI thread.
 *
 * <pre>
 * EquipmentLink link = new EquipmentLink(pluginContext, atakContext, ids, callback);
 * link.open();                         // binds; status starts arriving
 * link.apply(configs, error -&gt; ...);   // error is null if accepted
 * link.close();                        // when the screen goes
 * </pre>
 *
 * The manager runs in another process precisely so that it can crash without taking ATAK down;
 * this class is the other half of that:
 * <ul>
 * <li>Every call can throw RemoteException (DeadObjectException when the process has died). They
 *     are caught here; the UI is told the link is down, never crashed.</li>
 * <li>When the process dies Android calls onServiceDisconnected, restarts the service (the
 *     binding has BIND_AUTO_CREATE) and calls onServiceConnected again: the listener is
 *     registered again and the status fetched again. If Android gives up on the binding
 *     (onBindingDied), it's bound afresh.</li>
 * <li>Status from the manager arrives on a binder thread; it's posted to the UI thread. After
 *     close() nothing more is delivered.</li>
 * <li>Calls to the manager are IPC and may be slow, so they run on a worker thread, never the UI
 *     thread.</li>
 * </ul>
 */
public final class EquipmentLink {

    private static final String TAG = "EquipmentLink";

    /** What the link reports, on the UI thread. */
    public interface Callback {
        /** What each radio can be set to: on connecting, before its status. */
        void onCapabilities(List<RadioCapability> radios);

        /** A radio's status: on connecting (one per radio), then whenever it changes. */
        void onStatus(RadioStatus status);

        /** The equipment manager became reachable (true) or went away (false). */
        void onLink(boolean up);
    }

    private final Context pluginContext, atakContext;
    private final List<String> ids;
    private final Callback callback;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private volatile IEquipmentManager manager;   // null while not connected
    private volatile boolean closed;

    public EquipmentLink(Context pluginContext, Context atakContext, List<String> ids, Callback callback) {
        this.pluginContext = pluginContext;
        this.atakContext = atakContext;
        this.ids = new ArrayList<>(ids);
        this.callback = callback;
    }

    public void open() {
        bind();
    }

    /** Sends configs. done gets null if the manager accepted them, otherwise why not. */
    public void apply(List<RadioConfig> configs, Consumer<String> done) {
        worker.execute(() -> {
            String result;
            IEquipmentManager m = manager;
            try {
                result = m == null ? "The equipment manager isn't running" : m.apply(configs);
            } catch (RemoteException | RuntimeException e) {   // RuntimeException: e.g. SecurityException
                result = "The equipment manager stopped: " + e;
            }
            String r = result;
            post(() -> done.accept(r));
        });
    }

    public void close() {
        closed = true;
        IEquipmentManager m = manager;
        manager = null;
        worker.execute(() -> {
            try {
                if (m != null)
                    m.unregister(listener);
            } catch (RemoteException | RuntimeException ignored) {
                // gone already: nothing to unregister from
            }
        });
        worker.shutdown();
        try {
            atakContext.unbindService(connection);
        } catch (IllegalArgumentException ignored) {
            // not bound
        }
    }

    // ---- binding --------------------------------------------------------------------------------

    private void bind() {
        Intent i = new Intent().setClassName(pluginContext.getPackageName(),
                EquipmentManagerService.class.getName());
        // ATAK's context, as for the gRPC host (GrpcChannels): the binding belongs to ATAK's process
        if (!atakContext.bindService(i, connection, Context.BIND_AUTO_CREATE))
            post(() -> callback.onLink(false));
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            if (closed)
                return;   // connected after the screen went: close() has unbound
            IEquipmentManager m = IEquipmentManager.Stub.asInterface(service);
            manager = m;
            worker.execute(() -> {
                try {
                    m.register(ids, listener);
                    List<RadioCapability> caps = m.getCapabilities(ids);
                    List<RadioStatus> now = m.getStatus(ids);
                    post(() -> {
                        callback.onLink(true);
                        callback.onCapabilities(caps);
                        for (RadioStatus s : now)
                            callback.onStatus(s);
                    });
                } catch (RemoteException | RuntimeException e) {
                    Log.w(TAG, "equipment manager failed while connecting", e);
                    post(() -> callback.onLink(false));
                }
            });
        }

        /** Its process died. Android restarts it and calls onServiceConnected again. */
        @Override
        public void onServiceDisconnected(ComponentName name) {
            manager = null;
            post(() -> callback.onLink(false));
        }

        /** Android won't reconnect this binding: bind afresh. */
        @Override
        public void onBindingDied(ComponentName name) {
            manager = null;
            post(() -> callback.onLink(false));
            if (closed)
                return;
            try {
                atakContext.unbindService(this);
            } catch (IllegalArgumentException ignored) {
            }
            bind();
        }
    };

    // Called by the manager on one of this process's binder threads.
    private final IRadioStatusListener.Stub listener = new IRadioStatusListener.Stub() {
        @Override
        public void onStatus(RadioStatus status) {
            post(() -> callback.onStatus(status));
        }
    };

    /** Runs on the UI thread, unless the link has been closed by then. */
    private void post(Runnable r) {
        ui.post(() -> {
            if (!closed)
                r.run();
        });
    }
}
