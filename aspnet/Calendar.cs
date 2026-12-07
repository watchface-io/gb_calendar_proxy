using System.Globalization;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;

// One event for the watch
record Event(long Start, long End, bool AllDay, string Title, string Place, string Description);

record Property(string Name, Dictionary<string, string> Parameters, string Value);

record Rule(string Freq, int Interval, int? Count, long? Until, List<(int Position, DayOfWeek Day)> ByDay,
    List<int> ByMonthDay, List<int> ByMonth, List<int> BySetPos, DayOfWeek WeekStart);

// A VEVENT as read from the calendar: Start is the local time in Zone, no Zone means all-day
class VEvent
{
    public string Uid { get; set; } = "";
    public string Title { get; set; } = "";
    public string Place { get; set; } = "";
    public string Description { get; set; } = "";
    public DateTime Start { get; set; }
    public TimeZoneInfo? Zone { get; set; }
    public long Length { get; set; }
    public Rule? Rule { get; set; }
    public HashSet<long> Exceptions { get; } = [];
    public long? RecurrenceId { get; set; }
    public bool Cancelled { get; set; }
    public bool AllDay => Zone is null;
}

static class Calendar
{
    // An all-day event's day is not over everywhere on earth until 14 hours after its end in UTC
    public const long AllDaySlack = 14 * 3600;
    const long Day = 86400;
    static readonly string[] DayCodes = ["SU", "MO", "TU", "WE", "TH", "FR", "SA"];

    public static List<Event> Events(string ics, long from, long to, bool allDay)
    {
        var events = Parse(ics);
        // An event with a RECURRENCE-ID replaces that one occurrence of the repeating event with its UID
        var moved = events.Where(e => e.RecurrenceId is not null).Select(e => (e.Uid, e.RecurrenceId!.Value)).ToHashSet();
        var result = new List<Event>();
        foreach (var e in events.Where(e => !e.Cancelled && (allDay || !e.AllDay)))
        {
            long slack = e.AllDay ? AllDaySlack : 0;
            List<DateTime> starts;
            try
            {
                starts = e.Rule is null ? [e.Start] : Occurrences(e, from - slack, to);
            }
            catch (ArgumentOutOfRangeException)
            {
                continue;  // one event with a broken rule doesn't take the calendar down
            }
            foreach (var start in starts)
            {
                long t = Epoch(start, e.Zone);
                if (e.Rule is not null && (e.Exceptions.Contains(t) || moved.Contains((e.Uid, t))))
                    continue;
                long end = t + e.Length;
                if (t <= to && end + slack >= from)
                    result.Add(new Event(t, end, e.AllDay, e.Title, e.Place, e.Description));
            }
        }
        return [.. result.OrderBy(e => e.Start).ThenByDescending(e => e.AllDay).ThenBy(e => e.End)];
    }

    static List<VEvent> Parse(string ics)
    {
        var lines = Unfold(ics);
        var calendarZone = lines
            .Where(line => line.StartsWith("X-WR-TIMEZONE:", StringComparison.OrdinalIgnoreCase))
            .Select(line => FindZone(line[14..].Trim()))
            .FirstOrDefault() ?? TimeZoneInfo.Utc;

        var events = new List<VEvent>();
        List<Property>? current = null;
        int depth = 0;  // components inside the event, such as a VALARM
        foreach (var property in lines.Select(SplitLine))
        {
            bool isEvent = property.Value.Equals("VEVENT", StringComparison.OrdinalIgnoreCase);
            switch (property.Name)
            {
                case "BEGIN" when current is null:
                    if (isEvent)
                    {
                        current = [];
                        depth = 0;
                    }
                    break;
                case "BEGIN":
                    depth++;
                    break;
                case "END" when current is not null && depth > 0:
                    depth--;
                    break;
                case "END" when current is not null && isEvent:
                    if (ParseEvent(current, calendarZone) is { } e)
                        events.Add(e);
                    current = null;
                    break;
                case "END":
                    break;
                default:
                    if (depth == 0)
                        current?.Add(property);
                    break;
            }
        }
        return events;
    }

