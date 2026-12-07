# Calendar - GB: your own proxy

[Calendar - GB](https://watchface.io/calendar) shows your Google Calendar on a Garmin watch. A watch can't read
Google's calendar file itself, it is too big to fit in memory. So the watch asks a small server, which fetches the calendar and
sends back only the events the watch needs.

By default that is my server. If you would rather run it yourself, this is the code. Your calendar address then
never leaves your own server.

## Your hosting is yours

I assume you know what you are doing. You are fully responsible for your own hosting: setting it up, keeping it
safe and keeping it running. I can't help with servers, certificates or hosting accounts.

## Pick one

They all do the same. Take the one that fits your hosting.

| Folder | For |
|---|---|
| [`php/`](php) | Ordinary web hosting. Upload one file |
| [`node/`](node) | Node.js, or a Cloudflare Worker (free, https included) |
| [`lambda/`](lambda) | AWS Lambda. One script sets it up, https included |
| [`python/`](python) | Any server or a Raspberry Pi |
| [`aspnet/`](aspnet) | Windows hosting, IIS, Azure |
| [`go/`](go) | One binary, nothing to install |
| [`ruby/`](ruby) | A server that has Ruby |
| [`java/`](java) | One file: `java Proxy.java` |

No database, nothing is stored.

Every [release](https://github.com/Watchface-io/gb_calendar_proxy/releases) has a zip per folder, the Go program
ready for each system, the ASP.NET publish folder and the zip for Lambda.

## Setup

1. Get one of them running on an `https://` address.
2. Open that address in a browser. `{"err":400}` means it works.
3. In the Connect IQ app on your phone, open the settings of Calendar - GB and put the address in
   **Own proxy address**.
4. On the watch: **Menu > Sync now**.

## HTTPS required on Garmin watches

The watch goes online through the Garmin Connect app on your phone, and that app only accepts `https://` with a
certificate that phones trust.

**Self-signed certificates do not work.** Neither does `http://`, or an address that only exists on your home
network.

Free ways to get a real certificate:

- A Cloudflare Worker ([`node/`](node)) or AWS Lambda ([`lambda/`](lambda)): a function url comes with one.
- Web hosting: most hosts include Let's Encrypt.
- Your own server: Install Let's Encrypt
- A computer at home: a Cloudflare Tunnel or Tailscale Funnel.

## Keep others out

Anyone who finds your proxy's address could use it. Give it a secret word (each folder says how) and add it to
the address in the app:

```
https://calendar.example.com/proxy.php?t=my-secret-word
```

## Good to know

- It only fetches Google's own calendar addresses, nothing else.
- It doesn't log requests: the request holds your secret calendar address.
- Every sync fetches the calendar from Google again without caching

[PROTOCOL.md](PROTOCOL.md) has what the watch asks and what the proxy answers.

## Testing

`test/` has a calendar with one of everything, and the answers every version has to give:

```
ICAL_TEST_FEED=test/fixture.ics python3 python/proxy.py &
python3 test/conformance.py http://127.0.0.1:8080/
```

## Questions

Open an issue here, or use "Contact Developer" on the app's page in the Connect IQ store.

## Licence

MIT, see [LICENSE](LICENSE).
