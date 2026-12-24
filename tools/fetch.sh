#!/system/bin/sh
# Runs on emulators with Android 9 or older, which have no curl: loads a page and prints the
# HTTP status, or the reason why that failed.
printf 'GET / HTTP/1.0\r\nHost: %s\r\n\r\n' "$1" | nc -w 10 "$1" 80 2>&1 | head -n 1 | cut -d ' ' -f 2
