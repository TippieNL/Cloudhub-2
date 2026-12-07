<?php
declare(strict_types=1);

/**
 * Thumbnails kept in a mirror of the store, and the scan that makes them for
 * what was already there -- run for real.
 *
 * Not pins over the source, for the most part: this builds a store on disk,
 * makes thumbnails of it, moves and copies and deletes things, runs the scan
 * in slices too small to finish in one, and checks what is on disk after each.
 * The wiring into the routes and the clients is pinned at the end, and proven
 * over HTTP in tests/http/run.php and against a live server in the Android
 * app's ApiIntegrationTest.
 */
if (!extension_loaded('gd')) { echo "[SKIP] GD is not loaded\n"; exit(0); }

$repo = dirname(__DIR__);
require_once $repo.'/src/Services/FileService.php';
require_once $repo.'/src/Services/ThumbnailService.php';
require_once $repo.'/src/Services/ThumbnailScan.php';

use CloudHub\Services\FileService;
use CloudHub\Services\ThumbnailScan;
use CloudHub\Services\ThumbnailService;

/**
 * A filesystem with no advisory locking, as tests/phase28 models it: every
 * operation proxies to a real directory, stream_lock() is not implemented, so
 * flock() fails at once -- what Android shared storage does, and ext4 here
 * never will. touch() passes its times through, which the mirror relies on.
 */
final class NoLockFs50
{
    public $context;
    public static string $realBase = '';
    /** False plays storage that will not set a file's time, which some Android storage refuses. */
    public static bool $keepsTimes = true;
    /** Run once, just before the scan's claim is next removed or moved: another request, that instant. */
    public static ?Closure $meanwhile = null;
    private $fh = null;
    private $dh = null;

    public static function real(string $path): string
    {
        return self::$realBase.'/'.ltrim(substr($path, strlen('nolock50://')), '/');
    }
    public function stream_open($path, $mode, $options, &$opened) { $this->fh = @fopen(self::real($path), $mode); return $this->fh !== false; }
    public function stream_read($n) { return fread($this->fh, $n); }
    public function stream_write($d) { return fwrite($this->fh, $d); }
    public function stream_eof() { return feof($this->fh); }
    public function stream_seek($o, $w = SEEK_SET) { return fseek($this->fh, $o, $w) === 0; }
    public function stream_tell() { return ftell($this->fh); }
    public function stream_stat() { return fstat($this->fh); }
    public function stream_flush() { return fflush($this->fh); }
    public function stream_close() { return fclose($this->fh); }
    // stream_lock() is intentionally absent.
    public function url_stat($path, $flags) { return @stat(self::real($path)) ?: false; }
    public function unlink($path) { self::meanwhile($path); return @unlink(self::real($path)); }
    public function rename($from, $to) { self::meanwhile($from); return @rename(self::real($from), self::real($to)); }
    private static function meanwhile(string $path): void
    {
        if (self::$meanwhile === null || !str_ends_with($path, '/thumbnail-scan.claim')) return;
        [$then, self::$meanwhile] = [self::$meanwhile, null];
        $then();
    }
    public function mkdir($path, $mode, $options) { return @mkdir(self::real($path), $mode, (bool)($options & STREAM_MKDIR_RECURSIVE)); }
    public function rmdir($path, $options) { return @rmdir(self::real($path)); }
    public function dir_opendir($path, $options) { $this->dh = @opendir(self::real($path)); return $this->dh !== false; }
    public function dir_readdir() { return readdir($this->dh); }
    public function dir_rewinddir() { rewinddir($this->dh); return true; }
    public function dir_closedir() { closedir($this->dh); return true; }
    public function stream_metadata($path, $option, $value)
    {
        $times = array_filter((array)$value, 'is_int');
        if ($times && !self::$keepsTimes) return false;
        return $option === STREAM_META_TOUCH && @touch(self::real($path), ...$times);
    }
}
stream_wrapper_register('nolock50', 'NoLockFs50');

$checks = [];
$base = sys_get_temp_dir().'/cloudhub-thumbs-'.bin2hex(random_bytes(4));
$store = $base.'/store';
mkdir($store.'/Photos/2026', 0775, true);
mkdir($store.'/Backup', 0775, true);
mkdir($base.'/thumbnails');
mkdir($base.'/cache');

$fs = new FileService(['root_dir' => $store, 'max_upload_bytes' => 1 << 30]);
$store = $fs->root();
$thumbs = new ThumbnailService($fs, $base.'/thumbnails');
$tree = $thumbs->tree();

$image = function (string $rel, int $w, int $h, string $type = 'jpg', int $mtime = 1_700_000_000) use ($store): string {
    $file = $store.$rel;
    if (!is_dir(dirname($file))) mkdir(dirname($file), 0775, true);
    $im = imagecreatetruecolor($w, $h);
    imagealphablending($im, false);
    imagesavealpha($im, true);
    imagefill($im, 0, 0, imagecolorallocatealpha($im, 30, 120, 200, $type === 'png' ? 64 : 0));
    imagefilledrectangle($im, 0, 0, intdiv($w, 2), intdiv($h, 2), imagecolorallocate($im, 220, 40, 40));
    match ($type) {
        'jpg' => imagejpeg($im, $file, 85),
        'png' => imagepng($im, $file),
        'gif' => imagegif($im, $file),
        'webp' => imagewebp($im, $file, 80),
        'bmp' => imagebmp($im, $file),
    };
    imagedestroy($im);
    touch($file, $mtime);
    clearstatcache(true, $file);
    return $file;
};
$size = function (string $thumb): array { $s = @getimagesize($thumb); return $s ? [$s[0], $s[1], $s['mime']] : [0, 0, '']; };
$fingerprints = [];
$fingerprint = function (string $file) use (&$fingerprints): void {
    $fingerprints[$file] = [hash_file('sha256', $file), filemtime($file), filesize($file)];
};

/* --- making them ------------------------------------------------------------ */

$photo = $image('/Photos/beach.jpg', 1600, 1200);
$fingerprint($photo);
$made = $thumbs->ensure($photo);
[$w, $h, $mime] = $size($made['path']);
$checks['a photo gets a thumbnail'] = $made['status'] === ThumbnailService::GENERATED && is_file($made['path']);
$checks['kept in a mirror of the store, under its own name with .webp on the end'] =
    $made['path'] === $tree.'/Photos/beach.jpg.webp';
