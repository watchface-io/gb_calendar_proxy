// Calendar - GB: the shared core of the JavaScript proxy (server.mjs for Node, worker.mjs for Cloudflare).
//
// A port of ../python/proxy.py, which is the reference: same steps, same names, same answers. See ../PROTOCOL.md.
// Only standard web APIs are used here (fetch, AbortController, TextEncoder, Intl), no Node and no packages.

const TIMEOUT = 8000;                    // milliseconds to wait for Google
const MAX_BYTES = 8 * 1024 * 1024;       // a bigger calendar is refused (413)
const BYTES_MIN = 700, BYTES_MAX = 7000, BYTES_DEFAULT = 3000;  // the size of an answer
const MEM_SHARE = 5;                     // an answer may take 1/5 of the watch's free memory (mem)
const FIRST = 3;                         // the first events always go, without their description when it is tight
const TEXT_MAX = 40;                     // title / location characters
const DESC_MAX = 80;                     // description characters
const ALLDAY_SLACK = 14 * 3600;          // an all-day event still runs somewhere on earth this long after its UTC end
const DAY = 86400;
const UTC = "UTC";

// Only Google's own calendar addresses are ever fetched
const URL_OK = /^https:\/\/calendar\.google\.com\/calendar\/ical\/[A-Za-z0-9%._@~+\-]+\/[A-Za-z0-9\-]+\/[a-z]+\.ics$/;
const WD = { MO: 0, TU: 1, WE: 2, TH: 3, FR: 4, SA: 5, SU: 6 };

// The characters Python counts as white space (str.split, str.strip, int)
const SPACE = "\\t\\n\\v\\f\\r\\x1c-\\x1f \\x85\\xa0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000";
const SPACES = new RegExp(`[${SPACE}]+`, "g");
const EDGE_SPACES = new RegExp(`^[${SPACE}]+|[${SPACE}]+$`, "g");

// Text without white space at both ends, as Python's str.strip()
function strip(v) {
  return v.replace(EDGE_SPACES, "");
}

// A whole number from a text, as Python's int(): spaces around, a sign, _ between digits; null when it is not one
function toInt(v) {
  if (v === undefined || v === null) return null;
  const s = strip(String(v));
  if (!/^[+-]?\d+(_\d+)*$/.test(s)) return null;
  return Number(s.replace(/_/g, ""));
}

// v as a whole number between lo and hi, default when it is not a number
export function clamp(v, lo, hi, dflt) {
  const n = toInt(v);
  return n === null ? dflt : Math.max(lo, Math.min(hi, n));
}

// The remainder that is never negative, as Python's %
function mod(a, b) {
  return ((a % b) + b) % b;
}

// --- Dates and times ---------------------------------------------------------------------------------
//
// A "naive" date-time (a wall-clock time without a zone) is kept as the seconds since 1970 it would be in UTC.
// A day is the naive time of its midnight. Python's datetime only goes from year 1 to 9999: the same limit here.

// Naive seconds of y-m-d h:mi:s (m 1-12); an error outside the years 1-9999
function naive(y, m, d, h = 0, mi = 0, s = 0) {
  if (y < 1 || y > 9999) throw new RangeError("year out of range");
  const t = new Date(0);
  t.setUTCFullYear(y, m - 1, d);
  t.setUTCHours(h, mi, s);
  return t.getTime() / 1000;
}

// The parts of a naive time: year, month (1-12), day, weekday (Monday 0)
function parts(t) {
  const d = new Date(t * 1000);
  return { y: d.getUTCFullYear(), m: d.getUTCMonth() + 1, d: d.getUTCDate(), wd: mod(d.getUTCDay() - 1, 7) };
}

// A day plus n days; an error past the years 1-9999, as Python's date arithmetic
function addDays(day, n) {
  const t = day + n * DAY;
  if (t < naive(1, 1, 1) || t > naive(9999, 12, 31)) throw new RangeError("date out of range");
  return t;
}

