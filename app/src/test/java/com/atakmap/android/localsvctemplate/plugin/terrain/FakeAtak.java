package com.atakmap.android.localsvctemplate.plugin.terrain;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleBinaryOperator;

/**
 * Stands in for ATAK (TakElevation): heights from a terrain function, geoid heights from a geoid
 * function, posts laid out exactly as createHeightmap lays them out.
 */
final class FakeAtak extends TakElevation {
    final DoubleBinaryOperator ground; // (lat, lon) -> HAE, NaN = no data
    final DoubleBinaryOperator geoid;  // (lat, lon) -> geoid height
    final List<Grid> grids = new CopyOnWriteArrayList<>();
    final AtomicInteger pointCalls = new AtomicInteger();
    volatile long delayMs;             // > 0: grid fills take this long
    volatile boolean broken;           // true: every lookup throws, as ATAK might

    /** One grid asked for. */
    static final class Grid {
        final double north, south, east, west;
        final int rows, cols;

        Grid(double north, double south, double east, double west, int rows, int cols) {
            this.north = north;
            this.south = south;
            this.east = east;
            this.west = west;
            this.rows = rows;
            this.cols = cols;
        }
    }

    FakeAtak(DoubleBinaryOperator ground, DoubleBinaryOperator geoid) {
        this.ground = ground;
        this.geoid = geoid;
    }

    FakeAtak(DoubleBinaryOperator ground) {
        this(ground, (lat, lon) -> 20);
    }

    /** ATAK calls made, of either kind. */
    int calls() {
        return grids.size() + pointCalls.get();
    }

    @Override
    public float[] grid(double north, double south, double east, double west, int rows, int cols) {
        if (broken)
            throw new IllegalStateException("no elevation engine");
        grids.add(new Grid(north, south, east, west, rows, cols));
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ignored) {
            }
        }
        float[] v = new float[rows * cols];
        for (int row = 0; row < rows; row++) {
            double lat = Math.max(-90, Math.min(90, north - (north - south) * row / (rows - 1)));
            for (int col = 0; col < cols; col++) {
                double lon = west + (east - west) * col / (cols - 1);
                if (lon > 180)
                    lon -= 360;
                v[row * cols + col] = (float) ground.applyAsDouble(lat, lon);
            }
        }
        return v;
    }

    @Override
    public double[] points(double[] lat, double[] lon) {
        if (broken)
            throw new IllegalStateException("no elevation engine");
        pointCalls.incrementAndGet();
        double[] out = new double[lat.length];
        for (int i = 0; i < lat.length; i++)
            out[i] = ground.applyAsDouble(lat[i], lon[i]);
        return out;
    }

    @Override
    public double geoid(double lat, double lon) {
        if (lon > 180)
            lon -= 360;
        return geoid.applyAsDouble(lat, lon);
    }
}
