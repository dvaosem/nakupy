<?php
// nakup28 - cache proxy for the public read-only price API of cenyslovensko.sk (MF SR).
// No secrets. Whitelisted actions, clamped params, file cache, stale-on-error, per-IP miss limit.
declare(strict_types=1);

header('Content-Type: application/json; charset=utf-8');
header('X-Content-Type-Options: nosniff');

const BASE   = 'https://api.cenyslovensko.sk/api/';
const UA     = 'dvaosem-nakup28/0.1 (personal price comparison; dvaosem.com)';
const MISS_PER_MIN = 20;

$dir = __DIR__ . '/_cache';
if (!is_dir($dir)) {
    @mkdir($dir, 0755, true);
}
if (is_dir($dir) && !is_file($dir . '/.htaccess')) {
    @file_put_contents($dir . '/.htaccess', "Require all denied\n");
}

function out(int $code, array $body): never {
    http_response_code($code);
    echo json_encode($body, JSON_UNESCAPED_UNICODE);
    exit;
}

function int_param(string $k, int $min, int $max, ?int $def): ?int {
    if (!isset($_GET[$k]) || $_GET[$k] === '') {
        return $def;
    }
    $v = filter_var($_GET[$k], FILTER_VALIDATE_INT);
    if ($v === false || $v < $min || $v > $max) {
        out(400, ['error' => "bad $k"]);
    }
    return $v;
}

function record_hist(array $data): void {
    $items = $data['content'] ?? null;
    if (!is_array($items)) {
        return;
    }
    $min = [];
    foreach ($items as $it) {
        $t = (string)($it['productDetails']['productType'] ?? '');
        $u = $it['vendors'][0]['minUnitPrice'] ?? null;
        if (!preg_match('/^[a-z]{1,3}$/', $t) || !is_numeric($u) || (float)$u <= 0) {
            continue;
        }
        if (!isset($min[$t]) || (float)$u < $min[$t]) {
            $min[$t] = (float)$u;
        }
    }
    if (!$min) {
        return;
    }
    $hd = __DIR__ . '/_hist';
    if (!is_dir($hd)) {
        @mkdir($hd, 0755, true);
    }
    if (!is_file($hd . '/.htaccess')) {
        @file_put_contents($hd . '/.htaccess', "Require all denied\n");
    }
    $fp = @fopen($hd . '/hist.json', 'c+');
    if (!$fp) {
        return;
    }
    flock($fp, LOCK_EX);
    $h = json_decode((string)stream_get_contents($fp), true);
    if (!is_array($h)) {
        $h = [];
    }
    $day = date('Y-m-d');
    $old = date('Y-m-d', time() - 60 * 86400);
    foreach ($min as $t => $u) {
        $cur = $h[$t][$day] ?? null;
        if ($cur === null || $u < $cur) {
            $h[$t][$day] = round($u, 4);
        }
    }
    foreach ($h as $t => $days) {
        foreach (array_keys($days) as $d) {
            if ($d < $old) {
                unset($h[$t][$d]);
            }
        }
        if (!$h[$t]) {
            unset($h[$t]);
        }
    }
    ftruncate($fp, 0);
    rewind($fp);
    fwrite($fp, json_encode($h));
    fflush($fp);
    flock($fp, LOCK_UN);
    fclose($fp);
}

$a = (string)($_GET['a'] ?? '');
$ttl = 3600;
$path = '';

if ($a === 'hist') {
    header('Cache-Control: public, max-age=600');
    $f = __DIR__ . '/_hist/hist.json';
    echo is_file($f) ? file_get_contents($f) : '{}';
    exit;
}

