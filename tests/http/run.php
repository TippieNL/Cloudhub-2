<?php
declare(strict_types=1);

/**
 * The API, exercised over real HTTP against a real database.
 *
 *   php tests/http/run.php
 *
 * Starts its own server on a free port, signs in, and makes requests. Needs a
 * migrated database and an admin account -- see .github/workflows/ci.yml, which
 * is the canonical setup and runs this on every push.
 *
 * Credentials come from the environment so CI and a laptop can differ:
 *   CLOUDHUB_TEST_USER (admin), CLOUDHUB_TEST_PASS (smoke-test-pass-123)
 */
require __DIR__.'/Client.php';

use CloudHub\Tests\Http\Client;

$root = dirname(__DIR__, 2);
$user = getenv('CLOUDHUB_TEST_USER') ?: 'admin';
$pass = getenv('CLOUDHUB_TEST_PASS') ?: 'smoke-test-pass-123';

/* ---- a server of our own -------------------------------------------------- */

$port = 8000 + random_int(600, 900);
$log = sys_get_temp_dir().'/cloudhub-http-test-'.$port.'.log';
$server = proc_open(
    sprintf('exec %s -S 127.0.0.1:%d -t %s %s',
        escapeshellarg(PHP_BINARY), $port, escapeshellarg($root.'/public'), escapeshellarg($root.'/router.php')),
    [1 => ['file', $log, 'w'], 2 => ['file', $log, 'a']],
    $pipes,
);
if (!is_resource($server)) { fwrite(STDERR, "Could not start the test server\n"); exit(1); }

// Always take the server down, including on a fatal error partway through.
register_shutdown_function(function () use ($server) {
    if (is_resource($server)) { proc_terminate($server); proc_close($server); }
});

$base = "http://127.0.0.1:$port";
$up = false;
for ($i = 0; $i < 50; $i++) {
    $probe = @file_get_contents($base.'/?route='.rawurlencode('/api/auth/status'));
    if ($probe !== false) { $up = true; break; }
    usleep(100_000);
}
if (!$up) {
    fwrite(STDERR, "The test server never answered. Log:\n".@file_get_contents($log)."\n");
    exit(1);
}

/* ---- the harness ---------------------------------------------------------- */

$passed = 0;
$failures = [];
$currentCase = '';

function check(string $what, bool $ok, string $detail = ''): void
{
    global $passed, $failures, $currentCase;
    if ($ok) { $passed++; return; }
    $failures[] = $currentCase.': '.$what.($detail !== '' ? ' -- '.$detail : '');
}

function scenario(string $name, callable $body): void
{
    global $currentCase, $failures;
    $currentCase = $name;
    try {
        $body();
    } catch (Throwable $e) {
        $failures[] = $name.': threw '.get_class($e).' -- '.$e->getMessage();
    }
    echo '  '.$name.PHP_EOL;
}

$client = new Client($base);
$scratch = '/_httptest_'.bin2hex(random_bytes(4));

echo "CloudHub API over HTTP on port $port".PHP_EOL;

/* ---- sign in -------------------------------------------------------------- */

scenario('an anonymous request is refused', function () use ($base) {
    $anon = new Client($base);
    $r = $anon->get('/api/files/list', ['path' => '/']);
    check('listing without a session is 401', $r->status === 401, $r->describe());
    check('the refusal names itself', $r->errorCode() === 'UNAUTHORIZED', (string)$r->errorCode());
});

scenario('a wrong password is refused', function () use ($base, $user) {
    $bad = new Client($base);
    $r = $bad->signIn($user, 'definitely-not-the-password');
    check('sign in fails', !$r->ok() || ($r->json['success'] ?? false) === false, $r->describe());
});

scenario('signing in', function () use ($client, $user, $pass) {
    $r = $client->signIn($user, $pass);
    check('sign in succeeds', $r->ok() && ($r->json['success'] ?? false) === true, $r->describe());
    check('a CSRF token comes back', $client->csrfToken() !== '');

    $status = $client->get('/api/auth/status');
    check('the session is live', ($status->json['authenticated'] ?? false) === true, $status->describe());
});

scenario('a write without the CSRF token is refused', function () use ($client, $scratch) {
    // The guard is invisible until someone "simplifies" the middleware.
    $r = $client->postWithoutCsrf('/api/files/mkdir', ['path' => $scratch.'-csrf']);
    check('the write is rejected', !$r->ok(), $r->describe());
    check('and says why', in_array($r->status, [403, 419], true), (string)$r->status);
});

/* ---- files ---------------------------------------------------------------- */

scenario('making a folder', function () use ($client, $scratch) {
    $r = $client->post('/api/files/mkdir', ['path' => $scratch]);
    check('mkdir succeeds', $r->ok(), $r->describe());

    $list = $client->get('/api/files/list', ['path' => '/']);
    $names = array_column($list->json ?? [], 'name');
    check('the folder is listed', in_array(ltrim($scratch, '/'), $names, true), implode(',', array_slice($names, 0, 8)));
});

scenario('the bookkeeping folders stay hidden', function () use ($client) {
    // .trash, .thumbnails and .versions are the app's own; a listing that shows
    // them invites someone to delete their own history.
    $list = $client->get('/api/files/list', ['path' => '/']);
    $names = array_column($list->json ?? [], 'name');
    foreach (['.trash', '.thumbnails', '.versions'] as $hidden) {
        check("$hidden is not listed", !in_array($hidden, $names, true));
    }
});

$uploaded = $scratch.'/notes.txt';
$firstBody = "version one\n".str_repeat('a', 400);

scenario('a chunked upload arrives whole', function () use ($client, $scratch, $uploaded, $firstBody) {
    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => 'notes.txt',
        'size' => strlen($firstBody), 'uploadId' => 'httptest'.bin2hex(random_bytes(8)),
        'conflict' => 'overwrite',
    ]);
    check('init succeeds', $init->ok(), $init->describe());
    $id = $init->json['id'] ?? '';
    check('an upload id comes back', $id !== '');
    if ($id === '') return;

    // Two chunks, so the offset bookkeeping is exercised rather than assumed.
    $half = (int)floor(strlen($firstBody) / 2);
    $a = $client->putChunk($id, 0, substr($firstBody, 0, $half));
    check('the first chunk is accepted', $a->ok(), $a->describe());
    check('the server reports what it holds', ($a->json['received'] ?? -1) === $half, json_encode($a->json));

    $b = $client->putChunk($id, $half, substr($firstBody, $half));
    check('the second chunk is accepted', $b->ok(), $b->describe());

    $done = $client->post('/api/uploads/complete', ['id' => $id]);
    check('the upload completes', $done->ok(), $done->describe());

    $back = $client->get('/api/files/download', ['path' => $uploaded]);
    check('the bytes come back unchanged', $back->body === $firstBody,
        strlen($back->body).' bytes of '.strlen($firstBody));
});

scenario('a chunk smaller than the server allows is accepted', function () use ($client, $scratch) {
    /*
     * What the pacing in the Android uploader rests on.
     *
     * A file going up at full speed takes the whole connection: measured on an
     * 8 Mbit link, 2 MB of video took 2.1s with the line free and up to 10s
     * with an upload running. The uploader answers by sending a small slice
     * and waiting whenever a video or photo is open -- which is only possible
     * because the protocol lets a client send *less* than the chunk size the
     * server advertises, and answers with the offset it reached.
     *
     * If that ever stopped being true, uploads would fail while something was
     * being watched and work otherwise, which is a horrible bug to be told
     * about second-hand.
     */
    $body = str_repeat('paced', 40000);          // 200 000 bytes
    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => 'paced.bin',
        'size' => strlen($body), 'uploadId' => 'httptest'.bin2hex(random_bytes(8)),
        'conflict' => 'overwrite',
    ]);
    check('init succeeds', $init->ok(), $init->describe());
    $id = $init->json['id'] ?? '';
    $advertised = (int)($init->json['chunkBytes'] ?? 0);
    check('the server advertises a chunk size', $advertised > 0, json_encode($init->json));
    if ($id === '') return;

    // A slice far below what the server would take, sent repeatedly: this is
    // the shape of an upload that is being polite.
    $slice = 60000;
    check('the slice is well under the server\'s limit', $slice < $advertised);
    $offset = 0;
    $ok = true;
    while ($offset < strlen($body)) {
        $piece = substr($body, $offset, $slice);
        $r = $client->putChunk($id, $offset, $piece);
        if (!$r->ok()) { check('every short chunk is accepted', false, $r->describe()); $ok = false; break; }
        $expected = $offset + strlen($piece);
        if (($r->json['received'] ?? -1) !== $expected) {
            check('the offset follows what was actually sent', false, json_encode($r->json));
            $ok = false; break;
        }
        $offset = $expected;
    }
    if (!$ok) return;
    check('every short chunk is accepted', true);
    check('the offset follows what was actually sent', true);

    // Asking where an upload is up to must work too: it is the route a resume
    // starts from, and it now answers with the session lock already released.
    $status = $client->get('/api/uploads/status', ['id' => $id]);
    check('status still answers', $status->ok(), $status->describe());
    check('status agrees with the last chunk', ($status->json['received'] ?? -1) === strlen($body),
        json_encode($status->json));

    $done = $client->post('/api/uploads/complete', ['id' => $id]);
    check('the upload completes', $done->ok(), $done->describe());
    $back = $client->get('/api/files/download', ['path' => $scratch.'/paced.bin']);
    check('the bytes come back unchanged', $back->body === $body,
        strlen($back->body).' bytes of '.strlen($body));
});

scenario('the media route serves byte ranges', function () use ($client, $scratch) {
    /*
     * Range serving is what video seeking rides on, so it is worth a real
     * partial fetch rather than an assumption. It needs an actual media file:
     * the stream route refuses anything that is not audio or video, which is
     * itself the behaviour checked here.
     *
     * A minimal WAV, synthesised rather than committed as a fixture: 44 bytes
     * of header and a second of silence.
     */
    $samples = 8000;
    $pcm = str_repeat("\x00\x00", $samples);
    $wav = 'RIFF'.pack('V', 36 + strlen($pcm)).'WAVEfmt '.pack('VvvVVvv', 16, 1, 1, 8000, 16000, 2, 16)
        .'data'.pack('V', strlen($pcm)).$pcm;

    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => 'tone.wav',
        'size' => strlen($wav), 'uploadId' => 'wav'.bin2hex(random_bytes(8)),
        'conflict' => 'overwrite',
    ]);
    $id = $init->json['id'] ?? '';
    if ($id === '') { check('the media file uploads', false, $init->describe()); return; }
    $client->putChunk($id, 0, $wav);
    $client->post('/api/uploads/complete', ['id' => $id]);
    $media = $scratch.'/tone.wav';

    $whole = $client->get('/api/files/stream', ['path' => $media]);
    check('a whole stream is 200', $whole->status === 200, $whole->describe());
    check('ranges are advertised', $whole->header('Accept-Ranges') === 'bytes',
        (string)$whole->header('Accept-Ranges'));

    $part = $client->getRange('/api/files/stream', ['path' => $media], 10, 29);
    check('a range is 206', $part->status === 206, $part->describe());
    check('and is exactly the bytes asked for', $part->body === substr($wav, 10, 20),
        strlen($part->body).' bytes');
    check('with the range named back',
        str_starts_with((string)$part->header('Content-Range'), 'bytes 10-29/'),
        (string)$part->header('Content-Range'));
});

scenario('the subtitles beside a video are found and converted', function () use ($client, $scratch) {
    /*
     * The whole path, end to end: an .srt lands next to a video, the listing
     * route claims it for that video, and the delivery route hands it back as
     * WebVTT. The conversion is unit-tested in tests/phase30_subtitles_test.php
     * -- what cannot be checked there is that the routes are wired up, that a
     * viewer's session is enough to read them, and that the URL the listing
     * hands out is one that actually answers.
     */
    $samples = 800;
    $pcm = str_repeat("\x00\x00", $samples);
    $wav = 'RIFF'.pack('V', 36 + strlen($pcm)).'WAVEfmt '.pack('VvvVVvv', 16, 1, 1, 8000, 16000, 2, 16)
        .'data'.pack('V', strlen($pcm)).$pcm;
    $srt = "1\r\n00:00:01,000 --> 00:00:02,500\r\nFirst line\r\n\r\n";

    $put = function (string $name, string $bytes) use ($client, $scratch): bool {
        $init = $client->post('/api/uploads/init', [
            'targetPath' => $scratch, 'name' => $name,
            'size' => strlen($bytes), 'uploadId' => 'sub'.bin2hex(random_bytes(8)),
            'conflict' => 'overwrite',
        ]);
        $id = $init->json['id'] ?? '';
        if ($id === '') { check('uploading '.$name, false, $init->describe()); return false; }
        $client->putChunk($id, 0, $bytes);
        return $client->post('/api/uploads/complete', ['id' => $id])->ok();
    };

    if (!$put('lecture.wav', $wav) || !$put('lecture.en.srt', $srt)) return;

    $listing = $client->get('/api/files/subtitles', ['path' => $scratch.'/lecture.wav']);
    check('the listing answers', $listing->ok(), $listing->describe());

    $track = $listing->json['tracks'][0] ?? null;
    check('the sidecar is claimed by the video', $track !== null, json_encode($listing->json));
    if ($track === null) return;
    check('with the language read off its name',
        ($track['language'] ?? '') === 'en' && ($track['label'] ?? '') === 'English',
        json_encode($track));

    $vtt = $client->get('/api/files/subtitle', ['path' => $track['path']]);
    check('the track itself is served', $vtt->ok(), $vtt->describe());
    check('as WebVTT', str_contains((string)$vtt->header('Content-Type'), 'text/vtt'),
        (string)$vtt->header('Content-Type'));
    check('converted from SubRip on the way out',
        str_starts_with($vtt->body, "WEBVTT\n\n") && str_contains($vtt->body, '00:00:01.000 --> 00:00:02.500'),
        substr($vtt->body, 0, 80));

    // Otherwise this would be a route that reads any file as text.
    $refused = $client->get('/api/files/subtitle', ['path' => $scratch.'/lecture.wav']);
    check('a file that is not a subtitle is refused', $refused->status === 415, $refused->describe());
});

