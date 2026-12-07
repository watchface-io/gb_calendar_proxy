<?php
/*
 * Calendar - GB: your own proxy, in PHP (8.0 or newer, no packages needed).
 *
 * Put this file on a web server with PHP (holidays.json next to it or one folder up, for holidays) and set its
 * address in the app. The watch asks this script for a part of a Google Calendar, the script fetches the
 * calendar's secret iCal address from Google and answers with the events as a small piece of JSON.
 * See ../PROTOCOL.md; ../python/proxy.py is the reference this file follows.
 *
 * On your own computer:   php -S 127.0.0.1:8080 -q proxy.php
 */

// --- Settings: change these ------------------------------------------------------------------------

// Your own secret. When it is set, a request must carry t=<this>: put ?t=<this> behind the address in the app.
// For example:  const SECRET = 'some-long-word-only-you-know';
// The environment variable PROXY_SECRET, when it is set, is used in place of this.
const SECRET = '';

// (Tests only: the environment variable ICAL_TEST_FEED names a file that is read in place of the address.)

// --- Fixed values: no need to change these ---------------------------------------------------------

const TIMEOUT = 8;                  // seconds to wait for Google
const MAX_BYTES = 8 * 1024 * 1024;  // a bigger calendar is refused (413)
const BYTES_MIN = 700;              // the size of an answer: at least
const BYTES_MAX = 7000;             // at most
const BYTES_DEFAULT = 3000;         // without mem
const MEM_SHARE = 5;                // an answer may take 1/5 of the watch's free memory (mem)
const FIRST = 3;                    // the first events always go, without their description when it is tight
const TEXT_MAX = 40;                // title / location characters
const DESC_MAX = 80;                // description characters
const ALLDAY_SLACK = 14 * 3600;     // an all-day event still runs somewhere on earth this long after its UTC end
const DAY = 86400;

// Only Google's own calendar addresses are ever fetched
const URL = '#^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics$#D';
const HOLIDAY = 'https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics';
const WD = ['MO' => 0, 'TU' => 1, 'WE' => 2, 'TH' => 3, 'FR' => 4, 'SA' => 5, 'SU' => 6];


// v as a whole number between lo and hi, default when it is not a number.
function clamp_int(?string $v, int $lo, int $hi, int $default): int
{
    if ($v === null || !preg_match('/^\s*[+-]?\d+\s*$/', $v)) {
        return $default;
    }
    return max($lo, min($hi, (int) trim($v)));
}


// --- iCal text -> events ---------------------------------------------------------------------------

// Content lines: a line starting with a space or tab continues the one before.
function unfold(string $text): array
{
    $out = [];
    foreach (explode("\n", str_replace(["\r\n", "\r"], "\n", $text)) as $line) {
        $first = substr($line, 0, 1);
        if (($first === ' ' || $first === "\t") && $out) {
            $out[count($out) - 1] .= substr($line, 1);
        } elseif ($line !== '') {
            $out[] = $line;
        }
    }
    return $out;
}

// 'DTSTART;TZID=Europe/Amsterdam:2026...' -> ['DTSTART', ['TZID' => 'Europe/Amsterdam'], '2026...'].
function split_line(string $line): array
{
    $quoted = false;
    $colon = null;
    for ($i = 0; $i < strlen($line); $i++) {
        if ($line[$i] === '"') {
            $quoted = !$quoted;
        } elseif ($line[$i] === ':' && !$quoted) {
            $colon = $i;
            break;
        }
    }
    if ($colon === null) {
        return [strtoupper($line), [], ''];
    }
    $parts = explode(';', substr($line, 0, $colon));
    $params = [];
    foreach (array_slice($parts, 1) as $p) {
        $kv = explode('=', $p, 2);
        $params[strtoupper($kv[0])] = trim($kv[1] ?? '', '"');
    }
    return [strtoupper($parts[0]), $params, substr($line, $colon + 1)];
}

