/*
 * Calendar - GB: your own proxy, in Java (17 or newer, no libraries needed).
 *
 *     java Proxy.java             listens on port 8080 (PORT=... for another one)
 *
 * The watch asks this program for a part of a Google Calendar, the program fetches the calendar's secret
 * iCal address from Google and answers with the events as a small piece of JSON. See ../PROTOCOL.md.
 * This is a port of ../python/proxy.py, which is the reference: same steps, same names where they fit.
 *
 * Settings (environment variables, all optional):
 *     PORT            the port to listen on (8080)
 *     PROXY_SECRET    when set, a request must carry t=<this>: put ?t=<this> behind the address in the app
 *     ICAL_TEST_FEED  tests only: a file that is read in place of the address (see ../test)
 *
 * About text: Python counts characters as Unicode code points, Java strings count UTF-16 units. Everything
 * that measures or cuts text here goes through length() and head(), which count code points like Python.
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.Year;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Proxy {

    static final ZoneId UTC = ZoneOffset.UTC;
    static final int TIMEOUT = 8;                  // seconds to wait for Google
    static final int MAX_BYTES = 8 * 1024 * 1024;  // a bigger calendar is refused (413)
    static final int BYTES_MIN = 700, BYTES_MAX = 7000, BYTES_DEFAULT = 3000;  // the size of an answer
    static final int MEM_SHARE = 5;                // an answer may take 1/5 of the watch's free memory (mem)
    static final int FIRST = 3;                    // the first events always go, without their description when it is tight
    static final int TEXT_MAX = 40;                // title / location characters
    static final int DESC_MAX = 80;                // description characters
    static final long ALLDAY_SLACK = 14 * 3600;    // an all-day event still runs somewhere on earth this long after its UTC end
    static final long DAY = 86400;

    // Only Google's own calendar addresses are ever fetched
    static final Pattern URL = Pattern.compile(
            "https://calendar\\.google\\.com/calendar/ical/[A-Za-z0-9%._@~+\\-]+/[A-Za-z0-9\\-]+/[a-z]+\\.ics");
    static final String HOLIDAY =
            "https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics";
    static final List<String> WEEKDAYS = List.of("MO", "TU", "WE", "TH", "FR", "SA", "SU");

    // Python's \d matches the digits of every script; UNICODE_CHARACTER_CLASS makes Java's \d do the same
    static final int UNICODE = Pattern.UNICODE_CHARACTER_CLASS;

    static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(TIMEOUT))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    static final ExecutorService DOWNLOADS = Executors.newCachedThreadPool();

    /** v as a whole number between lo and hi, default when it is not a number. */
    static long clamp(String v, long lo, long hi, long fallback) {
        Long n = pyInt(v);
        return n == null ? fallback : Math.max(lo, Math.min(hi, n));
    }

    static final Pattern INT = Pattern.compile("[+-]?\\d+(?:_\\d+)*", UNICODE);
    static final BigInteger INT_CAP = BigInteger.ONE.shiftLeft(62);

    /** A number as Python's int() reads it (spaces around it, a sign, _ between digits), null when it is not one.
     *  Numbers too big for a long are capped at 2^62: that large they mean the same everywhere here. */
    static Long pyInt(String v) {
        if (v == null) {
            return null;
        }
        v = strip(v);
        if (!INT.matcher(v).matches()) {
            return null;
        }
        StringBuilder ascii = new StringBuilder();
        v.codePoints().forEach(cp -> {
            if (cp == '+' || cp == '-') {
                ascii.appendCodePoint(cp);
            } else if (cp != '_') {
                ascii.append(Character.digit(cp, 10));
            }
        });
        return new BigInteger(ascii.toString()).max(INT_CAP.negate()).min(INT_CAP).longValue();
    }

    // --- Text as Python counts it ----------------------------------------------------------------------

    /** The number of characters (code points) in s. */
    static int length(String s) {
        return s.codePointCount(0, s.length());
    }

    /** The first n characters (code points) of s. */
    static String head(String s, int n) {
        return n >= length(s) ? s : s.substring(0, s.offsetByCodePoints(0, Math.max(0, n)));
    }

    /** Whitespace as Python's str.isspace() sees it (Java's isWhitespace leaves out no-break spaces and U+0085). */
    static boolean isSpace(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85;
    }

    /** s without whitespace at both ends, like Python's str.strip(). */
    static String strip(String s) {
        int a = 0, b = s.length();
        while (a < b && isSpace(s.codePointAt(a))) {
            a += Character.charCount(s.codePointAt(a));
        }
        while (b > a && isSpace(s.codePointBefore(b))) {
            b -= Character.charCount(s.codePointBefore(b));
        }
        return s.substring(a, b);
    }

    /** The words of s, like Python's str.split() without arguments. */
    static List<String> words(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        for (int cp : s.codePoints().toArray()) {
            if (isSpace(cp)) {
                if (word.length() > 0) {
                    out.add(word.toString());
                    word.setLength(0);
                }
            } else {
                word.appendCodePoint(cp);
            }
        }
        if (word.length() > 0) {
            out.add(word.toString());
        }
        return out;
    }

    // --- iCal text -> events ---------------------------------------------------------------------------

    /** One content line: name, parameters, value. */
    record Line(String name, Map<String, String> params, String value) {}

    /** A DATE or DATE-TIME: local date-time and its zone (null for all-day). */
    record When(LocalDateTime d, ZoneId tz) {}

    /** One VEVENT, as the Python dict has it. */
    static final class Event {
        String uid = "", title = "", loc = "", desc = "";
        Map<String, String> rrule;            // null: no RRULE
        Set<Long> exdates = new HashSet<>();
        Long rid;                             // RECURRENCE-ID: the start of the occurrence this one replaces
        LocalDateTime start;
        ZoneId tz;                            // null: all-day
        long len;                             // seconds
        boolean cancelled;

        /** True for an event with a rule that is not itself a changed occurrence. */
        boolean repeats() {
            return rrule != null && !rrule.isEmpty() && rid == null;
        }
    }

    /** Content lines: a line starting with a space or tab continues the one before. */
    static List<String> unfold(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1)) {
            if ((line.startsWith(" ") || line.startsWith("\t")) && !out.isEmpty()) {
                out.set(out.size() - 1, out.get(out.size() - 1) + line.substring(1));
            } else if (!line.isEmpty()) {
                out.add(line);
            }
        }
        return out;
    }

    /** 'DTSTART;TZID=Europe/Amsterdam:2026...' -> ('DTSTART', {'TZID': 'Europe/Amsterdam'}, '2026...'). */
    static Line splitLine(String line) {
        boolean q = false;
        int colon = -1;
        for (int i = 0; i < line.length() && colon < 0; i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                q = !q;
            } else if (ch == ':' && !q) {
                colon = i;
            }
        }
        if (colon < 0) {
            return new Line(upper(line), Map.of(), "");
        }
        String[] parts = line.substring(0, colon).split(";", -1);
        Map<String, String> params = new HashMap<>();
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            String k = eq < 0 ? parts[i] : parts[i].substring(0, eq);
            String v = eq < 0 ? "" : parts[i].substring(eq + 1);
            params.put(upper(k), v.replaceAll("^\"+|\"+$", ""));
        }
        return new Line(upper(parts[0]), params, line.substring(colon + 1));
    }

    /** Upper case as Python's str.upper(). */
    static String upper(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    static final Pattern ESCAPED = Pattern.compile("\\\\([nN,;\\\\])");

    /** Unescape and flatten a TEXT value, cut to n characters. */
    static String text(String v, int n) {
        v = ESCAPED.matcher(v).replaceAll(m ->
                m.group(1).equals("n") || m.group(1).equals("N") ? " " : Matcher.quoteReplacement(m.group(1)));
        v = String.join(" ", words(v));
        return length(v) <= n ? v : strip(head(v, n - 2)) + "..";  // strip: the words never start with a space
    }

    // [\s\x1c-\x1f]: Python's \s also matches the characters 1C-1F, Java's Unicode \s does not
    static final Pattern BREAK = Pattern.compile("<br[\\s\\x1c-\\x1f]*/?>|</p>|</li>|</div>",
            Pattern.CASE_INSENSITIVE | UNICODE);
    static final Pattern TAG = Pattern.compile("<[^>]{0,300}>");

    /** A description as plain text: Google sends HTML for events made on the web. */
    static String plain(String v) {
        v = BREAK.matcher(v).replaceAll("\n");
        v = TAG.matcher(v).replaceAll("");
        return unescape(v).replace('\u00a0', ' ');
    }

    // --- HTML entities, as Python's html.unescape() -------------------------------------------------------

    static final Pattern CHARREF = Pattern.compile("&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\\t\\n\\f <&#;]{1,32};?)");
    // The named entities Google writes. Python knows all 2231 HTML5 names; other names are left as they are here.
    static final Map<String, String> ENTITIES = Map.ofEntries(
            Map.entry("amp;", "&"), Map.entry("amp", "&"), Map.entry("AMP;", "&"), Map.entry("AMP", "&"),
            Map.entry("lt;", "<"), Map.entry("lt", "<"), Map.entry("LT;", "<"), Map.entry("LT", "<"),
            Map.entry("gt;", ">"), Map.entry("gt", ">"), Map.entry("GT;", ">"), Map.entry("GT", ">"),
            Map.entry("quot;", "\""), Map.entry("quot", "\""), Map.entry("QUOT;", "\""), Map.entry("QUOT", "\""),
            Map.entry("apos;", "'"), Map.entry("nbsp;", "\u00a0"), Map.entry("nbsp", "\u00a0"));
    // &#128; to &#159; are read as Windows-1252, as browsers do (the 5 unused places stay as they are)
    static final String CP1252 = "\u20ac\u0081\u201a\u0192\u201e\u2026\u2020\u2021\u02c6\u2030\u0160\u2039\u0152\u008d\u017d\u008f"
            + "\u0090\u2018\u2019\u201c\u201d\u2022\u2013\u2014\u02dc\u2122\u0161\u203a\u0153\u009d\u017e\u0178";

    /** s with its HTML entities replaced. */
    static String unescape(String s) {
        if (s.indexOf('&') < 0) {
            return s;
        }
        return CHARREF.matcher(s).replaceAll(m -> Matcher.quoteReplacement(charref(m.group(1))));
    }

    /** One entity (without its &) -> its text. */
    static String charref(String s) {
        if (s.startsWith("#")) {
            boolean hex = s.charAt(1) == 'x' || s.charAt(1) == 'X';
            BigInteger big = new BigInteger(s.substring(hex ? 2 : 1).replace(";", ""), hex ? 16 : 10);
            long num = big.bitLength() > 32 ? Long.MAX_VALUE : big.longValue();
            if (num == 0) {
                return "\ufffd";
            }
            if (num == 0x0d) {
                return "\r";
            }
            if (num >= 0x80 && num <= 0x9f) {
                return String.valueOf(CP1252.charAt((int) num - 0x80));
            }
            if ((num >= 0xd800 && num <= 0xdfff) || num > 0x10ffff) {
                return "\ufffd";
            }
            if ((num >= 0x1 && num <= 0x8) || num == 0xb || (num >= 0xe && num <= 0x1f) || num == 0x7f
                    || (num >= 0xfdd0 && num <= 0xfdef) || (num & 0xfffe) == 0xfffe) {
                return "";
            }
            return Character.toString((int) num);
        }
        if (ENTITIES.containsKey(s)) {
            return ENTITIES.get(s);
        }
        // The longest known name at the start (only names that may go without ';' can match here)
        for (int x = length(s) - 1; x > 1; x--) {
            String name = head(s, x);
            if (ENTITIES.containsKey(name)) {
                return ENTITIES.get(name) + s.substring(name.length());
            }
        }
        return "&" + s;
    }

    // --- Dates and times -------------------------------------------------------------------------------

    /** The zone with this IANA name, default when there is no name or no such zone. */
    static ZoneId zone(String name, ZoneId fallback) {
        if (name == null || name.isEmpty() || !ZoneId.getAvailableZoneIds().contains(name)) {
            return fallback;
        }
        return ZoneId.of(name);
    }

    // What Python's strptime accepts for %Y%m%d and %H%M%S (case is ignored, so 't' works as well as 'T')
    static final String YMD = "(\\d\\d\\d\\d)(1[0-2]|0[1-9]|[1-9])(3[0-1]|[1-2]\\d|0[1-9]|[1-9]| [1-9])";
    static final Pattern DATE = Pattern.compile(YMD, Pattern.CASE_INSENSITIVE | UNICODE);
    static final Pattern DATE_TIME = Pattern.compile(YMD + "T(2[0-3]|[0-1]\\d|\\d| \\d)([0-5]\\d|\\d)(6[0-1]|[0-5]\\d|\\d)",
            Pattern.CASE_INSENSITIVE | UNICODE);

    /** The numbers in s, read as Python's strptime does: the pattern from the start, and nothing left over. */
    static long[] strptime(String s, Pattern p) {
        Matcher m = p.matcher(s);
        if (!m.lookingAt() || m.end() != s.length()) {
            throw new IllegalArgumentException("not a date");
        }
        long[] out = new long[m.groupCount()];
        for (int i = 0; i < out.length; i++) {
            out[i] = pyInt(m.group(i + 1));
        }
        return out;
    }

    /** A date in the years Python's datetime knows (1 to 9999); outside them Python stops with an error. */
    static LocalDate date(long y, long m, long d) {
        if (y < 1 || y > 9999) {
            throw new DateTimeException("year out of range");
        }
        return LocalDate.of((int) y, (int) m, (int) d);
    }

    /** day + n days, within Python's years. */
    static LocalDate plusDays(LocalDate day, long n) {
        LocalDate d = day.plusDays(n);
        return date(d.getYear(), d.getMonthValue(), d.getDayOfMonth());
    }

    /** The number of days in month m of year y. */
    static int monthLength(long y, long m) {
        if (m < 1 || m > 12) {
            throw new DateTimeException("bad month");
        }
        return Month.of((int) m).length(Year.isLeap(y));
    }

    /** Monday 0 to Sunday 6, as Python's weekday(). */
    static int weekday(LocalDate d) {
        return d.getDayOfWeek().getValue() - 1;
    }

    /** A DATE or DATE-TIME -> (local date-time, zone or null for all-day). UTC times get zone UTC. */
    static When when(Map<String, String> params, String value, ZoneId defaultTz) {
        value = strip(value);
        if ("DATE".equals(params.get("VALUE")) || length(value) == 8) {
            long[] f = strptime(head(value, 8), DATE);
            return new When(date(f[0], f[1], f[2]).atStartOfDay(), null);
        }
        long[] f = strptime(head(value, 15), DATE_TIME);
        LocalDateTime d = date(f[0], f[1], f[2]).atTime((int) f[3], (int) f[4], (int) f[5]);
        if (value.endsWith("Z")) {
            return new When(d, UTC);
        }
        return new When(d, zone(params.get("TZID"), defaultTz));
    }

    /** Local date-time in tz -> epoch seconds. All-day (tz null): as UTC. A time in the spring gap or the
     *  autumn overlap gives the same as Python's zoneinfo (fold=0): the offset from before the change. */
    static long epoch(LocalDateTime d, ZoneId tz) {
        return d.atZone(tz == null ? UTC : tz).toEpochSecond();
    }

    // --- Parsing ---------------------------------------------------------------------------------------

    /** All events of the calendar. */
    static List<Event> parse(String ics) {
        List<String> lines = unfold(ics);
        ZoneId calTz = UTC;
        for (String ln : lines) {
            if (upper(ln).startsWith("X-WR-TIMEZONE:")) {
                calTz = zone(strip(ln.split(":", 2)[1]), UTC);
                break;
            }
        }
        List<Event> events = new ArrayList<>();
        List<Line> raw = null;   // the lines of the event being read, null outside an event
        int depth = 0;           // VALARM and such inside the event
        for (String ln : lines) {
            Line line = splitLine(ln);
            if (line.name().equals("BEGIN")) {
                if (upper(line.value()).equals("VEVENT") && raw == null) {
                    raw = new ArrayList<>();
                    depth = 0;
                } else if (raw != null) {
                    depth++;
                }
                continue;
            }
            if (line.name().equals("END")) {
                if (raw != null) {
                    if (depth > 0) {
                        depth--;
                    } else if (upper(line.value()).equals("VEVENT")) {
                        Event e = event(raw, calTz);
                        if (e != null) {
                            events.add(e);
                        }
                        raw = null;
                    }
                }
                continue;
            }
            if (raw != null && depth == 0) {
                raw.add(line);
            }
        }
        return events;
    }

    /** One event from its lines, null when it has no usable start. */
    static Event event(List<Line> raw, ZoneId calTz) {
        Event e = new Event();
        When start = null, end = null;
        Long dur = null;
        try {
            for (Line line : raw) {
                String name = line.name(), value = line.value();
                Map<String, String> params = line.params();
                switch (name) {
                    case "DTSTART" -> start = when(params, value, calTz);
                    case "DTEND" -> end = when(params, value, calTz);
                    case "DURATION" -> dur = duration(value);
                    case "UID" -> e.uid = value;
                    case "RRULE" -> {
                        e.rrule = new HashMap<>();
                        for (String p : upper(value).split(";", -1)) {
                            int eq = p.indexOf('=');
                            if (eq >= 0) {
                                e.rrule.put(p.substring(0, eq), p.substring(eq + 1));
                            }
                        }
                    }
                    case "EXDATE" -> {
                        for (String v : value.split(",", -1)) {
                            When w = when(params, v, calTz);
                            e.exdates.add(epoch(w.d(), w.tz()));
                        }
                    }
                    case "RECURRENCE-ID" -> {
                        When w = when(params, value, calTz);
                        e.rid = epoch(w.d(), w.tz());
                    }
                    case "SUMMARY" -> e.title = text(value, TEXT_MAX);
                    case "LOCATION" -> e.loc = text(value, TEXT_MAX);
                    case "DESCRIPTION" -> e.desc = text(plain(value), DESC_MAX);
                    case "STATUS" -> {
                        if (upper(value).equals("CANCELLED")) {
                            e.cancelled = true;
                        }
                    }
                    default -> { }
                }
            }
        } catch (IllegalArgumentException | DateTimeException | ArithmeticException x) {
            return null;  // Python: ValueError, OverflowError
        }
        if (start == null) {
            return null;
        }
        e.start = start.d();
        e.tz = start.tz();
        // Length in seconds: a plain difference when one of the two is a date, else the real time between them
        if (end != null) {
            e.len = end.tz() == null || e.tz == null
                    ? java.time.Duration.between(e.start, end.d()).getSeconds()
                    : epoch(end.d(), end.tz()) - epoch(e.start, e.tz);
        } else if (dur != null) {
            e.len = dur;
        } else {
            e.len = e.tz == null ? 86400 : 0;
        }
        if (e.len < 0) {
            e.len = 0;
        }
        return e;
    }

    static final Pattern DURATION = Pattern.compile(
            "([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?", UNICODE);

    /** A DURATION in seconds (the sign is ignored, as in the reference), 0 when it cannot be read. */
    static long duration(String v) {
        Matcher m = DURATION.matcher(upper(strip(v)));
        if (!m.matches()) {
            return 0;
        }
        long[] n = new long[5];
        for (int i = 0; i < 5; i++) {
            String g = m.group(i + 2);
            n[i] = g == null ? 0 : pyInt(g);
        }
        // Exact sums: a duration too long for a long drops the event (Python's numbers have no limit)
        long days = Math.addExact(Math.multiplyExact(n[0], 7), n[1]);
        return Math.addExact(Math.addExact(Math.multiplyExact(days, 86400), Math.multiplyExact(n[2], 3600)),
                Math.addExact(Math.multiplyExact(n[3], 60), n[4]));
    }

    // --- Repeating events ------------------------------------------------------------------------------

    static final Pattern BYDAY = Pattern.compile("([+-]?\\d+)?(MO|TU|WE|TH|FR|SA|SU)", UNICODE);

    /** BYDAY as (position or 0, weekday Monday=0) pairs. */
    static List<long[]> byday(Map<String, String> rule) {
        List<long[]> out = new ArrayList<>();
        for (String p : rule.getOrDefault("BYDAY", "").split(",", -1)) {
            Matcher m = BYDAY.matcher(p);
            if (m.matches()) {
                out.add(new long[] {m.group(1) != null ? pyInt(m.group(1)) : 0, WEEKDAYS.indexOf(m.group(2))});
            }
        }
        return out;
    }

    /** The whole numbers in a list such as BYMONTHDAY=1,-1. */
    static List<Long> ints(Map<String, String> rule, String key) {
        List<Long> out = new ArrayList<>();
        for (String p : rule.getOrDefault(key, "").split(",", -1)) {
            Long n = pyInt(p);
            if (n != null) {
                out.add(n);
            }
        }
        return out;
    }

    /** Days of month m that match (BYDAY with or without a position, BYMONTHDAY), sorted. */
    static List<Long> monthDays(long y, long m, List<long[]> byday, List<Long> bymonthday, long startDay) {
        int last = monthLength(y, m);
        Set<Long> days = null;
        if (!bymonthday.isEmpty()) {
            days = new TreeSet<>();
            for (long d : bymonthday) {
                long day = d > 0 ? d : last + 1 + d;
                if (1 <= day && day <= last) {
                    days.add(day);
                }
            }
        }
        if (!byday.isEmpty()) {
            Set<Long> hit = new TreeSet<>();
            for (long[] p : byday) {
                long pos = p[0];
                List<Long> same = new ArrayList<>();
                for (long d = 1; d <= last; d++) {
                    if (weekday(date(y, m, d)) == p[1]) {
                        same.add(d);
                    }
                }
                if (pos == 0) {
                    hit.addAll(same);
                } else if (-same.size() <= pos && pos <= same.size()) {
                    hit.add(pos > 0 ? same.get((int) pos - 1) : same.get(same.size() + (int) pos));
                }
            }
            if (days == null) {
                days = hit;
            } else {
                days.retainAll(hit);
            }
        }
        if (days == null) {
            days = startDay <= last ? Set.of(startDay) : Set.of();
        }
        return new ArrayList<>(new TreeSet<>(days));
    }

    /** The dates BYSETPOS picks from one period, all of them without BYSETPOS. */
    static List<LocalDate> setpos(List<LocalDate> items, Map<String, String> rule) {
        List<Long> pos = ints(rule, "BYSETPOS");
        if (pos.isEmpty()) {
            return items;
        }
        TreeSet<LocalDate> out = new TreeSet<>();
        for (long p : pos) {
            if (1 <= p && p <= items.size()) {
                out.add(items.get((int) p - 1));
            } else if (-items.size() <= p && p <= -1) {
                out.add(items.get(items.size() + (int) p));
            }
        }
        return new ArrayList<>(out);
    }

    /** Takes the candidate dates of a rule one by one and keeps the occurrences that matter (Python: emit). */
    static final class Emitter {
        final LocalDateTime start;
        final LocalTime tod;
        final ZoneId tz;
        final long len, lo, hi, count;
        final Long until;
        final List<LocalDateTime> out = new ArrayList<>();
        long made = 0;

        Emitter(Event e, long lo, long hi, long count, Long until) {
            this.start = e.start;
            this.tod = e.start.toLocalTime();
            this.tz = e.tz;
            this.len = e.len;
            this.lo = lo;
            this.hi = hi;
            this.count = count;
            this.until = until;
        }

        /** One candidate date: false when the rule is over. */
        boolean emit(LocalDate day) {
            LocalDateTime d = day.atTime(tod);
            if (d.isBefore(start)) {
                return true;
            }
            long t = epoch(d, tz);
            if (until != null && t > until) {
                return false;
            }
            made++;
            if (t + len >= lo && t <= hi) {
                out.add(d);
            }
            if (count > 0 && made >= count) {
                return false;
            }
            return t <= hi;
        }

        /** emit() for each date in turn, false (and stop) as soon as one says the rule is over. */
        boolean emitAll(List<LocalDate> days) {
            for (LocalDate d : days) {
                if (!emit(d)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Start times (local, in the event's zone) of a repeating event whose occurrence may overlap [lo, hi] (epoch). */
    static List<LocalDateTime> occurrences(Event e, long lo, long hi) {
        Map<String, String> rule = e.rrule;
        LocalDateTime start = e.start;
        ZoneId tz = e.tz;
        String freq = rule.getOrDefault("FREQ", "");
        long interval = Math.max(1, clamp(rule.get("INTERVAL"), 1, 10000, 1));
        long count = clamp(rule.get("COUNT"), 1, 100000, 0);
        Long until = null;
        if (!rule.getOrDefault("UNTIL", "").isEmpty()) {
            try {
                ZoneId own = tz != null ? tz : UTC;
                When u = when(Map.of(), rule.get("UNTIL"), own);
                // A date-only UNTIL includes that whole day
                until = epoch(u.d(), u.tz() != null ? u.tz() : own) + (u.tz() == null ? 86399 : 0);
            } catch (IllegalArgumentException | DateTimeException x) {
                // an UNTIL that cannot be read is ignored
            }
        }
        List<long[]> byday = byday(rule);
        List<Long> bymonthday = ints(rule, "BYMONTHDAY"), bymonth = ints(rule, "BYMONTH");
        int wkst = Math.max(0, WEEKDAYS.indexOf(rule.getOrDefault("WKST", "MO")));
        LocalTime tod = start.toLocalTime();
        Emitter em = new Emitter(e, lo, hi, count, until);

        LocalDate day0 = start.toLocalDate();
        // Without COUNT the past can be skipped: jump whole periods to just before lo
        long skip = 0;
        if (count == 0) {
            long gap = lo - e.len - epoch(start, tz);
            if (gap > 0) {
                long per = switch (freq) {
                    case "DAILY" -> 86400;
                    case "WEEKLY" -> 7 * 86400;
                    case "MONTHLY" -> 31 * 86400;
                    case "YEARLY" -> 366 * 86400;
                    default -> 0;
                };
                if (per > 0) {
                    skip = Math.max(0, gap / (per * interval) - 1);
                }
            }
        }
        long n = skip;
        for (int steps = 0; steps < 20000; steps++, n++) {
            if (freq.equals("DAILY")) {
                LocalDate day = plusDays(day0, n * interval);
                boolean ok = (byday.isEmpty() || byday.stream().anyMatch(p -> p[1] == weekday(day)))
                        && (bymonth.isEmpty() || bymonth.contains((long) day.getMonthValue()))
                        && (bymonthday.isEmpty() || bymonthday.contains((long) day.getDayOfMonth()));
                if (ok && !em.emit(day)) {
                    break;
                }
                if (!ok && epoch(day.atTime(tod), tz) > hi) {
                    break;
                }
            } else if (freq.equals("WEEKLY")) {
                LocalDate week = plusDays(plusDays(day0, -Math.floorMod(weekday(day0) - wkst, 7)), 7 * n * interval);
                List<Integer> wds = new ArrayList<>();
                if (byday.isEmpty()) {
                    wds.add(Math.floorMod(weekday(day0) - wkst, 7));
                } else {
                    for (long[] p : byday) {
                        wds.add(Math.floorMod((int) p[1] - wkst, 7));
                    }
                    Collections.sort(wds);
                }
                List<LocalDate> days = new ArrayList<>();
                for (int w : wds) {
                    LocalDate d = plusDays(week, w);
                    if (bymonth.isEmpty() || bymonth.contains((long) d.getMonthValue())) {
                        days.add(d);
                    }
                }
                if (!em.emitAll(setpos(days, rule))) {
                    break;
                }
                if (epoch(week.atTime(tod), tz) > hi) {
                    break;
                }
            } else if (freq.equals("MONTHLY")) {
                long mi = day0.getYear() * 12L + day0.getMonthValue() - 1 + n * interval;
                long y = Math.floorDiv(mi, 12), m = Math.floorMod(mi, 12) + 1;
                List<LocalDate> days = new ArrayList<>();
                if (bymonth.isEmpty() || bymonth.contains(m)) {
                    for (long d : monthDays(y, m, byday, bymonthday, day0.getDayOfMonth())) {
                        days.add(date(y, m, d));
                    }
                }
                if (!em.emitAll(setpos(days, rule))) {
                    break;
                }
                if (epoch(date(y, m, 1).atStartOfDay(), tz) > hi) {
                    break;
                }
            } else if (freq.equals("YEARLY")) {
                long y = day0.getYear() + n * interval;
                if (y > 9000) {
                    break;
                }
                List<LocalDate> days = new ArrayList<>();
                for (long m : bymonth.isEmpty() ? List.of((long) day0.getMonthValue()) : bymonth) {
                    if (!byday.isEmpty() || !bymonthday.isEmpty() || !bymonth.isEmpty()) {
                        // BYDAY with a position and no BYMONTH counts within the year; rare, treated per start month
                        for (long d : monthDays(y, m, byday, bymonthday, day0.getDayOfMonth())) {
                            days.add(date(y, m, d));
                        }
                    } else if (day0.getDayOfMonth() <= monthLength(y, m)) {
                        days.add(date(y, m, day0.getDayOfMonth()));
                    }
                }
                Collections.sort(days);
                if (!em.emitAll(setpos(days, rule))) {
                    break;
                }
                if (epoch(date(y, 1, 1).atStartOfDay(), tz) > hi) {
                    break;
                }
            } else {
                break;
            }
        }
        return em.out;
    }

    /** One event in the answer: [start, end, all-day, title, place, description]. */
    record Row(long start, long end, int allDay, String title, String loc, String desc) {}

    /** The key of a changed occurrence: (uid, original start). */
    record Moved(String uid, long start) {}

    /** All events that run or start between lo and hi (epoch), by start. */
    static List<Row> events(String ics, long lo, long hi, boolean allday) {
        List<Event> evs = parse(ics);
        // Changed single occurrences replace the one the rule gives: (uid, original start)
        Set<Moved> moved = new HashSet<>();
        for (Event e : evs) {
            if (e.rid != null) {
                moved.add(new Moved(e.uid, e.rid));
            }
        }
        List<Row> out = new ArrayList<>();
        for (Event e : evs) {
            boolean ad = e.tz == null;
            if ((ad && !allday) || e.cancelled) {
                continue;
            }
            long slack = ad ? ALLDAY_SLACK : 0;
            List<LocalDateTime> starts = e.repeats() ? occurrences(e, lo - slack, hi) : List.of(e.start);
            for (LocalDateTime s : starts) {
                long t = epoch(s, e.tz);
                if (e.repeats() && (e.exdates.contains(t) || moved.contains(new Moved(e.uid, t)))) {
                    continue;
                }
                long end = t + e.len;
                if (t > hi || end + slack <= lo) {
                    continue;
                }
                out.add(new Row(t, end, ad ? 1 : 0, e.title, e.loc, e.desc));
            }
        }
        out.sort(Comparator.comparingLong(Row::start).thenComparingInt(r -> -r.allDay()).thenComparingLong(Row::end));
        return out;
    }

    // --- Fetching --------------------------------------------------------------------------------------

    /** A status for the watch and, with 200, the calendar. */
    record Fetched(int status, String text) {}

    /** -> 200 and the calendar, or the status for the watch (404 address refused, 413 too big, 502 Google down,
     *  504 too slow). The whole download gets 8 seconds. */
    static Fetched fetch(String url) throws IOException {
        String test = System.getenv("ICAL_TEST_FEED");
        if (test != null && !test.isEmpty()) {
            // Read as Python reads a text file: line ends become \n
            return new Fetched(200, Files.readString(Path.of(test)).replace("\r\n", "\n").replace("\r", "\n"));
        }
        Future<Fetched> job = DOWNLOADS.submit(() -> download(url));
        try {
            return job.get(TIMEOUT, TimeUnit.SECONDS);
        } catch (TimeoutException x) {
            job.cancel(true);
            return new Fetched(504, "");
        } catch (Exception x) {
            return new Fetched(502, "");
        }
    }

    /** One download from Google (fetch() limits its time). */
    static Fetched download(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(java.time.Duration.ofSeconds(TIMEOUT))
                .header("User-Agent", "CalendarGBProxy/1.0")
                .header("Accept", "text/calendar")
                .GET()
                .build();
        HttpResponse<InputStream> r;
        try {
            r = CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpConnectTimeoutException x) {
            return new Fetched(502, "");  // no connection at all: down, as in the reference
        } catch (HttpTimeoutException x) {
            return new Fetched(504, "");
        }
        try (InputStream body = r.body()) {
            int code = r.statusCode();
            if (code >= 300 && code < 400) {
                return new Fetched(404, "");  // a redirect that was not followed (https to http): not a calendar
            }
            if (code < 200 || code >= 300) {
                return new Fetched(List.of(400, 401, 403, 404, 410).contains(code) ? 404 : 502, "");
            }
            byte[] data = body.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) {
                return new Fetched(413, "");
            }
            // Sent on to another page (a login page): not a calendar
            if (!URL.matcher(r.uri().toString()).matches()) {
                return new Fetched(404, "");
            }
            return new Fetched(200, new String(data, StandardCharsets.UTF_8));
        }
    }

    // --- Holidays --------------------------------------------------------------------------------------

    /** The address of Google's public holiday calendar for the app's country and language numbers, null
     *  without holidays.json (in the working folder, next to this file, or one folder up). */
    @SuppressWarnings("unchecked")
    static String holidayUrl(String country, String lang) throws IOException {
        Path here = sourceFolder();
        for (Path path : List.of(Path.of("holidays.json"), here.resolve("holidays.json"), here.resolve("../holidays.json"))) {
            if (Files.exists(path)) {
                Map<String, Object> table = (Map<String, Object>) new JsonReader(Files.readString(path)).read();
                Map<String, Object> languages = (Map<String, Object>) table.get("languages");
                List<Object> countries = (List<Object>) table.get("countries");
                List<Object> pair = (List<Object>) languages.getOrDefault(
                        String.valueOf(clamp(lang, 0, 1L << 30, 0)), List.of("en", "usa"));
                long c = clamp(country, 0, countries.size(), 0);
                return String.format(HOLIDAY, pair.get(0), c > 0 ? countries.get((int) c - 1) : pair.get(1));
            }
        }
        return null;
    }

    /** The folder of this source file (java Proxy.java), or of the compiled class. */
    static Path sourceFolder() {
        try {
            Path p = Path.of(Proxy.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isDirectory(p) ? p : p.getParent();
        } catch (Exception x) {
            return Path.of("");
        }
    }

    static final Pattern FOLDED = Pattern.compile("\\r?\\n[ \\t]");
    static final Pattern EVENT_START = Pattern.compile("(?=BEGIN:VEVENT)");
    // UNIX_LINES: only \n ends a line, as in Python
    static final Pattern OBSERVANCE = Pattern.compile("^DESCRIPTION[^:\\n]*:.*\\\\n", Pattern.MULTILINE | Pattern.UNIX_LINES);

    /** The holiday calendar without its observances (Black Friday, the clock change): their description
     *  has a second line, a public holiday's has one. */
    static String noObservances(String ics) {
        StringBuilder out = new StringBuilder();
        for (String part : EVENT_START.split(FOLDED.matcher(ics).replaceAll(""))) {
            if (!OBSERVANCE.matcher(part).find()) {
                out.append(part);
            }
        }
        return out.toString();
    }

    // --- One request -----------------------------------------------------------------------------------

    /** The first events that fit in size bytes of JSON, and the start of the first one left out or 0. */
    record Page(List<Row> rows, long next) {}

    /** The first FIRST always go, without description when that helps. Events with the same start stay
     *  together, so the next page can go on from that start. */
    static Page trim(List<Row> ev, int size) {
        List<Row> out = new ArrayList<>();
        int used = 16;
        for (int i = 0; i < ev.size(); i++) {
            Row e = ev.get(i);
            int b = bytes(toJson(e)) + 1;
            if (used + b > size) {
                if (i >= FIRST && e.start() != out.get(out.size() - 1).start()) {
                    return new Page(out, e.start());
                }
                if (i < FIRST) {
                    e = new Row(e.start(), e.end(), e.allDay(), e.title(), e.loc(), "");
                    b = bytes(toJson(e)) + 1;
                }
            }
            out.add(e);
            used += b;
        }
        return new Page(out, 0);
    }

    /** The size of s in UTF-8 bytes. */
    static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** One event as compact JSON. */
    static String toJson(Row e) {
        return "[" + e.start() + "," + e.end() + "," + e.allDay() + "," + toJson(e.title()) + ","
                + toJson(e.loc()) + "," + toJson(e.desc()) + "]";
    }

    /** A JSON string as Python's json.dumps(ensure_ascii=False) writes it. */
    static String toJson(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> b.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
            }
        }
        return b.append('"').toString();
    }

    /** A status and the body that goes with it. */
    record Answer(int status, byte[] body) {}

    /** {"err":status} */
    static Answer error(int status) {
        return new Answer(status, ("{\"err\":" + status + "}").getBytes(StandardCharsets.UTF_8));
    }

    /** One request (q: the query as a map) -> status and body. */
    static Answer answer(Map<String, String> q) throws IOException {
        String secret = System.getenv().getOrDefault("PROXY_SECRET", "");
        if (!secret.isEmpty() && !q.getOrDefault("t", "").equals(secret)) {
            return error(403);
        }
        long now = System.currentTimeMillis() / 1000;
        long start = clamp(q.get("s"), 0, 1L << 40, now);
        long end = clamp(q.get("e"), 0, 1L << 40, now + 366 * DAY);
        boolean followUp = "1".equals(q.get("c"));
        boolean allday = !"0".equals(q.getOrDefault("a", "1"));
        long mem = clamp(q.get("mem"), 0, 1L << 30, BYTES_DEFAULT * MEM_SHARE);
        int size = (int) Math.max(BYTES_MIN, Math.min(BYTES_MAX, mem / MEM_SHARE));

        String url;
        if (q.containsKey("hd")) {
            url = holidayUrl(q.get("hd"), q.get("l"));
            allday = true;
            if (url == null) {
                return error(404);
            }
        } else {
            url = strip(q.getOrDefault("u", ""));
            if (!URL.matcher(url).matches() || url.length() >= 400) {
                return error(400);
            }
        }

        Fetched f = fetch(url);
        int status = f.status();
        String ics = f.text();
        if (status == 200 && !upper(head(ics, 2000)).contains("BEGIN:VCALENDAR")) {
            status = 422;
        }
        if (status != 200) {
            return error(status);
        }
        if (q.containsKey("hd")) {
            ics = noObservances(ics);
        }
        List<Row> ev;
        try {
            ev = events(ics, start, end, allday);
        } catch (RuntimeException x) {
            return error(422);
        }
        // A first page: what runs at start or begins after it. A follow-up page: what begins from start on
        List<Row> chosen = new ArrayList<>();
        for (Row e : ev) {
            boolean in = followUp
                    ? start <= e.start() && e.start() < end
                    : e.start() < end && e.end() + (e.allDay() == 1 ? ALLDAY_SLACK : 0) > start;
            if (in) {
                chosen.add(e);
            }
        }
        Page part = trim(chosen, size);
        List<String> rows = new ArrayList<>();
        for (Row e : part.rows()) {
            rows.add(toJson(e));
        }
        String json = "{\"e\":[" + String.join(",", rows) + "],\"x\":" + part.next() + "}";
        return new Answer(200, json.getBytes(StandardCharsets.UTF_8));
    }

    // --- The query -------------------------------------------------------------------------------------

    /** The query as Python's parse_qs gives it: the first value of each name, names without a value left out. */
    static Map<String, String> parseQuery(String raw) {
        Map<String, String> q = new HashMap<>();
        if (raw == null) {
            return q;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0 && eq < pair.length() - 1) {
                q.putIfAbsent(unquote(pair.substring(0, eq).replace('+', ' ')), unquote(pair.substring(eq + 1).replace('+', ' ')));
            }
        }
        return q;
    }

    /** %xx escapes decoded as UTF-8, a bad sequence becomes U+FFFD, a bad escape stays as it is (Python's unquote). */
    static String unquote(String s) {
        StringBuilder out = new StringBuilder();
        ByteArrayOutputStream run = new ByteArrayOutputStream();  // a run of ASCII characters, decoded as one piece
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x80) {
                out.append(run.toString(StandardCharsets.UTF_8)).append(c);
                run.reset();
            } else if (c == '%' && i + 2 < s.length() && isHex(s.charAt(i + 1)) && isHex(s.charAt(i + 2))) {
                run.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                run.write(c);
            }
        }
        return out.append(run.toString(StandardCharsets.UTF_8)).toString();
    }

    /** 0-9, a-f, A-F. */
    static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    // --- holidays.json ---------------------------------------------------------------------------------

    /** A small JSON reader, enough for holidays.json: objects, arrays, strings, numbers, true, false, null. */
    static final class JsonReader {
        private final String s;
        private int i = 0;

        JsonReader(String s) {
            this.s = s;
        }

        /** The next value. */
        Object read() {
            space();
            char c = s.charAt(i);
            if (c == '{') {
                Map<String, Object> map = new LinkedHashMap<>();
                i++;
                space();
                if (s.charAt(i) == '}') {
                    i++;
                    return map;
                }
                while (true) {
                    space();
                    String key = string();
                    space();
                    expect(':');
                    map.put(key, read());
                    space();
                    if (s.charAt(i) == '}') {
                        i++;
                        return map;
                    }
                    expect(',');
                }
            }
            if (c == '[') {
                List<Object> list = new ArrayList<>();
                i++;
                space();
                if (s.charAt(i) == ']') {
                    i++;
                    return list;
                }
                while (true) {
                    list.add(read());
                    space();
                    if (s.charAt(i) == ']') {
                        i++;
                        return list;
                    }
                    expect(',');
                }
            }
            if (c == '"') {
                return string();
            }
            int from = i;
            while (i < s.length() && "+-.eE0123456789truefalsn".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            String word = s.substring(from, i);
            switch (word) {
                case "true": return true;
                case "false": return false;
                case "null": return null;
                default: return Double.parseDouble(word);
            }
        }

        /** A string with its escapes. */
        private String string() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') {
                    return b.toString();
                }
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> b.append(e);  // " \ /
                }
            }
        }

        /** Skip spaces and line ends. */
        private void space() {
            while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
        }

        /** The character c, or an error. */
        private void expect(char c) {
            if (s.charAt(i++) != c) {
                throw new IllegalArgumentException("holidays.json: expected " + c + " at " + (i - 1));
            }
        }
    }

    // --- The server ------------------------------------------------------------------------------------

    /** One request. Nothing is logged: the request holds the secret calendar address. */
    static void handle(HttpExchange ex) throws IOException {
        try {
            if (!ex.getRequestMethod().equals("GET")) {
                ex.sendResponseHeaders(501, -1);  // only GET, as in the reference
                return;
            }
            Answer a = answer(parseQuery(ex.getRequestURI().getRawQuery()));
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(a.status(), a.body().length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(a.body());
            }
        } finally {
            ex.close();
        }
    }

    /** Start the server. */
    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(strip(System.getenv().getOrDefault("PORT", "8080")));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Proxy::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.err.printf("Calendar - GB proxy on port %d%n", port);
    }
}
