# JavaScript

No packages. `calendar.mjs` does the work, `server.mjs` runs it on Node 18 or newer, `worker.mjs` as a Cloudflare
Worker.

The Worker is what I would pick: it is free and gets https for free. In this folder run `npx wrangler deploy`, then put
the `https://….workers.dev` address it shows in the app: Settings > Own proxy address.

With Node, run `node node/server.mjs` from the project folder. It listens on port 8080, `PORT` changes that, and it finds
`holidays.json` next to it or one folder up. You need to put https in front of it yourself, see the
[main README](../README.md#https-required-on-garmin-watches).

Want to keep others out? For the Worker run `npx wrangler secret put PROXY_SECRET`, for Node set `PROXY_SECRET`,
and add `?t=<your secret>` to the address in the app.
