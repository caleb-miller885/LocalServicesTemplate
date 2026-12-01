package com.atakmap.android.localsvctemplate.plugin.terrain;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.grpc.Status;
import io.grpc.StatusException;

/**
 * The terrain service's end of the link to ATAK: holds the provider ATAK registered (over AIDL,
 * see TerrainServiceHost) and hands its tile fills to the cache as a {@link TerrainSource}.
 * Plain Java, so it's tested on the PC with fake fillers.
 *
 * One provider at a time: a new registration (ATAK restarted) replaces the old one. At most
 * FILLS_AT_ONCE fills run together, however many worker threads are waiting on tiles.
 */
public final class ProviderLink implements TerrainSource {

    /** Fills one grid. On the device: an AIDL call into ATAK's process. */
    public interface TileFiller {
        float[] fill(Grid grid) throws Exception;
    }

    /** How long a fill waits for ATAK to register before failing with UNAVAILABLE. */
    public static final long DEFAULT_ATTACH_WAIT_MS = 5_000;
    static final int FILLS_AT_ONCE = 2;

    private final Object lock = new Object();
    private final AtomicLong attaches = new AtomicLong();
    private final long attachWaitMs;
    private final ExecutorService fills = Executors.newFixedThreadPool(FILLS_AT_ONCE, r -> {
        Thread t = new Thread(r, "terrain-fill");
        t.setDaemon(true);
        return t;
    });
    private TileFiller current; // guarded by lock

    public ProviderLink() {
        this(DEFAULT_ATTACH_WAIT_MS);
    }

    /**
     * @param attachWaitMs a fill that finds no provider waits this long for one: the first call
     *                     after the terrain service starts can arrive before ATAK registers.
     */
    public ProviderLink(long attachWaitMs) {
        this.attachWaitMs = attachWaitMs;
    }

    /** ATAK registered (or registered again): use this filler from now on. */
    public void attach(TileFiller filler) {
        synchronized (lock) {
            current = filler;
            lock.notifyAll();
        }
        attaches.incrementAndGet();
    }

    /** That filler's provider went away (its process died). No-op if it was already replaced. */
    public void detach(TileFiller filler) {
        synchronized (lock) {
            if (current == filler)
                current = null;
        }
    }

    @Override
    public boolean attached() {
        synchronized (lock) {
            return current != null;
        }
    }

    @Override
    public long attachCount() {
        return attaches.get();
    }

    @Override
    public CompletableFuture<float[]> grid(Grid grid) throws StatusException {
        TileFiller filler = awaitProvider();
        if (filler == null)
            throw Status.UNAVAILABLE
                    .withDescription("no terrain: ATAK with the plugin is not running")
                    .asException();
        CompletableFuture<float[]> out = new CompletableFuture<>();
        fills.execute(() -> {
            try {
                float[] v = filler.fill(grid);
                if (v.length != grid.rows * grid.cols)
                    throw Status.INTERNAL.withDescription("ATAK sent " + v.length + " heights, expected "
                            + grid.rows * grid.cols).asException();
                out.complete(v);
            } catch (StatusException e) {
                out.completeExceptionally(e);
            } catch (Throwable t) {
                out.completeExceptionally(Status.INTERNAL
                        .withDescription("terrain lookup failed in ATAK: " + t.getMessage()).asException());
            }
        });
        return out;
    }

    private TileFiller awaitProvider() throws StatusException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(attachWaitMs);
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
}
