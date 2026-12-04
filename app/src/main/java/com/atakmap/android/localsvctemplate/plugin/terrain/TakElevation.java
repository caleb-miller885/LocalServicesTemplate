package com.atakmap.android.localsvctemplate.plugin.terrain;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.RemoteException;

import com.atakmap.map.elevation.ElevationManager;
import com.atakmap.map.elevation.ElevationSource;
import com.atakmap.map.elevation.ElevationSourceBuilder;
import com.atakmap.map.elevation.ElevationSourceManager;
import com.atakmap.map.elevation.TileMatrixElevationSource;
import com.atakmap.map.layer.feature.geometry.Envelope;
import com.example.elevation.TerrainServiceIPC;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * ATAK's elevation data (its loaded DTED, SRTM, lidar ...), finest data first, as metres HAE
 * (NaN = no data), for the terrain service. Runs in ATAK's process - the only place ATAK's
 * elevation is - and the terrain service runs in the plugin's ":terrain" process, so this binds
 * to it and hands itself over (ITerrainSetup.attach); the terrain service then calls back here
 * for heights. Android restarts the terrain service if it dies, and this attaches again.
 *
 *   TakElevation tak = new TakElevation(pluginContext, atakContext);
 *   tak.start();          // onStart
 *   tak.terrain()         // the terrain service, for the plugin's own calls (null until bound)
 *   tak.stop();           // onStop
 *
 * Nothing cached here: that's the terrain service's TileCache. Called from many threads at once.
 */
public class TakElevation extends ITakElevation.Stub implements ServiceConnection {
    private final Context pluginContext, atakContext;
    private volatile TerrainServiceIPC terrain; // null: not bound

    public TakElevation(Context pluginContext, Context atakContext) {
        this.pluginContext = pluginContext;
        this.atakContext = atakContext;
    }

    // ---- the link to the terrain service --------------------------------------------------------

    public void start() {
        // ATAK's context: this code runs in ATAK's process, so ATAK is who binds
        atakContext.bindService(new Intent().setClassName(pluginContext.getPackageName(),
                TerrainService.class.getName()), this, Context.BIND_AUTO_CREATE);
    }

    public void stop() {
        atakContext.unbindService(this);
        terrain = null;
    }

    /** The terrain service, for the plugin's own calls (off the UI thread); null until bound. */
    public TerrainServiceIPC terrain() {
        return terrain;
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        try {
            terrain = TerrainService.client(ITerrainSetup.Stub.asInterface(service).attach(this));
        } catch (RemoteException ignored) {
            // it died: Android restarts it and calls this again
        }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        terrain = null;
    }

    /** The binding can't recover (the plugin was reinstalled): bind afresh. */
    @Override
    public void onBindingDied(ComponentName name) {
        stop();
        start();
    }

    // ---- ATAK's elevation -----------------------------------------------------------------------

    /**
     * Heights at rows x cols points evenly spaced over the area, edges included, row by row from
     * the north-west corner (row 0 north, column 0 west).
     *
     * One native createHeightmap call: ATAK lays out the points and samples its data in C++,
     * several times faster than getElevation over the same points, with identical heights
     * (docs/terrain-elevation-benchmarks.md).
     */
    @Override
    public float[] getElevation(double north, double south, double east, double west, int rows, int cols) {
        ElevationManager.HeightmapParams p = new ElevationManager.HeightmapParams();
        p.bounds = new Envelope(west, south, 0, east, north, 0);
        p.numPostsLat = rows;
        p.numPostsLng = cols; // row 0 north (invertYAxis false)
        double[] hae = new double[rows * cols];
        ElevationManager.createHeightmap(hae, sources(), 0, p, ElevationManager.HeightmapStrategy.HighestResolution);
        float[] out = new float[hae.length];
        for (int i = 0; i < hae.length; i++)
            out[i] = (float) hae[i];
        return out;
    }

    /** The EGM96 geoid height (HAE - MSL) at each point, metres. */
    @Override
    public float[] getGeoids(double[] lat, double[] lon) {
        float[] out = new float[lat.length];
        for (int i = 0; i < lat.length; i++) {
            double ln = lon[i] > 180 ? lon[i] - 360 : lon[i];
            out[i] = (float) ElevationManager.getGeoidHeight(Math.max(-90, Math.min(90, lat[i])), ln);
        }
        return out;
    }

    /**
     * ATAK's elevation sources as one. Rebuilt per call (cheap), so newly loaded data is used.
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
}
