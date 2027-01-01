# oStella

`oStella` is a Java service that fetches osu! data and exposes simple HTTP endpoints for status,
multiplayer info, and rendered osu! images.

It is the backend for [Seira](https://github.com/BotSeira/SeiraCore) bot,
and also provides a standalone API for other clients to consume.

Image endpoints also return JSON when requested with `Accept: application/json`.
See [response formats and supported endpoints](docs/image-responses.md).

## What You Get

- PNG score panels for best and recent scores, beatmap, beatmapset, and so on!
- PNG score analysis for a specific score
- PNG beatmap PP+ composition and hit-object pattern analysis
- PNG player comparison leaderboard endpoint (`/maplb`, `/leaderboard`)
- Replay video orchestration for solo and multiplayer showcases via a separate osuRenderer service (`/replay`)
- Current multiplayer room info endpoint (`/mp`)
- Current daily challenge endpoint (`/daily`)
- Health endpoint (`/status`)
- Automatic OAuth token renewal for osu! API

Here are some demo:

### Best-of-N

<img width="800" alt="image" src="https://github.com/user-attachments/assets/a10742b8-148d-4fab-90b3-3ecd6882e2ae" />

### Beatmap Card

<img width="400" alt="image" src="https://github.com/user-attachments/assets/41f36596-94c7-4407-af82-490efccf6704" />

### Group Leaderboard

<img width="400" alt="image" src="https://github.com/user-attachments/assets/cbc361a4-61e0-440d-908e-f1d52009373e" />

### Score Card

<img width="400" alt="image" src="https://github.com/user-attachments/assets/c3ac7fde-adea-427b-be0a-9871a45ca8ad" />

### Score Analysis

<img width="400" alt="image" src="https://github.com/user-attachments/assets/024fe6b2-c10a-4c9e-aefc-9c784826a9b7" />

### Miss Analysis

<img width="400" alt="image" src="https://github.com/user-attachments/assets/dd9ab809-b7aa-44b2-a749-8a841781b30c" />

### Beatmapset Card

<img width="400" alt="image" src="https://github.com/user-attachments/assets/2bb887d6-5fff-429b-b39e-963235ec463e" />

### Replay Video

<img width="400" alt="image" src="https://github.com/user-attachments/assets/1a2b993d-f9c5-481f-97eb-30613d3192f7" />
<img width="400" alt="image" src="https://github.com/user-attachments/assets/45946964-7dd6-4f8a-a346-a83be0b00803" />

## Prerequisites

- JDK 25
- Maven 3.9+
- osu! OAuth app credentials (`client_id`, `client_secret`)
- One or more reachable osuRenderer workers when replay video endpoints are enabled

## Quick Start

Local administration commands are documented in [docs/console.md](docs/console.md). Runtime output is handled by Log4J2
and interactive input by JLine.

1. Copy default config file in the project root.
2. Install Playwright dependencies if not already present.
3. Launch the app.
4. Call an endpoint.

### 1) Create `config.yml`

The default config file is generated as `config.yml` when you first start the service.
You can also copy the example config from [ostella-example-config.yml](/src/main/resources/ostella-example-config.yml)

To show the performance+ skill breakdown in score analysis images and enable beatmap analysis, set
`performancePlus.endpoint` to the calculator's API base URL (for example,
`http://localhost:5000/api`). No other performance+ setting is required.

### 2) Install Playwright Dependencies

```shell
mvn exec:java -e -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install-deps"
```

### 3) Launch

```shell
mvn -U clean compile exec:java
```

### 4) Call an Endpoint

```shell
curl "http://localhost:8721/bp?u=12345678&n=20" --output best_of_20.png
```

## Endpoints

Base URL: `http://localhost:<OSTELLA_PORT>`

Most JSON endpoints return: `{"success": boolean, "message": string, "data": object}`.
Array results are wrapped as `{"data":{"result":[...]}}` instead of being placed directly in `data`.
Image endpoints return PNG bytes. Replay download returns `video/mp4`.

When `ostella.token` is configured, every request must include
`Authorization: Bearer <ostellaToken>`. Endpoints that need a player's osu! OAuth
credential use the separate `X-Osu-Authorization: Bearer <osuAccessToken>` header;
the player credential must not replace the oStella service header.

### Beatmaps

