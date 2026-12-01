package com.atakmap.android.localsvctemplate.plugin.terrain;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.ErrnoException;
import android.util.Log;

import com.atakmap.android.localsvctemplate.plugin.BuildConfig;
import com.atakmap.android.localsvctemplate.plugin.GrpcChannels;
import com.atakmap.android.localsvctemplate.plugin.localsvc.AllowPackages;
import com.example.elevation.proto.ElevationGrpc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.binder.AndroidComponentAddress;
import io.grpc.binder.BinderServerBuilder;
import io.grpc.binder.IBinderReceiver;
import io.grpc.binder.ServerSecurityPolicy;

/**
 * Hosts the TAK terrain service (TerrainService: the Elevation spec, elevation.proto) on this
 * device, backed by ATAK's elevation data. It stands in for the remote elevation microservice, so
 * the services that use one (propagation and the rest, in the local services app) call this with
 * the same stubs.
 *
 * Declared in AndroidManifest.xml with android:process=":terrain", like the equipment manager:
 * its own process, so a crash here takes down neither ATAK nor the plugin, and Android starts it
 * again on the next bind. Two kinds of binding, told apart by the intent's action:
 *  - gRPC (the services app, and the plugin's own calls): the Elevation spec. Everything outside
 *    the plugin talks gRPC;
 *  - AIDL, ACTION_PROVIDER (ATAK's process, TakElevationProvider): ITerrainHost, through which
 *    ATAK registers itself as the source of heights. Inside the plugin, it's AIDL.
 *
 * This process has NO ATAK classes: ElevationManager is only reachable from ATAK's process, which
 * is why ATAK registers a provider for the cache to call. Never use com.atakmap.* here other than
 * this plugin's own packages.
 */
public class TerrainServiceHost extends Service {
    private static final String TAG = "TerrainServiceHost";

    /** The action ATAK's process binds with to register its elevation provider (AIDL). */
    public static final String ACTION_PROVIDER = "com.atakmap.android.localsvctemplate.terrain.PROVIDER";

    private final IBinderReceiver binderReceiver = new IBinderReceiver();
    private final ProviderLink link = new ProviderLink();
    private Server server;
    private AllowPackages atak;

    private final ITerrainHost.Stub host = new ITerrainHost.Stub() {
        @Override
        public void registerProvider(ITakElevationProvider provider) {
            // ATAK only (the plugin's code runs in ATAK's process, so ATAK is who calls)
            if (!atak.checkAuthorization(Binder.getCallingUid()).isOk())
                throw new SecurityException("only ATAK may provide terrain");
            ProviderLink.TileFiller filler = grid -> fill(provider, grid);
            try {
                provider.asBinder().linkToDeath(() -> {
                    Log.i(TAG, "ATAK's elevation provider went away");
                    link.detach(filler);
                }, 0);
            } catch (RemoteException e) {
                return; // already dead
            }
            link.attach(filler);
            Log.i(TAG, "ATAK's elevation provider registered");
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        atak = new AllowPackages(this, BuildConfig.ATAK_PACKAGE_NAME);
        // Elevation: the plugin (as ATAK) and the local services app.
        AllowPackages elevationCallers = new AllowPackages(this,
                BuildConfig.ATAK_PACKAGE_NAME, GrpcChannels.SERVICES_PACKAGE);

        server = BinderServerBuilder
                .forAddress(AndroidComponentAddress.forContext(this), binderReceiver)
                .securityPolicy(ServerSecurityPolicy.newBuilder()
                        .servicePolicy(ElevationGrpc.SERVICE_NAME, elevationCallers)
                        .build())
                .addService(new TerrainService(link))
                // bulk requests can be a few MB (BulkElevation: 100,000 points)
                .maxInboundMessageSize(16 * 1024 * 1024)
                // Keep gRPC's default executor, which grows with demand: many worker threads from
                // the services can be waiting on a tile fill at once.
                .build();
        try {
            server.start();
            Log.i(TAG, "terrain service started");
        } catch (IOException e) {
            Log.e(TAG, "could not start the terrain service", e);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return ACTION_PROVIDER.equals(intent.getAction()) ? host : binderReceiver.get();
    }

    @Override
    public void onDestroy() {
        if (server != null)
            server.shutdownNow();
        super.onDestroy();
    }

    /**
     * One tile from ATAK: an AIDL call into ATAK's process, which returns the heights in shared
     * memory; read them out into an array and let the memory go.
     */
    private static float[] fill(ITakElevationProvider provider, Grid g) throws StatusException {
        SharedMemory mem;
        try {
            mem = provider.fillTile(g.kind, g.north, g.south, g.east, g.west, g.rows, g.cols);
        } catch (RemoteException e) { // ATAK's process went away mid-call
            throw Status.UNAVAILABLE.withDescription("ATAK went away").withCause(e).asException();
        } catch (IllegalStateException e) { // ATAK couldn't produce it (thrown across from there)
            throw Status.INTERNAL.withDescription("terrain lookup failed in ATAK: " + e.getMessage())
                    .asException();
        }
        try {
            ByteBuffer b = mem.mapReadOnly();
            try {
                FloatBuffer f = b.order(ByteOrder.nativeOrder()).asFloatBuffer();
                if (f.remaining() < g.rows * g.cols)
                    throw Status.INTERNAL.withDescription("ATAK sent " + f.remaining()
                            + " heights, expected " + g.rows * g.cols).asException();
                float[] v = new float[g.rows * g.cols];
                f.get(v);
                return v;
            } finally {
                SharedMemory.unmap(b);
            }
        } catch (ErrnoException e) {
            throw Status.INTERNAL.withDescription("couldn't read ATAK's heights").withCause(e).asException();
        } finally {
            mem.close();
        }
    }
}