// The number of days in month m of year y; an error for a month that does not exist
function monthLength(y, m) {
  if (!(m >= 1 && m <= 12)) throw new RangeError("bad month");
  const t = new Date(0);
  t.setUTCFullYear(y, m, 0);
  return t.getUTCDate();
}

const formatters = new Map();
// Answers already worked out by offsetAt and epoch, as Intl is slow. Emptied when it gets big
const known = new Map();

// The answer for key from known, else work() and remember it
function remember(key, work) {
  if (!known.has(key)) {
    if (known.size >= 100000) known.clear();
    known.set(key, work());
  }
  return known.get(key);
}

// The offset from UTC in seconds of zone tz at the moment t (epoch seconds)
function offsetAt(tz, t) {
  return remember(`offset ${tz} ${t}`, () => offsetFromIntl(tz, t));
}

// offsetAt, worked out with Intl: the wall-clock time in tz at t, minus t
function offsetFromIntl(tz, t) {
  if (!formatters.has(tz)) {
    formatters.set(tz, new Intl.DateTimeFormat("en-US", {
      timeZone: tz, hourCycle: "h23",
      year: "numeric", month: "numeric", day: "numeric", hour: "numeric", minute: "numeric", second: "numeric",
    }));
  }
  const p = {};
  for (const x of formatters.get(tz).formatToParts(new Date(t * 1000))) p[x.type] = Number(x.value);
  const d = new Date(0);
  d.setUTCFullYear(p.year, p.month - 1, p.day);
  d.setUTCHours(p.hour, p.minute, p.second);
  return d.getTime() / 1000 - t;
}

// A wall-clock time w (naive) in zone tz -> epoch seconds, as Python's zoneinfo with fold=0: a time that comes twice
// when the clock goes back is the first one, a time skipped when the clock goes forward uses the offset from before
export function localToEpoch(w, tz) {
  const before = offsetAt(tz, w - DAY), after = offsetAt(tz, w + DAY);
  if (before === after) return w - before;  // no clock change near w
  const first = w - before, second = w - after;
  if (offsetAt(tz, first) === before) return first;
  if (offsetAt(tz, second) === after) return second;
  return first;  // in the hour that is skipped
}

// A zone name -> the zone, default when it is empty or unknown
function zone(name, dflt) {
  if (!name) return dflt;
  if (/^[+-]/.test(name)) return dflt;  // "+01:00" is no zone name for Python either
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: name });
    return name;
  } catch {
    return dflt;
  }
}

// A DATE or DATE-TIME -> [naive local time, tz or null for all-day]. UTC times get tz UTC
export function when(params, value, defaultTz) {
  value = strip(value);
  if (params.VALUE === "DATE" || [...value].length === 8) {
    const m = /^(\d{4})(\d{2})(\d{2})$/.exec(value.slice(0, 8));
    if (!m) throw new RangeError("bad date");
    return [checkedNaive(+m[1], +m[2], +m[3], 0, 0, 0), null];
  }
  const m = /^(\d{4})(\d{2})(\d{2})[Tt](\d{2})(\d{2})(\d{2})$/.exec(value.slice(0, 15));
  if (!m) throw new RangeError("bad date-time");
  const d = checkedNaive(+m[1], +m[2], +m[3], +m[4], +m[5], +m[6]);
  if (value.endsWith("Z")) return [d, UTC];
  return [d, zone(params.TZID, defaultTz)];
}

// naive() for a date that was written down: an error when a part is out of range (month 13, 31 April, 25:00)
function checkedNaive(y, m, d, h, mi, s) {
  if (m < 1 || m > 12 || d < 1 || d > monthLength(y, m) || h > 23 || mi > 59 || s > 59) {
    throw new RangeError("bad date");
  }
  return naive(y, m, d, h, mi, s);
}

// Naive local time in tz -> epoch seconds. All-day (tz null): as UTC
export function epoch(d, tz) {
  if (!tz || tz === UTC) return d;
  return remember(`epoch ${tz} ${d}`, () => localToEpoch(d, tz));
}