// Unescape and flatten a TEXT value, cut to n characters.
function text(string $v, int $n = TEXT_MAX): string
{
    $v = preg_replace_callback('/\\\\([nN,;\\\\])/', function ($m) {
        return ($m[1] === 'n' || $m[1] === 'N') ? ' ' : $m[1];
    }, $v);
    // The same whitespace as Python's str.split(): Unicode spaces and \x1c-\x1f
    $v = trim(preg_replace('/[\s\x{1c}-\x{1f}]+/u', ' ', $v));
    return mb_strlen($v) <= $n ? $v : rtrim(mb_substr($v, 0, $n - 2), ' ') . '..';
}

// A description as plain text: Google sends HTML for events made on the web.
function plain(string $v): string
{
    $v = preg_replace('~<br\s*/?>|</p>|</li>|</div>~iu', '\\\\n', $v);  // an escaped line break: \n
    $v = preg_replace('/<[^>]{0,300}>/u', '', $v);
    return str_replace("\u{a0}", ' ', html_entity_decode($v, ENT_QUOTES | ENT_HTML5, 'UTF-8'));
}

// The time zone called name, default when there is no name or no such zone.
function zone(string $name, DateTimeZone $default): DateTimeZone
{
    if ($name === '') {
        return $default;
    }
    try {
        return new DateTimeZone($name);
    } catch (Exception $x) {
        return $default;
    }
}

// The UTC time zone.
function utc(): DateTimeZone
{
    static $utc = null;
    return $utc ??= new DateTimeZone('UTC');
}

// A date at 00:00, as a wall-clock time without zone (kept in UTC); an error for a day that does not exist.
function make_day(int $y, int $m, int $d): DateTimeImmutable
{
    if ($y < 1 || $y > 9999 || !checkdate($m, $d, $y)) {
        throw new ValueError('no such day');
    }
    return (new DateTimeImmutable('@0'))->setDate($y, $m, $d);
}

// day + n days; an error past the year 9999, like Python's dates.
function add_days(DateTimeImmutable $day, int $n): DateTimeImmutable
{
    $out = $day->modify(sprintf('%+d days', $n));
    $year = (int) $out->format('Y');
    if ($year < 1 || $year > 9999) {
        throw new ValueError('date out of range');
    }
    return $out;
}

// The number of days in month m.
function days_in_month(int $y, int $m): int
{
    return (int) make_day($y, $m, 1)->format('t');
}

// Day of the week: Monday 0 ... Sunday 6.
function weekday(DateTimeImmutable $day): int
{
    return (int) $day->format('N') - 1;
}

// The day d at the time of day tod ([hour, minute, second]).
function combine(DateTimeImmutable $day, array $tod): DateTimeImmutable
{
    return $day->setTime($tod[0], $tod[1], $tod[2]);
}

// A DATE or DATE-TIME -> [wall-clock time, zone or null for all-day]. UTC times get zone UTC.
function when(array $params, string $value, DateTimeZone $default_tz): array
{
    $value = trim($value);
    if (($params['VALUE'] ?? '') === 'DATE' || mb_strlen($value) === 8) {
        if (!preg_match('/^(\d{4})(\d{2})(\d{2})$/', substr($value, 0, 8), $m)) {
            throw new ValueError('not a date');
        }
        return [make_day((int) $m[1], (int) $m[2], (int) $m[3]), null];
    }
    if (!preg_match('/^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})$/i', substr($value, 0, 15), $m)
        || $m[4] > 23 || $m[5] > 59 || $m[6] > 59) {
        throw new ValueError('not a date and time');
    }
    $d = make_day((int) $m[1], (int) $m[2], (int) $m[3])->setTime((int) $m[4], (int) $m[5], (int) $m[6]);
    if (str_ends_with($value, 'Z')) {
        return [$d, utc()];
    }
    return [$d, zone($params['TZID'] ?? '', $default_tz)];
}

// The UTC offset of zone tz at epoch second t.
function offset(DateTimeZone $tz, int $t): int
{
    return $tz->getOffset(new DateTimeImmutable('@' . $t));
}

// Wall-clock time in tz -> epoch seconds. All-day (tz null): as UTC. A time that the clock skips or shows
// twice on a clock change day gets the offset from before the change, like Python's zoneinfo.
function epoch(DateTimeImmutable $d, ?DateTimeZone $tz): int
{
    $t = $d->getTimestamp();  // the wall clock read as UTC
    if ($tz === null) {
        return $t;
    }
    $before = offset($tz, $t - DAY);
    $a = $t - $before;
    if (offset($tz, $a) === $before) {
        return $a;
    }
    $b = $t - offset($tz, $a);
    return offset($tz, $b) === offset($tz, $a) ? $b : $a;
}

