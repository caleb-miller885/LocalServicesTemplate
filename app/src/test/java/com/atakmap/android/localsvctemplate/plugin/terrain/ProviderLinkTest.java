package com.atakmap.android.localsvctemplate.plugin.terrain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.example.elevation.proto.BulkElevationRequest;
import com.example.elevation.proto.ElevationGrpc;
import com.example.elevation.proto.LatLon;
import com.example.elevation.proto.LosRequest;
import com.example.elevation.proto.LosResponse;
import com.example.elevation.proto.StatsRequest;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleBinaryOperator;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;

/**
 * The link from the terrain service to ATAK's provider, on the PC: fake providers register and go
 * away (on the device: AIDL registerProvider and the death of ATAK's process), and the Elevation
 * service answers through them over real (in-memory) gRPC.
 */
public class ProviderLinkTest {

    private Server server;
    private ManagedChannel channel;
    private ProviderLink link;
    private ElevationGrpc.ElevationBlockingStub elevation;

    @Before
    public void setUp() throws Exception {
        start(300); // short wait for a provider, so the UNAVAILABLE cases are quick
    }

    private void start(long attachWaitMs) throws Exception {
        String name = InProcessServerBuilder.generateName();
        link = new ProviderLink(attachWaitMs);
        server = InProcessServerBuilder.forName(name).addService(new TerrainService(link)).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        elevation = ElevationGrpc.newBlockingStub(channel);
    }

    @After
    public void tearDown() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    private static LatLon at(double lat, double lon) {
        return LatLon.newBuilder().setLat(lat).setLon(lon).build();
    }

    private static LosRequest los() {
        return LosRequest.newBuilder().setFrom(at(0, 0)).setTo(at(0, 0.1))
                .setFromHeightM(10).setToHeightM(10).build();
    }

    /** A provider answering like ATAK would, from a ground function (geoid 20 m). */
    private static ProviderLink.TileFiller provider(DoubleBinaryOperator ground) {
        return grid -> FakeAtak.fill(grid, ground, (lat, lon) -> 20);
    }

    private static void assertStatus(Status.Code code, Runnable call) {
        try {
            call.run();
            fail("expected " + code);
        } catch (StatusRuntimeException e) {
            assertEquals(e.getStatus().toString(), code, e.getStatus().getCode());
        }
    }

    @Test
    public void noProviderIsUnavailable() {
        assertStatus(Status.Code.UNAVAILABLE, () -> elevation.getLineOfSight(los()));
        assertFalse(elevation.getStats(StatsRequest.getDefaultInstance()).getProviderAttached());
    }

    @Test
    public void lineOfSightThroughTheProvider() {
        link.attach(provider((lat, lon) -> lon >= 0.04 && lon <= 0.06 ? 150 : 100));
        LosResponse r = elevation.getLineOfSight(los());
        assertEquals(LosResponse.Result.BLOCKED, r.getResult());
        assertEquals(4_448, r.getIntersectionDistanceM(), 35);
        assertTrue(elevation.getStats(StatsRequest.getDefaultInstance()).getProviderAttached());
    }

    @Test
    public void providerGoingAwayMakesItUnavailableAgain() {
        ProviderLink.TileFiller first = provider((lat, lon) -> 100);
        link.attach(first);
        assertEquals(LosResponse.Result.VISIBLE, elevation.getLineOfSight(los()).getResult());

        link.detach(first); // ATAK's process died
        assertFalse(link.attached());
        LosRequest elsewhere = los().toBuilder().setFrom(at(10, 10)).setTo(at(10, 10.1)).build(); // not cached
        assertStatus(Status.Code.UNAVAILABLE, () -> elevation.getLineOfSight(elsewhere));

        link.attach(provider((lat, lon) -> 100)); // ATAK back: registers again
        assertEquals(LosResponse.Result.VISIBLE, elevation.getLineOfSight(elsewhere).getResult());
        assertEquals(2, elevation.getStats(StatsRequest.getDefaultInstance()).getProviderAttachCount());
    }

    @Test
    public void newerProviderReplacesOlder() {
        ProviderLink.TileFiller old = provider((lat, lon) -> 999);
        link.attach(old);
        link.attach(provider((lat, lon) -> 100));
        link.detach(old); // the old one dying later doesn't remove the new one
        assertTrue(link.attached());
        assertEquals(100, elevation.bulkElevation(BulkElevationRequest.newBuilder()
                .addPoints(at(1, 1)).build()).getResponses(0).getHaeM(), 0.01);
    }

    @Test
    public void callJustBeforeRegistrationWaitsForIt() throws Exception {
        tearDown();
        start(5_000);
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            link.attach(provider((lat, lon) -> 100));
        }).start();
        assertEquals(LosResponse.Result.VISIBLE, elevation.getLineOfSight(los()).getResult());
    }

    @Test
    public void atakFailingIsInternal() {
        link.attach(grid -> {
            throw new IllegalStateException("no elevation sources");
        });
        assertStatus(Status.Code.INTERNAL, () -> elevation.getLineOfSight(los()));
    }

    @Test
    public void wrongSizedTileIsInternalAndNotCached() {
        link.attach(grid -> new float[1]);
        assertStatus(Status.Code.INTERNAL, () -> elevation.getLineOfSight(los()));
        link.attach(provider((lat, lon) -> 100)); // a good provider fixes it
        assertEquals(LosResponse.Result.VISIBLE, elevation.getLineOfSight(los()).getResult());
    }

    @Test
    public void atMostTwoFillsAtOnce() throws Exception {
        AtomicInteger running = new AtomicInteger(), most = new AtomicInteger();
        link.attach(grid -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(100);
            running.decrementAndGet();
            return FakeAtak.fill(grid, (lat, lon) -> 100, (lat, lon) -> 20);
        });
        // 6 points in 6 different tiles, asked for at once
        BulkElevationRequest.Builder b = BulkElevationRequest.newBuilder();
        for (int i = 0; i < 6; i++)
            b.addPoints(at(0.01, i * 0.5));
        elevation.bulkElevation(b.build());
        assertEquals(ProviderLink.FILLS_AT_ONCE, most.get());
    }
}
