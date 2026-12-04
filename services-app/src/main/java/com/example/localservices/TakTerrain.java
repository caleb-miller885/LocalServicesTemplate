package com.example.localservices;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.ErrnoException;
import android.util.Log;

import com.example.elevation.TerrainIpc;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

import io.grpc.Status;
import io.grpc.StatusException;

/**
 * This app's connection to the TAK terrain service: an Android service in the ATAK plugin's APK
 * (its ":terrain" process), bound here directly with ACTION_TERRAIN, called over
 * ITerrainServiceIPC. As a {@link TerrainIpc.Transport}, so LocalServiceHost can wrap it:
 *
 *   TerrainServiceIPC terrain = TerrainIpc.client(takTerrain);   // typed calls
 *   TerrainIpc.asGrpc(terrain)                                    // the Elevation gRPC service
 *
 * Calls made while it isn't bound yet wait up to CONNECT_WAIT_MS, then fail with UNAVAILABLE.
 * Android restarts the terrain service if it dies, and this reconnects.
 */
final class TakTerrain implements TerrainIpc.Transport, ServiceConnection {
    private static final String TAG = "TakTerrain";

    static final String PLUGIN_PACKAGE = "com.atakmap.android.localsvctemplate.plugin";
    static final String TERRAIN_SERVICE = PLUGIN_PACKAGE + ".terrain.TerrainService";
    /** The plugin's TerrainService answers this action with ITerrainServiceIPC. */
    static final String ACTION_TERRAIN = "com.example.localservices.TERRAIN";
    static final long CONNECT_WAIT_MS = 5_000;

    private final Context context;
    private final Object lock = new Object();
    private ITerrainServiceIPC current; // guarded by lock

    TakTerrain(Context context) {
        this.context = context;
    }

    void start() {
        Intent i = new Intent(ACTION_TERRAIN).setClassName(PLUGIN_PACKAGE, TERRAIN_SERVICE);
        if (!context.bindService(i, this, Context.BIND_AUTO_CREATE))
            Log.w(TAG, "no terrain service: is the ATAK plugin installed?");
    }

    void stop() {
        context.unbindService(this);
        set(null);
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        set(ITerrainServiceIPC.Stub.asInterface(service));
        Log.i(TAG, "terrain service connected");
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        set(null);
    }

    /** The binding can't recover (the plugin was reinstalled): bind afresh. */
    @Override
    public void onBindingDied(ComponentName name) {
        stop();
        start();
    }

    private void set(ITerrainServiceIPC terrain) {
        synchronized (lock) {
            current = terrain;
            lock.notifyAll();
        }
    }

    @Override
    public byte[] call(String method, byte[] request) throws StatusException {
        ITerrainServiceIPC terrain = await();
        if (terrain == null)
            throw Status.UNAVAILABLE.withDescription("no terrain: the ATAK plugin's terrain service isn't bound")
                    .asException();
        SharedMemory in = Shm.write(request);
        try {
            SharedMemory reply = terrain.call(method, in);
            try {
                return Shm.read(reply);
            } finally {
                reply.close();
            }
        } catch (RemoteException e) { // the terrain service's process went away mid-call
            throw Status.UNAVAILABLE.withDescription("the terrain service went away").withCause(e).asException();
        } finally {
            in.close();
        }
    }

    private ITerrainServiceIPC await() throws StatusException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_WAIT_MS);
        synchronized (lock) {
            try {
                long left;
                while (current == null
                        && (left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())) > 0)
                    lock.wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw Status.CANCELLED.withDescription("interrupted").asException();
            }
            return current;
        }
    }

    /**
     * Bytes in shared memory, as an int length then the bytes: replies can be several MB, past
     * Binder's 1 MB transaction limit. The plugin's TerrainService has the same two methods.
     */
    static final class Shm {
        private Shm() {
        }

        static SharedMemory write(byte[] data) throws StatusException {
            try {
                SharedMemory mem = SharedMemory.create("terrain-ipc", 4 + data.length);
                ByteBuffer b = mem.mapReadWrite();
                try {
                    b.putInt(data.length).put(data);
                } finally {
                    SharedMemory.unmap(b);
                }
                return mem;
            } catch (ErrnoException e) {
                throw Status.RESOURCE_EXHAUSTED.withDescription("no shared memory: " + e).asException();
            }
        }

        static byte[] read(SharedMemory mem) throws StatusException {
            try {
                ByteBuffer b = mem.mapReadOnly();
                try {
                    int n = b.getInt();
                    if (n < 0 || n > b.remaining())
                        throw Status.INTERNAL.withDescription("bad terrain reply length " + n).asException();
                    byte[] out = new byte[n];
                    b.get(out);
                    return out;
                } finally {
                    SharedMemory.unmap(b);
                }
            } catch (ErrnoException e) {
                throw Status.INTERNAL.withDescription("couldn't read the terrain reply: " + e).asException();
            }
        }
    }
}