// -> [events, calendar zone]. An event: array with start, end, tz, uid, rrule, exdates, rid, title, loc, desc, len.
function parse(string $ics): array
{
    $lines = unfold($ics);
    $cal_tz = utc();
    foreach ($lines as $ln) {
        if (str_starts_with(strtoupper($ln), 'X-WR-TIMEZONE:')) {
            $cal_tz = zone(trim(explode(':', $ln, 2)[1]), utc());
            break;
        }
    }
    $events = [];
    $ev = null;
    foreach ($lines as $ln) {
        [$name, $params, $value] = split_line($ln);
        if ($name === 'BEGIN') {
            if (strtoupper($value) === 'VEVENT' && $ev === null) {
                $ev = ['raw' => [], 'depth' => 0];
            } elseif ($ev !== null) {
                $ev['depth']++;  // VALARM inside
            }
            continue;
        }
        if ($name === 'END') {
            if ($ev !== null) {
                if ($ev['depth'] > 0) {
                    $ev['depth']--;
                } elseif (strtoupper($value) === 'VEVENT') {
                    $e = one_event($ev['raw'], $cal_tz);
                    if ($e !== null) {
                        $events[] = $e;
                    }
                    $ev = null;
                }
            }
            continue;
        }
        if ($ev !== null && $ev['depth'] === 0) {
            $ev['raw'][] = [$name, $params, $value];
        }
    }
    return [$events, $cal_tz];
}

// The content lines of one VEVENT -> an event, null when it has no usable start.
function one_event(array $raw, DateTimeZone $cal_tz): ?array
{
    $e = ['uid' => '', 'rrule' => [], 'exdates' => [], 'rid' => null, 'title' => '', 'loc' => '', 'desc' => '',
          'end' => null, 'dur' => null, 'cancelled' => false];
    $start = null;
    try {
        foreach ($raw as [$name, $params, $value]) {
            if ($name === 'DTSTART') {
                $start = when($params, $value, $cal_tz);
            } elseif ($name === 'DTEND') {
                $e['end'] = when($params, $value, $cal_tz);
            } elseif ($name === 'DURATION') {
                $e['dur'] = duration($value);
            } elseif ($name === 'UID') {
                $e['uid'] = $value;
            } elseif ($name === 'RRULE') {
                $e['rrule'] = [];
                foreach (explode(';', strtoupper($value)) as $p) {
                    if (str_contains($p, '=')) {
                        [$k, $v] = explode('=', $p, 2);
                        $e['rrule'][$k] = $v;
                    }
                }
            } elseif ($name === 'EXDATE') {
                foreach (explode(',', $value) as $v) {
                    [$d, $tz] = when($params, $v, $cal_tz);
                    $e['exdates'][epoch($d, $tz)] = true;
                }
            } elseif ($name === 'RECURRENCE-ID') {
                [$d, $tz] = when($params, $value, $cal_tz);
                $e['rid'] = epoch($d, $tz);
            } elseif ($name === 'SUMMARY') {
                $e['title'] = text($value);
            } elseif ($name === 'LOCATION') {
                $e['loc'] = text($value);
            } elseif ($name === 'DESCRIPTION') {
                $e['desc'] = text(plain($value), DESC_MAX);
            } elseif ($name === 'STATUS' && strtoupper($value) === 'CANCELLED') {
                $e['cancelled'] = true;
            }
        }
    } catch (ValueError $x) {
        return null;
    }
    if ($start === null) {
        return null;
    }
    [$e['start'], $e['tz']] = $start;
    // Length in seconds: wall clock for local times (a 9-10 meeting stays 9-10 across a clock change)
    if ($e['end'] !== null) {
        if ($e['end'][1] === null || $e['tz'] === null) {
            $e['len'] = $e['end'][0]->getTimestamp() - $e['start']->getTimestamp();
        } else {
            $e['len'] = epoch($e['end'][0], $e['end'][1]) - epoch($e['start'], $e['tz']);
        }
    } elseif ($e['dur'] !== null) {
        $e['len'] = $e['dur'];
    } else {
        $e['len'] = $e['tz'] === null ? 86400 : 0;
    }
    if ($e['len'] < 0) {
        $e['len'] = 0;
    }
    return $e;
}