// --- iCal text -> events -----------------------------------------------------------------------------

// Content lines: a line starting with a space or tab continues the one before
export function unfold(text) {
  const out = [];
  for (const line of text.replace(/\r\n/g, "\n").replace(/\r/g, "\n").split("\n")) {
    if ((line[0] === " " || line[0] === "\t") && out.length) {
      out[out.length - 1] += line.slice(1);
    } else if (line) {
      out.push(line);
    }
  }
  return out;
}

// 'DTSTART;TZID=Europe/Amsterdam:2026...' -> ['DTSTART', {TZID: 'Europe/Amsterdam'}, '2026...']
export function splitLine(line) {
  let q = false, colon = -1;
  for (let i = 0; i < line.length; i++) {
    if (line[i] === '"') {
      q = !q;
    } else if (line[i] === ":" && !q) {
      colon = i;
      break;
    }
  }
  if (colon < 0) return [line.toUpperCase(), {}, ""];
  const parts = line.slice(0, colon).split(";");
  const params = {};
  for (const p of parts.slice(1)) {
    const eq = p.indexOf("=");
    const k = eq < 0 ? p : p.slice(0, eq), v = eq < 0 ? "" : p.slice(eq + 1);
    params[k.toUpperCase()] = v.replace(/^"+|"+$/g, "");
  }
  return [parts[0].toUpperCase(), params, line.slice(colon + 1)];
}

// Unescape and flatten a TEXT value, cut to n characters
export function text(v, n = TEXT_MAX) {
  v = v.replace(/\\([nN,;\\])/g, (_, c) => (c === "n" || c === "N" ? " " : c));
  v = v.split(SPACES).filter((w) => w).join(" ");
  const chars = [...v];  // characters, not UTF-16 halves
  return chars.length <= n ? v : chars.slice(0, n - 2).join("").replace(/ +$/, "") + "..";
}

const LINE_TAGS = new RegExp(`<br[${SPACE}]*/?>|</p>|</li>|</div>`, "gi");  // tags that end a line

// A description as plain text: Google sends HTML for events made on the web
export function plain(v) {
  v = v.replace(LINE_TAGS, "\n");
  v = v.replace(/<[^>]{0,300}>/g, "");
  return unescapeHtml(v).replace(/\xa0/g, " ");
}

// HTML character references, as Python's html.unescape. Named ones: the Latin-1 ones (which also count without
// ";", as in HTML) and some common others. A name that is not here stays as written (Python knows all 2231)
const LATIN1 = ("nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn sup2 sup3 " +
  "acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave Aacute Acirc Atilde Auml Aring " +
  "AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times " +
  "Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig agrave aacute acirc atilde auml aring aelig ccedil egrave " +
  "eacute ecirc euml igrave iacute icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave " +
  "uacute ucirc uuml yacute thorn yuml").split(" ");  // U+00A0 to U+00FF in order
const NAMED = { amp: "&", lt: "<", gt: ">", quot: '"', AMP: "&", LT: "<", GT: ">", QUOT: '"', COPY: "©", REG: "®" };
LATIN1.forEach((name, i) => (NAMED[name] = String.fromCharCode(0xa0 + i)));
const LEGACY = new Set(Object.keys(NAMED));  // the names above also count without ";"
Object.assign(NAMED, {
  apos: "'", euro: "€", trade: "™", bull: "•", hellip: "…", ndash: "–", mdash: "—", lsquo: "‘", rsquo: "’",
  sbquo: "‚", ldquo: "“", rdquo: "”", bdquo: "„", lsaquo: "‹", rsaquo: "›", dagger: "†", Dagger: "‡", permil: "‰",
  ensp: "\u2002", emsp: "\u2003", thinsp: "\u2009",
});
// &#128; to &#159; mean the Windows-1252 characters
const CP1252 = "€\x81‚ƒ„…†‡ˆ‰Š‹Œ\x8dŽ\x8f" +
  "\x90‘’“”•–—˜™š›œ\x9džŸ";

