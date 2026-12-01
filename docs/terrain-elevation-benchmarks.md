# Terrain service: ATAK `getElevation` vs a tile cache

Why the TAK terrain service builds path profiles from cached tiles filled with
`ElevationManager.createHeightmap`, instead of asking ATAK's `getElevation` for every profile.

## Summary

- ATAK's batch `getElevation` costs **about 8–10 ms per call, whatever its size**, plus ~0.8 µs
  per height. Asking for 1 point costs about as much as asking for 1,000.
- A height from a tile already in memory costs **~0.3 µs**, with almost no cost per call.
- Loading a tile (512 × 512 heights, ~16 × 13 km) with one `createHeightmap` call costs
  **~100–160 ms**, once, and is then reused by every profile in that area.
- For a 20 × 20 km coverage job, profiles from tiles were **20–52× faster** once the tiles were
  loaded, and **8.6× faster** including loading them. A profile to every cell drops from **~82
  minutes to ~1.6 minutes**.
- The heights are the same either way: max difference **0.0001 m** over 516,000 compared heights
  (float rounding).
- `createHeightmap` fills a tile **3.5–5× faster** than `getElevation` over the same points, with
  identical heights.

## The question

Services computing coverage (Longley-Rice) ask the terrain service for many path profiles: the
terrain heights every ~30 m along the line between two points. There are two ways to answer:

| | A. ATAK direct | B. Tile cache |
|---|---|---|
| Per profile | one `ElevationManager.getElevation(points)` call | find the tile each point falls in; if a tile isn't in memory, fill the whole tile with one `createHeightmap` call and keep it; calculate each point's height from the 4 surrounding values |
| ATAK called | once per profile, always | once per tile, the first time anything needs it |

