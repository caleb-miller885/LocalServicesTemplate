package com.example.elevation;

import com.example.elevation.proto.BulkElevationRequest;
import com.example.elevation.proto.BulkElevationResponse;
import com.example.elevation.proto.BulkGeoidRequest;
import com.example.elevation.proto.BulkGeoidResponse;
import com.example.elevation.proto.BulkLosRequest;
import com.example.elevation.proto.BulkLosResponse;
import com.example.elevation.proto.BulkProfileRequest;
import com.example.elevation.proto.ElevationGrpc;
import com.example.elevation.proto.GeoidRequest;
import com.example.elevation.proto.GeoidResponse;
import com.example.elevation.proto.LosRequest;
import com.example.elevation.proto.LosResponse;
import com.example.elevation.proto.ProfileRequest;
import com.example.elevation.proto.ProfileResponse;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.stub.StreamObserver;

/**
 * Carries {@link TerrainServiceIPC} calls as bytes, for a Binder interface (or anything else that
 * moves bytes) to pass between processes:
 *
 *   serving side (the ATAK plugin):    reply = TerrainIpc.serve(terrainService, method, request)
 *   calling side (local services app): TerrainServiceIPC t = TerrainIpc.client(transport)
 *
 * A call is the rpc's name (as in elevation.proto, e.g. "GetProfile") and the request message's
 * bytes. A reply is one status byte - 0 = OK, else a gRPC status code - then the response
 * message's bytes (BulkProfile: the responses, each length-delimited), or for an error the
 * description in UTF-8. The Binder interface itself only ever moves bytes, so it never changes
 * when elevation.proto grows: add the rpc to TerrainServiceIPC and to the three switches here.
 */
public final class TerrainIpc {

    /** The rpc names, as in elevation.proto. */
    public static final String GET_PROFILE = "GetProfile", BULK_PROFILE = "BulkProfile",
            GET_LINE_OF_SIGHT = "GetLineOfSight", BULK_LINE_OF_SIGHT = "BulkLineOfSight",
            BULK_ELEVATION = "BulkElevation", GET_GEOID = "GetGeoid", BULK_GEOID = "BulkGeoid";

    /** Moves one call to the serving side and returns its reply (see the class comment). */
    public interface Transport {
        /** @throws StatusException UNAVAILABLE when the serving side can't be reached */
        byte[] call(String method, byte[] request) throws StatusException;
    }

    private TerrainIpc() {
    }

    // ---- serving side --------------------------------------------------------------------------