// One named reference without its "&" ("amp;" or "amp") -> its character, undefined when unknown
function named(s) {
  if (s.endsWith(";")) return Object.hasOwn(NAMED, s.slice(0, -1)) ? NAMED[s.slice(0, -1)] : undefined;
  return LEGACY.has(s) ? NAMED[s] : undefined;
}

// One numeric reference ("#38;", "#x26") -> its character, by the HTML rules for bad numbers
function numeric(s) {
  const digits = s.replace(/;$/, "");
  const num = digits[1] === "x" || digits[1] === "X" ? parseInt(digits.slice(2), 16) : parseInt(digits.slice(1), 10);
  if (num === 0) return "\ufffd";
  if (num === 0x0d) return "\r";
  if (num >= 0x80 && num <= 0x9f) return CP1252[num - 0x80];
  if ((num >= 0xd800 && num <= 0xdfff) || num > 0x10ffff) return "\ufffd";
  if ((num >= 0x1 && num <= 0x8) || num === 0xb || (num >= 0xe && num <= 0x1f) || num === 0x7f ||
      (num >= 0xfdd0 && num <= 0xfdef) || (num & 0xfffe) === 0xfffe) return "";  // last: xFFFE and xFFFF of each plane
  return String.fromCodePoint(num);
}

// Replace the HTML character references in v
function unescapeHtml(v) {
  if (!v.includes("&")) return v;
  return v.replace(/&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\t\n\f <&#;]{1,32};?)/g, (all, s) => {
    if (s[0] === "#") return numeric(s);
    if (named(s) !== undefined) return named(s);
    // The longest known name at the start ("&ampx" is "&x")
    for (let x = s.length - 1; x > 1; x--) {
      if (named(s.slice(0, x)) !== undefined) return named(s.slice(0, x)) + s.slice(x);
    }
    return all;
  });
}

// -> {events, calTz}. An event: start, end (naive), tz, uid, rrule, exdates, rid, title, loc, desc, len
export function parse(ics) {
  const lines = unfold(ics);
  let calTz = UTC;
  for (const ln of lines) {
    if (ln.toUpperCase().startsWith("X-WR-TIMEZONE:")) {
      calTz = zone(strip(ln.slice(ln.indexOf(":") + 1)), UTC);
      break;
    }
  }
  const events = [];
  let ev = null;
  for (const ln of lines) {
    const [name, params, value] = splitLine(ln);
    if (name === "BEGIN") {
      if (value.toUpperCase() === "VEVENT" && ev === null) {
        ev = { raw: [], depth: 0 };
      } else if (ev !== null) {
        ev.depth += 1;  // VALARM inside
      }
      continue;
    }
    if (name === "END") {
      if (ev !== null) {
        if (ev.depth > 0) {
          ev.depth -= 1;
        } else if (value.toUpperCase() === "VEVENT") {
          const e = makeEvent(ev.raw, calTz);
          if (e) events.push(e);
          ev = null;
        }
      }
      continue;
    }
    if (ev !== null && ev.depth === 0) ev.raw.push([name, params, value]);
  }
  return { events, calTz };
}

