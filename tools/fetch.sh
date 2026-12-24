#!/system/bin/sh
# Runs on the emulator: loads a page and prints the HTTP status. Older Android has no curl.
if command -v curl > /dev/null; then
  curl -sS -m 10 -o /dev/null -w '%{http_code}' "https://$1/" 2> /dev/null
else
  printf 'GET / HTTP/1.0\r\nHost: %s\r\n\r\n' "$1" | nc -w 10 "$1" 80 2> /dev/null | head -n 1 | cut -d ' ' -f 2
fi
