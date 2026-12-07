// Calendar - GB proxy: iCal text -> events, repeating events, pages of JSON.
// A port of ../python/proxy.py (the reference, see ../PROTOCOL.md): same functions, same names where natural.
using System.Globalization;
using System.Net;
using System.Numerics;
using System.Text;
using System.Text.RegularExpressions;

/// <summary>One event as read from the calendar. Start is the local time in Tz; Tz null means all-day.</summary>
class Event
{
    public string Uid = "";
    public Dictionary<string, string>? Rrule;
    public HashSet<long> Exdates = new();
    public long? Rid;
    public string Title = "", Loc = "", Desc = "";
    public bool Cancelled;
    public DateTime Start;
    public TimeZoneInfo? Tz;
    public long Len;
}

/// <summary>One event for the watch: [start, end, all-day, title, place, description].</summary>
record Entry(long Start, long End, int AllDay, string Title, string Loc, string Desc);

static class Calendar
{
    public const int BytesMin = 700, BytesMax = 7000, BytesDefault = 3000;  // the size of an answer
    public const int MemShare = 5;                // an answer may take 1/5 of the watch's free memory (mem)
    const int First = 3;                          // the first events always go, without their description when it is tight
    const int TextMax = 40;                       // title / location characters
    const int DescMax = 80;                       // description characters
    public const long AlldaySlack = 14 * 3600;    // an all-day event still runs somewhere on earth this long after its UTC end
    public const long Day = 86400;

    static readonly TimeZoneInfo Utc = TimeZoneInfo.Utc;
    static readonly Dictionary<string, int> Wd = new()
    {
        ["MO"] = 0, ["TU"] = 1, ["WE"] = 2, ["TH"] = 3, ["FR"] = 4, ["SA"] = 5, ["SU"] = 6,
    };

    /// <summary>v as a whole number between lo and hi, def when it is not a number.</summary>
    public static long Clamp(string? v, long lo, long hi, long def)
    {
        if (v == null || !BigInteger.TryParse(v, NumberStyles.Integer, CultureInfo.InvariantCulture, out var n))
            return def;
        return (long)BigInteger.Max(lo, BigInteger.Min(hi, n));
    }

    // --- Python's idea of white space (str.split, str.strip) -----------------------------------------

    /// <summary>White space as Python sees it: .NET's plus the four separators \x1c-\x1f.</summary>
    static bool IsSpace(char c) => char.IsWhiteSpace(c) || (c >= '\x1c' && c <= '\x1f');

    /// <summary>s without white space at both ends, like Python's strip().</summary>
    public static string Strip(string s)
    {
        int a = 0, b = s.Length;
        while (a < b && IsSpace(s[a])) a++;
        while (b > a && IsSpace(s[b - 1])) b--;
        return s.Substring(a, b - a);
    }

    // --- iCal text -> events ---------------------------------------------------------------------------

    /// <summary>Content lines: a line starting with a space or tab continues the one before.</summary>
    static List<string> Unfold(string text)
    {
        var output = new List<string>();
        foreach (var line in text.Replace("\r\n", "\n").Replace("\r", "\n").Split('\n'))
        {
            if (line.Length > 0 && (line[0] == ' ' || line[0] == '\t') && output.Count > 0)
                output[^1] += line.Substring(1);
            else if (line.Length > 0)
                output.Add(line);
        }
        return output;
    }

    /// <summary>'DTSTART;TZID=Europe/Amsterdam:2026...' -> ("DTSTART", {TZID: Europe/Amsterdam}, "2026...").</summary>
    static (string Name, Dictionary<string, string> Params, string Value) SplitLine(string line)
    {
        bool quoted = false;
        int colon = -1;
        for (int i = 0; i < line.Length; i++)
        {
            if (line[i] == '"')
                quoted = !quoted;
            else if (line[i] == ':' && !quoted)
            {
                colon = i;
                break;
            }
        }
        var pars = new Dictionary<string, string>();
        if (colon < 0)
            return (line.ToUpperInvariant(), pars, "");
        var parts = line.Substring(0, colon).Split(';');
        foreach (var p in parts.Skip(1))
        {
            int eq = p.IndexOf('=');
            string k = eq < 0 ? p : p.Substring(0, eq), v = eq < 0 ? "" : p.Substring(eq + 1);
            pars[k.ToUpperInvariant()] = v.Trim('"');
        }
        return (parts[0].ToUpperInvariant(), pars, line.Substring(colon + 1));
    }