// A DURATION ('PT1H30M') in seconds, 0 when it is not one.
function duration(string $v): int
{
    if (!preg_match('/^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$/',
        strtoupper(trim($v)), $m)) {
        return 0;
    }
    $n = array_map('intval', array_pad(array_slice($m, 2), 5, '0'));
    return ($n[0] * 7 + $n[1]) * 86400 + $n[2] * 3600 + $n[3] * 60 + $n[4];
}


// --- Repeating events ------------------------------------------------------------------------------

// BYDAY as a list of [position (0 for none), weekday].
function byday(array $rule): array
{
    $out = [];
    foreach (explode(',', $rule['BYDAY'] ?? '') as $p) {
        if (preg_match('/^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$/', $p, $m)) {
            $out[] = [$m[1] !== '' ? (int) $m[1] : 0, WD[$m[2]]];
        }
    }
    return $out;
}

// A rule part as a list of whole numbers ('1,-1' -> [1, -1]).
function ints(array $rule, string $key): array
{
    $out = [];
    foreach (explode(',', $rule[$key] ?? '') as $p) {
        if (preg_match('/^\s*[+-]?\d+\s*$/', $p)) {
            $out[] = (int) trim($p);
        }
    }
    return $out;
}

// Days of month m that match (BYDAY with or without a position, BYMONTHDAY), sorted.
function month_days(int $y, int $m, array $byday, array $bymonthday, int $start_day): array
{
    $last = days_in_month($y, $m);
    $days = null;
    if ($bymonthday) {
        $days = [];
        foreach ($bymonthday as $d) {
            $d = $d > 0 ? $d : $last + 1 + $d;
            if (1 <= $d && $d <= $last) {
                $days[$d] = $d;
            }
        }
    }
    if ($byday) {
        $hit = [];
        foreach ($byday as [$pos, $wd]) {
            $same = [];
            for ($d = 1; $d <= $last; $d++) {
                if (weekday(make_day($y, $m, $d)) === $wd) {
                    $same[] = $d;
                }
            }
            if ($pos === 0) {
                foreach ($same as $d) {
                    $hit[$d] = $d;
                }
            } elseif (-count($same) <= $pos && $pos <= count($same)) {
                $d = $pos > 0 ? $same[$pos - 1] : $same[count($same) + $pos];
                $hit[$d] = $d;
            }
        }
        $days = $days === null ? $hit : array_intersect_key($days, $hit);
    }
    if ($days === null) {
        $days = $start_day <= $last ? [$start_day] : [];
    }
    $days = array_values($days);
    sort($days);
    return $days;
}

// The days that BYSETPOS picks out of items (all of them without BYSETPOS).
function setpos(array $items, array $rule): array
{
    $pos = ints($rule, 'BYSETPOS');
    if (!$pos) {
        return $items;
    }
    $n = count($items);
    $out = [];
    foreach ($pos as $p) {
        if (1 <= $p && $p <= $n) {
            $item = $items[$p - 1];
        } elseif (-$n <= $p && $p <= -1) {
            $item = $items[$n + $p];
        } else {
            continue;
        }
        $out[$item->getTimestamp()] = $item;  // each day once, sorted
    }
    ksort($out);
    return array_values($out);
}

