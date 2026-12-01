package com.atakmap.android.localsvctemplate.plugin.terrain;

import com.example.elevation.proto.LevelStats;
import com.example.elevation.proto.StatsResponse;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import io.grpc.Status;
import io.grpc.StatusException;

/**
 * Heights from cached grids, fetched from a {@link TerrainSource} a tile at a time.
 *
 * Elevation: one grid worldwide, a post every 1" of arc, edges on whole arcseconds - DTED2's own
 * posts (below 50 deg), so with DTED2 the cached values are its raw heights. Cut into tiles of
 * TILE x TILE posts; neighbouring tiles share their edge posts, so any point is sampled
 * (bilinear, as ATAK samples DTED) from one tile. The geoid has its own grid at 15' (EGM96's).
 *
 * Thread-safe: many worker threads can sample at once. Concurrent requests for the same tile
 * share one fetch; least recently used tiles go first when the cache is full.
 */
final class TileCache {
    static final double SPACING_DEG = 1.0 / 3600; // 1"
    /** The elevation grid's spacing in metres, north-south (~30.9 m). */
    static final double SPACING_M = 2 * Math.PI * Geo.EARTH_RADIUS_M / 360 / 3600;
    private static final int ELEVATION = 0;

    // posts per side (511 cells): ~15.8 km at 1", 1 MB of floats, ~0.1 s to fill with
    // createHeightmap. Edges on whole multiples of the spacing, so at 1" they're DTED2's own posts.
    static final int TILE = 512;
    static final int GEOID_TILE = 64;
    static final double GEOID_SPACING_DEG = 0.25;
    private static final int GEOID = -1;

    /** The most tiles one call may need (~0.5 GB of ground). Beyond: RESOURCE_EXHAUSTED. */
    static final int MAX_TILES_PER_CALL = 512;

    private final TerrainSource source;
    private final long maxBytes;

    // access-ordered: iteration starts at the least recently used
    private final LinkedHashMap<Key, Tile> tiles = new LinkedHashMap<>(64, 0.75f, true); // guarded by this
    private long bytes; // guarded by this
    private final Map<Key, CompletableFuture<Tile>> inFlight = new ConcurrentHashMap<>();

    final AtomicLong hits = new AtomicLong();
    final AtomicLong misses = new AtomicLong();
    final AtomicLong evictions = new AtomicLong();
    final AtomicLong fetches = new AtomicLong();
    final AtomicLong fetchFailures = new AtomicLong();
    private final AtomicLong fetchNanosTotal = new AtomicLong();
    private final AtomicLong fetchNanosMax = new AtomicLong();

    TileCache(TerrainSource source, long maxBytes) {
        this.source = source;
        this.maxBytes = maxBytes;
    }

    long maxBytes() {
        return maxBytes;
    }

    /** HAE heights at the points (NaN = no data). deadline: System.nanoTime() based. */
    double[] elevations(double[] lat, double[] lon, long deadline) throws StatusException {
        return sample(ELEVATION, lat, lon, deadline);
    }

    /** EGM96 geoid heights at the points. */
    double[] geoids(double[] lat, double[] lon, long deadline) throws StatusException {
        return sample(GEOID, lat, lon, deadline);
    }

    // ---- sampling ---------------------------------------------------------------------------

    private static double spacingDeg(int level) {
        return level == GEOID ? GEOID_SPACING_DEG : SPACING_DEG;
    }

    private static int posts(int level) {
        return level == GEOID ? GEOID_TILE : TILE;
    }

    private double[] sample(int level, double[] lat, double[] lon, long deadline) throws StatusException {
        final double s = spacingDeg(level);
        final int n = posts(level);
        final int cells = n - 1;
        final int count = lat.length;

        // which tile each point is in, and where in it
        Key[] keyOf = new Key[count];
        double[] fx = new double[count], fy = new double[count];
        Map<Key, Tile> needed = new HashMap<>();
        for (int i = 0; i < count; i++) {
            double x = (lon[i] + 180) / s;
            double y = (lat[i] + 90) / s;
            int tx = (int) Math.floor(x / cells);
            int ty = (int) Math.floor(y / cells);
            Key k = new Key(level, tx, ty);
            keyOf[i] = k;
            fx[i] = x - (double) tx * cells;              // 0 .. cells, from the west edge
            fy[i] = cells - (y - (double) ty * cells);    // 0 .. cells, from the north edge
            needed.put(k, null);
        }
        if (needed.size() > MAX_TILES_PER_CALL)
            throw Status.RESOURCE_EXHAUSTED.withDescription("the points span " + needed.size()
                    + " tiles (max " + MAX_TILES_PER_CALL + "): split the request").asException();

        fetchAll(needed, deadline);

        double[] out = new double[count];
        for (int i = 0; i < count; i++)
            out[i] = bilinear(needed.get(keyOf[i]).values, n, fx[i], fy[i]);
        return out;
    }