    static readonly Regex Escaped = new(@"\\([nN,;\\])");
    static readonly Regex Spaces = new(@"[\s\x1c-\x1f]+");

    /// <summary>Unescape and flatten a TEXT value, cut to n characters (counted as Python does: code points).</summary>
    static string Text(string v, int n = TextMax)
    {
        v = Escaped.Replace(v, m => m.Groups[1].Value is "n" or "N" ? " " : m.Groups[1].Value);
        v = Spaces.Replace(v, " ").Trim(' ');
        var chars = v.EnumerateRunes().ToList();
        if (chars.Count <= n)
            return v;
        return string.Concat(chars.Take(n - 2).Select(r => r.ToString())).TrimEnd(' ') + "..";
    }

    static readonly Regex Breaks = new(@"<br\s*/?>|</p>|</li>|</div>", RegexOptions.IgnoreCase);
    static readonly Regex Tags = new(@"<[^>]{0,300}>");

    /// <summary>A description as plain text: Google sends HTML for events made on the web.</summary>
    static string Plain(string v)
    {
        v = Breaks.Replace(v, "\n");
        v = Tags.Replace(v, "");
        return WebUtility.HtmlDecode(v).Replace(' ', ' ');
    }

    /// <summary>The time zone with this IANA name, def when there is no name or it is unknown.</summary>
    static TimeZoneInfo? Zone(string? name, TimeZoneInfo? def)
    {
        if (string.IsNullOrEmpty(name))
            return def;
        try
        {
            return TimeZoneInfo.FindSystemTimeZoneById(name);
        }
        catch (Exception)
        {
            return def;
        }
    }

    /// <summary>A DATE or DATE-TIME -> (local date and time, zone or null for all-day). UTC times get zone UTC.</summary>
    static (DateTime, TimeZoneInfo?) When(Dictionary<string, string> pars, string value, TimeZoneInfo? defaultTz)
    {
        value = Strip(value);
        if ((pars.TryGetValue("VALUE", out var type) && type == "DATE") || value.Length == 8)
            return (DateTime.ParseExact(Head(value, 8), "yyyyMMdd", CultureInfo.InvariantCulture), null);
        var d = DateTime.ParseExact(Head(value, 15), "yyyyMMdd'T'HHmmss", CultureInfo.InvariantCulture);
        if (value.EndsWith('Z'))
            return (d, Utc);
        return (d, Zone(pars.GetValueOrDefault("TZID"), defaultTz));
    }

    /// <summary>The first n characters of s (all of s when it is shorter).</summary>
    static string Head(string s, int n) => s.Length <= n ? s : s.Substring(0, n);

    /// <summary>Local date and time in tz -> seconds since 1970. All-day (tz null): as UTC.</summary>
    public static long Epoch(DateTime d, TimeZoneInfo? tz)
    {
        long offset = tz == null ? 0 : (long)UtcOffset(d, tz).TotalSeconds;
        return (d.Ticks - DateTime.UnixEpoch.Ticks) / TimeSpan.TicksPerSecond - offset;
    }

    /// <summary>The offset from UTC of a local time in tz. A time that comes twice (autumn) or not at all (spring)
    /// gets the offset from before the clock change, as Python's zoneinfo does (fold=0).</summary>
    static TimeSpan UtcOffset(DateTime d, TimeZoneInfo tz)
    {
        if (tz.IsAmbiguousTime(d))
            return tz.GetAmbiguousTimeOffsets(d).Max();  // the first time round: the larger offset
        if (tz.IsInvalidTime(d))
            return tz.GetUtcOffset(d.AddDays(-1));        // in the skipped hour: the offset of the day before
        return tz.GetUtcOffset(d);
    }

