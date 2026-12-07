# Ruby

One file, no gems. Needs Ruby 2.6 or newer on a Unix-like system (Linux, macOS, BSD): I read the time zones
from `/usr/share/zoneinfo`. On a slim Docker image, install `tzdata`.

```
ruby proxy.rb
```

It listens on port 8080, `PORT=9000 ruby proxy.rb` for another one. Open `http://localhost:8080/` in a browser:
`{"err":400}` means it works. For the holidays in the app, keep `holidays.json` next to `proxy.rb` or one
folder up.

Want to keep others out? Start it with `PROXY_SECRET=<your secret>` and add `?t=<your secret>` to the address
in the app.

It logs nothing, because a request holds your calendar's secret address. It speaks plain http, so put a web
server with a certificate in front of it, see the [main README](../README.md#https-required-on-garmin-watches).
