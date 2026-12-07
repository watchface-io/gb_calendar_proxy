# Go

Standard library only. Needs Go 1.22 or newer to build; the program itself needs nothing.

1. Download it for your system from the
   [releases](https://github.com/Watchface-io/gb_calendar_proxy/releases), or build it: `go build -o calendar-proxy .` (for a Raspberry Pi: `GOOS=linux GOARCH=arm64 go build -o calendar-proxy .`).
2. Copy `calendar-proxy` and `holidays.json` to your server, both in the same folder (or `holidays.json` one
   folder up).
3. Run `./calendar-proxy`. It listens on port 8080, `PORT=8000 ./calendar-proxy` picks another one.
4. Open it in a browser. `{"err":400}` means it works.
5. Put the address in the app: Settings > Own proxy address.

Want to keep others out? Start it with `PROXY_SECRET=<your secret>` and add `?t=<your secret>` to the address in
the app.

It speaks plain http, and the app needs https with a real certificate, see the
[main README](../README.md#https-required-on-garmin-watches). With Caddy in front of it that is one line:

```
caddy reverse-proxy --from calendar.example.com --to localhost:8080
```