    /**
     * Bilinear between the four posts around (fx, fy). Posts without data are left out and the
     * others re-weighted; NaN only if all four are empty.
     */
    private static double bilinear(float[] v, int n, double fx, double fy) {
        int cells = n - 1;
        int ix = Math.min((int) Math.floor(fx), cells - 1);
        int iy = Math.min((int) Math.floor(fy), cells - 1);
        double wx = fx - ix, wy = fy - iy;
        double sum = 0, weight = 0;
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                double w = (dx == 0 ? 1 - wx : wx) * (dy == 0 ? 1 - wy : wy);
                float h = v[(iy + dy) * n + ix + dx];
                if (w > 0 && !Float.isNaN(h)) {
                    sum += w * h;
                    weight += w;
                }
            }
        }
        if (weight > 0)
            return sum / weight;
        // exactly on a post with no data, or all four empty
        return Double.NaN;
    }

    // ---- fetching ---------------------------------------------------------------------------

    /** Fills every value in needed: from the cache, or fetched (all at once, then waited for). */
    private void fetchAll(Map<Key, Tile> needed, long deadline) throws StatusException {
        Map<Key, CompletableFuture<Tile>> waiting = new HashMap<>();
        for (Map.Entry<Key, Tile> e : needed.entrySet()) {
            Tile t;
            synchronized (this) {
                t = tiles.get(e.getKey());
            }
            if (t != null) {
                hits.incrementAndGet();
                e.setValue(t);
            } else {
                misses.incrementAndGet();
                waiting.put(e.getKey(), fetch(e.getKey()));
            }
        }
        for (Map.Entry<Key, CompletableFuture<Tile>> e : waiting.entrySet()) {
            long left = deadline - System.nanoTime();
            try {
                needed.put(e.getKey(), e.getValue().get(Math.max(0, left), TimeUnit.NANOSECONDS));
            } catch (TimeoutException ex) {
                throw Status.DEADLINE_EXCEEDED.withDescription("terrain fetch timed out").asException();
            } catch (ExecutionException ex) {
                throw Status.fromThrowable(ex.getCause()).asException();
            } catch (CancellationException ex) {
                throw Status.UNAVAILABLE.withDescription("terrain fetch abandoned").asException();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw Status.CANCELLED.withDescription("interrupted").asException();
            }
        }
    }

    /** One fetch per tile at a time: a second caller gets the same future. */
    private CompletableFuture<Tile> fetch(Key key) throws StatusException {
        CompletableFuture<Tile> mine = new CompletableFuture<>();
        CompletableFuture<Tile> existing = inFlight.putIfAbsent(key, mine);
        if (existing != null)
            return existing;

        final long start = System.nanoTime();
        CompletableFuture<float[]> grid;
        try {
            fetches.incrementAndGet();
            grid = source.grid(request(key));
        } catch (StatusException e) {
            fetchFailures.incrementAndGet();
            inFlight.remove(key, mine);
            mine.completeExceptionally(e);
            throw e;
        }
        grid.whenComplete((values, t) -> {
            long took = System.nanoTime() - start;
            fetchNanosTotal.addAndGet(took);
            fetchNanosMax.accumulateAndGet(took, Math::max);
            if (t != null) {
                fetchFailures.incrementAndGet();
                inFlight.remove(key, mine);
                mine.completeExceptionally(t);
                return;
            }
            Tile tile = new Tile(values);
            put(key, tile);
            inFlight.remove(key, mine);
            mine.complete(tile);
        });
        return mine;
    }

    private static Grid request(Key k) {
        double s = spacingDeg(k.level);
        int n = posts(k.level);
        double span = s * (n - 1);
        double west = -180 + k.tx * span, south = -90 + k.ty * span;
        return new Grid(k.level == GEOID ? Grid.GEOID : Grid.ELEVATION,
                south + span, south, west + span, west, n, n);
    }

    private synchronized void put(Key key, Tile tile) {
        Tile old = tiles.put(key, tile);
        if (old != null)
            bytes -= old.bytes();
        bytes += tile.bytes();
        Iterator<Map.Entry<Key, Tile>> it = tiles.entrySet().iterator();
        while (bytes > maxBytes && it.hasNext()) {
            Map.Entry<Key, Tile> lru = it.next();
            if (lru.getKey().equals(key))
                continue; // never the one just added
            bytes -= lru.getValue().bytes();
            it.remove();
            evictions.incrementAndGet();
        }
    }

    // ---- stats ------------------------------------------------------------------------------

    synchronized void stats(StatsResponse.Builder out) {
        int count = 0, geoid = 0;
        long posts = 0, noData = 0;
        for (Map.Entry<Key, Tile> e : tiles.entrySet()) {
            if (e.getKey().level == GEOID) {
                geoid++;
                continue;
            }
            count++;
            posts += e.getValue().values.length;
            noData += e.getValue().noData;
        }
        if (count > 0)
            out.addLevels(LevelStats.newBuilder()
                    .setSpacingArcsec(1).setSpacingM(SPACING_M)
                    .setTiles(count).setPosts(posts).setNoDataPosts(noData));
        long done = fetches.get() - inFlight.size();
        out.setGeoidTiles(geoid)
                .setCacheBytes(bytes).setCacheMaxBytes(maxBytes)
                .setHits(hits.get()).setMisses(misses.get()).setEvictions(evictions.get())
                .setFetches(fetches.get()).setFetchFailures(fetchFailures.get())
                .setFetchMsMean(done > 0 ? fetchNanosTotal.get() / 1e6 / done : 0)
                .setFetchMsMax(fetchNanosMax.get() / 1e6);
    }

    // ---- types ------------------------------------------------------------------------------

    private static final class Key {
        final int level, tx, ty;

        Key(int level, int tx, int ty) {
            this.level = level;
            this.tx = tx;
            this.ty = ty;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key))
                return false;
            Key k = (Key) o;
            return level == k.level && tx == k.tx && ty == k.ty;
        }

        @Override
        public int hashCode() {
            return (level * 31 + tx) * 1_000_003 + ty;
        }
    }

    private static final class Tile {
        final float[] values;
        final int noData;

        Tile(float[] values) {
            this.values = values;
            int nd = 0;
            for (float v : values)
                if (Float.isNaN(v))
                    nd++;
            this.noData = nd;
        }

        long bytes() {
            return values.length * 4L + 32;
        }
    }
}
