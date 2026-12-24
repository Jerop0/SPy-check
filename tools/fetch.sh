#!/system/bin/sh
# Runs on the emulator: loads a page and prints 200 on the last line if that worked, otherwise
# the reasons why not. Older Android has no curl.
exec 2>&1
if command -v curl > /dev/null; then
  for scheme in https http; do
    out=$(curl -sS -m 10 -o /dev/null -w '%{http_code}' "$scheme://$1/" 2>&1)
    if [ "$out" = 200 ]; then echo 200; exit 0; fi
    echo "$scheme: $out"
  done
else
  printf 'GET / HTTP/1.0\r\nHost: %s\r\n\r\n' "$1" | nc -w 10 "$1" 80 2>&1 | head -n 1 | cut -d ' ' -f 2
fi
