package com.atakmap.android.localsvctemplate.plugin.terrain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.example.elevation.TerrainIpc;
import com.example.elevation.proto.BulkElevationRequest;
import com.example.elevation.proto.BulkElevationResponse;
import com.example.elevation.proto.BulkGeoidRequest;
import com.example.elevation.proto.BulkLosRequest;
import com.example.elevation.proto.BulkLosResponse;
import com.example.elevation.proto.BulkProfileRequest;
import com.example.elevation.proto.ElevationGrpc;
import com.example.elevation.proto.GeoidRequest;
import com.example.elevation.proto.LatLon;
import com.example.elevation.proto.LosRequest;
import com.example.elevation.proto.LosResponse;
import com.example.elevation.proto.ProfilePoint;
import com.example.elevation.proto.ProfileRequest;
import com.example.elevation.proto.ProfileResponse;

import org.junit.After;
import org.junit.Test;

import java.util.Iterator;
import java.util.function.DoubleBinaryOperator;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;

/**
 * The terrain service as the local services app sees it: an Elevation stub, on an in-memory gRPC
 * server hosting TerrainIpc.asGrpc(TerrainIpc.client(...)) - as LocalServiceHost does - whose
 * transport hands the bytes straight to TerrainIpc.serve(terrainService) - as TerrainLink does,
 * minus Binder. A fake ATAK behind it.
 */
public class TerrainServiceTest {

    private Server server;
    private ManagedChannel channel;
    private FakeAtak atak;
    private TerrainService service;
    private ElevationGrpc.ElevationBlockingStub elevation;

    private void start(DoubleBinaryOperator ground) throws Exception {
        start(new FakeAtak(ground), TileCache.DEFAULT_MAX_BYTES);
    }

    private void start(FakeAtak fake, long cacheBytes) throws Exception {
        start(fake, true, cacheBytes);
    }

    private void start(FakeAtak fake, boolean tileCache, long cacheBytes) throws Exception {
        atak = fake;
        service = new TerrainService(atak, tileCache, cacheBytes);
        TerrainIpc.Transport binder = (method, request) -> TerrainIpc.serve(service, method, request);
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .addService(TerrainIpc.asGrpc(TerrainIpc.client(binder))).build().start();
        channel = InProcessChannelBuilder.forName(name).maxInboundMessageSize(32 << 20).build();
        elevation = ElevationGrpc.newBlockingStub(channel);
    }

    @After
    public void tearDown() {
        if (channel != null)
            channel.shutdownNow();
        if (server != null)
            server.shutdownNow();
    }

    private static LatLon at(double lat, double lon) {
        return LatLon.newBuilder().setLat(lat).setLon(lon).build();
    }

    private static ProfileRequest path(int maxPoints, LatLon... waypoints) {
        ProfileRequest.Builder r = ProfileRequest.newBuilder().setMaxPoints(maxPoints);
        for (LatLon w : waypoints)
            r.addWaypoints(w);
        return r.build();
    }

    private static void assertStatus(Status.Code code, Runnable call) {
        try {
            call.run();
            fail("expected " + code);
        } catch (StatusRuntimeException e) {
            assertEquals(e.getStatus().toString(), code, e.getStatus().getCode());
        }
    }

    // A plane rising 1 m per 0.001 deg of latitude: bilinear sampling reproduces it exactly.
    private static final DoubleBinaryOperator SLOPE = (lat, lon) -> 100 + 1000 * lat;
    private static final DoubleBinaryOperator FLAT = (lat, lon) -> 100;

    // ---- GetProfile ---------------------------------------------------------------------------