// The lines of one VEVENT -> an event, null when it cannot be read (Python: _event)
function makeEvent(raw, calTz) {
  const e = { uid: "", rrule: null, exdates: new Set(), rid: null, title: "", loc: "", desc: "", end: null, dur: null };
  let start = null;
  try {
    for (const [name, params, value] of raw) {
      if (name === "DTSTART") {
        start = when(params, value, calTz);
      } else if (name === "DTEND") {
        e.end = when(params, value, calTz);
      } else if (name === "DURATION") {
        e.dur = duration(value);
      } else if (name === "UID") {
        e.uid = value;
      } else if (name === "RRULE") {
        e.rrule = {};
        for (const p of value.toUpperCase().split(";")) {
          if (p.includes("=")) e.rrule[p.slice(0, p.indexOf("="))] = p.slice(p.indexOf("=") + 1);
        }
      } else if (name === "EXDATE") {
        for (const v of value.split(",")) {
          const [d, tz] = when(params, v, calTz);
          e.exdates.add(epoch(d, tz));
        }
      } else if (name === "RECURRENCE-ID") {
        const [d, tz] = when(params, value, calTz);
        e.rid = epoch(d, tz);
      } else if (name === "SUMMARY") {
        e.title = text(value);
      } else if (name === "LOCATION") {
        e.loc = text(value);
      } else if (name === "DESCRIPTION") {
        e.desc = text(plain(value), DESC_MAX);
      } else if (name === "STATUS" && value.toUpperCase() === "CANCELLED") {
        e.cancelled = true;
      }
    }
  } catch {
    return null;  // a date that cannot be read
  }
  if (start === null) return null;
  [e.start, e.tz] = start;
  // Length in seconds: wall clock when one of the two is all-day, else the real time between them
  if (e.end !== null) {
    e.len = e.end[1] === null || e.tz === null ? e.end[0] - e.start : epoch(...e.end) - epoch(e.start, e.tz);
  } else if (e.dur !== null) {
    e.len = e.dur;
  } else {
    e.len = e.tz === null ? DAY : 0;
  }
  if (e.len < 0) e.len = 0;
  return e;
}

// 'P1DT2H' -> seconds; 0 when it cannot be read
export function duration(v) {
  const m = /^([+-])?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$/.exec(strip(v).toUpperCase());
  if (!m) return 0;
  const [w, d, h, mi, s] = m.slice(2).map((x) => Number(x || 0));
  return (w * 7 + d) * DAY + h * 3600 + mi * 60 + s;
}

// --- Repeating events --------------------------------------------------------------------------------

// BYDAY -> [[position or 0, weekday], ...]
function byDay(rule) {
  const out = [];
  for (const p of (rule.BYDAY || "").split(",")) {
    const m = /^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$/.exec(p);
    if (m) out.push([m[1] ? Number(m[1]) : 0, WD[m[2]]]);
  }
  return out;
}

// A list of whole numbers in the rule ("1,15,-1"), the ones that are not numbers left out
function ints(rule, key) {
  const out = [];
  for (const p of (rule[key] || "").split(",")) {
    const n = toInt(p);
    if (n !== null) out.push(n);
  }
  return out;
}

// Days of month m that match (BYDAY with or without a position, BYMONTHDAY), sorted
function monthDays(y, m, byday, bymonthday, startDay) {
  const last = monthLength(y, m);
  let days = null;
  if (bymonthday.length) {
    days = new Set(bymonthday.map((d) => (d > 0 ? d : last + 1 + d)).filter((d) => d >= 1 && d <= last));
  }
  if (byday.length) {
    const hit = new Set();
    for (const [pos, wd] of byday) {
      const same = [];
      for (let d = 1; d <= last; d++) if (parts(naive(y, m, d)).wd === wd) same.push(d);
      if (pos === 0) {
        same.forEach((d) => hit.add(d));
      } else if (-same.length <= pos && pos <= same.length) {
        hit.add(pos > 0 ? same[pos - 1] : same[same.length + pos]);
      }
    }
    days = days === null ? hit : new Set([...days].filter((d) => hit.has(d)));
  }
  if (days === null) days = new Set(startDay <= last ? [startDay] : []);
  return [...days].sort((a, b) => a - b);
}

// BYSETPOS: only the n-th of the days of one period
function setPos(items, rule) {
  const pos = ints(rule, "BYSETPOS");
  if (!pos.length) return items;
  const out = new Set();
  for (const p of pos) {
    if (p >= 1 && p <= items.length) out.add(items[p - 1]);
    else if (p >= -items.length && p <= -1) out.add(items[items.length + p]);
  }
  return [...out].sort((a, b) => a - b);
}

