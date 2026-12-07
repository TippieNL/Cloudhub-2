# Cloud File Hub — PHP 8.2 Migration

This project is a Node-free PHP 8.2+ migration of the supplied React/Express/TypeScript file server. The runtime frontend is HTML/CSS/vanilla JavaScript and the backend uses PHP, PDO, MySQL/MariaDB, filesystem APIs, ZipArchive, PHP session authentication, public share tokens, thumbnails, and WebDAV.

## Install

Video thumbnails need no FFmpeg: without it, the first browser or phone to show a video decodes a frame and sends it back. With FFmpeg installed (`apt install ffmpeg`, or `FFMPEG_PATH` in `.env`), the server makes every video's thumbnail itself, the way it does a photo's — see **Thumbnails**.

1. Point the web server document root at `public/`, and route unknown paths to
   `public/index.php`. Apache needs `mod_rewrite`; for nginx, adapt
   `deploy/nginx-security.conf.example`. This layout keeps `.env`, `config/`,
   `src/`, `database/`, `tools/` and `storage/` outside the web root, which is a
   stronger guarantee than any deny rule. If you must serve the project directory
   itself, Apache's bundled `.htaccess` denies those paths — other servers need
   the equivalent rules configured by hand.
2. Copy `.env.example` to `.env` and change the database credentials.
3. Create/import the database with `database/schema.sql`, then create the first
   administrator with `php tools/create-admin.php admin` — the schema seeds no
   account (see **Login**).
4. Ensure the PHP/web-server user can read/write `storage/` and `storage/.thumbnails/`.
5. Large uploads use the resumable chunk API, so `upload_max_filesize` and `post_max_size` only need to exceed `UPLOAD_CHUNK_MB` (8 MB by default). A practical PHP configuration is `upload_max_filesize=16M` and `post_max_size=20M`. The application-level per-file limit defaults to 2 GB.
6. Development: `php -S 127.0.0.1:8000 -t public`.

## Public share links

Any file can be handed out as a URL that works without an account.

**The link ends in the file's own name** — `…/share/{token}/holiday.mp4` — and
it hands over the file itself. That is what makes it work in an `<img>` tag, in
`curl -O`, and in the clients that decide what a link is by looking at its
extension; it is also the name a browser suggests when the recipient saves it,
where the old `/raw` suggested a file called `raw`.

The viewer page, with the name, the size, the expiry and a download button, is
still there under the bare token, and the Share dialog offers it beside the file
link as **Open preview page**.

| Route | Purpose |
|---|---|
| `/share/{token}/holiday.mp4` | The file itself, inline and range-capable — the link handed out |
| `/share/{token}` | Viewer page for media, direct download otherwise |
| `/share/{token}/download/holiday.mp4` | The bytes, as an attachment |
| `/share/{token}/raw`, `/share/{token}/download` | The original spellings; links made before names still work |

The name is decoration — the token is the whole credential — but it is not
allowed to lie: a URL edited to end in `invoice.pdf` is redirected to the name
the file actually has rather than served under a name of the sender's choosing.

One consequence worth knowing if you deploy behind your own rules: because the
file's name is now part of the path, `/share/` has to be exempted from the
"never serve `*.log`, `*.ini`, `*.sql`" rules, or sharing `notes.log` becomes a
403. The project's `.htaccess`, `router.php` and
`deploy/nginx-security.conf.example` all do this; a rule of your own needs the
same exemption.

Possession of the token is the credential, so these routes sit outside the
authenticated API guard and no session is started for a visitor — a share link
issues no cookie and leaves no session file behind.

Create, change the lifetime of, and revoke links from the **Share** button on any
file. Lifetimes range from one hour to never; `SHARE_EXPIRY_HOURS` sets the
default for new links. Revoking takes effect immediately. Administrators can list
every live link with `GET /api/shares/list`; creating and revoking a link is
recorded in the audit trail, readable through `GET /api/security/events`.

**A link belongs to its file, not to its path.** Deleting a file — to the
trash or for good, through the API or over WebDAV — revokes its links, so a
file later saved under the same name is never served to someone holding an old
link; moving or renaming the file, or a folder above it, carries its links
along.

**What a share link does not do.** Only image, video and audio types render
inline. Everything else — documents, archives, and in particular script-capable
content such as HTML and SVG — is sent as an attachment, and the bytes always
carry `X-Content-Type-Options: nosniff` and a `sandbox` CSP, so a shared file can
never execute markup on the application's origin. Shared pages are served
`X-Robots-Tag: noindex, nofollow`.

Shared video and audio are streamed with HTTP byte ranges, so a recipient can
seek without downloading the whole file.

## Thumbnails

Every photo in the store has a thumbnail of its own: a WebP no larger than
512 px on its longer side, made once by the server with GD and kept. Galleries
— the web grid, the Android grid, the duplicate finder, the photo viewer's
placeholder — only ever load thumbnails; the original is fetched only when a
photo is opened, or by the Android app for a photo the server will not make a
thumbnail of (see **Photos the server cannot thumbnail**).

### Where they live

`storage/.thumbnails/files` mirrors the store: the same folders and the same
name, with `.webp` on the end.

| Photo in the store        | Its thumbnail                                          |
|---------------------------|--------------------------------------------------------|
| `/Photos/2026/beach.jpg`  | `storage/.thumbnails/files/Photos/2026/beach.jpg.webp` |
| `/Photos/2026/beach.png`  | `storage/.thumbnails/files/Photos/2026/beach.png.webp` |

Appending the extension rather than replacing it keeps the mapping one to one,
so two photos that differ only in extension never share a thumbnail. The
mirror sits outside the store root, so it never shows up in a listing, a
search, a quota or a WebDAV client. Paths are mapped with the same rules as
every file route — a name with `..`, a NUL or a control character has no
thumbnail path — and nothing outside the mirror is ever written or deleted.
Originals are only read, never written.

### When one is current

A thumbnail carries its photo's modification time as its own (set before it
is renamed into place), so checking one costs two stats and a 12-byte read. An
edited or replaced photo has a new time, so its thumbnail is stale at once and
is made again the next time it is shown. Two details keep that true:

- File times are whole seconds, and a file written twice within one — a WebDAV
  client creating it empty and then filling it, a photo replaced straight after
  it arrived — keeps one time across both writes. So whenever the server writes
  a file itself (an upload, a WebDAV `PUT`, a version restore) it also drops
  that file's thumbnail there and then, waiting for one being made from the old
  bytes at that moment rather than racing it. Thumbnail URLs carry the size
  beside the time for the same reason. Only a file changed twice within one
  second by something other than CloudHub can keep the first one's thumbnail
  (see **Starting over**).
- Before a thumbnail is served its WebP header is checked, and the length the
  header declares against the file's, so one that a crash emptied or cut short
  is made again rather than sent.

A file that cannot be decoded — not really an image, damaged, or declaring
more than 50 megapixels — gets a `.failed` marker beside where its thumbnail
would be, stamped with the same time, and is answered `415` or `422` without
being decoded again until the file changes. It still lists, and still opens
and downloads. (The 50-megapixel cap is measured from the header:
GD holds a decoded image at up to four bytes a pixel whatever the file's size,
so a 285 KB PNG declaring 10000x10000 pixels took one request to 704 MB, and
`memory_limit` does not see the system libgd's allocations.)

### Photos the server cannot thumbnail

Some photos the server cannot make a thumbnail of. Those over the 50-megapixel
cap are refused: a phone's 50 MP mode can come out a hair over it (8160x6144),
and 108 and 200 MP modes and panoramas are well over. So are formats its GD
cannot read, which means AVIF on most Debian and Ubuntu builds, and files whose
content is not what their name says, such as an iPhone HEIC saved as `.jpg`.
The phone decodes all of these without trouble, so the viewer showed the photo
while its tile in the grid showed a file icon for good.

Since Android 5.4.1, such a tile draws the photo itself, decoded straight down
to 512 px. It asks for the same URL as the viewer, through the same cache, so
opening the photo in the next few minutes reads it from that cache rather than
fetching it again.
The picture is then offered back to the server, which keeps it as that photo's
thumbnail, so the next phone and the web grid get an ordinary thumbnail. Only
the first picture offered is kept, until the photo changes. Only photos the
server cannot thumbnail itself take one: a client never replaces a thumbnail
the server can make. The server says it accepts these with
`"clientPhotoThumbnails": true` in `/api/files/config`, and the app offers
nothing to a server that does not. Against an older server the tile is still
drawn, but the photo is fetched again in each session that shows it, once the
5-minute cache on previews runs out, so updating the server is what makes this
a one-time cost.

A thumbnail that failed for a reason that may pass, such as a timeout or a busy
or restarting server (`408`, `429`, `502`–`504`), is asked for again twice,
after 1.5 and 4 seconds. It used to stay an icon until the folder was opened
again. That never leads to fetching the photo: several megabytes in place of a
30 KB thumbnail would only make a poor connection worse. Nor does a `400` (a
type the server makes no thumbnails of, such as SVG, which the app cannot draw
either), `401`, `403` or `404`.

Where a thumbnail is made but cannot be kept — no room, nowhere to write, or
storage that will not set a file's time, which some Android storage refuses —
the gallery is still answered with one made afresh rather than with an error,
and the scan stops with the reason (see below).

### When they are made

- **On upload.** Every way a file arrives — chunked upload, multipart, WebDAV
  `PUT`, version restore, trash restore — makes its thumbnail after the reply
  has gone. The upload has already succeeded by then: a thumbnail that cannot
  be made is logged (`[thumbnails] …` in the PHP error log) and nothing else.
  Under php-fpm the reply is finished first (`fastcgi_finish_request`); under
  mod_php or `php -S` the client is still connected, so only a handful are made
  there in a couple of seconds and the rest when they are first shown.
- **When first shown.** `GET /api/thumbnail` makes a missing, stale or damaged
  one, keeps it and serves it. One lock per thumbnail means a gallery, a second
  phone and the scan asking at once decode the photo once.
- **By the scan**, for photos that were there before — see below. Videos are
  made the same three ways where the server has FFmpeg (see **Formats**).

Renaming, moving and copying carry thumbnails along — a copy is the same
picture, so it gets its original's thumbnail without a decode. Deleting or
trashing a photo removes its thumbnail; restoring it makes a new one. A folder
renamed only in case on case-insensitive storage — a phone's shared storage —
keeps its thumbnails: "Album" is "album" there, and they used to be cleared as
though something else stood where they go.

### Photos already in the store: the scan

Photos uploaded before this version, or copied straight onto the disk, are
found by a background scan that works in three phases:

1. **walk** — lists every file in the store into a work list on disk;
2. **make** — goes through the list, making each thumbnail that is missing,
   stale or damaged and counting the ones already current;
3. **sweep** — removes thumbnails and markers whose photo has gone, and the
   300 px thumbnails of the old flat cache in `storage/.thumbnails/images`
   (the video frames clients contributed to it are moved into the mirror).

It runs in slices of about eight seconds, its place kept in
`storage/.cache/thumbnail-scan.json`, so it needs no long-running process and
no request runs long. Memory does not grow with the collection: the work list
is read from disk, not held. One slice runs at a time; another caller is told
the scan is busy. The slice holds the scan with an advisory lock where the
filesystem has one; on Android's shared storage, which has none (`flock()`
fails at once, every time), it holds it with a claim file instead, which lapses
two minutes after its slice should have ended if that slice dies. Taking the
missing lock for someone else's used to make every slice answer busy there, so
the scan never ran and the app's **Check now** came to nothing. A photo whose
thumbnail cannot be kept at all — no room, nowhere to write, or storage that
will not set a file's time — stops the slice with the reason (`507`), which the
app shows as "Stopped: … · tries again later"; it used to count every photo as
unreadable, which blamed the photos for the server's storage. A finished scan
stands for a day, and asking again within it costs nothing. Begun again, a scan makes nothing that is already current, so it
is safe to run as often as you like.

Three ways to run it:

- **The Android app** keeps it going by itself, in the background, for accounts
  that may write: on every start, through WorkManager, when there is a network
  and the battery is not low. **Settings → Photo thumbnails** shows how far it
  has got, and **Check now** checks every photo again — online, whatever the
  battery. When another client's slice holds the scan (another phone, the
  command line, or the app's own last request, which the server finishes after
  the worker that sent it has stopped), the app waits it out and asks again
  rather than taking "busy" for "done".
- **The command line**, for a large library or a cron job:

  ```bash
  php tools/thumbnails.php            # carry on, or start, until it is done
  php tools/thumbnails.php --restart  # check every photo again from the start
  php tools/thumbnails.php --status   # print the last report
  ```

- **The API**, for other clients: `POST /api/thumbnails/scan` runs one slice
  and returns the report (`{"restart": true}` begins again);
  `GET /api/thumbnails/scan` reads it. Running a slice is a write (admins and
  editors, CSRF-guarded); reading the report is open to any signed-in account.

The report has `started`, `done`, `busy`, `phase`, `found`, `processed`,
`generated`, `valid` (already current), `adopted` (video frames brought
across), `failed`, `skipped` (videos with no frame yet, images this server's
GD cannot read), `removed`, `startedAt`, `finishedAt` and `format`.
`GET /api/files/config` publishes `thumbnailFormat` and
`thumbnailScanSeconds`; a client that finds neither is talking to a server
without the scan.

### Formats

JPEG, PNG, GIF, WebP and BMP, and AVIF where the server's GD reads it
(`gd_info()`). JPEG thumbnails are turned by the photo's EXIF orientation, so a
portrait phone photo stands upright in the grid as it does when opened, and
transparent PNG and GIF thumbnails stay transparent. SVG and HEIC have no
thumbnail — GD reads neither — and show their icon.