    /// <summary>-> (events, calendar zone).</summary>
    static (List<Event>, TimeZoneInfo) Parse(string ics)
    {
        var lines = Unfold(ics);
        TimeZoneInfo calTz = Utc;
        foreach (var ln in lines)
        {
            if (ln.ToUpperInvariant().StartsWith("X-WR-TIMEZONE:", StringComparison.Ordinal))
            {
                calTz = Zone(Strip(ln.Substring(ln.IndexOf(':') + 1)), Utc)!;
                break;
            }
        }
        var events = new List<Event>();
        List<(string, Dictionary<string, string>, string)>? raw = null;  // the lines of the event being read
        int depth = 0;                                                  // VALARM inside
        foreach (var ln in lines)
        {
            var (name, pars, value) = SplitLine(ln);
            if (name == "BEGIN")
            {
                if (value.ToUpperInvariant() == "VEVENT" && raw == null)
                {
                    raw = new();
                    depth = 0;
                }
                else if (raw != null)
                    depth++;
                continue;
            }
            if (name == "END")
            {
                if (raw != null)
                {
                    if (depth > 0)
                        depth--;
                    else if (value.ToUpperInvariant() == "VEVENT")
                    {
                        var e = ParseEvent(raw, calTz);
                        if (e != null)
                            events.Add(e);
                        raw = null;
                    }
                }
                continue;
            }
            if (raw != null && depth == 0)
                raw.Add((name, pars, value));
        }
        return (events, calTz);
    }

    /// <summary>The lines of one VEVENT -> an event, null when it has no start or a date that cannot be read.</summary>
    static Event? ParseEvent(List<(string, Dictionary<string, string>, string)> raw, TimeZoneInfo calTz)
    {
        var e = new Event();
        (DateTime, TimeZoneInfo?)? start = null, end = null;
        long? dur = null;
        try
        {
            foreach (var (name, pars, value) in raw)
            {
                switch (name)
                {
                    case "DTSTART": start = When(pars, value, calTz); break;
                    case "DTEND": end = When(pars, value, calTz); break;
                    case "DURATION": dur = Duration(value); break;
                    case "UID": e.Uid = value; break;
                    case "RRULE":
                        e.Rrule = new();
                        foreach (var p in value.ToUpperInvariant().Split(';'))
                        {
                            int eq = p.IndexOf('=');
                            if (eq >= 0)
                                e.Rrule[p.Substring(0, eq)] = p.Substring(eq + 1);
                        }
                        break;
                    case "EXDATE":
                        foreach (var v in value.Split(','))
                        {
                            var (d, tz) = When(pars, v, calTz);
                            e.Exdates.Add(Epoch(d, tz));
                        }
                        break;
                    case "RECURRENCE-ID":
                        var (rd, rtz) = When(pars, value, calTz);
                        e.Rid = Epoch(rd, rtz);
                        break;
                    case "SUMMARY": e.Title = Text(value); break;
                    case "LOCATION": e.Loc = Text(value); break;
                    case "DESCRIPTION": e.Desc = Text(Plain(value), DescMax); break;
                    case "STATUS": if (value.ToUpperInvariant() == "CANCELLED") e.Cancelled = true; break;
                }
            }
        }
        catch (Exception x) when (x is FormatException or ArgumentOutOfRangeException or OverflowException)
        {
            return null;
        }
        if (start == null)
            return null;
        (e.Start, e.Tz) = start.Value;
        // Length in seconds: wall clock for local times (a 9-10 meeting stays 9-10 across a clock change)
        if (end != null)
        {
            var (endTime, endTz) = end.Value;
            e.Len = endTz == null || e.Tz == null
                ? (long)(endTime - e.Start).TotalSeconds
                : Epoch(endTime, endTz) - Epoch(e.Start, e.Tz);
        }
        else if (dur != null)
            e.Len = dur.Value;
        else
            e.Len = e.Tz == null ? 86400 : 0;
        if (e.Len < 0)
            e.Len = 0;
        return e;
    }

    static readonly Regex DurationText = new(@"^([+-])?P(?:([0-9]+)W)?(?:([0-9]+)D)?(?:T(?:([0-9]+)H)?(?:([0-9]+)M)?(?:([0-9]+)S)?)?$");

    /// <summary>An iCal DURATION ('PT1H30M') in seconds; 0 when it cannot be read. The sign is ignored, as in the reference.</summary>
    static long Duration(string v)
    {
        var m = DurationText.Match(Strip(v).ToUpperInvariant());
        if (!m.Success)
            return 0;
        long N(int g) => m.Groups[g].Success ? long.Parse(m.Groups[g].Value, CultureInfo.InvariantCulture) : 0;
        return (N(2) * 7 + N(3)) * 86400 + N(4) * 3600 + N(5) * 60 + N(6);
    }

    // --- Repeating events ------------------------------------------------------------------------------

    static readonly Regex ByDayText = new(@"^([+-]?[0-9]+)?(MO|TU|WE|TH|FR|SA|SU)$");