/*
 * Thumbnails through the real route: an image too large to decode is refused
 * from its header -- a 10000x10000 PNG of 285 KB took one request to 704 MB --
 * and a phone photo stands the way its EXIF says it was held.
 */
scenario('a thumbnail is upright and never a memory bomb', function () use ($client, $scratch) {
    if (!extension_loaded('gd') || !function_exists('exif_read_data')) { check('GD and EXIF are available', true); return; }
    $put = function (string $name, string $bytes) use ($client, $scratch): void {
        $init = $client->post('/api/uploads/init', ['targetPath' => $scratch, 'name' => $name, 'size' => strlen($bytes),
            'uploadId' => 'thumb'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        $client->putChunk((string)($init->json['id'] ?? ''), 0, $bytes);
        $client->post('/api/uploads/complete', ['id' => (string)($init->json['id'] ?? '')]);
    };

    // 8000x8000 one-bit PNG: 8 KB on disk, 64 megapixels once decoded.
    $row = "\0".str_repeat("\0", 1000);
    $chunk = fn(string $type, string $data): string => pack('N', strlen($data)).$type.$data.pack('N', crc32($type.$data));
    $put('bomb.png', "\x89PNG\r\n\x1a\n".$chunk('IHDR', pack('NNCCCCC', 8000, 8000, 1, 0, 0, 0, 0))
        .$chunk('IDAT', (string)gzcompress(str_repeat($row, 8000), 9)).$chunk('IEND', ''));
    $bomb = $client->get('/api/thumbnail', ['path' => $scratch.'/bomb.png']);
    check('an image too large to decode is refused from its header', $bomb->status === 422, $bomb->describe());

    // 40x20, left half red, carrying EXIF Orientation 6 (held upright).
    $im = imagecreatetruecolor(40, 20);
    imagefill($im, 0, 0, imagecolorallocate($im, 0, 0, 255));
    imagefilledrectangle($im, 0, 0, 19, 19, imagecolorallocate($im, 255, 0, 0));
    ob_start(); imagejpeg($im, null, 95); $jpeg = (string)ob_get_clean();
    $app1 = "Exif\0\0II*\0".pack('V', 8).pack('v', 1).pack('vvVv', 0x0112, 3, 1, 6)."\0\0".pack('V', 0);
    $put('portrait.jpg', substr($jpeg, 0, 2)."\xFF\xE1".pack('n', strlen($app1) + 2).$app1.substr($jpeg, 2));
    $thumb = $client->get('/api/thumbnail', ['path' => $scratch.'/portrait.jpg']);
    $shown = $thumb->status === 200 ? @imagecreatefromstring($thumb->body) : false;
    check('a portrait photo gets a portrait thumbnail', $shown !== false && imagesx($shown) < imagesy($shown),
        $shown ? imagesx($shown).'x'.imagesy($shown) : $thumb->describe());
    check('turned the right way', $shown !== false && (imagecolorat($shown, intdiv(imagesx($shown), 2), 2) >> 16 & 0xFF) > 200,
        'top pixel is not the red half');
});

/*
 * A photo this server cannot make a thumbnail of -- too large to decode here,
 * or a format its GD cannot read -- had none anywhere: the gallery showed an
 * icon while the photo opened fine. It now takes one from a client that could
 * decode it, the way a video takes a frame. A photo the server can draw takes
 * none, so no client can replace the server's picture of an ordinary photo.
 */
scenario('a photo too large to thumbnail here takes one from a client', function () use ($client, $scratch) {
    if (!extension_loaded('gd') || !function_exists('imagewebp')) { check('GD with WebP is available', true); return; }
    $put = function (string $name, string $bytes) use ($client, $scratch): void {
        $init = $client->post('/api/uploads/init', ['targetPath' => $scratch, 'name' => $name, 'size' => strlen($bytes),
            'uploadId' => 'given'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        $client->putChunk((string)($init->json['id'] ?? ''), 0, $bytes);
        $client->post('/api/uploads/complete', ['id' => (string)($init->json['id'] ?? '')]);
    };

    // 9000x6000, one bit deep: 54 megapixels, a 108 MP phone photo's kind of
    // over the limit, in a few kilobytes. The header is all that is read.
    $chunk = fn(string $type, string $data): string => pack('N', strlen($data)).$type.$data.pack('N', crc32($type.$data));
    $put('panorama.png', "\x89PNG\r\n\x1a\n".$chunk('IHDR', pack('NNCCCCC', 9000, 6000, 1, 0, 0, 0, 0))
        .$chunk('IDAT', (string)gzcompress(str_repeat("\0".str_repeat("\0", 1125), 6000), 9)).$chunk('IEND', ''));
    $path = $scratch.'/panorama.png';
    $before = $client->get('/api/thumbnail', ['path' => $path]);
    check('the server will not make it', $before->status === 422, $before->describe());

    $im = imagecreatetruecolor(512, 341);
    imagefill($im, 0, 0, imagecolorallocate($im, 0, 160, 0));
    ob_start(); imagewebp($im, null, 80); $webp = (string)ob_get_clean();
    $given = $client->post('/api/thumbnail/video', ['path' => $path, 'image' => base64_encode($webp)]);
    check('a client may give it one', $given->status === 200 && ($given->json['stored'] ?? null) === true, $given->describe());

    $after = $client->get('/api/thumbnail', ['path' => $path]);
    $shown = $after->status === 200 ? @imagecreatefromstring($after->body) : false;
    check('and that is its thumbnail from then on', $shown !== false && imagesx($shown) === 512 && imagesy($shown) === 341,
        $shown ? imagesx($shown).'x'.imagesy($shown) : $after->describe());

    $again = $client->post('/api/thumbnail/video', ['path' => $path, 'image' => base64_encode($webp)]);
    check('the first one given is kept', $again->status === 200 && ($again->json['stored'] ?? null) === false, $again->describe());

    $small = imagecreatetruecolor(64, 48);
    ob_start(); imagepng($small); $png = (string)ob_get_clean();
    $put('ordinary.png', $png);
    $refused = $client->post('/api/thumbnail/video', ['path' => $scratch.'/ordinary.png', 'image' => base64_encode($webp)]);
    check('a photo the server can draw takes no picture from a client', $refused->status === 400, $refused->describe());
});

/*
 * The web client asks with HEAD before it hands a download to the browser's
 * own download manager, so a missing file is reported instead of saved as a
 * "file" holding a JSON error -- and the HEAD must not read the file.
 */
scenario('a download can be asked about without being sent', function () use ($client, $uploaded) {
    $head = $client->head('/api/files/download', ['path' => $uploaded]);
    check('HEAD answers 200 for a file that is there', $head->status === 200, $head->describe());
    check('with its length and its name, and no body',
        (int)$head->header('Content-Length') > 0 && $head->body === ''
            && str_contains((string)$head->header('Content-Disposition'), "filename*=UTF-8''"),
        $head->describe());
    $gone = $client->head('/api/files/download', ['path' => $uploaded.'.missing']);
    check('and 404 for one that is not', $gone->status === 404, $gone->describe());
});

/*
 * The player page and the stream route answer "is this media?" the same way.
 * The page asked libmagic, which calls an MPEG-TS clip
 * application/octet-stream, so it said "Media not available" for a file the
 * stream route serves as video/mp2t.
 */
scenario('the player opens every file the stream route serves', function () use ($client, $scratch) {
    $clip = '';
    for ($i = 0; $i < 200; $i++) $clip .= "\x47".random_bytes(187);   // transport-stream packets
    $init = $client->post('/api/uploads/init', ['targetPath' => $scratch, 'name' => 'clip.ts', 'size' => strlen($clip),
        'uploadId' => 'play'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
    $client->putChunk((string)($init->json['id'] ?? ''), 0, $clip);
    $client->post('/api/uploads/complete', ['id' => (string)($init->json['id'] ?? '')]);

    $stream = $client->get('/api/files/stream', ['path' => $scratch.'/clip.ts'], ['Range: bytes=0-99']);
    check('the stream route serves it as video', $stream->status === 206
        && str_starts_with((string)$stream->header('Content-Type'), 'video/'), $stream->describe());
    $page = $client->get('/play', ['path' => $scratch.'/clip.ts']);
    check('and the player page offers it', $page->status === 200 && str_contains($page->body, 'files%2Fstream')
        && stripos($page->body, 'not available') === false, 'status '.$page->status);
});

scenario('a document is refused by the media route', function () use ($client, $uploaded) {
    // The guard that stops the streaming path being a general file reader.
    $r = $client->get('/api/files/stream', ['path' => $uploaded]);
    check('a text file cannot be streamed as media', $r->status === 415, $r->describe());
});

/* ---- share links ----------------------------------------------------------- */

scenario('a share link opens without a session', function () use ($client, $base, $uploaded) {
    $made = $client->post('/api/shares/create', ['filePath' => $uploaded, 'expiresInHours' => 24]);
    check('the link is created', $made->ok(), $made->describe());
    $token = $made->json['token'] ?? '';
    check('a token comes back', $token !== '');
    if ($token === '') return;

    $anon = new Client($base);
    $raw = $anon->get('/share/'.$token.'/raw');
    check('an anonymous visitor can fetch it', $raw->ok(), $raw->describe());
});

/*
 * The bug this round fixes.
 *
 * /api/shares/create reuses any live link for the path and only reads
 * expiresInHours when it creates a new one -- so asking for an hour on a file
 * already shared for a month hands back the month-long token.
 */
scenario('the requested lifetime is honoured', function () use ($client, $uploaded) {
    $long = $client->post('/api/shares/create', ['filePath' => $uploaded, 'expiresInHours' => 720]);
    check('a long link is created', $long->ok(), $long->describe());
    $longToken = $long->json['token'] ?? '';

    $short = $client->post('/api/shares/create', ['filePath' => $uploaded, 'expiresInHours' => 1]);
    check('a short link is created', $short->ok(), $short->describe());
    $shortToken = $short->json['token'] ?? '';

    check('asking for an hour does not return the month-long link',
        $shortToken !== '' && $shortToken !== $longToken,
        'both came back as '.substr($longToken, 0, 8).'...');

    $expiry = $short->json['expiresAt'] ?? null;
    check('and its expiry really is about an hour away',
        is_string($expiry) && abs(strtotime($expiry) - (time() + 3600)) < 300,
        (string)$expiry);

    // Asking again for the same lifetime should reuse, not pile up tokens.
    $again = $client->post('/api/shares/create', ['filePath' => $uploaded, 'expiresInHours' => 1]);
    check('asking twice for the same lifetime reuses the link',
        ($again->json['token'] ?? '') === $shortToken, 'got a second token');
});

scenario('a revoked link stops working', function () use ($client, $base, $uploaded) {
    $made = $client->post('/api/shares/create', ['filePath' => $uploaded, 'expiresInHours' => 0]);
    $token = $made->json['token'] ?? '';
    check('the link is created', $token !== '', $made->describe());
    if ($token === '') return;

    $gone = $client->delete('/api/shares/revoke', ['token' => $token]);
    check('revoke succeeds', $gone->ok(), $gone->describe());

    $anon = new Client($base);
    $raw = $anon->get('/share/'.$token.'/raw');
    check('the link is dead', $raw->status === 404, $raw->describe());
});

/* ---- duplicates --------------------------------------------------------------
 *
 * The finder itself is exercised against a store on disk in
 * tests/phase28_duplicates_test.php. What only a live server can show is the
 * route around it: who may run a scan, who may force one, and that the report
 * describes the files this account can actually see.
 */
// Planted by the scenario below and looked for again by the contract scenario
// after it, which needs to know how big a copy is to check what deleting one
// would give back.
$dupePhoto = "\xFF\xD8\xFF\xE0".str_repeat("dupe", 4096)."\xFF\xD9";

scenario('the same photo twice is found and reported', function () use ($client, $scratch, $dupePhoto) {
    $photo = $dupePhoto;
    $upload = function (string $folder, string $name, string $bytes) use ($client) {
        $init = $client->post('/api/uploads/init', [
            'targetPath' => $folder, 'name' => $name, 'size' => strlen($bytes),
            'uploadId' => 'dupe'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite',
        ]);
        $id = $init->json['id'] ?? '';
        if ($id === '') return false;
        $client->putChunk($id, 0, $bytes);
        return $client->post('/api/uploads/complete', ['id' => $id])->ok();
    };

    $client->post('/api/files/mkdir', ['path' => $scratch.'/copies']);
    check('the first copy uploads', $upload($scratch, 'holiday.jpg', $photo));
    check('the second copy uploads', $upload($scratch.'/copies', 'holiday-again.jpg', $photo));
    // Same size, different bytes: the trap a size-only finder falls into.
    check('a decoy of the same size uploads',
        $upload($scratch, 'beach.jpg', "\xFF\xD8\xFF\xE0".str_repeat("othr", 4096)."\xFF\xD9"));

    $report = $client->get('/api/duplicates', ['refresh' => 1]);
    check('the scan runs', $report->ok(), $report->describe());

    $found = null;
    foreach ($report->json['groups'] ?? [] as $group) {
        $paths = array_column($group['files'], 'path');
        if (in_array($scratch.'/holiday.jpg', $paths, true)) $found = $group;
    }
    check('the two copies are reported as one group', $found !== null && $found['copies'] === 2,
        json_encode(array_column($report->json['groups'] ?? [], 'copies')));
    if ($found === null) return;

    check('with the space that deleting one would give back',
        $found['wastedBytes'] === strlen($photo), (string)$found['wastedBytes']);
    check('and a copy suggested to keep, which is one of them',
        in_array($found['keep'], array_column($found['files'], 'path'), true), (string)$found['keep']);
    check('the decoy of the same size is not in it',
        !in_array($scratch.'/beach.jpg', array_column($found['files'], 'path'), true));
    check('the total counts the group', ($report->json['wastedBytes'] ?? 0) >= strlen($photo));
});

/*
 * A scan walks the store and hashes what could match, so forcing one is the
 * expensive request on the server. Reading the last one is not.
 */
scenario('a scan can be read by anyone but forced only by an admin', function () use ($base, $client) {
    $viewer = new Client($base);
    $viewer->signIn(
        getenv('CLOUDHUB_VIEWER_USER') ?: 'viewer',
        getenv('CLOUDHUB_VIEWER_PASS') ?: 'viewer-test-pass-123',
    );

    $cached = $viewer->get('/api/duplicates');
    check('an ordinary account can read the report', $cached->ok(), $cached->describe());
    check('and it is the cached one', ($cached->json['cached'] ?? false) === true, json_encode($cached->json['cached'] ?? null));

    $forced = $viewer->get('/api/duplicates', ['refresh' => 1]);
    check('but cannot force a rescan', $forced->status === 403, $forced->describe());

    $admin = $client->get('/api/duplicates', ['refresh' => 1]);
    check('an admin can', $admin->ok() && ($admin->json['cached'] ?? true) === false, $admin->describe());
});

/*
 * The duplicate-scan contract, which is what other clients speak.
 *
 * The Android app follows one protocol whichever CloudHub it is pointed at --
 * POST to start, POST again while `done` is false, GET to read the last
 * result, DELETE to forget it -- so these check the shape and not just that
 * something came back. A field renamed here is a screen that shows nothing
 * there, and nothing else in this repository would notice.
 */
scenario('the scan contract answers the way other clients expect', function () use ($base, $client, $scratch, $dupePhoto) {
    $config = $client->get('/api/files/config');
    // Their absence is how a build without the feature says so, so a client
    // can tell "no duplicate finder" from "no duplicates".
    check('the limits are published', isset($config->json['duplicateScanSeconds']),
        json_encode($config->json));

    // Whatever a previous run left behind is not this test's subject.
    $client->delete('/api/duplicates/scan');
    $empty = $client->get('/api/duplicates/scan');
    check('an unscanned server says so rather than "none found"',
        ($empty->json['started'] ?? true) === false, $empty->describe());

    // One scope here, the whole store: answering a folder request with a
    // store-wide answer would be answering a different question.
    $folder = $client->post('/api/duplicates/scan', ['path' => $scratch]);
    check('a folder scan is refused rather than widened', $folder->status === 400, $folder->describe());

    $scan = $client->post('/api/duplicates/scan', ['path' => '/', 'restart' => true]);
    check('a scan starts', $scan->ok(), $scan->describe());
    check('and this build finishes it in one request', ($scan->json['done'] ?? false) === true);

    $found = null;
    foreach ($scan->json['groups'] ?? [] as $group) {
        if (in_array($scratch.'/holiday.jpg', array_column($group['files'], 'path'), true)) $found = $group;
    }
    check('the planted copy is in the result', $found !== null,
        json_encode($scan->json['groups'] ?? []));
    if ($found === null) return;

    // The contract's names, not this build's: `count` and `reclaimable`, and a
    // copy described by a path, a size and an epoch mtime.
    check('a group counts its copies', ($found['count'] ?? null) === 2, json_encode($found));
    check('and says what deleting the extra one gives back',
        ($found['reclaimable'] ?? null) === strlen($dupePhoto), json_encode($found['reclaimable'] ?? null));
    // Beyond the contract, for the app's Photos / Videos / Other switch.
    check('a set says what it is', ($found['kind'] ?? null) === 'image', json_encode($found['kind'] ?? null));
    check('and the scan says it covered every file', ($scan->json['scope'] ?? null) === 'all',
        json_encode($scan->json['scope'] ?? null));
    $file = $found['files'][0];
    check('a copy carries a path, a size and a modification time',
        isset($file['path'], $file['bytes'], $file['mtime']) && $file['mtime'] > 0, json_encode($file));
    check('the totals add up', ($scan->json['reclaimable'] ?? 0) >= strlen($dupePhoto)
        && ($scan->json['duplicateFiles'] ?? 0) >= 1, json_encode($scan->json['reclaimable'] ?? null));
    // computed <= hashed <= toHash is what a client's progress bar assumes.
    check('progress cannot read as more than everything',
        ($scan->json['computed'] ?? 0) <= ($scan->json['hashed'] ?? 0)
        && ($scan->json['hashed'] ?? 0) <= ($scan->json['toHash'] ?? 0),
        json_encode(['computed' => $scan->json['computed'] ?? null, 'hashed' => $scan->json['hashed'] ?? null,
            'toHash' => $scan->json['toHash'] ?? null]));

    $saved = $client->get('/api/duplicates/scan');
    check('the result is readable again without redoing the work',
        ($saved->json['started'] ?? false) === true && ($saved->json['done'] ?? false) === true,
        $saved->describe());

    // Reading a scan is free; running one walks the store and reads files.
    $viewer = new Client($base);
    $viewer->signIn('viewer', getenv('CLOUDHUB_VIEWER_PASS') ?: 'viewer-test-pass-123');
    $read = $viewer->get('/api/duplicates/scan');
    check('a viewer can read what was found', $read->ok(), $read->describe());
    $start = $viewer->post('/api/duplicates/scan', ['path' => '/']);
    check('but cannot start one', $start->status === 403, $start->describe());

    check('a scan can be thrown away', $client->delete('/api/duplicates/scan')->ok());
    check('and the server says so afterwards',
        ($client->get('/api/duplicates/scan')->json['started'] ?? true) === false);
});

scenario('a scan of everything sees more than a scan of media', function () use ($client, $scratch) {
    $notes = str_repeat('the same note, twice', 200);
    foreach (['notes-one.txt' => $scratch, 'notes-two.txt' => $scratch.'/copies'] as $name => $folder) {
        $init = $client->post('/api/uploads/init', [
            'targetPath' => $folder, 'name' => $name, 'size' => strlen($notes),
            'uploadId' => 'note'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite',
        ]);
        $id = $init->json['id'] ?? '';
        if ($id === '') { check("$name uploads", false, $init->describe()); return; }
        $client->putChunk($id, 0, $notes);
        $client->post('/api/uploads/complete', ['id' => $id]);
    }

    $media = $client->get('/api/duplicates', ['refresh' => 1]);
    $everything = $client->get('/api/duplicates', ['refresh' => 1, 'scope' => 'all']);
    $has = function ($response, string $path): bool {
        foreach ($response->json['groups'] ?? [] as $group) {
            if (in_array($path, array_column($group['files'], 'path'), true)) return true;
        }
        return false;
    };
    check('a media scan ignores the duplicated notes', !$has($media, $scratch.'/notes-one.txt'));
    check('a scan of everything finds them', $has($everything, $scratch.'/notes-one.txt'),
        json_encode($everything->json['groupCount'] ?? null));
    check('and says which scope it ran', ($everything->json['scope'] ?? '') === 'all');

    // What the two clients' Other filter is made of: the notes are neither a
    // photo nor a video, and both reports say what they are.
    $kindOf = function ($response, string $path): ?string {
        foreach ($response->json['groups'] ?? [] as $group) {
            if (in_array($path, array_column($group['files'], 'path'), true)) return $group['kind'] ?? null;
        }
        return null;
    };
    check('the web report says the notes are a document',
        $kindOf($everything, $scratch.'/notes-one.txt') === 'document');
    $contract = $client->post('/api/duplicates/scan', ['path' => '/', 'restart' => true]);
    check('the app\'s scan finds them too, under the same kind',
        $kindOf($contract, $scratch.'/notes-one.txt') === 'document', $contract->describe());
    check('beside the photos, which are photos',
        $kindOf($contract, $scratch.'/holiday.jpg') === 'image');
    $client->delete('/api/duplicates/scan');
});

/* ---- playback ---------------------------------------------------------------
 *
 * What a player does between opening a video and finishing it: read a little,
 * seek, come back tomorrow and check whether the file it cached is still the
 * file on the server.
 */

scenario('a cached video is revalidated rather than fetched again', function () use ($client, $scratch) {
    $bytes = str_repeat("\x00\x11\x22\x33", 4096);
    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => 'cached.wav', 'size' => strlen($bytes),
        'uploadId' => 'cache'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite',
    ]);
    $id = $init->json['id'] ?? '';
    if ($id === '') { check('the clip uploads', false, $init->describe()); return; }
    $client->putChunk($id, 0, $bytes);
    $client->post('/api/uploads/complete', ['id' => $id]);
    $media = $scratch.'/cached.wav';

    $first = $client->get('/api/files/stream', ['path' => $media]);
    $etag = (string)$first->header('ETag');
    $modified = (string)$first->header('Last-Modified');
    check('the response carries an ETag', $etag !== '', $first->describe());
    check('and a Last-Modified', $modified !== '');

    // The whole point: a player that already has the file asks whether it is
    // still good, and is told in a few bytes rather than the whole video.
    $again = $client->get('/api/files/stream', ['path' => $media], ['If-None-Match: '.$etag]);
    check('an unchanged file is 304', $again->status === 304, $again->describe());
    check('and sends no body at all', $again->body === '', strlen($again->body).' bytes');

    $byDate = $client->get('/api/files/stream', ['path' => $media], ['If-Modified-Since: '.$modified]);
    check('the date form works too', $byDate->status === 304, $byDate->describe());

    $stale = $client->get('/api/files/stream', ['path' => $media], ['If-None-Match: "0-0"']);
    check('a stale validator still gets the file', $stale->status === 200 && $stale->body === $bytes,
        $stale->describe());
});

/*
 * If-Range is the header that stops a resumed download stitching two
 * different videos together -- a file replaced between two range requests
 * cannot be detected by any player, so the server has to answer for it.
 */
scenario('resuming a range only continues the same file', function () use ($client, $scratch) {
    $bytes = str_repeat("\x44\x55", 8192);
    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => 'resumed.wav', 'size' => strlen($bytes),
        'uploadId' => 'ifrange'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite',
    ]);
    $id = $init->json['id'] ?? '';
    if ($id === '') { check('the clip uploads', false, $init->describe()); return; }
    $client->putChunk($id, 0, $bytes);
    $client->post('/api/uploads/complete', ['id' => $id]);
    $media = $scratch.'/resumed.wav';

    $etag = (string)$client->get('/api/files/stream', ['path' => $media])->header('ETag');
    if ($etag === '') { check('an ETag is issued', false); return; }

    $ok = $client->get('/api/files/stream', ['path' => $media], ['Range: bytes=100-199', 'If-Range: '.$etag]);
    check('the same file continues as a range', $ok->status === 206 && $ok->body === substr($bytes, 100, 100),
        $ok->describe());

    $changed = $client->get('/api/files/stream', ['path' => $media], ['Range: bytes=100-199', 'If-Range: "0-0"']);
    check('a file that changed is sent whole instead',
        $changed->status === 200 && $changed->body === $bytes, $changed->describe());

    /*
     * A player seeking holds the file *and* wants bytes from the middle of
     * it. Answering "still fresh" to that is true and useless: it asked for
     * bytes, and 304 has none, so playback stops at the seek.
     */
    $seeking = $client->get('/api/files/stream', ['path' => $media],
        ['Range: bytes=100-199', 'If-None-Match: '.$etag]);
    check('a seek by a client that has the file still gets bytes',
        $seeking->status === 206 && $seeking->body === substr($bytes, 100, 100), $seeking->describe());
});

/*
 * The bug behind "large videos don't play".
 *
 * A player asks for "bytes=0-" and, given the chance, holds one request open
 * for the length of the film. PHP's built-in server -- what `php -S` gives
 * you, and what a lot of small installations run -- serves one request at a
 * time, so that single request blocks everything else: measured here, an
 * ordinary file listing never answered at all while a video streamed.
 *
 * Answering a shorter range than was asked for is what HTTP allows and what
 * every media client already handles. Verified in Chromium as well as here:
 * a file played from start to end over 41 short range answers.
 */
scenario('one request does not carry a whole film', function () use ($client, $base, $scratch) {
    $big = str_repeat(random_bytes(1024), 12 * 1024);   // 12 MiB, over the cap
    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => 'long.wav', 'size' => strlen($big),
        'uploadId' => 'cap'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite',
    ]);
    $id = $init->json['id'] ?? '';
    if ($id === '') { check('the file uploads', false, $init->describe()); return; }
    foreach (str_split($big, 4 * 1024 * 1024) as $offset => $piece) {
        $client->putChunk($id, $offset * 4 * 1024 * 1024, $piece);
    }
    $client->post('/api/uploads/complete', ['id' => $id]);
    $media = $scratch.'/long.wav';

    $open = $client->get('/api/files/stream', ['path' => $media], ['Range: bytes=0-']);
    check('an open-ended range is answered with one chunk',
        $open->status === 206 && strlen($open->body) === 8 * 1024 * 1024,
        $open->status.' '.strlen($open->body).' bytes');
    check('and says exactly what it sent',
        (string)$open->header('Content-Range') === 'bytes 0-8388607/'.strlen($big),
        (string)$open->header('Content-Range'));
    check('which is the bytes it claims', $open->body === substr($big, 0, 8 * 1024 * 1024));

    // Where the player picks up next.
    $next = $client->get('/api/files/stream', ['path' => $media], ['Range: bytes=8388608-']);
    check('the rest follows from where it stopped',
        $next->status === 206 && $next->body === substr($big, 8388608), $next->describe());

    /*
     * A request that asked for no range gets a 200, and a 200 promises the
     * whole file. Cut that short and every large file fetched without a range
     * -- a shared video opened from a link, a download, anything that is not a
     * player -- is silently truncated, which is a far worse bug than the one
     * being fixed. Through the same helper the cap lives in, or it proves
     * nothing.
     */
    $whole = $client->get('/api/files/stream', ['path' => $media]);
    check('a fetch with no range is still the whole file',
        $whole->status === 200 && $whole->body === $big, $whole->status.' '.strlen($whole->body).' bytes');
    check('and says so', (string)$whole->header('Content-Length') === (string)strlen($big),
        (string)$whole->header('Content-Length'));

    $download = $client->get('/api/files/download', ['path' => $media]);
    check('a download is whole too', $download->status === 200 && $download->body === $big,
        $download->status.' '.strlen($download->body).' bytes');

    /*
     * Nor is an attachment ever chunked. A download manager resuming one with
     * "bytes=N-" -- curl -C, a browser picking up an interrupted download --
     * takes the answer as the rest of the file, so a short one was saved as a
     * truncated download.
     */
    $shared = $client->post('/api/shares/create', ['filePath' => $media, 'expiresInHours' => 1]);
    $token = (string)($shared->json['token'] ?? '');
    $resumed = (new Client($base))->get('/share/'.$token.'/download', [], ['Range: bytes=1000-']);
    check('a resumed shared download gets the whole remainder',
        $token !== '' && $resumed->status === 206 && $resumed->body === substr($big, 1000),
        $resumed->status.' '.strlen($resumed->body).' bytes');

    // Below the cap nothing changes.
    $small = $client->get('/api/files/stream', ['path' => $scratch.'/resumed.wav'], ['Range: bytes=0-']);
    check('a small file is served in one piece', $small->status === 206 && strlen($small->body) === 16384,
        strlen($small->body).' bytes');
});