**Videos, with FFmpeg on the server.** A video's thumbnail is a frame a little
way in (8% of its length — past an opening fade, inside even a short clip),
made here and kept in the same mirror: on upload, when first shown, and by the
scan. So clearing the thumbnail folder brings videos back exactly as it brings
photos back. `FFMPEG_PATH` in `.env` names the binary; empty looks on the PATH
and in `/usr/bin` and `/usr/local/bin` (php-fpm workers often have no PATH);
`off` turns it off. `GET /api/files/config` says which applies:
`"videoThumbnails": "server"` or `"clients"`. Every container in the video list
works — MP4, MOV, MKV, WebM, AVI, MPEG, TS, 3GP, OGV — including HEVC phone
videos browsers cannot decode, and a portrait phone video comes out upright.
FFmpeg is run with an argument list, never a shell; it may open local files
only (`-protocol_whitelist file`) and real video containers only
(`-format_whitelist`), so a "video" that is really an HLS playlist or a concat
list naming other files — or other servers — is refused, not followed. It is
stopped after 20 seconds, which is not held against the video (it is tried
again); a video it cannot read is remembered like an unreadable photo.

**Videos, without FFmpeg.** A video's frame is decoded by the first browser or
phone that shows it and posted back to `POST /api/thumbnail/video` — so a
video is decoded once for everyone, rather than re-fetched and re-decoded by
every visitor on every load. Contributed frames are validated as real
WebP/JPEG/PNG images, bounded to 256 KB and 1280px, and re-encoded to WebP
before being stored. A client still sends one for a video the server's FFmpeg
could not read. `GET /api/files/list` reports `hasThumbnail` for each video —
true where a frame is kept, or the server will make one — so a client knows
whether to fetch it or decode one itself, without having to ask and treat the
failure as an answer. Requesting a video thumbnail that has not been
generated, and cannot be made here, returns `404`.

**Frames from the Android app before 5.2 are not trusted.** That app keyed the
frames it decoded with a string that was the same for every video: the first
frame it decoded was drawn on every video tile after it, and sent to the
server as each one's thumbnail — so a folder of videos could all carry the
same picture, and deleting the thumbnails only had the app send the same
picture again. The server now refuses frames from it (it named itself only as
`okhttp/…`; 5.2 sends `CloudHub-Android/5.2`), and the first scan after
updating drops every video frame stored until then (`FRAMES_EPOCH` in
`ThumbnailService`, recorded in `storage/.thumbnails/frames-epoch`) to be made
again — by FFmpeg, or by the next client to show the video. The thumbnail
format went to 3 with it, so browsers and phones fetch every thumbnail once
more instead of showing a wrong frame they had cached for a year.

### Caching

Thumbnail URLs carry the photo's time and size and the thumbnail format
(`&t=3`), so they are immutable: served
`Cache-Control: private,max-age=31536000,immutable` with an `ETag` for the
reload case. A new format — the size went from 300 to 512 px with this one — is
a new URL, so a cache holding the old one for a year asks again. Images use
native `loading="lazy"` and declare intrinsic dimensions, and video frames are
decoded through an `IntersectionObserver` two at a time.

The Android app draws thumbnails through an image loader of its own, with a
disk cache of its own (`thumbnail_cache`: 2% of the phone's storage, between
32 and 512 MB) beside the viewer's, and one memory cache shared between them —
so opening a few full-size photos never pushes a folder's thumbnails out, and
scrolling back through a large folder is served from the phone. **Clear** under
Settings empties both.

Read-only endpoints release the PHP session lock as soon as authorization has
been decided. Without that, PHP's exclusive per-session file lock serialises
every request in a gallery no matter how many workers are free — the single
largest cost in loading a folder of images.

### Starting over

Delete `storage/.thumbnails/files` and `storage/.cache/thumbnail-scan.json`:
every thumbnail is made again when it is next shown, or by the next scan —
videos too, where the server has FFmpeg. Without it, a video's frame is sent
again by the next browser or phone that shows it: each listing of a folder lets
the app send its frames again, and a web page that decoded one earlier sends it
again rather than waiting for a reload.

### Testing it

```bash
php tests/phase50_thumbnails_test.php  # the service and the scan, on a throwaway store
php tests/http/run.php                 # and over HTTP, against the database
```

The first needs no database. It makes thumbnails from every format, checks the
mirror and the names, the edge cases (an unreadable file, a 400-megapixel
header, a name the mirror cannot hold, a path out of the store, a photo
replaced within one second, a WebDAV client's empty file filled a moment later,
a thumbnail cut short), keeps them in step through
rename, move, copy and delete, runs a scan of 250 photos in many short slices,
runs it again to make nothing, and ends by checking that no original was
changed by any of it. Where FFmpeg is installed it also makes videos in
several containers and checks each gets a frame of its own (the blue test clip's
thumbnail is blue), that frames deleted by hand are made again by the scan,
that a playlist or file list dressed as a video is not followed, that an FFmpeg
that hangs is stopped without blaming the video, and that the frames stored
before `FRAMES_EPOCH` are dropped once. The second does the same through the
real routes: an uploaded photo's thumbnail is on disk before anyone asks for
it, at 512 px and the photo's shape, and the photo downloads byte for byte as
it was sent; three uploaded videos get three different thumbnails, made again
when deleted; and a frame sent as the Android app before 5.2 is refused.

By hand, on a server that already holds photos: open **Settings → Photo
thumbnails** in the app (or run `php tools/thumbnails.php`) and watch it count
through them; `storage/.thumbnails/files` fills with the same folders as the
store. Upload a photo and its `.webp` appears beside the others within a
second. Rename it, and the thumbnail is renamed with it; delete one under
`storage/.thumbnails/files` and scroll back to it — it is made again. Open a
photo and the full original loads over the thumbnail.

## Subtitles

Drop `Holiday.srt` next to `Holiday.mp4` and the player offers it. Nothing is
uploaded through a subtitle screen and nothing is configured: the subtitle
almost always arrives in the same drag as the video, named after it, and that
is what is looked for.

**What counts as belonging to a video** — in the video's own folder, any `.srt`
or `.vtt` named after it: `Holiday.srt`, `Holiday.en.srt`,
`Holiday.nl.forced.srt`, `Holiday.en.sdh.vtt`. A name that merely starts the
same (`Holiday 2.srt`) belongs to a different film and is not claimed. A `Subs/`
or `Subtitles/` folder beside the video is read too — `Subs/Holiday/Dutch.srt`
by name, and loose files like `Subs/English.srt` only when the folder holds
exactly one video, because with two films there is nothing to say which one
`English.srt` belongs to.

**What the name is read for** — the language (`en`, `eng`, `english`, `nl`,
`dutch`, … for about forty languages), and the `forced` and `sdh`/`cc` flags,
which become the menu label: *English*, *Dutch (Forced)*, *English (SDH)*. A
tag that names nothing recognised is kept as-is, so `Holiday.commentary.srt`
reads as *commentary* rather than as a filename. `Film.hi.srt` is Hindi;
`Film.en.hi.srt` is English for the hearing impaired — the language is claimed
first, which is the only thing separating those two.

**How they are served** — `GET /api/files/subtitle?path=…` always answers
WebVTT, converting SubRip on the way out: the comma in its timestamps, its cue
numbers, its `<font color>` tags and the `{\an8}` positioning overrides of
ASS-flavoured files. A subtitle written on Windows is very often Windows-1252
rather than UTF-8, so anything that is not valid UTF-8 is converted before it
is parsed — without that, every accented character arrives as a replacement
glyph, which is precisely the half of a subtitle a person notices. The file on
disk is never rewritten. The route serves `.srt` and `.vtt` and nothing else,
so it cannot be used to read arbitrary files as text, and it is bounded at 4 MB
per file, 24 tracks per video.

`GET /api/files/subtitles?path=<video>` lists what was found, for clients that
have a path and no page. The web player does not use it: `/play` renders the
list into the page it was already building, so the menu is right the first time
it is opened.

**In the player** — the subtitles button appears only when there is something
to show, `C` turns them on and off, and the cues drop to the bottom of the
frame when the controls auto-hide. Cues are drawn by the player rather than by
a `<track>` element, which is what makes them survive fullscreen and keeps them
styled the same everywhere.

The choice is remembered as a *language*, not as a file: turn on Dutch for one
film and the next film's Dutch track — a different file with a different name —
comes on by itself. Nothing is selected until you pick something once.

**Adding one** — "Add subtitles…" on any video, in the web app's file menu and
in the Android file sheet. It asks for a language code, offering whatever the
file's own name claims (`The.Film.2024.WEB-DL.nl.srt` → `nl`, while `WEB-DL` is
not a language and is not offered), and puts the file beside the film under the
name above. There is no upload endpoint for subtitles and nothing to keep in
step afterwards: the naming *is* the wiring, which is why it is worked out for
you rather than left as something to get right by hand.

Replacing a track that is already there asks first and goes through the trash,
like any other delete. A file that is not a `.srt` or `.vtt`, or one over the
4 MB the server will read, is refused before it is sent — it would otherwise
upload happily and then never appear in a menu, which looks like the feature
being broken rather than the file being wrong.

Public share links have no subtitles. The token is a credential for one file,
and serving the files beside it would quietly widen what was shared.

## Tests

Two suites, and both run on every push (`.github/workflows/ci.yml`):

```bash
php tests/run.php                 # scripts pinning decisions in the source
php tests/http/run.php            # the API, over real HTTP against a real database
php tests/http/two_factor_run.php # SMS two-step verification, the same way
```

The first is plain PHP check scripts — no framework or Composer install is
needed, and a script fails the run if it exits non-zero or emits any
warning/notice. They are regression pins: they assert the source still *reads*
a certain way, which is what stops a later edit quietly undoing a decision, and
they have caught real reverts. The database-schema checks read
`database/migrate.php` rather than connecting, so this suite needs no MySQL.

The second asserts the application *works*. It starts its own server, signs in,
and makes real requests — sign-in and CSRF rejection, a chunked upload and a
byte-range fetch, share links created, reused and revoked, versions kept and
restored, trash and restore, a viewer being refused a write, and photo
thumbnails kept in step with their photos. This one does
need a migrated database and an admin account, which the workflow sets up.

The third does the same for two-step verification (see **Two-step verification
(SMS)**): it starts its own CloudHub servers and a stand-in SMS gateway, reads
the codes the gateway is handed, creates its own accounts and removes them when
it is done.

CI brings a MariaDB service container rather than a lighter stand-in: the
schema is MySQL-specific throughout — `information_schema` probes,
`ENGINE=InnoDB`, `ENUM`, prefix indexes — and testing a dialect nobody deploys
would prove very little. The Android job runs the JVM tests against that same
database, so the live API tests run instead of skipping -- the two-step ones
against a second server that "texts" into its development outbox.

## Required PHP extensions

`pdo`, `pdo_mysql`, `fileinfo`, `json`, `mbstring`; `zip` for multi-file ZIP downloads; `gd` for image thumbnails. OpenSSL is recommended. Remote storage protocols may additionally require `ftp`, `ssh2`, cURL, or an OS SMB client when those adapters are enabled.

## Migration map

- `server/index.ts`, `routes.ts` → `public/index.php` front controller/router.
- `server/config.ts` → `config/config.php` + `.env`.
- `server/auth.ts` → `src/Services/Auth.php` session authentication with CSRF protection.
- `server/fileRoutes.ts` → file API routes in `public/index.php` + `FileService`.
- `server/webdav.ts` → `src/Services/WebDav.php`.
- `server/shares.ts` → MySQL-backed `share_links` routes. Unlike the original in-memory Map, links survive restarts.
- `server/thumbnails.ts` → browser-decoded video frames plus GD/WebP image thumbnails and `.thumbnails` cache.
- `server/storage.ts`, `shared/schema.ts` → PDO repository + `database/schema.sql`.
- `client/src/App.tsx`, `file-manager.tsx`, `upload-dialog.tsx` → `views/pages/app.php`, `public/assets/js/app.js`, `public/assets/css/app.css`.
- React Query/Wouter/Radix/shadcn/Tailwind/Vite → native fetch, History/URL routing, HTML controls, deployable CSS; no Node build is required.

## Behaviour implemented differently

Share links are stored in MySQL instead of memory, improving restart persistence. The React component tree is replaced with server-delivered HTML and browser JavaScript. Image thumbnail generation uses GD. Video thumbnails are generated client-side with the browser's native video decoder and Canvas; the server only provides authenticated range-capable media streaming. WebDAV remains filesystem-backed and keeps the original methods: OPTIONS, PROPFIND, GET, PUT, DELETE, MKCOL and MOVE.

## Current limitation

The supplied project contains FTP/SFTP/SMB/HTTP storage-adapter logic. Server records, activation/default management, local file management, uploads, sharing, thumbnails and WebDAV are migrated. Protocol-specific remote browse/test/upload implementations require the corresponding PHP extension or system client and are not enabled by default in this portable build; the UI identifies configured remote servers rather than pretending those transports work without their runtime dependencies.


## Subdirectory installation

The application detects its own URL base path, so it runs at the web root (`/`)
or in a subdirectory such as `/Cloud-File-Hub-PHP/` with no configuration. API
requests, assets, in-app navigation and generated share links all follow the
detected base path.

Two entry points exist, and the one that runs decides where static assets are
requested from (see `Http::assetBase()`):

- **`public/index.php`** — used when the document root is `public/`. Preferred:
  it keeps `.env`, `config/`, `src/`, `database/` and `storage/` outside the web
  root entirely.
- **`index.php`** in the project root — used when the project directory itself
  is the document root, for example a shared host that serves a subdirectory.

For Apache, enable `mod_rewrite` and `AllowOverride All` so the bundled
`.htaccess` can route clean URLs and deny the application's internals. For nginx,
adapt `deploy/nginx-security.conf.example`. Any server must send unknown paths to
the front controller, otherwise clean URLs — including `/share/<token>` — will
404.

For PHP's built-in server, from inside the project directory:

```bash
php -S 0.0.0.0:8000 -t public      # open http://localhost:8000/
```

or, to serve the project from a parent directory as a subdirectory install:

```bash
php -S 0.0.0.0:8000 router.php     # open http://localhost:8000/
```

## Login

