# Python

Needs Python 3.9 or newer, no packages. On Windows also run `pip install tzdata` (the time zones).

```
python3 proxy.py
```

It listens on port 8080. Settings are environment variables:

| Variable | Meaning |
|---|---|
| `PORT` | Another port |
| `PROXY_SECRET` | A word of your own. Requests then need `?t=<that word>`: put it behind the address in the app |

`holidays.json` (one folder up) has to stay next to the script or one folder above it, for the holidays in the app.

The script speaks plain http. Put a web server with a certificate in front of it, see
[HTTPS is required](../README.md#https-is-required). With Caddy that is one line:

```
caddy reverse-proxy --from calendar.example.com --to localhost:8080
```
