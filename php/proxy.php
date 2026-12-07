<?php
// Calendar - GB proxy: fetches a Google Calendar and answers the watch with the events it asks for.
// What the watch asks and gets is in ../PROTOCOL.md.

// Set this to keep others out. The app then needs ?t=<your secret> behind the address.
// The environment variable PROXY_SECRET, when set, wins over this line.
const SECRET = '';

const TIMEOUT = 8;
const MAX_BYTES = 8 * 1024 * 1024;
const TEXT_MAX = 40;
const DESC_MAX = 80;
const DAY = 86400;
// An all-day event ends at 00:00 UTC, but its day is not over everywhere on earth until 14 hours later.
const ALLDAY_SLACK = 14 * 3600;
const GOOGLE_URL = '#^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics$#D';
const HOLIDAY_URL = 'https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics';
const WEEKDAYS = ['MO' => 0, 'TU' => 1, 'WE' => 2, 'TH' => 3, 'FR' => 4, 'SA' => 5, 'SU' => 6];

// The request holds the secret calendar address, so no errors in the log or the answer.
ini_set('display_errors', '0');
ini_set('log_errors', '0');
ini_set('zlib.output_compression', '0');

function number(?string $value, int $default): int
{
    return is_numeric($value) ? (int) $value : $default;
}

function reply(int $status, ?array $body = null): void
{
    $json = json($body ?? ['err' => $status]);
    http_response_code($status);
    header('Content-Type: application/json; charset=utf-8');
    header('Cache-Control: no-store');
    header('Content-Length: ' . strlen($json));
    echo $json;
    exit;
}