// Start times (naive, in the event's zone) of a repeating event whose occurrence may overlap [lo, hi] (epoch)
export function occurrences(e, lo, hi) {
  const rule = e.rrule, start = e.start, tz = e.tz;
  const freq = rule.FREQ;
  const interval = Math.max(1, clamp(rule.INTERVAL, 1, 10000, 1));
  const count = clamp(rule.COUNT, 1, 100000, 0);
  let until = null;
  if (rule.UNTIL) {
    try {
      const [d, utz] = when({}, rule.UNTIL, tz || UTC);
      // A date-only UNTIL includes that whole day
      until = epoch(d, utz ? utz : tz || UTC) + (utz === null ? 86399 : 0);
    } catch {
      // an UNTIL that cannot be read is left out
    }
  }
  const byday = byDay(rule), bymonthday = ints(rule, "BYMONTHDAY"), bymonth = ints(rule, "BYMONTH");
  const wkst = Object.hasOwn(WD, rule.WKST || "MO") ? WD[rule.WKST || "MO"] : 0;
  const tod = mod(start, DAY);
  const out = [];
  let made = 0, steps = 0;

  // One candidate day: false when the rule is over
  function emit(day) {
    const d = day + tod;
    if (d < start) return true;
    const t = epoch(d, tz);
    if (until !== null && t > until) return false;
    made += 1;
    if (t + e.len >= lo && t <= hi) out.push(d);
    if (count && made >= count) return false;
    return t <= hi;
  }

  // emit() for each day in turn, false (and stop) at the first false
  function emitAll(days) {
    for (const d of days) if (!emit(d)) return false;
    return true;
  }

  const day0 = start - tod;
  const p0 = parts(day0);
  // Without COUNT the past can be skipped: jump whole periods to just before lo
  let skip = 0;
  if (!count) {
    const gap = lo - e.len - epoch(start, tz);
    if (gap > 0) {
      const per = { DAILY: DAY, WEEKLY: 7 * DAY, MONTHLY: 31 * DAY, YEARLY: 366 * DAY }[freq] || 0;
      if (per) skip = Math.max(0, Math.floor(gap / (per * interval)) - 1);
    }
  }
  let n = skip;
  while (steps < 20000) {
    steps += 1;
    if (freq === "DAILY") {
      const day = addDays(day0, n * interval);
      const p = parts(day);
      const ok = (!byday.length || byday.some(([, w]) => w === p.wd)) && (!bymonth.length || bymonth.includes(p.m)) &&
        (!bymonthday.length || bymonthday.includes(p.d));
      if (ok && !emit(day)) break;
      if (!ok && epoch(day + tod, tz) > hi) break;
    } else if (freq === "WEEKLY") {
      const week = addDays(addDays(day0, -mod(p0.wd - wkst, 7)), 7 * n * interval);
      const wds = byday.length ? byday.map(([, w]) => mod(w - wkst, 7)).sort((a, b) => a - b) : [mod(p0.wd - wkst, 7)];
      const days = wds.map((w) => addDays(week, w)).filter((d) => !bymonth.length || bymonth.includes(parts(d).m));
      if (!emitAll(setPos(days, rule))) break;
      if (epoch(week + tod, tz) > hi) break;
    } else if (freq === "MONTHLY") {
      const mi = p0.y * 12 + p0.m - 1 + n * interval;
      const y = Math.floor(mi / 12), m = mod(mi, 12) + 1;
      const days = bymonth.length && !bymonth.includes(m) ? [] :
        monthDays(y, m, byday, bymonthday, p0.d).map((d) => naive(y, m, d));
      if (!emitAll(setPos(days, rule))) break;
      if (epoch(naive(y, m, 1), tz) > hi) break;
    } else if (freq === "YEARLY") {
      const y = p0.y + n * interval;
      if (y > 9000) break;
      let days = [];
      for (const m of bymonth.length ? bymonth : [p0.m]) {
        if (byday.length || bymonthday.length || bymonth.length) {
          // BYDAY with a position and no BYMONTH counts within the year; rare, treated per start month
          days = days.concat(monthDays(y, m, byday, bymonthday, p0.d).map((d) => naive(y, m, d)));
        } else if (p0.d <= monthLength(y, m)) {
          days.push(naive(y, m, p0.d));
        }
      }
      if (!emitAll(setPos(days.sort((a, b) => a - b), rule))) break;
      if (epoch(naive(y, 1, 1), tz) > hi) break;
    } else {
      break;
    }
    n += 1;
  }
  return out;
}