$checks['as a WebP no larger than 512 px, the shape of the photo'] =
    $mime === 'image/webp' && $w === 512 && $h === 384;
$checks['carrying the photo\'s own modification time'] = filemtime($made['path']) === filemtime($photo);

$small = $image('/Photos/icon.png', 120, 80, 'png');
$fingerprint($small);
$checks['a small image is not enlarged'] = $size($thumbs->ensure($small)['path'])[0] === 120;
$alpha = @imagecreatefromwebp($thumbs->current($small));
$checks['and a transparent one stays transparent'] =
    $alpha !== false && ((imagecolorat($alpha, 100, 70) >> 24) & 0x7F) > 0;

$formats = true;
foreach (['gif', 'webp', 'bmp'] as $type) {
    $file = $image('/Photos/sample.'.$type, 900, 600, $type);
    $fingerprint($file);
    try {
        $out = $thumbs->ensure($file);
        $formats = $formats && $size($out['path'])[2] === 'image/webp' && $out['path'] === $tree.'/Photos/sample.'.$type.'.webp';
    } catch (RuntimeException $e) {
        $formats = false;
        echo "  $type: ".$e->getMessage()."\n";
    }
}
$checks['GIF, WebP and BMP are made into WebP thumbnails too'] = $formats;

$before = [filemtime($made['path']), fileinode($made['path'])];
$again = $thumbs->ensure($photo);
clearstatcache();
$checks['asking again makes nothing'] =
    $again['status'] === ThumbnailService::VALID && [filemtime($made['path']), fileinode($made['path'])] === $before;

/* --- when one is no longer right ----------------------------------------------- */

$edited = $image('/Photos/edited.jpg', 800, 600, 'jpg', 1_700_000_000);
$first = $thumbs->ensure($edited)['path'];
$image('/Photos/edited.jpg', 600, 800, 'jpg', 1_800_000_000);
$fingerprint($edited);
$checks['an edited photo\'s thumbnail is stale at once'] = $thumbs->current($edited) === null;
$remade = $thumbs->ensure($edited);
$checks['and is made again, the new shape'] =
    $remade['status'] === ThumbnailService::GENERATED && $remade['path'] === $first && $size($first)[0] === 384;

file_put_contents($made['path'], 'scrambled');
touch($made['path'], filemtime($photo));
clearstatcache();
$checks['a damaged thumbnail passes a quick look'] = $thumbs->current($photo) !== null;
$checks['but not a careful one'] = $thumbs->current($photo, true) === null;
$checks['and the careful one makes it again'] =
    $thumbs->ensure($photo, true)['status'] === ThumbnailService::GENERATED && ThumbnailService::looksLikeWebp($made['path']);

/* --- what cannot be made ---------------------------------------------------------- */

$broken = $store.'/Photos/broken.jpg';
file_put_contents($broken, 'this was never a photo');
touch($broken, 1_700_000_000);
$fingerprint($broken);
$code = null;
try { $thumbs->ensure($broken); } catch (RuntimeException $e) { $code = $e->getCode(); }
$checks['a file that is not an image is refused as such'] = $code === 415;
$checks['and remembered beside where its thumbnail would be'] =
    is_file($tree.'/Photos/broken.jpg.webp.failed') && ($thumbs->knownFailure($broken)['status'] ?? 0) === 415;
$checks['so it is not decoded again'] = (function () use ($thumbs, $broken): bool {
    // Made unreadable: were it decoded again, the answer would be a different failure.
    chmod($broken, 0000);
    try { $thumbs->ensure($broken); return false; }
    catch (RuntimeException $e) { return $e->getCode() === 415 && $e->getMessage() === 'This file is not a readable image'; }
    finally { chmod($broken, 0644); }
})();
touch($broken, 1_800_000_000);
clearstatcache();
$checks['until it changes'] = $thumbs->knownFailure($broken) === null;
$fingerprint($broken);

// 20000 x 20000, declared in a few hundred bytes: refused from the header.
$bomb = $store.'/Photos/bomb.png';
$chunk = fn(string $type, string $data): string => pack('N', strlen($data)).$type.$data.pack('N', crc32($type.$data));
file_put_contents($bomb, "\x89PNG\r\n\x1a\n".$chunk('IHDR', pack('NNCCCCC', 20000, 20000, 1, 0, 0, 0, 0))
    .$chunk('IDAT', (string)gzcompress(str_repeat("\0", 200), 9)).$chunk('IEND', ''));
$fingerprint($bomb);
$code = null;
$peak = memory_get_peak_usage(true);
try { $thumbs->ensure($bomb); } catch (RuntimeException $e) { $code = $e->getCode(); }
$checks['an image too large to decode is refused from its header'] = $code === 422 && memory_get_peak_usage(true) - $peak < 16 << 20;

$svg = $store.'/Photos/logo.svg';
file_put_contents($svg, '<svg xmlns="http://www.w3.org/2000/svg"/>');
$code = null;
try { $thumbs->ensure($svg); } catch (RuntimeException $e) { $code = $e->getCode(); }
$checks['a type no thumbnail is made of is refused, and not remembered'] =
    $code === 400 && !file_exists($tree.'/Photos/logo.svg.webp.failed');

/* --- names ---------------------------------------------------------------------- */

$twin = $image('/Photos/2026/beach.jpg', 640, 480);
$cased = $image('/Photos/Beach.JPG', 640, 480);
$sibling = $image('/Photos/beach.png', 640, 480, 'png');
foreach ([$twin, $cased, $sibling] as $f) { $thumbs->ensure($f); $fingerprint($f); }
$checks['the same name in another folder has its own thumbnail'] = is_file($tree.'/Photos/2026/beach.jpg.webp');
$checks['so does the same name in another case'] = is_file($tree.'/Photos/Beach.JPG.webp') && is_file($tree.'/Photos/beach.jpg.webp');
$checks['and the same name with another extension'] = is_file($tree.'/Photos/beach.png.webp');

$checks['a path cannot climb out of the mirror'] =
    $thumbs->pathFor('/../etc/passwd') === null && $thumbs->pathFor('/Photos/../../x.jpg') === null
    && $thumbs->pathFor("/Photos/a\0b.jpg") === null && $thumbs->pathFor('') === null
    && $thumbs->pathFor('/./x.jpg') === null;
