# SPDX-License-Identifier: GPL-3.0-or-later
"""Who may connect to the app's display listeners: the real check, over a real socket."""
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCE = (ROOT / 'app/jni/display.c').read_text()

HARNESS = r'''
#define _GNU_SOURCE
#include <stdbool.h>
#include <stdio.h>
#include <sys/socket.h>
#include <unistd.h>
static uid_t mine;
#define getuid() mine
%s
int main(void) {
  int fds[2];
  if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, fds) != 0) return 2;
  const uid_t peer = (geteuid)();
  const uid_t app = 10123;
  mine = peer;                       // this app's own process
  if (!peer_allowed(fds[0], false) || !peer_allowed(fds[0], true)) { puts("own refused"); return 1; }
  mine = app;                        // the peer is another user
  const bool tools = peer == 0 || peer == 2000;
  if (peer_allowed(fds[0], false) != tools) { puts("main display"); return 1; }
  if (peer_allowed(fds[0], true)) { puts("companion display"); return 1; }
  if (peer_allowed(-1, false)) { puts("no socket"); return 1; }
  return 0;
}
'''


class DisplayPeerTest(unittest.TestCase):
    def test_every_connection_is_checked(self):
        loop = SOURCE[SOURCE.index('static void* listen_main('):]
        loop = loop[:loop.index('\n}\n')]
        self.assertRegex(loop, r'if \(!peer_allowed\(fd, strcmp\(name, IDROID_COMPANION_DISPLAY_NAME\) == 0\)\) \{\s*'
                               r'close\(fd\);\s*continue;\s*\}\s*serve\(fd\);')

    def test_who_is_allowed(self):
        found = re.search(r'^static bool peer_allowed\(.*?^}\n', SOURCE, re.S | re.M)
        self.assertIsNotNone(found, 'peer_allowed is missing')
        with tempfile.TemporaryDirectory() as d:
            c, exe = Path(d, 'peer.c'), Path(d, 'peer')
            c.write_text(HARNESS % found.group(0))
            subprocess.run(['cc', '-Wall', '-Werror', '-o', exe, c], check=True)
            commands = [[exe]]
            if subprocess.run(['id', '-u'], capture_output=True, text=True).stdout.strip() == '0':
                Path(d).chmod(0o755)
                commands += [['setpriv', '--reuid', uid, '--clear-groups', exe] for uid in ('2000', '10999')]
            for command in commands:
                run = subprocess.run(command, capture_output=True, text=True)
                self.assertEqual(run.returncode, 0, f'{command}: {run.stdout}{run.stderr}')


if __name__ == '__main__':
    unittest.main()
