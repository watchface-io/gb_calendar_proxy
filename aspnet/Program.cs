// Calendar - GB: your own proxy, in C# (ASP.NET Core). See README.md, and ../PROTOCOL.md for what it does.
//
// The watch asks this app for a part of a Google Calendar, the app fetches the calendar's secret
// iCal address from Google and answers with the events as a small piece of JSON.
//
// Settings (environment variables, all optional):
//     PORT            the port to listen on (8080)
//     PROXY_SECRET    when set, a request must carry t=<this>: put ?t=<this> behind the address in the app
//     ICAL_TEST_FEED  tests only: a file that is read in place of the address (see ../test)
using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

var port = int.Parse(Environment.GetEnvironmentVariable("PORT") ?? "8080");
var builder = WebApplication.CreateBuilder(args);
builder.Logging.ClearProviders();  // no log: the request line holds the secret address
builder.WebHost.UseUrls($"http://0.0.0.0:{port}");
builder.WebHost.ConfigureKestrel(o => o.AddServerHeader = false);
var app = builder.Build();

// Any path, GET only
app.MapGet("/{**path}", async (HttpContext ctx) =>
{
    var (status, body) = await Proxy.Answer(Proxy.ParseQuery(ctx.Request.QueryString.Value ?? ""));
    ctx.Response.StatusCode = status;
    ctx.Response.ContentType = "application/json; charset=utf-8";
    ctx.Response.Headers.CacheControl = "no-store";
    ctx.Response.ContentLength = body.Length;
    await ctx.Response.Body.WriteAsync(body);
});

Console.Error.WriteLine($"Calendar - GB proxy on port {port}");
app.Run();

static class Proxy
{
    static readonly TimeSpan Timeout = TimeSpan.FromSeconds(8);  // seconds to wait for Google
    const int MaxBytes = 8 * 1024 * 1024;                         // a bigger calendar is refused (413)

    // Only Google's own calendar addresses are ever fetched
    static readonly Regex Url = new(@"^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics$");
    const string Holiday = "https://calendar.google.com/calendar/ical/{0}.{1}%23holiday%40group.v.calendar.google.com/public/basic.ics";

    static readonly HttpClient Http = new(new SocketsHttpHandler { AllowAutoRedirect = true })
    {
        Timeout = System.Threading.Timeout.InfiniteTimeSpan,  // the 8 seconds are set per request, for headers and body together
    };

    /// <summary>The query string as name -> first value, like Python's parse_qs: empty values are left out.</summary>
    public static Dictionary<string, string> ParseQuery(string query)
    {
        var q = new Dictionary<string, string>();
        foreach (var field in query.TrimStart('?').Split('&'))
        {
            int eq = field.IndexOf('=');
            if (eq < 0)
                continue;
            var name = WebUtility.UrlDecode(field.Substring(0, eq));
            var value = WebUtility.UrlDecode(field.Substring(eq + 1));
            if (value.Length > 0 && !q.ContainsKey(name))
                q[name] = value;
        }
        return q;
    }

    // --- Fetching --------------------------------------------------------------------------------------

