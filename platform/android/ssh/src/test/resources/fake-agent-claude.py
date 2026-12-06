# Fake claude agent for IsolatedHerdrAgentRequestTest.
# It turns on bracketed paste mode (ESC [ ? 2004 h) and logs each input read as monotonic seconds and hex bytes.
import os, sys, time, tty
log = open(os.path.expanduser("~/agent-input.log"), "a")
fd = sys.stdin.fileno()
tty.setraw(fd)
sys.stdout.write("\x1b[?2004h> fake claude ready\r\n")
sys.stdout.flush()
while True:
    data = os.read(fd, 4096)
    if not data:
        break
    log.write("%.3f %s\n" % (time.monotonic(), data.hex()))
    log.flush()
