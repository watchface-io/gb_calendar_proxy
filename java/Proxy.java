// Calendar - GB: your own proxy, in one file. Java 17 or newer, no libraries: java Proxy.java
//
// The watch asks for a part of a Google Calendar; this fetches the calendar's secret iCal address and answers
// with the events as a small piece of JSON. What it asks and answers is in ../PROTOCOL.md.
//
// Environment: PORT (8080), PROXY_SECRET (requests must then carry t=<secret>),
// ICAL_TEST_FEED (tests only: a file that is read in place of Google).

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.stream.*;

import static java.nio.charset.StandardCharsets.UTF_8;

public class Proxy {

    static final Duration TIMEOUT = Duration.ofSeconds(8);
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int TEXT_MAX = 40;
    static final int DESCRIPTION_MAX = 80;
    static final int ALWAYS = 3;
    static final long DAY = 86400;
    // An all-day event ends at 00:00 UTC, but its day is not over everywhere on earth until 14 hours later
    static final long ALL_DAY_SLACK = 14 * 3600;

    static final Pattern GOOGLE_URL = Pattern.compile(
            "https://calendar\\.google\\.com/calendar/ical/[A-Za-z0-9%._@~+\\-]+/[A-Za-z0-9\\-]+/[a-z]+\\.ics");
    static final String HOLIDAY_URL =
            "https://calendar.google.com/calendar/ical/%s.%s%%23holiday%%40group.v.calendar.google.com/public/basic.ics";