    static List<string> Unfold(string text)
    {
        var lines = new List<string>();
        foreach (var line in text.Replace("\r\n", "\n").Replace('\r', '\n').Split('\n'))
        {
            if (line is [' ' or '\t', ..] && lines.Count > 0)
                lines[^1] += line[1..];
            else if (line.Length > 0)
                lines.Add(line);
        }
        return lines;
    }

    // DTSTART;TZID=Europe/Amsterdam:20261207T090000 -> DTSTART, {TZID: Europe/Amsterdam}, 20261207T090000
    static Property SplitLine(string line)
    {
        int colon = -1;
        bool quoted = false;
        for (int i = 0; i < line.Length && colon < 0; i++)
        {
            if (line[i] == '"')
                quoted = !quoted;
            else if (line[i] == ':' && !quoted)
                colon = i;
        }
        if (colon < 0)
            return new(line.ToUpperInvariant(), [], "");

        var head = line[..colon].Split(';');
        var parameters = new Dictionary<string, string>();
        foreach (var parameter in head[1..])
        {
            var pair = parameter.Split('=', 2);
            parameters[pair[0].ToUpperInvariant()] = pair.Length > 1 ? pair[1].Trim('"') : "";
        }
        return new(head[0].ToUpperInvariant(), parameters, line[(colon + 1)..]);
    }

    static VEvent? ParseEvent(List<Property> properties, TimeZoneInfo calendarZone)
    {
        var e = new VEvent();
        (DateTime Local, TimeZoneInfo? Zone)? start = null, end = null;
        long? duration = null;
        string? rule = null;
        try
        {
            foreach (var (name, parameters, value) in properties)
            {
                switch (name)
                {
                    case "DTSTART": start = ParseTime(value, parameters, calendarZone); break;
                    case "DTEND": end = ParseTime(value, parameters, calendarZone); break;
                    case "DURATION": duration = Duration(value); break;
                    case "RRULE": rule = value; break;
                    case "UID": e.Uid = value; break;
                    case "SUMMARY": e.Title = Text(value, 40); break;
                    case "LOCATION": e.Place = Text(value, 40); break;
                    case "DESCRIPTION": e.Description = Text(Plain(value), 80); break;
                    case "STATUS": e.Cancelled = value.Equals("CANCELLED", StringComparison.OrdinalIgnoreCase); break;
                    case "RECURRENCE-ID":
                        var (local, zone) = ParseTime(value, parameters, calendarZone);
                        e.RecurrenceId = Epoch(local, zone);
                        break;
                    case "EXDATE":
                        foreach (var date in value.Split(','))
                        {
                            var (exLocal, exZone) = ParseTime(date, parameters, calendarZone);
                            e.Exceptions.Add(Epoch(exLocal, exZone));
                        }
                        break;
                }
            }
            if (start is null)
                return null;

            (e.Start, e.Zone) = start.Value;
            // A timed event lasts the real time between start and end, a date (or a mix) counts in whole days
            e.Length = Math.Max(0, (end, duration) switch
            {
                ({ } t, _) when t.Zone is null || e.AllDay => (long)(t.Local - e.Start).TotalSeconds,
                ({ } t, _) => Epoch(t.Local, t.Zone) - Epoch(e.Start, e.Zone),
                (null, { } seconds) => seconds,
                _ => e.AllDay ? Day : 0,
            });
            if (rule is not null && e.RecurrenceId is null)
                e.Rule = ParseRule(rule, e.Zone);
            return e;
        }
        catch (Exception x) when (x is FormatException or ArgumentOutOfRangeException or OverflowException)
        {
            return null;  // an event that can't be read is left out, not the whole calendar
        }
    }

    static (DateTime Local, TimeZoneInfo? Zone) ParseTime(string value, Dictionary<string, string> parameters, TimeZoneInfo defaultZone)
    {
        value = value.Trim();
        if (value.Length == 8 || parameters.GetValueOrDefault("VALUE") == "DATE")
            return (DateTime.ParseExact(value[..8], "yyyyMMdd", CultureInfo.InvariantCulture), null);
        var local = DateTime.ParseExact(value[..15], "yyyyMMdd'T'HHmmss", CultureInfo.InvariantCulture);
        if (value.EndsWith('Z'))
            return (local, TimeZoneInfo.Utc);
        return (local, FindZone(parameters.GetValueOrDefault("TZID")) ?? defaultZone);
    }

