# Token and feed-policy service

A small Ktor service holding what the apps must not carry themselves: the Soniox
API key, the addresses the video feed is built from, and the list of accounts
whose feed differs from everyone else's.

## Why it exists

Live captions stream audio straight from the device to Soniox over a WebSocket,
and Soniox authenticates that socket with an API key. Until this service existed,
that key was compiled into every build:

| Target  | Where it landed         | How to read it out            |
|---------|-------------------------|-------------------------------|
| Android | `BuildConfig` → `classes.dex` | `unzip` the APK, `strings`  |
| iOS     | `Info.plist` in the `.app`    | `unzip` the IPA, read plist |
| Web     | the wasmJs bundle             | view source                 |

Gitignoring `secrets.properties` protected the *repository*; it never protected
the *binary*. Soniox is billed per hour of audio, so an extracted key is a bill,
not just a hygiene problem.

The app now ships a URL instead. It asks this service for a key at the moment it
opens a socket, and what it gets back is bounded four ways — the key is
**single-use**, expires in **60 seconds**, is scoped to **`transcribe_websocket`**
(so it cannot be spent on text-to-speech), and caps any session it does open at
**one hour**. See `SonioxTokenService` for why each of those matters.

## API

```
POST /v1/soniox/temporary-key   ->  201 {"api_key": "...", "expires_at": "..."}
GET  /v1/feed/policy            ->  200 {"stream_host": "...", "manifest_url": "..."}
GET  /v1/concerts/manifest.txt  ->  200 text/plain, one "<url> <title>" per line
GET  /v1/concerts/upcoming      ->  200 {"dates": ["2026-12-27T22:30:00Z", ...]}
GET  /v1/concerts/relay/…       ->  the listed concert's playlists and segments
GET  /health                    ->  200 {"status": "ok"}
```

Failure modes the client distinguishes: `429` (rate limited — retry), `502`
(Soniox refused *our* key — retry, and check the logs), `503` (Discord did not
answer the membership check — retry), `403` (this caller is not allowed one —
stop).