| Method | Path                                 | Purpose                         | Params / POST Body                                 | Response |
|--------|--------------------------------------|---------------------------------|----------------------------------------------------|----------|
| GET    | `/beatmaps/lookup`                   | Resolve beatmap IDs             | See section below                                  | JSON     |
| GET    | `/beatmaps/{beatmapId}`              | Beatmap card image              | path `beatmapId` (+ optional query param `mod`)    | PNG      |
| GET    | `/beatmaps/{beatmapId}/analysis`     | PP+ and object-pattern analysis | path `beatmapId` (+ optional query param `mod`)    | PNG      |
| POST   | `/beatmaps/{beatmapId}/leaderboards` | Compare players on one beatmap  | path `beatmapId` + POST Body `{"uids":[user ids]}` | PNG      |

### Beatmapsets

| Method | Path                                   | Purpose                  | Params / POST Body                                                                                                                           | Response |
|--------|----------------------------------------|--------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|----------|
| GET    | `/beatmapsets/lookup`                  | Resolve beatmapset IDs   | See section below                                                                                                                            | JSON     |
| GET    | `/beatmapsets/search`                  | Search beatmapsets       | `q` (search keyword), optional `status` (`s`: `any`/`leaderboard`/`ranked`/`qualified`/`loved`/`pending`/`wip`/`graveyard`), optional `sort` | JSON     |
| POST   | `/beatmapsets/search/batch`            | Match cached ranked sets | `{"queries":[{"title":"Song","artist":"Artist"},"Song"]}`                                                                                    | JSON     |
| GET    | `/beatmapsets/{beatmapsetId}`          | Beatmapset card image    | path `beatmapsetId`                                                                                                                          | PNG      |
| GET    | `/beatmapsets/{beatmapsetId}/download` | Download beatmapset      | path `beatmapsetId`                                                                                                                          | OSZ      |

#### Local music matching

`POST /beatmapsets/search/batch` searches SQLite without calling osu!'s search API.
The existing `GET /beatmapsets/search` remains an online keyword search.

- Supply 1–100 queries. Each query is a title string or an object with `title` and optional `artist`.
  Present fields must be nonblank strings with at most 256 characters and nonempty normalized text.
  Literal strings are titles, not osu! search expressions.
- Results are under `data.result`, in input order (including duplicates and unmatched queries).
  Each result contains `title`, optional `artist`, `status`, `matches`, and `truncated`.
  A match contains `beatmapset` metadata, a heuristic `score` (not a probability), `reason`, and `exact`.
- Only cached `ranked` sets are eligible. Both ordinary and Unicode title/artist forms are indexed.
  `matched` means at least one exact normalized title-and-artist pair; multiple sets can represent the same song.
  `ambiguous` means candidates require review; `no_match` means none qualified within the searched cache.
- Title-only queries, similar artist spellings, shared artist credits, and TV-size/short-version variants require
  review.
  A complete artist phrase may occur inside a longer credit in either direction, for example
  `ABC` and `ABC DEFG`. These return `shared_artist_credit_requires_review`, below exact pairs
  but above spelling-only matches. Matching requires phrase boundaries; arbitrary substrings do not qualify.
  Remix, live, cover, and other qualifiers remain significant. This version does not perform arbitrary fuzzy title
  search.
  Popularity orders otherwise equal matches; it is not evidence that two songs are identical.
- Retrieval examines at most 500 candidates and returns at most 50 matches per query.
  `truncated` signals that either bound was exceeded, so the response may be incomplete.

The existing JSON cache is imported at startup, and `import-set-json` repeats the import manually.
Imports process 250 sets per transaction, skip malformed/incomplete files with log warnings, and use
file modification times as observation times. Earlier batches remain committed if a later database write fails;
rerunning is safe. Older observations cannot overwrite newer rows. `updated_at` records local observation time,
not osu!'s upstream modification time. Existing schemas and normalized keys migrate automatically at startup.

New beatmapset JSON cache writes also update SQLite. Cached JSON is reused for 24 hours for ranked sets,
or 1 hour for other statuses; normal cache fetches and enabled `autocache beatmapset-json on` refresh expired entries.
Automatic caching still discovers sets through cached users' best scores; it does not download the entire ranked
catalogue. SQLite metadata remains available when JSON cache files are cleared, and matching itself does not
refresh stale rows. A missing match may indicate incomplete catalogue coverage.

### Scores

