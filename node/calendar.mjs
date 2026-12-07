// The proxy itself, shared by server.mjs (Node) and worker.mjs (Cloudflare Worker). What it answers: ../PROTOCOL.md.
// Only web APIs are used here (fetch, Intl, TextEncoder), so the same file runs in both.

const DAY = 86400;
const FETCH_TIMEOUT_MS = 8000;
const MAX_CALENDAR_BYTES = 8 * 1024 * 1024;
// An all-day event runs from 00:00 UTC, but its day is not over everywhere on earth until 14 hours after its end
const ALLDAY_SLACK = 14 * 3600;

const GOOGLE_ICAL = /^https:\/\/calendar\.google\.com\/calendar\/ical\/[\w%.@~+-]+\/[A-Za-z0-9-]+\/[a-z]+\.ics$/;
const WEEKDAYS = ["SU", "MO", "TU", "WE", "TH", "FR", "SA"];  // as Date.getUTCDay()
const ENTITIES = new Map([["amp", "&"], ["lt", "<"], ["gt", ">"], ["quot", '"'], ["apos", "'"], ["nbsp", " "]]);

const encoder = new TextEncoder();
const mod = (a, b) => ((a % b) + b) % b;

function toInt(value, fallback) {
  const n = parseInt(value, 10);
  return Number.isNaN(n) ? fallback : n;
}

const intList = (value) => (value ?? "").split(",").map((x) => parseInt(x, 10)).filter((n) => !Number.isNaN(n));

// Times without a zone ("wall-clock" times) are kept as the seconds since 1970 they would be in UTC.
// A day is the wall-clock time of its midnight.
const wallClock = (y, m, d, h = 0, mi = 0, s = 0) => Date.UTC(y, m - 1, d, h, mi, s) / 1000;
const daysInMonth = (y, m) => new Date(Date.UTC(y, m, 0)).getUTCDate();

function dateParts(t) {
  const d = new Date(t * 1000);
  return { year: d.getUTCFullYear(), month: d.getUTCMonth() + 1, day: d.getUTCDate(), weekday: d.getUTCDay() };
}

const zoneFormats = new Map();

// Throws a RangeError for a zone Intl does not know
function zoneFormat(tz) {
  let format = zoneFormats.get(tz);
  if (!format) {
    format = new Intl.DateTimeFormat("en-US", {
      timeZone: tz, hourCycle: "h23",
      year: "numeric", month: "numeric", day: "numeric", hour: "numeric", minute: "numeric", second: "numeric",
    });
    zoneFormats.set(tz, format);
  }
  return format;
}

function knownZone(name, fallback) {
  if (!name) return fallback;
  try {
    zoneFormat(name);
    return name;
  } catch {
    return fallback;
  }
}

// Intl is slow, and a repeating event asks for the same moments over and over (toEpoch looks a day before and after)
const offsets = new Map();

// Seconds ahead of UTC in zone tz at the moment t
function utcOffset(tz, t) {
  const key = `${tz} ${t}`;
  let offset = offsets.get(key);
  if (offset === undefined) {
    const p = {};
    for (const { type, value } of zoneFormat(tz).formatToParts(t * 1000)) p[type] = Number(value);
    offset = wallClock(p.year, p.month, p.day, p.hour, p.minute, p.second) - t;
    if (offsets.size >= 100000) offsets.clear();
    offsets.set(key, offset);
  }
  return offset;
}

// A wall-clock time in zone tz -> seconds since 1970. No zone (all-day) counts as UTC.
function toEpoch(wall, tz) {
  if (!tz || tz === "UTC") return wall;
  const before = utcOffset(tz, wall - DAY);
  const after = utcOffset(tz, wall + DAY);
  if (before === after) return wall - before;
  // A clock change near this time. A time that comes twice (clock goes back) is taken the first time;
  // a time that does not exist (clock goes forward) gets the offset from before the change.
  if (utcOffset(tz, wall - before) === before) return wall - before;
  if (utcOffset(tz, wall - after) === after) return wall - after;
  return wall - before;
}

