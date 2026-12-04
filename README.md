Local Services Template (ATAK plugin, gRPC)

_________________________________________________________________
PURPOSE AND CAPABILITIES

A starting point for an ATAK plugin whose backend **gRPC services** can run **on the phone
itself** as well as on a remote server. The plugin code that calls a service is the same either
way; only the *connection* changes.

- **Remote:** the plugin talks to the service over the network, as it would to any server.
- **On device:** the same service code runs in a separate app on the phone (the *local
  services app*), and the plugin talks to it over Android Binder, without touching the network.
  Services that need ground elevation get it from ATAK through the plugin (2.6).

The service in this template, **Propagation**, makes radio coverage maps: Longley-Rice (ITM)
over terrain profiles from the TAK terrain service, returned to the plugin as an image drawn on
the map (Part 4). It's a basic but real implementation, so the whole path (plugin → services app
→ TAK terrain service → ATAK's elevation data and back) can be built, tested and timed over
different areas. The services team's own services replace or join it; see
[Part 6](#part-6-plugging-in-the-real-services).

This README assumes you know ATAK plugin development but have **never used gRPC**. Read it top
to bottom the first time.

- [Part 1: gRPC from zero](#part-1-grpc-from-zero)
- [Part 2: How this template works](#part-2-how-this-template-works)
- [Part 3: Following one call end to end](#part-3-following-one-call-end-to-end)
- [Part 4: The services: coverage maps and equipment](#part-4-the-services-coverage-maps-and-equipment)
- [Part 5: The files, one by one](#part-5-the-files-one-by-one)
- [Part 6: Plugging in the real services](#part-6-plugging-in-the-real-services)
- [Part 7: Building, testing, and trying it on a device](#part-7-building-testing-and-trying-it-on-a-device)
- [Part 8: Troubleshooting](#part-8-troubleshooting)
- [Glossary](#glossary)

_________________________________________________________________
STATUS

Template. The plugin's unit tests (terrain service, pickers) pass on a PC. The
plugin builds against the ATAK 5.7.0 CIV SDK with gRPC 1.84.0, using the services' contract as a
published library (`com.example:services-proto:3.1.0` from Maven local); the local services app
(`services-app/`) builds as its own APK. **Run end to end on an Android emulator** (ATAK 5.7.0
CIV, both APKs, real SRTM 1" data converted to DTED2 around Adelaide): a 10 km coverage map at
30 m cells takes ~8 s. **Not yet run on a real device.**

_________________________________________________________________
POINT OF CONTACTS

(Who is developing this)

_________________________________________________________________
PORTS REQUIRED

None for the on-device services: they use Android Binder, not a network port. Remote mode uses
whatever port the remote gRPC services listen on.

_________________________________________________________________
EQUIPMENT REQUIRED

_________________________________________________________________
EQUIPMENT SUPPORTED

Android 8.1 (API 27) or newer: grpc-binder needs 7.0, and the terrain service's shared memory 8.1.

_________________________________________________________________
COMPILATION

    ./gradlew -p services build publishToMavenLocal  # build the services, publish services-proto + services-impl
    ./gradlew -p services-app assembleDebug          # the local services app: services-app/build/outputs/apk/debug/
    ./gradlew assembleCivDebug          # the plugin: app/build/outputs/apk/civ/debug/
    ./gradlew assembleCivRelease        # always test a release build too (see Part 8)

Three builds. The services build publishes the contract (`services-proto`) and the
implementations (`services-impl`); the plugin depends on the contract only and never runs protoc;
the services app builds the services from source. Publish the services before the first plugin build (Part 5).

_________________________________________________________________
DEVELOPER NOTES

# Part 1: gRPC from zero

## 1.1 The problem gRPC solves

With a REST API you agree on URLs and JSON. For example, "POST `/api/profile` with a path
returns the terrain heights along it as JSON". Nothing enforces that agreement. Each side writes
its own model classes and hopes they match, and a typo in a field name shows up only at runtime.

**gRPC replaces the URLs and JSON with functions.** You write the list of functions a service
offers, and the data they take and return, in one file. A tool then *generates* the matching
Java code for both the server and the client. The client calls what looks like an ordinary
method, `getProfile(request)`, and gRPC handles sending it to the server and bringing the
answer back.

| REST | gRPC |
|---|---|
| URL + HTTP method (`POST /api/profile`) | a function name (`GetProfile`) |
| JSON bodies | **protobuf** messages: compact binary, generated classes |
| Retrofit interface you write by hand | client **stub** generated for you |
| Spring `@RestController` | a class extending the generated **ImplBase** |
| HTTP status (404, 400, 500) | gRPC **status code** (`NOT_FOUND`, `INVALID_ARGUMENT`, `INTERNAL`) |
| base URL (`http://10.0.0.5:8081/`) | a **channel** to `host:port` (`10.0.0.5:9090`) |
| Retrofit `Callback` | `StreamObserver` |
| polling for updates | **streaming**: the server pushes updates down an open call |

## 1.2 The `.proto` file: the contract

Everything starts from a `.proto` file (Protocol Buffers). This template has two, in
`services/services-proto/src/main/proto/`: `elevation.proto` (terrain, 2.6) and
`propagation.proto` (coverage maps, Part 4). Shortened:

```proto
syntax = "proto3";
package elevation;

option java_package = "com.example.elevation.proto";   // Java package for the generated classes
option java_multiple_files = true;                     // one .java file per message

service Elevation {                                     // the service: a list of functions ("rpcs")
  rpc GetProfile (ProfileRequest) returns (ProfileResponse);
  rpc BulkProfile (BulkProfileRequest) returns (stream ProfileResponse);   // "stream", see 1.7
}

message LatLon {                                        // a message: a data structure
  double lat = 1;                                       // type, name, and a field NUMBER
  double lon = 2;
}

message ProfileRequest {
  repeated LatLon waypoints = 1;                        // "repeated" = a list; messages hold messages
  int32 max_points = 2;
}
```

What to notice:

- **`service` and `rpc`:** each `rpc` is one function. Each takes **exactly one** message and
  returns one message (or a stream of them).
- **`message`** is like a class with fields.
- **The numbers (`= 1`, `= 2`)** identify each field in the binary data sent between the two
  ends. Never renumber an existing field. That's how old and new versions stay compatible.
- **Types:** `string`, `int32`, `int64`, `bool`, `double`, `bytes`, other messages, and
  `repeated X` for lists.

## 1.3 Code generation: you never write the plumbing

When the **services** are built, the **Gradle protobuf plugin** runs the protobuf compiler
(`protoc`) on each `.proto` file and produces Java source. You never edit or commit the
generated code; it lives under `services/services-proto/build/generated/` and is published
inside the `com.example:services-proto` library. The plugin gets it from that library, so the
plugin's own build has no protoc step. From `elevation.proto` you get:

- **Message classes** (`LatLon`, `ProfileRequest`, ...). These are immutable. You build them
  with a builder and read them with getters:
  ```java
  LatLon here = LatLon.newBuilder().setLat(-34.9).setLon(138.6).build();
  double lat = here.getLat();            // unset fields return defaults (0 / ""), never null
  List<LatLon> path = request.getWaypointsList();
  ```
- **`ElevationGrpc`,** a class holding both halves of the service:
  - `ElevationGrpc.ElevationImplBase`: the **server** base class. You extend it and fill in
    one method per rpc.
  - `ElevationGrpc.newStub(channel)`: the **client**. Calling a method on it sends the request.
    There's also `newBlockingStub(channel)`, which waits for the answer; use it only off the
    UI thread (the propagation service's workers use it).
  - `ElevationGrpc.SERVICE_NAME` (`"elevation.Elevation"`): the service's full name, used in
    the security setup.

**What is *not* generated: the service logic.** `ElevationImplBase` is empty: every method just
answers `UNIMPLEMENTED`. The code that actually works is the class that extends it
(`TerrainService` for Elevation, `PropagationService` for Propagation; 1.5). So:

| To use the services... | You need in `services/` |
|---|---|
| **remotely** only | just the `.proto` files |
| **on the device** as well | the `.proto` files **and** the service implementation classes |

**Importing existing `.proto` files is just copying them into `services/services-proto/src/main/proto/`.**
The next services build generates the Java, and publishing it hands the result to the plugin.

## 1.4 Protobuf "lite" versus "full"

Protobuf comes in two Java flavours:
- **full:** the one servers normally use;
- **lite:** a smaller, faster version that gRPC recommends for Android. This template
  generates **lite**.

The `.proto` files and the messages sent between the two ends are identical, so a lite client
talks to a full server with no problems. Lite simply leaves out a few "extra" features:

- `JsonFormat` (converting messages to and from JSON);
- descriptors and reflection (`getDescriptor()`, `getAllFields()`);
- `Any` with type registries.

If the service code uses one of these, **it won't compile**. You find out immediately at build
time, not in the field. Fix those spots, or ask the service team to keep them out of the shared
service code.

**`.proto` files that define custom options** are the one case needing a small step. These are
files containing `extend google.protobuf.FieldOptions`, which import
`google/protobuf/descriptor.proto`; SAPIENT's `proto_options.proto` is an example. Lite has no
Java for `descriptor.proto`, so generating those files fails with
`Import "google/protobuf/descriptor.proto" was not found`. Put the options file in
`services/services-proto/src/main/proto-include/` instead of `src/main/proto/`. Files there can be imported
but get no generated code, and `descriptor.proto` is already provided there. The options are
only annotations and aren't needed at runtime. This was tested with the full SAPIENT BSI Flex 335
v2.0 set: all 63 message classes generated and compiled.

## 1.5 The server side: implementing a service

A service is a class that extends the generated `ImplBase` and overrides one method per rpc.
From `TerrainService` (the plugin's `terrain/`):

```java
public class TerrainService extends ElevationGrpc.ElevationImplBase {

    @Override
    public void getProfile(ProfileRequest request, StreamObserver<ProfileResponse> reply) {
        try {
            checkProfile(request, "");                        // bad input: INVALID_ARGUMENT
            reply.onNext(profile(request, deadline()));       // send the answer...
            reply.onCompleted();                              // ...and say "that's all"
        } catch (StatusException e) {
            reply.onError(e);                                 // or send an error instead
        }
    }
}
```

The method doesn't *return* the answer. It is handed a `StreamObserver` (`reply`) and pushes the
answer into it:
- `reply.onNext(answer)` sends the answer, then `reply.onCompleted()` says "that's all";
- **or** `reply.onError(status)` sends an error instead.

It looks odd at first, but it's the same shape for single answers and for streams (1.7), which
is why gRPC uses it.

On a server, Spring registers a class like this with an `@GrpcService` annotation. That's the
only Spring-specific part, which is why the same class can run on the phone.

## 1.6 The client side: channels, stubs, and observers

**A channel** is a connection to a server. You create it once and reuse it:

```java
ManagedChannel channel = OkHttpChannelBuilder.forTarget("10.0.0.5:9090").usePlaintext().build();
```

**A stub** is the generated client that uses a channel. It's cheap, so make one whenever you like:

```java
ElevationGrpc.ElevationStub elevation = ElevationGrpc.newStub(channel);
```

**Calling a method** is like Retrofit's `enqueue`. You pass the request plus a `StreamObserver`,
which is gRPC's `Callback`:

```java
elevation.getProfile(request, new StreamObserver<ProfileResponse>() {
    @Override public void onNext(ProfileResponse reply) { /* the answer arrives here              */ }
    @Override public void onError(Throwable t)          { /* failed - see 1.8 for reading the error */ }
    @Override public void onCompleted()                 { /* the server is done (after onNext)      */ }
});
```

The call returns immediately, and the work happens in the background. In this template, the
observer methods are called **on the UI thread** (`GrpcChannels` sets that up), so they can
update views directly, just like Retrofit callbacks. Don't do heavy work in them.

**Call options** are added to the stub before the call; each returns a new stub:

- `.withDeadlineAfter(5, TimeUnit.SECONDS)`: give up after 5 s with `DEADLINE_EXCEEDED`. This
  is gRPC's timeout. Use one on every call, sized for the job.
- `.withWaitForReady()`: if the server isn't reachable yet, wait for it instead of failing
  straight away. For example, the on-device service may still be starting. Combine it with a
  deadline so it doesn't wait forever. This replaces most "retry until it's up" polling.

**When finished,** call `channel.shutdownNow()`. The plugin does this in `onStop()`.

## 1.7 Streaming: replacing polling

With `returns (stream CoverageUpdate)`, the server can send **many** replies on one call, over
as long as it likes. The client's `onNext` is called once per message, as each one arrives:

```java
propagation.coverage(request, new StreamObserver<CoverageUpdate>() {
    @Override public void onNext(CoverageUpdate u) { /* called for EVERY message: progress, then the result */ }
    @Override public void onError(Throwable t)     { /* the call failed or was cancelled                  */ }
    @Override public void onCompleted()            { /* the server ended the stream: the job is done      */ }
});
```

On the server, the rpc method calls `reply.onNext(...)` as many times as it likes (a progress
update every so often, then the result), then `reply.onCompleted()`. If you'd otherwise poll an
endpoint for job status or changes, a streaming rpc is usually the better design. Part 4 covers
this in detail.

gRPC also has *client* streaming (the client sends many messages) and *bidirectional*
streaming (both sides do). This template doesn't use them, but the pattern is the same.

## 1.8 Errors: status codes

A failed call reaches `onError`. Read it like this:

```java
Status status = Status.fromThrowable(t);
status.getCode();          // e.g. Status.Code.INVALID_ARGUMENT
status.getDescription();   // e.g. "latitude out of range: 91.0"
```

The codes you'll meet most:

| Code | Means | Usual cause here |
|---|---|---|
| `NOT_FOUND` | the thing asked for doesn't exist | a bad ID |
| `CANCELLED` | the client cancelled the call | the ✕ in the status strip (4.1) |
| `INVALID_ARGUMENT` | the request was bad | missing or invalid field |
| `UNAVAILABLE` | couldn't reach the server | wrong `host:port`, server down, local service not started |
| `DEADLINE_EXCEEDED` | no answer before the deadline | server slow or unreachable (with `withWaitForReady`) |
| `RESOURCE_EXHAUSTED` | too big | a reply over the channel's size limit, or a request over a service's limit |
| `PERMISSION_DENIED` | security check refused the call | see [Part 2.4](#24-security-who-may-connect) |
| `INTERNAL` / `UNKNOWN` | the server crashed on this call | a bug in the service; check its logs |
| `UNIMPLEMENTED` | the service has no such rpc | the service isn't registered, or proto versions differ |

# Part 2: How this template works

## 2.1 The big picture

Two APKs, three processes:

```
  APK 1: this plugin                                                APK 2: the local services app
┌─ ATAK process ────────────────────────────┐                     ┌─ com.example.localservices ──────┐
│ LocalServicesPlugin (toolbar, pane)       │   Binder (gRPC)     │ LocalServiceHost: gRPC server    │
│   channel = GrpcChannels.local(...) ──────┼────────────────────►│   └─ PropagationService (Part 4) │
│          or GrpcChannels.remote(...) ─────┼──► network server   │         │ Elevation stub         │
│ coverage map on the map ◄── PNG ──────────┼─────────────────────┤         ▼ (in-process gRPC)      │
│                                           │                     │ TakTerrain                       │
│ TerrainService: the TAK terrain service ◄─┼── TerrainServiceIPC ┤   (registered by TerrainLink)    │
│   TileCache / TakElevation (ATAK's data)  │   Binder (2.6)      └──────────────────────────────────┘
└───────────────────────────────────────────┘
  ":equipment" process (APK 1): EquipmentManagerService, AIDL from the plugin (4.2)
```

- **The plugin** (`app/`) runs inside ATAK. It only has the services' *contract* (the generated
  stubs and messages, `com.example:services-proto`), not their code.
- **The local services app** (`services-app/`) is an ordinary Android app with no screen. It runs
  the service code (`com.example:services-impl`) and serves it over grpc-binder. It's built,
  signed and installed separately from the plugin, and isn't part of the plugin's TAK submission.
- **The TAK terrain service** (`terrain/TerrainService`) is the Elevation microservice on the
  phone. The plugin hosts it inside ATAK, on ATAK's elevation data, and links it out to the
  services app over Binder (`TerrainServiceIPC`, 2.6). The services there that call an elevation
  service remotely get a client for this one instead.
- **The equipment manager** stays in the plugin's APK, in its own `:equipment` process, on a
  small AIDL interface (4.2): it's tied to this plugin, not to the shared services.

**The key idea:** the plugin always uses the generated stub. Choosing local or remote only
means choosing which channel to give the stub:

```java
ManagedChannel channel = local
        ? GrpcChannels.local(MapView.getMapView().getContext())   // the services app on this phone
        : GrpcChannels.remote("10.0.0.5:9090");                   // a server
PropagationGrpc.PropagationStub propagation = PropagationGrpc.newStub(channel);   // same either way
```

## 2.2 Why the services are their own app

They used to run in a second process of the plugin's APK. As their own app:

- **Their own toolchain.** The plugin must build with what TAK's signing pipeline accepts (Java
  17, its AGP). The services app doesn't go through that pipeline. (The phone still limits which
  Java *library* APIs exist: see Part 6.)
- **Their own release cycle.** Update the services without re-signing the plugin, and the other
  way round. The price: the two can be on different versions, so `.proto` changes must stay
  wire-compatible (2.7).
- **No ATAK in the process, by construction.** The services app can't even compile against ATAK
  classes, so the old `NoClassDefFoundError` trap is gone.
- **If it crashes, only it goes down.** ATAK keeps running; local calls fail with `UNAVAILABLE`
  until Android restarts it on the next call.

What it costs: a second APK to install (and keep installed), and the package-visibility entry in
2.3.

## 2.3 Getting gRPC across apps: grpc-binder

**Binder** is Android's built-in way for processes to talk; every Android service call uses it.
**grpc-binder** is an official gRPC transport that sends gRPC calls over Binder instead of the
network, between processes of one app or between two apps alike. No AIDL is involved:

- **In the services app,** `LocalServiceHost` (an exported `<service>`) creates a gRPC server
  with `BinderServerBuilder` and hands Android its connection point from `onBind()`.
- **In ATAK,** `GrpcChannels.local()` creates a channel with `BinderChannelBuilder`, pointed at
  `com.example.localservices/.LocalServiceHost`. On first use, the channel asks Android to
  connect, and Android starts the services app if it isn't running.
- Everything else (stubs, observers, status codes, deadlines, streaming) works exactly as it
  does over the network.

When the plugin shuts the local channel down (`onStop`), nothing is connected any more, and
Android stops `LocalServiceHost` and the services app's process.

**Package visibility (Android 11+).** The plugin's code runs inside ATAK, so it's *ATAK* that
binds, and ATAK can only see apps matching its manifest's `<queries>`. ATAK 5.7 queries for
`com.atakmap.app.component` (how it finds plugins) and for `VIEW` with any MIME type. The services
app declares a do-nothing activity, `VisibleToAtak`, with a `VIEW` filter on a made-up MIME type,
which is enough to make it visible. Don't use `com.atakmap.app.component` instead: ATAK would
try to load the services app as a plugin. If the bind silently never happens, this is the first
thing to check (Part 8).

## 2.4 Security: who may connect

`LocalServiceHost` is `exported`, so any app on the phone could *try* to connect. grpc-binder
checks the other side's identity on every connection, and **by default only trusts the same app
on both ends**. Here the ends are always different apps, so both sides are told whom to trust
(`AllowPackages`, one copy in each APK):

- **The services** (`LocalServiceHost`) allow ATAK (`com.atakmap.app.civ`, `.mil`), per service:
  ```java
  .servicePolicy(PropagationGrpc.SERVICE_NAME, atak)   // one line per service
  ```
  The caller Android reports is **ATAK, not the plugin**: the plugin runs in ATAK's process. So
  this tells ATAK from other apps, but not this plugin from other ATAK plugins. If that matters,
  add a check of your own on top (e.g. a token in the call metadata).
- **The plugin** (`GrpcChannels.local`) only connects to the package `com.example.localservices`.
  That's by name; for production, also pin the services app's signing certificate
  (`SecurityPolicies.hasSignatureSha256Hash(...)`), since the app is no longer signed with the
  plugin's key.

A refused connection fails with `PERMISSION_DENIED`.

## 2.5 Threads, briefly

- **In ATAK:** all observer callbacks run on the UI thread (`GrpcChannels` sets
  `.executor(UI_THREAD)`). Update views freely, but keep the work light. The TAK terrain service runs
  on the threads that call it: ATAK's Binder threads for the services app, a background thread
  for the plugin's own calls (2.6).
- **In the services app:** the service's methods run on gRPC's worker threads, and several calls
  can run at once. Service code must be thread-safe, just as it already had to be on the server.
  `PropagationService` keeps nothing between calls (each coverage request has its own state and
  its own worker threads), so it's safe as it is; a service that stores things between calls
  needs thread-safe collections (`ConcurrentHashMap`) or locking.

## 2.6 Terrain: the TAK terrain service

`elevation.proto` defines the **Elevation** service: profiles along a path, line of sight, bulk
heights and the EGM96 geoid. On a server it's the elevation microservice. On the phone it's the
**TAK terrain service**, `terrain/TerrainService`, which the plugin hosts **inside ATAK's
process**, on whatever DTED, SRTM or lidar the user has loaded in ATAK.

### The contract: `TerrainServiceIPC`

`services-proto` has `com.example.elevation.TerrainServiceIPC`: the Elevation service as a plain
Java interface, one method per rpc, taking and returning `elevation.proto`'s own messages.
`TerrainService` implements it, so it's compiled against exactly the messages the remote
Elevation service answers with: same fields, same meanings. A field added to `elevation.proto`
shows up in the plugin on the next contract version; an rpc added to it (and to
`TerrainServiceIPC`) is a compile error in the plugin until `TerrainService` implements it.

`TerrainIpc` (also in `services-proto`) carries those calls as bytes: the rpc's name and the
request's bytes in; a status byte and the response's bytes out. Errors cross as gRPC status
codes with their descriptions, so `INVALID_ARGUMENT: requests[2].waypoints[1] ...` reads the
same on both sides.

### How it's connected: the plugin hosts it and links out

The plugin creates the terrain service (and its tile cache) in `onStart()`, as an ordinary
object in ATAK's process, then **links out** to the local services app: `TerrainLink` binds to
the app and hands it the terrain service's binder. The contract between the two is AIDL
(`src/main/aidl/com/example/localservices/`, an identical copy in each APK).

```
ATAK process (plugin)                              local services app (LocalServiceHost)
  terrain = new TerrainService(TakElevation, cache on/off)
  TerrainLink: bindService(action TERRAIN)
    ITerrainHost.registerTerrain(binder) ────────►  TakTerrain keeps it; watches it for death
                                                     PropagationService
                                                       └ Elevation stub ─► in-process gRPC server:
                                                         TerrainIpc.asGrpc(TerrainIpc.client(TakTerrain))
  ITerrainServiceIPC.call("BulkProfile", bytes) ◄──  one Binder call per rpc
  TerrainIpc.serve(terrain, ...) ────────────────►  reply bytes
```

**Why it isn't an Android `Service` the services app binds to.** A `<service>` in the plugin's
manifest doesn't run in ATAK's process: Android starts it in a process of the APK that declares
it (the plugin's own, or a named one like `:terrain`). ATAK loads the plugin's *code* into its
process, but `bindService` never reaches it there, and a plugin can't add services to ATAK's
manifest. ATAK's elevation data - `ElevationManager`'s native engine and the DTED/SRTM it has
loaded - only exists in ATAK's process, so a Service anywhere else would have to fetch every
height from ATAK over Binder (that was the earlier `:terrain` design). So the binding goes the
other way: ATAK binds *out* and registers. The AIDL contract is the same either way; only how the
binder is delivered differs (`registerTerrain(...)` instead of `onBind()`).

**Binding out, step by step.** On Android you can only `bindService` *to* a component declared
in some APK's manifest; Android starts it in that APK's process and hands back the `IBinder` from
its `onBind()`. Nothing in ATAK's manifest is ours, so the services app has nothing it can name
that lands inside ATAK. The services app's `LocalServiceHost` *is* in its manifest, so ATAK can
bind to it. And a Binder object made in one process can be passed to another as an argument of a
Binder call; calls on it then run back in the process that made it. Put together - like ATAK
ringing the services app and giving it a direct line back:

1. **`ITerrainHost`, the "register here" endpoint**, is defined by the services app
   (`services-app/src/main/aidl/com/example/localservices/ITerrainHost.aidl`: one method,
   `registerTerrain(ITerrainServiceIPC)`) and implemented there by `TakTerrain.host`. The plugin
   keeps an identical copy of the `.aidl` files, so both APKs generate the same classes.
2. **ATAK binds out.** `TerrainLink.start()` binds to `LocalServiceHost` with the action
   `com.example.localservices.TERRAIN`. `LocalServiceHost.onBind()` returns `takTerrain.host`
   for that action (any other bind - the plugin's gRPC channel - gets the gRPC server).
3. **ATAK registers.** Android calls `TerrainLink.onServiceConnected(name, binder)`;
   `ITerrainHost.Stub.asInterface(binder).registerTerrain(stub)` passes ATAK's own
   `ITerrainServiceIPC` stub across. `TakTerrain` checks the caller is ATAK and keeps it.
4. **Calls go the other way.** When Propagation needs terrain, the services app calls
   `stub.call("BulkProfile", ...)`; it runs in ATAK's process, on `TerrainService`.

- **The services don't change.** `PropagationService` still takes an
  `ElevationGrpc.ElevationBlockingStub`, the constructor a server deployment calls with a network
  client. On the phone, `LocalServiceHost` gives it a stub on an in-process gRPC server that
  forwards every call over the Binder interface.
- **`TerrainLink`** is not another process or service: it's the terrain service registering
  itself, a small class in ATAK's process. It binds, calls `registerTerrain`, unbinds in
  `onStop()`, and binds again if the binding dies (the app was reinstalled). If the app's process
  dies, Android restarts it and `TerrainLink` registers again. Binding also starts the services
  app with the plugin. It lives in the plugin, not in `TerrainServiceIPC`: `services-proto` is
  plain Java (the remote services use it too) and this is Android code.
- **Shared memory, not a parcel.** Requests and replies go in `SharedMemory` (an int length, then
  the bytes): a `BulkProfile` reply can be several MB, past Binder's 1 MB limit. Android 8.1+,
  hence `minSdkVersion 27` in both APKs.
- **The Binder interface never changes.** It only moves bytes (`call(method, request)`); the
  typed contract is `TerrainServiceIPC`. Keep the two AIDL copies identical.
- **Who may call.** `registerTerrain` only accepts ATAK. The terrain service's Binder is only
  ever handed to the services app (bound by explicit package and class), so it isn't checked
  again per call.
- **ATAK not running.** If ATAK dies the app is told (`linkToDeath`); Elevation calls then wait
  up to 5 s for it to register (`TakTerrain.ATTACH_WAIT_MS`) and fail with `UNAVAILABLE`.
- **Threads.** Calls run on ATAK's Binder threads, which ATAK shares with everything else that
  calls into it (~15). A coverage job uses a handful at once (`PropagationService`'s workers);
  don't raise that much further.
- **The plugin's own calls** skip all of this: it calls `TerrainService` directly, off the UI
  thread (the line-of-sight example).

### The rpcs

| rpc | |
|---|---|
| `GetProfile` | heights along a polyline: `max_points` 0 = at the waypoints, 1 = the midpoint, n = n points evenly spaced by great-circle length, ends included |
| `GetLineOfSight` | does the straight line between two points clear the terrain? The first intersection if not, and the minimum clearance |
| `BulkProfile` | many profiles, one response per request, in order |
| `BulkElevation`, `BulkLineOfSight`, `BulkGeoid` | many points / lines, answered in one message, in order |
| `GetGeoid` | EGM96 geoid height (HAE − MSL) |

Bulk calls check every item first: one bad item fails the whole call with `INVALID_ARGUMENT`
naming it (`requests[2].waypoints[1]: latitude 100 ...`), and nothing is returned. No data at a
point isn't an error: `has_data` is false and the heights are NaN; line of sight answers
`NO_DATA` when an end it needs (AGL heights) has none.

### Where the heights come from

```
TerrainService ── profile(path) ── heights(lat[], lon[]) ─┬─ tile cache on:  TileCache ─► TakElevation.grid   (createHeightmap)
                                                          └─ tile cache off: TakElevation.points             (getElevation)
```

- **`TakElevation`** is the only class that talks to ATAK: `grid()` (one
  `ElevationManager.createHeightmap` over a tile, all elevation sources combined, finest first),
  `points()` (one batch `getElevation`) and `geoid()`. ATAK's streamed online terrain sources are
  left out of `createHeightmap`: they fail under it.
- **Profiles are sampled once.** The service places the points (the waypoints, or `max_points`
  along the great circle), gets the heights at exactly those points, and that's the answer:
  `hae_m`, and `msl_m = hae_m − geoid`. Nothing is resampled or re-interpolated afterwards, and
  `PropagationService` hands those heights straight to Longley-Rice.
- **Line of sight is a profile** from `from` to `to`, a point every ~30 m (the grid spacing),
  through the same method, then the geometry below.
- **The switch:** Tool Preferences → Terrain tile cache (`localsvc_terrain_tile_cache`, on by
  default). Off, every request goes straight to `getElevation` (one call per profile) and the
  tiles are dropped. It applies at once, no restart.

### The tile cache

- **The grid:** a post every 1" of arc (~31 m north-south), edges on whole arcseconds. Those are
  DTED2's own posts (below 50° latitude), so with DTED2 each cached value *is* the stored height
  (as HAE). With coarser data (DTED1) it holds ATAK's interpolation of it; with finer data (lidar)
  ATAK's value at each post.
- **Small tiles:** 128 × 128 posts (127", ~3.9 km north-south), 64 KB of floats each.
  Neighbouring tiles share their edge posts, so every point comes from one tile. Each tile also
  keeps the geoid height at its four corners (the geoid barely changes over 4 km), which gives
  MSL with no separate lookup.
- **Capped memory:** the cache lives in ATAK's process, whose heap (~256 MB) it shares with all
  of ATAK, so it holds at most 32 MB (`TileCache.DEFAULT_MAX_BYTES`, ~500 tiles, ~2,000 km² at
  35°), least recently used first out. A 10 km coverage job needs ~30 tiles.
- **Sampling:** bilinear between the four posts around a point, the way ATAK samples DTED. A void
  post is skipped; four voids give NaN.
- **Filling:** on the calling thread, one `createHeightmap` per tile. Threads that need the same
  missing tile at the same time share one fill.
- **Why a cache at all:** `getElevation` costs ~8–10 ms per call however few points it's given;
  a height from a cached tile costs ~0.3 µs. See `docs/terrain-elevation-benchmarks.md` (measured
  with 512-post tiles; small tiles mean more fills, each quicker).
- **Known gap:** cached tiles don't see elevation data loaded into ATAK later (switch the cache
  off and on to drop them).

### Line of sight

At each profile point, the earth's curvature is added as a bulge, d·(D−d) / (2·k·R), with
`k_factor` 1 for the geometric straight line (the default) or 4/3 for the usual radio allowance.
The line runs between the two ends' heights, given AGL (the default), HAE or MSL. The first point
where terrain reaches the line blocks it, and the crossing is placed between that point and the
one before. Points without data don't block; they're counted in `no_data_count`. Mid-path the
bulge is about 8 m over 20 km and 31 m over 40 km (k = 1; three quarters of that with k = 4/3).

`TerrainServiceTest` runs it on the PC (`./gradlew testCivDebugUnitTest`) through the same path
the services app uses - an Elevation stub → `TerrainIpc.asGrpc(TerrainIpc.client(...))` →
`TerrainIpc.serve(TerrainService)`, minus Binder - with `FakeAtak` (a `TakElevation` subclass)
standing in for ATAK, cache on and off.

## 2.7 Versions: two APKs, one contract

The plugin and the services app are installed separately, so a phone can have a newer one of
either. Keep `.proto` changes **wire-compatible**: add fields and rpcs, never renumber or retype
a field, and never remove one that the other side may still use (mark it `reserved`). Calling an
rpc the installed services app doesn't have yet fails with `UNIMPLEMENTED`: handle that in the
plugin rather than assuming both were updated together.

## 2.8 Shared data: the Registry

The landing pane, the zone tools and any service that needs plugin-wide data share **one**
`Registry` object (`model/Registry.java`). The plugin creates it and passes the same instance to
each part. It's the source of truth: nodes, waypoints, zones, which nodes are ticked in the node
list, and which nodes are assigned to each zone.

```
 landing pane ──select(node, on)──▶ ┌──────────┐ ◀──selectedNodes()── services (any thread)
   tick boxes                       │ Registry │
                                    └──────────┘
```

- **It tells nobody when it changes.** It's plain shared data, with no listeners. Whoever changes
  it and has something on screen redraws that: the plugin's map listener files an item and then
  calls `landing.refresh()`, and the pane's tick boxes write straight in. Everyone else reads it
  when they need it (ATAK's details page asks `DetailsProvider`, which reads it then).

- **Write and read through methods only.** The pane calls `registry.select(node, on)` from a
  tick box. A service calls `registry.selectedNodes()` when it needs the selection; the
  registry itself uses it to give a newly drawn AO or exclusion zone the ticked nodes. Nothing touches the sets or maps inside it.
  The rules stay in one place, and adding something (saving the selection, telling someone it
  changed) changes one method, not every caller.
- **The pane doesn't store anything.** Each tick box is set from `registry.isSelected(node)`
  whenever its row is built. Closing and reopening the pane loses nothing, and Android's view
  state isn't needed (the list opts out of it; see the comment in `LandingPane`).
- **Threads.** Map events, tick boxes and gRPC callbacks all run on the UI thread, so the
  registry's maps need no locking. The selection is the exception, because a background worker
  is the likeliest thing to ask "which nodes?". `isSelected` and `selectedNodes` are safe from
  any thread:
  - every access to the selected set is inside `synchronized (selected) { … }`. Only one thread
    at a time can be inside a block locked on the same object, so nobody reads the set while it's
    being changed. Every access needs the lock; a single unlocked read defeats it;
  - `selectedNodes()` returns a **copy** taken under the lock, so the caller can loop over it
    with no lock held while the user keeps ticking (looping over the live set while it changes
    throws `ConcurrentModificationException`);
  - nothing else runs while the lock is held, so there's nothing to deadlock on.

## 2.8.1 The pane: one row of actions

The plugin has **one pane**: the lists (nodes, waypoints, zones), with a row of icons above them.
An icon doesn't change the pane. It opens something next to it, like ATAK's own drawing button:

| Icon | Opens |
|---|---|
| Zones | the zone toolbar on the map (`ZoneToolbar.toggle()`) |
| Coverage | the coverage dialog for the **ticked** nodes as transmitters (`registry.selectedNodes()`, Part 4) |
| Examples | coverage with the transmitter at the map centre, and line of sight self → map centre |
| Settings | the plugin's Tool Preferences (`SettingsActivity.start(KEY, null)`) |

What applies to one node sits on that node's row: the tick box (selection), and the gear for its
equipment (4.2). Calls report in the **status strip** under the icons: progress while they run,
then the result or error. Its ✕ cancels a running call, or hides the strip when nothing is
running. To add an action, add one `ImageButton` (style `actionIcon`) to `main_layout.xml` and
one line in `LocalServicesPlugin.bindViews()`.

## 2.9 Where nodes come from: CoT → marker → map listener → Registry

A real plugin gets nodes from several places: your own device (the self marker, with equipment
details you set on it), PLI from other users running the plugin, and nodes the user places with
a marker tool. Make all of them go the same way, and let **only the map listener** put nodes in
the Registry:

```
 incoming CoT (other users' PLI) ─┐
 self: send equipment internally ─┼─▶ CoT handler ──▶ marker with the node tag + metadata
 user places a node (tool)  ──────┘   (keys on the                        │
                                       plugin's detail)                   ▼
                     ITEM_ADDED / ITEM_REFRESH / ITEM_REMOVED ──▶ map listener ──▶ Registry
                                                                                       │
                                                 landing pane, zone tools, services ◀──┘
```

- **The CoT handler only writes markers.** It turns the plugin's CoT detail into metadata on
  the marker (`NodeDto.KEY_IS_NODE`, `KEY_PROFILE`, `KEY_STATUS`, equipment…). It never calls the
  Registry, not even to "just update a field": as soon as it does, two places write nodes.
- **The map listener is the one entry point** (`itemListener` in `LocalServicesPlugin`). Every
  path ends as a tagged marker, so one listener covers them all. In this template, the demo nodes
  (`addSampleNodes`) stand in for the CoT handler: they tag a marker and add it, and that's all.

Why the map side and not CoT ingest:

- **Removals only show up there.** The user deletes a marker, ATAK's stale cleanup drops it, the
  plugin clears its group on unload: each fires `ITEM_REMOVED`, and none of them is a CoT message.
  A Registry fed from CoT ingest never loses nodes, and the list fills with ghosts.
- **The Registry always matches the map.** It holds a node exactly when there's a marker for it,
  so every node has a real marker, UID and position.
- **Threads.** CoT handlers run on a background thread; map events arrive on the UI thread.
  Feeding the Registry only from map events keeps it single-threaded (section 2.6).

Things to watch:

1. **Markers that exist before the listener does.** The self marker and markers restored from
   the last session can be added before the plugin registers its listener, so their
   `ITEM_ADDED` is missed. Right after registering, sweep the map once
   (`deepFindItems(key, "true")` in `onStart`), as `LocalServicesPlugin` does.
2. **Setting metadata directly doesn't fire an event.** A marker updated by a CoT message is
   refreshed by ATAK, so `ITEM_REFRESH` fires. Code that calls `setMetaString` on a marker itself
   (e.g. setting equipment on the self marker without going through CoT) must then call
   `item.refresh(mapView.getMapEventDispatcher(), null, getClass())`, or the Registry won't
   notice. The zone tools do exactly this after tagging a shape.
3. **Read node details from the marker on every refresh.** `Registry.onItem` calls
   `NodeDto.update()`, which re-reads profile and status from the marker's metadata. Add new
   fields the same way: tag the marker, read the tag in `update()`.

# Part 3: Following one call end to end

Here is what happens when you press **Generate** in the coverage dialog with "Run services on
device" ticked. One call from the plugin, and every process takes part.

1. **The dialog** builds a `CoverageRequest` (transmitters, area, radio, scale) and hands it to
   `coverage()` in `LocalServicesPlugin`.
2. **`propagation()`** returns a stub on `channel()`. The first time, `channel()` creates
   `GrpcChannels.local(...)` and keeps it; later calls reuse it. If you change mode or address,
   it shuts the old channel down and makes a new one.
3. **The call is made:**
   ```java
   propagation().withWaitForReady().withDeadlineAfter(10, TimeUnit.MINUTES)
           .coverage(request, new LongCall<CoverageRequest, CoverageUpdate>("coverage") { ... });
   ```
   It returns immediately.
4. **The channel connects** (first call only). Android starts the local services app, and
   `LocalServiceHost.onCreate()` builds the gRPC server with `PropagationService` registered,
   giving it an Elevation client on the in-process terrain server (2.6). Its `onBind()` hands back the
   connection point, and both sides run their `AllowPackages` checks. `withWaitForReady()` makes
   the call wait through all of this rather than fail.
5. **The request crosses to the services app** over Binder. gRPC runs
   `PropagationService.coverage(request, reply)` on a worker thread. It checks the request, then
   starts its own worker threads.
6. **The workers ask for terrain.** Each sends `BulkProfile` calls (batches of radial profiles)
   on the Elevation client: through the in-process server and over Binder, back into ATAK's
   process (`TerrainServiceIPC`). The TAK terrain service samples the profiles from its tiles;
   a tile it doesn't have yet is filled with one `createHeightmap` call (2.6).
7. **The workers run Longley-Rice** along each radial as its profile arrives. Meanwhile the
   service's own thread sends a `Progress` message every 250 ms, and the plugin's progress bar
   moves.
8. **The image.** When every radial is done, the service paints the PNG and sends it as the
   last message, with the scale and the timings, then `onCompleted()`.
9. **Back in ATAK,** `onNext(result)` runs on the UI thread: `CoverageMap` writes the PNG into a
   KMZ and has ATAK import it as an image overlay, and the scale appears bottom left. The status
   strip shows what it took.

In **remote** mode, the plugin's side is the same, except the channel is a network connection to
the real server, whose Propagation service uses the remote elevation service.

# Part 4: The services: coverage maps and equipment

## 4.1 Propagation: coverage maps (Longley-Rice)

`propagation.proto` has one rpc, `Coverage`: the signal received at every cell around one or
more transmitters, as a coloured image for the map. `PropagationService` (in `services-impl`)
implements it; the services app runs it on the phone, and the same class can run on a server.

```proto
rpc Coverage (CoverageRequest) returns (stream CoverageUpdate);

message CoverageUpdate {
  oneof kind {                 // each message is EITHER progress OR the result
    Progress progress = 1;
    CoverageResult result = 2;
  }
}
```

**Where it's started from:** the **Coverage** icon (the ticked nodes are the transmitters), or
**Examples → Coverage map, transmitter at map centre**. Both open the coverage dialog:

| Field | Default | |
|---|---|---|
| Frequency (MHz) | 433 | 20–20,000 (ITM's range) |
| Tx power (dBm) | 37 | 5 W |
| Tx / Rx antenna (m above ground) | 10 / 2 | |
| Range (m) | 10,000 | how far from each transmitter to model, max 100 km |
| Cell size (m) | 30 | pixel size and profile spacing; 30 m = DTED2's posts |
| Reliability (%) | 50 | the signal shown is reached this % of the time and locations; 90 is cautious |
| Scale: weakest / strongest (dBm) | −100 / −50 | below the weakest is transparent; the colours run between the two |
| Area | the transmitters' box widened by the range | or **Change area** for ATAK's Select Area tool |

The values are remembered for the ATAK session, so trying another area is: pan, Examples, Generate.
Ground (average), climate (continental temperate), polarisation (vertical), refractivity (301 N)
and confidence (50 %) are in the request with those defaults, but not in the dialog.

### How a map is made

```
 transmitter ──► radials: one profile every ~0.17° out to the range, a point every cell
                   │  BulkProfile, ~64 radials per call, 2–8 worker threads at once
                   ▼
                 TAK terrain service (in ATAK, 2.6): profiles from its tiles of ATAK's DTED
                   │
                   ▼
                 Longley-Rice along each radial: the loss to EVERY point on it, using the
                 radial up to that point as the path profile
                   │
                   ▼
                 image: each cell takes the nearest point on the nearest radial
                 dBm = Tx power + gains − loss; strongest transmitter wins; coloured
```

1. **Radials** (the method SPLAT! uses). Around each transmitter, enough radials that
   neighbouring ones are one cell apart at the range: 2π × range / cell (2,095 for 10 km at
   30 m), each with a point every cell (335 for 10 km). One profile per radial instead of one per
   cell cuts the terrain requests ~300×, and every point on a radial is still modelled over its
   own terrain.
2. **Terrain** comes from the Elevation service with `BulkProfile`, batched so each reply is a
   few MB, by several worker threads at once (2 to 8, by CPU count). The gRPC `Context` is
   carried onto the workers, so cancelling the coverage call cancels their terrain calls too.
   Points without elevation data take the last height before them (sea level at the start) and
   are counted in `no_data_points`.
3. **Longley-Rice** (`Itm.java`): NTIA's Irregular Terrain Model 1.2.2, point-to-point mode,
   ported line for line (same names as the reference C, so it can be checked against it). For
   each path it finds both radio horizons, measures the terrain's roughness (Δh), works out
   effective antenna heights, then blends line-of-sight, diffraction and troposcatter loss for
   the distance, and applies the reliability and confidence statistics. Terrain heights go in as
   MSL; ITM adds the earth's curvature itself. Within two cells of the transmitter, where a
   profile is too short to analyse, free-space loss is used.
4. **The image**: one pixel per cell (fewer if that would be over 2,048 pixels a side), in
   lat/lon over the area. For each pixel: distance and bearing to each transmitter, the loss at
   the nearest point of the nearest radial, then `Tx power + Tx gain + Rx gain − loss`. With
   several transmitters each pixel shows the strongest. Colours run dark purple (weakest) →
   magenta → orange → yellow (strongest), the "plasma" scale (`Colours.java`, and
   `CoverageLegend` draws the same stops); pixels below the weakest level, or out of range, are
   transparent.

**What comes back** (`CoverageResult`) besides the PNG and its bounds: the scale used (for the
legend), the % of in-range cells covered, and what it took: profiles and points fetched, ITM
calls, time waiting on terrain, time in ITM (both summed over workers), wall-clock time and the
number of workers. The status strip shows them, e.g.:

```
coverage -> 43% covered, 733x733 px, 8.0 s
2,095 profiles (701,825 pts), terrain 9.5 s, 697,635 ITM 33.0 s (6 workers)
```

That run (emulator, Mt Lofty near Adelaide, real SRTM 1" as DTED2, 10 km at 30 m) shows where
the time goes: **ITM itself, ~47 µs a call**, about three quarters of it; terrain the rest.
Bigger areas grow with the number of cells: 20 km at 30 m is 4× the cells, so ~4× the time. A
larger cell size is the quick lever (60 m: a quarter of the work). The service refuses jobs over
8 million ITM calls (`MAX_ITM_CALLS`, INVALID_ARGUMENT), which bounds both time and memory
(4 bytes a call).

**Checking it's believable:** with line of sight, ITM's loss is close to free space. At 10 km and
433 MHz that's 105 dB, so 37 dBm in gives about −68 dBm, the orange at the edge of the clear
western side of the Mt Lofty map. Behind ridges it drops by tens of dB, as diffraction should.

**What it doesn't model:** clutter (buildings, trees: ITM is terrain only; SRTM is a surface
model, so some is baked into the heights), antenna patterns (omni assumed), and anything inside
~1 km of the transmitter is outside ITM's validated range (it still answers; ITM flags it).

### Streaming, cancelling, big results

The rpc shows the three things a long job needs over gRPC:

- **Progress, then the result, on one call.** No job id and no polling: the service sends a
  `Progress` every 250 ms while the workers run, then the `CoverageResult`, then
  `onCompleted()`. The client tells them apart with `update.hasProgress()` /
  `update.hasResult()`. Only the rpc's own thread calls `onNext` (a `StreamObserver` must never be
  called from two threads at once); the workers just update counters.
- **Cancelling.** The ✕ in the status strip cancels the call: the plugin's `LongCall` is a
  `ClientResponseObserver`, whose `beforeStart(call)` hands over the call for
  `call.cancel(...)`. On the service, `isCancelled()` becomes true (as it does when the deadline
  passes or the client disconnects); the service stops its workers, and the cancelled `Context`
  stops their terrain calls. On a phone, work nobody is waiting for is battery wasted.
- **The 4 MB limit.** gRPC refuses to *receive* a message over 4 MB by default. The PNG travels
  as `bytes` in one message, so the plugin's channels raise their limit
  (`GrpcChannels.MAX_MESSAGE_BYTES`, 32 MB). Nothing changes on the server. Much bigger results
  would go in pieces (a `bytes chunk` in the `oneof`, sent several times).
- **Deadlines sized for the job:** 10 minutes for a coverage map, seconds for line of sight.
- **No `java.awt` on Android:** `Png.java` writes the PNG with only `java.util.zip`, so the same
  code runs on a server and the phone.

### The map overlay

`CoverageMap` writes the PNG into a KMZ (a KML `GroundOverlay` over the result's bounds) and has
ATAK's GRG importer import it, so ATAK draws it, lists it in Overlay Manager, and gives it its
own radial (delete, show/hide, transparency). Each new map replaces the last. The scale
(`CoverageLegend`) sits bottom left with the result's weakest/strongest labels.

- **Transparency carries over.** A new map starts at the transparency the user set on the old one
  with ATAK's radial slider. ATAK keeps that value in its GRG raster layer
  (`GRGMapComponent.getLayer()`), keyed by dataset name, which for a KMZ is the file name, and
  reads it only when drawing. So `CoverageMap.show()` reads the old map's value before deleting
  it, and sets it under the new file's name before the import starts. The value isn't kept
  across restarts (coverage is cleared on start anyway).

## 4.2 Equipment: a node's radios, live, from the equipment manager (AIDL)

Every node has equipment fitted, and each radio can be watched and set. That's the job of the
**equipment manager**: radio code that lives in this plugin's APK but runs in its own Android
service and process (`EquipmentManagerService`, `android:process=":equipment"`). If the radio
code crashes, only that process dies, never ATAK; Android starts it again the next time the
plugin binds. The plugin UI (in ATAK's process) talks to it over AIDL, not gRPC: it's on the
same device, in the same APK, and only needs small objects.

```
ATAK process                                   ":equipment" process (same APK)
EquipmentDialog ── EquipmentLink ──AIDL/Binder──► EquipmentManagerService ──► StandInRadios
     ▲  UI thread      │ binds, reconnects,          checks the caller,          (replace with the
     └─────────────────┘ catches RemoteException     passes status out           real radio code)
```

**The contract** (`app/src/main/aidl/.../equipment/`):

| Call | What it does |
|---|---|
| `getCapabilities(ids)` | each radio's settings: `RadioCapability` → `RadioSetting`s, each a **LIST**, a **RANGE** or a **BOOL** |
| `getStatus(ids)` | each radio now: connected, when it last reported, each setting's value (`RadioStatus`) |
| `apply(configs)` | `RadioConfig`s holding only the settings to change; all or nothing; returns null or why not |
| `register` / `unregister` | live `RadioStatus` pushed to an `IRadioStatusListener` |

Ids that aren't radios are simply left out, so the plugin sends every equipment id and never
decides what is a radio. Values travel as text ("45.125", "true"), so a list can hold numbers or
words. The key → value maps go over the wire as two string lists (`Values`): a `Bundle` or
`Parcel.writeMap` looks classes up by name when read, and inside ATAK's process the plugin's
classes come from a different class loader, so that fails.

**`EquipmentLink`** (the plugin side) is what makes the separate process safe to depend on:
every call can throw `RemoteException` (the process died) and is caught; on
`onServiceDisconnected` Android restarts the service and calls `onServiceConnected` again, which
re-registers and re-reads; on `onBindingDied` it binds afresh. Status arrives on a binder thread
and is posted to the UI thread; calls out run on a worker thread, never the UI thread. Nothing
is delivered after `close()`.

**The dialog** (the gear on a node's row; hidden if the node has no equipment):

```
● VHF manpack  rf01-vhf-radio-a                                   live
  Frequency (MHz)   Power (dBm)      Bandwidth (kHz)
  [45.125]          [37 → 40]        [25]
○ Mesh radio  rf01-mesh-radio                       disconnected, last seen 2 min ago
  [1350]            [0]              [1250]          ← greyed out
```

- One row per radio, one cell per setting, all on one screen. Each cell shows the radio's
  **live** value in ATAK's own button style.
- Tap a cell to change it: a LIST opens buttons, a RANGE a slider (both `Picker`, 4.3), a BOOL
  toggles. The change shows as `live → wanted`, highlighted, **until the radio reports the new
  value**, so the user sees a change land, not just that Apply was pressed.
- Apply ("Apply 2") sends one `RadioConfig` per changed radio with only what changed. If the
  manager refuses, its reason is shown and nothing is applied.
- Disconnected radios, and everything while the manager is down, are read-only. Edits not yet
  sent are kept across a manager restart.

**Where the ids come from:** the node feed puts them on the node's marker,
`marker.setMetaStringArrayList(NodeDto.KEY_EQUIPMENT, ids)`, with the other node details (2.9).

**Plugging in the real radio code:** replace `StandInRadios`, keeping its methods
(`capability`, `status`, `apply`, `shutdown`) and calling `onChange` whenever a radio's status
changes. Nothing in the plugin UI changes. The stand-in has a VHF radio (lists) and a mesh
radio (a power range) that starts disconnected and connects after 20 s; radios report every
5 s and take 1.5 s to show an applied change.

## 4.3 `Picker`: buttons for a list, a slider for a range

`ui/Picker` picks one value. The equipment dialog uses it:

```java
Picker<Double> power = Picker.slider(ctx, 0, 33, 1, current, v -> v + " dBm", v -> changed());
Picker<String> mode  = Picker.buttons(ctx, choices, "FM", v -> v, v -> save(v));
layout.addView(power.view());
double chosen = power.value();   // always one offered: the start value is matched to one
```

- **`buttons`** takes any list (numbers, words) and shows one button per item, up to 5 to a
  row (more split into even rows), with the chosen one selected. The second function is the
  button's label.
- **`slider`** moves in `step`s from min to max (a step of 0 gives 100 even steps), with the
  value beside it.
- `onChange` gets each new value the user picks. The value lives in the `Picker`, not the
  view, so the view can be taken out of a layout and put back.

The caller decides which to use from what the equipment manager sent: one `if` on whether a range came.

**It looks like ATAK** because it uses ATAK's own resources, as the SDK samples do
(`com.atakmap.app.R`). Buttons are ATAK's `darkButton` style, the one behind ATAK's own toggle
buttons, and the chosen one is drawn through `btn_gray`'s selected state. The slider is the
plain `SeekBar` ATAK's screens use, with ATAK's `tickmark` drawable when it has 20 steps or
fewer. ATAK's resource ids
only mean something in ATAK's context (in the plugin's context they'd point at the plugin's own
resources), so `Picker` always builds its views in ATAK's context. ATAK's `DiscreteSeekBar`
isn't used: ATAK itself doesn't use it, and it labels every tick, which doesn't work for a
0–100,000 range.

**The settings screen** (where the services run) is ATAK's Tool Preferences. **About
"deprecated":** Android deprecated `android.preference` in favour of AndroidX, but
ATAK's Settings screen is built on it, and ATAK 5.7 has no other way for a plugin to add
settings (the SDK's own samples use `PluginPreferenceFragment` too). So the plugin keeps to it,
and avoids the deprecated calls it doesn't need: values are read and written through ATAK's
`AtakPreferences`, not `PreferenceManager.getDefaultSharedPreferences`. One trap:
`android:dependency` in the plugin's preferences XML crashes ATAK, because
`PluginPreferenceFragment` moves the preferences into a new screen where the dependency can't be
found. The fragment greys the remote address out in code instead.

# Part 5: The files, one by one

```
LocalServicesTemplate/
├── build.gradle                  root: the Android Gradle plugin
├── settings.gradle               includes :app only (services: see includeBuild below)
├── services/                     THE SERVICES: their own build (the services team's repo)
│   ├── settings.gradle           two libraries, versioned together
│   ├── build.gradle              shared: version, Java 17, publishing
│   ├── services-proto/           THE CONTRACT -> com.example:services-proto (the plugin uses this)
│   │   ├── build.gradle          protobuf plugin config (lite), gRPC dependencies
│   │   ├── src/main/proto/       the raw .proto files     ← the real services' .proto files go here
│   │   │   ├── propagation.proto coverage maps (4.1)
│   │   │   └── elevation.proto   profiles, line of sight, heights, geoid (2.6)
│   │   └── src/main/proto-include/   import-only .proto files (1.4)
│   └── services-impl/            THE CODE -> com.example:services-impl (the services app runs this)
│       └── src/main/java/        the core service code    ← the real service classes go here
│           └── .../propagation/
│               ├── PropagationService.java   Coverage: radials, workers, the image (4.1)
│               ├── Itm.java                  Longley-Rice ITM 1.2.2, point-to-point
│               └── Colours.java, Png.java    the colour scale; a PNG writer without java.awt
├── services-app/                 THE LOCAL SERVICES APP: its own build and APK (2.2)
│   ├── settings.gradle           includeBuild('../services'): the services from source
│   ├── build.gradle              com.example.localservices, services-impl + grpc-binder
│   └── src/main/
│       ├── AndroidManifest.xml   LocalServiceHost (exported), VisibleToAtak (2.3), <queries> for ATAK
│       ├── aidl/.../localservices/  ITerrainHost, ITerrainServiceIPC: the terrain contract (2.6)
│       └── java/com/example/localservices/
│           ├── LocalServiceHost.java    runs the gRPC server; one line per service; child clients
│           ├── TakTerrain.java          holds ATAK's terrain registration; calls it (2.6)
│           ├── AllowPackages.java       only ATAK may connect (2.4)
│           └── VisibleToAtak.java       makes this app visible to ATAK (2.3)
└── app/                          THE PLUGIN
    ├── build.gradle              com.example:services-proto, grpc-binder + grpc-okhttp, minSdk 27
    ├── proguard-gradle.txt       keep rules for gRPC and protobuf (release builds)
    └── src/main/
        ├── AndroidManifest.xml   the equipment manager (":equipment")
        ├── aidl/com/example/localservices/  copy of the services app's terrain AIDL (2.6)
        ├── res/layout/main_layout.xml   the pane: action icons, status strip, lists (2.8.1)
        └── java/.../plugin/
            ├── LocalServicesPlugin.java     the plugin + the actions          (ATAK process)
            ├── GrpcChannels.java            local / remote channels           (ATAK process)
            ├── terrain/                     the TAK terrain service, all in ATAK's process (2.6)
            │   ├── TerrainService.java       implements TerrainServiceIPC: profiles, LOS, geoid
            │   ├── TileCache.java            small tiles, bilinear sampling, HAE + MSL
            │   ├── TakElevation.java         ATAK's createHeightmap / getElevation / geoid
            │   ├── TerrainLink.java          binds out to the services app and registers
            │   └── Geo.java                  geodesy: paths, great circles
            │                                tests: app/src/test/.../terrain/
            ├── coverage/                    coverage dialog, the map overlay and its scale (4.1)
            ├── equipment/                   the equipment manager (":equipment") and its dialog (4.2)
            │                                AIDL in src/main/aidl/.../equipment/
            ├── ui/Picker.java               list -> buttons, range -> slider (4.3)
            └── localsvc/
                └── AllowPackages.java       who may connect (GrpcChannels, equipment manager)
```

The generated gRPC code isn't in the tree, and it isn't generated by the plugin's build either.

**How the services reach the plugin and the services app.** `services/` stands in for the
services team's repo. Its build generates the lite code from the `.proto` files and publishes two
versioned libraries: `com.example:services-proto` (the generated code: the contract) and
`com.example:services-impl` (the service classes, which depend on services-proto). The plugin only
needs the contract:

```groovy
implementation 'com.example:services-proto:3.1.0'    // app/build.gradle
```

```
services build:  .proto ──protoc──► services-proto-3.1.0.jar ────────────┐
                 PropagationService, ... ──javac──► services-impl-3.1.0.jar ─┴─publish──► Maven repo
plugin build:                      Maven repo ──► app (services-proto only: no protoc, no service code)
services app:    ../services from source (includeBuild) ──► services-app (services-impl)
```

- **Where it's published:** `publishToMavenLocal` puts it in `~/.m2`, which the plugin's build
  already searches. That's enough on one machine. For a team, publish to a shared repository
  (Nexus, Artifactory, GitHub Packages) with
  `./gradlew -p services publish -PservicesRepoUrl=... -PservicesRepoUser=... -PservicesRepoPassword=...`,
  and add that repository to `app/build.gradle`.
- **Versions:** bump `version` in `services/build.gradle` on every `.proto` or service change,
  publish, then change the version in `app/build.gradle` to match. Always pin an exact version,
  never `+` or `latest.release`. Keep `.proto` changes wire-compatible (2.7): the installed
  services app may be older or newer than the plugin.
- **The protobuf runtime comes with it:** the library's `api` dependency on `grpc-protobuf-lite`
  brings `protobuf-javalite`, which is bundled into the plugin APK. ATAK 5.7.0 doesn't ship a
  Java protobuf runtime (its TAK Protocol code is native), so there's no version to match.
- **Working on both at once:** uncomment `includeBuild('services')` in `settings.gradle` (or
  pass `--include-build services`). Gradle then builds the services from source in place of
  the published library, so edits show up without publishing. Comment it out again before a
  release build, so the plugin is built against a published version.
- **Sources:** a sources jar is published too, including the generated code, so the IDE can show
  `PropagationGrpc`, `ElevationGrpc` and the messages from inside the plugin.

- **`services/services-proto/build.gradle`** holds the part that makes `.proto` files "just work":
  ```groovy
  protobuf {
      protoc { artifact = "com.google.protobuf:protoc:3.25.9" }          // the protobuf compiler
      plugins { grpc { artifact = "io.grpc:protoc-gen-grpc-java:1.84.0" } } // adds XxxGrpc
      generateProtoTasks {
          all().configureEach { task ->
              task.builtins { java { option 'lite' } }                    // Android-sized messages
              task.plugins { grpc { option 'lite' } }
          }
      }
  }
  ```
  Its dependencies are `api`, so they reach the plugin through the published library. Versions: gRPC
  1.84.0, and `protoc` 3.25.9, which matches the protobuf-javalite that gRPC 1.84 uses. It
  compiles at Java 17: the plugin, which TAK's signing pipeline builds, uses this library.
  `services-impl` doesn't go into the plugin, so it isn't tied to that pipeline (Part 6).
- **`PropagationService.java`, `Itm.java`:** see 4.1.
- **`TerrainServiceIPC.java`, `TerrainIpc.java`** (services-proto): the terrain service's
  contract as a Java interface on elevation.proto's messages, and its encoding over Binder (2.6).
- **`terrain/`** (`TerrainService`, `TileCache`, `TakElevation`, `TerrainLink`) and its tests:
  see 2.6.
- **`services-app/.../TakTerrain.java`:** holds ATAK's registration of the terrain service, and
  sends calls to it; `LocalServiceHost` serves it as the Elevation gRPC service in-process (2.6).
- **The terrain tests** (`app/src/test/.../terrain/`) start a **real** gRPC server and client
  *in memory* (gRPC's "in-process" transport) on your PC, and call the service exactly as the
  services app would. It's the fastest way to check service code; copy them for a new service.
- **`app/build.gradle`** depends on `com.example:services-proto` and adds the two transports:
  - `grpc-binder`: talks to the on-device services;
  - `grpc-okhttp`: talks to remote services over the network.

  It also sets `minSdkVersion 27`: grpc-binder needs Android 7.0, the terrain contract's `SharedMemory` 8.1.
- **`services-app/.../LocalServiceHost.java`** is the Android service in the services app.
  `onCreate()` builds the gRPC server (security policy plus services); `onBind()` returns its
  connection point; `onDestroy()` stops it. Add one `.addService(...)` and one
  `.servicePolicy(...)` line per service.
- **`AllowPackages.java`:** see 2.4. It's about 15 lines: it looks up the package name of the
  app on the other end and checks it against a list. One copy in each APK.
- **`TerrainLink.java`:** see 2.6. Started in the plugin's `onStart()`, stopped in `onStop()`.
- **`GrpcChannels.java`:** `local(...)` builds a Binder channel to the services app's
  `LocalServiceHost` (`SERVICES_PACKAGE`, `SERVICES_HOST`), and
  `remote("host:port")` builds a network channel. Both deliver callbacks on the UI thread.
  `remote` uses `usePlaintext()` (no encryption); add TLS before using it beyond a lab network.
- **`LocalServicesPlugin.java`** is the stock template plugin plus the demo pane:
  - `bindViews()` wires the action icons and the status strip (2.8.1);
  - `channel()` picks the local or remote channel; `propagation()` returns a stub on it;
  - `coverage()` is the streaming coverage call (4.1), with `LongCall` and `cancelRunning()`
    for progress and cancelling, and `showCoverage()` puts the result on the map;
    `lineOfSight()` calls the TAK terrain service directly (2.6);
  - `onStart()` creates the `TerrainService` (tile cache on or off from the settings, watched for
    changes) and starts `TerrainLink`;
  - `onStop()` stops `TerrainLink` and shuts the channel down.
- **`proguard-gradle.txt`:** release builds of ATAK plugins rename classes. gRPC looks some of
  its own classes up by name, and protobuf-lite reads message fields by name, so both get keep
  rules.

# Part 6: Plugging in the real services

1. **Copy the `.proto` files** into `services/services-proto/src/main/proto/`. If they `import`
   each other, keep their folder structure, so that `import "common/types.proto";` finds
   `services-proto/src/main/proto/common/types.proto`.
2. **Build** (`./gradlew -p services compileJava`). Fix any errors in the `.proto` files
   themselves first. If you get `Import "google/protobuf/descriptor.proto" was not found`, move
   the file that defines the custom options into `src/main/proto-include/` (see 1.4).
   Then **publish** (`./gradlew -p services publishToMavenLocal`). That's all remote mode needs:
   you can now call the real server from the plugin (step 5).

   If the services team builds and publishes this library from their own repo, these first
   steps happen on their side: you only set the version in `app/build.gradle`.
3. **For on-device mode, copy the core service classes** (the ones that
   `extend XxxGrpc.XxxImplBase`, and what they use) into `services/services-impl/src/main/java/`
   as source. Then:
   - **Remove Spring:** `@GrpcService`, `@Service`, `@Autowired`, `@Value`, and anything that
     imports `org.springframework`.
   - **Pass dependencies in through the constructor.** Where Spring used to inject things, the
     class now receives them as `new XxxService(repo, config)`.
   - **Replace databases and other servers** with phone versions behind the same interface: in
     memory first, SQLite if data must survive restarts.
   - **Fix any full-protobuf-only code** (see 1.4); the compiler points to it.
   - **Java version:** this code runs only in the services app, not the plugin, so it isn't held
     to the plugin's Java 17 by TAK's pipeline. Raising `sourceCompatibility` in
     `services/build.gradle` is up to you, but the *phone* decides which Java library APIs exist:
     avoid ones the oldest supported Android lacks (`java.awt`, `javax.imageio`, and on Android 7
     `String.isBlank()`, `List.of()`, `List.getFirst()`). services-proto must stay at Java 17 (the
     plugin uses it).
   - **Need ground elevation?** Take an Elevation client in the constructor, as on the server;
     in `LocalServiceHost`, pass `ElevationGrpc.newBlockingStub(terrain)` (2.6), as `PropagationService` does.
4. **Register each service** in `services-app/.../LocalServiceHost.onCreate()`:
   ```java
   .servicePolicy(TracksGrpc.SERVICE_NAME, atak)
   .addService(new TracksService(new InMemoryTrackStore()))
   ```
5. **Call it from the plugin:** `TracksGrpc.newStub(channel)`. Reuse the same channel; one
   channel serves every service on that server.
6. **Write a PC test** with an in-process server, as the terrain tests do (Part 5).
7. **If the team's own propagation service replaces this one:** delete `propagation.proto`,
   `PropagationService`, `Itm`, `Colours`, `Png` and their `LocalServiceHost` lines, and point
   the plugin's `coverage()` at their rpc. (The radios' stand-in is `StandInRadios`, 4.2.)
8. **Rename:** the libraries (`group` in `services/build.gradle`, the project names in
   `services/settings.gradle`; keep them equal to the artifact names, which `includeBuild`
   relies on) and the services app's `applicationId`, with `GrpcChannels.SERVICES_PACKAGE` to
   match. Publish, and update the dependencies in `app/build.gradle` and
   `services-app/build.gradle`.

After that, every services change is: bump `version`, publish, update the version in
`app/build.gradle`, and rebuild and reinstall the services app.

**Signs a service shouldn't run on the phone yet** (leave it remote-only):
- it needs another server (a database server, a message broker);
- it runs Python or native tools;
- it needs a GPU or a lot of memory.

# Part 7: Building, testing, and trying it on a device

```bash
./gradlew -p services build publishToMavenLocal   # build the services, publish services-proto
./gradlew testCivDebugUnitTest    # the plugin's PC tests (terrain service, pickers)
./gradlew -p services-app installDebug      # build and install the local services app
./gradlew assembleCivDebug        # APK: app/build/outputs/apk/civ/debug/
./gradlew assembleCivRelease      # release APK - test this before fielding
```

On a device:

1. Install ATAK CIV 5.7.0, the local services app (`installDebug` above, or
   `adb install services-app/build/outputs/apk/debug/local-services-app-debug.apk`) and the
   plugin's debug APK, and load the plugin from ATAK's plugin manager.
2. Open the pane (toolbar button). "Run services on device" is ticked.
3. Load elevation data for an area into ATAK (DTED2 in `/sdcard/atak/DTED/`), pan there, and run
   **Examples → Coverage map** with the defaults. The progress bar runs, then the map appears with
   its scale bottom left, and the status strip shows the coverage % and the timings (4.1). Run
   it again and press the ✕ part-way: the strip shows `CANCELLED` and the service stops.
4. Check the services app's process and the logs:
   ```bash
   adb shell ps -A | grep com.example.localservices   # appears after the first local call
   adb logcat -s LocalServiceHost TakTerrain TerrainLink   # "... started", "... registered"
   ```
5. Run **Examples → Line of sight**: it reports clear or blocked
   between the self marker and the map centre. Force-stop the services app
   (`adb shell am force-stop com.example.localservices`) and run it again: it still works, as it
   doesn't use the services app: the terrain service is in ATAK. When the services app starts
   again, `TerrainLink` registers with it again (`adb logcat -s TerrainLink`).
6. In the plugin's settings, untick "Run services on device" and enter a real server's
   `host:port` to run the same coverage call remotely.

**Debugging the service code:** in Android Studio, choose *Run → Attach Debugger to Android
Process* and pick `com.example.localservices`. Breakpoints in
`PropagationService` then work as usual.

# Part 8: Troubleshooting

| You see | Likely cause / fix |
|---|---|
| `Could not find com.example:services-proto:x.y.z` | That version hasn't been published where the plugin looks. Run `./gradlew -p services publishToMavenLocal`, or check the version in `app/build.gradle` matches `services/build.gradle` (Part 5). |
| Service changes don't show up in the plugin | The plugin uses the published library, not `services/` source. Bump the version and publish, or use `includeBuild('services')` while developing (Part 5). |
| `PERMISSION_DENIED` on local calls | A security check refused the connection (2.4). For another ATAK build, add its package name to `ATAK_PACKAGES` in the services app's `LocalServiceHost`. If you renamed the services app, update `GrpcChannels.SERVICES_PACKAGE`. |
| `UNAVAILABLE` or `DEADLINE_EXCEEDED` on local calls, and `LocalServiceHost` never logs | The services app isn't installed, or ATAK can't see it (2.3): check `VisibleToAtak` is in its manifest, and `adb shell dumpsys package queries` for ATAK. |
| `UNAVAILABLE` or `DEADLINE_EXCEEDED` on local calls, and `LocalServiceHost` logs an error | The server didn't start: see the log. |
| Elevation calls: `UNAVAILABLE: no terrain` | The terrain service isn't registered with the services app (2.6): ATAK or the plugin isn't running, or `TerrainLink` couldn't bind. Check `adb logcat -s TerrainLink TakTerrain`. |
| Line of sight `NO_DATA`, or `has_data: false` everywhere | ATAK has no elevation data there. Load DTED/SRTM for the area. |
| Elevation calls slow the first time over an area | Each new tile is filled from ATAK (one `createHeightmap`). With the tile cache off, every profile is a `getElevation` call (~10 ms each). |
| `UNAVAILABLE` on remote calls | Wrong `host:port`, the server is down, or the network blocks the port. |
| `UNIMPLEMENTED` | The service isn't registered (`addService` missing), or the plugin and the service were built from different `.proto` versions (check the `services-proto` version against the server's, or the installed services app's, 2.7). |
| Works in debug, fails in release | A ProGuard keep rule is missing for a library that looks classes up by name; add it in `app/proguard-gradle.txt`. |
| Build error in generated code or in a service class mentioning descriptors, `JsonFormat` or `Any` | Full-protobuf-only features (1.4). |
| `RESOURCE_EXHAUSTED: ... larger than max` | A reply is over the channel's size limit. Raise `MAX_MESSAGE_BYTES` in `GrpcChannels` (4.1). |
| A long calculation fails with `DEADLINE_EXCEEDED` | The deadline is shorter than the job. Size it for the job (4.1). |
| Coverage: `INVALID_ARGUMENT: too much to model` | Over 8 million cells along radials. Use a larger cell size, a shorter range or fewer transmitters (4.1). |
| Coverage map all one colour, or `no_data_points` high | Little or no elevation data under the area: ATAK has none loaded there (points without data count as sea level). |
| Callbacks freeze the pane | Heavy work in `onNext`. Callbacks run on the UI thread, so move the work to a background thread. |

# Glossary

- **gRPC:** a way to call functions on another program as if they were local. It uses protobuf
  for the data and HTTP/2 (or, here, Binder) to carry it.
- **Protocol Buffers (protobuf):** the language of `.proto` files, and the compact binary format
  the data travels in.
- **`.proto` file:** defines services (functions) and messages (data). It's the contract both
  sides are generated from.
- **`protoc`:** the protobuf compiler. It turns `.proto` into Java; the Gradle plugin runs it
  for you.
- **Message:** a generated, immutable data class, built with `newBuilder()...build()`.
- **rpc:** one function in a service.
- **ImplBase:** the generated server base class your service extends.
- **Stub:** the generated client object you call methods on.
- **Channel:** a connection to a server. Create it once, reuse it, and shut it down when done.
- **StreamObserver:** receives results: `onNext` (a result), `onError` (a failure),
  `onCompleted` (finished).
- **Streaming rpc:** a call where one side sends many messages over time.
- **`oneof`:** a set of fields of which each message carries exactly one; used to send
  progress, info and results down one stream.
- **`bytes` / `ByteString`:** protobuf's raw binary type and its Java class.
- **Cancel:** the client ending a call early (`ClientCallStreamObserver.cancel`); the server
  sees `isCancelled()`.
- **Status / status code:** gRPC's error information (`NOT_FOUND`, `UNAVAILABLE`, ...).
- **Deadline:** gRPC's timeout (`withDeadlineAfter`).
- **Wait-for-ready:** wait for an unreachable server instead of failing immediately
  (`withWaitForReady`).
- **Binder:** Android's built-in way for processes to talk to each other.
- **grpc-binder:** gRPC carried over Binder, used for the on-device services.
- **grpc-okhttp:** gRPC carried over the network, used for remote services.
- **Protobuf lite:** the smaller protobuf flavour recommended for Android (1.4).
- **Local services app:** the separate APK (`services-app/`, `com.example.localservices`)
  where the on-device services run, outside ATAK.
- **TerrainServiceIPC:** the terrain service's contract (services-proto), carried over Binder
  between ATAK's process, where the plugin hosts the terrain service, and the services app (2.6).
- **Longley-Rice / ITM:** the Irregular Terrain Model: radio path loss over a terrain profile (4.1).
- **Radial:** a profile from a transmitter straight out to the range; coverage uses one per
  fraction of a degree and models every point on it (4.1).

**Changes from the stock `samples/plugintemplate`:**
- package renamed to `com.atakmap.android.localsvctemplate.plugin`;
- `compileSdk 34` (36 fails to configure on this machine; 34 matches the other plugins here);
- `minSdkVersion 27`;
- `services` build added (standalone; publishes `com.example:services-proto` and
  `com.example:services-impl`), and the plugin depends on the published `services-proto`;
- `services-app` added: the local services as their own APK;
- `testImplementation junit` added (the stock template's own test doesn't compile without it);
- gRPC and protobuf keep rules added to `app/proguard-gradle.txt`.