// All events that run or start between lo and hi (epoch), by start
export function events(ics, lo, hi, allday) {
  const evs = parse(ics).events;
  // Changed single occurrences replace the one the rule gives: (uid, original start)
  const key = (uid, t) => JSON.stringify([uid, t]);
  const moved = new Set(evs.filter((e) => e.rid !== null).map((e) => key(e.uid, e.rid)));
  const out = [];
  for (const e of evs) {
    const ad = e.tz === null;
    if ((ad && !allday) || e.cancelled) continue;
    const slack = ad ? ALLDAY_SLACK : 0;
    const repeats = e.rrule !== null && e.rid === null;
    const starts = repeats ? occurrences(e, lo - slack, hi) : [e.start];
    for (const s of starts) {
      const t = epoch(s, e.tz);
      if (repeats && (e.exdates.has(t) || moved.has(key(e.uid, t)))) continue;
      const end = t + e.len;
      if (t > hi || end + slack <= lo) continue;
      out.push([t, end, ad ? 1 : 0, e.title, e.loc, e.desc]);
    }
  }
  out.sort((a, b) => a[0] - b[0] || b[2] - a[2] || a[1] - b[1]);
  return out;
}

// --- Fetching ----------------------------------------------------------------------------------------

// -> {status, text}: 200 and the calendar, or the status for the watch (404 address refused,
// 413 too big, 502 Google down, 504 too slow)
export async function fetchCalendar(url) {
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), TIMEOUT);
  try {
    const r = await fetch(url, {
      headers: { "User-Agent": "CalendarGBProxy/1.0", Accept: "text/calendar" },
      redirect: "follow",
      signal: abort.signal,
    });
    if (!r.ok) {
      await r.body?.cancel();
      return { status: [400, 401, 403, 404, 410].includes(r.status) ? 404 : 502, text: "" };
    }
    const chunks = [];
    let size = 0;
    const reader = r.body ? r.body.getReader() : null;
    while (reader) {
      const { done, value } = await reader.read();
      if (done) break;
      size += value.length;
      if (size > MAX_BYTES) {
        await reader.cancel();
        return { status: 413, text: "" };
      }
      chunks.push(value);
    }
    // Sent on to another page (a login page): not a calendar
    if (!URL_OK.test(r.url)) return { status: 404, text: "" };
    const data = new Uint8Array(size);
    let at = 0;
    for (const c of chunks) {
      data.set(c, at);
      at += c.length;
    }
    return { status: 200, text: new TextDecoder("utf-8", { ignoreBOM: true }).decode(data) };
  } catch {
    return { status: abort.signal.aborted ? 504 : 502, text: "" };
  } finally {
    clearTimeout(timer);
  }
}

// --- Holidays ----------------------------------------------------------------------------------------

// The address of Google's public holiday calendar for the app's country and language numbers, null
// without holidays.json (table: its contents)
export function holidayUrl(country, lang, table) {
  if (!table) return null;
  const l = String(clamp(lang, 0, 2 ** 30, 0));
  const [code, own] = Object.hasOwn(table.languages, l) ? table.languages[l] : ["en", "usa"];
  const c = clamp(country, 0, table.countries.length, 0);
  const name = c ? table.countries[c - 1] : own;
  return `https://calendar.google.com/calendar/ical/${code}.${name}%23holiday%40group.v.calendar.google.com/public/basic.ics`;
}