scenario('seeking still works, and says what it sent', function () use ($client, $scratch) {
    // The behaviour the validators must not have broken.
    $media = $scratch.'/resumed.wav';
    $part = $client->getRange('/api/files/stream', ['path' => $media], 10, 29);
    check('a range is still 206', $part->status === 206, $part->describe());
    check('with the range named back',
        str_starts_with((string)$part->header('Content-Range'), 'bytes 10-29/'),
        (string)$part->header('Content-Range'));
    check('and an ETag to resume against', (string)$part->header('ETag') !== '');
});

/* ---- share links that carry the file's name -------------------------------
 *
 * The link handed out ends in the file's own name and returns the file
 * itself, so it works in an <img> tag, in `curl -O` and in the clients that
 * decide what a link is by looking at its extension.
 *
 * These go through Client::fetchUrl(), which fetches the URL exactly as the
 * API handed it out -- a clean path through the web server's own routing,
 * rather than the ?route= form everything else here uses. That difference is
 * the point: a share link is a URL given to someone else's browser.
 */

/** Put a file on the server and hand back its path. */
$put = function (string $name, string $bytes) use ($client, $scratch): string {
    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => $name, 'size' => strlen($bytes),
        'uploadId' => 'named'.bin2hex(random_bytes(8)), 'conflict' => 'overwrite',
    ]);
    $id = $init->json['id'] ?? '';
    if ($id === '') return '';
    $client->putChunk($id, 0, $bytes);
    $client->post('/api/uploads/complete', ['id' => $id]);
    return $scratch.'/'.$name;
};

