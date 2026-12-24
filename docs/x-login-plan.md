# Plan: X sign-in gated on following a protected account, plus opt-in beta-rewards activity

Status: plan only, nothing built. Written 2026-11-29 against `origin/main` (`bd18aa0`).
Build it on a branch cut from `main`, not from an eval branch.
`@GATE_ACCOUNT` stands for the protected X account; its handle is left out on purpose.
X API prices are as of that date: check them again before building.

## What we're building

1. **X as a second way in.** A user taps *Connect with X*, signs in on x.com, and
   is admitted only if they are an approved follower of the protected gate
   account (@GATE_ACCOUNT). Admission gives the same feed and caption access
   an Apollo Discord member gets.
2. **Membership is checked per user.** When an X user signs in, `:server` uses
   that user's own token to ask X whether they follow @GATE_ACCOUNT
   (`connection_status`). The answer is stored by X user ID and re-checked weekly.
   This needs nothing from @GATE_ACCOUNT's owner: the X developer app is
   @ber4444's, and so is the bill.
   A server-side copy of @GATE_ACCOUNT's follower list would be cheaper, but
   only if that account's owner registers their own developer app. @ber4444 is a
   follower, not the owner (confirmed 2026-11-29), so that's an alternative, not
   the plan. See *Alternative: follower roster* at the end of Phase 1.
3. **Opt-in activity log for beta rewards (rolling 30 days).** For users who opt
   in, the server records the provider, stable user ID, username and the UTC days
   they were granted the feed. Records older than 30 days are deleted.

## Who controls what

- **@GATE_ACCOUNT's owner decides who gets in** by approving follow requests,
  and revokes access by removing a follower. @ber4444 controls neither. Before
  shipping, get the owner's agreement that approving a follow now also grants app
  access.
- **@ber4444's developer account** owns the X app that users sign in through. It
  pays for the follow checks and holds the spend cap.

## Cost (X API, prepaid credits)

The cost depends on how many people sign in with X, not on @GATE_ACCOUNT's 706
followers.

| | 20 X users | 300 X users |
| --- | --- | --- |
| Follow check, $0.010 each, once per user per week (~4.3 per month) | ~$0.86/mo | ~$12.90/mo |
| Someone waiting for approval: one re-check per day while they retry | +$0.01 per person per day | same |
| Sign-in, token refresh, `GET /2/users/me` | $0 (confirmed in practice 2026-11-29) | $0 |
| Fly volume (1 GB) | ~$0.15/mo | ~$0.15/mo |

The alternatives, for comparison:
- **Roster with an owner-owned app:** ~$3/mo weekly, at $0.001 × 706. This needs
  @GATE_ACCOUNT's owner to register a developer app and hand over its tokens.
- **Roster using @ber4444's own token:** ~$30/mo weekly, at $0.010 × 706. Not
  recommended, for four reasons:
  - It costs more than the per-user check at any realistic number of users.
  - The server would hold @ber4444's personal X credentials.
  - The whole gate would break if @ber4444 ever stopped being an approved
    follower.
  - It bulk-copies a protected account's follower list without the owner's say.

Set an X spend cap a little above the expected spend, e.g. $5 at 20 users and $20
at 300. When the cap is hit, checks fail. Users who already have a stored answer
keep it (see *failure handling*), and new users wait.

## Phase 0 — spikes and external setup (before any code)

Each item is a real unknown the design depends on. Record the answers in this file.

- [ ] **Go/no-go: `connection_status` against a protected account.** Run
      `python3 -I .x-test/export_followers.py whoami --target GATE_ACCOUNT` with
      @ber4444's token, which belongs to an approved follower. It reads
      `protected`, `public_metrics` and `connection_status` for the gate account.
      Cost: $0.01, which needs a credit balance. (`.x-test/` is a local script, not in
      this repo.)
      - **Pass:** `protected` is true and `connection_status` contains `following`.
      - Then repeat with an account that has only a *pending* request (expect
        `follow_request_sent`), and with one that doesn't follow (no `following`).
      - Also confirm it works with an OAuth 2.0 token holding only
        `users.read tweet.read`, or whether `follows.read` is needed too.
      - **Fail:** the field is missing or empty for a known follower. Then the
        only workable gate is the roster, which needs @GATE_ACCOUNT's owner.