    @Test
    public void profileMaxPointsZeroReturnsWaypointsUnchanged() throws Exception {
        start(SLOPE);
        ProfileResponse r = elevation.getProfile(path(0, at(0, 0), at(0.01, 0), at(0.01, 0.01)));
        assertEquals(3, r.getPointsCount());
        assertEquals(0.01, r.getPoints(1).getLat(), 0);
        assertEquals(0.01, r.getPoints(2).getLon(), 0);
        assertEquals(0, r.getPoints(0).getDistanceM(), 0);
        assertEquals(1112, r.getPoints(1).getDistanceM(), 1);
        assertEquals(2224, r.getPoints(2).getDistanceM(), 1);
        assertEquals(r.getLengthM(), r.getPoints(2).getDistanceM(), 1e-9);
        assertEquals(110, r.getPoints(1).getHaeM(), 0.01);
        assertEquals(90, r.getPoints(1).getMslM(), 0.01); // geoid 20
        assertTrue(r.getPoints(1).getHasData());
    }

    @Test
    public void profileMaxPointsOneIsMidpointByLength() throws Exception {
        start(SLOPE);
        // an L: 0.02 deg north, then 0.01 deg east; half the length is 3/4 of the way up the first leg
        ProfileResponse r = elevation.getProfile(path(1, at(0, 0), at(0.02, 0), at(0.02, 0.01)));
        assertEquals(1, r.getPointsCount());
        assertEquals(0.015, r.getPoints(0).getLat(), 1e-6);
        assertEquals(0, r.getPoints(0).getLon(), 1e-9);
        assertEquals(r.getLengthM() / 2, r.getPoints(0).getDistanceM(), 1e-6);
    }

    @Test
    public void profileResamplesToExactlyMaxPointsEvenlySpaced() throws Exception {
        start(SLOPE);
        ProfileResponse r = elevation.getProfile(path(11, at(0, 0), at(0.02, 0), at(0.02, 0.01)));
        assertEquals(11, r.getPointsCount());
        ProfilePoint first = r.getPoints(0), last = r.getPoints(10);
        assertEquals(0, first.getLat(), 0);
        assertEquals(0, first.getLon(), 0);
        assertEquals(0.02, last.getLat(), 0);
        assertEquals(0.01, last.getLon(), 0);
        for (int i = 0; i < 11; i++)
            assertEquals(r.getLengthM() * i / 10, r.getPoints(i).getDistanceM(), 1e-6);
        // legs: 2224 m north, then 1112 m east. 60% (2002 m) is still on the first leg;
        // 90% (3002 m) is 778 m along the second
        assertEquals(0, r.getPoints(6).getLon(), 1e-9);
        assertEquals(0.018, r.getPoints(6).getLat(), 1e-4);
        assertEquals(0.02, r.getPoints(9).getLat(), 1e-6);
        assertEquals(0.007, r.getPoints(9).getLon(), 1e-4);
    }

    @Test
    public void profileSingleWaypoint() throws Exception {
        start(SLOPE);
        ProfileResponse r = elevation.getProfile(path(5, at(0.01, 0.01)));
        assertEquals(5, r.getPointsCount());
        assertEquals(0, r.getLengthM(), 0);
        assertEquals(110, r.getPoints(4).getHaeM(), 0.01);
    }

    @Test
    public void profileNoData() throws Exception {
        start((lat, lon) -> lon > 0.005 ? Double.NaN : 100);
        ProfileResponse r = elevation.getProfile(path(0, at(0, 0), at(0, 0.01)));
        assertTrue(r.getPoints(0).getHasData());
        assertFalse(r.getPoints(1).getHasData());
        assertTrue(Double.isNaN(r.getPoints(1).getHaeM()));
        assertTrue(Double.isNaN(r.getPoints(1).getMslM()));
        assertEquals(1, r.getNoDataCount());
    }

    @Test
    public void profileAcrossTheAntimeridian() throws Exception {
        start((lat, lon) -> lon > 0 ? 50 : 70);
        ProfileResponse r = elevation.getProfile(path(3, at(0, 179.99), at(0, -179.99)));
        assertEquals(2224, r.getLengthM(), 1);
        assertEquals(50, r.getPoints(0).getHaeM(), 0.01);
        assertEquals(70, r.getPoints(2).getHaeM(), 0.01);
        assertEquals(180, Math.abs(r.getPoints(1).getLon()), 1e-6);
    }