switch ($a) {
    case 'hier':
        $path = 'product-category/product-menu/hierarchy';
        $ttl = 86400;
        break;
    case 'vendors':
        $path = 'vendor';
        $ttl = 86400;
        break;
    case 'branches':
        $path = 'vendor-branch';
        $ttl = 86400;
        break;
    case 'prices':
        $cat  = int_param('cat', 1, 99, null);
        if ($cat === null) {
            out(400, ['error' => 'cat required']);
        }
        $sub  = int_param('sub', 1, 999, null);
        $svk  = int_param('svk', 0, 1, 0);
        $one  = int_param('one', 0, 1, 1);
        $page = int_param('page', 0, 100, 0);
        $size = int_param('size', 1, 100, 50);
        $type = (string)($_GET['type'] ?? '');
        if ($type !== '' && !preg_match('/^[a-z]{1,3}$/', $type)) {
            out(400, ['error' => 'bad type']);
        }
        $q = [
            'orderBy' => 'unit_price',
            'sortOrder' => 'asc',
            'categoryId' => $cat,
        ];
        if ($svk === 1) {
            $q['onlySlovakOrigin'] = 'true';
        }
        if ($sub !== null) {
            $q['subcategoryId'] = $sub;
        }
        if ($type !== '') {
            $q['typeId'] = $type;
        }
        $q['groupByVendor'] = 'true';
        if ($one === 1) {
            $q['onePerVendorCheapestOnly'] = 'true';
        }
        $q['page'] = $page;
        $q['size'] = $size;
        $path = 'product-prices/current-day?' . http_build_query($q);
        $ttl = 3 * 3600;
        break;
    case 'detail':
        $pid = (string)($_GET['id'] ?? '');
        if (!preg_match('/^[\p{L}\p{N}:_.\- ]{3,150}$/u', $pid)) {
            out(400, ['error' => 'bad id']);
        }
        $path = 'product-prices/product/by-vendor?' . http_build_query(['identifier' => $pid]);
        $ttl = 3 * 3600;
        break;
    default:
        out(400, ['error' => 'unknown action']);
}

$key = $dir . '/' . $a . '_' . md5($path) . '.json';
$fresh = is_file($key) && (time() - (int)filemtime($key)) < $ttl;

if ($fresh) {
    header('X-Cache: hit');
    header('Cache-Control: public, max-age=300');
    readfile($key);
    exit;
}

// per-IP limit on upstream fetches (cache misses)
$ip = $_SERVER['REMOTE_ADDR'] ?? '0';
$rl = $dir . '/rl_' . md5($ip);
$now = time();
$hits = [];
if (is_file($rl)) {
    $hits = array_filter(array_map('intval', explode(',', (string)file_get_contents($rl))), fn($t) => $t > $now - 60);
}
if (count($hits) >= MISS_PER_MIN) {
    if (is_file($key)) {
        header('X-Cache: stale-limited');
        readfile($key);
        exit;
    }
    out(429, ['error' => 'slow down']);
}
$hits[] = $now;
@file_put_contents($rl, implode(',', $hits), LOCK_EX);

$ch = curl_init(BASE . $path);
curl_setopt_array($ch, [
    CURLOPT_RETURNTRANSFER => true,
    CURLOPT_TIMEOUT => 20,
    CURLOPT_CONNECTTIMEOUT => 8,
    CURLOPT_FOLLOWLOCATION => false,
    CURLOPT_USERAGENT => UA,
    CURLOPT_HTTPHEADER => ['Accept: application/json'],
    CURLOPT_PROTOCOLS => CURLPROTO_HTTPS,
]);
$body = curl_exec($ch);
$code = (int)curl_getinfo($ch, CURLINFO_HTTP_CODE);
curl_close($ch);

$data = ($body !== false && $code === 200) ? json_decode((string)$body, true) : null;

if ($data === null) {
    if (is_file($key)) {
        header('X-Cache: stale');
        readfile($key);
        exit;
    }
    out(502, ['error' => 'upstream unavailable']);
}

if ($a === 'vendors' && is_array($data)) {
    // drop the heavy base64 logos, keep id + name
    $data = array_map(fn($v) => [
        'companyId' => $v['companyId'] ?? '',
        'vendorName' => $v['vendorName'] ?? '',
    ], $data);
}

if ($a === 'prices' && (int)($_GET['svk'] ?? 0) === 0 && (int)($_GET['page'] ?? 0) === 0) {
    record_hist($data);
}

$json = json_encode($data, JSON_UNESCAPED_UNICODE);
$tmp = $key . '.' . getmypid() . '.tmp';
if (@file_put_contents($tmp, $json) !== false) {
    @rename($tmp, $key);
}

// occasional cleanup of old cache files
if (random_int(1, 50) === 1) {
    foreach (glob($dir . '/*') ?: [] as $f) {
        if (is_file($f) && basename($f) !== '.htaccess' && $now - (int)filemtime($f) > 3 * 86400) {
            @unlink($f);
        }
    }
}

header('X-Cache: miss');
header('Cache-Control: public, max-age=300');
echo $json;
