// Calendar - GB proxy for Node 18 or newer: node node/server.mjs
// Environment: PORT (8080), PROXY_SECRET (then every request needs ?t=<secret>),
// ICAL_TEST_FEED (tests only: a file that is read in place of any calendar address).

import { createServer } from "node:http";
import { existsSync, readFileSync } from "node:fs";
import { answer } from "./calendar.mjs";

const port = Number(process.env.PORT) || 8080;
const secret = process.env.PROXY_SECRET ?? "";
const testFeed = process.env.ICAL_TEST_FEED;

function loadHolidays() {
  for (const path of ["holidays.json", "../holidays.json"]) {
    const file = new URL(path, import.meta.url);
    if (existsSync(file)) return JSON.parse(readFileSync(file, "utf8"));
  }
  return null;
}

const holidays = loadHolidays();
const fetchFeed = testFeed ? async () => ({ status: 200, text: readFileSync(testFeed, "utf8") }) : undefined;

// Nothing is logged: every request holds the secret address of a calendar
createServer(async (req, res) => {
  let reply;
  try {
    reply = await answer(new URL(req.url, "http://localhost").searchParams, { secret, holidays, fetchFeed });
  } catch {
    reply = { status: 500, body: '{"err":500}' };
  }
  res.writeHead(reply.status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(reply.body),
    "Cache-Control": "no-store",
  });
  res.end(reply.body);
}).listen(port, () => console.log(`Calendar - GB proxy on port ${port}`));