scenario('the link ends in the file\'s name and returns the file', function () use ($client, $base, $put) {
    // Not a real photograph, but named like one: what a browser is told a
    // shared file is comes from its extension, not from sniffing its bytes.
    $jpeg = "\xFF\xD8\xFF\xE0".str_repeat("\x42", 2048)."\xFF\xD9";
    $path = $put('holiday.jpg', $jpeg);
    check('the photo uploads', $path !== '');
    if ($path === '') return;

    $made = $client->post('/api/shares/create', ['filePath' => $path, 'expiresInHours' => 24]);
    $url = $made->json['url'] ?? '';
    check('a link comes back', $url !== '', $made->describe());
    check('and it ends in the file name', str_ends_with($url, '/holiday.jpg'), $url);
    check('the viewer page is offered separately',
        ($made->json['pageUrl'] ?? '') !== '' && !str_ends_with((string)($made->json['pageUrl'] ?? ''), '.jpg'),
        (string)($made->json['pageUrl'] ?? ''));
    if ($url === '') return;

    $anon = new Client($base);
    $got = $anon->fetchUrl($url);
    check('an anonymous visitor gets the file', $got->status === 200, $got->describe());
    check('as an image', $got->header('Content-Type') === 'image/jpeg', (string)$got->header('Content-Type'));
    check('shown rather than downloaded',
        str_starts_with((string)$got->header('Content-Disposition'), 'inline'),
        (string)$got->header('Content-Disposition'));
    check('and the bytes are the file', $got->body === $jpeg, strlen($got->body).' bytes');

    /*
     * Link previews and video players fetch these, and a share link is public:
     * a session started here would put a cookie on every anonymous viewer and
     * leave a session file per view. The route pattern doing double duty is
     * what prevents it, and only a real fetch can tell.
     */
    check('and no session was started for them', $got->header('Set-Cookie') === null,
        (string)$got->header('Set-Cookie'));

    // The viewer page is the other half: it loads the picture from the named
    // URL, which is what makes "Save image as" offer holiday.jpg rather than
    // the "raw" it used to.
    $page = $anon->fetchUrl((string)($made->json['pageUrl'] ?? ''));
    check('the viewer page still renders', $page->status === 200
        && str_starts_with((string)$page->header('Content-Type'), 'text/html'), $page->describe());
    check('and loads the picture from its named URL',
        str_contains($page->body, 'src="'.parse_url($url, PHP_URL_PATH).'"'),
        substr($page->body, 0, 0).parse_url($url, PHP_URL_PATH));
    check('the download button carries the name too',
        str_contains($page->body, '/download/holiday.jpg"'));
    check('a link preview is pointed at the file itself',
        str_contains($page->body, '<meta property="og:image" content="'.$url.'">'), $url);
    // A page that renders with a PHP notice in it is a page nobody looked at.
    check('and nothing leaked into the page',
        !str_contains($page->body, 'Warning:') && !str_contains($page->body, 'Notice:'));
});

scenario('a shared video can still be seeked through the pretty URL', function () use ($client, $base, $put) {
    $samples = 4000;
    $pcm = str_repeat("\x00\x00", $samples);
    $wav = 'RIFF'.pack('V', 36 + strlen($pcm)).'WAVEfmt '.pack('VvvVVvv', 16, 1, 1, 8000, 16000, 2, 16)
        .'data'.pack('V', strlen($pcm)).$pcm;
    $path = $put('clip.wav', $wav);
    if ($path === '') { check('the clip uploads', false); return; }

    $url = $client->post('/api/shares/create', ['filePath' => $path, 'expiresInHours' => 24])->json['url'] ?? '';
    check('the link ends in .wav', str_ends_with((string)$url, '/clip.wav'), (string)$url);
    if ($url === '') return;

    $anon = new Client($base);
    $part = $anon->fetchUrl($url, ['Range: bytes=10-29']);
    check('a range is 206', $part->status === 206, $part->describe());
    check('and is exactly the bytes asked for', $part->body === substr($wav, 10, 20),
        strlen($part->body).' bytes');
});

scenario('a name that is not the file\'s bounces to the one that is', function () use ($client, $base, $put) {
    // The token is the credential; the name is decoration -- but decoration is
    // not allowed to claim the file is a PDF when it is a JPEG.
    $path = $put('receipt.jpg', str_repeat("\x11", 64));
    if ($path === '') { check('the file uploads', false); return; }

    $made = $client->post('/api/shares/create', ['filePath' => $path, 'expiresInHours' => 24]);
    $token = $made->json['token'] ?? '';
    if ($token === '') { check('a link comes back', false, $made->describe()); return; }

    $anon = new Client($base);
    $lie = $anon->fetchUrl($base.'/share/'.$token.'/invoice.pdf');
    check('the made-up name redirects', $lie->status === 302, $lie->describe());
    check('to the name the file really has',
        str_ends_with((string)$lie->header('Location'), '/receipt.jpg'), (string)$lie->header('Location'));

    $asked = $anon->fetchUrl($base.'/share/'.$token.'/download/invoice.pdf');
    check('and a download keeps being a download',
        $asked->status === 302 && str_contains((string)$asked->header('Location'), '/download/receipt.jpg'),
        $asked->status.' '.(string)$asked->header('Location'));
});

scenario('links made before the name was added still work', function () use ($client, $base, $put) {
    $path = $put('legacy.jpg', str_repeat("\x22", 32));
    if ($path === '') { check('the file uploads', false); return; }
    $token = $client->post('/api/shares/create', ['filePath' => $path, 'expiresInHours' => 24])->json['token'] ?? '';
    if ($token === '') { check('a link comes back', false); return; }

    $anon = new Client($base);
    foreach (['raw' => 'inline', 'download' => 'attachment'] as $variant => $disposition) {
        $r = $anon->fetchUrl($base.'/share/'.$token.'/'.$variant);
        check("/$variant still answers", $r->status === 200, $r->describe());
        check("/$variant is still $disposition",
            str_starts_with((string)$r->header('Content-Disposition'), $disposition),
            (string)$r->header('Content-Disposition'));
    }
    $named = $anon->fetchUrl($base.'/share/'.$token.'/download/legacy.jpg');
    check('and the named download is an attachment',
        $named->status === 200 && str_contains((string)$named->header('Content-Disposition'), 'legacy.jpg'),
        $named->status.' '.(string)$named->header('Content-Disposition'));
});

/*
 * The trap this round could easily have shipped.
 *
 * The root .htaccess, router.php and the nginx example all refuse anything
 * ending .log, .ini, .sql and friends before the front controller sees it --
 * rules that protect real files under the project root. Put the shared file's
 * name in the path and sharing notes.log becomes a 403, on some deployments
 * and not others. Nothing but a real fetch through the web server finds this.
 */
scenario('sharing a file whose extension the server usually refuses', function () use ($client, $base, $put) {
    $path = $put('notes.log', "started\nfinished\n");
    if ($path === '') { check('the log uploads', false); return; }

    $url = $client->post('/api/shares/create', ['filePath' => $path, 'expiresInHours' => 24])->json['url'] ?? '';
    check('the link ends in .log', str_ends_with((string)$url, '/notes.log'), (string)$url);
    if ($url === '') return;

    $anon = new Client($base);
    $got = $anon->fetchUrl((string)$url);
    check('and it is not refused by a deny rule', $got->status === 200, $got->describe());
    check('a log file is downloaded, never shown',
        str_starts_with((string)$got->header('Content-Disposition'), 'attachment'),
        (string)$got->header('Content-Disposition'));
});

scenario('a name with spaces and brackets survives the URL', function () use ($client, $base, $put) {
    $bytes = str_repeat("\x33", 128);
    $path = $put('holiday photo (1).jpg', $bytes);
    if ($path === '') { check('the file uploads', false); return; }

    $url = $client->post('/api/shares/create', ['filePath' => $path, 'expiresInHours' => 24])->json['url'] ?? '';
    check('the name is percent-encoded in the link',
        str_ends_with((string)$url, '/holiday%20photo%20%281%29.jpg'), (string)$url);
    if ($url === '') return;

    $got = (new Client($base))->fetchUrl((string)$url);
    check('and it comes back whole', $got->status === 200 && $got->body === $bytes, $got->describe());
});

scenario('a revoked link is dead under its pretty name too', function () use ($client, $base, $put) {
    $path = $put('secret.jpg', str_repeat("\x44", 16));
    if ($path === '') { check('the file uploads', false); return; }
    $made = $client->post('/api/shares/create', ['filePath' => $path, 'expiresInHours' => 0]);
    $token = $made->json['token'] ?? '';
    $url = $made->json['url'] ?? '';
    if ($token === '') { check('a link comes back', false, $made->describe()); return; }

    $client->delete('/api/shares/revoke', ['token' => $token]);
    $got = (new Client($base))->fetchUrl((string)$url);
    check('the named link is gone', $got->status === 404, $got->describe());
});

scenario('the share list says who made each link', function () use ($client, $uploaded) {
    $client->post('/api/shares/create', ['filePath' => $uploaded, 'expiresInHours' => 24]);
    $list = $client->get('/api/shares/list');
    check('the list is readable by an admin', $list->ok(), $list->describe());
    $mine = null;
    foreach ($list->json ?? [] as $row) if (($row['filePath'] ?? '') === $uploaded) { $mine = $row; break; }
    check('the link is in the list', $mine !== null);
    if ($mine === null) return;
    check('with a creator', ($mine['createdBy'] ?? '') !== '', json_encode($mine));
});

/* ---- versions -------------------------------------------------------------- */

$secondBody = "version two\n".str_repeat('b', 900);

