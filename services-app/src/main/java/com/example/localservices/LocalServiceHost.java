package com.example.localservices;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.example.elevation.TerrainIpc;
import com.example.elevation.proto.ElevationGrpc;
import com.example.propagation.PropagationService;
import com.example.propagation.proto.PropagationGrpc;

import java.io.IOException;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.binder.AndroidComponentAddress;
import io.grpc.binder.BinderServerBuilder;
import io.grpc.binder.IBinderReceiver;
import io.grpc.binder.ServerSecurityPolicy;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;

/**
 * Runs the gRPC services on the device, for the ATAK plugin to call over Binder. Android starts
 * it (and this app's process) when the plugin first connects, and stops it when the plugin's
 * connection closes - normally when ATAK closes.
 *
 * Services that call other services ("child" services) are given clients for them here, the same
 * way the server deployment gives them network clients:
 *  - Elevation: the TAK terrain service, which runs inside ATAK (the plugin). ATAK binds here with
 *    TakTerrain.ACTION_TERRAIN and registers it (TerrainServiceIPC over Binder); this app hosts it
 *    as the Elevation gRPC service on an in-process server, so services get an ordinary
 *    Elevation stub, as on a server;
 *  - a child service that also runs in this app: an in-process channel to it, the same way.
 */
public class LocalServiceHost extends Service {
    private static final String TAG = "LocalServiceHost";

    /** The ATAK builds whose plugins may call in. Add others (e.g. gov flavours) here. */
    private static final String[] ATAK_PACKAGES = { "com.atakmap.app.civ", "com.atakmap.app.mil" };
    private static final String TERRAIN_IN_PROCESS = "tak-terrain";

    private final IBinderReceiver binderReceiver = new IBinderReceiver();
    private Server server;
    private TakTerrain takTerrain;   // ATAK's registration of its terrain service
    private Server terrainServer;    // that, as the Elevation gRPC service, in-process
    private ManagedChannel terrain;  // to it

    @Override
    public void onCreate() {
        super.onCreate();

        AllowPackages atak = new AllowPackages(this, ATAK_PACKAGES);

        // Child-service clients. The terrain service registers when the plugin starts; calls made
        // before then wait a few seconds for it (TakTerrain).
        takTerrain = new TakTerrain(atak);
        try {
            terrainServer = InProcessServerBuilder.forName(TERRAIN_IN_PROCESS)
                    .addService(TerrainIpc.asGrpc(TerrainIpc.client(takTerrain)))
                    .build().start();
        } catch (IOException e) {
            Log.e(TAG, "could not start the in-process terrain server", e);
        }
        terrain = InProcessChannelBuilder.forName(TERRAIN_IN_PROCESS).build();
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
        return TakTerrain.ACTION_TERRAIN.equals(intent.getAction()) ? takTerrain.host : binderReceiver.get();
    }

    @Override
    public void onDestroy() {
        if (server != null)
            server.shutdownNow();
        if (terrain != null)
            terrain.shutdownNow();
        if (terrainServer != null)
            terrainServer.shutdownNow();
        super.onDestroy();
    }
}