    /** Runs one call on impl. Never throws: errors are encoded into the reply. */
    public static byte[] serve(TerrainServiceIPC impl, String method, byte[] request) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0);
        try {
            switch (method) {
                case GET_PROFILE:
                    impl.getProfile(ProfileRequest.parseFrom(request)).writeTo(out);
                    break;
                case BULK_PROFILE:
                    for (ProfileResponse p : impl.bulkProfile(BulkProfileRequest.parseFrom(request)))
                        p.writeDelimitedTo(out);
                    break;
                case GET_LINE_OF_SIGHT:
                    impl.getLineOfSight(LosRequest.parseFrom(request)).writeTo(out);
                    break;
                case BULK_LINE_OF_SIGHT:
                    impl.bulkLineOfSight(BulkLosRequest.parseFrom(request)).writeTo(out);
                    break;
                case BULK_ELEVATION:
                    impl.bulkElevation(BulkElevationRequest.parseFrom(request)).writeTo(out);
                    break;
                case GET_GEOID:
                    impl.getGeoid(GeoidRequest.parseFrom(request)).writeTo(out);
                    break;
                case BULK_GEOID:
                    impl.bulkGeoid(BulkGeoidRequest.parseFrom(request)).writeTo(out);
                    break;
                default:
                    return error(Status.UNIMPLEMENTED.withDescription("no rpc " + method));
            }
            return out.toByteArray();
        } catch (StatusException e) {
            return error(e.getStatus());
        } catch (InvalidProtocolBufferException e) {
            return error(Status.INVALID_ARGUMENT.withDescription(method + ": unreadable request: " + e.getMessage()));
        } catch (IOException | RuntimeException e) {
            return error(Status.INTERNAL.withDescription(method + " failed: " + e));
        }
    }

    private static byte[] error(Status s) {
        byte[] d = String.valueOf(s.getDescription()).getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[1 + d.length];
        out[0] = (byte) s.getCode().value();
        System.arraycopy(d, 0, out, 1, d.length);
        return out;
    }

    // ---- calling side --------------------------------------------------------------------------

    /** A TerrainServiceIPC whose calls go through the transport. */
    public static TerrainServiceIPC client(Transport transport) {
        return new TerrainServiceIPC() {
            @Override
            public ProfileResponse getProfile(ProfileRequest r) throws StatusException {
                return parse(ProfileResponse::parseFrom, call(transport, GET_PROFILE, r));
            }

            @Override
            public List<ProfileResponse> bulkProfile(BulkProfileRequest r) throws StatusException {
                ByteBuffer b = call(transport, BULK_PROFILE, r);
                ByteArrayInputStream in = new ByteArrayInputStream(b.array(), b.position(), b.remaining());
                List<ProfileResponse> out = new ArrayList<>(r.getRequestsCount());
                try {
                    while (in.available() > 0)
                        out.add(ProfileResponse.parseDelimitedFrom(in));
                } catch (IOException e) {
                    throw Status.INTERNAL.withDescription("unreadable BulkProfile reply: " + e).asException();
                }
                return out;
            }

            @Override
            public LosResponse getLineOfSight(LosRequest r) throws StatusException {
                return parse(LosResponse::parseFrom, call(transport, GET_LINE_OF_SIGHT, r));
            }

            @Override
            public BulkLosResponse bulkLineOfSight(BulkLosRequest r) throws StatusException {
                return parse(BulkLosResponse::parseFrom, call(transport, BULK_LINE_OF_SIGHT, r));
            }

            @Override
            public BulkElevationResponse bulkElevation(BulkElevationRequest r) throws StatusException {
                return parse(BulkElevationResponse::parseFrom, call(transport, BULK_ELEVATION, r));
            }

            @Override
            public GeoidResponse getGeoid(GeoidRequest r) throws StatusException {
                return parse(GeoidResponse::parseFrom, call(transport, GET_GEOID, r));
            }

            @Override
            public BulkGeoidResponse bulkGeoid(BulkGeoidRequest r) throws StatusException {
                return parse(BulkGeoidResponse::parseFrom, call(transport, BULK_GEOID, r));
            }
        };
    }

    /** The reply's payload, past the status byte; the error as a StatusException. */
    private static ByteBuffer call(Transport t, String method, MessageLite request) throws StatusException {
        byte[] reply = t.call(method, request.toByteArray());
        if (reply.length == 0)
            throw Status.INTERNAL.withDescription(method + ": empty reply").asException();
        if (reply[0] != 0)
            throw Status.fromCodeValue(reply[0])
                    .withDescription(new String(reply, 1, reply.length - 1, StandardCharsets.UTF_8))
                    .asException();
        return ByteBuffer.wrap(reply, 1, reply.length - 1);
    }

    private interface Parser<T> {
        T parse(ByteBuffer b) throws InvalidProtocolBufferException;
    }

    private static <T> T parse(Parser<T> p, ByteBuffer b) throws StatusException {
        try {
            return p.parse(b);
        } catch (InvalidProtocolBufferException e) {
            throw Status.INTERNAL.withDescription("unreadable reply: " + e.getMessage()).asException();
        }
    }

    // ---- as a gRPC service ---------------------------------------------------------------------

    /**
     * impl as the Elevation gRPC service, to host on an in-process server: services that take an
     * Elevation client then call it exactly as they call the remote service.
     */
    public static ElevationGrpc.ElevationImplBase asGrpc(TerrainServiceIPC impl) {
        return new ElevationGrpc.ElevationImplBase() {
            @Override
            public void getProfile(ProfileRequest r, StreamObserver<ProfileResponse> o) {
                unary(o, () -> impl.getProfile(r));
            }

            @Override
            public void bulkProfile(BulkProfileRequest r, StreamObserver<ProfileResponse> o) {
                try {
                    for (ProfileResponse p : impl.bulkProfile(r))
                        o.onNext(p);
                    o.onCompleted();
                } catch (StatusException e) {
                    o.onError(e);
                } catch (RuntimeException e) {
                    o.onError(Status.INTERNAL.withDescription(String.valueOf(e)).asException());
                }
            }

            @Override
            public void getLineOfSight(LosRequest r, StreamObserver<LosResponse> o) {
                unary(o, () -> impl.getLineOfSight(r));
            }

            @Override
            public void bulkLineOfSight(BulkLosRequest r, StreamObserver<BulkLosResponse> o) {
                unary(o, () -> impl.bulkLineOfSight(r));
            }

            @Override
            public void bulkElevation(BulkElevationRequest r, StreamObserver<BulkElevationResponse> o) {
                unary(o, () -> impl.bulkElevation(r));
            }

            @Override
            public void getGeoid(GeoidRequest r, StreamObserver<GeoidResponse> o) {
                unary(o, () -> impl.getGeoid(r));
            }

            @Override
            public void bulkGeoid(BulkGeoidRequest r, StreamObserver<BulkGeoidResponse> o) {
                unary(o, () -> impl.bulkGeoid(r));
            }
        };
    }

    private interface Call<T> {
        T run() throws StatusException;
    }

    private static <T> void unary(StreamObserver<T> o, Call<T> c) {
        T reply;
        try {
            reply = c.run();
        } catch (StatusException e) {
            o.onError(e);
            return;
        } catch (RuntimeException e) {
            o.onError(Status.INTERNAL.withDescription(String.valueOf(e)).asException());
            return;
        }
        o.onNext(reply);
        o.onCompleted();
    }
}
