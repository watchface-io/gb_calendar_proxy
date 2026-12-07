# Calendar - GB proxy in PHP

One file, `proxy.php`, that you can put on almost any web host with PHP. The watch app "Calendar - GB" asks it for
your events; it fetches your Google Calendar's secret iCal address and answers with a small piece of JSON.
It keeps nothing and writes nothing to disk. What it does exactly is in `../PROTOCOL.md`.

## What you need

- PHP 8.0 or newer, with the `mbstring` extension (almost every host has it).
- The `curl` extension, or `allow_url_fopen` switched on (one of the two; most hosts have both).
- An `https://` address for your site is strongly advised: the request holds your calendar's secret address.

## Install on shared hosting

1. Upload `proxy.php` to your site, for example to a folder `calendar`. For holidays, upload `holidays.json`
   too, into the same folder (or one folder up).
2. Open the address in your browser, for example `https://example.com/calendar/proxy.php`.
   You should see `{"err":400}`: that means it works (it only misses a calendar address).
3. Put that address in the app's settings.

## Set a secret (advised)

Without a secret, anyone who knows your proxy's address can use it. To set one:

1. Open `proxy.php` in a text editor and change the line near the top
   `const SECRET = '';` into, for example, `const SECRET = 'some-long-word-only-you-know';`
2. In the app, put `?t=some-long-word-only-you-know` behind the proxy's address:
   `https://example.com/calendar/proxy.php?t=some-long-word-only-you-know`

If you can set environment variables on your host, `PROXY_SECRET` does the same and is used in place of the
line in the file.

## Logs

The proxy itself logs nothing. Your web host may still keep an access log with the full request, and that
includes your calendar's secret address. If your host lets you, switch off or shorten the access log for this
folder.

## Run it on your own computer

```
php -S 127.0.0.1:8080 -q php/proxy.php
```

Then the address is `http://127.0.0.1:8080/`. To check it against the test calendar, start it with the test file
in place of Google and run the test (from the project folder):

```
ICAL_TEST_FEED=test/fixture.ics php -S 127.0.0.1:8080 -q php/proxy.php
python3 test/conformance.py http://127.0.0.1:8080/
```

It should end with `All good`.
