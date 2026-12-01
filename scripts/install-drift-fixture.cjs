// Preloaded by test-install-shared-drift.sh only, in its freshly created dummy installation.
// Mutate between known reads, rather than depending on a timer or filesystem timestamp precision.
'use strict';
const fs = require('node:fs');
const path = require('node:path');
const [action, candidate, destination] = process.argv.slice(2);
const { DRIFT_SOURCE: root, DRIFT_CONTROL: control, DRIFT_STAGE: stage, DRIFT_CHANGE: change } = process.env;
if (root && candidate && path.resolve(candidate) === path.resolve(root) && ['snapshot','copy'].includes(action)) {
    const trace = path.join(control, 'trace');
    const marked = path.join(control, 'injected');
    const target = path.join(root, 'data', 'default-user', 'a-first.txt');
    const trigger = change === 'early' ? target : path.join(path.dirname(target), 'z-last.txt');
    const nativeOpen = fs.openSync, nativeRead = fs.readSync, nativeClose = fs.closeSync;
    const tracked = new Set();
    fs.appendFileSync(trace, action + (action === 'copy'
        ? ':' + (fs.existsSync(destination) && fs.readdirSync(destination).length ? 'dirty' : 'empty') : '') + '\n');
    if (action === stage && (change === 'always' || !fs.existsSync(marked))) {
        let fired = false;
        fs.openSync = function(file, ...args) {
            const fd = nativeOpen.call(this, file, ...args);
            if (String(file) === trigger) tracked.add(fd);
            return fd;
        };
        fs.closeSync = function(fd) {
            tracked.delete(fd);
            return nativeClose.call(this, fd);
        };
        fs.readSync = function(fd, ...args) {
            const n = nativeRead.call(this, fd, ...args);
            if (!n || fired || !tracked.has(fd)) return n;
            fired = true;
            const count = fs.existsSync(marked) ? Number(fs.readFileSync(marked, 'utf8')) + 1 : 1;
            fs.writeFileSync(marked, String(count));
            if (change === 'body') fs.writeFileSync(target, 'edited'); // Same length as "before".
            else if (change === 'identity') {
                const replacement = path.join(control, 'different-inode');
                fs.writeFileSync(replacement, 'before');
                fs.renameSync(replacement, target);
            } else if (change === 'members') {
                fs.writeFileSync(path.join(path.dirname(target), 'new-member'), 'not in the original listing');
            }
            // Also change the timestamp in hard-failure cases: it must not hide a concurrent edit.
            fs.utimesSync(target, 946684800 + count, 946684800 + count);
            if (change === 'cancel') fs.writeFileSync(path.join(control, 'stop'), 'cancel');
            return n;
        };
    }
}
