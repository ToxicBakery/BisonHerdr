#!/bin/sh
# A fake Herdr 0.9.5 for real shell tests. It answers one request of `herdr remote-api-bridge`.
# It refuses a request whose method matches a line of $HOME/refuse-methods, and it refuses a request with a key name
# in $HOME/unknown-keys. It writes a refused request to $HOME/not-accepted.log and does not write it to input.log.
# It writes each accepted request to $HOME/input.log, and it writes the request with a nanosecond timestamp to
# $HOME/input-times.log. When a request contains line N of $HOME/hold-patterns, it writes $HOME/held-N and holds the
# request until $HOME/release-N exists.
if [ "$1" != remote-api-bridge ]; then
    echo "herdr 0.9.5 (fake)"
    exit 0
fi
IFS= read -r request
id=$(printf '%s\n' "$request" | sed -n 's/^{"id":"\([^"]*\)".*/\1/p')
case $request in
    *'"method":"pane.read"'*)
        printf '{"id":"%s","result":{"type":"pane_read","read":{"pane_id":"w1:p1","text":"$ "}}}\n' "$id"
        exit 0
        ;;
esac
if [ -f "$HOME/hold-patterns" ]; then
    number=0
    while IFS= read -r pattern; do
        number=$((number + 1))
        case $request in
            *"$pattern"*)
                : > "$HOME/held-$number"
                tries=0
                while [ ! -e "$HOME/release-$number" ] && [ "$tries" -lt 400 ]; do
                    sleep 0.05
                    tries=$((tries + 1))
                done
                ;;
        esac
    done < "$HOME/hold-patterns"
fi
if [ -f "$HOME/refuse-methods" ]; then
    while IFS= read -r method || [ -n "$method" ]; do
        [ -z "$method" ] && continue
        case $request in
            *"\"method\":\"$method\""*)
                printf '%s\n' "$request" >> "$HOME/not-accepted.log"
                printf '{"id":"%s","error":{"code":"pane_send_failed","message":"refused by the test"}}\n' "$id"
                exit 0
                ;;
        esac
    done < "$HOME/refuse-methods"
fi
if [ -f "$HOME/unknown-keys" ]; then
    while IFS= read -r key; do
        case $request in
            *"\"$key\""*)
                printf '%s\n' "$request" >> "$HOME/not-accepted.log"
                printf '{"id":"%s","error":{"code":"invalid_key","message":"unsupported key %s"}}\n' "$id" "$key"
                exit 0
                ;;
        esac
    done < "$HOME/unknown-keys"
fi
printf '%s\n' "$request" >> "$HOME/input.log"
printf '%s %s\n' "$(date +%s%N)" "$request" >> "$HOME/input-times.log"
printf '{"id":"%s","result":{"type":"ok"}}\n' "$id"