    static final List<String> WEEKDAYS = List.of("MO", "TU", "WE", "TH", "FR", "SA", "SU");
    static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT);
    static final DateTimeFormatter DATE_TIME =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss").withResolverStyle(ResolverStyle.STRICT);

    static final Pattern ESCAPED = Pattern.compile("\\\\([nN,;\\\\])");
    static final Pattern SPACES = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    static final Pattern LINE_BREAK = Pattern.compile("<br\\s*/?>|</p>|</li>|</div>", Pattern.CASE_INSENSITIVE);
    static final Pattern TAG = Pattern.compile("<[^>]{0,300}>");
    static final Pattern ENTITY = Pattern.compile("&(amp|lt|gt|quot|apos|nbsp|#\\d{1,7}|#[xX][0-9a-fA-F]{1,6});");
    static final Pattern DURATION =
            Pattern.compile("[+-]?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?");
    static final long[] DURATION_UNITS = {7 * DAY, DAY, 3600, 60, 1};
    static final Pattern BY_DAY = Pattern.compile("([+-]?\\d{1,2})?(MO|TU|WE|TH|FR|SA|SU)");

    static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    static final ExecutorService DOWNLOADS = Executors.newCachedThreadPool();

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080").strip());
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Proxy::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.err.println("Calendar - GB proxy on port " + port);
    }

    // Nothing is logged: the request holds the secret address of someone's calendar.
    static void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Answer answer = answer(query(exchange.getRequestURI().getRawQuery()));
            byte[] body = answer.json().getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(answer.status(), body.length);
            exchange.getResponseBody().write(body);
        }
    }

    static Map<String, String> query(String raw) {
        Map<String, String> query = new HashMap<>();
        if (raw == null) {
            return query;
        }
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && !kv[1].isEmpty()) {
                try {
                    query.putIfAbsent(URLDecoder.decode(kv[0], UTF_8), URLDecoder.decode(kv[1], UTF_8));
                } catch (IllegalArgumentException badEscape) {
                    // leave the pair out
                }
            }
        }
        return query;
    }

    record Answer(int status, String json) {
        static Answer error(int status) {
            return new Answer(status, "{\"err\":" + status + "}");
        }
    }

    static Answer answer(Map<String, String> query) throws IOException {
        String secret = System.getenv().getOrDefault("PROXY_SECRET", "");
        String given = query.getOrDefault("t", "");
        if (!secret.isEmpty() && !MessageDigest.isEqual(secret.getBytes(UTF_8), given.getBytes(UTF_8))) {
            return Answer.error(403);
        }
        long now = Instant.now().getEpochSecond();
        long from = number(query.get("s"), 0, 1L << 40, now);
        long to = number(query.get("e"), 0, 1L << 40, now + 366 * DAY);
        boolean nextPage = "1".equals(query.get("c"));
        boolean holidays = query.containsKey("hd");
        boolean allDay = holidays || !"0".equals(query.get("a"));
        int size = (int) Math.max(700, Math.min(7000, number(query.get("mem"), 0, 1L << 30, 15000) / 5));

        String url;
        if (holidays) {
            url = holidayUrl(query.get("hd"), query.get("l"));
            if (url == null) {
                return Answer.error(404);
            }
        } else {
            url = query.getOrDefault("u", "").strip();
            if (url.length() >= 400 || !GOOGLE_URL.matcher(url).matches()) {
                return Answer.error(400);
            }
        }

        Fetched fetched = fetch(url);
        if (fetched.status() != 200) {
            return Answer.error(fetched.status());
        }
        String ics = fetched.text();
        if (!upper(head(ics, 2000)).contains("BEGIN:VCALENDAR")) {
            return Answer.error(422);
        }
        if (holidays) {
            ics = withoutObservances(ics);
        }
        // A first page holds what still runs at 'from', a next page what begins from 'from' on
        List<Row> rows = events(ics, from, to, allDay).stream()
                .filter(r -> nextPage
                        ? r.start() >= from && r.start() < to
                        : r.start() < to && r.end() + (r.allDay() ? ALL_DAY_SLACK : 0) > from)
                .toList();
        return page(rows, size);
    }

    // Events go in while the answer stays under size bytes. The first ALWAYS events go anyway, without their
    // description if that helps. Events with the same start stay on one page: the next page begins at that start.
    static Answer page(List<Row> rows, int size) {
        StringJoiner events = new StringJoiner(",");
        int used = "{\"e\":[],\"x\":0}".length();
        long next = 0, lastStart = 0;
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            String json = row.json();
            if (used + bytes(json) + 1 > size) {
                if (i >= ALWAYS && row.start() != lastStart) {
                    next = row.start();
                    break;
                }
                if (i < ALWAYS) {
                    json = new Row(row.start(), row.end(), row.allDay(), row.title(), row.location(), "").json();
                }
            }
            events.add(json);
            used += bytes(json) + 1;
            lastStart = row.start();
        }
        return new Answer(200, "{\"e\":[" + events + "],\"x\":" + next + "}");
    }

    static int bytes(String s) {
        return s.getBytes(UTF_8).length;
    }

    static long number(String value, long min, long max, long fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Math.max(min, Math.min(max, Long.parseLong(value.strip())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    record Fetched(int status, String text) {}

    static Fetched fetch(String url) throws IOException {
        String testFeed = System.getenv("ICAL_TEST_FEED");
        if (testFeed != null && !testFeed.isEmpty()) {
            return new Fetched(200, Files.readString(Path.of(testFeed)));
        }
        // On a worker thread, so the 8 seconds cover the whole download and not only the wait for an answer
        Future<Fetched> download = DOWNLOADS.submit(() -> download(url));
        try {
            return download.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            download.cancel(true);
            return new Fetched(504, "");
        } catch (Exception e) {
            return new Fetched(e.getCause() instanceof HttpTimeoutException ? 504 : 502, "");
        }
    }

    static Fetched download(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(TIMEOUT)
                .header("User-Agent", "CalendarGBProxy/1.0")
                .header("Accept", "text/calendar")
                .build();
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            int code = response.statusCode();
            // Google refuses the address, or sends us on to a page that is not the calendar (a login page)
            if (Set.of(400, 401, 403, 404, 410).contains(code) || code / 100 == 3
                    || !GOOGLE_URL.matcher(response.uri().toString()).matches()) {
                return new Fetched(404, "");
            }
            if (code / 100 != 2) {
                return new Fetched(502, "");
            }
            byte[] data = body.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) {
                return new Fetched(413, "");
            }
            return new Fetched(200, new String(data, UTF_8));
        }
    }

    // holidays.json is looked for in the working folder, next to this file and one folder up.
    static String holidayUrl(String country, String language) throws IOException {
        Path here = sourceFolder();
        Path file = Stream.of(Path.of("holidays.json"), here.resolve("holidays.json"), here.resolve("../holidays.json"))
                .filter(Files::exists)
                .findFirst()
                .orElse(null);
        if (file == null) {
            return null;
        }
        String json = Files.readString(file);

        // "languages": {"8389355": ["en", "usa"], ...}: Google's language code and the country that goes with it
        String key = String.valueOf(number(language, 0, Integer.MAX_VALUE, 0));
        Matcher lang = Pattern.compile("\"" + key + "\"\\s*:\\s*\\[\\s*\"([^\"]+)\"\\s*,\\s*\"([^\"]+)\"").matcher(json);
        String code = "en", own = "usa";
        if (lang.find()) {
            code = lang.group(1);
            own = lang.group(2);
        }
        // "countries": ["usa", "uk", ...]: the app's country setting, 1 is the first and 0 the language's own
        Matcher list = Pattern.compile("\"countries\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
        List<String> countries = list.find()
                ? Pattern.compile("\"([^\"]*)\"").matcher(list.group(1)).results().map(m -> m.group(1)).toList()
                : List.of();
        int n = (int) number(country, 0, countries.size(), 0);
        return HOLIDAY_URL.formatted(code, n > 0 ? countries.get(n - 1) : own);
    }

    static Path sourceFolder() {
        try {
            Path p = Path.of(Proxy.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isDirectory(p) ? p : p.getParent();
        } catch (Exception e) {
            return Path.of("");
        }
    }

    // Observances (Black Friday, the clock change) have a second line in their description, public holidays don't.
    static String withoutObservances(String ics) {
        Pattern secondLine = Pattern.compile("^DESCRIPTION[^:\\n]*:.*\\\\n", Pattern.MULTILINE);
        return Arrays.stream(ics.replaceAll("\\r?\\n[ \\t]", "").split("(?=BEGIN:VEVENT)"))
                .filter(part -> !secondLine.matcher(part).find())
                .collect(Collectors.joining());
    }

    record Row(long start, long end, boolean allDay, String title, String location, String description) {
        String json() {
            return "[%d,%d,%d,%s,%s,%s]".formatted(
                    start, end, allDay ? 1 : 0, quote(title), quote(location), quote(description));
        }
    }

    static String quote(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append("\\u%04x".formatted((int) c));
            } else {
                out.append(c);
            }
        }
        return out.append('"').toString();
    }

    static class Event {
        String uid = "", title = "", location = "", description = "";
        Map<String, String> rule = Map.of();
        Set<Long> exceptions = new HashSet<>();
        Long replaces;          // RECURRENCE-ID: the start of the occurrence this event replaces
        LocalDateTime start;
        ZoneId zone;            // null for an all-day event
        long length;            // seconds
        boolean cancelled;

        boolean repeats() {
            return !rule.isEmpty() && replaces == null;
        }
    }

    record Occurrence(String uid, long start) {}

    // All events that run or start between from and to, sorted by start, all-day first, then by end.
    static List<Row> events(String ics, long from, long to, boolean withAllDay) {
        List<Event> events = parse(ics);
        Set<Occurrence> replaced = events.stream()
                .filter(e -> e.replaces != null)
                .map(e -> new Occurrence(e.uid, e.replaces))
                .collect(Collectors.toSet());
        List<Row> rows = new ArrayList<>();
        for (Event e : events) {
            boolean allDay = e.zone == null;
            if (e.cancelled || (allDay && !withAllDay)) {
                continue;
            }
            long slack = allDay ? ALL_DAY_SLACK : 0;
            List<LocalDateTime> starts;
            try {
                starts = e.repeats() ? occurrences(e, from - slack, to) : List.of(e.start);
            } catch (DateTimeException | ArithmeticException | NumberFormatException broken) {
                continue;  // a repeat rule that can't be read: skip this event, keep the rest
            }
            for (LocalDateTime local : starts) {
                long start = epoch(local, e.zone);
                long end = start + e.length;
                if (e.repeats() && (e.exceptions.contains(start) || replaced.contains(new Occurrence(e.uid, start)))) {
                    continue;
                }
                if (start <= to && end + slack >= from) {
                    rows.add(new Row(start, end, allDay, e.title, e.location, e.description));
                }
            }
        }
        rows.sort(Comparator.comparingLong(Row::start).thenComparing(r -> !r.allDay()).thenComparingLong(Row::end));
        return rows;
    }

    record Line(String name, Map<String, String> params, String value) {
        // NAME;PARAM=a;PARAM="b:c":value -- the value starts after the first colon outside quotes
        static Line parse(String text) {
            boolean quoted = false;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '"') {
                    quoted = !quoted;
                } else if (c == ':' && !quoted) {
                    String[] parts = text.substring(0, i).split(";");
                    Map<String, String> params = new HashMap<>();
                    for (int p = 1; p < parts.length; p++) {
                        String[] kv = parts[p].split("=", 2);
                        params.put(upper(kv[0]), kv.length == 2 ? kv[1].replace("\"", "") : "");
                    }
                    return new Line(upper(parts[0]), params, text.substring(i + 1));
                }
            }
            return new Line(upper(text), Map.of(), "");
        }
    }

    static List<Event> parse(String ics) {
        List<String> lines = unfold(ics);
        ZoneId calendarZone = lines.stream()
                .filter(line -> upper(line).startsWith("X-WR-TIMEZONE:"))
                .findFirst()
                .map(line -> zone(line.substring("X-WR-TIMEZONE:".length()).strip(), ZoneOffset.UTC))
                .orElse(ZoneOffset.UTC);

        List<Event> events = new ArrayList<>();
        List<Line> current = null;
        int depth = 0;  // a VALARM or such inside the event
        for (String text : lines) {
            Line line = Line.parse(text);
            switch (line.name()) {
                case "BEGIN" -> {
                    if (current == null && line.value().equalsIgnoreCase("VEVENT")) {
                        current = new ArrayList<>();
                        depth = 0;
                    } else if (current != null) {
                        depth++;
                    }
                }
                case "END" -> {
                    if (current != null && depth > 0) {
                        depth--;
                    } else if (current != null && line.value().equalsIgnoreCase("VEVENT")) {
                        Event event = event(current, calendarZone);
                        if (event != null) {
                            events.add(event);
                        }
                        current = null;
                    }
                }
                default -> {
                    if (current != null && depth == 0) {
                        current.add(line);
                    }
                }
            }
        }
        return events;
    }

    // A line that starts with a space or tab continues the one before.
    static List<String> unfold(String ics) {
        List<String> lines = new ArrayList<>();
        for (String line : ics.split("\\r\\n|\\r|\\n")) {
            if (!lines.isEmpty() && (line.startsWith(" ") || line.startsWith("\t"))) {
                lines.set(lines.size() - 1, lines.get(lines.size() - 1) + line.substring(1));
            } else if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    // One VEVENT, or null when it has no start that can be read.
    static Event event(List<Line> lines, ZoneId calendarZone) {
        Event e = new Event();
        When start = null, end = null;
        Long duration = null;
        try {
            for (Line line : lines) {
                String value = line.value();
                switch (line.name()) {
                    case "DTSTART" -> start = when(value, line.params(), calendarZone);
                    case "DTEND" -> end = when(value, line.params(), calendarZone);
                    case "DURATION" -> duration = duration(value);
                    case "UID" -> e.uid = value;
                    case "RRULE" -> e.rule = Arrays.stream(upper(value).split(";"))
                            .map(part -> part.split("=", 2))
                            .filter(kv -> kv.length == 2)
                            .collect(Collectors.toMap(kv -> kv[0], kv -> kv[1], (first, last) -> last));
                    case "EXDATE" -> {
                        for (String date : value.split(",")) {
                            e.exceptions.add(when(date, line.params(), calendarZone).epoch());
                        }
                    }
                    case "RECURRENCE-ID" -> e.replaces = when(value, line.params(), calendarZone).epoch();
                    case "SUMMARY" -> e.title = text(value, TEXT_MAX);
                    case "LOCATION" -> e.location = text(value, TEXT_MAX);
                    case "DESCRIPTION" -> e.description = text(withoutHtml(value), DESCRIPTION_MAX);
                    case "STATUS" -> e.cancelled = value.equalsIgnoreCase("CANCELLED");
                    default -> { }
                }
            }
        } catch (DateTimeException | NumberFormatException bad) {
            return null;
        }
        if (start == null) {
            return null;
        }
        e.start = start.time();
        e.zone = start.zone();
        long length;
        if (end != null) {
            // With a date at either end, count calendar days: no hour more or less over a clock change
            length = end.zone() == null || start.zone() == null
                    ? Duration.between(start.time(), end.time()).toSeconds()
                    : end.epoch() - start.epoch();
        } else if (duration != null) {
            length = duration;
        } else {
            length = e.zone == null ? DAY : 0;
        }
        e.length = Math.max(0, length);
        return e;
    }

    // A DATE or DATE-TIME. zone is null for a date (all-day), UTC for a time that ends in Z.
    record When(LocalDateTime time, ZoneId zone) {
        long epoch() {
            return Proxy.epoch(time, zone);
        }
    }

    static When when(String value, Map<String, String> params, ZoneId calendarZone) {
        value = value.strip();
        if ("DATE".equals(params.get("VALUE")) || value.length() == 8) {
            return new When(LocalDate.parse(head(value, 8), DATE).atStartOfDay(), null);
        }
        LocalDateTime time = LocalDateTime.parse(head(value, 15), DATE_TIME);
        return new When(time, value.endsWith("Z") ? ZoneOffset.UTC : zone(params.get("TZID"), calendarZone));
    }

    static String head(String s, int n) {
        return s.length() > n ? s.substring(0, n) : s;
    }

    static ZoneId zone(String name, ZoneId fallback) {
        try {
            return name == null || name.isEmpty() ? fallback : ZoneId.of(name);
        } catch (DateTimeException e) {
            return fallback;
        }
    }

    // All-day dates count as UTC. A local time that a clock change skips or repeats gets the offset from before it.
    static long epoch(LocalDateTime time, ZoneId zone) {
        return time.atZone(zone == null ? ZoneOffset.UTC : zone).toEpochSecond();
    }

    static long duration(String value) {
        Matcher m = DURATION.matcher(upper(value.strip()));
        if (!m.matches()) {
            return 0;
        }
        long seconds = 0;
        for (int i = 0; i < DURATION_UNITS.length; i++) {
            if (m.group(i + 1) != null) {
                seconds += Long.parseLong(m.group(i + 1)) * DURATION_UNITS[i];
            }
        }
        return seconds;
    }

    // Unescapes a TEXT value, puts it on one line and cuts it to max characters (code points, so emoji stay whole).
    static String text(String value, int max) {
        String s = ESCAPED.matcher(value)
                .replaceAll(m -> m.group(1).equalsIgnoreCase("n") ? " " : Matcher.quoteReplacement(m.group(1)));
        s = SPACES.matcher(s).replaceAll(" ").strip();
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max - 2)).stripTrailing() + "..";
    }

    // Google sends a description that was written on the web as HTML.
    static String withoutHtml(String html) {
        String s = TAG.matcher(LINE_BREAK.matcher(html).replaceAll(" ")).replaceAll("");
        return ENTITY.matcher(s).replaceAll(m -> Matcher.quoteReplacement(entity(m.group(1))));
    }

    static String entity(String name) {
        return switch (name) {
            case "amp" -> "&";
            case "lt" -> "<";
            case "gt" -> ">";
            case "quot" -> "\"";
            case "apos" -> "'";
            case "nbsp" -> " ";
            default -> {
                boolean hex = name.charAt(1) == 'x' || name.charAt(1) == 'X';
                int cp = Integer.parseInt(name.substring(hex ? 2 : 1), hex ? 16 : 10);
                yield cp > 0 && Character.isValidCodePoint(cp) ? Character.toString(cp) : "�";
            }
        };
    }

    static String upper(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    record ByDay(int position, DayOfWeek day) {}  // position 0: every such day, 3: the third, -1: the last

    // Local start times of a repeating event whose occurrences may overlap from..to (epoch seconds).
    static List<LocalDateTime> occurrences(Event e, long from, long to) {
        Map<String, String> rule = e.rule;
        String freq = rule.getOrDefault("FREQ", "");
        long interval = number(rule.get("INTERVAL"), 1, 10000, 1);
        long count = number(rule.get("COUNT"), 1, 100000, 0);
        Long until = until(rule.get("UNTIL"), e.zone);
        List<ByDay> byDay = byDay(rule.getOrDefault("BYDAY", ""));
        List<Integer> byMonthDay = ints(rule.get("BYMONTHDAY"));
        List<Integer> byMonth = ints(rule.get("BYMONTH"));
        List<Integer> bySetPos = ints(rule.get("BYSETPOS"));
        int index = WEEKDAYS.indexOf(rule.getOrDefault("WKST", "MO"));
        DayOfWeek weekStart = DayOfWeek.of(Math.max(0, index) + 1);
        LocalDate first = e.start.toLocalDate();
        LocalTime time = e.start.toLocalTime();

        // Without COUNT nothing before 'from' is needed, so skip most of those periods
        long skip = 0;
        long period = switch (freq) {
            case "DAILY" -> DAY;
            case "WEEKLY" -> 7 * DAY;
            case "MONTHLY" -> 31 * DAY;
            case "YEARLY" -> 366 * DAY;
            default -> 0;
        };
        long gap = from - e.length - epoch(e.start, e.zone);
        if (count == 0 && period > 0 && gap > 0) {
            skip = Math.max(0, gap / (period * interval) - 1);
        }

        List<LocalDateTime> out = new ArrayList<>();
        long made = 0;
        for (long n = skip; n < skip + 20000; n++) {
            long step = n * interval;
            LocalDate periodStart;
            List<LocalDate> days;
            switch (freq) {
                case "DAILY" -> {
                    LocalDate day = first.plusDays(step);
                    boolean match = (byDay.isEmpty() || byDay.stream().anyMatch(b -> b.day() == day.getDayOfWeek()))
                            && (byMonth.isEmpty() || byMonth.contains(day.getMonthValue()))
                            && (byMonthDay.isEmpty() || byMonthDay.contains(day.getDayOfMonth()));
                    periodStart = day;
                    days = match ? List.of(day) : List.of();
                }
                case "WEEKLY" -> {
                    LocalDate week = first.minusDays(daysAfter(weekStart, first.getDayOfWeek())).plusWeeks(step);
                    Stream<DayOfWeek> weekdays = byDay.isEmpty()
                            ? Stream.of(first.getDayOfWeek())
                            : byDay.stream().map(ByDay::day);
                    periodStart = week;
                    days = setPos(weekdays.map(d -> week.plusDays(daysAfter(weekStart, d)))
                            .sorted()
                            .filter(d -> byMonth.isEmpty() || byMonth.contains(d.getMonthValue()))
                            .toList(), bySetPos);
                }
                case "MONTHLY" -> {
                    YearMonth month = YearMonth.from(first).plusMonths(step);
                    periodStart = month.atDay(1);
                    days = byMonth.isEmpty() || byMonth.contains(month.getMonthValue())
                            ? setPos(monthDays(month, byDay, byMonthDay, first.getDayOfMonth()), bySetPos)
                            : List.of();
                }
                case "YEARLY" -> {
                    // BYDAY with a position and no BYMONTH should count within the whole year; it is rare, and
                    // counted within the start's month here
                    int year = Math.toIntExact(first.getYear() + step);
                    periodStart = LocalDate.of(year, 1, 1);
                    days = setPos((byMonth.isEmpty() ? List.of(first.getMonthValue()) : byMonth).stream()
                            .flatMap(m -> monthDays(YearMonth.of(year, m), byDay, byMonthDay, first.getDayOfMonth()).stream())
                            .sorted()
                            .toList(), bySetPos);
                }
                default -> {
                    return out;
                }
            }
            for (LocalDate day : days) {
                LocalDateTime start = day.atTime(time);
                if (start.isBefore(e.start)) {
                    continue;
                }
                long t = epoch(start, e.zone);
                if (until != null && t > until) {
                    return out;
                }
                made++;
                if (t + e.length >= from && t <= to) {
                    out.add(start);
                }
                if (made == count || t > to) {
                    return out;
                }
            }
            if (epoch(periodStart.atTime(time), e.zone) > to) {
                return out;
            }
        }
        return out;
    }

    // A date-only UNTIL includes that whole day.
    static Long until(String value, ZoneId zone) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        ZoneId own = zone == null ? ZoneOffset.UTC : zone;
        When until = when(value, Map.of(), own);
        return until.zone() == null ? epoch(until.time(), own) + DAY - 1 : until.epoch();
    }

    static List<ByDay> byDay(String list) {
        List<ByDay> out = new ArrayList<>();
        for (String part : list.split(",")) {
            Matcher m = BY_DAY.matcher(part);
            if (m.matches()) {
                int position = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
                out.add(new ByDay(position, DayOfWeek.of(WEEKDAYS.indexOf(m.group(2)) + 1)));
            }
        }
        return out;
    }

    static List<Integer> ints(String list) {
        if (list == null) {
            return List.of();
        }
        return Arrays.stream(list.split(","))
                .map(String::strip)
                .filter(s -> s.matches("[+-]?\\d{1,9}"))
                .map(Integer::valueOf)
                .toList();
    }

    static int daysAfter(DayOfWeek weekStart, DayOfWeek day) {
        return Math.floorMod(day.getValue() - weekStart.getValue(), 7);
    }

    // The days of a month that match BYMONTHDAY and BYDAY, sorted. Without either: the start's day of the month.
    static List<LocalDate> monthDays(YearMonth month, List<ByDay> byDay, List<Integer> byMonthDay, int startDay) {
        int last = month.lengthOfMonth();
        Set<Integer> days = null;
        if (!byMonthDay.isEmpty()) {
            days = new TreeSet<>();
            for (int d : byMonthDay) {
                int day = d > 0 ? d : last + 1 + d;  // -1 is the last day
                if (day >= 1 && day <= last) {
                    days.add(day);
                }
            }
        }
        if (!byDay.isEmpty()) {
            Set<Integer> hits = new HashSet<>();
            for (ByDay b : byDay) {
                List<Integer> same = IntStream.rangeClosed(1, last)
                        .filter(d -> month.atDay(d).getDayOfWeek() == b.day())
                        .boxed()
                        .toList();
                int n = same.size(), pos = b.position();
                if (pos == 0) {
                    hits.addAll(same);
                } else if (pos >= -n && pos <= n) {
                    hits.add(same.get(pos > 0 ? pos - 1 : n + pos));
                }
            }
            if (days == null) {
                days = hits;
            } else {
                days.retainAll(hits);
            }
        }
        if (days == null) {
            days = startDay <= last ? Set.of(startDay) : Set.of();
        }
        return days.stream().sorted().map(month::atDay).toList();
    }

    // BYSETPOS picks from the days of one period: 1 the first, -1 the last.
    static List<LocalDate> setPos(List<LocalDate> days, List<Integer> positions) {
        if (positions.isEmpty()) {
            return days;
        }
        int n = days.size();
        return positions.stream()
                .filter(p -> p != 0 && p >= -n && p <= n)
                .map(p -> days.get(p > 0 ? p - 1 : n + p))
                .distinct()
                .sorted()
                .toList();
    }
}
