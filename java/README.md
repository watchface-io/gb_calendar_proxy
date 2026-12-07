# Java

One file, no libraries. Needs a Java 17 JDK or newer (`java Proxy.java` compiles it when it starts, so a runtime
alone is not enough).

1. Copy the `java` folder and `holidays.json` to your server, keeping `holidays.json` one folder up, or put it
   next to `Proxy.java`.
2. Start it from the `java` folder with `java Proxy.java`. It listens on port 8080, `PORT=9000 java Proxy.java`
   for another one.
3. Open it in a browser. `{"err":400}` means it works.
4. Put the address in the app: Settings > Own proxy address.

Want to keep others out? Start it with `PROXY_SECRET=<your secret> java Proxy.java` and add `?t=<your secret>` to
the address in the app.

It speaks plain http, and the app needs https with a real certificate. Put a reverse proxy in front, see the
[main README](../README.md#https-required-on-garmin-watches).
