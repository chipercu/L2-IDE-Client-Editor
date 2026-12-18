// Optional integration check. npm install --prefix .local/check gltf-validator@2.0.0-dev.3.10
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const validator = require('../.local/check/node_modules/gltf-validator');

async function verify(root) {
    const report = JSON.parse(fs.readFileSync(path.join(root, 'manifest.json'), 'utf8'));
    assert.equal(report.version, 1);
    assert.equal(report.meshAxes, 'X,Z,Y');
    assert.ok(report.assets.length);
    const totals = {packages: report.packages.length, clips: 0, skippedKeys: 0, invalidUv: 0};
    let handle, current;
    try {
        for (const item of report.assets) {
            totals[item.kind] = (totals[item.kind] || 0) + 1;
            const file = path.resolve(root, item.path);
            assert.ok(file.startsWith(path.resolve(root) + path.sep));
            if (item.kind === 'EFFECT') {
                if (current !== file) {
                    if (handle !== undefined) fs.closeSync(handle);
                    handle = fs.openSync(file, 'r');
                    current = file;
                }
                const data = Buffer.alloc(item.length);
                assert.equal(fs.readSync(handle, data, 0, data.length, item.offset), data.length);
                assert.equal(JSON.parse(data).name, item.name);
                continue;
            }
            const data = fs.readFileSync(file);
            if (item.kind === 'TEXTURE') {
                assert.equal(data.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
                assert.ok(data.readUInt32BE(16) && data.readUInt32BE(20));
            } else if (item.kind === 'MATERIAL') {
                assert.equal(JSON.parse(data).name, item.name);
            } else {
                const result = await validator.validateBytes(new Uint8Array(data));
                assert.equal(result.issues.numErrors + result.issues.numWarnings, 0,
                    item.path + ' ' + JSON.stringify(result.issues.messages.slice(0, 3)));
                const doc = JSON.parse(data.subarray(20, 20 + data.readUInt32LE(12)));
                if (item.kind === 'SKIN') assert.ok(doc.skins[0].joints.length);
                if (item.kind === 'STATIC') totals.invalidUv += doc.meshes[0].extras.invalidUv;
                if (item.kind === 'ANIMATION') {
                    totals.clips += doc.animations.length;
                    for (const clip of doc.animations) totals.skippedKeys += clip.extras.skippedKeys;
                }
            }
        }
    } finally {
        if (handle !== undefined) fs.closeSync(handle);
    }
    console.log(totals);
    assert.equal(totals.skippedKeys, report.skippedKeys);
    assert.equal(totals.invalidUv, report.invalidUv);
    assert.deepEqual(report.errors, []);
}

verify(process.argv[2]).catch(e => { console.error(e); process.exitCode = 1; });
