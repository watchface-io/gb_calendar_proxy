# Calendar - GB proxy in C# (ASP.NET Core)

The same proxy as `../python/proxy.py`, for people who host on Windows, IIS or any server with .NET.
What it does is described in `../PROTOCOL.md`. It needs no extra packages.

- `Program.cs`: the web part (the request, fetching from Google, holidays, the secret)
- `Calendar.cs`: reading the calendar, repeating events, the pages of JSON

## Requirements

The .NET 10 SDK to build it, the ASP.NET Core 10 runtime to run it (https://dot.net).

For another .NET version, change this line in `CalendarProxy.csproj`:

```xml
<TargetFramework>net10.0</TargetFramework>
```

for example to `net8.0` or `net11.0`.

## Run it

```
cd aspnet
dotnet run
```

It listens on port 8080. Another port: set `PORT`, for example `PORT=9000 dotnet run`
(on Windows: `set PORT=9000` first).

In the app, set the proxy address to `http://<your server>:8080/`.

## The secret

Without a secret anyone who knows your proxy's address can use it. To allow only your own watch, set the
environment variable `PROXY_SECRET` to a word of your own:

```
PROXY_SECRET=mysecretword dotnet run
```

and put `?t=mysecretword` behind the proxy address in the app, for example `https://proxy.example.com/?t=mysecretword`.
A request without it gets status 403.

## Publish

```
dotnet publish -c Release -o ./publish
```

The `publish` folder holds everything that is needed, also `holidays.json`. Copy it to your server and start it with
`dotnet CalendarProxy.dll`.

## Hosting

Use https: the request holds the secret address of your calendar. The proxy keeps no log of requests.

**Behind a reverse proxy** (nginx, Caddy, Apache): run the app as a service on a local port and pass requests on
to it. For example with nginx:

```
location / {
    proxy_pass http://127.0.0.1:8080;
}
```

Set your web server's own access log off for this site, or make sure it leaves out the query string.

**IIS** (Windows): install the ASP.NET Core Hosting Bundle, make a site that points to the `publish` folder and set its
application pool to "No Managed Code". IIS then chooses the port. Set the secret in `web.config`:

```xml
<aspNetCore processPath="dotnet" arguments=".\CalendarProxy.dll" hostingModel="inprocess">
  <environmentVariables>
    <environmentVariable name="PROXY_SECRET" value="mysecretword" />
  </environmentVariables>
</aspNetCore>
```

IIS logs every request, query string included: turn logging off for this site.

## Testing

Start the proxy with `ICAL_TEST_FEED` set to the test calendar (it then reads that file in place of Google), and
run the check in a second window:

```
cd aspnet
ICAL_TEST_FEED=../test/fixture.ics dotnet run
python3 ../test/conformance.py http://127.0.0.1:8080/
```

It ends with "All good" when the answers are the same as those of the Python proxy.