// The holiday calendar without its observances (Black Friday, the clock change): their description
// has a second line, a public holiday's has one
export function noObservances(ics) {
  const parts = ics.replace(/\r?\n[ \t]/g, "").split(/(?=BEGIN:VEVENT)/);
  return parts.filter((x) => !/(?:^|\n)DESCRIPTION[^:\n]*:[^\n]*\\n/.test(x)).join("");
}

// --- One request -------------------------------------------------------------------------------------

// The size of a value as JSON in UTF-8 bytes
function jsonBytes(v) {
  return new TextEncoder().encode(JSON.stringify(v)).length;
}

// -> [the first events that fit in size bytes of JSON, the start of the first one left out or 0].
// The first FIRST always go, without description when that helps. Events with the same start stay
// together, so the next page can go on from that start
export function trim(ev, size) {
  const out = [];
  let used = 16;
  for (let i = 0; i < ev.length; i++) {
    let e = ev[i];
    let b = jsonBytes(e) + 1;
    if (used + b > size) {
      if (i >= FIRST && e[0] !== out[out.length - 1][0]) return [out, e[0]];
      if (i < FIRST) {
        e = [...e.slice(0, 5), ""];
        b = jsonBytes(e) + 1;
      }
    }
    out.push(e);
    used += b;
  }
  return [out, 0];
}

// The query of a request URL as {name: value}: the first value of each name, empty values left out (as Python's parse_qs)
export function readQuery(url) {
  const q = {};
  for (const [k, v] of new URL(url).searchParams) {
    if (v !== "" && !Object.hasOwn(q, k)) q[k] = v;
  }
  return q;
}

// The first n characters of s (not UTF-16 halves)
function firstChars(s, n) {
  return [...s.slice(0, 2 * n)].slice(0, n).join("");
}

// One request (q: the query as {name: value}) -> {status, body (JSON text)}.
// secret: PROXY_SECRET or "", fetchFeed: url -> {status, text}, holidays: holidays.json or null, now: epoch seconds
export async function answer(q, { secret = "", fetchFeed = fetchCalendar, holidays = null, now } = {}) {
  if (secret && (q.t ?? "") !== secret) return { status: 403, body: '{"err":403}' };
  now = now ?? Math.floor(Date.now() / 1000);
  const start = clamp(q.s, 0, 2 ** 40, now);
  const end = clamp(q.e, 0, 2 ** 40, now + 366 * DAY);
  const followUp = q.c === "1";
  let allday = (q.a ?? "1") !== "0";
  let size = Math.floor(clamp(q.mem, 0, 2 ** 30, BYTES_DEFAULT * MEM_SHARE) / MEM_SHARE);
  size = Math.max(BYTES_MIN, Math.min(BYTES_MAX, size));

  let url;
  if ("hd" in q) {
    url = holidayUrl(q.hd, q.l, holidays);
    allday = true;
    if (url === null) return { status: 404, body: '{"err":404}' };
  } else {
    url = strip(q.u ?? "");
    if (!URL_OK.test(url) || url.length >= 400) return { status: 400, body: '{"err":400}' };
  }

  let { status, text: ics } = await fetchFeed(url);
  if (status === 200 && !firstChars(ics, 2000).toUpperCase().includes("BEGIN:VCALENDAR")) status = 422;
  if (status !== 200) return { status, body: JSON.stringify({ err: status }) };
  if ("hd" in q) ics = noObservances(ics);
  let ev;
  try {
    ev = events(ics, start, end, allday);
  } catch {
    return { status: 422, body: '{"err":422}' };
  }
  // A first page: what runs at start or begins after it. A follow-up page: what begins from start on
  if (followUp) {
    ev = ev.filter((e) => start <= e[0] && e[0] < end);
  } else {
    ev = ev.filter((e) => e[0] < end && e[1] + (e[2] ? ALLDAY_SLACK : 0) > start);
  }
  const [part, nxt] = trim(ev, size);
  return { status: 200, body: JSON.stringify({ e: part, x: nxt }) };
}