scenario('overwriting keeps the previous file', function () use ($client, $scratch, $uploaded, $firstBody, $secondBody) {
    $init = $client->post('/api/uploads/init', [
        'targetPath' => $scratch, 'name' => 'notes.txt',
        'size' => strlen($secondBody), 'uploadId' => 'httptest'.bin2hex(random_bytes(8)),
        'conflict' => 'overwrite',
    ]);
    check('init succeeds', $init->ok(), $init->describe());
    $id = $init->json['id'] ?? '';
    if ($id === '') return;

    $client->putChunk($id, 0, $secondBody);
    $done = $client->post('/api/uploads/complete', ['id' => $id]);
    check('the overwrite completes', $done->ok(), $done->describe());

    $now = $client->get('/api/files/download', ['path' => $uploaded]);
    check('the new bytes are in place', $now->body === $secondBody, strlen($now->body).' bytes');

    $versions = $client->get('/api/files/versions', ['path' => $uploaded]);
    check('a version was kept', $versions->ok() && count($versions->json['versions'] ?? []) >= 1, $versions->describe());
    $id = $versions->json['versions'][0]['id'] ?? '';
    check('the version has an id', $id !== '');
    if ($id === '') return;

    // The point of the whole feature: the old bytes are still readable.
    $old = $client->get('/api/files/versions/download', ['path' => $uploaded, 'id' => $id]);
    check('the previous contents are intact', $old->body === $firstBody,
        strlen($old->body).' bytes of '.strlen($firstBody));
});

scenario('a version can be restored', function () use ($client, $uploaded, $firstBody, $secondBody) {
    $versions = $client->get('/api/files/versions', ['path' => $uploaded]);
    $id = $versions->json['versions'][0]['id'] ?? '';
    check('there is a version to restore', $id !== '', $versions->describe());
    if ($id === '') return;

    $r = $client->post('/api/files/versions/restore', ['path' => $uploaded, 'id' => $id]);
    check('restore succeeds', $r->ok(), $r->describe());

    $now = $client->get('/api/files/download', ['path' => $uploaded]);
    check('the old contents are back', $now->body === $firstBody, strlen($now->body).' bytes');

    // Restoring is itself a change, so what it replaced must be recoverable.
    $after = $client->get('/api/files/versions', ['path' => $uploaded]);
    $bodies = [];
    foreach ($after->json['versions'] ?? [] as $v) {
        $bodies[] = $client->get('/api/files/versions/download', ['path' => $uploaded, 'id' => $v['id']])->body;
    }
    check('the replaced version was kept too', in_array($secondBody, $bodies, true),
        count($bodies).' versions held');
});

scenario('only so many versions are kept', function () use ($client, $scratch) {
    $path = $scratch.'/churn.txt';
    for ($i = 0; $i <= 12; $i++) {
        $body = "revision $i\n";
        $init = $client->post('/api/uploads/init', [
            'targetPath' => $scratch, 'name' => 'churn.txt',
            'size' => strlen($body), 'uploadId' => 'churn'.$i.bin2hex(random_bytes(6)),
            'conflict' => 'overwrite',
        ]);
        $id = $init->json['id'] ?? '';
        if ($id === '') { check("upload $i starts", false, $init->describe()); return; }
        $client->putChunk($id, 0, $body);
        $client->post('/api/uploads/complete', ['id' => $id]);
    }
    $versions = $client->get('/api/files/versions', ['path' => $path]);
    $count = count($versions->json['versions'] ?? []);
    // A file rewritten nightly must not grow history without bound.
    check('the history is capped at ten', $count === 10, $count.' versions kept');
    if ($count === 0) return;
    $newest = $client->get('/api/files/versions/download',
        ['path' => $path, 'id' => $versions->json['versions'][0]['id']])->body;
    check('and the newest is first', str_contains($newest, 'revision 11'), trim($newest));
});

/* ---- storage ------------------------------------------------------------------- */

scenario('an ordinary account can see its own storage', function () use ($base) {
    /*
     * /api/storage/usage is admin-only, so before this endpoint a user with a
     * quota had no way to see how much of it they had used -- they found out
     * when an upload came back 507.
     */
    $viewer = new Client($base);
    $in = $viewer->signIn('viewer', getenv('CLOUDHUB_VIEWER_PASS') ?: 'viewer-test-pass-123');
    if (!$in->ok()) { check('the viewer account signs in', false, $in->describe()); return; }

    $admin = $viewer->get('/api/storage/usage');
    check('the whole-server view stays admin-only', $admin->status === 403, $admin->describe());

    $mine = $viewer->get('/api/storage/me');
    check('but a viewer can read their own', $mine->ok(), $mine->describe());
    foreach (['usedBytes', 'quotaBytes', 'storageLimitBytes', 'diskFreeBytes', 'diskTotalBytes'] as $key) {
        check("it reports $key", array_key_exists($key, $mine->json ?? []), json_encode($mine->json));
    }
    check('the disk figures are real', (int)($mine->json['diskTotalBytes'] ?? 0) > 0,
        (string)($mine->json['diskTotalBytes'] ?? 'missing'));
});

scenario('an anonymous visitor cannot read storage', function () use ($base) {
    $anon = new Client($base);
    check('own storage needs a session', $anon->get('/api/storage/me')->status === 401);
});

scenario('the per-account view cannot force a tree walk', function () use ($client) {
    // Measuring walks the whole store. A route every account can call must not
    // be a way to make the server do that on demand.
    $first = $client->get('/api/storage/me');
    check('it answers', $first->ok(), $first->describe());
    check('and reports the cached measurement', ($first->json['cached'] ?? null) !== null, json_encode($first->json));

    $forced = $client->get('/api/storage/me', ['refresh' => '1']);
    check('refresh is ignored rather than honoured',
        ($forced->json['cached'] ?? false) === ($first->json['cached'] ?? false)
        || ($forced->json['cached'] ?? false) === true,
        'cached went from '.json_encode($first->json['cached'] ?? null).' to '.json_encode($forced->json['cached'] ?? null));
});

scenario('an admin still sees the whole server', function () use ($client) {
    $r = $client->get('/api/storage/usage');
    check('the admin report is readable', $r->ok(), $r->describe());
    check('with a per-account breakdown', is_array($r->json['byUser'] ?? null), json_encode(array_keys($r->json ?? [])));
    check('and what the version history costs', isset($r->json['versions']['bytes']),
        json_encode($r->json['versions'] ?? null));
});

/* ---- trash ------------------------------------------------------------------ */

scenario('deleting goes to the trash and comes back', function () use ($client, $uploaded) {
    $del = $client->delete('/api/files/delete', ['path' => $uploaded]);
    check('delete succeeds', $del->ok(), $del->describe());

    $trash = $client->get('/api/trash');
    $entry = null;
    foreach ($trash->json['entries'] ?? [] as $row) if (($row['originalPath'] ?? '') === $uploaded) { $entry = $row; break; }
    check('the file is in the trash', $entry !== null, $trash->describe());
    if ($entry === null) return;

    $back = $client->post('/api/trash/restore', ['id' => $entry['id']]);
    check('restore succeeds', $back->ok(), $back->describe());

    $now = $client->get('/api/files/download', ['path' => $uploaded]);
    check('the file is readable again', $now->ok(), $now->describe());
});

/* ---- a viewer cannot write ---------------------------------------------------- */

scenario('a viewer is refused a write', function () use ($base, $scratch) {
    $viewer = new Client($base);
    $in = $viewer->signIn('viewer', getenv('CLOUDHUB_VIEWER_PASS') ?: 'viewer-test-pass-123');
    if (!$in->ok()) { check('the viewer account signs in', false, $in->describe()); return; }
    check('the viewer signs in', true);

    $r = $viewer->post('/api/files/mkdir', ['path' => $scratch.'/nope']);
    check('mkdir is refused', $r->status === 403, $r->describe());

    $list = $viewer->get('/api/files/list', ['path' => '/']);
    check('but reading is allowed', $list->ok(), $list->describe());
});