    static TimeZoneInfo? FindZone(string? id) =>
        !string.IsNullOrEmpty(id) && TimeZoneInfo.TryFindSystemTimeZoneById(id, out var zone) ? zone : null;

    // Local time in a zone -> seconds since 1970. All-day dates count as UTC.
    static long Epoch(DateTime local, TimeZoneInfo? zone) =>
        new DateTimeOffset(local, zone is null ? TimeSpan.Zero : Offset(local, zone)).ToUnixTimeSeconds();

    // A time that comes twice when the clocks go back is the first one. A time that is skipped when they go
    // forward keeps the offset from before, so 2:30 becomes 3:30.
    static TimeSpan Offset(DateTime local, TimeZoneInfo zone)
    {
        if (zone.IsAmbiguousTime(local))
            return zone.GetAmbiguousTimeOffsets(local).Max();
        if (zone.IsInvalidTime(local))
            return zone.GetUtcOffset(local.AddDays(-1));
        return zone.GetUtcOffset(local);
    }

    static readonly Regex DurationText = new(@"^[+-]?P(?:([0-9]+)W)?(?:([0-9]+)D)?(?:T(?:([0-9]+)H)?(?:([0-9]+)M)?(?:([0-9]+)S)?)?$");

    static long Duration(string value)
    {
        var m = DurationText.Match(value.Trim().ToUpperInvariant());
        if (!m.Success)
            return 0;
        long Part(int i) => m.Groups[i].Success ? long.Parse(m.Groups[i].Value) : 0;
        return (Part(1) * 7 + Part(2)) * Day + Part(3) * 3600 + Part(4) * 60 + Part(5);
    }

    static readonly Regex Escaped = new(@"\\([nN,;\\])");
    static readonly Regex Whitespace = new(@"\s+");

    // A TEXT value on one line, cut to max characters
    static string Text(string value, int max)
    {
        value = Escaped.Replace(value, m => m.Groups[1].Value is "n" or "N" ? " " : m.Groups[1].Value);
        value = Whitespace.Replace(value, " ").Trim();
        var characters = value.EnumerateRunes().ToList();
        return characters.Count <= max ? value : string.Concat(characters.Take(max - 2)).TrimEnd() + "..";
    }

    static readonly Regex LineBreakTags = new(@"<br\s*/?>|</p>|</li>|</div>", RegexOptions.IgnoreCase);
    static readonly Regex Tags = new("<[^>]{0,300}>");

    // Google sends HTML in the description of events made on the web
    static string Plain(string value) =>
        WebUtility.HtmlDecode(Tags.Replace(LineBreakTags.Replace(value, "\n"), ""));

    static readonly Regex ByDayItem = new("^([+-]?[0-9]{1,2})?(SU|MO|TU|WE|TH|FR|SA)$");

    static Rule ParseRule(string text, TimeZoneInfo? zone)
    {
        var parts = new Dictionary<string, string>();
        foreach (var part in text.ToUpperInvariant().Split(';'))
            if (part.Split('=', 2) is [var key, var value])
                parts[key] = value;
        string Get(string key) => parts.GetValueOrDefault(key, "");

        static List<int> Numbers(string list)
        {
            var numbers = new List<int>();
            foreach (var item in list.Split(','))
                if (int.TryParse(item, out int n))
                    numbers.Add(n);
            return numbers;
        }

        long? until = null;
        if (Get("UNTIL") is { Length: > 0 } untilText)
        {
            var (local, untilZone) = ParseTime(untilText, [], zone ?? TimeZoneInfo.Utc);
            // UNTIL as a date includes that whole day
            until = untilZone is null ? Epoch(local, zone) + Day - 1 : Epoch(local, untilZone);
        }

        var byDay = new List<(int, DayOfWeek)>();
        foreach (var item in Get("BYDAY").Split(','))
        {
            var m = ByDayItem.Match(item);
            if (m.Success)
                byDay.Add((m.Groups[1].Success ? int.Parse(m.Groups[1].Value) : 0, (DayOfWeek)Array.IndexOf(DayCodes, m.Groups[2].Value)));
        }

        int weekStart = Array.IndexOf(DayCodes, Get("WKST"));
        return new Rule(
            Freq: Get("FREQ"),
            Interval: int.TryParse(Get("INTERVAL"), out int interval) ? Math.Max(1, interval) : 1,
            Count: int.TryParse(Get("COUNT"), out int count) && count > 0 ? count : null,
            Until: until,
            ByDay: byDay,
            ByMonthDay: Numbers(Get("BYMONTHDAY")),
            ByMonth: Numbers(Get("BYMONTH")),
            BySetPos: Numbers(Get("BYSETPOS")),
            WeekStart: weekStart < 0 ? DayOfWeek.Monday : (DayOfWeek)weekStart);
    }

