package com.example.localservices;

import android.content.Context;

import io.grpc.ManagedChannel;
import io.grpc.binder.AndroidComponentAddress;
import io.grpc.binder.BinderChannelBuilder;

/**
 * The channel to the TAK terrain service: the Elevation gRPC service (elevation.proto) that the
 * ATAK plugin runs on this device, backed by ATAK's elevation data. It stands in for the remote
 * elevation microservice, so services that take an Elevation client get one on this channel
 * instead of a network one, and work unchanged:
 *
 *   ManagedChannel terrain = TakTerrain.channel(context);
 *   new PropagationService(ElevationGrpc.newBlockingStub(terrain), ...);
 *
 * Nothing connects until the first call. That call starts the terrain service if it isn't
 * running; while ATAK (with the plugin) isn't running, Elevation calls fail with UNAVAILABLE.
 */
final class TakTerrain {
    /** The plugin's package (CIV/MIL builds; other flavours add a suffix) and its service. */
    static final String PLUGIN_PACKAGE = "com.atakmap.android.localsvctemplate.plugin";
    static final String TERRAIN_SERVICE = PLUGIN_PACKAGE + ".terrain.TerrainServiceHost";

    /** Matches the plugin's channels: bulk replies can be several MB. */
    private static final int MAX_MESSAGE_BYTES = 32 * 1024 * 1024;

    private TakTerrain() {
    }

    static ManagedChannel channel(Context context) {
        return BinderChannelBuilder
                .forAddress(AndroidComponentAddress.forRemoteComponent(PLUGIN_PACKAGE, TERRAIN_SERVICE), context)
                // only the real plugin: by package name. For production also pin its signing
                // certificate (SecurityPolicies.hasSignatureSha256Hash).
                .securityPolicy(new AllowPackages(context, PLUGIN_PACKAGE))
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .build();
    }
}