// Start times (wall clock, in the event's zone) of a repeating event whose occurrence may overlap [lo, hi] (epoch).
function occurrences(array $e, int $lo, int $hi): array
{
    $rule = $e['rrule'];
    $start = $e['start'];
    $tz = $e['tz'];
    $freq = $rule['FREQ'] ?? null;
    $interval = max(1, clamp_int($rule['INTERVAL'] ?? null, 1, 10000, 1));
    $count = clamp_int($rule['COUNT'] ?? null, 1, 100000, 0);
    $until = null;
    if (($rule['UNTIL'] ?? '') !== '') {
        try {
            [$d, $utz] = when([], $rule['UNTIL'], $tz ?? utc());
            // A date-only UNTIL includes that whole day
            $until = epoch($d, $utz ?? $tz ?? utc()) + ($utz === null ? 86399 : 0);
        } catch (ValueError $x) {
            $until = null;
        }
    }
    $byday = byday($rule);
    $bymonthday = ints($rule, 'BYMONTHDAY');
    $bymonth = ints($rule, 'BYMONTH');
    $wkst = WD[$rule['WKST'] ?? 'MO'] ?? 0;
    $tod = [(int) $start->format('G'), (int) $start->format('i'), (int) $start->format('s')];
    $out = [];
    $made = 0;

    // One candidate day: false when the rule is over.
    $emit = function (DateTimeImmutable $day) use (&$out, &$made, $start, $tz, $tod, $until, $count, $lo, $hi, $e) {
        $d = combine($day, $tod);
        if ($d < $start) {
            return true;
        }
        $t = epoch($d, $tz);
        if ($until !== null && $t > $until) {
            return false;
        }
        $made++;
        if ($t + $e['len'] >= $lo && $t <= $hi) {
            $out[] = $d;
        }
        if ($count && $made >= $count) {
            return false;
        }
        return $t <= $hi;
    };
    // All candidate days in turn: false as soon as the rule is over.
    $emit_all = function (array $days) use ($emit) {
        foreach ($days as $day) {
            if (!$emit($day)) {
                return false;
            }
        }
        return true;
    };

    $day0 = combine($start, [0, 0, 0]);
    $y0 = (int) $day0->format('Y');
    $m0 = (int) $day0->format('n');
    $d0 = (int) $day0->format('j');
    // Without COUNT the past can be skipped: jump whole periods to just before lo
    $skip = 0;
    if (!$count) {
        $gap = $lo - $e['len'] - epoch($start, $tz);
        if ($gap > 0) {
            $per = ['DAILY' => 86400, 'WEEKLY' => 7 * 86400, 'MONTHLY' => 31 * 86400, 'YEARLY' => 366 * 86400][$freq] ?? 0;
            if ($per) {
                $skip = max(0, intdiv($gap, $per * $interval) - 1);
            }
        }
    }
    $n = $skip;
    for ($steps = 0; $steps < 20000; $steps++) {
        if ($freq === 'DAILY') {
            $day = add_days($day0, $n * $interval);
            $ok = (!$byday || in_array(weekday($day), array_column($byday, 1), true))
                && (!$bymonth || in_array((int) $day->format('n'), $bymonth, true))
                && (!$bymonthday || in_array((int) $day->format('j'), $bymonthday, true));
            if ($ok && !$emit($day)) {
                break;
            }
            if (!$ok && epoch(combine($day, $tod), $tz) > $hi) {
                break;
            }
        } elseif ($freq === 'WEEKLY') {
            $week = add_days(add_days($day0, -((weekday($day0) - $wkst + 7) % 7)), 7 * $n * $interval);
            $wds = [];
            foreach ($byday as [$pos, $w]) {
                $wds[] = ($w - $wkst + 7) % 7;
            }
            if (!$byday) {
                $wds[] = (weekday($day0) - $wkst + 7) % 7;
            }
            sort($wds);
            $days = [];
            foreach ($wds as $w) {
                $day = add_days($week, $w);
                if (!$bymonth || in_array((int) $day->format('n'), $bymonth, true)) {
                    $days[] = $day;
                }
            }
            if (!$emit_all(setpos($days, $rule))) {
                break;
            }
            if (epoch(combine($week, $tod), $tz) > $hi) {
                break;
            }
        } elseif ($freq === 'MONTHLY') {
            $mi = $y0 * 12 + $m0 - 1 + $n * $interval;
            $y = intdiv($mi, 12);
            $m = $mi % 12 + 1;
            $days = [];
            if (!$bymonth || in_array($m, $bymonth, true)) {
                foreach (month_days($y, $m, $byday, $bymonthday, $d0) as $d) {
                    $days[] = make_day($y, $m, $d);
                }
            }
            if (!$emit_all(setpos($days, $rule))) {
                break;
            }
            if (epoch(make_day($y, $m, 1), $tz) > $hi) {
                break;
            }
        } elseif ($freq === 'YEARLY') {
            $y = $y0 + $n * $interval;
            if ($y > 9000) {
                break;
            }
            $days = [];
            foreach ($bymonth ?: [$m0] as $m) {
                if ($byday || $bymonthday || $bymonth) {
                    // BYDAY with a position and no BYMONTH counts within the year; rare, treated per start month
                    foreach (month_days($y, $m, $byday, $bymonthday, $d0) as $d) {
                        $days[] = make_day($y, $m, $d);
                    }
                } elseif ($d0 <= days_in_month($y, $m)) {
                    $days[] = make_day($y, $m, $d0);
                }
            }
            sort($days);  // dates compare by time
            if (!$emit_all(setpos($days, $rule))) {
                break;
            }
            if (epoch(make_day($y, 1, 1), $tz) > $hi) {
                break;
            }
        } else {
            break;
        }
        $n++;
    }
    return $out;
}

