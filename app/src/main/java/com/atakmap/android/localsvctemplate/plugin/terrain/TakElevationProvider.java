package com.atakmap.android.localsvctemplate.plugin.terrain;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.OsConstants;
import android.util.Log;

import com.atakmap.map.elevation.ElevationManager;
import com.atakmap.map.elevation.ElevationSource;
import com.atakmap.map.elevation.ElevationSourceBuilder;
import com.atakmap.map.elevation.ElevationSourceManager;
import com.atakmap.map.elevation.TileMatrixElevationSource;
import com.atakmap.map.layer.feature.geometry.Envelope;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Runs in ATAK's process: the source of heights for the TAK terrain service (":terrain"). ATAK's
 * elevation engine is only reachable here, and nothing can bind into ATAK's process, so this binds
 * to the terrain service (AIDL, like the equipment manager's EquipmentLink) and registers itself;
 * the terrain service then calls fillTile when its cache is missing a tile.
 *
 * Reconnects by itself: if the terrain service's process dies, Android restarts it (the binding
 * has BIND_AUTO_CREATE) and calls onServiceConnected again, and this registers again.
 *
 * start() and stop() on the UI thread. fillTile runs on Binder threads (the terrain service
 * limits how many run at once).
 */
public final class TakElevationProvider {
    private static final String TAG = "TakElevationProvider";

    private final Context pluginContext;
    private final Context atakContext;
    // The shared memory handed back from fillTile: the terrain service gets its own copy of the
    // handle when the reply is sent, so ours is closed shortly afterwards.
    private final ScheduledExecutorService closer = Executors.newSingleThreadScheduledExecutor();
    private boolean bound;
    private boolean stopped;

    private final ITakElevationProvider.Stub provider = new ITakElevationProvider.Stub() {
        @Override
        public SharedMemory fillTile(int kind, double north, double south, double east, double west,
                int rows, int cols) {
            long t0 = System.nanoTime();
            try {
                double[] v = kind == GEOID ? geoid(north, south, east, west, rows, cols)
                        : elevation(north, south, east, west, rows, cols);
                SharedMemory mem = SharedMemory.create("terrain-tile", v.length * 4);
                ByteBuffer b = mem.mapReadWrite();
                try {
                    FloatBuffer f = b.order(ByteOrder.nativeOrder()).asFloatBuffer();
                    for (double d : v)
                        f.put((float) d);
                } finally {
                    SharedMemory.unmap(b);
                }
                mem.setProtect(OsConstants.PROT_READ);
                closer.schedule(mem::close, 10, TimeUnit.SECONDS);
                if (Log.isLoggable(TAG, Log.DEBUG))
                    Log.d(TAG, String.format(Locale.US, "%s %dx%d in %.0f ms", kind == GEOID ? "geoid" : "elevation",
                            rows, cols, (System.nanoTime() - t0) / 1e6));
                return mem;
            } catch (Exception e) {
                Log.w(TAG, "tile fill failed", e);
                // IllegalStateException is carried across to the terrain service
                throw new IllegalStateException(String.valueOf(e.getMessage()));
            }
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            try {
                ITerrainHost.Stub.asInterface(service).registerProvider(provider);
                Log.i(TAG, "registered with the terrain service");
            } catch (RemoteException e) {
                Log.w(TAG, "couldn't register with the terrain service", e);
            }
        }

        /** Its process died. Android restarts it and calls onServiceConnected again. */
        @Override
        public void onServiceDisconnected(ComponentName name) {
            Log.i(TAG, "terrain service went away; waiting for it to restart");
        }

        /** The binding can't recover (e.g. the plugin was updated): bind afresh. */
        @Override
        public void onBindingDied(ComponentName name) {
            unbind();
            if (!stopped)
                bind();
        }
    };

    /**
     * @param pluginContext the plugin's context, for its package name
     * @param atakContext   ATAK's context: the binding is ATAK's (MapView.getMapView().getContext())
     */
    public TakElevationProvider(Context pluginContext, Context atakContext) {
        this.pluginContext = pluginContext;
        this.atakContext = atakContext;
    }

    public void start() {
        stopped = false;
        bind();
    }

    public void stop() {
        stopped = true;
        unbind();
        closer.shutdown();
    }

    private void bind() {
        Intent i = new Intent(TerrainServiceHost.ACTION_PROVIDER)
                .setClassName(pluginContext.getPackageName(), TerrainServiceHost.class.getName());
        bound = atakContext.bindService(i, connection, Context.BIND_AUTO_CREATE);
        if (!bound)
            Log.w(TAG, "couldn't bind to the terrain service");
    }

    private void unbind() {
        if (bound) {
            atakContext.unbindService(connection);
            bound = false;
        }
    }

    // ---- heights from ATAK ------------------------------------------------------------------------

    /**
     * Metres HAE, NaN where ATAK has nothing. One native createHeightmap call: ATAK lays out the
     * posts and samples its data (bilinear between the data's posts, as getElevation does) in
     * C++, several times faster than getElevation over a list of points. Finest data first, as
     * getElevation.
     */
    private static double[] elevation(double north, double south, double east, double west, int rows, int cols) {
        ElevationManager.HeightmapParams p = new ElevationManager.HeightmapParams();
        p.bounds = new Envelope(west, south, 0, east, north, 0);
        p.numPostsLat = rows;
        p.numPostsLng = cols; // row 0 north (invertYAxis false)
        double[] hae = new double[rows * cols];
        ElevationManager.createHeightmap(hae, sources(), 0, p, ElevationManager.HeightmapStrategy.HighestResolution);
        return hae;
    }

    /**
     * ATAK's elevation sources as one. Rebuilt per fill (cheap), so newly loaded data is used.
     * Leaves out the Java tile-matrix sources (ATAK's streamed online terrain): they throw when
     * queried by createHeightmap.
     */
    private static ElevationSource sources() {
        Collection<ElevationSource> all = new ArrayList<>();
        ElevationSourceManager.getSources(all);
        List<ElevationSource> usable = new ArrayList<>(all.size());
        for (ElevationSource src : all)
            if (!(src instanceof TileMatrixElevationSource))
                usable.add(src);
        return ElevationSourceBuilder.multiplex("terrain-service", usable.toArray(new ElevationSource[0]));
    }

    /** EGM96 geoid height at each post (HAE = MSL + geoid). Longitudes past 180 wrap. */
    private static double[] geoid(double north, double south, double east, double west, int rows, int cols) {
        double[] out = new double[rows * cols];
        for (int r = 0; r < rows; r++) {
            double lat = Math.max(-90, Math.min(90, north - (north - south) * r / (rows - 1)));
            for (int c = 0; c < cols; c++) {
                double lon = west + (east - west) * c / (cols - 1);
                if (lon > 180)
                    lon -= 360;
                out[r * cols + c] = ElevationManager.getGeoidHeight(lat, lon);
            }
        }
        return out;
    }
}
