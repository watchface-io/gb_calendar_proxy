# PHP

One file, no packages. Needs PHP 8 with the curl and mbstring extensions (almost every host has both).

1. Upload `proxy.php` and `holidays.json` to your hosting, in the same folder (or `holidays.json` one folder up).
2. Open it in a browser. `{"err":400}` means it works.
3. Put the address in the app: Settings > Own proxy address.

Want to keep others out? Set `SECRET` at the top of the file and add `?t=<your secret>` to the address
in the app. If your host lets you set environment variables, `PROXY_SECRET` does the same.

The address has to be https with a real certificate, see the [main README](../README.md#https-required-on-garmin-watches).

The proxy logs nothing, but your host's access log may keep every request, and that includes your calendar's
secret address. If you can, switch the access log off for this folder.

To try it on your own computer: `php -S 127.0.0.1:8080 -q php/proxy.php`.
