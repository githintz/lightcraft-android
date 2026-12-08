#!/usr/bin/env bash
# The shared storage library: one source, in Shutterkeep's repository (githintz/storage-distributor,
# android/lightcraft-cloud). Other apps hold a copy made by android/tools/shared-library/sync.sh,
# with SHARED.txt naming the commit it came from and a hash of its files.
#
#   check-shared.sh          in a copy: fail when a file was changed there (change the library in
#                            Shutterkeep's repository and copy it again instead)
#   check-shared.sh --hash   print the hash of the module's files
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here"
hash="$(find build.gradle.kts check-shared.sh src -type f | LC_ALL=C sort | xargs sha256sum | sha256sum | cut -d' ' -f1)"
if [[ "${1:-}" == "--hash" ]]; then echo "$hash"; exit 0; fi
[[ -f SHARED.txt ]] || { echo "no SHARED.txt: this is the library's own source, not a copy"; exit 0; }
want="$(sed -n 's/^tree: //p' SHARED.txt)"
if [[ "$hash" != "$want" ]]; then
  echo "lightcraft-cloud was changed here: it is a copy of the shared storage library ($(sed -n 's/^commit: //p' SHARED.txt))."
  echo "Make the change in githintz/storage-distributor (android/lightcraft-cloud) and copy it again with android/tools/shared-library/sync.sh."
  exit 1
fi
echo "lightcraft-cloud is the shared library at $(sed -n 's/^commit: //p' SHARED.txt)"