// All events that run or start between lo and hi (epoch), by start.
function events(string $ics, int $lo, int $hi, bool $allday): array
{
    [$evs] = parse($ics);
    // Changed single occurrences replace the one the rule gives: [uid][original start]
    $moved = [];
    foreach ($evs as $e) {
        if ($e['rid'] !== null) {
            $moved[$e['uid']][$e['rid']] = true;
        }
    }
    $out = [];
    foreach ($evs as $e) {
        $ad = $e['tz'] === null;
        if (($ad && !$allday) || $e['cancelled']) {
            continue;
        }
        $slack = $ad ? ALLDAY_SLACK : 0;
        $repeats = $e['rrule'] && $e['rid'] === null;
        $starts = $repeats ? occurrences($e, $lo - $slack, $hi) : [$e['start']];
        foreach ($starts as $s) {
            $t = epoch($s, $e['tz']);
            if ($repeats && (isset($e['exdates'][$t]) || isset($moved[$e['uid']][$t]))) {
                continue;
            }
            $end = $t + $e['len'];
            if ($t > $hi || $end + $slack <= $lo) {
                continue;
            }
            $out[] = [$t, $end, $ad ? 1 : 0, $e['title'], $e['loc'], $e['desc']];
        }
    }
    // By start, then all-day first, then by end (usort keeps the order of equal ones)
    usort($out, function ($a, $b) {
        return [$a[0], -$a[2], $a[1]] <=> [$b[0], -$b[2], $b[1]];
    });
    return $out;
}


// --- Fetching --------------------------------------------------------------------------------------

// -> [status, text]: 200 and the calendar, or the status for the watch (404 address refused,
// 413 too big, 502 Google down, 504 too slow).
function fetch(string $url): array
{
    $test = getenv('ICAL_TEST_FEED');
    if ($test !== false && $test !== '') {
        return [200, as_utf8(file_get_contents($test))];
    }
    [$code, $final, $body, $problem] = function_exists('curl_init') ? get_with_curl($url) : get_with_stream($url);
    if ($problem === 'timeout') {
        return [504, ''];
    }
    if ($problem === 'failed') {
        return [502, ''];
    }
    if ($code < 200 || $code >= 300) {
        return [in_array($code, [400, 401, 403, 404, 410], true) ? 404 : 502, ''];
    }
    if ($problem === 'too big') {
        return [413, ''];
    }
    // Sent on to another page (a login page): not a calendar
    if (!preg_match(URL, $final)) {
        return [404, ''];
    }
    return [200, as_utf8($body)];
}

// Text as valid UTF-8: a broken byte becomes U+FFFD.
function as_utf8(string $s): string
{
    mb_substitute_character(0xFFFD);
    return mb_scrub($s, 'UTF-8');
}

