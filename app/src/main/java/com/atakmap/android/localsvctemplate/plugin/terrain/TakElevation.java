package com.atakmap.android.localsvctemplate.plugin.terrain;

import com.atakmap.coremap.maps.coords.GeoPoint;
import com.atakmap.map.elevation.ElevationManager;
import com.atakmap.map.elevation.ElevationSource;
import com.atakmap.map.elevation.ElevationSourceBuilder;
import com.atakmap.map.elevation.ElevationSourceManager;
import com.atakmap.map.elevation.TileMatrixElevationSource;
import com.atakmap.map.layer.feature.geometry.Envelope;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Heights from ATAK's elevation data (its loaded DTED, SRTM, lidar ...), finest data first, as
 * metres HAE (NaN = no data). The only class that talks to ATAK, so only works in ATAK's process.
 * Nothing cached here: that's {@link TileCache}'s job. Called from many threads at once.
 */
public class TakElevation {

    /**
     * A grid of rows x cols posts evenly spaced in lat/lon, edges inclusive, row-major from the
     * north-west corner (row 0 north, column 0 west).
     *
     * One native createHeightmap call: ATAK lays out the posts and samples its data in C++,
     * several times faster than getElevation over the same points, with identical heights
     * (docs/terrain-elevation-benchmarks.md).
     */
    public float[] grid(double north, double south, double east, double west, int rows, int cols) {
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

    /** Each point, in one batch getElevation call: ~8-10 ms fixed cost per call, however few points. */
    public double[] points(double[] lat, double[] lon) {
        List<GeoPoint> pts = new ArrayList<>(lat.length);
        for (int i = 0; i < lat.length; i++)
            pts.add(new GeoPoint(lat[i], lon[i]));
        double[] hae = new double[lat.length];
        ElevationManager.getElevation(pts.iterator(), hae, null, null);
        return hae;
    }

    /** The EGM96 geoid height (HAE - MSL), metres. */
    public double geoid(double lat, double lon) {
        if (lon > 180)
            lon -= 360;
        return ElevationManager.getGeoidHeight(Math.max(-90, Math.min(90, lat)), lon);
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
