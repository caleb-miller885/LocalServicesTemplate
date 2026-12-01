package com.atakmap.android.localsvctemplate.plugin.terrain;

import java.util.concurrent.CompletableFuture;

import io.grpc.StatusException;

/**
 * Where grids of heights come from. On the device: ATAK, through {@link ProviderLink}. In tests
 * (or on a server with its own DEM): anything that can fill a {@link Grid}.
 */
public interface TerrainSource {
    /**
     * Starts fetching a grid. The future completes with rows * cols values (row-major from the
     * north-west, NaN = no data), or exceptionally with a {@link StatusException}.
     *
     * @throws StatusException UNAVAILABLE straight away if there's no source right now.
     */
    CompletableFuture<float[]> grid(Grid grid) throws StatusException;

    /** True while grids can be fetched (on the device: while ATAK is registered). */
    boolean attached();

    /** How many times a provider has registered since start-up (on the device: ATAK restarts). */
    long attachCount();
}