| Method | Path                                             | Purpose                                                            | Params / POST Body                                      | Response   |
|--------|--------------------------------------------------|--------------------------------------------------------------------|---------------------------------------------------------|------------|
| GET    | `/scores/lookup`                                 | Resolve score IDs                                                  | See section below                                       | JSON       |
| GET    | `/scores/random`                                 | Get a random score                                                 | `min_rank`                                              | JSON       |
| POST   | `/scores/random/users`                           | Get a random score from given users                                | POST Body `{"uids":[user ids]}`                         | JSON       |
| GET    | `/scores/{scoreId}`                              | Score card image                                                   | path `scoreId`                                          | PNG        |
| GET    | `/pp/calculators`                                | List configured PP calculators                                     | None                                                    | JSON       |
| GET    | `/scores/{scoreId}/recalculate`                  | Compare difficulty and performance for a passed osu!standard score | path `scoreId`, query `version`, optional `baseVersion` | PNG / JSON |
| GET    | `/scores/{scoreId}/analysis`                     | Score analysis card image                                          | path `scoreId`                                          | PNG        |
| GET    | `/scores/{scoreId}/highlight`                    | 20s highlight range of a score                                     | path `scoreId`                                          | JSON       |
| GET    | `/scores/{scoreId}/misses`                       | List the misses of the score                                       | path `scoreId`                                          | JSON       |
| GET    | `/scores/{scoreId}/misses/{missIndex}/visualize` | Visualize misses                                                   | path `scoreId` `missIndex`                              | PNG        |

Configure each entry in `ppCalculators` with a unique integer `id`, unique `name`, `description`,
`date` (YYYYMMDD), full 40-character Git `commit`, working directory `path` and launch command `cmd`.
`GET /pp/calculators` returns the first five fields in `data.result`. SeiraCore selects the highest ID by default.
Both recalculation endpoints take calculator names. Set `baseVersion` to compare two builds,
e.g. `?version=pp-20261223&baseVersion=pp-20261114`. The base ID must be strictly smaller.
Without a base, best scores are compared against live PP.

For example, `GET /scores/5201540531/recalculate?version=pp-20261114` returns a PNG by default.
With `Accept: application/json`, `data` contains `score`, `ppVersion`, `ppDesc`, `current` and `reworked`.
Both versions include `difficulty` and `performance` attributes. Without a base, the current values come from osuParser.
Both calculations use the score's combo and available slider tick and tail statistics.

### Multiplayer Rooms

| Method | Path                              | Purpose                    | Params / POST Body                                      | Response |
|--------|-----------------------------------|----------------------------|---------------------------------------------------------|----------|
| GET    | `/multiplayer/rooms/current`      | Current multiplayer room   | Requires `X-Osu-Authorization: Bearer <osuAccessToken>` | JSON     |
| GET    | `/multiplayer/rooms/current/item` | Current room playlist item | Requires `X-Osu-Authorization: Bearer <osuAccessToken>` | JSON     |

### Users

| Method | Path                                        | Purpose                          | Params / POST Body                                          | Response   |
|--------|---------------------------------------------|----------------------------------|-------------------------------------------------------------|------------|
| POST   | `/users`                                    | Get multiple user data           | POST Body `{"ids":[user ids]}`                              | JSON       |
| GET    | `/users/me`                                 | User data                        | Requires `X-Osu-Authorization: Bearer <osuAccessToken>`     | JSON       |
| GET    | `/users/me/friends`                         | Friends list for user            | Requires `X-Osu-Authorization: Bearer <osuAccessToken>`     | JSON       |
| POST   | `/users/leaderboards`                       | User PP leaderboard image        | `{"uids":[user ids]}`                                       | PNG        |
| GET    | `/users/{userId}/scores/bestof/recalculate` | Compare best scores and total PP | path `userId`, query `version`, optional `baseVersion`      | PNG / JSON |
| GET    | `/users/{userId}/scores/bestof`             | Best scores image                | path `userId`, query `n`, `start` + `n`, or `start` + `end` | PNG        |
| GET    | `/users/{userId}/scores/deranked-best`      | Deranked best scores image       | path `userId`, query `n`, `start` + `n`, or `start` + `end` | PNG        |
| GET    | `/users/{userId}/scores/recent`             | Recent scores image              | path `userId`, query `n`, `start` + `n`, or `start` + `end` | PNG        |
| GET    | `/users/{userId}/scores/today-best`         | Best scores achieved recently    | path `userId`, optional query `days` (default 1)            | PNG        |