    /// <summary>BYDAY -> (position or 0, weekday with Monday 0) pairs.</summary>
    static List<(int Pos, int Wd)> ByDay(Dictionary<string, string> rule)
    {
        var output = new List<(int, int)>();
        foreach (var p in rule.GetValueOrDefault("BYDAY", "").Split(','))
        {
            var m = ByDayText.Match(p);
            // A position beyond +-1000 never matches, the same as any other too large position
            if (m.Success)
                output.Add(((int)Clamp(m.Groups[1].Success ? m.Groups[1].Value : "0", -1000, 1000, 0), Wd[m.Groups[2].Value]));
        }
        return output;
    }

    /// <summary>A list of whole numbers in the rule (BYMONTHDAY, BYMONTH, BYSETPOS); what is not a number is left out.</summary>
    static List<int> Ints(Dictionary<string, string> rule, string key)
    {
        var output = new List<int>();
        foreach (var p in rule.GetValueOrDefault(key, "").Split(','))
        {
            // Numbers beyond +-1000000 behave the same as any other too large number: no such day, month or position
            if (BigInteger.TryParse(p, NumberStyles.Integer, CultureInfo.InvariantCulture, out _))
                output.Add((int)Clamp(p, -1_000_000, 1_000_000, 0));
        }
        return output;
    }

    /// <summary>The weekday with Monday 0 and Sunday 6, as Python's weekday().</summary>
    static int Weekday(DateOnly d) => ((int)d.DayOfWeek + 6) % 7;

    /// <summary>x modulo 7, never negative (as Python's %).</summary>
    static int Mod7(int x) => ((x % 7) + 7) % 7;

    /// <summary>Days of month m that match (BYDAY with or without a position, BYMONTHDAY), sorted.</summary>
    static List<int> MonthDays(int y, int m, List<(int Pos, int Wd)> byday, List<int> bymonthday, int startDay)
    {
        int last = DateTime.DaysInMonth(y, m);
        HashSet<int>? days = null;
        if (bymonthday.Count > 0)
            days = bymonthday.Select(d => d > 0 ? d : last + 1 + d).Where(d => 1 <= d && d <= last).ToHashSet();
        if (byday.Count > 0)
        {
            var hit = new HashSet<int>();
            foreach (var (pos, wd) in byday)
            {
                var same = Enumerable.Range(1, last).Where(d => Weekday(new DateOnly(y, m, d)) == wd).ToList();
                if (pos == 0)
                    hit.UnionWith(same);
                else if (-same.Count <= pos && pos <= same.Count)
                    hit.Add(pos > 0 ? same[pos - 1] : same[same.Count + pos]);
            }
            if (days == null)
                days = hit;
            else
                days.IntersectWith(hit);
        }
        days ??= startDay <= last ? new HashSet<int> { startDay } : new HashSet<int>();
        return days.OrderBy(d => d).ToList();
    }

    /// <summary>BYSETPOS: only the n-th (or n-th from the end) of the days of one period.</summary>
    static List<DateOnly> SetPos(List<DateOnly> items, Dictionary<string, string> rule)
    {
        var pos = Ints(rule, "BYSETPOS");
        if (pos.Count == 0)
            return items;
        var output = new List<DateOnly>();
        foreach (var p in pos)
        {
            if (1 <= p && p <= items.Count)
                output.Add(items[p - 1]);
            else if (-items.Count <= p && p <= -1)
                output.Add(items[items.Count + p]);
        }
        return output.Distinct().OrderBy(d => d).ToList();
    }

