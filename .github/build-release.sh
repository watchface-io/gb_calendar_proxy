#!/bin/bash
# Builds the release files into one folder.
#
#   .github/build-release.sh v1.0.0 dist
#
# Per version a zip with its folder, laid out like this repo so holidays.json is one folder up.
# Built: the Go program for each system, the ASP.NET publish folder and the zip Lambda takes as it is.
set -euo pipefail
version="$1"
cd "$(dirname "$0")/.."
root="$PWD"
mkdir -p "$2"
out="$(cd "$2" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# Tracked files and new ones, never build output (bin/, obj/ are in .gitignore)
files() { git ls-files --cached --others --exclude-standard -- "$@"; }

common="LICENSE README.md PROTOCOL.md holidays.json"
for dir in php python node ruby java aspnet go; do
    files $common "$dir" | zip -q "$out/calendar-proxy-$version-$dir.zip" -@
done
files $common lambda python/proxy.py | zip -q "$out/calendar-proxy-$version-lambda.zip" -@

# Lambda: the zip to upload in the console, the same one deploy.sh makes
zip -qj "$out/calendar-proxy-$version-lambda-upload.zip" lambda/lambda_function.py python/proxy.py holidays.json

# Go: one program per system, with holidays.json next to it
for target in linux/amd64 linux/arm64 linux/arm darwin/arm64 darwin/amd64 windows/amd64; do
    os="${target%/*}" arch="${target#*/}"
    name="calendar-proxy-$version-go-$os-$arch"
    dir="$work/$name"
    exe="calendar-proxy"; [ "$os" = windows ] && exe="calendar-proxy.exe"
    mkdir -p "$dir"
    (cd go && CGO_ENABLED=0 GOOS="$os" GOARCH="$arch" GOARM=7 go build -trimpath -ldflags "-s -w" -o "$dir/$exe" .)
    cp LICENSE holidays.json "$dir/"
    cp go/README.md "$dir/README.md"
    if [ "$os" = windows ]; then
        (cd "$work" && zip -qr "$out/$name.zip" "$name")
    else
        tar -czf "$out/$name.tar.gz" -C "$work" "$name"
    fi
done

# ASP.NET: framework-dependent, runs anywhere .NET 10 is installed: dotnet CalendarProxy.dll, or IIS
dotnet publish aspnet -c Release -o "$work/aspnet" -p:UseAppHost=false --artifacts-path "$work/aspnet-build" --nologo -v quiet
cp LICENSE "$work/aspnet/"
(cd "$work/aspnet" && zip -qr "$out/calendar-proxy-$version-aspnet-publish.zip" .)

(cd "$out" && shasum -a 256 calendar-proxy-* > SHA256SUMS)
ls -l "$out"
