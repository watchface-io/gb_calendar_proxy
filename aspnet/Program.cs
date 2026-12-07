// Calendar - GB: your own proxy, see README.md and ../PROTOCOL.md.
// Settings: PORT (8080), PROXY_SECRET (a request must then carry t=<secret>),
// ICAL_TEST_FEED (tests only: a file that is read in place of Google).
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

var port = Environment.GetEnvironmentVariable("PORT") ?? "8080";
var builder = WebApplication.CreateBuilder(args);
builder.Logging.ClearProviders();  // ASP.NET logs every request line, and that holds the secret calendar address
var app = builder.Build();

app.MapGet("/{**path}", async (HttpContext context) =>
{
    var (status, json) = await Proxy.Answer(context.Request.Query);
    context.Response.Headers.CacheControl = "no-store";
    return Results.Text(json, "application/json", Encoding.UTF8, status);
});

Console.Error.WriteLine($"Calendar - GB proxy on port {port}");
app.Run($"http://0.0.0.0:{port}");

record HolidayTable(Dictionary<string, string[]> Languages, string[] Countries);

static class Proxy
{
    const int MaxBytes = 8 * 1024 * 1024;
    static readonly TimeSpan Timeout = TimeSpan.FromSeconds(8);
    static readonly string? Secret = Environment.GetEnvironmentVariable("PROXY_SECRET");
    static readonly string? TestFeed = Environment.GetEnvironmentVariable("ICAL_TEST_FEED");

    // Only Google's own calendar addresses are ever fetched
    static readonly Regex GoogleCalendar = new(@"^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9%._@~+\-]+/[A-Za-z0-9\-]+/[a-z]+\.ics$");

    static readonly HttpClient Http = new()
    {
        DefaultRequestHeaders = { { "User-Agent", "CalendarGBProxy/1.0" }, { "Accept", "text/calendar" } },
    };

    public static async Task<(int Status, string Json)> Answer(IQueryCollection query)
    {
        string? Param(string name) => query[name].FirstOrDefault();
        long Number(string name, long fallback) => long.TryParse(Param(name), out var n) ? n : fallback;

        if (!string.IsNullOrEmpty(Secret) && Param("t") != Secret)
            return Error(403);

        long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        long from = Number("s", now);
        long to = Number("e", now + 366 * 86400);
        bool allDay = Param("a") != "0";
        int size = (int)Math.Clamp(Number("mem", 15000) / 5, 700, 7000);

        bool holidays = query.ContainsKey("hd");
        string? url;
        if (holidays)
        {
            url = HolidayUrl(Param("hd"), Param("l"));
            if (url is null)
                return Error(404);
            allDay = true;
        }
        else
        {
            url = Param("u")?.Trim();
            if (url is null || url.Length >= 400 || !GoogleCalendar.IsMatch(url))
                return Error(400);
        }

        var (status, ics) = await Fetch(url);
        if (status == 200 && !ics[..Math.Min(2000, ics.Length)].Contains("BEGIN:VCALENDAR", StringComparison.OrdinalIgnoreCase))
            status = 422;
        if (status != 200)
            return Error(status);
        if (holidays)
            ics = Calendar.WithoutObservances(ics);

        List<Event> events;
        try
        {
            events = Calendar.Events(ics, from, to, allDay);
        }
        catch (Exception)
        {
            return Error(422);
        }

        // A first page holds what still runs at `from`, a follow-up page what begins from `from` on
        events = Param("c") == "1"
            ? events.Where(e => e.Start >= from && e.Start < to).ToList()
            : events.Where(e => e.Start < to && e.End + (e.AllDay ? Calendar.AllDaySlack : 0) > from).ToList();
        return (200, Calendar.Page(events, size));
    }

    static (int, string) Error(int status) => (status, $"{{\"err\":{status}}}");

    static async Task<(int Status, string Ics)> Fetch(string url)
    {
        if (!string.IsNullOrEmpty(TestFeed))
            return (200, await File.ReadAllTextAsync(TestFeed));

        using var timeout = new CancellationTokenSource(Timeout);
        try
        {
            using var response = await Http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, timeout.Token);
            // Google refuses a reset or mistyped address. A redirect that is not followed goes to plain http.
            if ((int)response.StatusCode is 400 or 401 or 403 or 404 or 410 or (>= 300 and < 400))
                return (404, "");
            if (!response.IsSuccessStatusCode)
                return (502, "");
            // Sent on to a login page in place of the calendar
            if (!GoogleCalendar.IsMatch(response.RequestMessage?.RequestUri?.AbsoluteUri ?? ""))
                return (404, "");

            await using var stream = await response.Content.ReadAsStreamAsync(timeout.Token);
            var body = new MemoryStream();
            var chunk = new byte[81920];
            int read;
            while ((read = await stream.ReadAsync(chunk, timeout.Token)) > 0)
            {
                body.Write(chunk, 0, read);
                if (body.Length > MaxBytes)
                    return (413, "");
            }
            return (200, Encoding.UTF8.GetString(body.GetBuffer(), 0, (int)body.Length));
        }
        catch (Exception)
        {
            return (timeout.IsCancellationRequested ? 504 : 502, "");
        }
    }

    // Google's public holiday calendar for the app's country number and the watch's language number,
    // null without holidays.json (next to the app or one folder up)
    static string? HolidayUrl(string? country, string? language)
    {
        var path = new[] { "holidays.json", "../holidays.json" }
            .Select(name => Path.Combine(AppContext.BaseDirectory, name))
            .FirstOrDefault(File.Exists);
        if (path is null)
            return null;

        var table = JsonSerializer.Deserialize<HolidayTable>(File.ReadAllText(path), JsonSerializerOptions.Web)!;
        var (code, ownCountry) = table.Languages.GetValueOrDefault(language ?? "") is [var c, var o] ? (c, o) : ("en", "usa");
        int.TryParse(country, out int n);
        n = Math.Clamp(n, 0, table.Countries.Length);
        var name = n > 0 ? table.Countries[n - 1] : ownCountry;
        return $"https://calendar.google.com/calendar/ical/{code}.{name}%23holiday%40group.v.calendar.google.com/public/basic.ics";
    }
}