function json(array $value): string
{
    return json_encode($value, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
}

// Times are handled as wall-clock seconds: the local date and time counted as if it were UTC. That makes
// "the same time, n days later" plain arithmetic. unix() turns them into real time for their zone.

function offset(DateTimeZone $tz, int $t): int
{
    return $tz->getOffset(new DateTimeImmutable("@$t"));
}

// A time the clock shows twice (when it goes back) is the first of the two, a time it skips is read with the
// offset from before the change. PHP's own DateTime picks the second one of the two.
function unix(int $wall, ?DateTimeZone $tz): int
{
    if ($tz === null) {
        return $wall;
    }
    $before = offset($tz, $wall - DAY);
    foreach ([$before, offset($tz, $wall + DAY)] as $o) {
        if (offset($tz, $wall - $o) === $o) {
            return $wall - $o;
        }
    }
    return $wall - $before;
}

function weekday(int $day): int
{
    return (int) gmdate('N', $day) - 1;
}

function zone(?string $name, DateTimeZone $default): DateTimeZone
{
    try {
        return $name ? new DateTimeZone($name) : $default;
    } catch (Exception) {
        return $default;
    }
}

// A DATE or DATE-TIME -> [wall clock, zone]. The zone is null for a date (all-day), UTC for a time ending in Z.
function parseTime(array $params, string $value, DateTimeZone $default): array
{
    if (!preg_match('/^(\d{4})(\d\d)(\d\d)(?:T([01]\d|2[0-3])([0-5]\d)([0-5]\d)(Z?))?/', trim($value), $m)
        || !checkdate((int) $m[2], (int) $m[3], (int) $m[1])) {
        throw new UnexpectedValueException('not a date');
    }
    $date = gmmktime(0, 0, 0, (int) $m[2], (int) $m[3], (int) $m[1]);
    if (!isset($m[4]) || ($params['VALUE'] ?? '') === 'DATE') {
        return [$date, null];
    }
    $wall = $date + 3600 * (int) $m[4] + 60 * (int) $m[5] + (int) $m[6];
    return [$wall, $m[7] === 'Z' ? new DateTimeZone('UTC') : zone($params['TZID'] ?? null, $default)];
}

function duration(string $value): int
{
    if (!preg_match('/^[+-]?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$/', strtoupper(trim($value)), $m)) {
        return 0;
    }
    [$w, $d, $h, $i, $s] = array_map('intval', array_pad(array_slice($m, 1), 5, 0));
    return ($w * 7 + $d) * DAY + $h * 3600 + $i * 60 + $s;
}

// Unescapes a TEXT value, puts it on one line and cuts it to $max characters.
function text(string $value, int $max): string
{
    $value = strtr($value, ['\\n' => ' ', '\\N' => ' ', '\\,' => ',', '\\;' => ';', '\\\\' => '\\']);
    $value = trim(preg_replace('/\s+/u', ' ', $value));
    return mb_strlen($value) <= $max ? $value : rtrim(mb_substr($value, 0, $max - 2)) . '..';
}

// Google sends HTML for descriptions written on its website.
function stripHtml(string $value): string
{
    $value = preg_replace('~<br\s*/?>|</p>|</li>|</div>~i', ' ', $value);
    $value = preg_replace('/<[^>]{0,300}>/u', '', $value);
    return html_entity_decode($value, ENT_QUOTES | ENT_HTML5, 'UTF-8');
}

// 'DTSTART;TZID=Europe/Amsterdam:20261207T090000' -> ['DTSTART', ['TZID' => 'Europe/Amsterdam'], '20261207T090000']
function parseLine(string $line): array
{
    // A colon inside a quoted parameter value does not end the name
    if (!preg_match('/^((?:[^:"]|"[^"]*")*):(.*)$/s', $line, $m)) {
        return [strtoupper($line), [], ''];
    }
    $parts = explode(';', $m[1]);
    $name = strtoupper(array_shift($parts));
    $params = [];
    foreach ($parts as $part) {
        [$key, $value] = array_pad(explode('=', $part, 2), 2, '');
        $params[strtoupper($key)] = trim($value, '"');
    }
    return [$name, $params, $m[2]];
}

function parseCalendar(string $ics): array
{
    $ics = preg_replace('/(?:\r\n|\r|\n)[ \t]/', '', $ics);  // a line starting with a space continues the one before
    $lines = preg_split('/\r\n|\r|\n/', $ics, -1, PREG_SPLIT_NO_EMPTY);
    $tzLine = preg_grep('/^X-WR-TIMEZONE:/i', $lines);
    $calendarTz = zone($tzLine ? trim(substr(reset($tzLine), 14)) : null, new DateTimeZone('UTC'));

    $events = [];
    $props = null;  // the lines of the VEVENT we are in
    $depth = 0;     // of a VALARM inside it
    foreach ($lines as $line) {
        [$name, $params, $value] = parseLine($line);
        if ($name === 'BEGIN') {
            if ($props === null && strtoupper($value) === 'VEVENT') {
                $props = [];
                $depth = 0;
            } elseif ($props !== null) {
                $depth++;
            }
        } elseif ($name === 'END' && $props !== null) {
            if ($depth > 0) {
                $depth--;
            } elseif (strtoupper($value) === 'VEVENT') {
                try {
                    $events[] = makeEvent($props, $calendarTz);
                } catch (UnexpectedValueException) {
                    // An event with a broken date or repeat rule is left out, the rest still comes
                }
                $props = null;
            }
        } elseif ($props !== null && $depth === 0) {
            $props[] = [$name, $params, $value];
        }
    }
    return $events;
}

function makeEvent(array $props, DateTimeZone $calendarTz): array
{
    $e = ['uid' => '', 'rule' => [], 'exdates' => [], 'rid' => null, 'title' => '', 'place' => '', 'desc' => '',
          'cancelled' => false];
    $start = $end = $duration = null;
    foreach ($props as [$name, $params, $value]) {
        if ($name === 'DTSTART') {
            $start = parseTime($params, $value, $calendarTz);
        } elseif ($name === 'DTEND') {
            $end = parseTime($params, $value, $calendarTz);
        } elseif ($name === 'DURATION') {
            $duration = duration($value);
        } elseif ($name === 'UID') {
            $e['uid'] = $value;
        } elseif ($name === 'RRULE') {
            preg_match_all('/([A-Z]+)=([^;]*)/', strtoupper($value), $m);
            $e['rule'] = array_combine($m[1], $m[2]);
        } elseif ($name === 'EXDATE') {
            foreach (explode(',', $value) as $v) {
                $e['exdates'][unix(...parseTime($params, $v, $calendarTz))] = true;
            }
        } elseif ($name === 'RECURRENCE-ID') {
            $e['rid'] = unix(...parseTime($params, $value, $calendarTz));
        } elseif ($name === 'SUMMARY') {
            $e['title'] = text($value, TEXT_MAX);
        } elseif ($name === 'LOCATION') {
            $e['place'] = text($value, TEXT_MAX);
        } elseif ($name === 'DESCRIPTION') {
            $e['desc'] = text(stripHtml($value), DESC_MAX);
        } elseif ($name === 'STATUS') {
            // A cancelled occurrence of a repeating event still takes that occurrence's place
            $e['cancelled'] = strtoupper($value) === 'CANCELLED';
        }
    }
    if ($start === null) {
        throw new UnexpectedValueException('no start');
    }
    [$e['start'], $e['tz']] = $start;
    $e['until'] = null;
    if (($e['rule']['UNTIL'] ?? '') !== '') {
        $until = parseTime([], $e['rule']['UNTIL'], $e['tz'] ?? new DateTimeZone('UTC'));
        // A date without a time includes that whole day
        $e['until'] = $until[1] === null ? unix($until[0], $e['tz']) + DAY - 1 : unix(...$until);
    }
    if ($end === null) {
        $length = $duration ?? ($e['tz'] === null ? DAY : 0);
    } elseif ($end[1] === null || $e['tz'] === null) {
        $length = $end[0] - $e['start'];
    } else {
        $length = unix(...$end) - unix(...$start);
    }
    $e['length'] = max(0, $length);
    return $e;
}

// BYDAY=MO,3FR,-1SU -> [[0, 0], [3, 4], [-1, 6]]
function byDay(array $rule): array
{
    preg_match_all('/([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)/', $rule['BYDAY'] ?? '', $m, PREG_SET_ORDER);
    return array_map(fn($x) => [(int) $x[1], WEEKDAYS[$x[2]]], $m);
}

function numbers(array $rule, string $key): array
{
    return array_map('intval', array_values(array_filter(explode(',', $rule[$key] ?? ''), 'is_numeric')));
}

// The days of a month that BYDAY and BYMONTHDAY pick (without them: the start's day of the month), sorted.
function monthDays(int $year, int $month, array $byDay, array $byMonthDay, int $startDay): array
{
    $first = gmmktime(0, 0, 0, $month, 1, $year);
    $last = (int) gmdate('t', $first);
    $days = null;
    if ($byMonthDay) {
        $days = [];
        foreach ($byMonthDay as $d) {
            $d = $d > 0 ? $d : $last + 1 + $d;
            if ($d >= 1 && $d <= $last) {
                $days[] = $d;
            }
        }
    }
    if ($byDay) {
        $hits = [];
        foreach ($byDay as [$pos, $wd]) {
            $same = range(1 + ($wd - weekday($first) + 7) % 7, $last, 7);
            if ($pos === 0) {
                array_push($hits, ...$same);
            } elseif (abs($pos) <= count($same)) {
                $hits[] = $same[$pos > 0 ? $pos - 1 : count($same) + $pos];
            }
        }
        $days = $days === null ? $hits : array_intersect($days, $hits);
    }
    $days ??= $startDay <= $last ? [$startDay] : [];
    $days = array_unique($days);
    sort($days);
    return array_map(fn($d) => $first + ($d - 1) * DAY, $days);
}

function bySetPos(array $days, array $rule): array
{
    $positions = numbers($rule, 'BYSETPOS');
    if (!$positions) {
        return $days;
    }
    $n = count($days);
    $picked = [];
    foreach ($positions as $p) {
        if ($p >= 1 && $p <= $n) {
            $picked[] = $days[$p - 1];
        } elseif ($p <= -1 && $p >= -$n) {
            $picked[] = $days[$n + $p];
        }
    }
    $picked = array_unique($picked);
    sort($picked);
    return $picked;
}

// The starts (wall clock) of a repeating event that may overlap $lo..$hi (Unix time).
function occurrences(array $e, int $lo, int $hi): array
{
    $rule = $e['rule'];
    $start = $e['start'];
    $tz = $e['tz'];
    $freq = $rule['FREQ'] ?? '';
    $interval = max(1, number($rule['INTERVAL'] ?? null, 1));
    $count = max(0, number($rule['COUNT'] ?? null, 0));
    $until = $e['until'];
    $byDay = byDay($rule);
    $byMonthDay = numbers($rule, 'BYMONTHDAY');
    $byMonth = numbers($rule, 'BYMONTH');
    $weekStart = WEEKDAYS[$rule['WKST'] ?? 'MO'] ?? 0;
    $time = ($start % DAY + DAY) % DAY;
    $day0 = $start - $time;
    [$year0, $month0, $dayOfMonth0] = array_map('intval', explode(' ', gmdate('Y n j', $day0)));

    $periodDays = ['DAILY' => 1, 'WEEKLY' => 7, 'MONTHLY' => 31, 'YEARLY' => 366][$freq] ?? 0;
    if (!$periodDays) {
        return [];
    }
    // Without COUNT nothing before $lo matters: skip ahead to just before it
    $n = $count ? 0 : max(0, intdiv($lo - $e['length'] - unix($start, $tz), $periodDays * DAY * $interval) - 1);

    $out = [];
    $made = 0;
    for ($steps = 0; $steps < 20000; $steps++, $n++) {
        $k = $n * $interval;
        if ($freq === 'DAILY') {
            $first = $day0 + $k * DAY;
            $match = (!$byDay || in_array(weekday($first), array_column($byDay, 1)))
                && (!$byMonth || in_array((int) gmdate('n', $first), $byMonth))
                && (!$byMonthDay || in_array((int) gmdate('j', $first), $byMonthDay));
            $days = $match ? [$first] : [];
        } elseif ($freq === 'WEEKLY') {
            $first = $day0 - ((weekday($day0) - $weekStart + 7) % 7 - 7 * $k) * DAY;
            $offsets = array_map(fn($wd) => ($wd - $weekStart + 7) % 7, $byDay ? array_column($byDay, 1) : [weekday($day0)]);
            sort($offsets);
            $days = [];
            foreach ($offsets as $o) {
                $day = $first + $o * DAY;
                if (!$byMonth || in_array((int) gmdate('n', $day), $byMonth)) {
                    $days[] = $day;
                }
            }
        } elseif ($freq === 'MONTHLY') {
            $year = $year0 + intdiv($month0 - 1 + $k, 12);
            $month = ($month0 - 1 + $k) % 12 + 1;
            $first = gmmktime(0, 0, 0, $month, 1, $year);
            $days = !$byMonth || in_array($month, $byMonth) ? monthDays($year, $month, $byDay, $byMonthDay, $dayOfMonth0) : [];
        } else {
            // A yearly BYDAY with a position counts within the month, not the year: rare enough
            $year = $year0 + $k;
            $first = gmmktime(0, 0, 0, 1, 1, $year);
            $days = [];
            foreach ($byMonth ?: [$month0] as $month) {
                array_push($days, ...monthDays($year, $month, $byDay, $byMonthDay, $dayOfMonth0));
            }
            sort($days);
        }

        foreach (bySetPos($days, $rule) as $day) {
            $wall = $day + $time;
            if ($wall < $start) {
                continue;
            }
            $t = unix($wall, $tz);
            if ($until !== null && $t > $until) {
                break 2;
            }
            $made++;
            if ($t + $e['length'] >= $lo && $t <= $hi) {
                $out[] = $wall;
            }
            if (($count && $made >= $count) || $t > $hi) {
                break 2;
            }
        }
        if (unix($first + $time, $tz) > $hi) {
            break;
        }
    }
    return $out;
}

// The events that run or start between $lo and $hi, as the watch gets them, sorted.
function events(string $ics, int $lo, int $hi, bool $withAllDay): array
{
    $all = parseCalendar($ics);
    // An event with a RECURRENCE-ID replaces that occurrence of the repeating event with the same UID
    $replaced = [];
    foreach ($all as $e) {
        if ($e['rid'] !== null) {
            $replaced[$e['uid']][$e['rid']] = true;
        }
    }
    $out = [];
    foreach ($all as $e) {
        $allDay = $e['tz'] === null;
        if ($e['cancelled'] || ($allDay && !$withAllDay)) {
            continue;
        }
        $slack = $allDay ? ALLDAY_SLACK : 0;
        $repeats = $e['rule'] && $e['rid'] === null;
        foreach ($repeats ? occurrences($e, $lo - $slack, $hi) : [$e['start']] as $wall) {
            $t = unix($wall, $e['tz']);
            if ($repeats && (isset($e['exdates'][$t]) || isset($replaced[$e['uid']][$t]))) {
                continue;
            }
            $end = $t + $e['length'];
            if ($t <= $hi && $end + $slack >= $lo) {
                $out[] = [$t, $end, (int) $allDay, $e['title'], $e['place'], $e['desc']];
            }
        }
    }
    // By start, then all-day first, then by end
    usort($out, fn($a, $b) => [$a[0], -$a[2], $a[1]] <=> [$b[0], -$b[2], $b[1]]);
    return $out;
}

// -> [status for the watch, calendar text]
function fetch(string $url): array
{
    $testFile = getenv('ICAL_TEST_FEED');
    if ($testFile) {
        return [200, file_get_contents($testFile)];
    }
    $body = '';
    $curl = curl_init($url);
    curl_setopt_array($curl, [
        CURLOPT_FOLLOWLOCATION => true,
        CURLOPT_TIMEOUT => TIMEOUT,
        CURLOPT_HTTPHEADER => ['User-Agent: CalendarGBProxy/1.0', 'Accept: text/calendar'],
        CURLOPT_WRITEFUNCTION => function ($curl, string $chunk) use (&$body) {
            $body .= $chunk;
            return strlen($body) > MAX_BYTES ? 0 : strlen($chunk);  // 0 stops the download
        },
    ]);
    curl_exec($curl);
    $error = curl_errno($curl);
    $status = curl_getinfo($curl, CURLINFO_RESPONSE_CODE);
    return match (true) {
        strlen($body) > MAX_BYTES => [413, ''],
        $error === CURLE_OPERATION_TIMEDOUT => [504, ''],
        $error !== 0 => [502, ''],
        in_array($status, [400, 401, 403, 404, 410]) => [404, ''],
        $status >= 300 => [502, ''],
        // Sent on to a login page: the address was reset or mistyped
        !preg_match(GOOGLE_URL, curl_getinfo($curl, CURLINFO_EFFECTIVE_URL)) => [404, ''],
        default => [200, $body],
    };
}

function holidayUrl(string $country, string $language): ?string
{
    foreach ([__DIR__ . '/holidays.json', __DIR__ . '/../holidays.json'] as $path) {
        if (is_file($path)) {
            $table = json_decode(file_get_contents($path), true);
            [$code, $ownCountry] = $table['languages'][$language] ?? ['en', 'usa'];
            return sprintf(HOLIDAY_URL, $code, $table['countries'][(int) $country - 1] ?? $ownCountry);
        }
    }
    return null;
}

// Observances (Black Friday, the clock change) have a second line in their description, public holidays don't.
function withoutObservances(string $ics): string
{
    $events = preg_split('/(?=BEGIN:VEVENT)/', preg_replace('/\r?\n[ \t]/', '', $ics));
    return implode('', preg_grep('/^DESCRIPTION[^:\n]*:.*\\\\n/m', $events, PREG_GREP_INVERT));
}

// The events that fit in $size bytes of JSON, and the start of the first one left out (0: none).
// The first 3 always go, without their description if that helps. Events with the same start stay together,
// as the next page begins at a start time.
function fitPage(array $events, int $size): array
{
    $page = [];
    $used = 16;
    foreach ($events as $i => $e) {
        $bytes = strlen(json($e)) + 1;
        if ($used + $bytes > $size) {
            if ($i >= 3 && $e[0] !== end($page)[0]) {
                return [$page, $e[0]];
            }
            if ($i < 3) {
                $e[5] = '';
                $bytes = strlen(json($e)) + 1;
            }
        }
        $page[] = $e;
        $used += $bytes;
    }
    return [$page, 0];
}


$query = array_filter($_GET, fn($v) => is_string($v) && $v !== '');

$secret = getenv('PROXY_SECRET') ?: SECRET;
if ($secret !== '' && !hash_equals($secret, $query['t'] ?? '')) {
    reply(403);
}

$now = time();
$start = number($query['s'] ?? null, $now);
$end = number($query['e'] ?? null, $now + 366 * DAY);
$size = min(7000, max(700, intdiv(number($query['mem'] ?? null, 15000), 5)));
$holidays = isset($query['hd']);

if ($holidays) {
    $url = holidayUrl($query['hd'], $query['l'] ?? '');
    if ($url === null) {
        reply(404);
    }
} else {
    $url = trim($query['u'] ?? '');
    if (strlen($url) >= 400 || !preg_match(GOOGLE_URL, $url)) {
        reply(400);
    }
}

[$status, $ics] = fetch($url);
$ics = mb_scrub($ics, 'UTF-8');
if ($status === 200 && stripos(substr($ics, 0, 2000), 'BEGIN:VCALENDAR') === false) {
    $status = 422;
}
if ($status !== 200) {
    reply($status);
}
if ($holidays) {
    $ics = withoutObservances($ics);
}
try {
    $events = events($ics, $start, $end, $holidays || ($query['a'] ?? '1') !== '0');
} catch (Throwable) {
    reply(422);
}

// A first page holds what still runs at the start, a follow-up page what begins from the start on
$followUp = ($query['c'] ?? '') === '1';
$events = array_filter($events, fn($e) => $followUp
    ? $e[0] >= $start && $e[0] < $end
    : $e[0] < $end && $e[1] + ($e[2] ? ALLDAY_SLACK : 0) > $start);
[$page, $next] = fitPage(array_values($events), $size);
reply(200, ['e' => $page, 'x' => $next]);
