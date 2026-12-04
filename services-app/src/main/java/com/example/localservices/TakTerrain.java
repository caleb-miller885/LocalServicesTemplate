package com.example.localservices;

import android.os.Binder;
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
 * This app's end of the TAK terrain service: the terrain service runs inside ATAK (the plugin),
 * binds here with ACTION_TERRAIN and registers itself through ITerrainHost; calls then go to it
 * over ITerrainServiceIPC. As a {@link TerrainIpc.Transport}, so LocalServiceHost can wrap it:
 *
 *   TerrainServiceIPC terrain = TerrainIpc.client(takTerrain);   // typed calls
 *   TerrainIpc.asGrpc(terrain)                                    // the Elevation gRPC service
 *
 * One registration at a time: a new one (ATAK restarted) replaces the old. While ATAK isn't
 * registered, calls wait up to ATTACH_WAIT_MS for it, then fail with UNAVAILABLE.
 */
final class TakTerrain implements TerrainIpc.Transport {
    private static final String TAG = "TakTerrain";

    /** The action the plugin binds LocalServiceHost with to register its terrain service. */
    static final String ACTION_TERRAIN = "com.example.localservices.TERRAIN";
    static final long ATTACH_WAIT_MS = 5_000;

    private final AllowPackages atak;
    private final Object lock = new Object();
    private ITerrainServiceIPC current; // guarded by lock

    final ITerrainHost.Stub host = new ITerrainHost.Stub() {
        @Override
        public void registerTerrain(ITerrainServiceIPC terrain) {
            // the plugin's code runs in ATAK's process, so the caller is ATAK
            if (!atak.checkAuthorization(Binder.getCallingUid()).isOk())
                throw new SecurityException("only ATAK may provide terrain");
            try {
                terrain.asBinder().linkToDeath(() -> detach(terrain), 0);
            } catch (RemoteException e) {
                return; // already dead
            }
            synchronized (lock) {
                current = terrain;
                lock.notifyAll();
            }
            Log.i(TAG, "ATAK's terrain service registered");
        }
    };

    TakTerrain(AllowPackages atak) {
        this.atak = atak;
    }

    private void detach(ITerrainServiceIPC terrain) {
        synchronized (lock) {
            if (current == terrain)
                current = null;
        }
        Log.i(TAG, "ATAK's terrain service went away");
    }

    @Override
    public byte[] call(String method, byte[] request) throws StatusException {
        ITerrainServiceIPC terrain = await();
        if (terrain == null)
            throw Status.UNAVAILABLE.withDescription("no terrain: ATAK with the plugin is not running")
                    .asException();
        SharedMemory in = Shm.write(request);
        try {
            SharedMemory reply = terrain.call(method, in);
            try {
                return Shm.read(reply);
            } finally {
                reply.close();
            }
        } catch (RemoteException e) { // ATAK's process went away mid-call
            throw Status.UNAVAILABLE.withDescription("ATAK went away").withCause(e).asException();
        } finally {
            in.close();
        }
    }

    private ITerrainServiceIPC await() throws StatusException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ATTACH_WAIT_MS);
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
     * Binder's 1 MB transaction limit. The plugin's TerrainLink has the same two methods.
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
