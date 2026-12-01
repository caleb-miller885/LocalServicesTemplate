package com.atakmap.android.localsvctemplate.plugin.terrain;


import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleBinaryOperator;

import io.grpc.Status;
import io.grpc.StatusException;

/**
 * Stands in for ATAK: fills grids from a terrain function and a geoid function, posts laid out
 * exactly as the plugin's TakElevationProvider lays them out.
 */
final class FakeAtak implements TerrainSource {
    final DoubleBinaryOperator ground; // (lat, lon) -> HAE, NaN = no data
    final DoubleBinaryOperator geoid;  // (lat, lon) -> geoid height
    final List<Grid> requests = new CopyOnWriteArrayList<>();
    volatile boolean attached = true;
    volatile long delayMs; // > 0: fills take this long, on another thread (as ATAK's do)

    FakeAtak(DoubleBinaryOperator ground, DoubleBinaryOperator geoid) {
        this.ground = ground;
        this.geoid = geoid;
    }

    FakeAtak(DoubleBinaryOperator ground) {
        this(ground, (lat, lon) -> 20);
    }

    @Override
    public CompletableFuture<float[]> grid(Grid r) throws StatusException {
        if (!attached)
            throw Status.UNAVAILABLE.withDescription("no terrain").asException();
        requests.add(r);
        if (delayMs > 0)
            return CompletableFuture.supplyAsync(() -> {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ignored) {
                }
                return fill(r, ground, geoid);
            });
        return CompletableFuture.completedFuture(fill(r, ground, geoid));
    }

    @Override
    public boolean attached() {
        return attached;
    }

    @Override
    public long attachCount() {
        return 1;
    }

    long fetchesOf(int kind) {
        return requests.stream().filter(r -> r.kind == kind).count();
    }

    /** The plugin's post layout: row 0 north, column 0 west, edges inclusive, lon wrapped. */
    static float[] fill(Grid r, DoubleBinaryOperator ground, DoubleBinaryOperator geoid) {
        float[] v = new float[r.rows * r.cols];
        for (int row = 0; row < r.rows; row++) {
            double lat = r.north - (r.north - r.south) * row / (r.rows - 1);
            lat = Math.max(-90, Math.min(90, lat));
            for (int col = 0; col < r.cols; col++) {
                double lon = r.west + (r.east - r.west) * col / (r.cols - 1);
                if (lon > 180)
                    lon -= 360;
                v[row * r.cols + col] = (float) (r.kind == Grid.GEOID
                        ? geoid.applyAsDouble(lat, lon) : ground.applyAsDouble(lat, lon));
            }
        }
        return v;
    }
}
