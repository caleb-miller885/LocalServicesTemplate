package com.atakmap.android.localsvctemplate.plugin.terrain;

import android.os.RemoteException;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;

/**
 * Heights sampled from small tiles of ATAK's data, kept in memory.
 *
 * A tile is TILE x TILE heights, one every 1" of arc, on whole arcseconds - DTED2's own posts
 * (below 50 deg), so with DTED2 the cached values are its raw heights. Each is filled by one
 * ITakElevation.getElevation call (createHeightmap); neighbouring tiles share their edge
 * heights, so any point is sampled (bilinear, as ATAK samples DTED) from one
 * tile. Each tile also keeps the geoid height at its four corners: the geoid changes over
 * hundreds of km, so bilinear between them is exact to millimetres, and gives MSL for free.
 *
 * This lives in the terrain service's own process (its own heap, ~256 MB): tiles are small
 * (64 KB) and the whole cache is capped (32 MB); least recently used tiles go first.
 * A tile ATAK couldn't be reached for throws {@link TerrainService.AtakGone}.
 *
 * Thread-safe: many calls can sample at once; a tile wanted by several at once is filled once.
 */
final class TileCache {
    static final double SPACING_DEG = 1.0 / 3600; // 1"
    /** The spacing between heights in metres, north-south (~30.9 m). */
    static final double SPACING_M = 2 * Math.PI * Geo.EARTH_RADIUS_M / 360 / 3600;

    /** Posts per side: 127" (~3.9 km N-S) of 4-byte floats = 64 KB, a few ms to fill. */
    static final int TILE = 128;
    static final long MAX_BYTES = 32L * 1024 * 1024;


    // access-ordered: iteration starts at the least recently used
    private final LinkedHashMap<Long, Tile> tiles = new LinkedHashMap<>(64, 0.75f, true); // guarded by this
    private long bytes; // guarded by this
    private final Map<Long, CompletableFuture<Tile>> filling = new ConcurrentHashMap<>();

    /**
     * Into hae and geoid: the heights at each point (hae NaN = no data; MSL = hae - geoid).
     * Fills missing tiles first, on this thread. Points next to each other (a profile) are
     * mostly in the same tile, so the tile is looked up only when it changes.
     */
    void sample(ITakElevation tak, double[] lat, double[] lon, double[] hae, double[] geoid) {
        final int cells = TILE - 1;
        long lastKey = Long.MIN_VALUE;
        Tile tile = null;
        for (int i = 0; i < lat.length; i++) {
            double x = (lon[i] + 180) / SPACING_DEG;
            double y = (lat[i] + 90) / SPACING_DEG;
            int tx = (int) Math.floor(x / cells);
            int ty = (int) Math.floor(y / cells);
            long key = ((long) tx << 32) | (ty & 0xffffffffL);
            if (key != lastKey) {
                tile = tile(tak, key, tx, ty);
                lastKey = key;
            }
            double fx = x - (double) tx * cells;           // 0 .. cells, from the west edge
            double fy = cells - (y - (double) ty * cells); // 0 .. cells, from the north edge
            hae[i] = bilinear(tile.hae, fx, fy);
            geoid[i] = tile.geoid(fx / cells, fy / cells);
        }
    }

    /**
     * Bilinear between the four posts around (fx, fy). Posts without data are left out and the
     * others re-weighted; NaN only if all four are empty.
     */
    static double bilinear(float[] v, double fx, double fy) {
        int cells = TILE - 1;
        int ix = Math.min((int) Math.floor(fx), cells - 1);
        int iy = Math.min((int) Math.floor(fy), cells - 1);
        double wx = fx - ix, wy = fy - iy;
        double sum = 0, weight = 0;
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                double w = (dx == 0 ? 1 - wx : wx) * (dy == 0 ? 1 - wy : wy);
                float h = v[(iy + dy) * TILE + ix + dx];
                if (w > 0 && !Float.isNaN(h)) {
                    sum += w * h;
                    weight += w;
                }
            }
        }
        return weight > 0 ? sum / weight : Double.NaN;
    }

    // ---- tiles ------------------------------------------------------------------------------

    private Tile tile(ITakElevation tak, long key, int tx, int ty) {
        synchronized (this) {
            Tile t = tiles.get(key);
            if (t != null)
                return t;
        }
        CompletableFuture<Tile> mine = new CompletableFuture<>();
        CompletableFuture<Tile> other = filling.putIfAbsent(key, mine);
        if (other != null) { // someone else is filling it: wait for theirs
            try {
                return other.join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : e;
            }
        }
        try {
            Tile t = fill(tak, tx, ty);
            put(key, t);
            mine.complete(t);
            return t;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            filling.remove(key, mine);
        }
    }

    private Tile fill(ITakElevation tak, int tx, int ty) {
        double span = SPACING_DEG * (TILE - 1);
        double west = -180 + tx * span, south = -90 + ty * span;
        double north = south + span, east = west + span;
        try {
            float[] hae = tak.getElevation(north, south, east, west, TILE, TILE);
            if (hae == null || hae.length != TILE * TILE)
                throw new IllegalStateException("ATAK gave the wrong number of heights for a tile");
            // corners NW, NE, SW, SE
            return new Tile(hae, tak.getGeoids(new double[] { north, north, south, south },
                    new double[] { west, east, west, east }));
        } catch (RemoteException e) {
            throw new TerrainService.AtakGone(e);
        }
    }

    private synchronized void put(long key, Tile tile) {
        Tile old = tiles.put(key, tile);
        if (old != null)
            bytes -= Tile.BYTES;
        bytes += Tile.BYTES;
        Iterator<Map.Entry<Long, Tile>> it = tiles.entrySet().iterator();
        while (bytes > MAX_BYTES && it.hasNext()) {
            if (it.next().getKey() == key)
                continue; // never the one just added
            it.remove();
            bytes -= Tile.BYTES;
        }
    }

    private static final class Tile {
        static final long BYTES = TILE * TILE * 4L + 64;

        final float[] hae;
        final float gNW, gNE, gSW, gSE; // geoid at the corners

        Tile(float[] hae, float[] g) {
            this.hae = hae;
            gNW = g[0];
            gNE = g[1];
            gSW = g[2];
            gSE = g[3];
        }

        /** u: 0 west .. 1 east, v: 0 north .. 1 south. */
        double geoid(double u, double v) {
            return (1 - v) * ((1 - u) * gNW + u * gNE) + v * ((1 - u) * gSW + u * gSE);
        }
    }
}
