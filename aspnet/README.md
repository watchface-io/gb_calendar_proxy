# C# (ASP.NET Core)

Two files, no packages. Needs .NET 10. For another version, change `TargetFramework` in `CalendarProxy.csproj`.

1. Run `dotnet run` in this folder. It listens on port 8080, set `PORT` for another one.
2. Open it in a browser. `{"err":400}` means it works.
3. Put the address in the app: Settings > Own proxy address.

For a server, `dotnet publish -c Release -o publish` gives a folder with everything in it, `holidays.json` too.
The `aspnet-publish` zip in the [releases](https://github.com/Watchface-io/gb_calendar_proxy/releases) is that folder.
Start it there with `dotnet CalendarProxy.dll`, behind nginx or Caddy. On IIS, install the ASP.NET Core Hosting
Bundle and point a site with application pool "No Managed Code" at the folder.

Want to keep others out? Set the environment variable `PROXY_SECRET` and add `?t=<your secret>` to the address
in the app.

The proxy logs nothing, but your web server may log the full request, calendar address included. Turn its
access log off for this site (IIS logs it by default).

The address has to be https with a real certificate, see the [main README](../README.md#https-required-on-garmin-watches).