// GET with curl -> [HTTP status, address after redirects, body, problem: '', 'timeout', 'failed' or 'too big'].
function get_with_curl(string $url): array
{
    $body = '';
    $too_big = false;
    $ch = curl_init($url);
    curl_setopt_array($ch, [
        CURLOPT_FOLLOWLOCATION => true,
        CURLOPT_MAXREDIRS => 10,
        CURLOPT_PROTOCOLS => CURLPROTO_HTTPS | CURLPROTO_HTTP,
        CURLOPT_REDIR_PROTOCOLS => CURLPROTO_HTTPS | CURLPROTO_HTTP,
        CURLOPT_CONNECTTIMEOUT => TIMEOUT,
        CURLOPT_TIMEOUT => TIMEOUT,
        CURLOPT_HTTPHEADER => ['User-Agent: CalendarGBProxy/1.0', 'Accept: text/calendar'],
        CURLOPT_WRITEFUNCTION => function ($ch, string $chunk) use (&$body, &$too_big) {
            $body .= $chunk;
            if (strlen($body) > MAX_BYTES) {
                $too_big = true;
                return 0;  // stops the transfer
            }
            return strlen($chunk);
        },
    ]);
    curl_exec($ch);
    $errno = curl_errno($ch);
    $code = (int) curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
    $final = (string) curl_getinfo($ch, CURLINFO_EFFECTIVE_URL);
    if ($too_big) {
        return [$code, $final, '', 'too big'];
    }
    if ($errno === CURLE_OPERATION_TIMEDOUT) {
        return [$code, $final, '', 'timeout'];
    }
    if ($errno !== 0) {
        return [$code, $final, '', 'failed'];
    }
    return [$code, $final, $body, ''];
}

// GET without curl (allow_url_fopen) -> the same as get_with_curl.
function get_with_stream(string $url): array
{
    $context = stream_context_create(['http' => [
        'method' => 'GET',
        'header' => "User-Agent: CalendarGBProxy/1.0\r\nAccept: text/calendar\r\n",
        'timeout' => TIMEOUT,
        'follow_location' => 1,
        'max_redirects' => 10,
        'ignore_errors' => true,  // also give the status and body of an error answer
    ]]);
    $fp = @fopen($url, 'rb', false, $context);
    if ($fp === false) {
        return [0, $url, '', 'failed'];
    }
    $body = stream_get_contents($fp, MAX_BYTES + 1);
    $meta = stream_get_meta_data($fp);
    fclose($fp);
    // The headers of every answer, redirects included: the last status, and where the Location headers lead
    $code = 0;
    $final = $url;
    foreach ($meta['wrapper_data'] ?? [] as $line) {
        if (preg_match('#^HTTP/\S+\s+(\d{3})#i', $line, $m)) {
            $code = (int) $m[1];
        } elseif (preg_match('#^Location:\s*(\S+)#i', $line, $m)) {
            $final = absolute($m[1], $final);
        }
    }
    if ($meta['timed_out']) {
        return [$code, $final, '', 'timeout'];
    }
    if ($body === false) {
        return [$code, $final, '', 'failed'];
    }
    if (strlen($body) > MAX_BYTES) {
        return [$code, $final, '', 'too big'];
    }
    return [$code, $final, $body, ''];
}

// A Location header as a full address, against the address it came from.
function absolute(string $location, string $from): string
{
    if (str_starts_with($location, '/') && !str_starts_with($location, '//')
        && preg_match('#^https?://[^/]+#i', $from, $m)) {
        return $m[0] . $location;
    }
    return $location;
}


// --- Holidays --------------------------------------------------------------------------------------

// The address of Google's public holiday calendar for the app's country and language numbers, null
// without holidays.json (next to this script or one folder up).
function holiday_url(?string $country, ?string $lang): ?string
{
    foreach ([__DIR__ . '/holidays.json', __DIR__ . '/../holidays.json'] as $path) {
        if (file_exists($path)) {
            $table = json_decode(file_get_contents($path), true, 16, JSON_THROW_ON_ERROR);
            [$code, $own] = $table['languages'][(string) clamp_int($lang, 0, 1 << 30, 0)] ?? ['en', 'usa'];
            $c = clamp_int($country, 0, count($table['countries']), 0);
            return sprintf(HOLIDAY, $code, $c ? $table['countries'][$c - 1] : $own);
        }
    }
    return null;
}

// The holiday calendar without its observances (Black Friday, the clock change): their description
// has a second line, a public holiday's has one.
function no_observances(string $ics): string
{
    $parts = preg_split('/(?=BEGIN:VEVENT)/', preg_replace('/\r?\n[ \t]/', '', $ics));
    $out = '';
    foreach ($parts as $x) {
        if (!preg_match('/^DESCRIPTION[^:\n]*:.*\\\\n/m', $x)) {
            $out .= $x;
        }
    }
    return $out;
}


