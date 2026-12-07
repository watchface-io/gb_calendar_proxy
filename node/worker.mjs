// Calendar - GB: your own proxy as a Cloudflare Worker (free, and with HTTPS). Deploy: see README.md.
//
// The same core as server.mjs (calendar.mjs). Setting (optional, a secret of the Worker):
//     PROXY_SECRET    when set, a request must carry t=<this>: put ?t=<this> behind the address in the app

import holidays from "../holidays.json" with { type: "json" };
import { answer, readQuery } from "./calendar.mjs";

export default {
  // One request from the watch -> the JSON answer. No log: the request holds the secret calendar address
  async fetch(request, env) {
    let status, body;
    if (request.method !== "GET") {
      status = 501;
      body = '{"err":501}';
    } else {
      try {
        ({ status, body } = await answer(readQuery(request.url), { secret: env.PROXY_SECRET || "", holidays }));
      } catch {
        status = 500;
        body = '{"err":500}';
      }
    }
    return new Response(body, {
      status,
      headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" },
    });
  },
};