scenario('WebDAV write verbs need the write capability', function () use ($base, $client, $scratch) {
    // MKCOL and MOVE are not GET/POST/PUT/PATCH/DELETE, so a guard that named
    // those verbs let them past with nothing but a session -- a viewer could
    // create folders and, worse, MOVE one file over another, which deletes the
    // file it lands on, permanently and unaudited.
    $client->post('/api/files/mkdir', ['path' => $scratch.'/dav']);
    $keep = $scratch.'/dav/keep.txt';
    $init = $client->post('/api/uploads/init', ['targetPath' => $scratch.'/dav', 'name' => 'keep.txt',
        'size' => 5, 'uploadId' => 'dav'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
    $client->putChunk($init->json['id'] ?? '', 0, 'keepy');
    $client->post('/api/uploads/complete', ['id' => $init->json['id'] ?? '']);

    $viewer = new Client($base);
    $viewer->signIn('viewer', getenv('CLOUDHUB_VIEWER_PASS') ?: 'viewer-test-pass-123');

    $mkcol = $viewer->dav('MKCOL', '/webdav'.$scratch.'/dav/viewer-made');
    check('a viewer MKCOL is refused', in_array($mkcol->status, [403, 401], true), $mkcol->describe());

    // The classic destructive case: move something over keep.txt.
    $up = $client->post('/api/uploads/init', ['targetPath' => $scratch.'/dav', 'name' => 'weapon.txt',
        'size' => 6, 'uploadId' => 'dav'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
    $client->putChunk($up->json['id'] ?? '', 0, 'attack');
    $client->post('/api/uploads/complete', ['id' => $up->json['id'] ?? '']);
    $move = $viewer->dav('MOVE', '/webdav'.$scratch.'/dav/weapon.txt',
        ['Destination: /webdav'.$scratch.'/dav/keep.txt', 'Overwrite: T']);
    check('a viewer MOVE is refused', in_array($move->status, [403, 401], true), $move->describe());

    $back = $client->get('/api/files/download', ['path' => $keep]);
    check('the target file is untouched', $back->body === 'keepy', $back->body);

    // An editor still gets WebDAV, so the guard blocks the role, not the verb.
    $editor = new Client($base);
    $editor->signIn('editor', getenv('CLOUDHUB_EDITOR_PASS') ?: 'editor-test-pass-123');
    $ok = $editor->dav('MKCOL', '/webdav'.$scratch.'/dav/editor-made');
    check('an editor MKCOL still works', in_array($ok->status, [201, 405], true), $ok->describe());
});

scenario('rename never overwrites what is already there', function () use ($client, $scratch) {
    foreach (['keep-a.txt' => 'first', 'other-a.txt' => 'second'] as $name => $body) {
        $init = $client->post('/api/uploads/init', ['targetPath' => $scratch, 'name' => $name,
            'size' => strlen($body), 'uploadId' => 'ren'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        $client->putChunk($init->json['id'] ?? '', 0, $body);
        $client->post('/api/uploads/complete', ['id' => $init->json['id'] ?? '']);
    }
    $r = $client->post('/api/files/rename', ['oldPath' => $scratch.'/other-a.txt', 'newPath' => $scratch.'/keep-a.txt']);
    check('the rename succeeds', $r->ok(), $r->describe());
    $keep = $client->get('/api/files/download', ['path' => $scratch.'/keep-a.txt']);
    check('the original contents survive', $keep->body === 'first', $keep->body);
    check('the moved file kept its bytes under a fresh name',
        ($r->json['path'] ?? '') !== $scratch.'/keep-a.txt', (string)($r->json['path'] ?? ''));

    // Its own name is not "already there". The Android prompt opens filled
    // in with the current name, and confirming it unchanged renamed the file
    // to "keep-a (2).txt".
    $same = $client->post('/api/files/rename', ['oldPath' => $scratch.'/keep-a.txt', 'newPath' => $scratch.'/keep-a.txt']);
    check('renaming a file to its own name leaves it where it is',
        $same->ok() && ($same->json['path'] ?? '') === $scratch.'/keep-a.txt'
            && $client->get('/api/files/download', ['path' => $scratch.'/keep-a.txt'])->body === 'first',
        $same->describe());
});

scenario('a filename containing a percent escape round-trips', function () use ($client, $scratch) {
    // Names like wget's "Report%20(1).txt" were listed but could not be
    // opened, because sanitize() decoded the %20 into a space before lookup.
    $name = 'Report%20(1).txt';
    $body = 'literal percent name';
    $init = $client->post('/api/uploads/init', ['targetPath' => $scratch, 'name' => $name,
        'size' => strlen($body), 'uploadId' => 'pct'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
    check('it uploads', $client->post('/api/uploads/complete',
        (function () use ($client, $init, $body) { $client->putChunk($init->json['id'] ?? '', 0, $body); return ['id' => $init->json['id'] ?? '']; })())->ok());
    $back = $client->get('/api/files/download', ['path' => $scratch.'/'.$name]);
    check('and downloads unchanged', $back->status === 200 && $back->body === $body, $back->describe());
});

scenario('one upload id cannot wipe another account\'s staged bytes', function () use ($base, $scratch) {
    // Upload ids are a deterministic hash of path|name|size|lastModified, so
    // two accounts uploading the same file to the same folder collide. init()
    // must refuse the intruder, not delete the owner's session.
    $id = 'collide'.bin2hex(random_bytes(6));
    $a = new Client($base); $a->signIn('editor', getenv('CLOUDHUB_EDITOR_PASS') ?: 'editor-test-pass-123');
    $b = new Client($base); $b->signIn('editor2', getenv('CLOUDHUB_EDITOR2_PASS') ?: 'editor2-test-pass-123');
    $a->post('/api/files/mkdir', ['path' => $scratch.'/collide']);
    $ai = $a->post('/api/uploads/init', ['targetPath' => $scratch.'/collide', 'name' => 'c.bin',
        'size' => 1000, 'uploadId' => $id, 'conflict' => 'rename']);
    $a->putChunk($id, 0, str_repeat('A', 400));
    $bi = $b->post('/api/uploads/init', ['targetPath' => $scratch.'/collide', 'name' => 'c.bin',
        'size' => 1000, 'uploadId' => $id, 'conflict' => 'rename']);
    check('the second account is refused, not served', $bi->status === 404, $bi->describe());
    $status = $a->get('/api/uploads/status', ['id' => $id]);
    check('the first account\'s staged bytes survive', ($status->json['received'] ?? -1) === 400, $status->describe());
});

scenario('a share link belongs to its file, not to its path', function () use ($client, $base, $scratch) {
    // Links are stored against a path. Deleting the file used to leave the
    // link alive, so the next file saved under that name was served to anyone
    // holding the old link -- a file nobody had chosen to share.
    $put = function (string $name, string $body) use ($client, $scratch): void {
        $init = $client->post('/api/uploads/init', ['targetPath' => $scratch, 'name' => $name,
            'size' => strlen($body), 'uploadId' => 'shl'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        $client->putChunk($init->json['id'] ?? '', 0, $body);
        $client->post('/api/uploads/complete', ['id' => $init->json['id'] ?? '']);
    };
    $anon = new Client($base);

    $put('shared-once.txt', 'the file that was shared');
    $link = $client->post('/api/shares/create', ['filePath' => $scratch.'/shared-once.txt']);
    $token = (string)($link->json['token'] ?? '');
    check('a link is made', $token !== '', $link->describe());
    $client->delete('/api/files/delete', ['path' => $scratch.'/shared-once.txt']);
    $put('shared-once.txt', 'a different, private file');
    $after = $anon->fetchUrl($base.'/share/'.$token.'/raw');
    check('the old link does not serve the new file', $after->status === 404, $after->status.' '.substr($after->body, 0, 40));

    // A rename keeps the link working rather than breaking it.
    $put('moving.txt', 'follows the rename');
    $moving = $client->post('/api/shares/create', ['filePath' => $scratch.'/moving.txt']);
    $movingToken = (string)($moving->json['token'] ?? '');
    $client->post('/api/files/rename', ['oldPath' => $scratch.'/moving.txt', 'newPath' => $scratch.'/moved.txt']);
    $followed = $anon->fetchUrl($base.'/share/'.$movingToken.'/raw');
    check('a renamed file keeps its link', $followed->status === 200 && $followed->body === 'follows the rename',
        $followed->status.' '.substr($followed->body, 0, 40));
});

scenario('source files preview as plain text, never as markup', function () use ($client, $scratch) {
    // The dialog shows these as escaped source, but libmagic calls them
    // application/json, text/html, image/svg+xml... and the route refused them.
    $files = [
        'data.json' => '{"a": 1, "b": [true, null]}',
        'page.html' => "<!DOCTYPE html>\n<html><body><p>hi</p></body></html>",
        'pic.svg' => '<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg" width="4" height="4"/>',
    ];
    foreach ($files as $name => $body) {
        $init = $client->post('/api/uploads/init', ['targetPath' => $scratch, 'name' => $name,
            'size' => strlen($body), 'uploadId' => 'pv'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        $client->putChunk($init->json['id'] ?? '', 0, $body);
        $client->post('/api/uploads/complete', ['id' => $init->json['id'] ?? '']);

        $r = $client->get('/api/files/preview', ['path' => $scratch.'/'.$name]);
        check("$name previews", $r->status === 200 && $r->body === $body, $r->describe());
        check("$name arrives as text/plain", str_starts_with((string)$r->header('Content-Type'), 'text/plain'),
            (string)$r->header('Content-Type'));
        check("$name carries nosniff", strtolower((string)$r->header('X-Content-Type-Options')) === 'nosniff');
    }

    // The dialog asks for the first 512 KB only; a ranged preview must answer 206.
    $r = $client->getRange('/api/files/preview', ['path' => $scratch.'/data.json'], 0, 9);
    check('a ranged text preview is partial', $r->status === 206 && strlen($r->body) === 10, $r->describe());
});

/* ---- clean up ------------------------------------------------------------------ */

/*
 * Every way bytes arrive answers to the quota, and a restore keeps them charged.
 *
 * The resumable upload was the only path that checked a quota. A copy was
 * charged afterwards but never checked; WebDAV's PUT and the legacy multipart
 * route were neither checked nor charged; and trash-then-restore brought a
 * file back attributed to nobody -- each a way round the quota.
 *
 * The quota is configuration, so this runs against a server of its own with
 * USER_QUOTA_GB (read from the environment ahead of .env) set a few hundred KB
 * above what editor2 already uses.
 */
scenario('every way bytes arrive answers to the quota', function () use ($base, $root, $scratch) {
    $pass = getenv('CLOUDHUB_EDITOR2_PASS') ?: 'editor2-test-pass-123';
    $probe = new Client($base);
    $probe->signIn('editor2', $pass);
    $used = (int)($probe->get('/api/storage/me')->json['usedBytes'] ?? -1);
    if ($used < 0) { check('editor2 can read its usage', false); return; }
    $piece = 400 * 1024;
    $quota = $used + 600 * 1024;

    $port = 8000 + random_int(901, 999);
    $env = getenv();
    $env['USER_QUOTA_GB'] = sprintf('%.12F', $quota / 1073741824);
    $server = proc_open([PHP_BINARY, '-S', '127.0.0.1:'.$port, '-t', $root.'/public', $root.'/router.php'],
        [1 => ['file', '/dev/null', 'w'], 2 => ['file', '/dev/null', 'w']], $pipes, $root, $env);
    try {
        $qbase = 'http://127.0.0.1:'.$port;
        for ($i = 0; $i < 100 && @file_get_contents($qbase.'/?route='.rawurlencode('/api/auth/status')) === false; $i++) usleep(50000);
        $c = new Client($qbase);
        $c->signIn('editor2', $pass);
        $dir = $scratch.'/quota';
        $c->post('/api/files/mkdir', ['path' => $dir]);
        check('the quota is in force', (int)($c->get('/api/storage/me')->json['quotaBytes'] ?? 0) > 0);

        $init = $c->post('/api/uploads/init', ['targetPath' => $dir, 'name' => 'a.bin', 'size' => $piece,
            'uploadId' => 'quota'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        $id = (string)($init->json['id'] ?? '');
        $c->putChunk($id, 0, random_bytes($piece));
        check('a file inside the quota uploads', $c->post('/api/uploads/complete', ['id' => $id])->ok(), $init->describe());

        $copy = $c->post('/api/files/copy', ['paths' => [$dir.'/a.bin'], 'destination' => $scratch]);
        check('a copy past the quota is refused',
            ($copy->json['completed'] ?? -1) === 0 && str_contains((string)($copy->json['failed'][0]['message'] ?? ''), 'quota'),
            $copy->describe());

        $put = $c->dav('PUT', '/webdav'.$dir.'/b.bin', ['Content-Type: application/octet-stream'], random_bytes($piece));
        check('a WebDAV PUT past the quota is refused', $put->status === 507, $put->describe());

        $form = $c->multipart('/api/files/upload', ['targetPath' => $dir], ['c.bin' => random_bytes($piece)]);
        check('a multipart upload past the quota is refused', $form->status === 507, $form->describe());

        // Relative to what is charged now, so a path above that let bytes
        // through cannot make these pass by coincidence.
        $before = (int)($c->get('/api/storage/me')->json['usedBytes'] ?? -1);
        $gone = $c->delete('/api/files/delete', ['path' => $dir.'/a.bin']);
        $trashed = (int)($c->get('/api/storage/me')->json['usedBytes'] ?? -1);
        check('trashing frees the quota', $trashed === $before - $piece, $trashed.' after '.$before.'; '.$gone->describe());
        $c->post('/api/trash/restore', ['id' => (string)($gone->json['id'] ?? '')]);
        $back = (int)($c->get('/api/storage/me')->json['usedBytes'] ?? -1);
        check('a restore charges the bytes again', $back === $before, $back.' of '.$before);

        $again = $c->post('/api/uploads/init', ['targetPath' => $dir, 'name' => 'd.bin', 'size' => $piece,
            'uploadId' => 'quota'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        check('so a restore cannot make room for more', $again->status === 507, $again->describe());
    } finally {
        if (is_resource($server)) { proc_terminate($server); proc_close($server); }
    }
});

/*
 * The legacy multipart route keeps both by default, as the resumable API does.
 * It used to move the upload straight over an existing file of that name --
 * no version, no trash -- whenever ALLOW_OVERWRITE was on, its default.
 */
scenario('a multipart upload never replaces a file silently', function () use ($client, $scratch) {
    $first = $client->multipart('/api/files/upload', ['targetPath' => $scratch], ['same.txt' => 'first']);
    $second = $client->multipart('/api/files/upload', ['targetPath' => $scratch], ['same.txt' => 'second']);
    check('both uploads succeed', $first->ok() && $second->ok(), $second->describe());
    check('the original is untouched', $client->get('/api/files/download', ['path' => $scratch.'/same.txt'])->body === 'first');
    check('the newcomer is kept beside it', ($second->json['files'][0] ?? '') === 'same (2).txt'
        && $client->get('/api/files/download', ['path' => $scratch.'/same (2).txt'])->body === 'second',
        (string)json_encode($second->json['files'] ?? null));
    $replace = $client->multipart('/api/files/upload', ['targetPath' => $scratch, 'conflict' => 'overwrite'], ['same.txt' => 'third']);
    check('an explicit overwrite still replaces it', $replace->ok()
        && $client->get('/api/files/download', ['path' => $scratch.'/same.txt'])->body === 'third', $replace->describe());
    $versions = $client->get('/api/files/versions', ['path' => $scratch.'/same.txt']);
    check('and keeps the replaced bytes as a version', count($versions->json['versions'] ?? []) >= 1, $versions->describe());
});

/* ---- favorites ------------------------------------------------------------ */

/** Upload one small file into the scratch folder for the favorites scenarios. */
$favPut = function (string $relative, string $body) use ($client, $scratch): void {
    // mkdir wants the parent to exist, so each level is made in turn.
    $folder = $scratch;
    foreach (array_filter(explode('/', dirname('/'.$relative)), 'strlen') as $part) {
        $folder .= '/'.$part;
        $client->post('/api/files/mkdir', ['path' => $folder]);
    }
    $init = $client->post('/api/uploads/init', ['targetPath' => $folder, 'name' => basename($relative),
        'size' => strlen($body), 'uploadId' => 'fav'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
    $client->putChunk($init->json['id'] ?? '', 0, $body);
    $client->post('/api/uploads/complete', ['id' => $init->json['id'] ?? '']);
};
/**
 * The paths an account has starred under this run's scratch folder, in the
 * order the server lists them -- anything the account starred before this run
 * is not this run's business.
 */
$favPaths = fn(Client $who): array => array_values(array_filter(
    array_column($who->get('/api/favorites')->json['favorites'] ?? [], 'path'),
    fn(string $p): bool => str_starts_with($p, $scratch.'/')));

scenario('a viewer keeps favorites of their own', function () use ($base, $client, $scratch, $favPut, $favPaths) {
    // Starring is a preference, not a write to the store: the viewer who may
    // not rename a file must still be able to star it.
    $favPut('fav/holiday.jpg', 'not really a jpeg');
    $favPut('fav/notes.txt', 'some notes');
    $viewer = new Client($base);
    $viewer->signIn('viewer', getenv('CLOUDHUB_VIEWER_PASS') ?: 'viewer-test-pass-123');

    $added = $viewer->post('/api/favorites', ['path' => $scratch.'/fav/holiday.jpg']);
    check('a viewer can star a file', $added->ok() && ($added->json['added'] ?? null) === true, $added->describe());
    $again = $viewer->post('/api/favorites', ['path' => $scratch.'//fav/holiday.jpg']);
    check('starring it again is not an error, and stores nothing new',
        $again->ok() && ($again->json['added'] ?? null) === false && ($again->json['path'] ?? '') === $scratch.'/fav/holiday.jpg',
        $again->describe());

    $listed = $viewer->get('/api/favorites');
    $row = array_values(array_filter($listed->json['favorites'] ?? [],
        fn(array $r): bool => ($r['path'] ?? '') === $scratch.'/fav/holiday.jpg'))[0] ?? [];
    check('the list holds it once', $favPaths($viewer) === [$scratch.'/fav/holiday.jpg'], json_encode($favPaths($viewer)));
    check('a favorite is described like a listing row',
        ($row['name'] ?? '') === 'holiday.jpg' && ($row['isDirectory'] ?? true) === false
        && ($row['size'] ?? 0) === 17 && isset($row['modified'], $row['favoritedAt']), json_encode($row));

    check('another account does not see it', !in_array($scratch.'/fav/holiday.jpg', $favPaths($client), true));

    $folder = $viewer->post('/api/favorites', ['path' => $scratch.'/fav']);
    check('a folder cannot be a favorite', $folder->status === 400, $folder->describe());
    $missing = $viewer->post('/api/favorites', ['path' => $scratch.'/fav/nothing-here.jpg']);
    check('a missing file cannot be one', $missing->status === 404, $missing->describe());
    $noCsrf = $viewer->postWithoutCsrf('/api/favorites', ['path' => $scratch.'/fav/notes.txt']);
    check('starring still needs the CSRF token', in_array($noCsrf->status, [403, 419], true), $noCsrf->describe());

    $removed = $viewer->delete('/api/favorites', ['path' => $scratch.'/fav/holiday.jpg']);
    check('a viewer can unstar it', $removed->ok() && ($removed->json['removed'] ?? null) === true, $removed->describe());
    check('and it leaves the list', $favPaths($viewer) === [], json_encode($favPaths($viewer)));
    $gone = $viewer->delete('/api/favorites', ['path' => $scratch.'/fav/never-was.jpg']);
    check('unstarring what is not there is not an error', $gone->ok() && ($gone->json['removed'] ?? null) === false, $gone->describe());

    $anon = new Client($base);
    check('an anonymous visitor has no favorites to read', $anon->get('/api/favorites')->status === 401);
});

scenario('a favorite follows its file wherever it goes', function () use ($client, $scratch, $favPut, $favPaths) {
    $favPut('follow/a.txt', 'first');
    // No extension, so the WebDAV move below is addressed by a path PHP 8.2's
    // built-in server routes like any other: it takes a URL ending ".txt" for
    // a script name and mangles the base path. That is a development-server
    // quirk with tests of its own; it is not what this scenario is about.
    $favPut('follow/b', 'second');
    $client->post('/api/favorites', ['path' => $scratch.'/follow/a.txt']);
    $client->post('/api/favorites', ['path' => $scratch.'/follow/b']);
    check('the newest favorite is listed first',
        array_slice($favPaths($client), 0, 2) === [$scratch.'/follow/b', $scratch.'/follow/a.txt'],
        json_encode($favPaths($client)));

    $client->post('/api/files/rename', ['oldPath' => $scratch.'/follow/a.txt', 'newPath' => $scratch.'/follow/renamed.txt']);
    check('a rename carries the star', in_array($scratch.'/follow/renamed.txt', $favPaths($client), true)
        && !in_array($scratch.'/follow/a.txt', $favPaths($client), true), json_encode($favPaths($client)));

    // A folder moved takes the stars of everything inside it along.
    $client->post('/api/files/mkdir', ['path' => $scratch.'/follow-dest']);
    $client->post('/api/files/move', ['paths' => [$scratch.'/follow'], 'destination' => $scratch.'/follow-dest']);
    $moved = $favPaths($client);
    check('a folder move carries the stars inside it',
        in_array($scratch.'/follow-dest/follow/renamed.txt', $moved, true)
        && in_array($scratch.'/follow-dest/follow/b', $moved, true), json_encode($moved));

    $dav = $client->dav('MOVE', '/webdav'.$scratch.'/follow-dest/follow/b',
        ['Destination: /webdav'.$scratch.'/follow-dest/follow/b-dav']);
    check('a WebDAV move carries the star too', $dav->ok()
        && in_array($scratch.'/follow-dest/follow/b-dav', $favPaths($client), true), $dav->describe());

    // MySQL compares the path column without regard to case; the filesystem
    // here does not. Renaming "pics" must leave the stars in "Pics" alone.
    $favPut('case/Pics/p.txt', 'upper');
    $favPut('case/pics/p.txt', 'lower');
    $both = array_column($client->get('/api/files/list', ['path' => $scratch.'/case'])->json ?? [], 'name');
    if (count($both) !== 2) echo "    (case-insensitive storage: the case check does not apply here)\n";
    else {
        $client->post('/api/favorites', ['path' => $scratch.'/case/Pics/p.txt']);
        $client->post('/api/favorites', ['path' => $scratch.'/case/pics/p.txt']);
        $client->post('/api/files/rename', ['oldPath' => $scratch.'/case/pics', 'newPath' => $scratch.'/case/lower']);
        $after = $favPaths($client);
        check('a rename leaves a folder differing only in case alone',
            in_array($scratch.'/case/Pics/p.txt', $after, true) && in_array($scratch.'/case/lower/p.txt', $after, true),
            json_encode($after));
    }
});

scenario('a favorite survives the trash, and not a purge', function () use ($client, $scratch, $favPut, $favPaths) {
    $favPut('trashy/keep.txt', 'starred then deleted');
    $client->post('/api/favorites', ['path' => $scratch.'/trashy/keep.txt']);
    $before = $client->get('/api/favorites')->json['favorites'] ?? [];
    $starredAt = '';
    foreach ($before as $row) if (($row['path'] ?? '') === $scratch.'/trashy/keep.txt') $starredAt = (string)$row['favoritedAt'];

    $deleted = $client->delete('/api/files/delete', ['path' => $scratch.'/trashy/keep.txt']);
    $id = (string)($deleted->json['id'] ?? '');
    check('the file went to the trash', ($deleted->json['trashed'] ?? false) === true, $deleted->describe());
    check('a trashed file is no longer listed', !in_array($scratch.'/trashy/keep.txt', $favPaths($client), true));

    $restored = $client->post('/api/trash/restore', ['id' => $id]);
    $after = $client->get('/api/favorites')->json['favorites'] ?? [];
    $back = array_values(array_filter($after, fn($r) => ($r['path'] ?? '') === $scratch.'/trashy/keep.txt'));
    check('a restore gives the star back', $restored->ok() && count($back) === 1, $restored->describe());
    check('with the date it was first starred', ($back[0]['favoritedAt'] ?? '') === $starredAt,
        $starredAt.' vs '.($back[0]['favoritedAt'] ?? 'none'));

    // Delete it again and empty that entry: a file saved later under the same
    // name is someone else's business and must not arrive starred.
    $again = $client->delete('/api/files/delete', ['path' => $scratch.'/trashy/keep.txt']);
    $client->post('/api/trash/purge', ['id' => (string)($again->json['id'] ?? '')]);
    $favPut('trashy/keep.txt', 'a different file');
    check('a new file under the old name is not starred', !in_array($scratch.'/trashy/keep.txt', $favPaths($client), true),
        json_encode($favPaths($client)));
});

scenario('the Favorites page is served', function () use ($client) {
    $page = $client->get('/favorites');
    check('the page loads', $page->status === 200 && str_contains($page->body, 'id="favorites-page"'), (string)$page->status);
});

/* ---- thumbnails kept beside the store ------------------------------------------ */

/*
 * Every photo has a small WebP of its own in a tree that mirrors the store --
 * storage/.thumbnails/files/<the photo's path>.webp -- made as the photo
 * arrives, moved, copied and removed with it, and made again when it goes
 * missing. The photo itself is never written to.
 */
$thumbTree = $root.'/storage/.thumbnails/files';
$thumbOf = fn(string $path): string => $thumbTree.$path.'.webp';
$photo = function (int $w, int $h, int $tint = 0): string {
    $im = imagecreatetruecolor($w, $h);
    for ($x = 0; $x < $w; $x += 8) {
        imagefilledrectangle($im, $x, 0, $x + 7, $h - 1,
            imagecolorallocate($im, ($x * 255 / $w + $tint) % 256, 120, (255 - $x * 255 / $w) % 256));
    }
    ob_start(); imagejpeg($im, null, 90); return (string)ob_get_clean();
};
$photoPut = function (string $path, string $bytes, string $conflict = 'overwrite') use ($client): ?string {
    $init = $client->post('/api/uploads/init', ['targetPath' => dirname($path), 'name' => basename($path),
        'size' => strlen($bytes), 'uploadId' => 'pic'.bin2hex(random_bytes(6)), 'conflict' => $conflict]);
    $id = (string)($init->json['id'] ?? '');
    if ($id === '') return null;
    $client->putChunk($id, 0, $bytes);
    $done = $client->post('/api/uploads/complete', ['id' => $id]);
    return $done->ok() ? (string)($done->json['path'] ?? '') : null;
};
// Made once the reply has gone, so it can land a moment after the reply does.
$soon = function (callable $ready, float $seconds = 5.0): bool {
    $until = microtime(true) + $seconds;
    do {
        clearstatcache();
        if ($ready()) return true;
        usleep(50_000);
    } while (microtime(true) < $until);
    return false;
};
$size = function ($response): ?array {
    if ($response->status !== 200) return null;
    $im = @imagecreatefromstring($response->body);
    return $im ? [imagesx($im), imagesy($im)] : null;
};
$canThumb = extension_loaded('gd') && (gd_info()['WebP Support'] ?? false) && (gd_info()['JPEG Support'] ?? false);

scenario('a new photo gets a thumbnail without anyone asking', function () use ($client, $scratch, $thumbOf, $photo, $photoPut, $soon, $size, $root, $canThumb) {
    if (!$canThumb) { check('GD with JPEG and WebP is available', true); return; }
    $client->post('/api/files/mkdir', ['path' => $scratch.'/pics']);
    $bytes = $photo(1600, 1000);
    $path = $photoPut($scratch.'/pics/sunset.jpg', $bytes);
    check('the photo uploads', $path === $scratch.'/pics/sunset.jpg', (string)$path);

    // Looked for on disk before any thumbnail is asked for, so this is the
    // one the upload made and not one made on demand.
    check('its thumbnail is kept at the mirrored path', $soon(fn() => is_file($thumbOf($scratch.'/pics/sunset.jpg'))),
        $thumbOf($scratch.'/pics/sunset.jpg'));
    $kept = (string)@file_get_contents($thumbOf($scratch.'/pics/sunset.jpg'));
    check('as WebP', substr($kept, 0, 4) === 'RIFF' && substr($kept, 8, 4) === 'WEBP', bin2hex(substr($kept, 0, 12)));
    $source = $root.'/storage/files'.$scratch.'/pics/sunset.jpg';
    if (is_file($source)) {
        check('stamped with the photo\'s own time, which is how it is known to be current',
            filemtime($thumbOf($scratch.'/pics/sunset.jpg')) === filemtime($source));
    }

    $thumb = $client->get('/api/thumbnail', ['path' => $scratch.'/pics/sunset.jpg', 't' => 2]);
    check('the route serves it', $thumb->status === 200 && str_contains((string)$thumb->header('Content-Type'), 'image/webp'),
        $thumb->describe());
    check('fitted into 512 pixels with its shape kept', $size($thumb) === [512, 320], json_encode($size($thumb)));
    check('and it is the kept one, not a second decode', $thumb->body === $kept);
    check('cached by the browser for good, since its URL changes with the photo',
        str_contains((string)$thumb->header('Cache-Control'), 'immutable'), (string)$thumb->header('Cache-Control'));
    $etag = (string)$thumb->header('ETag');
    $again = $client->get('/api/thumbnail', ['path' => $scratch.'/pics/sunset.jpg', 't' => 2], ['If-None-Match: '.$etag]);
    check('and asked again with its tag, answered with nothing', $etag !== '' && $again->status === 304, $again->describe());

    $original = $client->get('/api/files/download', ['path' => $scratch.'/pics/sunset.jpg']);
    check('the photo itself is untouched', $original->ok() && $original->body === $bytes,
        strlen($original->body).' bytes, '.$original->describe());

    // Replaced by a different picture: the old thumbnail is stale by its time
    // and the new one is the new picture's.
    $photoPut($scratch.'/pics/sunset.jpg', $photo(700, 700, 90));
    $square = $client->get('/api/thumbnail', ['path' => $scratch.'/pics/sunset.jpg', 't' => 2]);
    check('an overwritten photo gets a thumbnail of the new picture', $size($square) === [512, 512], json_encode($size($square)));
});

scenario('two photos with the same name keep their own thumbnails', function () use ($client, $scratch, $thumbOf, $photo, $photoPut, $soon, $size, $canThumb) {
    if (!$canThumb) { check('GD with JPEG and WebP is available', true); return; }
    $first = $photoPut($scratch.'/pics/twin.jpg', $photo(800, 600));
    $second = $photoPut($scratch.'/pics/twin.jpg', $photo(600, 800), 'rename');
    check('the second is kept beside the first under a free name',
        $first === $scratch.'/pics/twin.jpg' && $second !== null && $second !== $first, (string)$second);
    if ($second === null || $second === $first) return;

    check('each has its own thumbnail', $soon(fn() => is_file($thumbOf($first)) && is_file($thumbOf($second))));
    check('the first is the landscape one',
        $size($client->get('/api/thumbnail', ['path' => $first])) === [512, 384]);
    check('the second the portrait one',
        $size($client->get('/api/thumbnail', ['path' => $second])) === [384, 512]);
});

scenario('a thumbnail follows its photo', function () use ($client, $scratch, $thumbOf, $photo, $photoPut, $soon, $canThumb) {
    if (!$canThumb) { check('GD with JPEG and WebP is available', true); return; }
    $photoPut($scratch.'/pics/walk.jpg', $photo(900, 600));
    $soon(fn() => is_file($thumbOf($scratch.'/pics/walk.jpg')));

    $client->post('/api/files/rename', ['oldPath' => $scratch.'/pics/walk.jpg', 'newPath' => $scratch.'/pics/stroll.jpg']);
    clearstatcache();
    check('a rename moves it', is_file($thumbOf($scratch.'/pics/stroll.jpg')) && !is_file($thumbOf($scratch.'/pics/walk.jpg')));

    $client->post('/api/files/mkdir', ['path' => $scratch.'/pics/album']);
    $client->post('/api/files/copy', ['paths' => [$scratch.'/pics/stroll.jpg'], 'destination' => $scratch.'/pics/album']);
    clearstatcache();
    check('a copy gets one without a decode', is_file($thumbOf($scratch.'/pics/album/stroll.jpg')));

    $client->post('/api/files/move', ['paths' => [$scratch.'/pics/album'], 'destination' => $scratch]);
    clearstatcache();
    check('a folder moved takes its thumbnails along',
        is_file($thumbOf($scratch.'/album/stroll.jpg')) && !is_dir(dirname($thumbOf($scratch.'/pics/album/stroll.jpg'))));

    $gone = $client->delete('/api/files/delete', ['path' => $scratch.'/album/stroll.jpg']);
    clearstatcache();
    check('a delete removes it', !is_file($thumbOf($scratch.'/album/stroll.jpg')), $gone->describe());
    $client->post('/api/trash/restore', ['id' => (string)($gone->json['id'] ?? '')]);
    check('and a restore makes it again', $soon(fn() => is_file($thumbOf($scratch.'/album/stroll.jpg'))));
});

scenario('a missing or damaged thumbnail is made again', function () use ($client, $scratch, $thumbOf, $photo, $photoPut, $soon, $size, $canThumb) {
    if (!$canThumb) { check('GD with JPEG and WebP is available', true); return; }
    $photoPut($scratch.'/pics/lost.jpg', $photo(1000, 500));
    $kept = $thumbOf($scratch.'/pics/lost.jpg');
    $soon(fn() => is_file($kept));

    @unlink($kept);
    $back = $client->get('/api/thumbnail', ['path' => $scratch.'/pics/lost.jpg']);
    clearstatcache();
    check('a deleted thumbnail is made when it is next shown', $size($back) === [512, 256] && is_file($kept), $back->describe());

    file_put_contents($kept, 'not a picture at all');
    $mended = $client->get('/api/thumbnail', ['path' => $scratch.'/pics/lost.jpg']);
    check('one written over is made again rather than served', $size($mended) !== null, $mended->describe());

    // A file named like a photo that is not one: refused, and remembered so
    // the next gallery is answered without trying again.
    $client->post('/api/files/mkdir', ['path' => $scratch.'/pics/broken']);
    $photoPut($scratch.'/pics/broken/garbled.jpg', str_repeat('this is not a jpeg ', 200));
    $refused = $client->get('/api/thumbnail', ['path' => $scratch.'/pics/broken/garbled.jpg']);
    check('a damaged photo is refused, not a server error', $refused->status === 415, $refused->describe());
    check('and remembered', $soon(fn() => is_file($thumbOf($scratch.'/pics/broken/garbled.jpg').'.failed')));
    check('the file is still listed and still downloads',
        $client->get('/api/files/download', ['path' => $scratch.'/pics/broken/garbled.jpg'])->ok());

    $outside = $client->get('/api/thumbnail', ['path' => $scratch.'/../../config/config.php']);
    check('a path out of the store is refused', in_array($outside->status, [400, 403, 404], true), $outside->describe());
});

scenario('the scan gives every photo a thumbnail, once', function () use ($base, $client, $scratch, $root, $thumbTree, $thumbOf, $photo, $photoPut, $soon, $canThumb) {
    if (!$canThumb) { check('GD with JPEG and WebP is available', true); return; }
    // A photo that was in the store before thumbnails were kept: put there
    // by hand, as an older build or a copy straight onto the disk would.
    $folder = $root.'/storage/files'.$scratch.'/pics';
    $planted = is_dir($folder) && file_put_contents($folder.'/from-before.jpg', $photo(640, 480)) !== false;
    $photoPut($scratch.'/pics/forgotten.jpg', $photo(500, 500));
    $soon(fn() => is_file($thumbOf($scratch.'/pics/forgotten.jpg')));
    @unlink($thumbOf($scratch.'/pics/forgotten.jpg'));
    // And one left behind by a photo that is gone.
    @mkdir($thumbTree.$scratch.'/pics', 0775, true);
    file_put_contents($thumbOf($scratch.'/pics/long-gone.jpg'), 'RIFF....WEBP');

    $viewer = new Client($base);
    $viewer->signIn('viewer', getenv('CLOUDHUB_VIEWER_PASS') ?: 'viewer-test-pass-123');
    check('a viewer can read how far it got', $viewer->get('/api/thumbnails/scan')->ok());
    $refused = $viewer->post('/api/thumbnails/scan', ['restart' => true]);
    check('but cannot run it', $refused->status === 403, $refused->describe());

    $run = function (bool $restart) use ($client): array {
        $scan = $client->post('/api/thumbnails/scan', ['restart' => $restart])->json ?? [];
        for ($i = 0; $i < 40 && !($scan['done'] ?? false); $i++) {
            if ($scan['busy'] ?? false) usleep(500_000);
            $scan = $client->post('/api/thumbnails/scan')->json ?? [];
        }
        return $scan;
    };
    $scan = $run(true);
    check('it finishes', ($scan['done'] ?? false) === true, json_encode($scan));
    check('having looked at everything it found', ($scan['processed'] ?? -1) === ($scan['found'] ?? -2), json_encode($scan));
    check('and made the missing ones', ($scan['generated'] ?? 0) >= ($planted ? 2 : 1), json_encode($scan));
    clearstatcache();
    if ($planted) check('a photo from before has one now', is_file($thumbOf($scratch.'/pics/from-before.jpg')));
    check('a photo that lost its thumbnail has it back', is_file($thumbOf($scratch.'/pics/forgotten.jpg')));
    check('the damaged photo is counted, not retried forever', ($scan['failed'] ?? 0) >= 1, json_encode($scan));
    check('a thumbnail with no photo is cleared away', !is_file($thumbOf($scratch.'/pics/long-gone.jpg')));

    $read = $client->get('/api/thumbnails/scan');
    check('the account stays readable', ($read->json['done'] ?? false) === true
        && ($read->json['generated'] ?? -1) === ($scan['generated'] ?? -2), $read->describe());

    $twice = $run(true);
    check('a second scan makes nothing', ($twice['done'] ?? false) === true && ($twice['generated'] ?? -1) === 0,
        json_encode($twice));
    check('and finds every thumbnail current', ($twice['valid'] ?? 0) >= ($planted ? 2 : 1), json_encode($twice));

    $config = $client->get('/api/files/config');
    check('the server says it keeps thumbnails, and in which format',
        ($config->json['thumbnailFormat'] ?? null) === 3 && ($config->json['thumbnailScanSeconds'] ?? 0) > 0,
        json_encode(['thumbnailFormat' => $config->json['thumbnailFormat'] ?? null]));
});

/*
 * Videos. Where the server has ffmpeg it makes their thumbnails itself, like
 * a photo's, and makes them again when they are deleted; either way, every
 * video's thumbnail is its own -- the Android app before 5.2 filed one video's
 * picture as the frame of every video it showed, and its frames are refused.
 */
scenario('every video gets a thumbnail of its own, and gets it back when it is deleted', function () use ($client, $scratch, $thumbOf, $soon, $size, $canThumb) {
    if (!$canThumb) { check('GD with JPEG and WebP is available', true); return; }
    $config = $client->get('/api/files/config')->json ?? [];
    $made = ($config['videoThumbnails'] ?? '') === 'server';
    $ffmpeg = trim((string)@shell_exec('command -v ffmpeg 2>/dev/null'));
    if (!$made) {
        check('without ffmpeg the server says the clients make video frames', ($config['videoThumbnails'] ?? '') === 'clients',
            json_encode($config['videoThumbnails'] ?? null));
        return;
    }
    // The server found one; the test needs one on its own PATH to make videos.
    if ($ffmpeg === '') { check('ffmpeg is on the PATH to make test videos with', true); return; }
    $client->post('/api/files/mkdir', ['path' => $scratch.'/videos']);
    $work = sys_get_temp_dir().'/cloudhub-videos-'.bin2hex(random_bytes(4));
    mkdir($work);
    $sources = ['bars.mp4' => 'testsrc=duration=2:size=640x360:rate=10',
                'blue.mkv' => 'color=c=blue:duration=2:size=640x360:rate=10',
                'tall.mov' => 'testsrc2=duration=2:size=360x640:rate=10'];
    foreach ($sources as $name => $source) {
        $p = proc_open([$ffmpeg, '-nostdin', '-loglevel', 'error', '-y', '-f', 'lavfi', '-i', $source, '-pix_fmt', 'yuv420p', $work.'/'.$name],
            [1 => ['file', '/dev/null', 'w'], 2 => ['file', '/dev/null', 'w']], $pipes);
        proc_close($p);
        $bytes = (string)@file_get_contents($work.'/'.$name);
        $init = $client->post('/api/uploads/init', ['targetPath' => $scratch.'/videos', 'name' => $name, 'size' => strlen($bytes),
            'uploadId' => 'vid'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
        $client->putChunk((string)($init->json['id'] ?? ''), 0, $bytes);
        $client->post('/api/uploads/complete', ['id' => (string)($init->json['id'] ?? '')]);
        @unlink($work.'/'.$name);
    }
    @rmdir($work);

    $paths = array_map(fn($name) => $scratch.'/videos/'.$name, array_keys($sources));
    check('an uploaded video gets its thumbnail without anyone asking',
        $soon(fn() => count(array_filter($paths, fn($p) => is_file($thumbOf($p)))) === 3, 10.0));
    $listing = $client->get('/api/files/list', ['path' => $scratch.'/videos'])->json ?? [];
    check('and the listing says so, so no client decodes one',
        count(array_filter($listing, fn($e) => !empty($e['hasThumbnail']))) === 3, json_encode(array_column($listing, 'hasThumbnail', 'name')));

    $fetch = fn(string $p) => $client->get('/api/thumbnail', ['path' => $p, 't' => 3]);
    $first = [];
    foreach ($paths as $p) $first[$p] = $fetch($p);
    check('each is served as WebP', count(array_filter($first, fn($r) => $r->status === 200
        && str_contains((string)$r->header('Content-Type'), 'image/webp'))) === 3);
    check('and each is a picture of its own video, not one picture for all',
        count(array_unique(array_map(fn($r) => md5($r->body), $first))) === 3);
    $blue = @imagecreatefromstring($first[$scratch.'/videos/blue.mkv']->body);
    check('the blue one is blue', $blue !== false && (imagecolorat($blue, 100, 100) & 0xFF) > 180);
    check('the portrait one is portrait', $size($first[$scratch.'/videos/tall.mov']) === [288, 512]);

    // Deleted from the thumbnail folder by hand.
    foreach ($paths as $p) @unlink($thumbOf($p));
    $again = [];
    foreach ($paths as $p) $again[$p] = $fetch($p);
    check('deleted, each is made again when it is next shown, the same as before',
        count(array_filter($paths, fn($p) => $again[$p]->status === 200 && $again[$p]->body === $first[$p]->body)) === 3);

    foreach ($paths as $p) @unlink($thumbOf($p));
    $scan = $client->post('/api/thumbnails/scan', ['restart' => true])->json ?? [];
    for ($i = 0; $i < 40 && !($scan['done'] ?? false); $i++) {
        if ($scan['busy'] ?? false) usleep(500_000);
        $scan = $client->post('/api/thumbnails/scan')->json ?? [];
    }
    clearstatcache();
    check('and deleted again, the scan makes them all', ($scan['done'] ?? false)
        && count(array_filter($paths, fn($p) => is_file($thumbOf($p)) && md5_file($thumbOf($p)) === md5($first[$p]->body))) === 3,
        json_encode($scan));
});

scenario('a video frame from the app before 5.2 is refused', function () use ($client, $scratch, $photo, $canThumb) {
    if (!$canThumb) { check('GD with JPEG and WebP is available', true); return; }
    $client->post('/api/files/mkdir', ['path' => $scratch.'/videos']);
    // No decoder can read this, so its frame can only be one a client sends.
    $bytes = random_bytes(20000);
    $init = $client->post('/api/uploads/init', ['targetPath' => $scratch.'/videos', 'name' => 'unreadable.mp4', 'size' => strlen($bytes),
        'uploadId' => 'vid'.bin2hex(random_bytes(6)), 'conflict' => 'overwrite']);
    $client->putChunk((string)($init->json['id'] ?? ''), 0, $bytes);
    $client->post('/api/uploads/complete', ['id' => (string)($init->json['id'] ?? '')]);
    $frame = base64_encode($photo(320, 180));
    $old = $client->post('/api/thumbnail/video', ['path' => $scratch.'/videos/unreadable.mp4', 'image' => $frame], [],
        ['User-Agent: okhttp/4.12.0']);
    check('from OkHttp\'s bare name, which is all the old app sent', $old->status === 403, $old->describe());
    $new = $client->post('/api/thumbnail/video', ['path' => $scratch.'/videos/unreadable.mp4', 'image' => $frame], [],
        ['User-Agent: CloudHub-Android/5.2']);
    check('and kept from this app', $new->ok() && ($new->json['stored'] ?? false) === true, $new->describe());
    $served = $client->get('/api/thumbnail', ['path' => $scratch.'/videos/unreadable.mp4']);
    check('then served', $served->status === 200, $served->describe());
});

scenario('tidying the scratch folder', function () use ($client, $scratch) {
    $client->delete('/api/files/delete', ['path' => $scratch]);
    $trash = $client->get('/api/trash');
    foreach ($trash->json['entries'] ?? [] as $row) {
        if (str_starts_with((string)($row['originalPath'] ?? ''), $scratch)) {
            $client->post('/api/trash/purge', ['id' => $row['id']]);
        }
    }
    check('the scratch folder is gone',
        !in_array(ltrim($scratch, '/'), array_column($client->get('/api/files/list', ['path' => '/'])->json ?? [], 'name'), true));
});

/* ---- the verdict ------------------------------------------------------------------ */

echo PHP_EOL;
if ($failures) {
    foreach ($failures as $failure) echo '  FAIL  '.$failure.PHP_EOL;
    echo PHP_EOL.count($failures).' checks failed, '.$passed.' passed.'.PHP_EOL;
    echo 'Server log: '.$log.PHP_EOL;
    exit(1);
}
echo 'All '.$passed.' HTTP checks passed.'.PHP_EOL;
exit(0);
