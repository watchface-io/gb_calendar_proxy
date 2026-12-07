# Python

One file, no packages. Needs Python 3.10 or newer; on Windows also `pip install tzdata` for the time zones.

1. Copy `proxy.py` and `holidays.json` to your server, both in the same folder (or `holidays.json` one folder up).
2. Run `python3 proxy.py`. It listens on port 8080, `PORT=8000 python3 proxy.py` picks another one.
3. Open it in a browser. `{"err":400}` means it works.
4. Put the address in the app: Settings > Own proxy address.

Want to keep others out? Start it with `PROXY_SECRET=<your secret>` and add `?t=<your secret>` to the address in
the app.

The script speaks plain http, and the app needs https with a real certificate, see the
[main README](../README.md#https-required-on-garmin-watches). With Caddy in front of it that is one line:

```
caddy reverse-proxy --from calendar.example.com --to localhost:8080
```
