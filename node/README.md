# Calendar - GB proxy in JavaScript

The same proxy as `../python/proxy.py`, in JavaScript, in two forms:

- `server.mjs`: a small web server for Node.
- `worker.mjs`: a Cloudflare Worker.

Both use `calendar.mjs`, which does the real work. What the proxy does is described in `../PROTOCOL.md`.

Use an `https://` address in the app: every request holds your calendar's secret address. A Cloudflare Worker
gets HTTPS for free, with no server of your own, so for most people the Worker is the easiest way. With Node you
have to add HTTPS yourself, for example by putting a web server with a certificate (Caddy, nginx) in front of it.

No packages are needed, and nothing is logged.

## With Node

Requirements: Node 18 or newer.

```
node node/server.mjs
```

It listens on port 8080. Settings, all optional, are environment variables:

| Variable | Meaning |
|---|---|
| `PORT` | The port to listen on (8080) |
| `PROXY_SECRET` | When set, a request must carry `t=<this>`: put `?t=<this>` behind the address in the app |
| `ICAL_TEST_FEED` | Tests only: a file that is read in place of any calendar address |

For example:

```
PORT=8081 PROXY_SECRET=choose-something-long node node/server.mjs
```

and in the app: `https://your.server/?t=choose-something-long`.

Holidays need `holidays.json`, which the server reads from its own folder or the folder above it.

## As a Cloudflare Worker

Requirements: a free Cloudflare account and Node (for the `wrangler` tool, which `npx` fetches for you).

In this folder (`node/`):

```
npx wrangler login
npx wrangler deploy
```

Wrangler shows the Worker's address, something like `https://calendar-gb-proxy.<your-name>.workers.dev`.
Put that address in the app.

To set a secret (recommended):

```
npx wrangler secret put PROXY_SECRET
```

Type the secret when asked, then put `?t=<the secret>` behind the address in the app. The secret takes effect
right away; there is no need to deploy again.

`holidays.json` (in the folder above) is built into the Worker when you deploy. The name of the Worker is in
`wrangler.toml`; change it there if you like.

The free plan allows plenty of requests for one person, but only a little processing time per request. A very big
calendar can go over that and then gives an error; Cloudflare's paid plan allows more.

## Testing

```
ICAL_TEST_FEED=test/fixture.ics node node/server.mjs
python3 test/conformance.py http://127.0.0.1:8080/
```

Run both from the folder above this one. The test prints `All good` when the answers are the same as the Python
proxy's.