Authentication is database-backed and uses PHP sessions. **No account is created
for you.** Since Phase 4 the schema deliberately seeds no user, so create the
first administrator yourself:

```bash
php tools/create-admin.php admin
```

The tool prompts for a password (minimum 12 characters), stores an Argon2id hash
where available, and gives the account the `admin` role. Run it again with the
same username to reset that password. A role can be passed as a second
argument — `php tools/create-admin.php alice editor` — which is how non-admin
accounts were created before the Users screen existed.

## Two-step verification (SMS)

Any account can add a second step to signing in: after the password, a
six-digit code texted to the owner's phone. It is off for every account until
its owner turns it on, and nothing about signing in changes for accounts that
leave it off. SECURITY.md has the threat model and what SMS does not protect
against.

**For a person.** **Security** → **Two-step verification** → **Turn on**: enter
a mobile number in international format (`+31 6 12345678`; `0031…` and the
`(0)` printed on business cards are understood, a local `06…` is not, because
guessing a country sends a code to a stranger) and the current password; type
the code that arrives. Ten recovery codes are then shown once — copy or
download them. From then on signing in asks for the code; **Use a recovery
code instead** is the way in without the phone. The same panel changes the
number, turns it off and makes new recovery codes.

| Change | Asks for |
|---|---|
| Turn on | password + code texted to the new number |
| Change number | password + code texted to the new number, and first a code from the current phone (or a recovery code) unless this session proved it in the last 10 minutes — signing in counts |
| Turn off | password + code from the current phone, or a recovery code |
| New recovery codes | password + code from the current phone, or a recovery code |

The old number is texted when the number changes or two-step verification is
turned off, so a change nobody asked for does not go unnoticed.

