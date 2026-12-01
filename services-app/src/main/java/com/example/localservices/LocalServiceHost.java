package com.example.localservices;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.example.elevation.proto.ElevationGrpc;
import com.example.propagation.PropagationService;
import com.example.propagation.proto.PropagationGrpc;

import java.io.IOException;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.binder.AndroidComponentAddress;
import io.grpc.binder.BinderServerBuilder;
import io.grpc.binder.IBinderReceiver;
import io.grpc.binder.SecurityPolicy;
import io.grpc.binder.ServerSecurityPolicy;

/**
 * Runs the gRPC services on the device, for the ATAK plugin to call over Binder. Android starts
 * it (and this app's process) when the plugin first connects, and stops it when the plugin's
 * connection closes - normally when ATAK closes.
 *
 * Services that call other services ("child" services) are given clients for them here, the same
 * way the server deployment gives them network clients:
 *  - Elevation: the TAK terrain service in the ATAK plugin (TakTerrain), over Binder;
 *  - a child service that also runs in this app: an in-process channel
 *    (io.grpc:grpc-inprocess, InProcessChannelBuilder) to it.
 */
public class LocalServiceHost extends Service {
    private static final String TAG = "LocalServiceHost";

    /** The ATAK builds whose plugins may call in. Add others (e.g. gov flavours) here. */
    private static final String[] ATAK_PACKAGES = { "com.atakmap.app.civ", "com.atakmap.app.mil" };

    private final IBinderReceiver binderReceiver = new IBinderReceiver();
    private Server server;
    private ManagedChannel terrain; // to the plugin's TAK terrain service

    @Override
    public void onCreate() {
        super.onCreate();

        SecurityPolicy atak = new AllowPackages(this, ATAK_PACKAGES);

        // Child-service clients. Nothing connects until a service makes its first call.
        terrain = TakTerrain.channel(this);
        // Propagation gets its terrain from the TAK terrain service: the same constructor a
        // server deployment calls with a network Elevation client.
        PropagationService propagation = new PropagationService(ElevationGrpc.newBlockingStub(terrain));

        server = BinderServerBuilder
                .forAddress(AndroidComponentAddress.forContext(this), binderReceiver)
                .securityPolicy(ServerSecurityPolicy.newBuilder() // one line per service
                        .servicePolicy(PropagationGrpc.SERVICE_NAME, atak)
                        .build())
                .addService(propagation) // one line per service
                .build();
        try {
            server.start();
            Log.i(TAG, "local gRPC services started");
        } catch (IOException e) {
            Log.e(TAG, "could not start local gRPC services", e);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binderReceiver.get();
    }

    @Override
    public void onDestroy() {
        if (server != null)
            server.shutdownNow();
        if (terrain != null)
            terrain.shutdownNow();
        super.onDestroy();
    }
}