    // The local start times of a repeating event that may overlap from..to (seconds since 1970)
    static List<DateTime> Occurrences(VEvent e, long from, long to)
    {
        var rule = e.Rule!;
        var starts = new List<DateTime>();
        long periodLength = rule.Freq switch { "DAILY" => 1, "WEEKLY" => 7, "MONTHLY" => 31, "YEARLY" => 366, _ => 0 } * Day;
        if (periodLength == 0)
            return starts;

        // Without COUNT there is no need to walk through the past
        int skip = 0;
        long gap = from - e.Length - Epoch(e.Start, e.Zone);
        if (rule.Count is null && gap > 0)
            skip = (int)Math.Max(0, gap / (periodLength * rule.Interval) - 1);

        var timeOfDay = TimeOnly.FromDateTime(e.Start);
        int made = 0;
        for (int n = skip; n < skip + 20000; n++)
        {
            var (first, days) = Period(rule, DateOnly.FromDateTime(e.Start), n);
            if (rule.BySetPos.Count > 0)
                days = [.. rule.BySetPos.SelectMany(pos => Nth(days, pos)).Distinct().Order()];
            foreach (var day in days)
            {
                var start = day.ToDateTime(timeOfDay);
                if (start < e.Start)
                    continue;
                long t = Epoch(start, e.Zone);
                if (t > rule.Until)
                    return starts;
                made++;
                if (t + e.Length >= from && t <= to)
                    starts.Add(start);
                if (made == rule.Count || t > to)
                    return starts;
            }
            if (Epoch(first.ToDateTime(timeOfDay), e.Zone) > to)
                break;
        }
        return starts;
    }

    // The n-th period (day, week, month or year) of a rule: the day it begins and its candidate days, in order
    static (DateOnly First, List<DateOnly> Days) Period(Rule rule, DateOnly startDay, int n)
    {
        bool InMonths(DateOnly day) => rule.ByMonth.Count == 0 || rule.ByMonth.Contains(day.Month);

        switch (rule.Freq)
        {
            case "DAILY":
                var day = startDay.AddDays(n * rule.Interval);
                bool match = InMonths(day)
                    && (rule.ByDay.Count == 0 || rule.ByDay.Any(b => b.Day == day.DayOfWeek))
                    && (rule.ByMonthDay.Count == 0 || rule.ByMonthDay.Contains(day.Day));
                return (day, match ? [day] : []);

            case "WEEKLY":
                var week = startDay.AddDays(7 * n * rule.Interval - Mod7(startDay.DayOfWeek - rule.WeekStart));
                var offsets = rule.ByDay.Count > 0
                    ? rule.ByDay.Select(b => Mod7(b.Day - rule.WeekStart)).Order().ToList()
                    : [Mod7(startDay.DayOfWeek - rule.WeekStart)];
                return (week, [.. offsets.Select(week.AddDays).Where(InMonths)]);

            case "MONTHLY":
                var month = new DateOnly(startDay.Year, startDay.Month, 1).AddMonths(n * rule.Interval);
                return (month, InMonths(month) ? MonthDays(month.Year, month.Month, rule, startDay.Day) : []);

            default:
                int year = startDay.Year + n * rule.Interval;
                var months = rule.ByMonth.Count > 0 ? rule.ByMonth : [startDay.Month];
                return (new DateOnly(year, 1, 1), [.. months.SelectMany(m => MonthDays(year, m, rule, startDay.Day)).Order()]);
        }
    }