**Lost phone.** Sign in with a recovery code, then **Change number**: having
just signed in, only the new number's code is asked for. Without recovery codes
either, an administrator resets it from the **Users** screen (**Reset
two-step**, which asks for the administrator's own password, is audited, and
texts the owner's phone); the account then signs in with its password until its
owner turns it on again. An administrator cannot reset their own this way — it
would bypass the phone — so for the only administrator, the server's operator
runs:

```bash
php tools/reset-two-factor.php <username>
```

**Codes and limits.** Codes are six digits from `random_int()`, stored only as
an HMAC under `TWO_FACTOR_SECRET`, single-use, and valid for
`TWO_FACTOR_CODE_TTL_SECONDS`. Each survives `TWO_FACTOR_MAX_ATTEMPTS` wrong
guesses; asking for another replaces it and waits `TWO_FACTOR_RESEND_SECONDS`.
Per hour, at most `TWO_FACTOR_SMS_PER_HOUR` texts go to one account and to one
number, `TWO_FACTOR_SMS_IP_PER_HOUR` from one address, and after
`TWO_FACTOR_FAILURES_PER_HOUR` wrong codes (or recovery codes) for one account
— `TWO_FACTOR_IP_FAILURES_PER_HOUR` from one address — verification is refused
until the hour has passed. Recovery codes are 16 characters (79 random bits),
stored as SHA-256, and each works once.

**Sessions.** A correct password for such an account gives the session a new
ID and CSRF token and remembers which account is waiting — but no signed-in
user, so every route, WebDAV included, answers it `401` exactly as it answers
someone signed out. Only the code signs it in, with another new ID. The wait
lasts 15 minutes. When an account turns two-step verification on, its other
sessions that only ever proved the password — another browser, or the Android
app — are signed out within a minute; the session that turned it on carries on.

**What the server needs.**

1. `php database/migrate.php` — adds two nullable columns to `users`, the
   tables `two_factor_challenges` and `two_factor_recovery_codes`, and new
   values to `login_attempts.scope`. Nothing is dropped or rewritten, and every
   account starts with it off. Until it has run, sign-in works exactly as
   before and the settings panel says the database needs updating. Without a
   PHP command line (phpMyAdmin or Adminer only), run
   `database/migrations/20261009_two_factor.sql` against the CloudHub database
   instead: the same changes as plain SQL, and safe to run again.
2. An SMS gateway in `.env` (examples in `.env.example`):

   | Setting | |
   |---|---|
   | `SMS_DRIVER` | `twilio`, `webhook`, or `log` (development only); empty: nobody can turn two-step verification on |
   | `SMS_FROM` | sender number (E.164) or alphanumeric sender ID |
   | `SMS_APP_NAME` | the name in each message (default `CloudHub`) |
   | `SMS_TIMEOUT_SECONDS` | how long to wait for the gateway (default 10) |
   | `TWILIO_ACCOUNT_SID`, `TWILIO_AUTH_TOKEN` | for `twilio`; `TWILIO_MESSAGING_SERVICE_SID` may replace `SMS_FROM` |
   | `SMS_WEBHOOK_URL`, `SMS_WEBHOOK_TOKEN` | for `webhook` |
   | `TWO_FACTOR_SECRET` | 32+ random bytes, hex: `php -r 'echo bin2hex(random_bytes(32)), PHP_EOL;'` |

   **Twilio**: create an account, get a sending number (or a messaging
   service), allow the destination countries in Twilio's SMS geographic
   permissions, then set `SMS_DRIVER=twilio`, the account SID, the auth token
   and `SMS_FROM`. Messages go out with one HTTPS POST; no SDK is needed.

   **Webhook**: anything that takes `POST {"to", "from", "message"}` as JSON
   with an optional `Authorization: Bearer <SMS_WEBHOOK_TOKEN>`, and answers
   2xx when it accepted the message (400/422: the number was refused; anything
   else: unavailable). That fronts a provider there is no driver for. Plain
   `http://` is accepted only for this machine or a private network address.

   **An Android phone with a SIM** sends the texts for free with an SMS
   gateway app — on the phone CloudHub runs on, if it has a SIM, or any phone
   on the same network. `SMS_WEBHOOK_FORMAT` speaks the two common apps'
   own APIs:

   | App | In the app | `.env` |
   |---|---|---|
   | Traccar SMS Gateway | enable the HTTP API; note the address (port 8082) and the API key | `SMS_DRIVER=webhook`<br>`SMS_WEBHOOK_FORMAT=traccar`<br>`SMS_WEBHOOK_URL=http://<phone-ip>:8082/`<br>`SMS_WEBHOOK_TOKEN=<API key>` |
   | SMS Gateway for Android ([sms-gate.app](https://sms-gate.app)) | start the Local Server; note the address (port 8080) and the username and password | `SMS_DRIVER=webhook`<br>`SMS_WEBHOOK_FORMAT=smsgate`<br>`SMS_WEBHOOK_URL=http://<phone-ip>:8080/message`<br>`SMS_WEBHOOK_TOKEN=<username>:<password>` |

   Use `127.0.0.1` as `<phone-ip>` when the app runs on the same phone as
   CloudHub; otherwise give that phone a fixed address on the network. Let the
   app run in the background (exempt it from battery optimisation), and mind
   that the texts are paid for by that SIM's plan. Both formats are built to
   the apps' published APIs and tested against stand-ins as strict as the
   apps (Traccar's refuses a `Bearer` prefix and any extra field).

   **Development**: `SMS_DRIVER=log` with `APP_ENV=development` writes each
   message, code included, to `logs/sms-outbox.log` instead of sending it. With
   any other `APP_ENV` it is refused and texts are off.

   A driver that is named but cannot work — missing credentials, the outbox in
   production, a plain-HTTP webhook to the internet, a gateway app's format
   without its key — is logged once to PHP's error log, as `[sms] …` naming
   the setting at fault, and treated as no gateway: the app and the web page
   then say *"no text-message service is set up on this server"*. That never opens a way round
   the code: accounts that have it on can then only finish signing in with a
   recovery code. The same holds when the gateway is down or slow; the person
   is told the text could not be sent and can try again or use a recovery code.

**API.** The web app uses these; another client can too.

| Route | |
|---|---|
| `POST /api/auth/login` | unchanged for accounts without it. For one with it: `401` `TWO_FACTOR_REQUIRED`, with `twoFactor` (`phoneEnding`, `codeLength`, `smsAvailable`, `codeSent`, `resendIn`, `expiresIn`) and a fresh `csrfToken`. No text is sent yet |
| `POST /api/auth/two-factor/send` | text a code; `429` with `Retry-After` while waiting, `503` when no text can be sent |
| `POST /api/auth/two-factor/verify` | `{"code"}` or `{"recoveryCode"}`; the usual sign-in answer on success |
| `POST /api/auth/two-factor/cancel` | give up the sign-in |
| `GET /api/auth/status` | also carries `twoFactor` while a sign-in waits for its code |
| `GET /api/users/me/two-factor` | the caller's settings: `enabled`, `phoneEnding`, `recoveryCodesLeft`, `available`, … |
| `POST /api/users/me/two-factor/start` | `{"action": "phone" \| "disable" \| "recovery", "currentPassword", "phone"?, "method"?: "recovery"}` |
| `POST /api/users/me/two-factor/confirm` | `{"code"}`, or `{"recoveryCode"}` for the current phone; a change of number may answer `"done": false` and ask for the new number's code next |
| `POST /api/users/me/two-factor/resend`, `…/cancel` | |
| `DELETE /api/users/{id}/two-factor` | administrator reset, `{"currentPassword"}` |

The `/api/auth/two-factor/*` routes check CSRF themselves; the others sit behind
the same guard as every other route. Refusals carry stable codes —
`TWO_FACTOR_CODE_INVALID` (with `attemptsLeft`), `TWO_FACTOR_CODE_EXPIRED`,
`TWO_FACTOR_LOCKED`, `TWO_FACTOR_RESEND_COOLDOWN`, `SMS_UNAVAILABLE`, … — and
answers name at most a number's last two digits. The Users list
(`GET /api/users`) gains `twoFactorEnabled`, never a number.

**The Android app** asks for the code too, from version 4.3: after a right
password it texts the code, takes it (or a recovery code), and keeps the same
limits and countdowns as the web app; **Settings** → **Two-step verification**
turns it on and off, changes the number and makes new recovery codes. See
*Android app* → *Two-step verification*. Version 4.2 and earlier show the
server's message — *"This account uses two-step verification…"* — instead of
signing in, and cost no text message: an account that turns this on needs the
web app or 4.3.

## Installing as an app

CloudHub is a progressive web app. On Android, Chrome offers **Install** from
its menu, or the header shows an Install button once the browser decides the
app qualifies; on iOS use Share → Add to Home Screen, which is the only route
Safari offers. Installed, it launches without browser chrome, with its own
icon and a splash screen drawn from the manifest's colours.

Two pieces are generated by PHP rather than served as static files, because
both have to know where the application lives — `basePath()` may be a
subdirectory, and `assetBase()` can differ from it again depending on whether
the document root is the project or `public/`:

- `GET /manifest.webmanifest` bakes the real `start_url`, `scope` and share
  target into the manifest.
- `GET /sw.js` serves the worker with `Service-Worker-Allowed`. A worker's
  scope defaults to its own directory, so one served from `/assets/js/` would
  control nothing.

Icons are committed so a deployment needs no build step, but they are drawn by
`php tools/make-icons.php` so the set stays consistent. The maskable variant
keeps the mark inside the safe zone because launchers crop icons to their own
shape.

**A service worker needs a secure context.** Over `https://` or on
`localhost` everything below works; served over plain `http://` to a LAN
address the registration is refused by the browser and CloudHub runs as an
ordinary web page — no install, no offline. That is a browser rule, not a
setting.

## Android app

`android/` holds a native Android client, written in Kotlin with Jetpack
Compose. Build it with:

    tools/build-apk.sh

The script installs the Android SDK on first run, generates a signing keystore
if there is not one, and prints the APK's path and signing fingerprint. The
result is at `android/app/build/outputs/apk/release/app-release.apk` — sideload
it.

CloudHub is a PHP server, so the app is a **client**: it asks for your server's
address on first launch and remembers it. One APK works for any deployment.

### The server address

Type it as you would in a browser: `files.example.com`, `192.168.1.10:8080`,
or with `https://` or `http://` in front. An address typed without a scheme is
tried over https first. If https finds nothing there that speaks it, and the
address is on a private network, it is tried again over plain http. That means
a home server on the LAN or reached over a VPN or Tailscale: `10.x`, `172.16–31.x`,
`192.168.x`, Tailscale's `100.64–127.x`, IPv6 ULA, `localhost`, a name with no
dot, and `.local`, `.lan`, `.home.arpa`, `.internal` and `.ts.net` names. Over
Tailscale the connection is encrypted by the tunnel anyway.

A public address is never tried over http unless you type `http://` yourself,
since your password would then cross the internet unencrypted. Instead the
error says to type `http://` in front, and what that costs. Nor does a
certificate question or a timeout ever lead to http. Before 5.4.1 a bare
`100.101.102.103:8080` for a plain-http server failed with "Unable to parse TLS
packet header". Other failures are now in words too: no server by that name,
no answer in time, nothing on that port, a certificate made out to another
name. Something that answers but is not a CloudHub, such as another web
server's page or another program's JSON, is no longer taken for one: a CloudHub
answers with its CSRF token, or refuses in its own error format.

### Why native rather than a WebView

The first Android build wrapped the web app in a WebView. That works, but a
WebView is not Chrome: downloads (which the page performs by clicking an anchor
at a `blob:` URL), the clipboard and `target="_blank"` all had to be
re-implemented by hand before the page behaved. A native client talks to the
same REST API directly, so none of that indirection exists — and it can do
things the page cannot, like swipe between photos and keep uploading with the
app closed.

### What it covers

Sign in, browse with thumbnails, an immersive photo viewer (pinch, double-tap
and pan, swipe between photos, Share, Download, Details), video and audio
playback, download to the device, upload from the
gallery, the camera, a recorded clip, the file browser or the Android share
sheet, new folder, rename, delete to trash, move, copy, recursive search, trash
restore and empty, share links, and favorites.

Search filters the folder on screen as you type; **All folders** (or the
keyboard's search key) searches every folder from the root, whichever folder
is open. Against a server that answers in slices (Cloudhub-web) results appear
within a couple of seconds and grow until the whole storage has been searched;
once All folders is on, editing the query searches again after a pause.

**Not covered**, deliberately: Users, Storage usage, Storage servers and the
security event log — four administrator screens that stay in the browser. There
is no offline mode; the progressive web app has one.

### Browsing files

A folder that is loading draws placeholder cards with a slow shimmer rather
than a spinner, and they are built from the *same* card layout as the real
thing — so content arriving changes colour, not position. The number of
placeholders comes from the grid actually on screen, so a tablet fills its
viewport and a phone does not over-draw. A folder that lists quickly never
shows one at all, and one that does show is held briefly so it cannot blink.

Cards give slightly under the finger, arrive staggered when a folder opens
(only the first screenful — scrolling never pays for an animation), and re-flow
rather than snap when you filter. Thumbnails hold their place while they load
and crossfade in. Folders get a tinted mark rather than another grey glyph.

Breadcrumbs are ripple-carrying targets that scroll to the folder you just
opened. The search field lifts on focus and its clear button animates in.
Changing folders cross-fades the title; switching grid and list cross-fades the
icon.

Under **Accessibility > Remove animations** the shimmer holds still, cards
arrive without a stagger, and nothing drifts. Placeholders are hidden from
screen readers — TalkBack hears "Loading this folder" once instead of a dozen
empty cards read as content.

**What that used to cost.** Every thumbnail ran a shimmer clock of its own and
read it while composing, so each one was rebuilt every frame — and went on
being rebuilt after its picture had arrived, for as long as it stayed on
screen. Since 5.4 one clock serves the whole screen. It runs only while
something is actually loading, and it is read while drawing, so the sweep
repaints without rebuilding a card. The opening stagger is read the same way,
where it used to rebuild the whole list on every frame of it. Cards are now
keyed by path: the re-flow promised above needs that, and without it filtering
changed what each position showed rather than moving anything. A path the
server lists twice is shown once, since a key used twice would crash the grid.
A folder is sorted once, not again for every selection, snackbar and keystroke
in the filter box.

**An empty folder and a failed one are no longer the same screen.** A listing
that fails now says so and offers **Retry**; it used to flash the error through
a snackbar that cleared itself and then report "This folder is empty" about
files it had never managed to ask for. "Nothing matched" is likewise its own
state, distinct from a folder that really has nothing in it.

**The folder you opened last is the one you see.** Opening a folder while
another was still loading let the two answers race, and whichever came back
last was shown, so a slow folder could replace the one you had already moved
on to. A folder that failed also left the previous folder's path behind, so
**Retry** and **Refresh** asked for the folder *before* the one that failed.
Each load now replaces the one in flight. The failed folder is the one named,
and Retry and Refresh ask for it.

**A delete from the browser asks first.** The photo viewer always did. A file's
menu and the selection bar sent a folder, and everything in it, to the trash
on one tap. Both now say what is going ("Delete Holiday?", "Delete 12
items?"). **Empty** in the trash is the one delete that cannot be undone, and
it now asks as well.

**Every photo gets a picture.** A photo the server will not make a thumbnail
of — over its 50-megapixel cap, or in a format its GD cannot read — showed a
file icon in the grid while the viewer opened it fine. Since 5.4.1 its tile is
drawn from the photo itself, and a thumbnail that failed for a reason that may
pass is asked for again before the icon is drawn. See **Photos the server
cannot thumbnail** under Thumbnails.

**A PDF opens.** A file with no viewer in the app (a PDF, a text file, a
document) is handed to an app on the phone that has one. Before 5.4 that app was
handed the file's address on the server, which nothing but this app can open:
every request needs this app's session, and a server with its own certificate
is trusted by this app alone. So a PDF opened a browser at a sign-in error. Now
the file is fetched first, with "Opening…" while it comes, and offered
read-only through the app's `FileProvider`, the same way a shared photo is.

The file menu also shows **Properties** — type, size, when it changed and where
it lives, all from the listing the app already has.

Folders have no preview image: CloudHub's listing does not carry one, and
building a mosaic would mean one extra request per folder on screen.

### Colours

The theme names every role it uses, including the ones nothing obviously
touches. That is not tidiness: `lightColorScheme()` fills anything left unset
with Material's *baseline* palette, which is purple. `surfaceContainer` is what
a `DropdownMenu` paints with, so an incomplete scheme gave this blue app a
lavender overflow menu, and `surfaceTint` put a lilac cast on every raised
surface. A unit test fails the build if a role is ever left at a tinted
baseline value again — matching a *neutral* baseline, like pure white for the
lowest container in a light theme, is a coincidence and allowed.

### Signing in

A gradient background with two soft colour fields drifting behind a translucent
card, the launcher's own cloud mark above it, and the parts of the form fading
and rising into place in sequence. The password can be revealed to check a typo.
The button becomes a spinner and then a check mark, holding just long enough to
read before the files appear; a rejected password shakes the card and names what
went wrong under the field it belongs to.

Under **Accessibility > Remove animations** all of that stops: the background
holds still, nothing shakes, and the form is simply there. The states still
change — instantly.

The server's address is shown under the title, percent-decoded — a CloudHub
installed in a folder with a space in its name reads as `Cloud File Hub`, not
`Cloud%20File%20Hub`. It is there so you can check which server is about to get
your password, and encoding made that harder.

**Remember my username** stores the name and nothing else. It is deliberately
not "keep me signed in", which the app does anyway: the session cookie already
survives a restart, so a box promising it would be describing something that
happens either way.

There is no sign-up, password reset or social sign-in, because CloudHub has
none of them — accounts are made on the server with `tools/create-admin.php`,
and the API accepts a username and a password. The one link is **Use a
different server**, which is the only route back to the address screen.

Launching with a session that is still good no longer flashes the login form:
the app shows the mark while it asks the server, then goes where the answer
says.

A session the server has ended — timed out, the account disabled, or two-step
verification turned on from another device — returns to this screen with
*"Your session ended"*, rather than leaving a file list that cannot load.

### Two-step verification

The app signs in to an account with two-step verification whichever way its
server sends codes: by **email** (the email-only server, Cloudhub-web), by
**text message** (this server, see **Two-step verification (SMS)**), or either,
per account, on a server that does both. Since 5.3 it reads all three kinds of
answer into one picture (`net/Models.kt`), so every screen names the right
thing: the masked address (`k•••@example.com`) or the number's last digits,
"the code from the email" or "from the text message". Up to 5.2 the app spoke
only of texts, and against an email server it said "texted code" and could not
turn email codes on from Settings.

A right password turns the card into the code step: the code is sent as it
opens, the number pad comes up, and the sixth digit checks it — **Verify** is
there for anyone who expects a button. **Send a new code** counts down the
server's wait; **Use a recovery code instead** takes one of the saved codes;
Back, or **Back to sign in**, returns to the password and makes the code that
was sent stop working. A wrong code shakes the card, empties the field and says
how many tries are left; a sign-in that waited too long (15 minutes) goes back
to the password. If the app is closed while the code is being fetched from
the mail or messages app, it reopens on the code step, with the code already
sent still good. When the server cannot send a code — no mail server, or an
account turned on for texts on a server that now only emails — the step asks
for a recovery code and says why. Nothing is signed in until the server has
checked the code.

**Settings** → **Two-step verification** shows whether it is on and how codes
come, and offers what the server can do: **Turn on** (by email, by text, or
both to choose from), **Change email address** or **Change number**, **Use
email instead** or **Use text messages instead** on a server that does both,
**Add email address** for an account on with nowhere to send codes, **New
recovery codes** and **Turn off** — each with the current password and a code,
the same as the web app's **Security** panel. New recovery codes are shown
once, numbered, with **Copy** (marked sensitive, so Android 13 and later keep
them out of clipboard previews) and **Share** (to a password manager or a
note); leaving without saving them asks first. **No access to your email?**
(or phone) answers the current address with a recovery code.

The app reads neither the email nor the text message. The keyboard's or the
mail app's suggestion of the newest code fills the field where the phone
offers it; otherwise it is typed. Reading messages directly would need
permissions, or Google Play services (the SMS Retriever API), that a
self-hosted app should not depend on.

`TwoFactorEmailIntegrationTest` proves the email calls against a running email
server: point Cloudhub-web at its stand-in SMTP server
(`tests/http/smtp_sink.php`) and set `CLOUDHUB_TEST_EMAIL_2FA_URL` and
`CLOUDHUB_TEST_MAIL_SINK` (the sink's `received.jsonl`); without them it skips.

### Settings and Storage

Both live in the overflow menu.

**Storage** answers one question first: how much is left, in words, above a
bar. What "left" measures against is whichever ceiling actually applies —
your own quota if one is set, otherwise the whole-store limit, otherwise the
disk itself. That last case matters on a self-hosted box: with no limit
configured the drive *is* the ceiling, and calling it unlimited while the disk
fills up would be a comfortable lie. Past 90% the bar turns red. Below it:
files and folders, what the trash holds, and what the version history costs.
Admins also get the per-account breakdown and a recalculate button.

Every account can see its own figures, over a new **`GET /api/storage/me`**.
`/api/storage/usage` is admin-only, so before this a user with a quota had no
way to see how much of it they had used — they found out when an upload came
back 507. The per-account route never forces a fresh measurement (walking the
whole store stays an admin action), and it sweeps the ledger exactly as the
quota check does, so the number on the screen is the number that will refuse an
upload.

The overflow menu carries an icon on every item and marks the sort actually in
force — three lines reading "Sort by …" with nothing to tell them apart left you
unable to see how a folder was sorted without changing it to find out.

**Natural Number**, under Sort by beside Name, reads the numbers in a name as
numbers: "File 2" before "File 10", "Image 2.jpg" before "Image 10.jpg", and
"1.2.3" before "1.2.10" — dotted numbers section by section, the way versions
are read, so "1.9" comes before "1.10". Letters compare without regard to case,
as under Name, and folders still come first, by the same rules. The name before
its extension is compared first, so "photo.jpg" stays ahead of "photo 2.jpg",
"photo-2.jpg" and "photo_2.jpg" alike; character by character, the space and
hyphen sort before the dot and the underscore after it. Names that read the
same are settled the same way every time: fewer leading zeros first ("File 1"
before "File 01"), then upper case before lower. Name, Newest and Largest are
unchanged. The web app has no separate option because it needs none: its Name
sort already compares numbers this way.

**The sort is remembered**, whichever it is, and so is grid or list: the app
opens the way it was left, as the web app does with its localStorage. Both are
saved the moment they are chosen — from the menu, the toggle on the bar or the
switch in Settings — and read back when the app starts; a saved sort this build
does not know opens at Name. The grid switch in Settings used to be saved and
never read, so every launch opened in the grid whatever it said; it now decides,
and it and the bar's toggle are one setting.

**Preview size** (Android 5.5) makes the grid's cards larger or smaller, in four
steps:

| Size | Narrowest card | Columns on a phone (360–430 dp) |
|---|---|---|
| Extra small | 72 dp | 4 |
| Small | 100 dp | 3 |
| Medium — the default, the grid as it was | 158 dp | 2 |
| Large | 300 dp | 1 |

A size is the narrowest a card may be, and the grid fits as many as there is
room for, so a tablet or a phone on its side gets more columns at every size.
There are three ways to change it, and they are one setting: **pinch** the grid
(fingers apart for larger, together for smaller, one size per pinch, with a light
tick as it changes), the **−/+ under Preview size** in the overflow menu (the menu
stays open, so the grid can be watched changing behind it), and the same control
in **Settings → Appearance**. It is remembered like the sort, and the Favorites
grid uses it too. The list view keeps its one size of row; the menu offers the
control only in the grid. Changing size keeps your place: the file at the top
of the screen stays there.

Extra small cards show the name on one line beside the menu, without the size —
at four across there is room for about six characters of a name, which is the
price of seeing twice as many files. One finger still scrolls, taps and
long-presses as before; a pinch is only ever two fingers.

**Large draws the photo, not the thumbnail.** The server's thumbnails are 512 px
on their longest side, which fills a Medium card, but one card across a phone is
about 1,000–1,400 px wide and a stretched thumbnail is plainly soft. So at Large,
and only where a card is more than 640 px wide, a photo's card draws the
thumbnail first and then the photo itself over it — the same URL and cache as
the viewer, so opening it afterwards costs nothing, decoded at the card's size
and as a still. That is several megabytes per photo instead of about 30 KB,
which matters on mobile data; every other size downloads exactly what it did
before. If the photo does not come, the thumbnail stays. Videos keep the
server's 512 px frame at every size.

**Settings** covers what previously needed a reinstall: the account and its
role, changing your own password, the server address and how to change it,
storage, the duplicate finder and photo thumbnails, the theme (system, light or dark — the app
used to follow the phone with no override), whether folders open as a grid or a
list and the size of the grid's previews, how many videos have a saved position and a way to forget them, the
thumbnail and video caches with a way to clear each, how many uploads are still
queued, and signing out.

It reads as a settings screen now rather than a page of links. Everything used
to be the same shade of blue at the same weight, so "Use a different server"
and "Forget saved positions" — which throws away every remembered position —
were indistinguishable at a glance. Rows are grouped into cards under quiet
headings, each with an icon to find it by and its control on the right;
**only what is destructive is red**, and the two things that cannot be undone
(forgetting positions, signing out) ask first. The theme is one segmented row
instead of three radio buttons and 150dp of screen, and the account is a name
and a role rather than two table rows.

The status and navigation bar icons follow the theme chosen here, not just the
phone's: they used to follow the phone either way, so a dark theme forced on a
light phone had dark icons on a dark bar. A phone in dark mode also launches
onto a dark window instead of flashing the light one before the first frame. A
theme forced in Settings cannot reach that first window — the system draws it
before the app has run — so a forced theme still opens on the phone's colour
for a moment.

**Photo thumbnails** says how far the server has got making a thumbnail for
every photo already in the store — "Preparing · 1,200 of 5,000", then "All
5,000 ready" — while the app keeps that going in the background (see
**Thumbnails**); **Check now** checks every photo again. It is there for
accounts that may write, since running the scan is a write; everyone else's
thumbnails are made as their photos are first shown. A check asked for with no
connection says "Waiting for a connection…" until it can start; one the server
refused says why ("Stopped: … · tries again later") and is tried again by
itself; and against a server from before the scan there is nothing to press.

**Clear** under the thumbnail cache now empties the cache the app actually
draws from. It used to build a new image loader to clear, which emptied that
loader's own memory cache — empty by definition — and left every thumbnail on
screen in memory.

Since 5.4 the cache sizes and the upload count are measured off the main
thread, and show "…" for the moment that takes. Settings used to walk both
cache folders while drawing itself, and walk them again on every redraw. That
meant every tick of the thumbnail scan above, so a cache of thousands of files
stalled the screen it was on. Clearing a cache moved off the main thread too.

Signing out forgets the session the app holds in memory, not only the saved
copy. Before 5.4 the old session went on being sent until the app was closed,
and was written back to disk with the next cookie the server set.

### The photo viewer

The photo has the whole screen — behind the status and navigation bars as well
as between them — and the controls are drawn over it rather than beside it, so
showing and hiding them never moves the picture. A tap hides them together
with the system bars (immersive mode); a swipe in from an edge brings the bars
back for a moment without leaving it, and another tap brings everything back.
Zooming in hides them too. However the viewer is left, the bars come back with
it, and over the viewer and the player their icons are always light — they
were dark-on-black in the light theme.

At the top: the name, a small **3 of 12** (not shown for a single photo), and
the star. At the bottom: **Share**, **Download**, **Details** and **More**.

- **Share** sends the photo itself: a messaging app wants the picture, not a
  link to a server it cannot sign in to. The bytes are usually on the phone
  already — the viewer downloaded them to draw the photo — so they are copied
  out of the image cache, not fetched again, into one cache folder the app's
  FileProvider exposes (`res/xml/file_paths.xml`). The app chosen gets read
  access to that one file; copies are cleared after a day, since the receiver
  may read it long after the share sheet closes. No permission is involved.
- **Download** saves it to Downloads, exactly as the file menu does.
- **Details** adds what the photo says about itself to the usual properties:
  when it was taken, its size in pixels (the right way up, for a photo stored
  sideways), the camera, and the exposure. They are read from the same cached
  bytes, so asking costs no request.
- **More** holds **Share link…** (the public link, as before — a different
  thing from sending the photo, since anyone holding it can open the file),
  **Open with…**, **Set as…** (wallpaper, a contact's photo) and, for accounts
  that can write, **Rename…** and **Delete**. A delete asks first, goes to the
  trash where the server keeps one, and offers **Undo** while its snackbar is
  up; deleting the last photo returns to the folder. A rename keeps the photo
  on screen at the name the server actually gave it.

Zooming:

- **Pinch** zooms about your fingers rather than the middle of the screen, and
  the picture moves with them.
- **Double tap** zooms into the point tapped, far enough to fill the screen —
  so a landscape photo on a portrait phone loses its black bands — and again
  zooms back out. *Remove animations* makes it a jump instead of a glide.
- **Panning** a zoomed photo carries on and slows when let go, stopping at the
  photo's edge. The room to pan is measured against the photo as drawn, not the
  screen: a zoomed landscape photo used to slide up and down into its own black
  bars and could be left half off the screen.
- Zoomed past 1.3×, the page decodes the photo again at up to 4096 px on its
  long edge — a 12-megapixel phone photo at its own resolution — and draws it
  over the screen-sized one, so zoom stays sharp without every page holding a
  50 MB bitmap. It is decoded from the bytes already cached, and only for the
  photo on show.

Every photo keeps its shape. While it loads, the grid's thumbnail stands in —
usually still in memory, so a picture is there the instant the viewer is — and
the photos either side are already loading before they are swiped to. A photo
that fails to load says so, with **Retry**. SVG drawings, which the server will
not serve inline and the app cannot draw, say so too, and can still be
downloaded or opened in another app. An animated GIF plays rather than showing
its first frame — so, from Android 9, does an animated WebP or HEIF — and is
never given the sharper second decode: two copies of one animation playing out
of step would show through each other.

The gestures' arithmetic is tested on the JVM (`PhotoZoomTest`,
`PhotoZoomStateTest`), as are the row of photos after a delete or rename
(`ViewerRulesTest`) and the wording of the details (`PhotoDetailsTest`); the
wiring is pinned by `tests/phase48_photo_viewer_test.php`.

### The video player

Fullscreen with a rotation to landscape and the system bars out of the way;
**back un-maximises rather than leaving the video**, which is the thing that
otherwise makes fullscreen annoying to use. Playback speed, subtitle tracks and
audio/video track selection come from Media3's own menu.

Subtitles found beside the file (see **Subtitles** above) are offered there
alongside any the container carries, fetched as WebVTT from the same server.
They are asked for after playback has already started — a film that stalls
waiting on a subtitle lookup is a worse player than one with no subtitles — and
a lookup that fails is not an error the viewer is told about. The language
chosen is remembered across videos, and a video with no subtitle tracks at all
does not count as turning them off. Double-tap the left or
right of the picture to seek ten seconds, but only while the controls are
hidden — an overlay on top of the transport controls would swallow every button
press.

The screen stays awake while a video is playing and stops doing so the moment
you leave, and the player ducks and pauses for calls and other apps.

Putting the app away (Home, or switching to another app) pauses a video and
writes down exactly where it got to, besides the save every five seconds while
it plays. Before 5.4 it played on, sound and network included, from a phone in
a pocket. Audio plays on: that is listening, and needs no screen.

Reopen a video you did not finish and it offers to carry on where you stopped,
with **Start over** in the snackbar if you would rather not. Positions inside
the first or last few seconds are not offered — resuming a film ten seconds
from the end is worse than starting it — a finished video is forgotten, and the
remembered set is capped so preferences cannot grow without limit. When the
cap is reached, the video that goes is the one watched longest ago. Before 5.4
it was the one *first* watched, even if you had been watching it last night.

### Going back

The app had one back handler in it — the video player's, and only while
fullscreen. Everywhere else, Back reached the Activity and finished it: three
folders deep, in Settings, or looking at a photo, a Back press **closed
CloudHub**. Under gesture navigation that press is a swipe in from the edge of
the screen, easy to make by accident and impossible to tell apart from a swipe
meant for the app, so it looked like the app quit at random.

Back now undoes one thing at a time, in the order they were done:

| Where you are | What Back does |
|---|---|
| Files, with a selection | Clears the selection |
| Files, with a search | Clears the search |
| Files, in a subfolder | Goes up one folder |
| Any screen opened from another | Returns to the one it was opened from |
| A video, fullscreen | Un-maximises, as before |
| The root of the file list | **Closes the app**, exactly as Android does everywhere else |

That last row matters as much as the others: an app you cannot leave is worse
than one that leaves too easily. At the root the handler is simply disabled, so
the system does its own thing — including the predictive-back animation, which
the app now opts into with `android:enableOnBackInvokedCallback`.

Screens are a stack rather than a single value, so opening Storage from
Settings and pressing Back returns to Settings — it used to drop you at the
file list, having forgotten Settings entirely. Signing in or out clears the
stack: Back must not walk into a session that has ended.

The photo viewer is the one place with a genuine gesture conflict: swiping
sideways is the whole interaction, and Android owns the strips down each edge.
The pager asks for them back with `systemGestureExclusion()`, which the system
grants up to 200dp of height per edge — so a photo swiped from the very edge
turns the page, while Back by gesture still works above and below that band,
along with the toolbar arrow and three-button Back.

### Swiping between photos

The viewer is a pager, so a sideways swipe shows the next photo — except that
it did nothing at all. The zoom gesture detector sitting on each photo consumed
every drag that passed the touch slop, zoomed in or not, so the pager
underneath never saw one.

A drag now belongs to whoever can use it. A photo that fits the screen has
nothing to pan, so the drag goes to the pager and turns the page. A zoomed
photo keeps it — until its edge reaches the screen edge, at which point
dragging further that way pages as well, so you never have to zoom out to move
on. A mostly-vertical drag always stays with the photo, since a pager has no
use for it.

Pinch still zooms, a double tap zooms in and out, and a zoomed photo cannot be
dragged off the screen and left there — or into its own black bars; see **The
photo viewer**.

### Coming back where you left off

Scrolling to the fortieth clip in a folder, watching it, and pressing Back put
you back at the first. A list's scroll position belongs to the composable that
owns it, and opening a video or a photo takes that composable out of the
composition entirely, so the position went with it. The same single position
was also shared by every folder, which meant it could only ever describe the
one on screen.

Screens now keep their state while you are on another one, filed under the
screen's own key, and the file list remembers a position **per folder** — so
walking up out of a subfolder lands where you were in the parent rather than at
its top. The memory is bounded at 32 folders, dropped oldest-first, since the
folder you just left is the one you are most likely to return to.

That memory did not, in the end, survive walking back up: the parent still came
back at its top. Three things undid it. The memory lived inside the list, which
is taken down whenever the loading placeholders replace it — any folder slower
than the skeleton's 120 ms delay — so a slow subfolder wiped every remembered
place. One scroll state was shared by every folder, and opening a folder
empties the list before the next one arrives; a lazy list measured with nothing
in it resets to the top, and the recorder wrote that down as the place you had
just left. And the effects read the folder they were started with rather than
the one on screen.

Now the memory sits above the placeholders, and every arrival — a folder opened
or returned to, the grid switched to the list, a search shown or ended — gets
its own scroll state **created at the remembered place**, so the first frame is
already right: nothing is restored after the fact, nothing jumps, and the list
is never laid out empty. Opening a folder also notes which one and how far down
the screen it sat, so coming back puts it under your finger again, found **by
name**: a file added above, a different sort, or the filter you found it
through cleared on the way back does not land you on a neighbour. The top
bar's tucked-away state is part of the place, since the list moves with the
bar; a folder never visited opens at the top with the bar shown, and a list too
short to scroll always gets its bar back. Ending an All folders search puts the
folder back where it was, too.

A screen that has been *closed*, though, is finished with, and its state is
dropped: kept, it would outrank the arguments the screen is next opened with.
The photo viewer remembers which photo is on show, so holding that across
visits made opening the next photo show the previous one. The file list is the
root and is never closed, which is what lets your place in it survive.

Closing a photo or a video also brings the list back **to that file**: swipe
through thirty photos and Back lands on the one you ended at, not the one you
opened. Only when it is off screen, though — scrolling a file that is already
visible up to the top edge is a jump for no reason. That holds for Back by
gesture or button as well as the toolbar arrow: the system Back used to pop
the viewer through the app's own handler, which never said which photo was on
show.

### What playback costs

Three things used to make watching a video more expensive than it needed to be.

**Every tile fetched a whole video.** A video the server has no cached frame
for is drawn by decoding a frame on the device — and a frame can only be
decoded from bytes that have arrived, so handing the tile the video's URL meant
fetching the video. A folder of ten holiday clips was gigabytes of traffic to
draw ten thumbnails, over the same connection playback wanted. Tiles now ask
for the first few megabytes, and the frame that comes out is **handed back to
the server**, so it happens once for a file rather than once per device per
folder view — the web client benefits from the same frame. A file whose index
sits at the end of the container cannot be decoded from a prefix; those fall
back to fetching the file, but only while it is small enough for that to be a
fair trade. A 4 GB film gets the icon.

**One request carried the whole film.** A player asks for `bytes=0-` and,
given the chance, holds a single request open for the length of the video.
That is fine on a server with a worker per request and fatal on one without:
PHP's built-in server — what `php -S` gives you, and what many small
installations run — serves one request at a time, so a large video blocked
*everything else*. Measured: while a video streamed, an ordinary file listing
never answered at all. A range request is now answered with at most 8 MB, which
is what HTTP allows and what media clients already handle — verified in
Chromium, which played a file start to finish over 41 short answers, and seeked
into it. Between chunks the server is free. A request that asked for **no**
range still gets the whole file: a download must not be silently truncated.

If you run the built-in server, `PHP_CLI_SERVER_WORKERS=4 php -S 0.0.0.0:8000
router.php` gives it more than one worker and removes the head-of-line blocking
entirely. A real web server (Apache, nginx + php-fpm) does this by default.

**Over 2 GB on a 32-bit PHP.** PHP's integer is signed, so a build for 32-bit —
which Android and some NAS packages are — reports a negative size for a file
over 2 GB, and the video simply never starts. The server now says exactly that
instead.

**Nothing was kept.** Skipping back ten seconds re-fetched ten seconds that had
just arrived, and re-opening a film downloaded it again from the start — which
resume makes worse, dropping you halfway into a file the player then has to
reach from scratch. Playback now reads through a disk cache, evicted
least-recently-used, keyed on the file *and its modification time* so that
replacing a video does not play the old one out of the cache for good. A file
larger than a quarter of the cache is read through it without being written:
a film bigger than the cache cannot be held by it, and trying evicts the spans
it just wrote — including, sometimes, one still being read, which stops
playback rather than merely leaving it uncached. Settings
shows what it holds and empties it.

**Playback waited.** Media3's defaults buffer 2.5 seconds of video before
showing anything and keep nothing behind the playhead — sensible over the
public internet, pure waiting from a server on your own network. CloudHub
starts on one second, and keeps thirty seconds behind for the skip back.

On the server, media responses now carry an **ETag and Last-Modified**, so a
client holding a file asks whether it is still good instead of fetching it
again to find out; an unchanged 200 MB video answers in **0 bytes**. `If-Range`
is honoured too, so a resumed download cannot be stitched together from two
different videos if the file is replaced mid-transfer — and a seek is never
answered with "still fresh", which has no bytes in it and would stop playback
where the seek was.

### Adding files from the phone

The **+** button opens a labelled sheet: photos & videos, take a photo, record
a video, any file, new folder.

"Photos & videos" is Android's own photo picker, showing the gallery with
photos and videos together and multi-select. "Take a photo" and "Record a
video" hand off to the camera app, which writes a **full-resolution** file
through a `FileProvider` — an earlier build used the contract that returns the
camera's preview thumbnail, so "take a photo" uploaded something around 150
pixels wide. "Any file" is the document browser, kept because the gallery
cannot offer a PDF.

None of this needs a permission: the system runs the picker and hands back only
what was chosen, and the camera app owns the capture and holds its own
permissions.

Everything joins the same upload queue. Because the bytes are copied on enqueue
— which is what lets an upload survive the app closing — a 4 GB clip needs 4 GB
free while it is staged, so the space is checked before the copy starts and a
full phone is told plainly rather than failing part-way through.

A photo or clip taken from the app is the exception. The camera wrote it into
the app's own storage already, so since 5.4 it is moved into the queue rather
than copied: it needs no room twice over, and it is gone once it has uploaded.
Before, the upload deleted only its copy, so every capture ever taken from the
app stayed behind in the cache.

Files shared to the app are queued once. Before 5.4, reopening the app from
Recents queued the same files again, as did Android rebuilding the app after
reclaiming its memory. Both replay the share that started it.

### Watching an upload

Queueing files used to end in a toast — "3 files queued" — and then silence
until they either appeared on the server or did not. The worker had been
publishing its position on every chunk since uploads were built; nothing read
it.

A bar now sits at the bottom of the file list whenever anything is in flight,
with the name of the file being sent, how many are left and the overall
fraction. Tapping it opens the queue: the file moving with its own bar and byte
count, the rest waiting.

Progress is counted in **bytes, not files**, and the denominator is the size of
the batch when it started rather than what is left. Both matter more than they
sound. A 10 KB note finishing beside a 4 GB video is not half the work; and
because a finished file is *removed* from the queue, a fraction computed over
what remains walks backwards every time something completes. Files added while
a batch is running raise the total instead of overflowing the bar. That
arithmetic is a pure function with tests, because the alternative is finding
out on a phone on a slow connection.

Progress also shows outside the app, as an ordinary notification updated as
chunks land and cancelled when the queue drains. Deliberately not a foreground
service: `setForeground()` would want `FOREGROUND_SERVICE_DATA_SYNC` and a
service type on top, to buy expedited scheduling this app does not need. If you
refuse the notification permission you lose the notification and nothing else —
the in-app bar and the uploads themselves are unaffected.

Since 5.4, progress is reported a few times a second at most, and always at a
file's last chunk. On a fast network a chunk lands every few dozen
milliseconds. Each report was a database write, a notification (which Android
drops past a few a second anyway) and a re-read of the queue, and the bar did
that re-read on the main thread. It now reads off the main thread.

**A refused upload no longer vanishes.** When the server rejects a file for
good — over quota, too large, not allowed — retrying cannot help, so the item
was dropped and its staged bytes deleted. Silently: you saw "1 file queued", the
file never arrived, and there was no error anywhere to explain it. Refusals are
now kept with the server's own wording, listed under the queue, and dismissed
when you have read them. Until 5.4, **Dismiss** cleared them from the queue but
left the banner up until the next upload moved.

### An upload no longer takes the whole line

Uploading a large video made everything else unusable: a video would not start
and photos took the better part of a second each. It is not the server. An
upload and a video are two claims on one connection, and an upload made of
back-to-back 8 MB chunks wins that argument outright.

Measured on an 8 Mbit link, against the same server:

| | an image | 2 MB of video |
| --- | --- | --- |
| nothing else running | 1-2 ms | 2.1 s |
| a file uploading flat out | 221-1241 ms | 7.7-10.1 s |
| the same upload, paced | 1-230 ms | 2.2-2.5 s |

The middle row is the bug as reported. Running the server with four workers
instead of one changed none of it — which is what says the fix belongs in the
app: the bytes are simply not there to be had.

So the uploader is told when someone is watching. While the player or the
photo viewer is on screen it sends 256 KB and waits a second and a half, which
leaves the link mostly free; when they close it goes back to full speed. The
protocol already allowed it — a client may send less than the chunk size the
server advertises, and is answered with the offset it reached — so this costs
round trips and nothing else. The decision is taken again for every chunk, so
opening a video part-way through an upload is noticed, and the idle chunk is
2 MB rather than the server's 8 so that it is noticed within seconds rather
than within a minute.

"On screen" means on screen. Before 5.4, a viewer left open when the app went
into the background still counted as watching, so an upload carried on at the
slow pace with nobody looking until the app was opened again.

On the server, a chunk upload no longer holds the **session lock**. PHP's files
session handler holds an exclusive lock on the session file for the whole
request; on a SAPI that hands the body to PHP as it arrives, that is the entire
upload, and every other request from the same account — the file list, a
thumbnail, the video — waits behind it. `php -S` buffers the body first, so
there it only ever cost the write to disk, but the lock buys nothing either
way: nothing in that route writes to the session.

### How it hangs together

One OkHttp client is shared by the API, by the thumbnail loader and by the
media player, so all three carry the same session cookie and the same
certificate decisions. Giving them separate clients is how you end up with a
file list that loads and thumbnails that all fail with 401.

Uploads reuse the server's resumable chunk protocol and run under WorkManager,
so an upload survives the app being closed — and unlike the web queue it makes
progress with no page open. `/api/uploads/init` reports how many bytes the
server already holds, so a resumed upload continues from what is actually
there rather than from what the device believes it sent. Files are copied into
app-private storage when queued, because a `content://` grant from the share
sheet is frequently not persistable.

### Permissions

The app declares `INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, and
`WRITE_EXTERNAL_STORAGE` capped at Android 9 (`maxSdkVersion="28"`). There is
no `CAMERA` and no `RECORD_AUDIO` — the camera app performs the capture through
an intent and holds its own permissions — no `READ_MEDIA_IMAGES` or
`READ_MEDIA_VIDEO`, because the system photo picker returns only what was
chosen, and nothing reads shared storage at all.

The storage permission exists for one reason. Android 10 and up save a
download through `MediaStore`, which needs no permission; Android 9 and older
have no Downloads collection to save through, so there the file is written into
the Downloads folder directly — and without the permission every download on
those versions failed. Capped at 28, it does not exist on 10 and up. It is asked
for by the first download that needs it, which carries on once it is allowed.
On those versions the app also picks a free name (`photo (1).jpg`, as
`MediaStore` does) instead of replacing an earlier download, and tells the media
scanner, so the file shows in the Downloads app and the gallery. On every
version a download that fails part-way is removed rather than left behind as a
broken file.

`POST_NOTIFICATIONS` is asked for the first time you queue an upload rather than
at launch, where a prompt with no context is just noise. Refuse it and uploads
work exactly as before.

At install you will also see `WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED` and
`FOREGROUND_SERVICE`. Those are merged in by WorkManager and are what let an
upload keep going with the app closed.

### A server in a subdirectory

CloudHub installed under a path — `https://example.com/Cloud File Hub` — works;
enter the address exactly as you would in a browser, spaces and all.

Requests are addressed to the front controller with its trailing slash, the
same form the web client uses. That is not cosmetic: asking for the directory
without the slash makes a web server answer with a 301 to add one, and OkHttp
follows a redirect by re-sending the request as a GET with the body dropped.
The query string survives, so the route arrives — as a GET, matching nothing,
and the reply is "API endpoint not found" naming an endpoint that exists. Every
write failed that way, since uploads are PUTs and deletes are DELETEs.

If a request is ever redirected in a way that drops it, the app now says so
instead of passing the confusing 404 through.

## Duplicates

A phone backing up beside a manual copy, a folder duplicated "just in case",
the same holiday imported from two cameras: a file server accumulates exact
copies. **Duplicates** in the web nav and in the Android overflow menu finds
them, and says what deleting the extras would give back.

Only **byte-for-byte** copies count. A photo saved again at another size is a
different file with different pixels, and calling that a duplicate is how
somebody eventually loses their only copy of something. What is listed is
certain, so acting on it is safe.

Reading every file to compare them would be absurd on a store of any size, so
the work is arranged to avoid it:

1. Files of different sizes cannot be identical — group by size, and on a real
   store nearly every file is finished with right there.
2. Files that differ near either end are not identical — hash 64 KB from each
   end, so ruling out a 4 GB video costs 128 KB.
3. Only what survives both is read in full, which is the only way to be sure
   and by then is a handful of files rather than the whole store.

Hashes are cached against each file's size and modification time, so a second
scan reads nothing that has not changed, and a scan of photos and videos does
not throw away what a scan of everything paid for. A scan has a time budget: if
it runs out, it reports what it found and says it stopped early rather than
holding the request open.

**Nothing is deleted for you.** Each set suggests keeping the oldest copy —
the original, since the copies came later — and you can pick a different one.
Every set always keeps a copy: a selection that would empty one is refused by
both clients, because a duplicate finder that empties a set has not deleted a
duplicate, it has deleted the photo. What you do delete goes to the trash, like
any other delete.

**All · Photos · Videos · Other** — the four filters Favorites offers — sit at
the top of the page on both clients, each with its count. They narrow what is
shown and nothing else: the scan behind them covers every file, so switching
never scans again. *Select the extra copies* and *Move to trash* act on the
sets on show only — a copy ticked under Photos stays ticked while you look at
Videos, but is never deleted from there unseen — and a filter whose last set
you delete falls back to All. A set is one kind: a photo if any copy is named
as one (`holiday.jpg` beside `holiday.jpg.bak`), then a video likewise, and
otherwise whatever its first copy is. The server decides it, from the same
categories the scan uses, so a HEIC is a photo on both clients.

`GET /api/duplicates` backs the web page, which always asks for `scope=all`
and filters the result itself; `scope=media` (the default) is still answered
for anything else that calls it. Each group carries a `kind`: `image`, `video`,
`audio`, `document`, `archive` or `other`. Reading the report needs only a
signed-in account; `refresh=1`, which forces a fresh walk of the store, is
admin-only. So after an editor deletes copies, the page brings its list up to
date itself rather than asking for a rescan it would be refused — which used to
leave it blank.

### The scan contract, for other clients

The Android app talks to whichever CloudHub its owner points it at, so it does
not speak this server's private shape. It follows the **duplicate-scan
contract** published by the web build (`TippieNL/Cloudhub-web`), and this
server answers the same one:

| Request | Does |
| --- | --- |
| `POST /api/duplicates/scan` `{"path":"/","restart":true}` | starts a scan |
| `POST /api/duplicates/scan` `{"path":"/"}` | carries it on; repeat while `done` is false |
| `GET /api/duplicates/scan` | the last result, doing no work |
| `DELETE /api/duplicates/scan` | forgets it |

A reply carries `done`, `truncated`, counts of what has been `scanned`,
`hashed` and is `toHash`, and the groups confirmed so far — each a `bytes`, a
`count`, what is `reclaimable`, and its files as `path`, `bytes` and `mtime`.
A `GET` before anything has ever been scanned answers `started: false`, which
is how a client tells "nothing scanned yet" from "nothing found".

Two fields go beyond the contract, and a client that does not know them ignores
them: each group's `kind`, as above, and `scope: "all"` on the reply. This
server's contract scan covers **every file**, not only photos and videos, which
is what puts anything under the app's Other filter. A scan stored before that
change covered photos and videos only, so `GET` treats it as never run rather
than serve an Other that is empty because nobody looked; the app, signed in
with write access, then starts a fresh one. Against a server that sends no
`kind`, the app sorts each set by its copies' names instead.

Reading a scan needs only a signed-in account. **Starting one needs write
access**, because it walks the store and reads files.

Two differences from the web build, both deliberate and both visible to a
client rather than guessed at:

- The scan here is not sliced across requests — `DuplicateFinder` walks and
  hashes within its own time budget — so the first `POST` is also the last and
  the reply says `done` immediately. A polling client cannot tell, and a scan
  that ran out of budget comes back `truncated`.
- There is one scope, the whole store. A `POST` naming a folder is **refused**
  rather than answered with a store-wide result, which would be an answer to a
  different question.

`GET /api/files/config` publishes `duplicateMinBytes`, `duplicateScanSeconds`
and `duplicateMaxFiles`. Their absence is how a build without a duplicate
finder says so, and the app checks exactly that before offering to scan —
better than a 404 from a route it has just put in front of somebody.

There is no bulk delete. Clients call `DELETE /api/files/delete` once per file,
which is the ordinary delete: it goes to the trash, honours `ALLOW_DELETE` and
is audited. Keeping one copy per set is the client's promise, not the server's;
the app keeps it, and its rules are tested.

## Previous versions

Deleting a file puts it in the trash. **Replacing** one used to lose it: an
upload of the same name with the overwrite policy unlinked what was there, and
the previous contents were gone.

Now the outgoing file is kept. **Previous versions** in a file's menu lists what
was replaced, with the date, the size and who replaced it; any version can be
downloaded, restored, or discarded. Restoring keeps the current file as a
version too, so recovering the wrong one does not destroy the right one.

The history lives in `.versions/` inside the storage root — the same trick the
trash uses, so archiving is an atomic same-filesystem rename, and it is
invisible to every file route. Ten versions per file are kept for thirty days
(`MAX_VERSIONS_PER_FILE`, `VERSION_RETENTION_DAYS`), swept alongside the trash.
Unlike the trash they are ordinary bytes on the disk and **count toward storage
and quota** — the Storage page shows what the history costs. `VERSIONS_ENABLED=0`
turns the whole thing off and restores the old behaviour.

Versions follow the *path*: renaming or moving a file leaves its history behind
under the old path, the same way the trash already behaves.

### Certificates

The app never accepts an untrusted certificate silently. The platform trust
manager gets first refusal, so a properly issued certificate — or a private CA
installed on the device — works with no prompt. Otherwise the app shows the
certificate's SHA-256 fingerprint and, if you accept, pins *that certificate*:
a different one for the same host asks again.

### Testing


The half of the app that talks to the server is tested for real, on the host,
with no emulator:

    php -S 127.0.0.1:8900 -t public &
    cd android && CLOUDHUB_TEST_URL=http://127.0.0.1:8900 gradle test

Those tests sign in and exercise the chunked upload — including interrupting
one and resuming it from the server's offset — plus download, rename, move,
copy, search, trash and restore, share create and revoke, a photo's thumbnail
(a 512 px WebP, served cacheable for good, the photo untouched), a photo over
the server's cap taking the picture the app drew (and a photo the server can
thumbnail refusing one), and the thumbnail scan run to done twice, the second
time making nothing. Without `CLOUDHUB_TEST_URL` they skip, so an ordinary build
stays green. The setup screen's search for a server runs without one, against
a plain-http server on a local socket: found from its bare address, and a
plain-http server that is not a CloudHub not taken for one.

Two-step verification has live tests of its own, against a server that writes
its text messages to the development outbox rather than sending them:

    APP_ENV=development SMS_DRIVER=log php -S 127.0.0.1:8901 -t public router.php &
    cd android && CLOUDHUB_TEST_2FA_URL=http://127.0.0.1:8901 \
        CLOUDHUB_TEST_SMS_OUTBOX=$PWD/../logs/sms-outbox.log gradle test

They create an account of their own (as `CLOUDHUB_TEST_USER`, an
administrator), turn it on with the code from the outbox, sign in with a texted
code and with a recovery code, refuse a wrong code and a spent one, give up a
waiting sign-in, turn it off, and delete the account. The code step and the
settings screen are also state machines tested without a server: the countdown,
the double-submission guard, the refusals and where each one leads.

Decisions that are awkward to reach by hand are pure functions or plain state
machines, tested without a server or a device: whether a saved position is
worth resuming, whether there is room to stage a file before the copy begins,
what the sign-in form will send, how sign-in moves between its states, whether
two taps can become two sign-in requests, and which of skeleton, content,
empty, no-matches or error the browser should draw. One needs a half-watched
film, another needs a full phone, another needs hands fast enough to double-tap
a button mid-request, and the last needs a server that fails at the right
moment.

The Compose UI has no such coverage: rendering it needs a device. Fullscreen,
the rotation, the double-tap zones, the gallery picker, the camera, and every
animation on the sign-in and browsing screens are only provable with the APK on
a phone.

### Signing

`android/keystore.jks` and `android/keystore.properties` are generated on first
build and are **gitignored** — a committed keystore is a published signing key.
Back them up: the package id is unchanged from the WebView build, so the native
app installs as an update, but only while it is signed by the same key. An APK
signed with a different key is refused as an update ("App not installed"); it
installs only after the old app is uninstalled, which clears what the app keeps
on the phone — the server address, the remembered username, saved video
positions, queued uploads — and nothing on the server.

Which key signed what, by certificate SHA-256 (`apksigner verify --print-certs`):

| APKs | Certificate |
|---|---|
| 4.5 – 5.2 | `a08484d6…96511130` |
| 4.8 of PR #9 (two-step codes by email, built from 4.7) | `ac0ba564…bc7c7ca6` |
| 5.3 | `36844370…0e34c905` |
| 5.4, 5.4.1 | `f5236cfd…5d3d3e6a` |
| 5.5 | `3d1ad980…47cf75cd` |

No earlier key was available where 5.3 was built, nor where 5.4 was, so each
installs only after the app on the phone is uninstalled. 5.4.1 is signed with
5.4's key, so it installs over 5.4 as an update and keeps what the app holds on
the phone. Keep that `keystore.jks` and `keystore.properties`, and put them back
in `android/` before building the next version, so that it installs as an
update too.

5.4.1's keystore was not available where 5.5 was built either, so 5.5 has a key
of its own and installs over 5.4.1 only after uninstalling — or after signing it
again with 5.4's keystore, if you kept it (below).

An APK already built can be moved onto a key you kept instead. Signing it again
replaces the signature it has:

    apksigner sign --ks keystore.jks --ks-key-alias cloudhub \
        --out CloudHub-5.4-update.apk CloudHub-5.4.apk

With 5.3's keystore, that gives a 5.4 that installs over 5.3 as an update.

## Working offline

The worker precaches the interface, so the app opens and renders with no
connection. Every route is the same document, so one cached shell serves
`/`, `/trash`, `/users` and the rest.

Folder listings are **network first**: a stale listing showing files that are
no longer there is worse than a slightly slower load, so the cached copy is
only used when there is no network at all. A folder you have opened before is
then still browsable; one you have never opened reports that it is
unavailable offline rather than hanging. A banner says you are offline, and
the actions that need a connection are disabled rather than left to fail.

Range requests are never served from a cache — a cached whole-file response
cannot satisfy a byte range, so video seeking always reaches the network.

**Cached data belongs to whoever was signed in.** API responses are
session-authenticated, so nothing is cached opportunistically: only what you
asked to keep. Signing out clears the cached listings and files so the next
person on the device does not inherit them.

## Uploading from a phone

The toolbar gains **Take photo** and **From gallery** on touch devices — the
same file input, differing only in whether it asks Android for the camera or
the picker. CloudHub also registers as an Android **share target**, so it
appears in the share sheet alongside other apps; shared files go straight into
the upload queue rather than being pushed up in one blocking request.

### The upload queue

Uploads go through a durable queue, shown above the file list. The chunk
protocol could always resume — `/api/uploads/init` reports how many bytes the
server already holds — but there was nothing to resume *from*: the id and
offset were kept in localStorage, which stores strings, so once the tab closed
the browser had no handle on the file's bytes and "resume" could only mean
"start again".

The file itself now lives in IndexedDB, so an upload survives the app being
closed, the screen locking, the connection dropping and the phone restarting.
Progress is written after every chunk, so a crash costs at most one chunk.

The queue resumes when the app loads, when the connection returns, when the
app is brought back to the foreground, and when you sign in. Where the browser
supports Background Sync (Chromium) it also asks to be woken; that is a bonus
on top of the `online` event, not the mechanism relied on.

**The upload engine stays in the page, not the worker.** Reimplementing the
chunk protocol in the service worker would mean two copies of the resume logic
that have to agree exactly. Instead the worker wakes an open page when the
connection returns, and if none is open the queue continues the next time the
app is launched. Either way the upload finishes.

A network failure leaves an item queued rather than failed — you should not
have to press retry for something you did not do wrong. A refusal that
retrying cannot fix (`413` too large, `507` over quota, `403` forbidden) fails
the item outright and says why. A session that ends mid-upload pauses the item
until you sign in again, and a `409` — the server holding bytes whose answer
never arrived — resumes from the server's offset instead of failing.

**One tab drives the queue.** It lives in IndexedDB, which every tab shares; a
Web Lock lets one tab upload while the others wait their turn. Two tabs used to
send one item's chunks interleaved, and the one refused with `409` marked an
upload failed while the other was still finishing it.

## Keeping files for offline use

Any file's ⋮ menu offers **Keep offline**, which stores its bytes and its
thumbnail on the device; kept files are marked in the listing and readable
with no connection. Without the thumbnail the offline listing would show
broken tiles for files that are in fact available.

The cache name lives only in the service worker, and the page asks it over a
message channel — a page that opened the cache itself would have to know the
version string and would silently write into an orphaned cache the moment the
worker updated.

## Moving, copying and searching

Select one or more items and use **Move** or **Copy**, or pick *Move to…* /
*Copy to…* from a file's ⋮ menu. Either way the destination is chosen by
browsing folders rather than typing a path.

`POST /api/files/move` and `POST /api/files/copy` take a list of source paths
and one destination folder. A failure on one item does not abandon the rest:
every source is attempted and the failures come back named, so twenty files
selected at once cannot report a bare success over a partial result. Neither
route overwrites silently — with `ALLOW_OVERWRITE=false` a name clash is a
409, otherwise the arriving item is given a `(2)` suffix. A folder cannot be
moved into itself, and moving an item into the folder it is already in is
refused; copying into the same folder is allowed, because that is how you
duplicate something. A copy is new bytes, so it has to fit the storage limit
and the copier's quota before it is made (`507` otherwise, per item).

`POST /api/files/rename` follows the same rule: it never replaces what already
has the name. With `ALLOW_OVERWRITE=false` a clash is a 409; otherwise the item
takes a free name and the response's `message` says so. Renaming a file to its
own name, or changing only its case on case-insensitive storage, is not a
clash.

The search box has two modes. **This folder** filters the listing already on
screen, so it stays instant. **All folders** calls `GET /api/files/search`,
which walks the tree below the folder you are in. That walk is bounded twice
over — by the number of results and by the number of entries examined — and
says so when it stops early, rather than silently returning a short list.

## Trash

Deleting moves an item to a trash inside the storage root; the **Trash**
screen restores it or removes it for good. This is on by default; set
`TRASH_ENABLED=false` to delete permanently instead, and
`TRASH_RETENTION_DAYS` (default 30, `0` to disable expiry) to say how long
items are kept. Expired entries are dropped as later deletions happen.

The trash keeps one directory per deletion, holding the item under its own
name plus a small metadata file recording where it came from, who deleted it
and when. Restore never overwrites: if something has since taken the original
name the item is restored beside it with a suffix, and a parent folder that
was deleted too is recreated. A restored item is charged again to whoever
uploaded it: the trash entry keeps its ledger rows (`attribution.json`, beside
the metadata and never listed), where it used to come back attributed to
nobody — upload, trash, restore stepped round any quota.

The trash lives at `.trash` inside the storage root, so moving a file into it
is always a same-filesystem rename — instant, and impossible to half-finish.
That directory is reserved: it is never listed, never searched, and cannot be
addressed through any file route, so the trash cannot be browsed or emptied
except through `/api/trash`. Listing the trash needs only read access;
restoring and purging need write access, like any other change to the store.

## Favorites

Star a file and it is kept on the **Favorites** page, whatever folder it lives
in — photos, videos and any other file. In the browser the star is on every
file card, in its ⋮ menu and in the preview dialog; the page shows everything
starred, most recent first, filtered to All, Photos, Videos or Other. In the
Android app the star is in a file's action sheet and on the photo viewer's and
the player's bar, a gold badge marks starred files in any folder, and the star
on the file list's top bar opens the Favorites screen.

Favorites belong to the account. Nobody else sees them, and a **viewer** can
keep them as freely as an editor: starring is a preference, not a change to a
file, so it is exempt from the write capability (never from CSRF) and works in
read-only mode. Only files can be starred; a folder is a place, and the file
browser is where places are. One account can keep up to 5,000.

A favorite stays pointed at its file. Renaming or moving the file — or a
folder above it, through the API or WebDAV — carries the star along. Deleting
it to the trash keeps the stars with the trash entry (`favorites.json`, beside
the metadata and never listed), so a restore gives them back with their
original dates; deleting permanently, or emptying that entry, drops them, and
a file saved later under the same name does not arrive starred. Deleting an
account deletes its favorites. A file removed behind CloudHub's back, straight
from the disk, is dropped from the list the next time it is read.

| Route | Purpose |
|---|---|
| `GET /api/favorites` | This account's favorites, as listing rows plus `favoritedAt`, newest first |
| `POST /api/favorites` `{"path": …}` | Star a file; starring it again is not an error |
| `DELETE /api/favorites` `{"path": …}` | Unstar it; unstarring what is not starred is not an error |

The folder listing does not say which of its files are starred, on purpose:
`/api/files/list` touches no database, and a gallery fires it beside dozens of
thumbnail requests. The clients read `/api/favorites` once and keep their stars
in step with what they change, and read it again on **Refresh**.

An existing installation needs `php database/migrate.php` to create the
`favorites` table. Until then everything else works as before and the
Favorites page reports an error.

## Accounts and roles

Administrators manage accounts from the **Users** screen: create and delete
them, set the role, enable and disable them, and reset a password. Every
signed-in user can change their own password from **Security** → **Change
password**, which requires their current one. (The header button was called
**Password** before two-step verification gave it a second section.)

| Role | Can |
|---|---|
| `viewer` | Browse, preview, download (including bulk ZIP) and create share links |
| `editor` | Also upload, rename, move and delete |
| `admin` | Also manage storage servers and accounts, and read the audit trail |

The API behind the screen is `/api/users` (administrator-only) plus
`POST /api/users/me/password` (any signed-in user). Password hashes are never
returned by any of them.

Every request that is not a read — anything but `GET`, `HEAD`, `OPTIONS` and
WebDAV's `PROPFIND` — needs the CSRF token and the `editor` role, WebDAV's
`MKCOL` and `MOVE` included. The guard used to list `POST`, `PUT`, `PATCH` and
`DELETE`, so a viewer could create folders and move any file over another.

Guards that cannot be bypassed by editing the page: you cannot delete your own
account, you cannot remove your own administrator access, and the last enabled
administrator cannot be disabled, demoted or deleted — otherwise nobody could
reach these settings again.

Role and enabled changes reach a signed-in user's existing session within a
minute; disabling an account ends its session rather than waiting for a sign
out. The check is throttled to roughly one query per user per minute so that a
gallery's worth of thumbnail requests does not each incur one.

Passwords are stored using PHP-compatible password hashes and are re-hashed to
the preferred algorithm on the next successful login. The browser no longer
receives a `WWW-Authenticate` header, so native Basic Auth popups are not used.

## Storage and quotas

Administrators get a **Storage** screen: what the store holds, how much of the
disk is free, what is reclaimable from the trash, a breakdown by folder and by
kind of file, the largest files, and how much each account has uploaded.

Measuring means walking the whole tree, so the figure is deliberately not
recomputed per request: it is cached for `USAGE_CACHE_SECONDS` (default 300),
the screen says how old it is, and **Recalculate** forces a fresh measurement.
The cache lives outside the storage root, so it is neither listed, searched,
nor counted in the number it holds. Bounding the walk was rejected — a
dashboard that stops counting early reports a number that is simply wrong.

Two optional limits, both `0` (unlimited) by default, checked on every way
bytes arrive — `POST /api/uploads/init` before a single byte is staged, and
likewise a copy, a WebDAV `PUT` and the legacy multipart upload:

| Setting | Caps |
|---|---|
| `STORAGE_LIMIT_GB` | the whole file store, measured from disk |
| `USER_QUOTA_GB` | what one account has uploaded |

Refusals come back as `507 INSUFFICIENT_STORAGE` and say where the caller
stands (`You have used 4.1 GB of your 5 GB quota`) — 5xx messages are
otherwise hidden, but a caller cannot act on what they are not told.

### What the per-account figure counts

The per-user quota needs to know who uploaded what, and nothing recorded that:
`file_metadata` was declared in `schema.sql` from the beginning and referenced
by no PHP at all. It is now an upload ledger, with an added nullable
`uploaded_by` column (`php database/migrate.php` adds it to an existing
installation).

It counts **bytes an account uploaded through CloudHub that are still on
disk**, by any route — the resumable upload, the multipart upload and WebDAV
`PUT`. Moves, renames, copies, deletes, trashing and restores all keep it in
step: trashing frees the quota, and a restore charges the uploader again. Files
that predate the feature, or that arrive by a change made directly on disk, are
unattributed: they count towards `STORAGE_LIMIT_GB` but towards nobody's
personal quota. A periodic sweep drops
rows whose file has since disappeared, so the ledger converges instead of
requiring every write in the system to remember it.

A copy is charged to whoever made it, not to the original uploader — a quota
avoided by uploading one file and copying it a hundred times is not a quota.

Every ledger operation fails open. A bookkeeping problem means "the quota does
not bind", never "a legitimate upload is refused".

## Upgrading an older Cloud File Hub database (v5)

Do not re-import `schema.sql` over an existing installation. Copy your existing `.env` into this release, back up the database, then run:

```bash
php database/migrate.php
```

The migration creates missing tables/columns/indexes without deleting existing
rows, and creates a local storage server only when there are no storage-server
rows. It covers every schema change through Phase 8 — including the
`login_attempts` and `security_events` tables and the `users.role` column — so
the files in `database/migrations/` do not need to be applied separately. An
existing account named `admin` is promoted to the `admin` role the first time
the role column is added.

The migration creates no user accounts. If the database has none, create one
with `php tools/create-admin.php admin`.

It also creates the `favorites` table the Favorites page needs, and repairs
what older installations lack: the `share_links` path index
the share dialog's lookup needs, the unique key on `users.username` (reported,
not forced, where duplicate names already exist), and the removal of a
`file_metadata` foreign key that cascaded a deleted storage server into every
account's usage history.


## Portable routing fix (v6)

The UI and API now use the root `index.php` front controller with a `route` query parameter. This means a subdirectory install such as `/Cloud-File-Hub-PHP/` works even when URL rewriting is unavailable, including PHP's built-in server started from a parent directory. Apache clean URLs remain supported by `.htaccess`.

From the project directory, use `php -S 0.0.0.0:8000 router.php`. Prefer it over a
bare `php -S 0.0.0.0:8000` from the parent directory: the built-in server does not
read `.htaccess`, so only `router.php` applies the rules that keep `.env`, `config/`,
`src/` and `database/` from being served.

## Upload system

The file manager uses an in-application upload dialog rather than opening a hidden file input directly. The dialog shows the current target directory, selected files and sizes, configured limits, upload progress, transferred bytes, and explicit success/error states.

Upload progress is implemented with `XMLHttpRequest` because its `upload.onprogress` event exposes bytes transferred while the request body is being sent. Authentication remains session-based and the request includes the application's CSRF token. After a successful upload the current directory is refreshed automatically.

Both layers validate uploads. Browser-side checks provide immediate feedback for `MAX_UPLOAD_FILES` and `MAX_UPLOAD_MB`; `public/index.php` repeats those checks and handles PHP's native `UPLOAD_ERR_*` conditions. Server validation is authoritative. The effective PHP configuration (`upload_max_filesize` and `post_max_size`) must be large enough for the limits configured in `.env`.

Relevant files:

- `views/pages/app.php` — upload dialog markup and configured limit values.
- `public/assets/js/app.js` — selection validation, progress events, status messages, cancellation, and directory refresh.
- `public/assets/css/app.css` — responsive dialog, progress, and success/error presentation.
- `public/index.php` — upload endpoint and server-side validation/error translation.


## Navigation URL handling

Application page links use the installation base directory rather than exposing
`index.php` in the browser URL. For example, a subdirectory installation uses
`/Cloud-File-Hub-PHP/` for Files and query-string routes for other application
pages. The front controller remains an internal implementation detail.

Legacy requests to `/index.php` and `/public/index.php` are normalized to the
Files route for compatibility with cached links and older package versions.
API requests continue to use the portable `route` query parameter so the
application works when installed in a subdirectory without clean-URL rewriting.


## Integrated file previews

The Files view now includes an authenticated preview dialog.

Supported inline previews:

- Images: JPEG, PNG, GIF, WebP, BMP and AVIF where supported by the browser. SVG
  is fetched as text and drawn through an `<img>` from a Blob, where nothing in
  it can run.
- Video: MP4, WebM, OGV, MOV and M4V where the browser has a compatible codec; thumbnails are generated client-side without FFmpeg.
- Audio: MP3, WAV, OGG, M4A, AAC and FLAC where browser codec support is available.
- PDF: embedded using the browser PDF viewer.
- Text/source: common text, web, PHP, SQL, configuration and source-code extensions.

The `/api/files/preview` endpoint uses the same authenticated filesystem
sanitisation as downloads and only permits MIME types suitable for inline
display. Text and source files — JSON, XML, HTML, SVG, scripts, configuration
— are served as `text/plain` with `nosniff`, so markup previews as its source
and can never execute on this origin. The dialog asks for the first 512 KB with
a `Range` header and says when a file was cut short, rather than downloading a
multi-gigabyte log to show its start.

Downloads are handed to the browser's own download manager, which streams them
to disk; the page used to read the whole file into memory first. A `HEAD`
request goes first, so a missing file is reported rather than saved as a file
holding an error, and names outside ASCII travel in `filename*`. A file kept for
offline use is saved from the device's copy.

Existing image thumbnails continue to use the on-disk thumbnail cache. Full
media is loaded only after the user requests a preview.


## Resumable large-file uploads

Cloud File Hub now uploads files in configurable chunks rather than one large
`multipart/form-data` request. The default application limit is **2 GB per
file** (`MAX_UPLOAD_MB=2048`) and the default chunk size is 8 MB.

The protocol is:

1. `POST /api/uploads/init` creates or resumes a staging session.
2. `PUT /api/uploads/chunk` sends one raw chunk at the server-confirmed offset.
3. `GET /api/uploads/status` returns the confirmed byte offset for recovery.
4. `POST /api/uploads/complete` validates the byte count and moves the staged
   file into its destination.
5. `DELETE /api/uploads/cancel` removes an explicitly cancelled staging upload.

Transient chunk failures are retried with exponential backoff. Before a retry,
the browser re-queries the server offset, so a lost HTTP response does not cause
the same bytes to be appended twice. Retrying the same file selection resumes
from the staged offset while the staging session still exists.

### Conflict handling

`UPLOAD_CONFLICT` can be `rename`, `overwrite`, or `reject`. The upload dialog
also exposes this choice per upload batch. `rename` is the default and produces
names such as `video (1).mp4`. `overwrite` still respects `ALLOW_OVERWRITE`, and
keeps the replaced file as a previous version.

The legacy multipart `POST /api/files/upload` takes the same rule as a
`conflict` form field, defaulting to `rename`; it used to move the upload
straight over an existing file of that name, with no version kept.

### Abandoned upload cleanup

Incomplete data is stored under the application-owned `storage/uploads` directory by default. Sessions older than
`UPLOAD_ABANDON_HOURS` (24 hours by default) are removed automatically whenever
a new upload starts. Administrators may also invoke the authenticated
`POST /api/uploads/cleanup` endpoint. For low-traffic installations, a scheduled
request or CLI maintenance task can invoke cleanup periodically.

### Relevant environment settings

```ini
MAX_UPLOAD_MB=2048
MAX_UPLOAD_FILES=20
UPLOAD_CHUNK_MB=8
UPLOAD_RETRY_COUNT=3
UPLOAD_ABANDON_HOURS=24
UPLOAD_CONFLICT=rename
```

`MAX_UPLOAD_MB=2048` is an application policy limit, not a requirement to allow
2 GB PHP request bodies. Keep PHP request limits modestly above the configured
chunk size. The destination filesystem and PHP build must support files larger
than 2 GB; a 64-bit PHP runtime and a large-file-capable filesystem are
recommended.


## v10.1 upload staging repair

Resumable upload staging is no longer derived from `ROOT_DIR`. It defaults to
`storage/uploads`, keeping temporary upload state separate from the served file
tree. Set `UPLOAD_STAGING_DIR` to an absolute writable directory to override it.

Metadata is written atomically through a temporary file and rename. Corrupt
metadata left by an interrupted request is automatically discarded when the
same upload is initialised again. The service also performs a real write probe
so permission failures are reported before chunk transfer begins.

The PHP/web-server user must have write permission to both `storage/uploads`
and the configured file-server destination.


## v10.2 Android shared-storage compatibility

Upload staging now tests actual create/write/delete operations instead of
requiring Unix-style `is_writable()` behaviour or advisory `flock()` support.
Metadata temporary files are written without `LOCK_EX` and are still committed
using an atomic rename. This supports PHP installations under Android paths such
as `/storage/emulated/0/htdocs`.


## v10.3 large video/audio preview streaming

The authenticated preview endpoint now implements HTTP byte-range streaming for
large media. Browsers may request only the sections they need for metadata,
playback and seeking instead of forcing PHP to transmit the entire file.

Supported behaviour includes:

- `GET` and `HEAD` preview requests.
- `Accept-Ranges: bytes`.
- Single `Range: bytes=start-end` requests.
- Open-ended and suffix byte ranges.
- `206 Partial Content` with `Content-Range`.
- `416 Range Not Satisfiable` for invalid ranges.
- Bounded 1 MiB PHP streaming buffers.
- Early termination when the client disconnects.

This improves large MP4/video and audio previews while preserving the existing
authenticated path validation and MIME restrictions.


## v11 modern file-management UX

The Files screen now supports drag-and-drop upload selection, a visible upload
queue with per-file progress, persistent grid/list views, persistent sorting,
multi-select bulk download/delete controls, contextual file menus, improved
breadcrumbs, and application-owned confirmation/input dialogs. File cards also
support desktop right-click menus and double-click open/preview behaviour.

The existing resumable 2 GB upload protocol and HTTP range media streaming are
unchanged; the new interface sits on top of those stable v10.3 APIs.


## v11.1 upload UI/retry fixes

- File-toolbar buttons now use a consistent control height on mobile.
- Recoverable chunk retries no longer display the alarming
  "Connection interrupted" message while an upload is successfully continuing.
- During a transient retry, the active queue item displays "Retrying chunk…".
- Genuine failures are still reported by the upload error state after the retry
  budget is exhausted; resumable upload behaviour is unchanged.


## v12 Phase 2 — Core security foundation

Centralized HTTP/browser security policy, hardened sessions, session expiry,
password rehash migration, stronger CSRF checks, nonce-based CSP/security
headers, and explicit production HTTPS/reverse-proxy/HSTS configuration have
been added. See `SECURITY.md`.

This phase does not claim production readiness.


## v12 Phase 3 — Filesystem hardening

Strict storage-root containment, traversal rejection, symlink denial, safer
mutation destinations, root deletion protection and hardened WebDAV path
handling have been added. See `SECURITY.md` and
`deploy/nginx-security.conf.example`.


## v12 Phase 4 — Authentication hardening

Adds database-backed login throttling, per-user and per-IP attempt limits,
HMAC-pseudonymised throttle keys, periodic authenticated session-ID rotation,
Argon2id preference/automatic password rehashing, and removes the predefined
admin account from fresh-install schema.

Existing installations pick this up from `php database/migrate.php`.
Administrators are created with `php tools/create-admin.php admin`.


## v12 Phase 5 — API hardening

Adds bounded JSON parsing, media-type enforcement, validation helpers, bulk
request limits, stable JSON errors/request IDs, safe 5xx responses and
predictable API route handling.


## v12 Phase 6 — Authorization hardening

Adds viewer/editor/admin roles, capability enforcement and per-user resumable
upload-session ownership. Existing installations pick this up from
`php database/migrate.php`.


## v12 Phase 6.1 — basePath hotfix

Restores `Http::basePath()`, which is required by `public/index.php` when
CloudHub is installed in a subdirectory such as `/Cloud-File-Hub-PHP`.
A regression test covers root, subdirectory, and `/public` entry-point paths.


## v12 Phase 7 — Security audit trail

Adds a database-backed `security_events` audit trail with request IDs, user,
event type, outcome, IP, user agent and redacted JSON context. Login success/
failure, logout and key file mutations are recorded. Administrators can query
recent events through `/api/security/events`. Audit logging is best-effort and
does not break the primary operation if logging itself fails.

## v12 Phase 8 — Uploaded-content and deployment hardening

User-controlled active content is no longer rendered inline. HTML and other
script-capable text types download as attachments; inline preview is restricted
to media, PDF and plain text. Public share responses add `nosniff` and a
restrictive sandbox CSP. Apache rules additionally deny common backup, SQL,
log, INI and development/documentation artefacts.

When the project directory itself is the document root, `.htaccess` and
`router.php` also refuse every dot-segment — `/.git/config` and `.gitignore`
used to be served — except `/.well-known/`, which ACME certificate renewal
answers from, and the `android/` tree, whose `keystore.properties` is a signing
secret. Share links are exempted first, so a shared `notes.log` still works.

Existing installations pick this up from `php database/migrate.php`.