The `bestof`, `deranked-best`, and `recent` endpoints accept `n=10` (positions 1 through 10),
`start=21&end=30` (inclusive positions 21 through 30), or `start=21&n=10`
(10 scores starting at position 21). Positions must satisfy
`1 <= start <= end <= 200`; `n` must be between 1 and 200, and `start+n-1`
must not exceed 200. Do not combine `n` and `end`, or supply `start` alone. Fewer available scores
produce a shorter list.

All four endpoints accept the optional `filters` query parameter, for example
`filters=acc%3E98,mods%3DHD`. All conditions must match. Filtering preserves the
original positions and applies within the requested range or, for `today-best`,
within the `days` window. The estimated PP change for that window and the
deranked PP, rank projection, and category totals use the complete underlying
lists. The `X-Score-Ids` header contains only the returned scores.

Score `accuracy` and user `statistics.accuracy` use ratios in JSON.
For example, 91.78% is returned as `0.9178`. Filter and condition inputs still use percentages.
Beatmap `accuracy` is OD and performance breakdown `accuracy` is measured in PP.

### Hypothetical PP updates

`POST /beatmaps/pp` calculates a single map's PP without a user ID or BP lookup. It accepts
`{"beatmapId":1234567,"conditions":["HDDT","97.41%","13miss","18ok","1200x"]}`.
The regular `success`, `message`, `data` envelope contains `data.pp`, `data.map`
(`id`, `title`, `difficulty`, `mods`, `stars`, `maxCombo`, `hits`) and `data.ranked`.
`hits` contains `great`, `ok`, `meh`, `misses`, `combo` and `accuracy`.
Only osu!standard maps are supported. `beatmapId` must be positive; `conditions` may be omitted.
`pp` must be omitted and `count` may be omitted or set to 1. This endpoint shares the request validation
and map calculation with addpp, including its condition syntax and defaults described below.

`POST /users/{userId}/addpp` accepts `{"pp":200,"count":4,"conditions":[]}` or
`{"beatmapId":1234567,"count":1,"conditions":["HDDT","97.41%","13miss","18ok","1200x"]}`.
It returns a JSON estimate of the BP reweighting, before/after total PP, existing rank and resolved map judgments.
oStella returns `rankProjection` (rank, status, updatedAt, stale) from its shared `/whatif` model; the bot only formats
the response. Map calculations pass only supplied parameters to rosu-pp (lazer by default, stable with CL).
Missing values are left to rosu-pp; actual accuracy and hit state are read back from it. Only duplicate,
unsupported, obviously conflicting or out-of-bounds conditions return HTTP 400. Up to 200 BP are used,
preserving the unobserved account PP remainder and excluding new bonus PP. No account data is changed.
See `SeiraCore/docs/addpp.md` for the full command contract. Update both service packages together.

### Group challenge inputs

These JSON endpoints support Seira's configurable group challenges. Both services must be updated together.

| Method | Endpoint                                                      | Purpose                                                                                                                          |
|--------|---------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------|
| GET    | `/challenges/beatmapsets/{beatmapsetId}`                      | Ranked/approved osu!standard difficulties in a set                                                                               |
| GET    | `/challenges/beatmaps/{beatmapId}`                            | Resolve a specific map to the eligible difficulties in its set                                                                   |
| GET    | `/challenges/users/{userId}/skill?exclude_set={beatmapsetId}` | Median effective star rating of up to 20 unique eligible best plays, excluding the challenge set; at least 5 samples required    |
| GET    | `/challenges/scores/{scoreId}`                                | Standardised score, effective star rating with default mods, completion time and eligibility; assisted/custom-mod plays rejected |

No replay download or image rendering is required. Responses use the regular `success`, `message`, `data` envelope.

### Replays (enabled when `replayRender.enabled` is true)

For video jobs, oStella batch-checks osuRenderer's persistent asset cache using
the beatmapset ID and score IDs. Only missing `.osz` and `.osr` files are uploaded;
the public replay endpoints below remain unchanged.
Multiple worker URLs can be configured with `replayRender.workers`; all workers
share `replayRender.apiKey`. oStella checks every worker before submission, prefers
an idle worker, skips unreachable workers, and falls back across busy queues. It
returns a queue-full error only when every configured worker rejects the job as full.
The legacy `replayRender.rendererUrl` field remains supported as a single-worker fallback.
All four render POST endpoints accept an optional `renderConfig` object alongside
`mods`, `ids` or `qqUpload` in the JSON body. SeiraCore sends the complete user
settings. The legacy `skin` query parameter is used when `renderConfig.skin` is absent.
Time range and obscured mode remain query parameters.