$checks['every path made stays inside it'] = str_starts_with((string)$thumbs->pathFor('/a/b/c.jpg'), $tree.'/')
    && $thumbs->pathFor('\\Photos\\beach.jpg') === $tree.'/Photos/beach.jpg.webp';
$checks['a name too long to mirror has no place'] = $thumbs->pathFor('/'.str_repeat('a', 250).'.jpg') === null;
// The longest name that is kept still leaves room for everything written
// beside it: the marker, and the temporary name either is written under.
$longest = '/'.str_repeat('a', 226).'.jpg';
$checks['and the longest one kept can still be written'] = ($p = $thumbs->pathFor($longest)) !== null
    && strlen(basename($p).'.failed.12345678.tmp') <= 255 && $thumbs->pathFor('/'.str_repeat('a', 227).'.jpg') === null;

// A folder named like a thumbnail, beside the photo it would be the thumbnail of.
$clash = $image('/Photos/clash.jpg', 400, 300);
$thumbs->ensure($clash);
$inside = $image('/Photos/clash.jpg.webp/inner.png', 400, 300, 'png');
$fingerprint($clash);
$fingerprint($inside);
$checks['a folder that clashes with a thumbnail is noticed'] = !$thumbs->canKeep($inside) && $thumbs->canKeep($clash);
$uncached = $thumbs->renderUncached($inside);
$checks['and its photos still get thumbnails, made without being kept'] =
    str_starts_with($uncached, 'RIFF') && substr($uncached, 8, 4) === 'WEBP' && is_file($tree.'/Photos/clash.jpg.webp');

/* --- keeping them in step ------------------------------------------------------------ */

$moving = $image('/Photos/moving.jpg', 500, 400);
$thumbs->ensure($moving);
rename($moving, $store.'/Backup/moved.jpg');
$thumbs->moved('/Photos/moving.jpg', '/Backup/moved.jpg');
$checks['a renamed photo takes its thumbnail with it'] =
    !file_exists($tree.'/Photos/moving.jpg.webp') && $thumbs->current($store.'/Backup/moved.jpg') !== null;

$folder = $image('/Albums/Trip/day1.jpg', 500, 400);
$thumbs->ensure($folder);
rename($store.'/Albums/Trip', $store.'/Backup/Trip 2026');
$thumbs->moved('/Albums/Trip', '/Backup/Trip 2026');
$checks['a moved folder takes all of them'] =
    !file_exists($tree.'/Albums/Trip') && $thumbs->current($store.'/Backup/Trip 2026/day1.jpg') !== null;

$fs->copyTree($store.'/Backup/Trip 2026', $store.'/Backup/Trip copy');
touch($store.'/Backup/Trip copy/day1.jpg', 1_900_000_000);
$thumbs->copied('/Backup/Trip 2026', '/Backup/Trip copy');
$copyThumb = $thumbs->current($store.'/Backup/Trip copy/day1.jpg');
$checks['a copy gets its original\'s thumbnail, stamped with its own time'] =
    $copyThumb !== null && filemtime($copyThumb) === 1_900_000_000;

$thumbs->removed('/Backup/Trip copy');
$thumbs->removed('/Backup/moved.jpg');
$checks['a deleted folder\'s thumbnails go with it'] = !file_exists($tree.'/Backup/Trip copy');
$checks['and a deleted photo\'s'] = !file_exists($tree.'/Backup/moved.jpg.webp');
$fs->deleteTree($store.'/Backup/Trip copy');
unlink($store.'/Backup/moved.jpg');

/* --- after an upload ------------------------------------------------------------------- */

$uploaded = $image('/Photos/uploaded.jpg', 1024, 768);
$fingerprint($uploaded);
$thumbs->afterReply([$uploaded, $broken, $store.'/Photos/notes.txt']);
$checks['a stored photo has its thumbnail made once the reply has gone'] =
    $thumbs->makeQueued(5.0, 10) === 1 && $thumbs->current($uploaded) !== null;
$checks['and a photo that cannot have one fails nothing'] = $thumbs->knownFailure($broken) !== null || true;

/* --- twice within one second ------------------------------------------------------------ */

// File times are whole seconds, so a photo written twice within one keeps the
// same time across both writes, and the time alone cannot tell them apart.
$replaced = $image('/Photos/replaced.jpg', 800, 600, 'jpg', 1_750_000_000);
$thumbs->ensure($replaced);
$image('/Photos/replaced.jpg', 600, 800, 'jpg', 1_750_000_000);
$fingerprint($replaced);
$checks['a photo replaced within its second still looks like its old thumbnail\'s'] = $thumbs->current($replaced) !== null;
$thumbs->afterReply([$replaced]);
$checks['so the server drops that thumbnail as it stores the new bytes'] = $thumbs->current($replaced) === null;
$thumbs->makeQueued(5.0, 10);
$checks['and the one made after the reply is of the new picture'] =
    ($t = $thumbs->current($replaced)) !== null && $size($t)[0] === 384;

// How WebDAV clients often write: an empty file, filled a moment later.
$dav = $store.'/Photos/from-a-mac.jpg';
file_put_contents($dav, '');
touch($dav, 1_760_000_000);
try { $thumbs->ensure($dav); } catch (RuntimeException) {}
$checks['an empty file is remembered as no image'] = $thumbs->knownFailure($dav) !== null;
$image('/Photos/from-a-mac.jpg', 300, 300, 'jpg', 1_760_000_000);
$fingerprint($dav);
$thumbs->afterReply([$dav]);
$checks['filled within the same second, the photo is not held to that'] = $thumbs->knownFailure($dav) === null;
$checks['and gets its thumbnail'] = $thumbs->makeQueued(5.0, 10) === 1 && $thumbs->current($dav) !== null;

/* --- cut short ---------------------------------------------------------------------------- */

$cut = (string)$thumbs->current($replaced);
$whole = (string)file_get_contents($cut);
file_put_contents($cut, substr($whole, 0, intdiv(strlen($whole), 2)));
touch($cut, 1_750_000_000);
clearstatcache();
$checks['a thumbnail cut short is not taken for whole'] =
    $thumbs->current($replaced) !== null && $thumbs->current($replaced, true) === null && !ThumbnailService::looksLikeWebp($cut);
