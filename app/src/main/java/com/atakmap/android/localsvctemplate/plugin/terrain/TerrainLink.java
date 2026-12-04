package com.atakmap.android.localsvctemplate.plugin.terrain;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.ErrnoException;

import com.atakmap.android.localsvctemplate.plugin.GrpcChannels;
import com.example.elevation.TerrainIpc;
import com.example.elevation.TerrainServiceIPC;
import com.example.localservices.ITerrainHost;
import com.example.localservices.ITerrainServiceIPC;

import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Registers the terrain service with the local services app: binds to it and hands it a Binder
 * that runs each call on the terrain service. (Nothing can bind into ATAK's process, so ATAK
 * binds out.) Android restarts the app if it dies and this registers again on reconnect.
 * Requests and replies are an int length then the bytes, in shared memory (replies can be MBs).
 */
public final class TerrainLink implements ServiceConnection {
    private final Context atakContext;
    private final ITerrainServiceIPC.Stub stub;
    // the caller gets its own handle to a reply when it's sent; ours is closed after
    private final ScheduledExecutorService closer = Executors.newSingleThreadScheduledExecutor();

    public TerrainLink(Context atakContext, TerrainServiceIPC terrain) {
        this.atakContext = atakContext;
        this.stub = new ITerrainServiceIPC.Stub() {
            @Override
            public SharedMemory call(String method, SharedMemory request) {
                try {
                    SharedMemory reply = write(TerrainIpc.serve(terrain, method, read(request)));
                    closer.schedule(reply::close, 10, TimeUnit.SECONDS);
                    return reply;
                } catch (ErrnoException e) {
                    throw new IllegalStateException("terrain service: " + e); // carried to the caller
                } finally {
                    request.close();
                }
            }
        };
    }

    public void start() {
        atakContext.bindService(new Intent("com.example.localservices.TERRAIN")
                .setClassName(GrpcChannels.SERVICES_PACKAGE, GrpcChannels.SERVICES_HOST),
                this, Context.BIND_AUTO_CREATE);
    }

    public void stop() {
        atakContext.unbindService(this);
        closer.shutdown();
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        try {
            ITerrainHost.Stub.asInterface(service).registerTerrain(stub);
        } catch (RemoteException ignored) {
            // the app died already: Android restarts it and calls this again
        }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
    }

    /** The binding can't recover (the app was reinstalled): bind afresh. */
    @Override
    public void onBindingDied(ComponentName name) {
        atakContext.unbindService(this);
        start();
    }

    private static byte[] read(SharedMemory mem) throws ErrnoException {
        ByteBuffer b = mem.mapReadOnly();
        try {
            byte[] out = new byte[b.getInt()];
            b.get(out);
            return out;
        } finally {
            SharedMemory.unmap(b);
        }
    }

    private static SharedMemory write(byte[] data) throws ErrnoException {
        SharedMemory mem = SharedMemory.create("terrain-ipc", 4 + data.length);
        ByteBuffer b = mem.mapReadWrite();
        try {
            b.putInt(data.length).put(data);
        } finally {
            SharedMemory.unmap(b);
        }
        return mem;
    }
}