Both work out the same points along the line (not timed, since it's identical). Only getting the
heights is timed.

## What a tile is

- One square of a worldwide grid of heights, one point every **1″** (1 arcsecond = 1/3600°;
  ~30.9 m north–south, ~25 m east–west at 35° latitude).
- **512 × 512 points** = 262,144 heights = **1 MB** of floats, covering 511″ square
  (~15.8 km north–south, ~13 km east–west at 35°). Neighbouring tiles share their edge points.
- Edges on whole arcseconds, so with DTED2 (below 50° latitude) every tile point **is** a DTED2
  post: the cached values are the raw DTED heights (converted to height above the ellipsoid).
- Filled by one `createHeightmap` call over the tile's bounds. The spacing comes from the bounds
  and the point count: (east − west) / (cols − 1) = 511″ / 511 = 1″.
- A profile point is then interpolated (bilinear) from the 4 tile values around it, the same
  calculation ATAK does on DTED itself. That single interpolation is needed either way, because
  profile points rarely land on posts.

## Test setup

- **ElevationTest** plugin (`plugins/ElevationTest`), timing inside ATAK's process.
- ATAK CIV 5.7.0 on an x86_64 **Android emulator**, airplane mode on, so local data only.
- **Four synthetic DTED2 cells** (35–37°N, 138–140°E; real DTED2 file format and size), centred
  on 36°N 139°E so tests cross DTED cell boundaries.
- Tile cache: 512 × 512 tiles at 1″, filled with `createHeightmap` (`HighestResolution`), ATAK's
  streamed online sources left out.

## Results

### 1. Cost of one `getElevation` call against its size

Points along a 14 km line; tiles already loaded; medians.

| Points in the call | ATAK `getElevation` | Tiles | Tiles faster by |
|---|---|---|---|
| 1 | 7.8 ms | 0.012 ms | 654× |
| 2 | 9.6 ms | 0.017 ms | 574× |
| 10 | 9.6 ms | 0.039 ms | 242× |
| 100 | 9.1 ms | 0.29 ms | 32× |
| 335 (10 km profile) | 9.7 ms | 0.90 ms | 11× |
| 1,000 | 10.6 ms | 0.95 ms | 11× |
| 10,000 | 22.6 ms | 3.3 ms | 7× |
| 100,000 | 88.5 ms | 27.4 ms | 3× |

ATAK's cost is roughly **8–10 ms per call + ~0.8 µs per height**. The gap is largest for the
request sizes profiles actually have (a few hundred points).

### 2. A 20 × 20 km coverage job (a point every 30 m, 444,889 cells)

| Profiles | ATAK direct | Tiles: first time in the area | Tiles: already loaded |
|---|---|---|---|
| 1,440 radials (540,832 heights; 335–473 points each) | **17.8 s** (12.4 ms each) | **2.1 s** (6 tile fills = 1.8 s of it) | **0.89 s** (0.62 ms each) |
| 20,000 point-to-cell profiles (5.1 million heights; 2–473 points each) | **220 s** (11.0 ms each) | — | **4.2 s** (0.21 ms each) |
| Every cell, scaled up (444,889 profiles) | **~82 minutes** | — | **~1.6 minutes** |

Speed-up: **8.6×** for the radials including loading the tiles, **20×** with tiles loaded,
**52×** for the point-to-cell profiles.

*Radial:* one profile per bearing from the transmitter to the edge of the area (here every 0.25°),
with each cell read off its nearest radial. *Point to cell:* one profile from the transmitter to
every cell.

### 3. Very large requests: 10 profiles × 100,000 points (0.14 m spacing along 14 km)

| | Per profile | Per height |
|---|---|---|
| ATAK `getElevation` | 290 ms | 2.9 µs |
| Tiles, already loaded | 38 ms | 0.38 µs |

**7.7× faster** with tiles loaded, **2.1×** including loading. Spreading ATAK's fixed cost over
100,000 points narrows the gap but doesn't close it.

### 4. Filling a tile (512 × 512 = 262,144 heights)

| Method | Per tile |
|---|---|
| **`createHeightmap`** | **~100–160 ms** (~0.4 µs per height) |
| `getElevation` over the tile's points | ~400–620 ms (~1.8–2.4 µs per height) |

`createHeightmap` lays out the points and samples in native code, with no Java `GeoPoint`
objects. It's 3.5× faster on tiles that cross several DTED cells, ~5× within one.

### 5. Scattered points (10,000 and 100,000 random points per request)

| | 10,000 points | 100,000 points |
|---|---|---|
| ATAK, one batch call | 29–78 ms | 103–290 ms |
| Tiles, loaded | ~2.8 ms | 25–38 ms |
| Tiles, first time (points over 5 × 5 tiles, 25 fills) | ~3.0 s | ~3.3 s |

Once loaded, the tiles are 4–25× faster. But a single request over a lot of ground that isn't
loaded yet is much slower with tiles. That case only matters if requests keep landing on new
ground.

## Why the tiles are faster

Every batch `getElevation` call, from ATAK's engine source:

1. copies the points out of Java `GeoPoint` objects into a native array (JNI);
2. builds a query for their bounding area and asks **every** registered elevation source for
   data covering it;
3. has each DTED source find the overlapping cell files, open them, and **read the needed blocks
   of those files**;
4. interpolates each point from 4 posts and **computes the geoid for each point** (DTED is
   MSL; ATAK returns HAE);
5. copies the results back to Java.

Steps 2–3 happen on **every call**, even when the next call wants the same ground. That's the
~8–10 ms.

The tile cache pays for all of that **once per tile**. In the 20 × 20 km test, 6 tile loads
(1.8 s) served 21,440 profiles and 5.7 million heights, where ATAK direct made 21,440 calls and
paid the fixed cost each time (~200 s in setup alone). After loading, each height is 4 reads from
an array in memory and a weighted average: ~0.3 µs.

Analogy: `getElevation` goes to the library for every fact, even one fact. The tiles photocopy
the chapter once and read from the desk.

## How the results were checked

- **Same answers:** 515,933 heights (every 10th point-to-cell profile) compared point by point,
  max difference **0.0001 m**, no NaN mismatches. Checksums over all 5.7 million heights agree to
  about 3 parts in 10 billion. Tiles store 32-bit floats; ATAK returns 64-bit doubles.
- **Same work timed:** the same points, the same process and thread. ATAK direct includes
  building its `GeoPoint`s (its API requires them). Tile loading is reported separately.
- **Consistent across tests:** single points, batches, scattered points, profiles, large and very
  large requests all show the same pattern, ~8–10 ms per ATAK call and ~0.3 µs per height from
  tiles.
- **It behaves as a fixed cost per call should:** the gap is biggest for small calls (654× at 1
  point) and smallest for huge ones (3× at 100,000 points).

## Resolution: no finer than the data

- DTED2 has one measured height every ~30 m. Profile points between posts are interpolated from
  the same 4 posts; finer spacing adds points but no terrain information.
- Longley-Rice takes the terrain's irregularity and obstacles from the posts, so it gains
  nothing from finer profiles, while cost grows with the number of points (and each profile point
  is ~50 bytes in the gRPC reply).
- Match profile spacing to the data: **~30 m for DTED2, ~90 m for DTED1**. A 100,000-point
  profile at 30 m would be ~3,000 km long; realistic profiles are a few hundred to a few thousand
  points (10 km ≈ 335, 20 km ≈ 670, 100 km ≈ 3,300).

## What this leaves out

- **The gRPC call from the services to the terrain service** (~1 ms per request over Binder,
  measured separately; throughput levels off around 900 requests/s). Both approaches pay it. Per
  single profile, end to end, that's **~1.2 ms with tiles against ~12 ms direct (~10×)**. For
  many profiles, the number of requests then matters most: radial profiles and `BulkProfile`
  batches cut it dramatically.
- **Device differences:** these are emulator numbers (desktop CPU and storage). A phone will be
  slower overall; the per-call overhead that drives the gap is the same.
- **Synthetic terrain:** real DTED with voids or mixed datasets may change the absolute times,
  not the pattern.

## When ATAK direct is the better choice

A single profile in an area nothing else will touch: one `getElevation` call (~10 ms) beats
loading 2–3 tiles (~0.3–0.5 s). Coverage work asks for thousands of profiles in one area, which
is where the tile cache wins.

## Reproducing

Install ElevationTest in ATAK, put DTED2 for the area in `/sdcard/atak/DTED/`, enable the plugin,
then:

```bash
B="adb shell am broadcast -a com.atakmap.android.elevationtest.RUN --ef lat 36.0 --ef lon 139.0"
$B --ez sweep true                                              # 1. call size sweep
$B --ez scaleTests true --ei cells 20000 --ef areaKm 20         # 2. 20 x 20 km coverage job
$B --ez denseTests true --ei points 100000 --ei profiles 10     # 3. very large requests
$B --ez pointTests true --ei points 100000                      # 4/5. tile fills, scattered points
adb logcat -s ElevationTest                                     # results
```