- [ ] **Follower export: optional, no longer needed for the design.** About $7.07
      as @ber4444. Run it only if you want the list itself. Keep the file local:
      it's a protected account's follower list, visible to approved followers
      only.
- [ ] **Callback URL shape.** Register a custom scheme (e.g. `icsquared-x://callback`)
      on @ber4444's X app. Check that the portal accepts it and the authorize flow
      returns to it on Android and iOS. If it doesn't, fall back to an HTTPS bounce
      on `:server` (`GET /v1/x/callback` → `302` to the app scheme, forwarding
      `code` and `state`).
- [ ] **Signed-out browser.** `x.com/i/oauth2/authorize` shows "This page doesn't
      exist" when the browser isn't signed in to x.com (X staff, Apr 2026). Try
      `https://x.com/i/flow/login?redirect_after_login=<encoded authorize URL>`.
      If that chains through, use it as the launch URL; if not, the landing screen
      needs a "sign in to x.com first" step.
- [ ] **Billing check.**
      - *Done, 2026-11-29:* `GET /2/users/me` with an OAuth 1.0a user token
        succeeded with the credit balance at zero. A paid lookup in the same run
        failed with `402 credits depleted`.
      - *Left:* after the go/no-go check, confirm the console shows $0.01 for it.
- [ ] **Gate account.** Get the owner's agreement (see *Who controls what*). Note
      @GATE_ACCOUNT's numeric user ID, which the go/no-go run prints; IDs never
      change, usernames can.

## Phase 1 — `:server`

### Configuration (`ServerConfig.kt`)

| Secret | Meaning |
| --- | --- |
| `X_GATE_USER_ID` | Numeric ID of the protected gate account. Unset means X sign-in is disabled |
| `X_MEMBER_RECHECK_DAYS` | Default `7` |
| `DATA_DIR` | Default `/data`, the Fly volume mount |

- If `X_GATE_USER_ID` is unset, X callers are refused with a user-facing reason.
  They never fall through to the Discord path.
- No X credentials live on the server. Every X call uses the signed-in user's own
  token, which the app already sends.

### Telling providers apart (`ProviderRouting.kt`, new)

- Clients send `Apollo-Identity-Provider: discord | x` with their bearer token.
- **No header means `discord`,** so builds already in the stores keep working.
  Never guess the provider from the token's format.
- `RoutingAuthorizer` and `RoutingFeedPolicyResolver` dispatch to the existing
  Discord classes or the new X classes. `Application.module` defaults to the
  routing versions.
- Add the header to the CORS `allowHeader` list, next to `Authorization`.
  Otherwise the wasm preflight fails and only the web build breaks.

### Follow check (`XFollowCheck.kt`, new)

- **Who is calling:** `GET https://api.x.com/2/users/me`, with the caller's token.
  Free.
- **The check:** `GET /2/users/{gate}?user.fields=protected,connection_status`, with
  the caller's token. $0.010.
  - The caller is a member when `connection_status` contains `following`.
  - A `follow_request_sent` gets its own refusal: "Your follow request to
    @GATE_ACCOUNT is waiting for approval."
  - If `protected` is false, every X caller is denied. Following a public account
    gates nothing, so this check fails closed.
- **Stored answers.** Keep each answer in `$DATA_DIR/x-members.json`, keyed by X
  user ID, never by token. X tokens change every 2 hours, so a token-keyed cache
  would re-check, and re-bill, on every refresh. Write atomically (temp file, then
  rename).
  - Members are re-checked after `X_MEMBER_RECHECK_DAYS`.
  - Refusals are re-checked at most once per UTC day, so a newly approved follower
    gets in the same day they retry.
- **Failure handling** (any non-2xx: spend cap reached, rate limit, outage):
  - A stored *member* answer younger than twice the re-check interval (14 days) is
    honored, so a spent cap doesn't lock everyone out.
  - Anyone without such an answer is denied, as the Discord path does.
  - Log the status.
- **Known window:** a removed follower keeps access until their next re-check, up
  to 7 days. Write this in the class doc. It's a consequence of checking weekly.

### X identity and membership (`XFollowerAuthorizer.kt`, `XFeedPolicyResolver.kt`, new)

- Both delegate to `XFollowCheck`, and share one instance, so the caption route and
  the feed route never pay for the same user twice.