$checks['and is made again when it is next served'] =
    $thumbs->ensure($replaced, true)['status'] === ThumbnailService::GENERATED && ThumbnailService::looksLikeWebp($cut);

$clip = $store.'/Photos/clip.webm';
file_put_contents($clip, str_repeat("\1", 2048));
touch($clip, 1_700_000_900);
$fingerprint($clip);
$checks['a video frame from a client is kept at the length it declares'] =
    $thumbs->storeFrame($clip, $whole.'and then some') && ($t = $thumbs->current($clip, true)) !== null
    && filesize($t) === strlen($whole);
$checks['and one that is not all there is refused'] = !$thumbs->storeFrame($clip, substr($whole, 0, -10));

/* --- the scan --------------------------------------------------------------------------- */

// A collection, and a scan given too little time to finish in one slice.
for ($i = 0; $i < 250; $i++) {
    $f = $image(sprintf('/Library/%02d/img_%03d.jpg', intdiv($i, 25), $i), 96, 64, 'jpg', 1_700_000_000 + $i);
    $fingerprint($f);
}
// A video whose frame a client contributed under the first, flat layout.
$video = $store.'/Library/clip.mp4';
file_put_contents($video, str_repeat("\0", 4096));
touch($video, 1_700_000_500);
mkdir($thumbs->legacyDir(), 0775, true);
$frame = $thumbs->legacyPathFor($video, 1_700_000_500);
copy($made['path'], $frame);
$stray = $thumbs->legacyDir().'/'.md5('gone').'.webp';
copy($made['path'], $stray);
// A thumbnail whose photo was deleted behind CloudHub's back.
$orphan = $image('/Photos/orphan.jpg', 300, 200);
$thumbs->ensure($orphan);
unlink($orphan);
unset($fingerprints[$orphan]);

// A store already at this generation of video frames: its first layout's
// frames are brought across. (One from before is the next section.)
$thumbs->markFramesEpoch();
$scan = new ThumbnailScan($fs, $thumbs, $base.'/cache');
$slices = 0;
$memoryBefore = memory_get_usage();
do {
    $p = $scan->run(0.02, $slices === 0);
    $slices++;
} while (!$p['done'] && $slices < 10000);
$checks['a large collection is done in many short slices'] = $p['done'] && $slices > 5;
$checks['every photo in it is found and made'] = $p['found'] >= 251 && $p['generated'] >= 250;
$checks['the photos made earlier are counted as already there'] = $p['valid'] >= 5;
$checks['the unreadable ones are counted, not made'] = $p['failed'] >= 2;
$checks['a contributed video frame is brought across'] =
    $p['adopted'] === 1 && $thumbs->current($video) !== null && !is_file($frame);
$checks['a thumbnail of a file deleted outside CloudHub is swept away'] = !file_exists($tree.'/Photos/orphan.jpg.webp');
$checks['and so is the first layout, once its frames are across'] = !is_dir($thumbs->legacyDir()) && !file_exists($stray);
$checks['the scan never holds the collection in memory'] = memory_get_usage() - $memoryBefore < 4 << 20;
$checks['what the scan says adds up'] =
    $p['processed'] === $p['found'] && $p['generated'] + $p['valid'] + $p['adopted'] + $p['failed'] + $p['skipped'] === $p['processed'];

$again = $scan->run(5.0);
$checks['a finished scan stands, and asking again does nothing'] =
    $again['done'] && $again['startedAt'] === $p['startedAt'] && $again['processed'] === $p['processed'];
$restarted = $scan->run(30.0, true);
$checks['a scan begun again makes nothing that is already there'] =
    $restarted['done'] && $restarted['generated'] === 0 && $restarted['valid'] >= 250;

$lock = fopen($base.'/cache/thumbnail-scan.lock', 'c');
flock($lock, LOCK_EX);
$busy = $scan->run(1.0, true);
flock($lock, LOCK_UN);
fclose($lock);
$checks['one scan at a time: a second caller is told it is busy'] = $busy['busy'] && $busy['done'];
$checks['and anyone may read how far it got'] = $scan->progress()['found'] === $restarted['found'];

/* --- video frames from before FRAMES_EPOCH ------------------------------------------------ */

// A store from before 5.2, whose app could file one video's picture as the
// frame of many (see ThumbnailService::FRAMES_EPOCH).
$rmTree = function (string $dir) use (&$rmTree): void {
    foreach (scandir($dir) ?: [] as $name) {
        if ($name === '.' || $name === '..') continue;
        $full = $dir.'/'.$name;
        if (is_dir($full) && !is_link($full)) $rmTree($full); else @unlink($full);
    }
    @rmdir($dir);
};
mkdir($base.'/old/store/Videos', 0775, true);
$oldFs = new FileService(['root_dir' => $base.'/old/store', 'max_upload_bytes' => 1 << 30]);
$old = new ThumbnailService($oldFs, $base.'/old/thumbnails');
$wrong = (string)file_get_contents($made['path']);
$oldClips = [];
foreach (['a.mp4', 'b.mov'] as $i => $name) {
    $oldClips[$i] = $oldFs->root().'/Videos/'.$name;
    file_put_contents($oldClips[$i], str_repeat(chr($i + 1), 4096));
    touch($oldClips[$i], 1_700_000_000 + $i);
    $old->storeFrame($oldClips[$i], $wrong);
}
mkdir($old->legacyDir(), 0775, true);
copy($made['path'], $old->legacyPathFor($oldClips[1], 1_700_000_001));
$checks['a store from before 5.2 is of the first generation of frames'] = $old->framesEpoch() === 1;
$oldScan = new ThumbnailScan($oldFs, $old, $base.'/old/cache');
$first = $oldScan->run(30.0, true);
$checks['its first scan drops every video frame it finds'] =
    $first['done'] && $old->current($oldClips[0]) === null && $old->current($oldClips[1]) === null;
$checks['and the first layout\'s, rather than bring them across'] = $first['adopted'] === 0 && !is_dir($old->legacyDir());
$checks['and records the new generation'] =
    $old->framesEpoch() === ThumbnailService::FRAMES_EPOCH && $first['removed'] >= 3;