    // The days of a month that match BYDAY (with or without a position) and BYMONTHDAY, in order
    static List<DateOnly> MonthDays(int year, int month, Rule rule, int startDay)
    {
        int last = DateTime.DaysInMonth(year, month);
        if (rule.ByDay.Count == 0 && rule.ByMonthDay.Count == 0)
            return startDay <= last ? [new DateOnly(year, month, startDay)] : [];

        var all = Enumerable.Range(1, last).Select(d => new DateOnly(year, month, d)).ToList();
        IEnumerable<DateOnly> days = all;
        if (rule.ByMonthDay.Count > 0)  // -1 is the last day
            days = days.Where(d => rule.ByMonthDay.Contains(d.Day) || rule.ByMonthDay.Contains(d.Day - last - 1));
        if (rule.ByDay.Count > 0)
        {
            var hits = rule.ByDay.SelectMany(b =>
            {
                var same = all.Where(d => d.DayOfWeek == b.Day).ToList();
                return b.Position == 0 ? same : Nth(same, b.Position);
            }).ToHashSet();
            days = days.Where(hits.Contains);
        }
        return [.. days];
    }

    // The n-th day of a list, counted from the end when n is negative (BYDAY -1SU, BYSETPOS)
    static List<DateOnly> Nth(List<DateOnly> days, int n) =>
        n > 0 && n <= days.Count ? [days[n - 1]]
        : n < 0 && -n <= days.Count ? [days[^-n]]
        : [];

    static int Mod7(int x) => (x % 7 + 7) % 7;

    static readonly Regex Folds = new(@"\r?\n[ \t]");
    static readonly Regex EventStart = new("(?=BEGIN:VEVENT)");
    static readonly Regex TwoLineDescription = new(@"^DESCRIPTION[^:\n]*:.*\\n", RegexOptions.Multiline);

    // Google's holiday calendars also hold observances (Black Friday, the clock change). Their description has a
    // second line, a public holiday's has not.
    public static string WithoutObservances(string ics) =>
        string.Concat(EventStart.Split(Folds.Replace(ics, "")).Where(part => !TwoLineDescription.IsMatch(part)));

    // The JSON answer with the events that fit in `size` bytes. The first three always go, without their
    // description when that helps. Events with the same start stay together: the next page begins at a start.
    public static string Page(List<Event> events, int size)
    {
        var items = new List<string>();
        long next = 0;
        int used = 16;  // {"e":[],"x":...}
        for (int i = 0; i < events.Count; i++)
        {
            var json = Json(events[i]);
            if (used + Encoding.UTF8.GetByteCount(json) + 1 > size)
            {
                if (i >= 3 && events[i].Start != events[i - 1].Start)
                {
                    next = events[i].Start;
                    break;
                }
                if (i < 3)
                    json = Json(events[i] with { Description = "" });
            }
            items.Add(json);
            used += Encoding.UTF8.GetByteCount(json) + 1;
        }
        return string.Create(CultureInfo.InvariantCulture, $"{{\"e\":[{string.Join(",", items)}],\"x\":{next}}}");
    }

    static string Json(Event e) => string.Create(CultureInfo.InvariantCulture,
        $"[{e.Start},{e.End},{(e.AllDay ? 1 : 0)},{Quote(e.Title)},{Quote(e.Place)},{Quote(e.Description)}]");

    // Escapes only what JSON requires. System.Text.Json also escapes emoji, which makes the answer bigger.
    static string Quote(string text)
    {
        var json = new StringBuilder("\"");
        foreach (char c in text)
        {
            if (c is '"' or '\\')
                json.Append('\\').Append(c);
            else if (c < ' ')
                json.Append($"\\u{(int)c:x4}");
            else
                json.Append(c);
        }
        return json.Append('"').ToString();
    }
}