- Cache the per-request decision for 5 minutes under a **SHA-256 of the token**,
  as in `DiscordGuildAuthorizer` on the eval branch (`11c8bf5`). That saves even
  the free `/2/users/me` call on caption reconnects.
- Note that `DiscordFeedPolicyResolver` on `main` still keys its cache on
  `token.hashCode()`, a 32-bit key that can collide between users. Fix that
  separately, or merge `11c8bf5` first and apply the same fix to the resolver.
- Members get `FeedPolicy(streamHost, extraVideosUrl)`, exactly like Discord
  members. There are no X review accounts; App Review keeps using the Discord
  demo account.
- User-facing refusal: "Your X account must be an approved follower of
  @GATE_ACCOUNT."

### Web token exchange (`POST /v1/x/oauth/token`, new; can wait for Phase 3)

- X's token endpoint sends no CORS headers, so the browser can't exchange the code
  itself. This route forwards `authorization_code` and `refresh_token` grants
  unchanged to `https://api.x.com/2/oauth2/token`.
- Rules for the route:
  - Only the configured X client ID is accepted.
  - It is rate limited.
  - The response body is returned unchanged.
  - Nothing from it is logged.

### Activity log (`ActivityLog.kt`, new; Phase 4)

- **File:** `$DATA_DIR/activity.json`, a map from `provider:userId` to
  `{ username, days: [yyyy-MM-dd] }`.
- **Recording:** add a day only when the feed policy is *granted* and the request
  carries `Apollo-Beta-Rewards: 1`.
- **Opting out:** a request with `Apollo-Beta-Rewards: 0` deletes that account's
  record immediately.
- **Pruning:** drop days older than 30 on every write and at boot, and drop empty
  records. 300 users × 30 dates is tiny, so a mutex and whole-file rewrite are
  fine.
- **Usernames come from calls already made.** The X username comes from the
  `/2/users/me` call above. `DiscordFeedPolicyResolver` already calls
  `/users/@me`; add `username` to its `User` class and pass it on.
- **Reading it:** no HTTP admin endpoint, so there's no new attack surface. Add an
  `ActivityReport` main to the installed distribution (the image runs
  `./bin/server` from `build/install/server`), and run it with `fly ssh console`.
  It prints a CSV of provider, username, user ID and active days in the last 30.

### Deployment

- `fly.toml`: add `[mounts] source = "apollo_data", destination = "/data"`.
  Create the volume with
  `fly volumes create apollo_data --size 1 --region lax --app apollo-videos-tokens`.
  A volume pins the app to one machine, which is already its shape.
- `server/Dockerfile`: make sure the runtime user can write `/data`.

### Server tests (`server/src/test/...`, MockEngine as in the existing suites)

- `XFollowCheckTest` covers:
  - `following` → member
  - `follow_request_sent` → the waiting refusal
  - no relationship → refusal
  - gate not protected → everyone denied
  - an answer stored by user ID survives a token change, with no second paid
    call
  - members re-checked after 7 days
  - refusals re-checked at most once per UTC day
  - an X error keeps a stored member answer for up to 14 days and denies new
    users
  - persist and reload round trip
- `XFeedPolicyRouteTest` covers member, non-member, X outage, and X disabled
  (deny without calling Discord). It also checks that the caption and feed routes
  share one paid check.
- `ProviderRoutingTest`: no header → Discord path, unchanged. This is the old-app
  compatibility guarantee.
- `ActivityLogTest`: opt-in only, opt-out deletes, 30-day pruning, and a UTC day
  boundary case.
- `ServerConfigTest`: X disabled when `X_GATE_USER_ID` is unset.

### Alternative: follower roster (only if @GATE_ACCOUNT's owner joins in)

Worth building only if the owner registers an X developer app under
@GATE_ACCOUNT and provides its OAuth 1.0a consumer pair and owner access token.
That lets reads of the account's own followers bill at $0.001 instead of $0.010,
about $3/mo weekly for 706.

- **`XOAuth1Signer`:** HMAC-SHA1 signing on `javax.crypto`. The test script's
  signer already reproduces X's published example signature.
- **`XFollowerRoster`:** page through
  `GET /2/users/{gate}/followers?max_results=1000`, about one request for 706.
  - Persist the roster to `$DATA_DIR/x-roster.json`.
  - Refresh lazily when it's older than 7 days; the machine scales to zero, so
    there's no cron.
  - On a miss, refresh at most once per UTC day.
  - Keep the last good roster on X errors.
