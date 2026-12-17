#!/bin/sh
# Stands in for `codex app-server`: newline JSON-RPC without the jsonrpc field. Appends every line it reads to
# $FAKE_CODEX_LOG, answers initialize, skills/extraRoots/set, thread/start (thr-1, then thr-2, ...), thread/resume,
# thread/fork, thread/name/set, thread/inject_items, turn/start, turn/settings/update, thread/compact/start (a
# compaction turn follows, as Codex runs one: its contextCompaction item, the context it estimates after,
# thread/compacted and its completion) and thread/read (one stored turn: a prompt, a command, an answer); replays two
# item lines of the real transcript at
# $FAKE_CODEX_REPLAY (codex/turn.jsonl) in each turn, then completes it. $FAKE_CODEX_MODE changes that:
#   request  asks the client for an approval before it completes the turn, which it does on the client's answer
#   hold     completes the turn only on turn/interrupt
#   error    answers thread/start and thread/resume with an error
#   crash    writes to stderr and exits 3 on turn/start
#   noskills answers skills/extraRoots/set with an error
#   noname   answers thread/name/set with an error
#   nocompact answers thread/compact/start with an error
#   compacthold starts the compaction turn and completes it only on turn/interrupt; a turn/start meanwhile is refused
#            as Codex refuses one during a compaction
#   noread   reports a missing thread
#   pages   returns two stored pages in chronological order
#   repeatedcursor returns the same next cursor on two pages
#   badlegacy omits the turns array in the legacy response
#   badcursor returns a non-string cursor
#   resolvedconfig exposes a server in the app-server's effective configuration
#   watermark reports two model calls of 200000 input tokens in a 475000 window, then completes the turn on
#            turn/steer or turn/interrupt
#   noguidance answers thread/inject_items with an error
#   holdguidance waits for the test to release thread/inject_items
#   holdhistory writes its pid to $FAKE_CODEX_LOG.reader-pid on thread/turns/list, then answers it with one complete
#            page once the test releases it
#   drop-history drops history replies; stuck-history also stays alive after EOF
#   starts   appends a line to $FAKE_CODEX_LOG.starts as it starts
#   escaped  answers as usual, stays alive after EOF, and leaves a child outside its tree that holds its stdout
#   muteagain answers $FAKE_CODEX_MUTE the first time, never after
# $FAKE_CODEX_MUTE names one method the fake reads and logs but never answers.
log=${FAKE_CODEX_LOG:-/dev/null}
mode=${FAKE_CODEX_MODE:-}
mute=${FAKE_CODEX_MUTE:-}
if [ "$mode" = starts ]; then
  printf 'started\n' >> "$log.starts"