    /// <summary>Start times (local, in the event's zone) of a repeating event whose occurrence may overlap [lo, hi] (epoch).</summary>
    static List<DateTime> Occurrences(Event e, long lo, long hi)
    {
        var rule = e.Rrule!;
        DateTime start = e.Start;
        TimeZoneInfo? tz = e.Tz;
        string? freq = rule.GetValueOrDefault("FREQ");
        int interval = (int)Math.Max(1, Clamp(rule.GetValueOrDefault("INTERVAL"), 1, 10000, 1));
        long count = Clamp(rule.GetValueOrDefault("COUNT"), 1, 100000, 0);
        long? until = null;
        if (!string.IsNullOrEmpty(rule.GetValueOrDefault("UNTIL")))
        {
            try
            {
                var (d, utz) = When(new(), rule["UNTIL"], tz ?? Utc);
                // A date-only UNTIL includes that whole day
                until = Epoch(d, utz ?? tz ?? Utc) + (utz == null ? 86399 : 0);
            }
            catch (FormatException)
            {
            }
        }
        var byday = ByDay(rule);
        var bymonthday = Ints(rule, "BYMONTHDAY");
        var bymonth = Ints(rule, "BYMONTH");
        int wkst = Wd.GetValueOrDefault(rule.GetValueOrDefault("WKST", "MO"), 0);
        var tod = TimeOnly.FromDateTime(start);
        var output = new List<DateTime>();
        long made = 0;
        int steps = 0;

        // One candidate date: false when the rule is over
        bool Emit(DateOnly day)
        {
            var d = day.ToDateTime(tod);
            if (d < start)
                return true;
            long t = Epoch(d, tz);
            if (until != null && t > until)
                return false;
            made++;
            if (t + e.Len >= lo && t <= hi)
                output.Add(d);
            if (count != 0 && made >= count)
                return false;
            return t <= hi;
        }

        // All candidate dates of one period: false when the rule is over
        bool EmitAll(List<DateOnly> days)
        {
            foreach (var d in days)
                if (!Emit(d))
                    return false;
            return true;
        }

        var day0 = DateOnly.FromDateTime(start);
        // Without COUNT the past can be skipped: jump whole periods to just before lo
        long skip = 0;
        if (count == 0)
        {
            long gap = lo - e.Len - Epoch(start, tz);
            if (gap > 0)
            {
                long per = freq switch { "DAILY" => 86400, "WEEKLY" => 7 * 86400, "MONTHLY" => 31 * 86400, "YEARLY" => 366 * 86400, _ => 0 };
                if (per != 0)
                    skip = Math.Max(0, gap / (per * interval) - 1);
            }
        }
        int n = (int)skip;
        while (steps < 20000)
        {
            steps++;
            if (freq == "DAILY")
            {
                var day = day0.AddDays(n * interval);
                bool ok = (byday.Count == 0 || byday.Any(b => b.Wd == Weekday(day)))
                    && (bymonth.Count == 0 || bymonth.Contains(day.Month))
                    && (bymonthday.Count == 0 || bymonthday.Contains(day.Day));
                if (ok && !Emit(day))
                    break;
                if (!ok && Epoch(day.ToDateTime(tod), tz) > hi)
                    break;
            }
            else if (freq == "WEEKLY")
            {
                var week = day0.AddDays(-Mod7(Weekday(day0) - wkst)).AddDays(7 * n * interval);
                var wds = byday.Count > 0
                    ? byday.Select(b => Mod7(b.Wd - wkst)).OrderBy(w => w).ToList()
                    : new List<int> { Mod7(Weekday(day0) - wkst) };
                var days = wds.Select(w => week.AddDays(w)).Where(d => bymonth.Count == 0 || bymonth.Contains(d.Month)).ToList();
                if (!EmitAll(SetPos(days, rule)))
                    break;
                if (Epoch(week.ToDateTime(tod), tz) > hi)
                    break;
            }
            else if (freq == "MONTHLY")
            {
                int mi = day0.Year * 12 + day0.Month - 1 + n * interval;
                int y = mi / 12, m = mi % 12 + 1;
                var days = bymonth.Count > 0 && !bymonth.Contains(m)
                    ? new List<DateOnly>()
                    : MonthDays(y, m, byday, bymonthday, day0.Day).Select(d => new DateOnly(y, m, d)).ToList();
                if (!EmitAll(SetPos(days, rule)))
                    break;
                if (Epoch(new DateTime(y, m, 1), tz) > hi)
                    break;
            }
            else if (freq == "YEARLY")
            {
                int y = day0.Year + n * interval;
                if (y > 9000)
                    break;
                var days = new List<DateOnly>();
                foreach (var m in bymonth.Count > 0 ? bymonth : new List<int> { day0.Month })
                {
                    if (byday.Count > 0 || bymonthday.Count > 0 || bymonth.Count > 0)
                        // BYDAY with a position and no BYMONTH counts within the year; rare, treated per start month
                        days.AddRange(MonthDays(y, m, byday, bymonthday, day0.Day).Select(d => new DateOnly(y, m, d)));
                    else if (day0.Day <= DateTime.DaysInMonth(y, m))
                        days.Add(new DateOnly(y, m, day0.Day));
                }
                if (!EmitAll(SetPos(days.OrderBy(d => d).ToList(), rule)))
                    break;
                if (Epoch(new DateTime(y, 1, 1), tz) > hi)
                    break;
            }
            else
                break;
            n++;
        }
        return output;
    }