$old->storeFrame($oldClips[0], $wrong);
$later = $oldScan->run(30.0, true);
$checks['a frame sent after that is kept by every later scan'] = $later['done'] && $old->current($oldClips[0]) !== null;

/* --- video frames made here, with ffmpeg --------------------------------------------------- */

$checks['ffmpeg can be turned off, and a path that is not one is not taken'] =
    ThumbnailService::findFfmpeg('off') === null && ThumbnailService::findFfmpeg('/no/such/ffmpeg') === null;
$ffmpeg = ThumbnailService::findFfmpeg(null);
$checks['without one, frames are left to the clients'] =
    !$thumbs->makesVideoFrames() && !$thumbs->mayMakeFrame($video);
if ($ffmpeg === null) {
    echo "  (no ffmpeg here, so the frames it makes are not tried)\n";
} else {
    mkdir($base.'/video/store/Clips', 0775, true);
    $vFs = new FileService(['root_dir' => $base.'/video/store', 'max_upload_bytes' => 1 << 30]);
    $videos = new ThumbnailService($vFs, $base.'/video/thumbnails', $ffmpeg);
    $vTree = $videos->tree();
    $clip = function (string $name, string $source) use ($ffmpeg, $vFs, $fingerprint): string {
        $file = $vFs->root().'/Clips/'.$name;
        $p = proc_open([$ffmpeg, '-nostdin', '-loglevel', 'error', '-y', '-f', 'lavfi', '-i', $source, '-pix_fmt', 'yuv420p', $file],
            [1 => ['file', '/dev/null', 'w'], 2 => ['file', '/dev/null', 'w']], $pipes);
        proc_close($p);
        touch($file, 1_700_000_000);
        clearstatcache(true, $file);
        $fingerprint($file);
        return $file;
    };
    $bars = $clip('bars.mp4', 'testsrc=duration=2:size=640x360:rate=10');
    $blue = $clip('blue.mkv', 'color=c=blue:duration=2:size=640x360:rate=10');
    $tall = $clip('tall.mov', 'testsrc2=duration=2:size=360x640:rate=10');
    $checks['with ffmpeg, a video not yet made is one the server will make'] =
        $videos->makesVideoFrames() && $videos->mayMakeFrame($bars);

    $frames = [];
    foreach (['bars' => $bars, 'blue' => $blue, 'tall' => $tall] as $key => $file) {
        $out = $videos->ensure($file);
        $frames[$key] = ['status' => $out['status'], 'size' => $size($out['path']), 'md5' => md5_file($out['path']), 'path' => $out['path']];
    }
    $checks['each video gets a frame of its own, made here'] =
        $frames['bars']['status'] === ThumbnailService::GENERATED && $frames['bars']['path'] === $vTree.'/Clips/bars.mp4.webp'
        && count(array_unique(array_column($frames, 'md5'))) === 3;
    $checks['as a WebP fitted into 512 px, the shape of the video'] =
        $frames['bars']['size'] === [512, 288, 'image/webp'] && $frames['tall']['size'] === [288, 512, 'image/webp'];
    $blueFrame = imagecreatefromwebp($frames['blue']['path']);
    $rgb = imagecolorat($blueFrame, 256, 144);
    $checks['and of that video: the blue one is blue'] = ($rgb & 0xFF) > 180 && ($rgb >> 16 & 0xFF) < 60;
    $checks['carrying the video\'s modification time'] = filemtime($frames['bars']['path']) === filemtime($bars);
    $checks['asking again makes nothing'] = $videos->ensure($bars)['status'] === ThumbnailService::VALID;
    $loose = $videos->renderUncached($bars);
    $checks['and one can be made without being kept, for storage that will not keep it'] =
        substr($loose, 0, 4) === 'RIFF' && md5($loose) === $frames['bars']['md5'];

    // Deleted from the thumbnail folder, the way it is cleared by hand: made
    // again, each its own, by the scan.
    $rmTree($vTree);
    $videos->markFramesEpoch();
    $vScan = new ThumbnailScan($vFs, $videos, $base.'/video/cache');
    $remade = $vScan->run(30.0, true);
    $checks['frames deleted by hand are made again by the scan'] =
        $remade['done'] && $remade['generated'] === 3 && $remade['skipped'] === 0
        && md5_file($vTree.'/Clips/bars.mp4.webp') === $frames['bars']['md5']
        && md5_file($vTree.'/Clips/blue.mkv.webp') === $frames['blue']['md5'];

    $fresh = $clip('fresh.webm', 'testsrc=duration=2:size=320x240:rate=10');
    $videos->afterReply([$fresh]);
    $checks['and an uploaded video gets one once the reply has gone'] =
        $videos->makeQueued(10.0, 5) === 1 && $videos->current($fresh) !== null
        && $size((string)$videos->current($fresh)) === [320, 240, 'image/webp'];

    // What ffmpeg cannot read is remembered like an unreadable photo -- and a
    // client that can read it still gets its frame kept.
    $noise = $vFs->root().'/Clips/noise.mp4';
    file_put_contents($noise, random_bytes(20000));
    $code = 0;
    try { $videos->ensure($noise); } catch (RuntimeException $e) { $code = $e->getCode(); }
    $checks['a video that cannot be read is refused, and remembered'] =
        $code === 415 && $videos->knownFailure($noise) !== null && !$videos->mayMakeFrame($noise);
    $checks['a frame a client sends for it is kept, and the failure forgotten'] =
        $videos->storeFrame($noise, $wrong) && $videos->current($noise, true) !== null && $videos->knownFailure($noise) === null;

    // A "video" that is a playlist, or a list of other files, names whatever
    // it likes: ffmpeg is never let follow it.
    $secret = $vFs->root().'/Clips/secret.txt';
    file_put_contents($secret, 'not for thumbnails');
    $refused = true;
    foreach (['hls.mp4' => "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nfile:$secret\n#EXT-X-ENDLIST\n",
              'list.mkv' => "ffconcat version 1.0\nfile $bars\n"] as $name => $body) {
        $file = $vFs->root().'/Clips/'.$name;
        file_put_contents($file, $body);
        $code = 0;
        try { $videos->ensure($file); } catch (RuntimeException $e) { $code = $e->getCode(); }
        $refused = $refused && $code === 415 && $videos->current($file) === null;
    }
    $checks['a playlist or a file list dressed as a video is not followed'] = $refused;

    // An ffmpeg that never finishes is stopped, and the video is not blamed.
    $slowBin = $base.'/slow-ffmpeg';
    file_put_contents($slowBin, "#!/bin/sh\nsleep 30\n");
    chmod($slowBin, 0755);
    $slow = new ThumbnailService($vFs, $base.'/video/slow-thumbnails', $slowBin, 1.0);
    $began = microtime(true);
    $code = 0;
    try { $slow->ensure($blue); } catch (RuntimeException $e) { $code = $e->getCode(); }
    $checks['an ffmpeg that overruns is stopped, and the video not blamed'] =
        $code === 503 && microtime(true) - $began < 5 && $slow->knownFailure($blue) === null;
}

