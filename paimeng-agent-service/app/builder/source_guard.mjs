// 受信启动器在每一阶段读取容器实际挂载的源码，再执行固定 npm 命令。
import { createHash } from 'node:crypto';
import { lstatSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';

const [expected, modePolicy, command, ...args] = process.argv.slice(1);
const root = '/workspace';
const leaves = [];
const privateName = name => [
    '.npmrc', '.netrc', '.git-credentials', '.ssh', '.aws', '.envrc', '.env',
].includes(name) || name.startsWith('.env.');

function collect(directory, relative = '') {
    for (const name of readdirSync(directory)) {
        const lower = name.toLowerCase();
        const file = join(directory, name);
        const path = relative ? relative + '/' + name : name;
        const info = lstatSync(file);
        if (!relative && ['node_modules', 'dist'].includes(name)) {
            if (!info.isDirectory()) {
                throw new Error('invalid writable mount');
            }
            continue;
        }
        if (privateName(lower) || (!relative && name === '.git')) {
            const masked = info.isDirectory() ? readdirSync(file).length === 0 : info.isFile() && info.size === 0;
            if (!masked) {
                throw new Error('private path not masked');
            }
            continue;
        }
        if (info.isDirectory()) {
            collect(file, path);
        } else {
            if (!info.isFile() || info.nlink !== 1) {
                throw new Error('invalid input type');
            }
            const mode = modePolicy === 'posix' && (info.mode & 0o100) ? '100755' : '100644';
            const body = readFileSync(file);
            const oid = createHash('sha1').update('blob ' + body.length + '\0').update(body).digest('hex');
            leaves.push([Buffer.from(path), mode + ' ' + oid + '\t' + path + '\n']);
        }
    }
}

try {
    collect(root);
    leaves.sort((left, right) => Buffer.compare(left[0], right[0]));
    const digest = createHash('sha256');
    for (const [, entry] of leaves) {
        digest.update(entry);
    }
    if (digest.digest('hex') !== expected) {
        throw new Error('input mismatch');
    }
} catch {
    console.error('构建容器读取的源码与已暂存的验证候选不一致，或源码无法读取');
    process.exit(74);
}

const result = spawnSync(command, args, { stdio: 'inherit' });
process.exit(result.status ?? 1);