```json
{
  "renderConfig": {
    "skin": "default",
    "replayEnableVideo": false,
    "replayEnableStoryboard": true,
    "replayBackgroundDim": 0.8,
    "replayShowKeys": true,
    "replayShowHitError": true,
    "replayShowStrain": true,
    "beatmapPreviewCursor": "default"
  }
}
```

SeiraCore may also include an optional `qqUpload` object containing a short-lived
QQ access token and the destination. oStella passes it through without using or
persisting it. After osuRenderer uploads the completed MP4, `/status` returns the
QQ `qqFile` identifier to SeiraCore. Deploy both service hops behind TLS because
the render request can contain a bearer credential.

| Method | Path                                    | Purpose                                  | Params / POST Body                                                                          | Response    |
|--------|-----------------------------------------|------------------------------------------|---------------------------------------------------------------------------------------------|-------------|
| GET    | `/replays/status`                       | Replay renderer overview                 | none                                                                                        | JSON        |
| POST   | `/cache/control`                        | Control cache across oStella and workers | `{"operation":"QUERY","type":"BEATMAPSET","id":12345}`                                      | JSON        |
| POST   | `/replays/renders/score/{scoreId}`      | Queue single replay render               | path `scoreId`                                                                              | `202` JSON  |
| POST   | `/replays/renders/preview/{beatmapId}`  | Queue autoplay preview                   | path `beatmapId`, optional query `start` and `end` (seconds), optional body `{"mods":"HD"}` | `202` JSON  |
| POST   | `/replays/renders/showcase/scores`      | Queue multi-score showcase render        | POST Body `{"ids":[score ids]}`                                                             | `202` JSON  |
| POST   | `/replays/renders/showcase/{beatmapId}` | Queue multi-score showcase render        | path `beatmapId` + POST Body `{"ids":[user ids]}`                                           | `202` JSON  |
| GET    | `/replays/{jobId}/status`               | Get render job state                     | path `{jobId}`                                                                              | JSON        |
| POST   | `/replays/{jobId}/cancel`               | Cancel a queued or active render job     | path `{jobId}`                                                                              | JSON        |
| GET    | `/replays/{jobId}/video`                | Download rendered video                  | path `{jobId}`                                                                              | `video/mp4` |
| DELETE | `/replays/{jobId}/video`                | Remove rendered video and job metadata   | path `{jobId}`                                                                              | text        |

For autoplay previews, omit both time parameters to select a segment
automatically. If you supply one endpoint, the other defaults to the beginning
or end of the beatmap. Use `start=0` for a full autoplay video.

### Miscellaneous

| Method | Path      | Purpose                              | Params / POST Body | Response |
|--------|-----------|--------------------------------------|--------------------|----------|
| GET    | `/daily`  | Current daily challenge room summary | none               | JSON     |
| GET    | `/health` | Service health and osu! API health   | none               | JSON     |

### Custom Templates

| Method | Path                               | Response |
|--------|------------------------------------|----------|
| POST   | `/templates/{templateName}/render` | PNG      |

To render custom templates, you can use this endpoint.
Put your template file under `templates/` directory,
and call the endpoint with the filename without `.html` as the template name.

#### POST Body Structure

You can POST a JSON body with the following structure:

```json
{
  "@score": 12345678,
  "@beatmap": 12345,
  "@beatmapset": 56789,
  "@user": 12345678,
  "key1": "value1",
  "key2": "value2"
}
```

If `@score`, `@beatmap`, `@beatmapset`, or `@user` are provided,
the corresponding data will be fetched and made available in the template context.
The rest of key-value pairs will be available as direct variables in the template.