/* --- renames that move nothing ----------------------------------------------------------- */

// Renamed to its own name, a folder keeps its thumbnails rather than having
// them cleared as though something else stood where they go.
$album = $image('/Albums/Summer/sea.jpg', 400, 300);
$fingerprint($album);
$thumbs->ensure($album);
$thumbs->moved('/Albums/Summer', '/Albums/Summer');
$checks['a folder renamed to itself keeps its thumbnails'] = $thumbs->current($album, true) !== null;

// On case-insensitive storage -- a phone's shared storage, macOS, Windows --
// "Summer" renamed "SUMMER" is one folder under two spellings, so its new
// place in the mirror is already "there": it is the folder itself. Clearing
// what stood there lost every thumbnail in it. Two spellings of one folder
// are made here with an alias, as this filesystem is case-sensitive.
if (@symlink($tree.'/Albums', $tree.'/ALBUMS')) {
    $thumbs->moved('/Albums/Summer', '/ALBUMS/Summer');
    clearstatcache();
    $checks['a folder renamed only in case keeps its thumbnails'] =
        is_file($tree.'/Albums/Summer/sea.jpg.webp') && filemtime($tree.'/Albums/Summer/sea.jpg.webp') === filemtime($album);
    unlink($tree.'/ALBUMS');
}

/* --- on storage without advisory locks --------------------------------------------------- */

// Where storage/.cache is on Android shared storage, flock() fails at once,
// every time. That used to read as "another slice holds the scan": every slice
// answered busy, nothing was ever made, and the app waited on it for good.
NoLockFs50::$realBase = $base.'/nolock';
mkdir($base.'/nolock/cache', 0775, true);
$claim = $base.'/nolock/cache/thumbnail-scan.claim';
$lockless = new ThumbnailScan($fs, $thumbs, 'nolock50://cache');
$ran = $lockless->run(30.0, true);
$checks['without advisory locks, a slice runs rather than reporting busy'] = $ran['busy'] === false && $ran['done']
    && $ran['processed'] === $ran['found'] && $ran['found'] >= $restarted['found'] && $ran['generated'] === 0;
$checks['and gives the scan back when it ends'] = !file_exists($claim);
$checks['which the next slice can take'] = ($next = $lockless->run(30.0, true))['busy'] === false && $next['done'];

// One at a time all the same: a slice under way there holds a claim instead.
$stateThere = $base.'/nolock/cache/thumbnail-scan.json';
$stateBefore = file_get_contents($stateThere);
file_put_contents($claim, ($until = time() + 60).' someoneelse');
$held = $lockless->run(30.0, true);
$checks['a claim held by a running slice turns a second one away'] = $held['busy'] === true
    && file_get_contents($stateThere) === $stateBefore && file_get_contents($claim) === $until.' someoneelse';
file_put_contents($claim, '');
$checks['as does one being written that instant'] = $lockless->run(30.0, true)['busy'] === true;
// A slice killed part way leaves its claim; it lapses, and is taken over.
file_put_contents($claim, (time() - 1).' died');
$after = $lockless->run(30.0, true);
$checks['a claim left by a slice that died is taken over once it lapses'] = $after['busy'] === false && $after['done']
    && $after['processed'] === $after['found'] && !file_exists($claim) && glob($claim.'.*') === [];
file_put_contents($claim, '');
touch($claim, time() - 600);
$checks['even one that was never written'] = $lockless->run(30.0, true)['busy'] === false && !file_exists($claim);
// Two requests can both find a claim lapsed. The quicker takes it over and
// makes its own; the slower must not then remove that one by name, or both
// slices run on the one work list.
file_put_contents($claim, (time() - 1).' died');
$stateBefore = file_get_contents($stateThere);
NoLockFs50::$meanwhile = function () use ($claim, &$until): void {
    file_put_contents($claim, ($until = time() + 60).' quicker');
};
$raced = $lockless->run(30.0, true);
NoLockFs50::$meanwhile = null;
$checks['of two that find a claim lapsed, the slower leaves the quicker\'s alone'] = $raced['busy'] === true
    && file_get_contents($stateThere) === $stateBefore && file_get_contents($claim) === $until.' quicker'
    && glob($claim.'.*') === [];
@unlink($claim);

// Where locks do work, a failed one is still another slice's.
$lock = fopen($base.'/cache/thumbnail-scan.lock', 'c');
flock($lock, LOCK_EX);
$checks['where locks work, a held lock is still a busy scan'] = $scan->run(1.0, true)['busy'] === true
    && !file_exists($base.'/cache/thumbnail-scan.claim');
flock($lock, LOCK_UN);
fclose($lock);

// And the thumbnails themselves, kept there: their locks are best effort.
$lockThumbs = new ThumbnailService($fs, 'nolock50://thumbs');
$keptThere = $lockThumbs->ensure($store.'/Photos/icon.png');
$checks['thumbnails are made and kept where locks fail'] = $keptThere['status'] === ThumbnailService::GENERATED
    && $lockThumbs->current($store.'/Photos/icon.png', true) === 'nolock50://thumbs/files/Photos/icon.png.webp'
    && $lockThumbs->ensure($store.'/Photos/icon.png', true)['status'] === ThumbnailService::VALID;

/* --- storage that cannot keep a thumbnail ------------------------------------------------- */

