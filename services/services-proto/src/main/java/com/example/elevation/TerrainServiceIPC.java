package com.example.elevation;

import com.example.elevation.proto.BulkElevationRequest;
import com.example.elevation.proto.BulkElevationResponse;
import com.example.elevation.proto.BulkGeoidRequest;
import com.example.elevation.proto.BulkGeoidResponse;
import com.example.elevation.proto.BulkLosRequest;
import com.example.elevation.proto.BulkLosResponse;
import com.example.elevation.proto.BulkProfileRequest;
import com.example.elevation.proto.GeoidRequest;
import com.example.elevation.proto.GeoidResponse;
import com.example.elevation.proto.LosRequest;
import com.example.elevation.proto.LosResponse;
import com.example.elevation.proto.ProfileRequest;
import com.example.elevation.proto.ProfileResponse;

import java.util.List;

import io.grpc.StatusException;

/**
 * The Elevation service (elevation.proto) as a plain Java interface: one method per rpc, the same
 * request and response messages. The TAK terrain service in the ATAK plugin implements this, so
 * it's compiled against exactly the messages the remote Elevation service answers with - same
 * fields, same meanings (see elevation.proto for what each one means).
 *
 * Why not gRPC: the terrain service runs inside ATAK's process, and nothing can bind into ATAK.
 * So ATAK binds to the local services app and registers itself (ITerrainHost.registerTerrain);
 * the calls then go over that Binder interface, encoded by {@link TerrainIpc}. In the local
 * services app, {@link TerrainIpc#asGrpc} turns it back into an Elevation gRPC service, so the
 * services there take an Elevation client exactly as they do on a server.
 *
 * Errors are StatusExceptions with the codes elevation.proto documents (INVALID_ARGUMENT,
 * UNAVAILABLE, ...); they arrive on the other side with the same code and description.
 */
public interface TerrainServiceIPC {

    ProfileResponse getProfile(ProfileRequest request) throws StatusException;

    /** One response per request, in order (a stream in gRPC; all at once here). */
    List<ProfileResponse> bulkProfile(BulkProfileRequest request) throws StatusException;

    LosResponse getLineOfSight(LosRequest request) throws StatusException;

    BulkLosResponse bulkLineOfSight(BulkLosRequest request) throws StatusException;

    BulkElevationResponse bulkElevation(BulkElevationRequest request) throws StatusException;

    GeoidResponse getGeoid(GeoidRequest request) throws StatusException;

    BulkGeoidResponse bulkGeoid(BulkGeoidRequest request) throws StatusException;
}
