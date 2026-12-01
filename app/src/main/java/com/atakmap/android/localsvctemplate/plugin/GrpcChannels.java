package com.atakmap.android.localsvctemplate.plugin;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.atakmap.android.localsvctemplate.plugin.localsvc.AllowPackages;
import com.atakmap.android.localsvctemplate.plugin.terrain.TerrainServiceHost;

import java.util.concurrent.Executor;

import io.grpc.ManagedChannel;
import io.grpc.binder.AndroidComponentAddress;
import io.grpc.binder.BinderChannelBuilder;
import io.grpc.okhttp.OkHttpChannelBuilder;

/**
 * A channel is the connection a gRPC stub talks through. Build one of these, then use the same
 * generated stub either way:
 *
 *   ManagedChannel channel = local ? GrpcChannels.local(atakContext)
 *                                  : GrpcChannels.remote("10.0.0.5:9090");
 *   PropagationGrpc.PropagationStub propagation = PropagationGrpc.newStub(channel);
 *
 * Replies (StreamObserver onNext/onError/onCompleted) arrive on the UI thread, so they can update
 * views directly - just don't do heavy work in them.
 * Shut channels down when finished (channel.shutdownNow() in onStop).
 */
public final class GrpcChannels {

    /** The local services app (services-app/) and the service in it that hosts the gRPC server. */
    public static final String SERVICES_PACKAGE = "com.example.localservices";
    public static final String SERVICES_HOST = SERVICES_PACKAGE + ".LocalServiceHost";

    private static final Executor UI_THREAD = new Handler(Looper.getMainLooper())::post;

    /** Largest reply accepted. gRPC's default is 4 MB; image results (Propagation.Coverage) can be more. */
    public static final int MAX_MESSAGE_BYTES = 32 * 1024 * 1024;

    private GrpcChannels() {
    }

    /**
     * The services running on this device, in the local services app. Android starts the app on
     * first use. If it isn't installed, calls made withWaitForReady() wait (until their deadline)
     * and others fail with UNAVAILABLE.
     *
     * @param atakContext ATAK's context (MapView.getMapView().getContext()), not the plugin's: the
     *                    plugin runs in ATAK's process, so the binding is ATAK's.
     */
    public static ManagedChannel local(Context atakContext) {
        return BinderChannelBuilder
                .forAddress(AndroidComponentAddress.forRemoteComponent(SERVICES_PACKAGE, SERVICES_HOST),
                        atakContext)
                // only talk to the real services app. By package name; for production also pin
                // its signing certificate (SecurityPolicies.hasSignatureSha256Hash) - README.md 2.4
                .securityPolicy(new AllowPackages(atakContext, SERVICES_PACKAGE))
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .executor(UI_THREAD)
                .build();
    }

    /**
     * The TAK terrain service (terrain/TerrainServiceHost, this plugin's ":terrain" process): the
     * Elevation service backed by ATAK's data, and the terrain link that feeds it. Starts it on
     * first use.
     *
     * @param pluginContext the plugin's context, for its package name
     * @param atakContext   ATAK's context: the binding is ATAK's (as for local())
     */
    public static ManagedChannel terrain(Context pluginContext, Context atakContext) {
        return BinderChannelBuilder
                .forAddress(AndroidComponentAddress.forRemoteComponent(pluginContext.getPackageName(),
                        TerrainServiceHost.class.getName()), atakContext)
                .securityPolicy(new AllowPackages(atakContext, pluginContext.getPackageName()))
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .executor(UI_THREAD)
                .build();
    }

    /** A remote service over the network, e.g. remote("10.0.0.5:9090"). */
    public static ManagedChannel remote(String hostAndPort) {
        return OkHttpChannelBuilder.forTarget(hostAndPort)
                .usePlaintext() // no TLS - add TLS for anything beyond a lab network
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .executor(UI_THREAD)
                .build();
    }
}