    /// <summary>All events that run or start between lo and hi (epoch), by start.</summary>
    public static List<Entry> Events(string ics, long lo, long hi, bool allday)
    {
        var (evs, _) = Parse(ics);
        // Changed single occurrences replace the one the rule gives: (uid, original start)
        var moved = evs.Where(e => e.Rid != null).Select(e => (e.Uid, e.Rid!.Value)).ToHashSet();
        var output = new List<Entry>();
        foreach (var e in evs)
        {
            bool ad = e.Tz == null;
            if ((ad && !allday) || e.Cancelled)
                continue;
            long slack = ad ? AlldaySlack : 0;
            bool repeats = e.Rrule != null && e.Rrule.Count > 0 && e.Rid == null;
            var starts = repeats ? Occurrences(e, lo - slack, hi) : new List<DateTime> { e.Start };
            foreach (var s in starts)
            {
                long t = Epoch(s, e.Tz);
                if (repeats && (e.Exdates.Contains(t) || moved.Contains((e.Uid, t))))
                    continue;
                long end = t + e.Len;
                if (t > hi || end + slack <= lo)
                    continue;
                output.Add(new Entry(t, end, ad ? 1 : 0, e.Title, e.Loc, e.Desc));
            }
        }
        // By start, then all-day first, then by end (a stable sort: same order as the calendar otherwise)
        return output.OrderBy(x => x.Start).ThenByDescending(x => x.AllDay).ThenBy(x => x.End).ToList();
    }

    // --- Holidays --------------------------------------------------------------------------------------

    static readonly Regex Folds = new(@"\r?\n[ \t]");
    static readonly Regex EventStart = new(@"(?=BEGIN:VEVENT)");
    static readonly Regex TwoLines = new(@"^DESCRIPTION[^:\n]*:.*\\n", RegexOptions.Multiline);

    /// <summary>The holiday calendar without its observances (Black Friday, the clock change): their description
    /// has a second line, a public holiday's has one.</summary>
    public static string NoObservances(string ics)
    {
        var parts = EventStart.Split(Folds.Replace(ics, ""));
        return string.Concat(parts.Where(x => !TwoLines.IsMatch(x)));
    }

    // --- Pages -----------------------------------------------------------------------------------------

    /// <summary>-> (the first events that fit in size bytes of JSON, the start of the first one left out or 0).
    /// The first few always go, without description when that helps. Events with the same start stay
    /// together, so the next page can go on from that start.</summary>
    public static (List<Entry>, long) Trim(List<Entry> ev, long size)
    {
        var output = new List<Entry>();
        long used = 16;
        for (int i = 0; i < ev.Count; i++)
        {
            var e = ev[i];
            long b = Bytes(Json(e)) + 1;
            if (used + b > size)
            {
                if (i >= First && e.Start != output[^1].Start)
                    return (output, e.Start);
                if (i < First)
                {
                    e = e with { Desc = "" };
                    b = Bytes(Json(e)) + 1;
                }
            }
            output.Add(e);
            used += b;
        }
        return (output, 0);
    }

    /// <summary>The size of a text in UTF-8 bytes.</summary>
    public static int Bytes(string s) => Encoding.UTF8.GetByteCount(s);

    /// <summary>One event as compact JSON: [start,end,allday,"title","place","description"].</summary>
    public static string Json(Entry e) =>
        string.Create(CultureInfo.InvariantCulture, $"[{e.Start},{e.End},{e.AllDay},{Json(e.Title)},{Json(e.Loc)},{Json(e.Desc)}]");

    /// <summary>A JSON string as Python writes it (ensure_ascii=False): only quote, backslash and control characters escaped.</summary>
    public static string Json(string s)
    {
        var sb = new StringBuilder("\"");
        foreach (char c in s)
        {
            switch (c)
            {
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                case '\b': sb.Append("\\b"); break;
                case '\f': sb.Append("\\f"); break;
                default:
                    if (c < 0x20)
                        sb.Append("\\u").Append(((int)c).ToString("x4"));
                    else
                        sb.Append(c);
                    break;
            }
        }
        return sb.Append('"').ToString();
    }
}