Template rendering is powered by [Thymeleaf](https://www.thymeleaf.org/),
and you can use Thymeleaf syntax in your templates to access the data.

Use `Osu.formatStarRating(value)` and `Osu.formatAccuracy(value)` for values that
should match osu!'s in-game display. These helpers floor star ratings to two
decimal places and accuracy ratios to four decimal places before formatting.

#### External Assets

To use external assets, put them under `templates/assets/` directory,
and reference them in your template with `http://local-asset/` + relative paths.

For example, if you have `templates/assets/image.png`,
you can reference it in your template as:

```html
<img src="http://local-asset/image.png" alt="Image"/>
```

### Lookup Params

#### Looking up beatmaps, beatmapsets, or scores by explicit ID:

- `m` = map ID
- `s` = score ID
- `ms` = mapset ID
- `i` = index for mapset (e.g., `i=0` for the first map in a mapset, `i=1` for the second, etc.)

You can look up a score's beatmap and beatmapset,
a beatmap's beatmapset, or a beatmapset's beatmaps
by including the index `i` in the query parameters.
You can also look up the score of a beatmap, or the beatmap index of a beatmapset.

#### Looking up beatmaps, beatmapset, or scores by a user and index (e.g., best-of-N):

- `of` = score type
- `i` = index (for `bp` `rs` `rp`, which score index to return)
- `u` = user ID

##### Score Types for `of` parameter:

- `bp` - best scores
- `rs` - recent scores
- `rp` - recent **passed** scores
- `mp` - current multiplayer playlist item

#### Examples

- `/beatmaps/lookup?m=12345678` - Look up beatmap by map ID
- `/beatmaps/lookup?ms=12345678&i=0` - Look up the first beatmap of a beatmapset
- `/beatmaps/lookup?s=12345678` - Look up the beatmap of a score
- `/beatmaps/lookup?of=bp&i=0&u=12345678` - Look up the beatmap of a user's best score #1
- `/beatmapsets/lookup?ms=12345678` - Look up beatmapset by mapset ID
- `/beatmapsets/lookup?m=12345678` - Look up the beatmapset of a beatmap
- `/beatmapsets/lookup?of=mp` - Look up the beatmapset of the current multiplayer playlist item
- `/scores/lookup?of=rs&i=2&u=12345678` - Look up the score ID of a user's recent score #3
- `/scores/lookup?s=12345678` - Look up score by score ID

## Cache Behavior

`oStella` caches downloaded assets on disk to reduce repeated upstream requests.

- Beatmap files used for difficulty/PP calculation are cached in `data/cache/beatmap/`.
- Remote images used by templates (avatars, covers, flags) are cached in `data/cache/image/`.
- Image cache keys are generated from the image URL, so the same URL reuses the same cached file.
- Cache is file-based and persists across restarts.
- Public HTTP endpoints currently use on-demand caching (download when missing).

To clear cache, stop the service and remove files under `data/cache/`; they will be re-downloaded on future requests.

## Build Artifacts

`mvn clean package` generates:

- `target/oStella-{version}.jar`
- `target/oStella-{version}-jar-with-dependencies.jar`

## Playwright Note

Image rendering depends on Playwright Chromium. If your environment is missing browser binaries,
when first started, Playwright will attempt to download them.

## Performance & Requirements

oStella is designed to be highly concurrent, but its resource usage scales directly
with how you configure image rendering. Danser CPU and memory usage now belongs to the
separately deployed osuRenderer instance.

### Minimum System Requirements

* **CPU:** 2+ Cores
* **RAM:** 2 GB minimum
* **Storage:** 5+ GB free space for cached osu! beatmaps, beatmapsets, and replays

### RAM Usage

> Memory consumption is strictly controlled by your worker pool configurations.
> By default, oStella prevents Out-Of-Memory crashes by queuing requests rather
> than spawning infinite browser instances.

* **Core Java Server:** ~250MB - 500MB (depending on JVM garbage collection and cache size).
* **Image Rendering (Playwright/Chromium):** ~100MB - 150MB per active worker.
  If you configure `ostella.renderWorkers: 4`, expect Chromium to reserve up to ~600MB of RAM under peak load.

### CPU Usage

* **API Routing & Network:** Near 0% CPU impact. Asynchronous request handling allows the server to idle efficiently.
* **Image Rendering:** Moderate, bursty CPU usage. Chromium utilizes separate OS processes for rendering,
  meaning concurrent image requests will actively utilize multiple CPU cores for brief moments.

### Low Resource Environments?

If you are running oStella on a low-resource environment (e.g., 2GB RAM, 2 CPU cores), it is crucial to:

1. Limit your Playwright worker pool to `2` or `3` to prevent memory exhaustion.
2. Deploy osuRenderer on a separate worker host for replay rendering.
3. Monitor resource usage under load to ensure the service remains responsive.

## Logs

Log files are written to `logs/`:

- `latest.log` (application logs)
- `javalin-server.log` (Javalin/Jetty logs)
- rolled `*.log.gz` archives

## License

MIT. See `LICENSE`.
