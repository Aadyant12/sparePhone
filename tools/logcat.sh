#!/usr/bin/env bash
# Deskhand's log. Paste this output to your coding agent when something breaks.
exec adb logcat -v time -s Deskhand:* AndroidRuntime:E "$@"