- **Go/no-go for this variant only:** does the API return close to all 706, or
  stop around 50 like X's app (Fedica, Oct 2026)? Run the export once with the
  owner's token to find out.
- **Same contract** as `XFollowCheck`. The routing, feed policy, activity log and
  client work are unchanged.

## Phase 2 — the app on Android and iOS

### Shared OAuth pieces (`composeApp/commonMain`)

- Move the provider-neutral parts of `DiscordAuth` (state nonce, PKCE verifier and
  challenge, base64url, redirect parsing) into `auth/OAuthPkce.kt`. `DiscordAuth`
  keeps only its URL builder. Behavior must stay identical; `DiscordAuthTest`
  must pass unchanged.
- Replace `DiscordIdentity` with `SessionIdentity`, which holds the provider and
  the access token. `FeedPolicyClient` and `SonioxKeyProvider` send
  `Apollo-Identity-Provider` along with `Authorization`.
- One provider signed in at a time. Connecting with X clears a Discord session,
  and the reverse.

### X sign-in (`composeApp/commonMain/.../x/`, new)

- **`XConfig`:**
  - `clientId` is public; it's empty unless the host sets it.
  - `redirectUri` uses the scheme from Phase 0.
  - `SCOPES = "users.read tweet.read offline.access"`. `/2/users/me` and the
    follow check need the first two. Add `follows.read` only if the Phase 0
    go/no-go shows `connection_status` requires it.
- **`XAuth`:**
  - Authorize URL: `https://x.com/i/oauth2/authorize`. Never `twitter.com`, which
    now returns a 404.
  - PKCE `S256`.
  - Wrap it in the login-first URL if the Phase 0 spike shows that chains.
- **`XApi`:**
  - Exchanges the code and refresh token at `https://api.x.com/2/oauth2/token`,
    sending `client_id` in the form body.
  - Calls `/2/users/me` for the "Connected as @…" line.
  - X rotates refresh tokens on every use, so always persist the newest, as the
    Discord code already does.
- **Access tokens last 2 hours,** while Discord's last about a week. Keep the
  token's expiry in memory. Refresh before any server call within 10 minutes of
  it, and also on a `403`/`401` from the caption route, retried once. Without
  this, captions fail partway through a long event.
- `XConnectionViewModel`: same states as `DiscordConnectionViewModel`, with the
  admission check delegated to `FeedPolicyClient` with `provider = x`.

### Session storage

- Change `DiscordSessionStore` to `SessionStore(provider)`, using a separate
  storage key per provider:
  - Android preferences key
  - iOS Keychain account
  - wasm `localStorage` key
- Keep the existing Discord key names so stored sessions survive the update. Add
  a Robolectric test for that migration.

### UI (`LandingScreen.kt`, `App.kt`)

- Add a *Connect with X* button under the Discord button, shown only when
  `XConfig.isConfigured`.
- Not-a-member state: "Your X account must be an approved follower of
  @GATE_ACCOUNT. Request to follow, then try again after approval."
- The sign-out dialog names whichever provider is connected.
- Opt-in switch (Phase 4) in the gallery's account area: "Count my activity toward
  beta rewards", off by default, with one line saying what is recorded and for
  how long.

### Platform plumbing

| Where | Change |
| --- | --- |
| `secrets.properties.example` | `X_CLIENT_ID=`. A public value, like `DISCORD_CLIENT_ID` |
| `androidApp/build.gradle.kts` | `BuildConfig.X_CLIENT_ID`, and a manifest placeholder for the X scheme |
| `AndroidManifest.xml`, `MainActivity.kt` | A second BROWSABLE intent filter; forward the URL to the X broker |
| `composeApp/build.gradle.kts` | Add `X_CLIENT_ID` to `iosSecretKeys` and the generated `TranscriptionKeys` |
| `iosApp/project.yml` | `X_CLIENT_ID` in Info.plist; a second `CFBundleURLTypes` entry. Run `xcodegen`; don't hand-edit Info.plist |
| `MainViewController.kt` | Read `X_CLIENT_ID`; `handleDeepLink` routes to whichever broker matches |
| `HostBridge` / public API | The X broker's `deliver`/`isAuthRedirect` become public the same way Discord's are. Nothing else becomes public (explicit API mode) |

### App tests