fi
thread=thr-1
threads=0
n=0
muted=0
turn=
compacting=
completed() {
  printf '{"method":"turn/completed","params":{"threadId":"%s","turn":{"id":"%s","status":"%s"}}}\n' \
    "$thread" "$turn" "$1"
}
compacted() {
  printf '{"method":"item/completed","params":{"threadId":"%s","item":%s}}\n' "$thread" \
    '{"type":"contextCompaction","id":"cmp-1"}'
  printf '{"method":"thread/tokenUsage/updated","params":{"threadId":"%s","tokenUsage":%s}}\n' "$thread" \
    '{"last":{"inputTokens":0,"outputTokens":0,"totalTokens":26130},"modelContextWindow":475000}'
  printf '{"method":"thread/compacted","params":{"threadId":"%s","turnId":"%s"}}\n' "$thread" "$turn"
  completed completed
}
while IFS= read -r line; do
  printf '%s\n' "$line" >> "$log"
  if [ -n "$mute" ]; then
    case "$line" in
      *'"method":"'"$mute"'"'*)
        muted=$((muted + 1))
        if [ "$mode" != muteagain ] || [ "$muted" -gt 1 ]; then
          continue
        fi ;;
    esac
  fi
  id=$(printf '%s\n' "$line" | sed -n 's/^{"id":\([0-9][0-9]*\),.*/\1/p')
  case "$line" in
    *'"method":"initialize"'*)
      printf '{"id":%s,"result":{"userAgent":"comando/0.172.0 (fake; 0)","platformOs":"macos"}}\n' "$id" ;;
    *'"method":"skills/extraRoots/set"'*)
      if [ "$mode" = noskills ]; then
        printf '{"id":%s,"error":{"code":-32601,"message":"unknown method"}}\n' "$id"
      else
        printf '{"id":%s,"result":{}}\n' "$id"
      fi ;;
    *'"method":"config/read"'*)
      if [ "$mode" = resolvedconfig ]; then
        printf '{"id":%s,"result":{"config":{"mcp_servers":{"effective":{"enabled":true}}}}}\n' "$id"
      else
        printf '{"id":%s,"error":{"code":-32601,"message":"unknown method"}}\n' "$id"
      fi ;;
    *'"method":"thread/start"'*|*'"method":"thread/resume"'*|*'"method":"thread/fork"'*)
      case "$line" in
        *'"method":"thread/start"'*) threads=$((threads+1)); thread="thr-$threads" ;;
      esac
      if [ "$mode" = error ]; then
        printf '{"id":%s,"error":{"code":-32600,"message":"no such thread"}}\n' "$id"
      else
        printf '{"id":%s,"result":{"thread":{"id":"%s"},"model":"gpt-6.2-sol","cwd":"%s",%s}}\n' \
          "$id" "$thread" "$PWD" '"approvalPolicy":"never","reasoningEffort":"medium"'
      fi ;;
    *'"method":"thread/name/set"'*)
      if [ "$mode" = noname ]; then
        printf '{"id":%s,"error":{"code":-32600,"message":"cannot name"}}\n' "$id"
      else
        printf '{"id":%s,"result":{}}\n' "$id"
      fi ;;
    *'"method":"thread/inject_items"'*)
      if [ "$mode" = holdguidance ]; then
        tries=0
        while [ ! -f "$log.release-guidance" ] && [ "$tries" -lt 500 ]; do
          sleep 0.01
          tries=$((tries+1))
        done
      fi
      if [ "$mode" = noguidance ]; then
        printf '{"id":%s,"error":{"code":-32601,"message":"unknown method"}}\n' "$id"
      else
        printf '{"id":%s,"result":{}}\n' "$id"
      fi ;;
    *'"method":"turn/start"'*)
      if [ -n "$compacting" ]; then
        printf '{"id":%s,"error":{"code":-32603,"message":"%s"}}\n' "$id" \
          'failed to submit turn input: ActiveTurnNotSteerable { turn_kind: Compact }'
        continue
      fi
      if [ "$mode" = crash ]; then
        echo "fake codex crashed" >&2
        exit 3
      fi
      n=$((n+1))
      turn="turn-$n"
      printf '{"id":%s,"result":{"turn":{"id":"%s","status":"inProgress"}}}\n' "$id" "$turn"
      printf '{"method":"turn/started","params":{"threadId":"%s","turn":{"id":"%s"}}}\n' "$thread" "$turn"
      if [ -n "$FAKE_CODEX_REPLAY" ]; then
        # the recorded items, on this fake's thread
        sed -n '15,16p' "$FAKE_CODEX_REPLAY" | sed 's/"threadId":"[^"]*"/"threadId":"'"$thread"'"/g'
      fi
      case "$mode" in
        request)
          printf '{"id":"srv-%s","method":"item/commandExecution/requestApproval",%s}\n' "$n" \
            '"params":{"threadId":"'"$thread"'","turnId":"'"$turn"'","command":"touch /tmp/x"}' ;;
        hold) ;;
        watermark)
          usage='{"last":{"inputTokens":200000,"outputTokens":10},"modelContextWindow":475000}'
          printf '{"method":"thread/tokenUsage/updated","params":{"threadId":"%s","tokenUsage":%s}}\n' \
            "$thread" "$usage" "$thread" "$usage" ;;
        spawn|spawnhold)
          spawned='{"type":"subAgentActivity","id":"call-1","kind":"started","agentThreadId":"thr-child","agentPath":"/root/pong","model":"gpt-6.2-astra"}'
          printf '{"method":"item/started","params":{"threadId":"%s","item":%s}}\n' "$thread" "$spawned"
          printf '{"method":"item/completed","params":{"threadId":"%s","item":%s}}\n' "$thread" "$spawned"
          printf '{"method":"turn/started","params":{"threadId":"thr-child","turn":{"id":"ct-1"}}}\n'
          printf '{"method":"item/completed","params":{"threadId":"thr-child","item":%s}}\n' \
            '{"type":"agentMessage","id":"cm-1","text":"PONG"}'
          if [ "$mode" = spawn ]; then
            printf '{"method":"turn/completed","params":{"threadId":"thr-child","turn":%s}}\n' \
              '{"id":"ct-1","status":"failed","error":{"message":"Policy warning","codexErrorInfo":"cyberPolicy"}}'
            printf '{"method":"item/completed","params":{"threadId":"%s","item":%s}}\n' "$thread" \
              '{"type":"subAgentActivity","id":"done-1","kind":"completed","agentThreadId":"thr-child","agentPath":"/root/pong"}'
          else
            printf '{"method":"turn/completed","params":{"threadId":"thr-child","turn":{"id":"ct-1","status":"completed"}}}\n'
          fi
          completed completed ;;
        foreign)
          printf '{"method":"item/completed","params":{"threadId":"thr-gone","item":%s}}\n' \
            '{"type":"contextCompaction","id":"cmp-old"}'
          completed completed ;;
        *) completed completed ;;
      esac ;;
    *'"method":"thread/compact/start"'*)
      if [ "$mode" = nocompact ]; then
        printf '{"id":%s,"error":{"code":-32600,"message":"thread not found: %s"}}\n' "$id" "$thread"
      else
        n=$((n+1))
        turn="cmp-$n"
        printf '{"id":%s,"result":{}}\n' "$id"
        printf '{"method":"turn/started","params":{"threadId":"%s","turn":{"id":"%s"}}}\n' "$thread" "$turn"
        printf '{"method":"item/started","params":{"threadId":"%s","item":%s}}\n' "$thread" \
          '{"type":"contextCompaction","id":"cmp-1"}'
        if [ "$mode" = compacthold ]; then
          compacting=1
        else
          compacted
        fi
      fi ;;
    *'"method":"thread/turns/list"'*)
      if [ "$mode" = drop-history ] || [ "$mode" = stuck-history ]; then
        printf '%s\n' "$$" >> "$log.history-pids"
      elif [ "$mode" = noread ]; then
        printf '{"id":%s,"error":{"code":-32600,"message":"thread not found"}}\n' "$id"
      elif [ "$mode" = holdhistory ]; then
        printf '%s\n' "$$" > "$log.reader-pid.tmp" && mv "$log.reader-pid.tmp" "$log.reader-pid"
        tries=0
        while [ ! -f "$log.release-history" ] && [ "$tries" -lt 500 ]; do
          sleep 0.01
          tries=$((tries+1))
        done
        printf '{"id":%s,"result":{"data":[{"id":"held","items":[]}],"nextCursor":null}}\n' "$id"
      elif [ "$mode" = badcursor ]; then
        printf '{"id":%s,"result":{"data":[{"id":"partial","items":[]}],"nextCursor":[]}}\n' "$id"
      elif [ "$mode" = pages ] || [ "$mode" = repeatedcursor ]; then
        case "$line" in
          *'"cursor":"next"'*)
            next=null
            [ "$mode" != repeatedcursor ] || next='"next"'
            printf '{"id":%s,"result":{"data":[{"id":"second","items":[%s]}],"nextCursor":%s}}\n' \
              "$id" '{"type":"userMessage","content":[{"type":"text","text":"second prompt"}]}' "$next" ;;
          *)
            printf '{"id":%s,"result":{"data":[{"id":"first","items":[%s]}],"nextCursor":"next"}}\n' \
              "$id" '{"type":"userMessage","content":[{"type":"text","text":"first prompt"}]}' ;;
        esac
      else
        printf '{"id":%s,"error":{"code":-32600,"message":"unknown method"}}\n' "$id"
      fi ;;
    *'"method":"thread/read"'*)
      if [ "$mode" = noread ]; then
        printf '{"id":%s,"error":{"code":-32600,"message":"thread not found"}}\n' "$id"
      elif [ "$mode" = badlegacy ]; then
        printf '{"id":%s,"result":{"thread":{"id":"thr-old"}}}\n' "$id"
      elif [ "$mode" = spawnread ]; then
        case "$line" in
          *thr-child*)
            printf '{"id":%s,"result":{"thread":{"id":"thr-child","turns":[{"id":"ct-1","status":"completed","items":[%s,%s]}]}}}\n' \
              "$id" '{"type":"userMessage","id":"cu-1","content":[{"type":"text","text":"say PONG"}]}' \
              '{"type":"agentMessage","id":"cm-1","text":"PONG stored"}' ;;
          *)
            printf '{"id":%s,"result":{"thread":{"id":"thr-old","turns":[{"id":"t-1","status":"completed","items":[%s]}]}}}\n' \
              "$id" '{"type":"subAgentActivity","id":"call-1","kind":"started","agentThreadId":"thr-child","agentPath":"/root/pong"}' ;;
        esac
      else
        printf '{"id":%s,"result":{"thread":{"id":"thr-old","turns":[{"id":"t-1","status":"completed",%s,"items":[%s,%s,%s]}]}}}\n' \
          "$id" '"durationMs":1200,"completedAt":1795761749' \
          '{"type":"userMessage","id":"u-1","content":[{"type":"text","text":"list the files"}]}' \
          '{"type":"commandExecution","id":"c-1","command":"ls","cwd":"/w","status":"completed","aggregatedOutput":"a\nb","exitCode":0}' \
          '{"type":"agentMessage","id":"m-1","text":"Two files."}'
      fi ;;
    *'"method":"turn/steer"'*)
      printf '{"id":%s,"result":{"turnId":"%s"}}\n' "$id" "$turn"
      completed completed ;;
    *'"method":"turn/interrupt"'*)
      printf '{"id":%s,"result":{}}\n' "$id"
      if [ -n "$compacting" ]; then
        compacting=
        compacted
      else
        completed interrupted
      fi ;;
    *'"method":"turn/settings/update"'*)
      printf '{"id":%s,"result":{"status":"applied"}}\n' "$id" ;;
    *'"id":"srv-'*)
      completed completed ;;
  esac
done
if [ "$mode" = escaped ]; then
  # A child that leaves the server's tree, so no kill reaches it, and holds its stdout past the close.
  ( sleep 10 & )
fi
if [ "$mode" = stuck-history ] || [ "$mode" = escaped ]; then
  # Outlast the close grace period, with no child left behind by a forced stop.
  exec sleep 20
fi
exit 0