// --- One request -----------------------------------------------------------------------------------

// -> [the first events that fit in size bytes of JSON, the start of the first one left out or 0].
// The first FIRST always go, without description when that helps. Events with the same start stay
// together, so the next page can go on from that start.
function trim_to_size(array $ev, int $size): array
{
    $out = [];
    $used = 16;
    foreach ($ev as $i => $e) {
        $b = strlen(to_json($e)) + 1;
        if ($used + $b > $size) {
            if ($i >= FIRST && $e[0] !== $out[count($out) - 1][0]) {
                return [$out, $e[0]];
            }
            if ($i < FIRST) {
                $e[5] = '';
                $b = strlen(to_json($e)) + 1;
            }
        }
        $out[] = $e;
        $used += $b;
    }
    return [$out, 0];
}

// Compact JSON with UTF-8 and slashes as they are: its size in bytes decides the pages.
function to_json($v): string
{
    return json_encode($v, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_LINE_TERMINATORS
        | JSON_INVALID_UTF8_SUBSTITUTE);
}

// One request (q: the query) -> [status, body].
function answer(array $q): array
{
    $secret = getenv('PROXY_SECRET');
    if ($secret === false || $secret === '') {
        $secret = SECRET;
    }
    if ($secret !== '' && !hash_equals($secret, $q['t'] ?? '')) {
        return [403, '{"err":403}'];
    }
    $now = time();
    $start = clamp_int($q['s'] ?? null, 0, 1 << 40, $now);
    $end = clamp_int($q['e'] ?? null, 0, 1 << 40, $now + 366 * DAY);
    $follow_up = ($q['c'] ?? '') === '1';
    $allday = ($q['a'] ?? '1') !== '0';
    $size = intdiv(clamp_int($q['mem'] ?? null, 0, 1 << 30, BYTES_DEFAULT * MEM_SHARE), MEM_SHARE);
    $size = max(BYTES_MIN, min(BYTES_MAX, $size));

    if (isset($q['hd'])) {
        $url = holiday_url($q['hd'], $q['l'] ?? null);
        $allday = true;
        if ($url === null) {
            return [404, '{"err":404}'];
        }
    } else {
        $url = trim($q['u'] ?? '');
        if (!preg_match(URL, $url) || strlen($url) >= 400) {
            return [400, '{"err":400}'];
        }
    }

    [$status, $ics] = fetch($url);
    if ($status === 200 && !str_contains(strtoupper(mb_substr($ics, 0, 2000)), 'BEGIN:VCALENDAR')) {
        $status = 422;
    }
    if ($status !== 200) {
        return [$status, to_json(['err' => $status])];
    }
    if (isset($q['hd'])) {
        $ics = no_observances($ics);
    }
    try {
        $ev = events($ics, $start, $end, $allday);
    } catch (Throwable $x) {
        return [422, '{"err":422}'];
    }
    // A first page: what runs at start or begins after it. A follow-up page: what begins from start on
    $page = [];
    foreach ($ev as $e) {
        if ($follow_up ? ($start <= $e[0] && $e[0] < $end) : ($e[0] < $end && $e[1] + ($e[2] ? ALLDAY_SLACK : 0) > $start)) {
            $page[] = $e;
        }
    }
    [$part, $next] = trim_to_size($page, $size);
    return [200, to_json(['e' => $part, 'x' => $next])];
}


// --- The page request ------------------------------------------------------------------------------

// No error text in the answer or the log: the request holds the secret calendar address
ini_set('display_errors', '0');
ini_set('log_errors', '0');
ini_set('zlib.output_compression', '0');

// Like the Python proxy: a parameter without a value counts as missing
$query = [];
foreach ($_GET as $key => $value) {
    if (is_string($value) && $value !== '') {
        $query[$key] = $value;
    }
}
try {
    [$status, $body] = answer($query);
} catch (Throwable $x) {
    [$status, $body] = [500, '{"err":500}'];
}
http_response_code($status);
header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');
header('Content-Length: ' . strlen($body));
echo $body;
