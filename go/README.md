# Calendar - GB proxy in Go

This is the proxy for the Garmin watch app "Calendar - GB", written in Go. It does the same thing as
`../python/proxy.py` and gives the same answers. `../PROTOCOL.md` explains what the watch asks for and what the
proxy sends back.

## What you need

- Go 1.22 or newer (https://go.dev/dl/). No other packages: it only uses Go's standard library.

## Run it

```
cd go
go run .
```

The proxy now listens on port 8080. To use another port:

```
PORT=9000 go run .
```

## Build one program

```
cd go
go build -o calendar-proxy .
./calendar-proxy
```

This gives one file, `calendar-proxy`, that runs without Go installed. Time zones are built in, so it also works
on systems without time zone files. To build it for another system, set `GOOS` and `GOARCH`, for example for a
Raspberry Pi:

```
GOOS=linux GOARCH=arm64 go build -o calendar-proxy .
```

For holidays the proxy needs `holidays.json`. It looks for it next to the program and in the folder you start it
from, and then one folder up from both. If you copy the program somewhere else, copy `holidays.json` with it.

## Set a secret

Anyone who knows your proxy's address can use it. To stop that, set a secret:

```
PROXY_SECRET=pick-something-long ./calendar-proxy
```

Then put `?t=pick-something-long` behind the proxy's address in the app. A request without the right `t` gets
status 403.

## Good to know

- The proxy keeps nothing and logs no requests: a request holds your calendar's secret address.
- Run it behind HTTPS (for example a reverse proxy such as Caddy), so the secret address is not sent in plain text.

## Test it

```
ICAL_TEST_FEED=../test/fixture.ics go run .
python3 ../test/conformance.py http://127.0.0.1:8080/
```

It should end with "All good".
