# Calendar - GB proxy in Java

One file, `Proxy.java`, that does the same as `../python/proxy.py`. See `../PROTOCOL.md` for what it does.

## What you need

- A Java JDK, version 17 or newer (a JDK, not only a runtime: `java Proxy.java` compiles the file when it starts).
- No other libraries, no Maven or Gradle.

## Run it

```
java Proxy.java
```

It listens on port 8080. For another port:

```
PORT=9000 java Proxy.java
```

In the app, set the proxy address to `http://<your server>:8080/`. Put it behind HTTPS (a reverse proxy) when it
can be reached from the internet: the requests hold your calendar's secret address.

The proxy writes no log of requests, and keeps nothing between two requests.

## Set a secret

Without a secret, anyone who knows the address of your proxy can use it. To allow only your own watch, choose a
secret and start the proxy with it:

```
PROXY_SECRET=my-long-secret java Proxy.java
```

Then put `?t=my-long-secret` behind the proxy address in the app, for example
`https://proxy.example.com/?t=my-long-secret`. A request without the right secret gets status 403.

## Holidays

For the holiday calendars the proxy needs `holidays.json`. It looks for it in the folder you start it from, then
next to `Proxy.java`, then one folder up. In this project it is found one folder up, so you can start the proxy
from the `java` folder.

## Test it

Start it with the test calendar:

```
ICAL_TEST_FEED=../test/fixture.ics java Proxy.java
```

and in a second window:

```
python3 ../test/conformance.py http://127.0.0.1:8080/
```

It should end with `All good`.