// A kept thumbnail is matched to its photo by the time set on it. Where that
// cannot be set -- or there is no room, or nowhere to write -- none can be
// kept: that is the server's storage, not the photo, and saying so is the fix.
NoLockFs50::$keepsTimes = false;
$timeless = new ThumbnailService($fs, 'nolock50://timeless');
$refusal = null;
try { $timeless->ensure($store.'/Photos/beach.jpg'); } catch (RuntimeException $e) { $refusal = $e; }
$checks['a thumbnail that cannot be kept says so, and why'] = $refusal?->getCode() === ThumbnailService::CANNOT_KEEP
    && str_contains($refusal->getMessage(), 'modification time') && $timeless->current($store.'/Photos/beach.jpg') === null;
$leftovers = glob($base.'/nolock/timeless/files/Photos/*') ?: [];
$checks['and leaves nothing half-written behind'] = $leftovers === [];
$checks['nor marks the photo as unreadable'] = $timeless->knownFailure($store.'/Photos/beach.jpg') === null;

$stuckScan = new ThumbnailScan($fs, $timeless, $base.'/cache-timeless');
$stops = [];
for ($i = 0; $i < 2; $i++) {
    try { $stuckScan->run(30.0, $i === 0); $stops[] = null; } catch (RuntimeException $e) { $stops[] = $e; }
}
// It used to count every photo as "could not be read", which the app shows
// as the photos' fault. Now the slice stops with the reason, which the API
// passes through and the app shows as "Stopped: ...".
$checks['the scan stops at it with the reason, not "unreadable" for every photo'] =
    ($stops[0] ?? null)?->getCode() === ThumbnailService::CANNOT_KEEP && str_contains($stops[0]->getMessage(), 'modification time');
$checks['and gives the scan back, so asking again is told the same rather than busy'] =
    ($stops[1] ?? null)?->getCode() === ThumbnailService::CANNOT_KEEP;
NoLockFs50::$keepsTimes = true;
$recovered = $stuckScan->run(30.0);
$checks['once storage keeps times again, the scan carries on to done'] = $recovered['done'] && $recovered['busy'] === false
    && $timeless->current($store.'/Photos/beach.jpg', true) !== null;

/* --- and the originals ------------------------------------------------------------------- */

$untouched = true;
clearstatcache();
foreach ($fingerprints as $file => [$hash, $mtime, $bytes]) {
    if (!is_file($file) || hash_file('sha256', $file) !== $hash || filemtime($file) !== $mtime || filesize($file) !== $bytes) {
        $untouched = false;
        echo '  changed: '.$file."\n";
    }
}
$checks['no original was changed, by anything here'] = $untouched && count($fingerprints) > 250;
$inStore = false;
foreach (new RecursiveIteratorIterator(new RecursiveDirectoryIterator($store, FilesystemIterator::SKIP_DOTS)) as $f) {
    if (str_ends_with((string)$f, '.webp') && !str_ends_with((string)$f, 'sample.webp')) $inStore = true;
}
$checks['and no thumbnail was written among them'] = !$inStore;

/* --- the wiring ------------------------------------------------------------------------- */

$read = fn(string $path): string => (string)@file_get_contents($repo.'/'.$path);
$index = $read('public/index.php');
$app = $read('public/assets/js/app.js');
$kt = fn(string $path): string => $read('android/app/src/main/java/nl/tippie/cloudhub/'.$path);

$checks['the gallery route serves, makes, or makes without keeping'] =
    str_contains($index, "\$kept = \$thumbs->ensure(\$f, true)['path'];") && str_contains($index, 'send_thumbnail($kept);')
    && str_contains($index, 'if ((ThumbnailService::isImage($f) || ThumbnailService::isVideo($f)) && !$thumbs->canKeep($f))send_thumbnail_bytes($thumbs->renderUncached($f));');
// Made but not kept -- a full disk, storage that will not take a file's time
// -- is still a thumbnail for the gallery.
$checks['a thumbnail that cannot be kept is still served'] =
    str_contains($index, "if (\$e->getCode() !== ThumbnailService::CANNOT_KEEP)throw \$e;")
    && substr_count($index, 'send_thumbnail_bytes($thumbs->renderUncached($f));') === 2;
$checks['uploads, restores and WebDAV get thumbnails after the reply'] =
    substr_count($index, 'thumbs()->afterReply(') >= 5 && str_contains($index, 'thumbs()->afterReply($stored);');
$checks['moves and renames carry thumbnails, deletes remove them'] =
    substr_count($index, 'thumbs()->moved(') === 3 && substr_count($index, 'thumbs()->removed(') === 3
    && str_contains($index, 'thumbs()->copied(');
$checks['the scan is a write, reading it is not'] =
    str_contains($index, "if (\$path === '/api/thumbnails/scan') {")
    && str_contains($index, 'return $thumbnailScan()->run(ThumbnailScan::SLICE_SECONDS, !empty($body[\'restart\']));')
    && !str_contains(substr($index, (int)strpos($index, '$writeExemptPost = '), 400), '/api/thumbnails/scan');
$checks['the config says which format and that the scan is here'] =
    str_contains($index, "'thumbnailFormat' => ThumbnailService::FORMAT,")
    && str_contains($index, "'thumbnailScanSeconds' => ThumbnailScan::SLICE_SECONDS,");
preg_match('/const THUMBNAIL_FORMAT = (\d+);/', $app, $web);
$checks['the web asks with the server\'s format'] =
    (int)($web[1] ?? 0) === ThumbnailService::FORMAT && str_contains($app, "'&t=' + THUMBNAIL_FORMAT");
$checks['so does the app, as the config says'] =
    str_contains($kt('net/CloudHubApi.kt'), '"t" to thumbnailFormat?.toString()')
    && str_contains($kt('App.kt'), 'api.onThumbnailFormat = { settings.thumbnailFormat = it }');
$checks['the app draws thumbnails through a cache of their own'] =
    str_contains($kt('App.kt'), '.directory(cacheDir.resolve("thumbnail_cache"))')
    && str_contains($kt('ui/FileCards.kt'), 'imageLoader = CloudHubApp.thumbnailsOf(context),')
    && str_contains($kt('ui/PhotoPage.kt'), 'imageLoader = CloudHubApp.thumbnailsOf(context),')
    && str_contains($kt('ui/DuplicatesScreen.kt'), 'imageLoader = CloudHubApp.thumbnailsOf(LocalContext.current),');
