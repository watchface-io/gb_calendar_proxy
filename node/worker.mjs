// Calendar - GB proxy as a Cloudflare Worker. Optional secret: npx wrangler secret put PROXY_SECRET

import holidays from "../holidays.json" with { type: "json" };
import { answer } from "./calendar.mjs";

export default {
  // Nothing is logged: every request holds the secret address of a calendar
  async fetch(request, env) {
    let reply;
    try {
      reply = await answer(new URL(request.url).searchParams, { secret: env.PROXY_SECRET, holidays });
    } catch {
      reply = { status: 500, body: '{"err":500}' };
    }
    return new Response(reply.body, {
      status: reply.status,
      headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" },
    });
  },
};
