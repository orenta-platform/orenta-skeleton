#!/bin/sh
# Start the script only if there is something to do: most events have no action in the files, and grep is much quicker
# than Python. The three events below always run, because they fetch the file and deliver messages.
event=$1
case $event in
  SessionStart | UserPromptSubmit | PostToolBatch) ;;
  *)
    if ! grep -qsxF "$event" "${CLAUDE_PLUGIN_DATA:-$HOME/.cache/repo-reflex}/events"; then
      cat > /dev/null
      exit 0
    fi
    ;;
esac
exec python3 -I "${0%/*}/reflex.py" "$event"