- **`commonTest`:**
  - `XAuthTest`: host is x.com, scopes, PKCE, and parsing of denied, code and
    unrelated redirects.
  - `XConnectionViewModelTest`: mirrors the Discord one, plus the refresh before
    the 2-hour expiry.
  - `FeedPolicyClientTest` and `SonioxKeyProviderTest`: assert the provider
    header.
- **`androidHostTest`:** `SessionStore` per-provider keys and the Discord key
  migration.
- **iOS:** build the framework locally (`linkDebugFrameworkIosSimulatorArm64`)
  and run `xcodebuild`. CI never compiles Kotlin/Native.

## Phase 3 — web build (optional, later)

- On the web, `Main.kt` captures `?code&state` for both providers. To know which
  provider started the flow, store it in `sessionStorage` next to the nonce.
- Exchange and refresh go through `POST /v1/x/oauth/token`.
- Extend the Playwright smoke test only if the button appears on the landing page.

## Phase 4 — beta-rewards activity log

- The server side is described under *Activity log* above; the client side is the
  opt-in switch.
- **Opt-in is the recommended default,** for three reasons:
  - It keeps the data limited to people who asked (App Store 5.1.1(iii)).
  - It gives explicit consent for a new use of data first collected for access
    control (5.1.2(ii)).
  - It gives a clean legal basis for any EU users.
- Rewards are paid outside the app (PayPal). The app never handles payment
  details, and PayPal addresses are collected outside the app (e.g. by Discord DM).
- **Payout rules must never mention or depend on:**
  - App Store or Play ratings or reviews
  - installs or downloads
  - TestFlight participation itself
- Keep the reward wording out of store metadata.
- If rewards are ever drawn at random instead of paid to everyone who qualifies,
  that's a sweepstakes. App Store 5.3.1/5.3.2 then require official rules shown in
  the app.

## Phase 5 — docs and store forms (same PR as the behavior)

- `docs/privacy/index.html`:
  - Add an X row: what's sent, the scopes, and that the server stores whether
    each X user follows @GATE_ACCOUNT, by X user ID, re-checked weekly.
  - Rewrite *Retention and storage*. It currently says the service "does not
    persist ordinary users' Discord IDs", which stops being true for opted-in
    users.
  - State the 30-day retention, how to opt out, and that opting out deletes the
    record.
- **Play Console Data safety:** Personal info → *User IDs*, collected, linked,
  purposes *App functionality* and *Analytics*, optional, deletable.
- **App Store Connect App Privacy:** Identifiers → *User ID*, linked, not used for
  tracking, purposes *App Functionality* and *Analytics*.
- `docs/app-store-release-notes.md` §4.8: rewrite the answer for two providers.
  Both still are the authorization check, and neither creates an account. Expect
  this to be the review risk.
- `README.md`, `server/README.md` and `CLAUDE.md`'s secrets list: the new
  `fly secrets`, the volume, and the `Apollo-Identity-Provider` header contract.

## Verification before merge

- `./gradlew -PserverOnly=true :server:test`
- `./gradlew :mediakit:testAndroidHostTest :composeApp:testAndroidHostTest`
- `./gradlew :composeApp:allTests`
- `./gradlew :mediakit:apiCheck`
- The iOS framework build and `xcodebuild`.
- On a real Android device and the iOS simulator:
  - an approved follower gets in
  - a pending follow request is refused
  - a non-follower is refused
  - a signed-out x.com browser takes the path settled in Phase 0
  - captions still work after 2 hours (token refresh)
- Release build (`:androidApp:bundleRelease`) smoke test, because R8.
- X console: one sign-in costs one $0.01 follow check, and a second sign-in the
  same week costs nothing.
- `fly ssh` report shows an opted-in test account, and opting out removes it.

## Decisions to confirm before Phase 1

1. **What counts as an active day.** This plan counts a UTC day with at least one
   feed grant, which is roughly an app launch. Counting caption use instead would
   be a stronger signal of watching. Playback itself never reaches `:server`
   (streams come from Wowza), so watch time isn't measurable without new
   telemetry.
2. **Opt-in switch vs. recording everyone.** Opt-in is recommended.
3. **Daily re-check for people waiting on approval.** Keep it (same-day
   admission, $0.01 per waiting person per day), or re-check refusals weekly too
   (new members may wait up to 7 days)?
4. **Web build:** now, or later (Phase 3)?
