
const fs = require('node:fs');
const { setTimeout: sleep } = require('node:timers/promises');

async function main() {
    const [name, device] = process.argv.slice(2);
    if (!/^[a-f0-9]+$/.test(name) || !/^\d+:\d+$/.test(device)) {
        throw new Error('Expected an isolated scratch filename and a device major:minor number');
    }
    const scratch = '/probe/' + name + '.dat';
    const fd = fs.openSync(scratch, 'wx', 0o600);
    const block = Buffer.alloc(4096, 65);
    const [major, minor] = device.split(':');
    let running = true;
    process.on('SIGTERM', () => { running = false; });
    process.on('SIGINT', () => { running = false; });
    try {
        process.stdout.write('epoch_us,sync_us,write_us,device,writes_completed,write_ms,flushes_completed,flush_ms,io_in_progress,weighted_io_ms\n');
        for (let position = 0; running; position += block.length) {
            const start = process.hrtime.bigint();
            if (fs.writeSync(fd, block, 0, block.length, position) !== block.length) {
                throw new Error('Short probe write');
            }
            const writeUs = Number(process.hrtime.bigint() - start) / 1000;
            const epochUs = Date.now() * 1000;
            const syncStart = process.hrtime.bigint();
            fs.fdatasyncSync(fd);
            const syncUs = Number(process.hrtime.bigint() - syncStart) / 1000;
            const fields = fs.readFileSync('/proc/diskstats', 'utf8').split('\n')
                .map(line => line.trim().split(/\s+/))
                .find(row => row[0] === major && row[1] === minor);
            if (!fields || fields.length < 20) {
                throw new Error('Missing VM block-device counters for ' + device);
            }
            const sample = [epochUs, syncUs.toFixed(3), writeUs.toFixed(3), fields[2],
                fields[7], fields[10], fields[18], fields[19], fields[11], fields[13]];
            process.stdout.write(sample.join(',') + '\n');
            await sleep(500);
        }
    } finally {
        fs.closeSync(fd);
        fs.unlinkSync(scratch);
    }
}
main().catch(error => {
    process.stderr.write(error.message + '\n');
    process.exitCode = 1;
});