    @Test
    public void invalidProfiles() throws Exception {
        start(FLAT);
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> elevation.getProfile(path(0)));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> elevation.getProfile(path(-1, at(0, 0))));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> elevation.getProfile(path(0, at(91, 0))));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> elevation.getProfile(path(0, at(0, Double.NaN))));
    }

    // ---- BulkProfile --------------------------------------------------------------------------

    @Test
    public void bulkProfileStreamsOnePerRequestInOrder() throws Exception {
        start(SLOPE);
        BulkProfileRequest.Builder b = BulkProfileRequest.newBuilder();
        for (int n = 2; n <= 6; n++)
            b.addRequests(path(n, at(0, 0), at(0.01, 0)));
        Iterator<ProfileResponse> it = elevation.bulkProfile(b.build());
        for (int n = 2; n <= 6; n++)
            assertEquals(n, it.next().getPointsCount());
        assertFalse(it.hasNext());
    }

    @Test
    public void bulkProfileAbortsBeforeSendingAnythingIfOneIsInvalid() throws Exception {
        start(SLOPE);
        BulkProfileRequest r = BulkProfileRequest.newBuilder()
                .addRequests(path(2, at(0, 0), at(0.01, 0)))
                .addRequests(path(2, at(0, 0), at(0.01, 0)))
                .addRequests(path(2, at(0, 0), at(100, 0)))
                .build();
        Iterator<ProfileResponse> it = elevation.bulkProfile(r);
        try {
            it.hasNext(); // the first thing the stream delivers is the error
            fail();
        } catch (StatusRuntimeException e) {
            assertEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode());
            assertTrue(e.getStatus().getDescription(), e.getStatus().getDescription().startsWith("requests[2].waypoints[1]"));
        }
        assertEquals("nothing fetched for an invalid call", 0, atak.calls());
    }

    // ---- GetLineOfSight / BulkLineOfSight -----------------------------------------------------

    /** ~11 km east-west near the equator, 10 m masts (2 m ones would be below each other's horizon). */
    private static LosRequest los() {
        return LosRequest.newBuilder().setFrom(at(0, 0)).setTo(at(0, 0.1))
                .setFromHeightM(10).setToHeightM(10).build();
    }

    @Test
    public void losFlatGroundIsVisible() throws Exception {
        start(FLAT);
        LosResponse r = elevation.getLineOfSight(los());
        assertEquals(LosResponse.Result.VISIBLE, r.getResult());
        assertEquals(11_119, r.getDistanceM(), 5);
        assertEquals(110, r.getFromHaeM(), 0.01);
        assertEquals(110, r.getToHaeM(), 0.01);
        assertTrue(r.getSamples() > 300); // ~30 m spacing
        // lowest clearance mid-path: 10 m minus the earth's bulge (~2.4 m at 5.5 km, k = 1)
        assertEquals(10 - 5559.0 * 5559 / (2 * Geo.EARTH_RADIUS_M), r.getMinClearanceM(), 0.05);
        assertEquals(5559, r.getMinClearanceDistanceM(), 40);
    }

    @Test
    public void losRidgeBlocksAtItsFoot() throws Exception {
        start((lat, lon) -> lon >= 0.04 && lon <= 0.06 ? 150 : 100);
        LosResponse r = elevation.getLineOfSight(los());
        assertEquals(LosResponse.Result.BLOCKED, r.getResult());
        assertEquals(4_448, r.getIntersectionDistanceM(), 35); // within one sample of the ridge
        assertEquals(0.04, r.getIntersection().getLon(), 0.0003);
        assertTrue(r.getMinClearanceM() < -40);
    }

    @Test
    public void losCurvatureAndKFactor() throws Exception {
        start((lat, lon) -> 0);
        // 30 km over flat ground: the bulge mid-path is ~17.7 m (k = 1), ~13.2 m (k = 4/3)
        LosRequest base = los().toBuilder().setTo(at(0, 0.27)).build();
        assertEquals(LosResponse.Result.BLOCKED,
                elevation.getLineOfSight(base.toBuilder().setFromHeightM(15).setToHeightM(15).build()).getResult());
        assertEquals(LosResponse.Result.VISIBLE, elevation.getLineOfSight(base.toBuilder()
                .setFromHeightM(15).setToHeightM(15).setKFactor(4.0 / 3).build()).getResult());
    }

    @Test
    public void losHeightReferences() throws Exception {
        start(new FakeAtak((lat, lon) -> lon >= 0.04 && lon <= 0.06 ? 150 : 100, (lat, lon) -> 30),
                TileCache.DEFAULT_MAX_BYTES);
        LosRequest high = los().toBuilder().setFromHeightM(200).setToHeightM(200).build();
        // 200 m HAE clears the 150 m ridge; 200 m MSL is 230 m HAE; 200 m AGL is 300 m HAE
        LosResponse hae = elevation.getLineOfSight(high.toBuilder()
                .setHeightReference(LosRequest.HeightReference.HAE).build());
        assertEquals(LosResponse.Result.VISIBLE, hae.getResult());
        assertEquals(200, hae.getFromHaeM(), 0);
        assertEquals(230, elevation.getLineOfSight(high.toBuilder()
                .setHeightReference(LosRequest.HeightReference.MSL).build()).getFromHaeM(), 0.01);
        assertEquals(300, elevation.getLineOfSight(high).getFromHaeM(), 0.01);
        // 120 m HAE doesn't
        assertEquals(LosResponse.Result.BLOCKED, elevation.getLineOfSight(high.toBuilder()
                .setFromHeightM(120).setToHeightM(120)
                .setHeightReference(LosRequest.HeightReference.HAE).build()).getResult());
    }

    @Test
    public void losNoDataAtAnEnd() throws Exception {
        start((lat, lon) -> lon > 0.09 ? Double.NaN : 100);
        LosResponse r = elevation.getLineOfSight(los());
        assertEquals(LosResponse.Result.NO_DATA, r.getResult());
        assertTrue(Double.isNaN(r.getMinClearanceM()));
        // with HAE heights the ends don't need data; the empty samples are counted, not blocking
        LosResponse hae = elevation.getLineOfSight(los().toBuilder().setFromHeightM(110).setToHeightM(110)
                .setHeightReference(LosRequest.HeightReference.HAE).build());
        assertEquals(LosResponse.Result.VISIBLE, hae.getResult());
        assertTrue(hae.getNoDataCount() > 0);
    }

    @Test
    public void bulkLosInOrderAndAbortsIfOneIsInvalid() throws Exception {
        start((lat, lon) -> lon >= 0.04 && lon <= 0.06 ? 150 : 100);
        BulkLosResponse r = elevation.bulkLineOfSight(BulkLosRequest.newBuilder()
                .addRequests(los())
                .addRequests(los().toBuilder().setTo(at(0, 0.03)))
                .build());
        assertEquals(LosResponse.Result.BLOCKED, r.getResponses(0).getResult());
        assertEquals(LosResponse.Result.VISIBLE, r.getResponses(1).getResult());

        assertStatus(Status.Code.INVALID_ARGUMENT, () -> elevation.bulkLineOfSight(BulkLosRequest.newBuilder()
                .addRequests(los())
                .addRequests(los().toBuilder().setKFactor(-1))
                .build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> elevation.bulkLineOfSight(BulkLosRequest.newBuilder()
                .addRequests(los().toBuilder().clearTo())
                .build()));
    }

    // ---- BulkElevation ------------------------------------------------------------------------

    @Test
    public void bulkElevationInOrder() throws Exception {
        start(SLOPE);
        BulkElevationResponse r = elevation.bulkElevation(BulkElevationRequest.newBuilder()
                .addPoints(at(0.02, 0)).addPoints(at(0.01, 5)).addPoints(at(-0.01, -5)).build());
        assertEquals(3, r.getResponsesCount());
        assertEquals(120, r.getResponses(0).getHaeM(), 0.01);
        assertEquals(110, r.getResponses(1).getHaeM(), 0.01);
        assertEquals(90, r.getResponses(2).getHaeM(), 0.01);
        assertEquals(70, r.getResponses(2).getMslM(), 0.01);
        assertEquals(5, r.getResponses(1).getLon(), 0);
    }

    @Test
    public void bulkElevationAbortsIfOnePointIsInvalid() throws Exception {
        start(FLAT);
        try {
            elevation.bulkElevation(BulkElevationRequest.newBuilder()
                    .addPoints(at(0, 0)).addPoints(at(0, 181)).build());
            fail();
        } catch (StatusRuntimeException e) {
            assertEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode());
            assertTrue(e.getStatus().getDescription().startsWith("points[1]"));
        }
    }

    // ---- GetGeoid / BulkGeoid -----------------------------------------------------------------

    @Test
    public void geoid() throws Exception {
        start(new FakeAtak(FLAT, (lat, lon) -> lat + lon / 10), TileCache.DEFAULT_MAX_BYTES);
        assertEquals(-35 - 13.5, elevation.getGeoid(GeoidRequest.newBuilder().setPoint(at(-35, -135)).build())
                .getGeoidM(), 1e-4);
        assertEquals(3, elevation.bulkGeoid(BulkGeoidRequest.newBuilder()
                .addPoints(at(1, 0)).addPoints(at(2, 0)).addPoints(at(3, 0)).build())
                .getResponses(2).getGeoidM(), 1e-5);
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> elevation.bulkGeoid(BulkGeoidRequest.newBuilder()
                .addPoints(at(1, 0)).addPoints(at(-91, 0)).build()));
        assertEquals(0, atak.grids.size());
    }

    // ---- the grid, caching, stats ---------------------------------------------------------------

    @Test
    public void tilesAreOneArcsecondOnDtedPosts() throws Exception {
        start(FLAT);
        elevation.bulkElevation(BulkElevationRequest.newBuilder().addPoints(at(35.5, 138.5)).build());
        FakeAtak.Grid g = atak.grids.get(0);
        assertEquals(TileCache.TILE, g.rows);
        assertEquals(TileCache.TILE, g.cols);
        assertEquals((TileCache.TILE - 1) / 3600.0, g.north - g.south, 1e-12); // 1" posts
        // edges on whole arcseconds: DTED2's own posts
        for (double edge : new double[] { g.west, g.south })
            assertEquals(Math.rint(edge * 3600), edge * 3600, 1e-6);
        assertTrue(g.west <= 138.5 && 138.5 <= g.east);
        assertTrue(g.south <= 35.5 && 35.5 <= g.north);
    }

    @Test
    public void secondCallIsServedFromCache() throws Exception {
        start(SLOPE);
        ProfileRequest p = path(100, at(0, 0), at(0.05, 0.05));
        elevation.getProfile(p);
        long fetched = atak.grids.size();
        assertTrue(fetched >= 2); // ~6 km diagonal: crosses tiles of ~3.9 km
        elevation.getProfile(p);
        assertEquals("no new fetches", fetched, atak.grids.size());

    }

    /**
     * Many worker threads at once (as the services poll it), over new ground, with slow fills:
     * every answer right, and each tile fetched from ATAK exactly once.
     */
    @Test
    public void manyWorkersAtOnceShareFills() throws Exception {
        FakeAtak slow = new FakeAtak(SLOPE);
        slow.delayMs = 150;
        start(slow, TileCache.DEFAULT_MAX_BYTES);
        int threads = 32, perThread = 25;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.List<java.util.concurrent.Future<ProfileResponse>> calls = new java.util.ArrayList<>();
        java.util.Random rnd = new java.util.Random(3);
        double[][] ends = new double[threads * perThread][];
        for (int i = 0; i < ends.length; i++) { // profiles from the middle of a ~20 x 20 km area
            ends[i] = new double[] { 0.09 + rnd.nextDouble() * 0.18, 0.09 + rnd.nextDouble() * 0.18 };
            final double[] e = ends[i];
            calls.add(pool.submit(() -> elevation.getProfile(path(300, at(0.18, 0.18), at(e[0], e[1])))));
        }
        for (int i = 0; i < calls.size(); i++) {
            ProfileResponse r = calls.get(i).get(60, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(300, r.getPointsCount());
            ProfilePoint last = r.getPoints(299);
            assertEquals(100 + 1000 * last.getLat(), last.getHaeM(), 0.01);
        }
        pool.shutdown();
        long fetches = slow.grids.size();
        long distinct = slow.grids.stream().map(g -> g.north + "," + g.west).distinct().count();
        assertEquals("each tile fetched once", distinct, fetches);
        assertTrue(fetches <= 49); // ~20 km spans at most 7 x 7 tiles of ~3.9 km
    }

    /** Small tiles: ATAK's process has a ~256 MB heap shared with all of ATAK. */
    @Test
    public void tilesAreSmallAndTheCacheIsCapped() {
        assertTrue(TileCache.TILE * TileCache.TILE * 4 <= 64 * 1024);
        assertTrue(TileCache.DEFAULT_MAX_BYTES <= 32L * 1024 * 1024);
    }

    @Test
    public void atakFailingIsInternalAcrossTheLink() throws Exception {
        FakeAtak fake = new FakeAtak(FLAT);
        fake.broken = true;
        start(fake, TileCache.DEFAULT_MAX_BYTES);
        assertStatus(Status.Code.INTERNAL, () -> elevation.getLineOfSight(los()));
        fake.broken = false;
        assertEquals(LosResponse.Result.VISIBLE, elevation.getLineOfSight(los()).getResult());
    }

    // ---- tile cache off: straight to ATAK ------------------------------------------------------

    @Test
    public void cacheOffGoesStraightToAtakOneCallPerProfile() throws Exception {
        start(new FakeAtak(SLOPE), false, TileCache.DEFAULT_MAX_BYTES);
        ProfileResponse r = elevation.getProfile(path(50, at(0, 0), at(0.05, 0.05)));
        assertEquals(50, r.getPointsCount());
        for (ProfilePoint p : r.getPointsList()) {
            assertEquals(100 + 1000 * p.getLat(), p.getHaeM(), 1e-9);
            assertEquals(p.getHaeM() - 20, p.getMslM(), 1e-9);
        }
        assertEquals(0, atak.grids.size());
        assertEquals(1, atak.pointCalls.get());

        elevation.bulkProfile(BulkProfileRequest.newBuilder()
                .addRequests(path(10, at(0, 0), at(0.01, 0)))
                .addRequests(path(10, at(0, 0), at(0, 0.01))).build()).forEachRemaining(x -> { });
        assertEquals("one getElevation per profile", 3, atak.pointCalls.get());
        assertEquals(0, atak.grids.size());
    }

    @Test
    public void cacheOnAndOffGiveTheSameAnswers() throws Exception {
        DoubleBinaryOperator hills = (lat, lon) -> 300 + 80 * Math.sin(lat * 900) * Math.cos(lon * 700);
        start(new FakeAtak(hills, (lat, lon) -> 30 + lat), true, TileCache.DEFAULT_MAX_BYTES);
        LosRequest los = los().toBuilder().setFromHeightM(2).setToHeightM(2).build();
        ProfileRequest p = path(400, at(0.01, 0.02), at(0.06, 0.08));
        LosResponse losCached = elevation.getLineOfSight(los);
        ProfileResponse cached = elevation.getProfile(p);

        service.setTileCache(false);   // the preference switch, at run time
        LosResponse losDirect = elevation.getLineOfSight(los);
        ProfileResponse direct = elevation.getProfile(p);
        assertEquals(losCached.getResult(), losDirect.getResult());
        assertEquals(losCached.getSamples(), losDirect.getSamples());
        for (int i = 0; i < 400; i++) {
            // the cache interpolates between 1" posts; the fake ATAK is exact: close, not equal
            assertEquals(direct.getPoints(i).getHaeM(), cached.getPoints(i).getHaeM(), 1.0);
            assertEquals(direct.getPoints(i).getMslM(), cached.getPoints(i).getMslM(), 1.0);
            assertEquals(direct.getPoints(i).getDistanceM(), cached.getPoints(i).getDistanceM(), 0);
        }
        assertFalse(service.tileCache());
    }
}
