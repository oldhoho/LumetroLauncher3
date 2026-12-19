#!/bin/sh
# Runs inside the proot guest. Token and PIN arrive from the launcher through
# the environment so neither is ever written to disk or printed.
set -u
# v6.42: echo the otherwise-silent early exit to stdout so the Android boot
# pump surfaces it as " | CXDBG cd-failed" instead of a bare exit(1).
cd /codexweb || { echo "CXDBG cd-failed /codexweb"; exit 1; }
export PATH=/opt/codex:/usr/local/bin:/usr/bin:/bin
export HOME=/root
export TERM=dumb
export LANG=C.UTF-8
# v122 (port from Cinder/Airplane Mode Code): the Android app process inherits a
# bionic LD_LIBRARY_PATH (/system/lib64, /apex/...). If it leaks into the musl
# Alpine guest, musl binaries (python3, node) can resolve against bionic .so
# files and fail cryptically. Clear it so guest binaries use their own loader.
unset LD_LIBRARY_PATH
mkdir -p /root/.local/bin /root/.npm-global/bin
export NPM_CONFIG_PREFIX=/root/.npm-global
export PIP_USER=1 PIP_BREAK_SYSTEM_PACKAGES=1 PIP_DISABLE_PIP_VERSION_CHECK=1
export PYTHONUSERBASE=/root/.local
export CX_TOKEN="${CX_TOKEN:?missing token}"
export CX_PIN="${CX_PIN:?missing pin}"
export CX_LAUNCH_KEY="${CX_LAUNCH_KEY:-}"
mkdir -p /root/codex-web/sessions /root/.codex
# v6.49: the guard force-kills only the (usually already dead) proot parent;
# the codexd child it exec'd survives as an orphan and keeps 8123 LISTENing,
# so every replacement bind() fails EADDRINUSE -> exit(1) -> guard loop.
# Scan /proc and kill stale codexd.py BEFORE exec'ing our own copy. This script
# is "/bin/sh /codexweb/launch.sh" (no "codexd.py" in cmdline), so matching on
# codexd.py never matches us; the $$ check is a second safety net.
for _pdir in /proc/[0-9]*; do
    _ppid=${_pdir#/proc/}
    [ "$_ppid" = "$$" ] && continue
    [ -r "$_pdir/cmdline" ] || continue
    if tr '\0' ' ' < "$_pdir/cmdline" 2>/dev/null | grep -q 'codexd[.]py'; then
        echo "CXDBG stale-codexd-kill $_ppid"
        kill -9 "$_ppid" 2>/dev/null || true
    fi
done
unset _pdir _ppid
# No "ready" line here: codexd.py prints CXINFO ready itself, after the HTTP
# socket is actually bound. Printing it before exec caused a startup race where
# the app opened the page before /api/health could answer.
exec python3 -B /codexweb/codexd.py