`/v1/feed/policy` answers "where are this account's videos". Both fields are
addresses, not permissions: the apps hold no stream host and no manifest URL of
their own, so an account handed neither cannot reach the catalogue at all. This
route **is** the Apollo membership check — see [Feed policy](#feed-policy).
The `/v1/concerts` routes need no account; see [Concerts](#concerts).

## Deploy

Run these from the repository root — the Dockerfile's build context needs the
Gradle wrapper and `settings.gradle.kts`, which live there.

The app already exists (`apollo-videos-tokens`). For a fresh environment, create it
with `fly apps create <name>` rather than `fly launch`: launch rewrites `fly.toml`
and strips every comment out of it, and the app name is already declared there.

Set the secret **before** the first deploy. `ServerConfig.fromEnvironment` refuses
to boot without it, so deploying first only fails the health check and rolls back:

```bash
fly secrets set SONIOX_API_KEY=your-key APOLLO_GUILD_ID=your-guild-snowflake --app apollo-videos-tokens
```

The guild id is not a secret — any member can read it off the server — but it is
set alongside the key rather than committed to `fly.toml`, matching how the app
keeps it in the gitignored `secrets.properties` so a fork configures its own.

```bash
fly deploy --config server/fly.toml
```

`--app` on the secrets command is deliberate: the sibling chess project also has a
`server/fly.toml`, so a relative `--config` resolves against whichever repository
you happen to be standing in.

No local Docker daemon is needed — `fly deploy` falls back to a remote builder.

Then point the apps at it by setting `SONIOX_TOKEN_URL` in the gitignored
`secrets.properties` (and in the `SONIOX_TOKEN_URL` repository variable for store builds):

```
SONIOX_TOKEN_URL=https://your-app.fly.dev
```

`SONIOX_API_KEY` must **not** go in `secrets.properties` — everything in that file
is compiled into the shipped app. The service refuses to boot without the key in
its environment, so a missing secret fails the deploy rather than serving errors.

## Configuration

| Variable | Default | Notes |
|---|---|---|
| `SONIOX_API_KEY` | — | Required. Fails startup if unset. |
| `APOLLO_GUILD_ID` | — | Required. Snowflake of the guild whose members may mint. Fails startup if unset. |
| `STREAM_HOST` | *(empty)* | Scheme + authority of the stream server, no trailing slash. Handed to members only. Empty means members see no numbered events. |
| `EXTRA_VIDEOS_URL` | *(empty)* | Raw URL of the members' extras manifest. Handed to members only. |
| `TEST_USER_IDS` | *(empty)* | Comma-separated Discord **user** snowflakes given `DEMO_VIDEOS_URL` and no stream host, and minted caption keys without Apollo membership. Empty means no account is exempt. |
| `DEMO_VIDEOS_URL` | *(empty)* | Raw URL of the manifest those accounts see. Required if `TEST_USER_IDS` is set; without it those accounts are refused. |
| `PORT` | `8080` | |
| `ALLOWED_ORIGINS` | *(empty)* | Comma-separated browser origins for CORS. Empty blocks every web origin; the native apps are unaffected. Set this only if you serve the wasmJs build. |
| `KEY_TTL_SECONDS` | `60` | Only has to cover the WebSocket connect. |
| `MAX_SESSION_SECONDS` | `3600` | Caps a session that *did* connect. |
| `RATE_LIMIT` | `30` | Minted keys per client per window. |
| `RATE_LIMIT_REFILL_SECONDS` | `300` | |
| `CONCERTS_MANIFEST_URL` | *(empty)* | Raw URL of the concert list, in the extras manifest format. Read only by this service. Empty turns Concerts off: the list route answers `503`. |
| `CONCERT_CALENDAR_URLS` | *(empty)* | Comma-separated public web pages that say when the next concerts are. Read only by this service. Empty turns the app's note off: the dates route answers `503`. |
| `RELAY_RATE_LIMIT` | `3000` | Concert requests per client per **minute**. Sized for a download on a fast connection, which fetches segments back to back. |

## Authorization

Keys are minted **only for members of the Apollo Discord guild**. The caller sends
the Discord access token the app already holds from the landing-screen gate, and
`DiscordGuildAuthorizer` asks Discord which guilds that token can see.

This is a second, independent membership check, not a duplicate of the feed
route's. The two answer different questions — who may spend the Soniox account,
and where an account's videos are — and a deployment could reasonably answer them
differently, so neither is allowed to depend on the other's configuration.

**A review account *is* minted for**, by way of `TEST_USER_IDS`. An account handed
to app-store review has to be able to use the feature, not just see the button;
the alternative was a reviewer whose only experience of captions is an error.

The identity read that decides this happens **only after the guild check has
already failed**, so a member's mint still costs one Discord call — which matters,
because that is the path taken on every caption reconnect through a long video.
An empty `TEST_USER_IDS` never reaches for an identity at all.

This does put the Soniox bill behind an account given to strangers. What bounds it
is what bounds every other caller — the per-client rate limit and the one-hour
session cap — rather than the list being short.

It **fails closed**: a rejected token and a non-member get a `403`, and a Discord
outage mints nothing. It matches on the guild snowflake only, never the name,
since guild names are not unique. Answers are cached for five minutes, keyed on
the token's SHA-256, because a long video's reconnects would otherwise become a
stream of Discord calls.

**A question Discord did not answer is a `503`, not a `403`, and is not cached**:
a rate limit, a Discord error, a network failure, or a body that does not parse.
The `503` carries Discord's `Retry-After` when it gave one. The app's caption loop
retries a `503` like a dropped socket and stops for good on a `403`. At a launch
the feed policy and the first caption key ask Discord about the same token within
a second, and with two machines up they can land on different machines, so the
second ask can be rate-limited (see [Feed policy](#feed-policy)). The two checks
ask Discord the same way (`DiscordApi`): a `Retry-After` of up to two seconds is
waited out and the question asked once more. The review account's identity read
follows the same rule, so a rate-limited reviewer gets a `503` rather than "not a
member".

`APOLLO_GUILD_ID` is required and startup fails without it: an unset guild id could
only mean "mint for everyone", and a service that silently stops checking identity
looks healthy while standing open.

## Feed policy

`/v1/feed/policy` decides where an account's videos are, and answers with the
addresses themselves:

| Caller | Response |
|---|---|
| Listed in `TEST_USER_IDS` | `200 {"stream_host": "", "manifest_url": "<DEMO_VIDEOS_URL>"}` |
| An Apollo member | `200 {"stream_host": "<STREAM_HOST>", "manifest_url": "<EXTRA_VIDEOS_URL>"}` |
| Neither, or a token Discord rejects (401) | `403` |
| Unknown: Discord rate-limited, failed or was unreachable | `503`, with `Retry-After` when Discord gave one |

**This is the Apollo membership check.** It used to run in the client, comparing
the account's guild list to a snowflake — while `STREAM_HOST` and
`EXTRA_VIDEOS_URL` were compiled into every build. Membership therefore decided
what the UI *showed*, and the addresses it guarded shipped to anyone who could
unzip an APK, read an `Info.plist` out of an IPA, or view-source the web bundle.
Here the addresses *are* the answer: a non-member is not told where the streams
are, which is a decision a patched client cannot reverse.

A review account is given a manifest and **no stream host**, so the app loads
only the listed videos without probing the numbered-event catalogue.

Properties covered by `FeedPolicyRouteTest`:

- **Snowflakes only, never usernames.** Discord usernames can be changed and a
  released one can be re-registered, so a username in the allowlist would be an
  exemption inherited by whoever claims it next.
- **Identity is checked before membership.** A listed account gets no stream host
  even if it is on Apollo — the guild call is skipped for it entirely — so one
  added to the server later keeps the demo feed rather than gaining the real
  catalogue.
- **A half-applied config cannot widen the feed.** A listed account with no
  `DEMO_VIDEOS_URL` is refused rather than falling through to the membership
  check.
- **A refusal leaks nothing**, including the host it is refusing access to.

Like the caption route it fails closed and caches only answers, per token, for
five minutes. A `503` grants nothing either, and it tells the app
"ask again" rather than "no": the app keeps the stored session and offers a
retry, where a `403` signs the account out at the gate.

**Discord limits `/users/@me/guilds` per user**, at about one request per second
(Discord publishes no number, so its rate-limit headers are what count). With
more than one machine running, each caches only what it asked, so two requests
for one token that land on two machines put the question to Discord twice. On
2026-12-06 a second machine answered a member's launch with a `403` (all
unanswered questions were refusals then), and the gallery showed no events until
Fly stopped that machine. Now a `Retry-After` of up to two seconds is waited out
and the question asked once more, and anything longer is a `503`. Every
non-success from Discord is logged as `Discord GET <path> -> <status>`, with the
rate-limit headers on a `429` and never the token. The app also asks once per
launch: the gallery opens on the policy the landing gate was just issued.

```bash
fly secrets set STREAM_HOST=https://your-host.example:443 \
  EXTRA_VIDEOS_URL=https://gist.githubusercontent.com/…/raw/extras.txt \
  TEST_USER_IDS=1545912350056390857 \
  DEMO_VIDEOS_URL=https://gist.githubusercontent.com/…/raw/videos.txt \
  --app apollo-videos-tokens
```

Use gist raw URLs **without** the revision hash (`…/raw/videos.txt`, not
`…/raw/<sha>/videos.txt`). The pinned form freezes the manifest at one revision,
which costs the whole point of hosting the list outside the app.

### Availability

Moving the check here makes this service a dependency of playback, not just of
captions. The apps distinguish the two failure modes so an outage is not an
eviction: a `403` is terminal and clears the stored session, while an
unreachable service leaves the session intact and surfaces a retry. Nobody is
locked out permanently by a bad deploy, but nobody watches anything during one.

## Concerts

Concerts are the option for viewers without a Discord account. All three routes are
unauthenticated by design.

`/v1/concerts/manifest.txt` reads the list at `CONCERTS_MANIFEST_URL` (cached for
five minutes; a failed refresh keeps the last good list) and answers in the same
plain-text format the app's `ExtraVideoCatalog` parses. On each refresh it asks the
source for every listed playlist and leaves out a concert whose playlist answers
`404`, because its recording is gone. Any other failure, or no answer within five
seconds, keeps the concert, so a short stream server outage doesn't empty the list.
The line can stay in the list file; remove it there when convenient. Every URL in the answer
points at `/v1/concerts/relay/…` on this service, built from the scheme and host
the caller used.

`/v1/concerts/relay/…` serves the playlists and segments of the listed concerts
and nothing else. A listed numbered stream also includes its sibling renditions,
which the apps use for adaptive quality and the caption audio track. Absolute
URLs inside a playlist are rewritten to point here. Only `Cache-Control`,
`Content-Range` and `Accept-Ranges` are passed back from the source. Responses
carry `Access-Control-Allow-Origin: *` for the web build.

**Playlists are gzipped** for a client that sends `Accept-Encoding: gzip`, as
AVPlayer, ExoPlayer and browsers do. A recorded concert's playlist lists about
2,400 nearly identical segment names, so it shrinks about 15 times (the 720p one
of the December 13 concert: 104,313 bytes to 6,625), and a player can't start
until it has the whole file. Playlists under 1 KB, segments and the concert list
are sent as they are: segments are already compressed video and are served with
range requests.

**File names are signed.** Wowza puts a new random number into the names of every
playlist it gives out (`chunklist_w1260924903_DVR.m3u8`) and never checks it, so a
made-up name gets the same video. The relay replaces the number with a signed code
and answers `404` to any other name. `RelayLinks` has the details. Three things
follow from it:

- The check is not access control. Concerts are public, so anyone can ask for a
  playlist and get signed names.
- Signed names never expire, so a concert can stay open, or be loaded again, for
  any length of time, through restarts and deploys. The signing key is made from
  `SONIOX_API_KEY`. Changing that key ends the names that open players hold, and
  those viewers have to open their concert again.
- It covers the relay only. The apps play members' videos straight from
  `STREAM_HOST`, so this service never sees those requests.

```bash
fly secrets set CONCERTS_MANIFEST_URL=https://gist.githubusercontent.com/…/raw/concerts.txt \
    --app apollo-videos-tokens
```

Use a secret gist raw URL *without* the revision hash, so editing the gist
changes the list without a deploy.

**When the next concerts are.** `/v1/concerts/upcoming` gives the start times still to
come, and one that came less than half an hour ago, since its concert may be late. The
app's Concerts page turns them into a note ("Next video available Sunday, December 27 at
2:30 PM") in the viewer's own time zone. `UpcomingConcerts` reads them from the pages at
`CONCERT_CALENDAR_URLS`, once an hour. The app must not say where the dates come from, so
the answer holds times only, and the addresses belong in `fly secrets` rather than in this
public repository:

```bash
fly secrets set CONCERT_CALENDAR_URLS=https://site.example/calendar,https://site.example/ \
    --app apollo-videos-tokens
```

- It looks for a weekday, a date and a time in the page's text ("Saturday, January 2,
  2027 5:00 PM", "Sunday, December 27th at 2:30 pm"), so any page that writes dates that
  way will do, and an event that isn't in the calendar can come from another page. It
  takes *every* such date, so don't list a page that also gives times for other things.
- The pages name no time zone. The times are read as California's.
- A page that can't be read keeps the dates it last gave. The log says how many dates
  each page had, past ones included: `Concert calendar page 1: 6 dates`. A calendar
  that drops to 0 has probably changed how it writes them.
- Check the site's `robots.txt` before listing an address. Calendars often have JSON and
  iCal versions that it asks programs to leave alone.
- The concert itself comes from the list at `CONCERTS_MANIFEST_URL`. Concerts are always
  published at the same addresses, so the list keeps them all, and an address is left out
  only while it answers `404`. The list is read every 5 minutes, so a concert can appear
  that much after its stream opens. From 10 minutes before a start time to half an hour
  after it, the Concerts page asks again every minute until one is live.

**Cost.** Concert video is served through this machine, so Fly bills its egress:
roughly 1 GB per viewer-hour at the top rendition. Segments are buffered whole
(a few hundred KB each) rather than streamed. While anyone is watching, the
machine stays up instead of auto-stopping.

Properties covered by `ConcertRelayTest`: the list never contains the source
address, listed playlists, segments and sibling renditions are served, absolute
playlist URLs are rewritten, long playlists are gzipped only for clients that
ask while segments never are, range requests pass through, only listed concerts
are served, names this service didn't hand out are refused, names from before a
restart still work, an unset list is a `503`, a failed refresh keeps the last
list, and a concert whose recording is gone (`404`) is left out of the list while
any other source failure keeps it. `RelayLinksTest` covers the signing, and
`UpcomingConcertsTest` the dates.
