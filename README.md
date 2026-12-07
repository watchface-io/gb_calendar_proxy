# Calendar - GB: your own proxy

[Calendar - GB](https://watchface.io/calendar) shows a Google Calendar on a Garmin watch. A watch cannot read
Google's calendar file itself: the file is too big and not a format a watch can load. So the watch asks a small
server, a proxy, which fetches the calendar and answers with only the events the watch needs.

By default the app uses my server. This project is that proxy in its smallest form, for people who would rather
run it themselves: your calendar address then never passes through a server that is not yours.

## Pick a language

Each folder holds the same proxy, with its own short README. Use the one that fits your hosting.

| Folder | Language | Good for |
|---|---|---|
| [`php/`](php) | PHP 8 | Ordinary web hosting: upload one file |
| [`node/`](node) | Node.js 18+, and a Cloudflare Worker | A server with Node, or Cloudflare's free plan (HTTPS included) |
| [`python/`](python) | Python 3.9+ | Any server or a Raspberry Pi, no packages needed |
| [`lambda/`](lambda) | AWS Lambda (the Python version) | No server at all: one script deploys it, HTTPS included |
| [`aspnet/`](aspnet) | C#, ASP.NET Core | Windows hosting, IIS, Azure |
| [`go/`](go) | Go | One binary without anything to install |
| [`ruby/`](ruby) | Ruby | A server that already has Ruby |
| [`java/`](java) | Java 17+ | One file, run with `java Proxy.java` |

None of them needs a database or keeps anything on disk.

## HTTPS is required

The watch talks to the internet through the Garmin Connect app on your phone, and that app only accepts:

- an address that starts with `https://`, and
- a certificate from a certificate authority that phones trust.

**A self-signed certificate does not work**, and neither does plain `http://` or an IP address on your home
network. There is no setting on the watch or the phone to allow them. The simulator of the Connect IQ SDK is the
only place where plain http can be switched on.

Ways to get a proper certificate without paying:

- **Cloudflare Workers**: deploy [`node/worker.mjs`](node) and you get an `https://...workers.dev` address.
- **AWS Lambda**: [`lambda/deploy.sh`](lambda) gives you an `https://...lambda-url...on.aws` address.
- **Web hosting with free SSL**: most hosts include a Let's Encrypt certificate. Upload [`php/proxy.php`](php).
- **Your own server**: put [Caddy](https://caddyserver.com) in front of the proxy, it gets and renews a Let's
  Encrypt certificate by itself. nginx or Apache with certbot work too. You need a domain name that points to
  the server.
- **A computer at home**: a Cloudflare Tunnel or Tailscale Funnel gives it a public https address without
  opening a port on your router.

## Set it up

1. Run one of the proxies so it answers on an `https://` address.
2. Open that address in a browser. `{"err":400}` is the right answer: the proxy works and says that no calendar
   address was given.
3. In the Connect IQ app on your phone, open the settings of Calendar - GB and put the address in
   **Own proxy address**, for example `https://calendar.example.com/proxy.php`.
4. Sync on the watch: **Menu > Sync now**.

With your own proxy the app syncs as often as every 5 minutes.

### Keep others out

Anyone who knows the address of your proxy could use it for their own calendar. To prevent that, give the proxy a
secret (see the README of your language, usually the environment variable `PROXY_SECRET`) and put the same word
behind the address in the app:

```
https://calendar.example.com/proxy.php?t=my-secret-word
```

## What it does and does not do

- It fetches only Google's own calendar addresses (`https://calendar.google.com/calendar/ical/...`), nothing else.
- It does not log requests: the request holds your secret calendar address.
- It keeps nothing between two requests, so each sync fetches the calendar from Google again.

How the watch and the proxy talk is written down in [PROTOCOL.md](PROTOCOL.md).

## Testing

`test/` holds a calendar with one of everything (time zones, repeating events, exceptions, all-day events) and the
answers every implementation has to give for it:

```
ICAL_TEST_FEED=test/fixture.ics python3 python/proxy.py &
python3 test/conformance.py http://127.0.0.1:8080/
```

Changed something, or added a language? Run it against your version before you open a pull request.

## Questions

Use the issues of this project, or "Contact Developer" on the app's page in the Connect IQ store.