    /// <summary>-> (status, text): 200 and the calendar, or the status for the watch (404 address refused,
    /// 413 too big, 502 Google down, 504 too slow).</summary>
    static async Task<(int, string)> Fetch(string url)
    {
        var test = Environment.GetEnvironmentVariable("ICAL_TEST_FEED");
        if (!string.IsNullOrEmpty(test))
            return (200, Encoding.UTF8.GetString(await File.ReadAllBytesAsync(test)));
        using var cts = new CancellationTokenSource(Timeout);
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.TryAddWithoutValidation("User-Agent", "CalendarGBProxy/1.0");
            req.Headers.TryAddWithoutValidation("Accept", "text/calendar");
            using var r = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token);
            int code = (int)r.StatusCode;
            if (code is 400 or 401 or 403 or 404 or 410)
                return (404, "");
            // A redirect that was not followed (to http): not a calendar
            if (code is 301 or 302 or 303 or 307 or 308)
                return (404, "");
            if (code < 200 || code > 299)
                return (502, "");
            // Read at most one byte more than allowed
            using var stream = await r.Content.ReadAsStreamAsync(cts.Token);
            var data = new MemoryStream();
            var buffer = new byte[81920];
            int got;
            while (data.Length <= MaxBytes && (got = await stream.ReadAsync(buffer, cts.Token)) > 0)
                data.Write(buffer, 0, got);
            if (data.Length > MaxBytes)
                return (413, "");
            // Sent on to another page (a login page): not a calendar
            if (!Url.IsMatch(r.RequestMessage?.RequestUri?.AbsoluteUri ?? ""))
                return (404, "");
            return (200, Encoding.UTF8.GetString(data.GetBuffer(), 0, (int)data.Length));
        }
        catch (OperationCanceledException) when (cts.IsCancellationRequested)
        {
            return (504, "");
        }
        catch (Exception)
        {
            return (502, "");
        }
    }

    // --- Holidays --------------------------------------------------------------------------------------

    /// <summary>The address of Google's public holiday calendar for the app's country and language numbers, null
    /// without holidays.json (next to this app or one folder up).</summary>
    static string? HolidayUrl(string? country, string? lang)
    {
        var here = AppContext.BaseDirectory;
        foreach (var path in new[] { Path.Combine(here, "holidays.json"), Path.Combine(here, "..", "holidays.json") })
        {
            if (!File.Exists(path))
                continue;
            using var table = JsonDocument.Parse(File.ReadAllText(path));
            string code = "en", own = "usa";
            var key = Calendar.Clamp(lang, 0, 1 << 30, 0).ToString();
            if (table.RootElement.GetProperty("languages").TryGetProperty(key, out var pair))
            {
                code = pair[0].GetString()!;
                own = pair[1].GetString()!;
            }
            var countries = table.RootElement.GetProperty("countries");
            long c = Calendar.Clamp(country, 0, countries.GetArrayLength(), 0);
            return string.Format(Holiday, code, c != 0 ? countries[(int)c - 1].GetString() : own);
        }
        return null;
    }

    // --- One request -----------------------------------------------------------------------------------

    /// <summary>The body of an error answer: {"err":status}.</summary>
    static byte[] Error(int status) => Encoding.UTF8.GetBytes("{\"err\":" + status + "}");

    /// <summary>One request (q: the query) -> (status, body as bytes).</summary>
    public static async Task<(int, byte[])> Answer(Dictionary<string, string> q)
    {
        var secret = Environment.GetEnvironmentVariable("PROXY_SECRET") ?? "";
        if (secret != "" && q.GetValueOrDefault("t", "") != secret)
            return (403, Error(403));
        long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        long start = Calendar.Clamp(q.GetValueOrDefault("s"), 0, 1L << 40, now);
        long end = Calendar.Clamp(q.GetValueOrDefault("e"), 0, 1L << 40, now + 366 * Calendar.Day);
        bool followUp = q.GetValueOrDefault("c") == "1";
        bool allday = q.GetValueOrDefault("a", "1") != "0";
        long size = Calendar.Clamp(q.GetValueOrDefault("mem"), 0, 1 << 30, Calendar.BytesDefault * Calendar.MemShare) / Calendar.MemShare;
        size = Math.Max(Calendar.BytesMin, Math.Min(Calendar.BytesMax, size));

        bool holidays = q.ContainsKey("hd");
        string? url;
        if (holidays)
        {
            url = HolidayUrl(q.GetValueOrDefault("hd"), q.GetValueOrDefault("l"));
            allday = true;
            if (url == null)
                return (404, Error(404));
        }
        else
        {
            url = Calendar.Strip(q.GetValueOrDefault("u", ""));
            if (!Url.IsMatch(url) || url.Length >= 400)
                return (400, Error(400));
        }

        var (status, ics) = await Fetch(url);
        if (status == 200 && !ics.Substring(0, Math.Min(2000, ics.Length)).ToUpperInvariant().Contains("BEGIN:VCALENDAR"))
            status = 422;
        if (status != 200)
            return (status, Error(status));
        if (holidays)
            ics = Calendar.NoObservances(ics);
        List<Entry> ev;
        try
        {
            ev = Calendar.Events(ics, start, end, allday);
        }
        catch (Exception)
        {
            return (422, Error(422));
        }
        // A first page: what runs at start or begins after it. A follow-up page: what begins from start on
        if (followUp)
            ev = ev.Where(e => start <= e.Start && e.Start < end).ToList();
        else
            ev = ev.Where(e => e.Start < end && e.End + (e.AllDay == 1 ? Calendar.AlldaySlack : 0) > start).ToList();
        var (part, next) = Calendar.Trim(ev, size);
        var json = "{\"e\":[" + string.Join(",", part.Select(e => Calendar.Json(e))) + "],\"x\":" + next + "}";
        return (200, Encoding.UTF8.GetBytes(json));
    }
}
