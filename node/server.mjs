// Calendar - GB: your own proxy, for Node 18 or newer (no packages needed).
//
//     node node/server.mjs        listens on port 8080 (PORT=... for another one)
//
// The watch asks this server for a part of a Google Calendar, the server fetches the calendar's secret
// iCal address from Google and answers with the events as a small piece of JSON. See ../PROTOCOL.md.
//
// Settings (environment variables, all optional):
//     PORT            the port to listen on (8080)
//     PROXY_SECRET    when set, a request must carry t=<this>: put ?t=<this> behind the address in the app
//     ICAL_TEST_FEED  tests only: a file that is read in place of the address (see ../test)

import { createServer } from "node:http";
import { existsSync, readFileSync } from "node:fs";
import { answer, fetchCalendar, readQuery } from "./calendar.mjs";

const port = Number(process.env.PORT || 8080);
const secret = process.env.PROXY_SECRET || "";
const testFeed = process.env.ICAL_TEST_FEED || "";

// holidays.json next to this script or one folder up, null when there is none
function loadHolidays() {
  for (const path of ["./holidays.json", "../holidays.json"]) {
    const file = new URL(path, import.meta.url);
    if (existsSync(file)) return JSON.parse(readFileSync(file, "utf8"));
  }
  return null;
}

// The calendar: the test file when ICAL_TEST_FEED is set, else Google
async function fetchFeed(url) {
  if (testFeed) return { status: 200, text: readFileSync(testFeed, "utf8") };
  return fetchCalendar(url);
}

const holidays = loadHolidays();

// No log anywhere: the request holds the secret calendar address
const server = createServer(async (req, res) => {
  let status, body;
  if (req.method !== "GET") {
    status = 501;
    body = '{"err":501}';
  } else {
    try {
      const q = readQuery(new URL(req.url, "http://localhost"));
      ({ status, body } = await answer(q, { secret, fetchFeed, holidays }));
    } catch {
      status = 500;
      body = '{"err":500}';
    }
  }
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
    "Content-Length": Buffer.byteLength(body),
  });
  res.end(body);
});

server.listen(port, () => console.error(`Calendar - GB proxy on port ${port}`));