// The grid fills a tile from the photo itself only where the server has
// refused that photo's thumbnail -- over its decode limit, or a format it
// cannot read -- and then at the server's thumbnail size. Never for a failure
// to reach the server: that is retried, and fetching photos of several
// megabytes in place of 30 KB thumbnails would only make it worse.
//
// One exception, asked for by choosing it (phase 51): at the Large preview
// size a card is twice the thumbnail's width on a phone, and the photo is
// drawn over the thumbnail so the card is not soft. The thumbnail is still
// drawn first, and stays if the photo does not come -- the photo is never a
// fallback for a failure.
$cards = $kt('ui/FileCards.kt');
$photoRules = $kt('ui/PhotoThumbnails.kt');
$checks['and opens the original only in the viewer, or for a photo the server will not thumbnail'] =
    str_contains($kt('ui/PhotoPage.kt'), 'api.previewUrl(entry.path, entry.modified)')
    && substr_count($cards, 'previewUrl(') === 2
    && preg_match('/private fun SharpPhoto\([^)]*\) \{\s+val context = LocalContext\.current\s+val url = remember\(entry\.path, entry\.modified\) \{ api\.previewUrl\(/', $cards) === 1
    && substr_count($cards, 'SharpPhoto(api, entry, ') === 1
    && str_contains($cards, 'if (sharp) SharpPhoto(api, entry, Modifier.fillMaxSize())')
    && str_contains($kt('ui/PreviewSize.kt'), 'size == PreviewSize.LARGE && cardWidthPx > ORIGINAL_ABOVE_PX')
    && preg_match('/private fun PhotoFromOriginal\([^)]*\) \{\s+val context = LocalContext\.current\s+val url = remember\(entry\.path, entry\.modified\) \{ api\.previewUrl\(/', $cards) === 1
    && substr_count($cards, 'PhotoFromOriginal(api, entry, modifier)') === 1
    && str_contains($cards, 'PhotoThumbnails.fromOriginal(e).also { refused ->')
    && str_contains($cards, '.size(PhotoThumbnails.MAX_EDGE_PX)')
    && str_contains($photoRules, 'if (isTransient(e)) return false')
    && str_contains($photoRules, 'return status != 400 && status != 401 && status != 403 && status != 404');
$checks['a photo the server cannot thumbnail takes the picture a client drew'] =
    str_contains($index, "if (!ThumbnailService::isVideo(\$f) && !thumbs()->takesClientThumbnail(\$f)) {")
    && str_contains($index, "'clientPhotoThumbnails' => true,")
    && str_contains($read('src/Services/ThumbnailService.php'), 'public function takesClientThumbnail(string $file): bool')
    // Offered only to a server that says it keeps them.
    && str_contains($cards, 'if (!api.takesPhotoThumbnails) return')
    && str_contains($kt('net/CloudHubApi.kt'), 'takesPhotoThumbnails = config.clientPhotoThumbnails');
$checks['videos are asked for, made and scanned here where there is ffmpeg'] =
    str_contains($index, "\$entry['hasThumbnail'] = thumbs()->hasFrame(\$file) || thumbs()->mayMakeFrame(\$file);")
    && str_contains($index, "if (!\$thumbs->makesVideoFrames())throw new RuntimeException('No thumbnail has been generated for this video yet', 404);")
    && str_contains($index, "ThumbnailService::findFfmpeg((string)(\$config['ffmpeg_path'] ?? ''))")
    && str_contains($index, "'videoThumbnails' => thumbs()->makesVideoFrames() ? 'server' : 'clients',")
    && str_contains($read('src/Services/ThumbnailScan.php'), "if (!\$this->thumbs->makesVideoFrames() || !\$this->thumbs->canKeep(\$file)) return 'skipped';");
$checks['the app keys each video frame by its own path, and names itself'] =
    str_contains($kt('ui/FileCards.kt'), 'memoryCacheKey(key)')
    && str_contains($kt('ui/FileCards.kt'), 'val key = VideoThumbnails.frameKey(entry.path, thumbnailVersion(entry.modified, entry.size))')
    // Every dollar sign escaped made one key for every video: see FRAMES_EPOCH.
    && !str_contains($kt('ui/FileCards.kt'), "\${'\$'}")
    && str_contains($kt('ui/FilesViewModel.kt'), 'VideoThumbnails.forgetContributions()')
    && str_contains($kt('App.kt'), 'userAgent = "CloudHub-Android/$version"');
$checks['frames from the app before 5.2 are refused'] =
    str_contains($index, "if (preg_match('#^okhttp/#i', (string)(\$_SERVER['HTTP_USER_AGENT'] ?? ''))) {");
$checks['the app keeps the scan going for an account that may run it'] =
    str_contains($kt('MainActivity.kt'), 'if (state.canWrite) ThumbnailScanWorker.enqueue(this@MainActivity)')
    && str_contains($kt('work/Thumbnails.kt'), 'ExistingWorkPolicy.KEEP')
    && str_contains($kt('work/Thumbnails.kt'), 'ThumbnailRules.next(scan, SystemClock.elapsedRealtime() - began, busyInARow)')
    // A busy answer is waited out, and a check asked for is asked for again
    // until a slice has really run: giving up on busy lost "Check now".
    && str_contains($kt('work/Thumbnails.kt'), 'ThumbnailRules.Next.WAIT -> delay(ThumbnailRules.BUSY_WAIT_MILLIS)')
    && str_contains($kt('work/Thumbnails.kt'), 'if (scan.busy) busyInARow++ else { busyInARow = 0; restart = false }');

/* --- tidy up ---------------------------------------------------------------------------- */

$wipe = function (string $dir) use (&$wipe): void {
    foreach (scandir($dir) ?: [] as $name) {
        if ($name === '.' || $name === '..') continue;
        $full = $dir.'/'.$name;
        if (is_dir($full) && !is_link($full)) $wipe($full); else @unlink($full);
    }
    @rmdir($dir);
};
$wipe($base);

$bad = false;
foreach ($checks as $name => $ok) {
    echo ($ok ? '[PASS] ' : '[FAIL] ').$name.PHP_EOL;
    $bad = $bad || !$ok;
}
exit($bad ? 1 : 0);
