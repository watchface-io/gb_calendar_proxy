# Calendar - GB proxy in Ruby

A small web server that the watch app "Calendar - GB" can ask for your Google Calendar. It fetches your calendar's
secret iCal address from Google and sends the events to the watch as a small piece of JSON. It does the same as
`../python/proxy.py`; see `../PROTOCOL.md` for the details.

## What you need

- Ruby 2.6 or newer. Only Ruby's standard library is used: no gems to install.
- A Unix-like system (Linux, macOS, BSD) with the time zone files in `/usr/share/zoneinfo`. The proxy reads them
  to work out the times of events in other time zones. Most systems have them; on a small Docker image install the
  `tzdata` package.
- `holidays.json` next to `proxy.rb` or one folder up, if you want holidays on the watch.

## Run it

```
ruby proxy.rb
```

It listens on port 8080. For another port:

```
PORT=9000 ruby proxy.rb
```

Put the address of your server in the app, for example `http://your-server:8080/`. The proxy does not log
requests, because they hold your calendar's secret address. To keep it running after you log out, use your system's
service manager (systemd, launchd) or a tool like `screen`.

## A secret of your own

Without a secret, anyone who knows your server's address can use it to fetch Google calendars. To stop that,
choose a secret and start the proxy with it:

```
PROXY_SECRET=choose-something-long ruby proxy.rb
```

Then put `?t=choose-something-long` behind the address in the app, for example
`http://your-server:8080/?t=choose-something-long`. A request without the right secret gets status 403.

## Test it

```
ICAL_TEST_FEED=../test/fixture.ics PORT=8080 ruby proxy.rb
python3 ../test/conformance.py http://127.0.0.1:8080/
```

With `ICAL_TEST_FEED` set, the proxy reads that file in place of any calendar address. The test should end with
"All good". Do not set `ICAL_TEST_FEED` on a real server.