// A DATE or DATE-TIME -> [wall-clock time, zone]. The zone is null for a date (all-day), "UTC" for a time ending in Z
// and else TZID, or the calendar's own zone when there is no TZID.
function dateValue(params, value, calendarTz) {
  const m = /^(\d{4})(\d\d)(\d\d)(?:T(\d\d)(\d\d)(\d\d)(Z?))?$/i.exec(value.trim());
  if (!m) throw new RangeError("not a date");
  const [, y, mo, d, h, mi, s, z] = m.map(Number);
  if (m[4] === undefined || params.VALUE === "DATE") return [wallClock(y, mo, d), null];
  return [wallClock(y, mo, d, h, mi, s), m[7] ? "UTC" : knownZone(params.TZID, calendarTz)];
}

// Lines that start with a space or tab continue the line before
function unfold(ics) {
  return ics.replace(/\r\n?/g, "\n").replace(/\n[ \t]/g, "").split("\n").filter(Boolean);
}

// 'DTSTART;TZID=Europe/Amsterdam:20261207T090000' -> {name: "DTSTART", params: {TZID: "Europe/Amsterdam"}, value: "2026..."}
function contentLine(line) {
  // The value starts at the first colon that is not inside a quoted parameter
  const m = /^((?:[^":]|"[^"]*")*):(.*)$/s.exec(line);
  const [name, ...rest] = (m ? m[1] : line).split(";");
  const params = {};
  for (const p of rest) {
    const eq = p.indexOf("=");
    if (eq > 0) params[p.slice(0, eq).toUpperCase()] = p.slice(eq + 1).replaceAll('"', "");
  }
  return { name: name.toUpperCase(), params, value: m ? m[2] : "" };
}

// An iCal TEXT value on one line, cut to max characters
function oneLine(value, max = 40) {
  const text = value
    .replace(/\\([nN,;\\])/g, (_, c) => (c === "n" || c === "N" ? " " : c))
    .replace(/\s+/g, " ")
    .trim();
  const chars = [...text];
  return chars.length <= max ? text : chars.slice(0, max - 2).join("").trimEnd() + "..";
}

// Google sends the description of an event made on the web as HTML
function htmlToText(html) {
  return html
    .replace(/<br\s*\/?>|<\/(?:p|li|div)>/gi, "\n")
    .replace(/<[^>]*>/g, "")
    .replace(/&(?:#(\d+)|#x([\da-f]+)|([a-z]+));/gi, (ref, dec, hex, name) => {
      if (name) return ENTITIES.get(name.toLowerCase()) ?? ref;
      const code = dec ? Number(dec) : parseInt(hex, 16);
      return code > 0 && code <= 0x10ffff ? String.fromCodePoint(code) : ref;
    });
}

// 'P1DT2H' -> seconds, 0 when it cannot be read
function durationSeconds(value) {
  const m = /^[+-]?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$/i.exec(value.trim());
  if (!m) return 0;
  const [w, d, h, mi, s] = m.slice(1).map((x) => Number(x ?? 0));
  return (w * 7 + d) * DAY + h * 3600 + mi * 60 + s;
}

function parseEvents(ics) {
  const lines = unfold(ics).map(contentLine);
  const calendarTz = knownZone(lines.find((l) => l.name === "X-WR-TIMEZONE")?.value.trim(), "UTC");
  const events = [];
  let props = null;  // the lines of the VEVENT being read
  let nested = 0;    // depth inside a VALARM of that VEVENT
  for (const line of lines) {
    if (line.name === "BEGIN") {
      if (props) nested++;
      else if (line.value.toUpperCase() === "VEVENT") props = [];
    } else if (line.name === "END" && props) {
      if (nested) {
        nested--;
      } else {
        const event = makeEvent(props, calendarTz);
        if (event) events.push(event);
        props = null;
      }
    } else if (props && !nested) {
      props.push(line);
    }
  }
  return events;
}

// The lines of one VEVENT -> an event, null when a date in it cannot be read
function makeEvent(props, calendarTz) {
  const event = {
    uid: "", rrule: null, exdates: new Set(), recurrenceId: null,
    title: "", location: "", description: "", cancelled: false,
  };
  let start = null, end = null, duration = null;
  try {
    for (const { name, params, value } of props) {
      switch (name) {
        case "DTSTART": start = dateValue(params, value, calendarTz); break;
        case "DTEND": end = dateValue(params, value, calendarTz); break;
        case "DURATION": duration = durationSeconds(value); break;
        case "UID": event.uid = value; break;
        case "RRULE": event.rrule = Object.fromEntries(value.toUpperCase().split(";").map((p) => p.split("="))); break;
        case "EXDATE":
          for (const v of value.split(",")) event.exdates.add(toEpoch(...dateValue(params, v, calendarTz)));
          break;
        case "RECURRENCE-ID": event.recurrenceId = toEpoch(...dateValue(params, value, calendarTz)); break;
        case "SUMMARY": event.title = oneLine(value); break;
        case "LOCATION": event.location = oneLine(value); break;
        case "DESCRIPTION": event.description = oneLine(htmlToText(value), 80); break;
        case "STATUS": event.cancelled = value.toUpperCase() === "CANCELLED"; break;
      }
    }
  } catch {
    return null;
  }
  if (!start) return null;
  [event.start, event.tz] = start;
  // Between two times in a zone it is the real time that counts; with a date on either side, the calendar days
  if (end) {
    event.length = end[1] === null || event.tz === null
      ? end[0] - event.start
      : toEpoch(...end) - toEpoch(event.start, event.tz);
  } else {
    event.length = duration ?? (event.tz === null ? DAY : 0);
  }
  event.length = Math.max(0, event.length);
  return event;
}

// The days of month m that match BYDAY ("MO", "3FR", "-1SU") and BYMONTHDAY, as wall-clock days.
// Without either, the day of the month the event started on, when this month has it.
function monthDays(y, m, byDay, byMonthDay, startDay) {
  const last = daysInMonth(y, m);
  let days = null;
  if (byMonthDay.length) {
    days = byMonthDay.map((d) => (d > 0 ? d : last + 1 + d)).filter((d) => d >= 1 && d <= last);
  }
  if (byDay.length) {
    const firstWeekday = dateParts(wallClock(y, m, 1)).weekday;
    const hits = [];
    for (const [pos, weekday] of byDay) {
      const same = [];
      for (let d = 1 + mod(weekday - firstWeekday, 7); d <= last; d += 7) same.push(d);
      if (pos === 0) {
        hits.push(...same);
      } else {
        const d = pos > 0 ? same[pos - 1] : same.at(pos);
        if (d) hits.push(d);
      }
    }
    days = days ? days.filter((d) => hits.includes(d)) : hits;
  }
  days ??= startDay <= last ? [startDay] : [];
  return [...new Set(days)].sort((a, b) => a - b).map((d) => wallClock(y, m, d));
}

// BYSETPOS: of the days of one period only the n-th (from the end when negative)
function pickSetPos(days, positions) {
  if (!positions.length) return days;
  const picked = positions.map((p) => (p > 0 ? days[p - 1] : days[days.length + p])).filter((d) => d !== undefined);
  return [...new Set(picked)].sort((a, b) => a - b);
}

// The wall-clock starts of a repeating event that may overlap lo..hi (seconds since 1970)
function occurrences(event, lo, hi) {
  const rule = event.rrule;
  const freq = rule.FREQ;
  if (!["DAILY", "WEEKLY", "MONTHLY", "YEARLY"].includes(freq)) return [];
  const interval = Math.max(1, toInt(rule.INTERVAL, 1));
  const count = toInt(rule.COUNT, 0);
  const byDay = (rule.BYDAY ?? "").split(",")
    .map((p) => /^([+-]?\d+)?(MO|TU|WE|TH|FR|SA|SU)$/.exec(p))
    .filter(Boolean)
    .map(([, pos, day]) => [Number(pos ?? 0), WEEKDAYS.indexOf(day)]);
  const byMonthDay = intList(rule.BYMONTHDAY);
  const byMonth = intList(rule.BYMONTH).filter((m) => m >= 1 && m <= 12);
  const bySetPos = intList(rule.BYSETPOS);
  const weekStart = WEEKDAYS.includes(rule.WKST) ? WEEKDAYS.indexOf(rule.WKST) : 1;

  let until = Infinity;
  if (rule.UNTIL) {
    const [wall, tz] = dateValue({}, rule.UNTIL, event.tz ?? "UTC");
    // A date without a time includes that whole day
    until = tz === null ? toEpoch(wall, event.tz) + DAY - 1 : toEpoch(wall, tz);
  }

  const timeOfDay = mod(event.start, DAY);
  const firstDay = event.start - timeOfDay;
  const first = dateParts(firstDay);

  // The n-th period of the rule -> [the day it begins, the days in it that match]
  function period(n) {
    switch (freq) {
      case "DAILY": {
        const day = firstDay + n * interval * DAY;
        const { year, month, day: date, weekday } = dateParts(day);
        const match = (!byDay.length || byDay.some(([, wd]) => wd === weekday)) &&
          (!byMonth.length || byMonth.includes(month)) &&
          (!byMonthDay.length || byMonthDay.includes(date));
        return [day, match ? [day] : []];
      }
      case "WEEKLY": {
        const week = firstDay + (n * interval * 7 - mod(first.weekday - weekStart, 7)) * DAY;
        const offsets = byDay.length ? byDay.map(([, wd]) => mod(wd - weekStart, 7)) : [mod(first.weekday - weekStart, 7)];
        const days = offsets.sort((a, b) => a - b)
          .map((o) => week + o * DAY)
          .filter((d) => !byMonth.length || byMonth.includes(dateParts(d).month));
        return [week, pickSetPos(days, bySetPos)];
      }
      case "MONTHLY": {
        const months = first.year * 12 + first.month - 1 + n * interval;
        const y = Math.floor(months / 12), m = (months % 12) + 1;
        const days = byMonth.length && !byMonth.includes(m) ? [] : monthDays(y, m, byDay, byMonthDay, first.day);
        return [wallClock(y, m, 1), pickSetPos(days, bySetPos)];
      }
      case "YEARLY": {
        const y = first.year + n * interval;
        // BYDAY with a position counts within each month here, not within the year
        const days = (byMonth.length ? byMonth : [first.month])
          .flatMap((m) => monthDays(y, m, byDay, byMonthDay, first.day))
          .sort((a, b) => a - b);
        return [wallClock(y, 1, 1), pickSetPos(days, bySetPos)];
      }
    }
  }

  // Without COUNT the periods before lo need not be counted: start just before lo
  let skip = 0;
  const gap = lo - event.length - toEpoch(event.start, event.tz);
  if (!count && gap > 0) {
    const periodDays = { DAILY: 1, WEEKLY: 7, MONTHLY: 31, YEARLY: 366 }[freq];
    skip = Math.max(0, Math.floor(gap / (periodDays * DAY * interval)) - 1);
  }

  const starts = [];
  let made = 0;
  for (let n = skip; n < skip + 20000; n++) {
    const [periodStart, days] = period(n);
    for (const day of days) {
      const wall = day + timeOfDay;
      if (wall < event.start) continue;
      const t = toEpoch(wall, event.tz);
      if (t > until) return starts;
      made++;
      if (t + event.length >= lo && t <= hi) starts.push(wall);
      if (made === count || t > hi) return starts;
    }
    if (toEpoch(periodStart, event.tz) > hi) break;
  }
  return starts;
}

// All events that run or start between lo and hi, as the watch gets them, sorted
function eventsBetween(ics, lo, hi, withAllDay) {
  const all = parseEvents(ics);
  // An event with a RECURRENCE-ID replaces the occurrence of its series that started at that time
  const replaced = new Set(all.filter((e) => e.recurrenceId !== null).map((e) => `${e.uid} ${e.recurrenceId}`));
  const out = [];
  for (const event of all) {
    const allDay = event.tz === null;
    if (event.cancelled || (allDay && !withAllDay)) continue;
    const slack = allDay ? ALLDAY_SLACK : 0;
    const repeats = event.rrule !== null && event.recurrenceId === null;
    let starts;
    try {
      starts = repeats ? occurrences(event, lo - slack, hi) : [event.start];
    } catch {
      continue;  // one event with a broken rule does not take the whole calendar down
    }
    for (const wall of starts) {
      const start = toEpoch(wall, event.tz);
      const end = start + event.length;
      if (repeats && (event.exdates.has(start) || replaced.has(`${event.uid} ${start}`))) continue;
      if (start > hi || end + slack < lo) continue;
      out.push([start, end, allDay ? 1 : 0, event.title, event.location, event.description]);
    }
  }
  return out.sort((a, b) => a[0] - b[0] || b[2] - a[2] || a[1] - b[1]);
}

// -> {status, text}. The status is the one for the watch: 404 refused by Google, 413 too big, 502 down, 504 too slow
export async function fetchCalendar(url) {
  try {
    const res = await fetch(url, {
      headers: { "User-Agent": "CalendarGBProxy/1.0", Accept: "text/calendar" },
      signal: AbortSignal.timeout(FETCH_TIMEOUT_MS),
    });
    // A calendar address that was reset or mistyped gets a 4xx from Google, or is sent on to a login page
    if (!res.ok) {
      await res.body?.cancel();
      return { status: [400, 401, 403, 404, 410].includes(res.status) ? 404 : 502 };
    }
    if (!GOOGLE_ICAL.test(res.url)) {
      await res.body?.cancel();
      return { status: 404 };
    }
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let text = "", size = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      size += value.length;
      if (size > MAX_CALENDAR_BYTES) {
        await reader.cancel();
        return { status: 413 };
      }
      text += decoder.decode(value, { stream: true });
    }
    return { status: 200, text: text + decoder.decode() };
  } catch (err) {
    return { status: err.name === "TimeoutError" ? 504 : 502 };
  }
}

// Google's public holiday calendar for the app's country number and the watch's language number
function holidayUrl(country, language, table) {
  const [code, ownCountry] = table.languages[parseInt(language, 10)] ?? ["en", "usa"];
  const n = toInt(country, 0);
  const name = n >= 1 && n <= table.countries.length ? table.countries[n - 1] : ownCountry;
  return `https://calendar.google.com/calendar/ical/${code}.${name}%23holiday%40group.v.calendar.google.com/public/basic.ics`;
}

// Observances (Black Friday, the clock change) have a second line in their description, public holidays do not
function withoutObservances(ics) {
  return unfold(ics).join("\n").split(/(?=BEGIN:VEVENT)/)
    .filter((part) => !/^DESCRIPTION[^:\n]*:.*\\n/m.test(part))
    .join("");
}

// The events that fit in maxBytes of JSON, and the start of the first one left out (0 when all fit).
// The first three always go, without their description if that is what it takes. Events with the same start
// stay on one page, because the next page begins at a start time.
function fitPage(events, maxBytes) {
  const page = [];
  let used = 16;  // {"e":[],"x":...}
  for (const [i, event] of events.entries()) {
    let e = event;
    let bytes = encoder.encode(JSON.stringify(e)).length + 1;
    if (used + bytes > maxBytes) {
      if (i >= 3 && e[0] !== page.at(-1)[0]) return [page, e[0]];
      if (i < 3) {
        e = [...e.slice(0, 5), ""];
        bytes = encoder.encode(JSON.stringify(e)).length + 1;
      }
    }
    page.push(e);
    used += bytes;
  }
  return [page, 0];
}

const failure = (status) => ({ status, body: JSON.stringify({ err: status }) });

// One request from the watch (its query as URLSearchParams) -> {status, body}.
// holidays: the contents of holidays.json, fetchFeed: url -> {status, text}, for tests.
export async function answer(params, { secret = "", holidays = null, fetchFeed = fetchCalendar } = {}) {
  if (secret && params.get("t") !== secret) return failure(403);
  const now = Math.floor(Date.now() / 1000);
  const start = toInt(params.get("s"), now);
  const end = toInt(params.get("e"), now + 366 * DAY);
  const maxBytes = Math.max(700, Math.min(7000, Math.floor(toInt(params.get("mem"), 15000) / 5)));
  const isHolidays = params.has("hd");

  let url;
  if (isHolidays) {
    if (!holidays) return failure(404);
    url = holidayUrl(params.get("hd"), params.get("l"), holidays);
  } else {
    url = params.get("u") ?? "";
    if (!GOOGLE_ICAL.test(url)) return failure(400);
  }

  let { status, text } = await fetchFeed(url);
  if (status === 200 && !text.slice(0, 2000).toUpperCase().includes("BEGIN:VCALENDAR")) status = 422;
  if (status !== 200) return failure(status);
  if (isHolidays) text = withoutObservances(text);

  let events;
  try {
    events = eventsBetween(text, start, end, isHolidays || params.get("a") !== "0");
  } catch {
    return failure(422);
  }
  // A first page holds what still runs at start, a follow-up page only what begins from start on
  if (params.get("c") === "1") {
    events = events.filter((e) => e[0] >= start && e[0] < end);
  } else {
    events = events.filter((e) => e[0] < end && e[1] + (e[2] ? ALLDAY_SLACK : 0) > start);
  }
  const [page, next] = fitPage(events, maxBytes);
  return { status: 200, body: JSON.stringify({ e: page, x: next }) };
}
