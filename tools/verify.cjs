// Optional integration check. npm install --prefix .local/check gltf-validator@2.0.0-dev.3.10
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const {zstdDecompressSync} = require('node:zlib');
const validator = require('../.local/check/node_modules/gltf-validator');

function checkKtx(data, levels, srgb) {
    assert.equal(data.subarray(0, 12).toString('hex'), 'ab4b5458203230bb0d0a1a0a');
    assert.equal(data.readUInt32LE(12), srgb ? 43 : 37);
    assert.equal(data.readUInt32LE(20), levels[0].width);
    assert.equal(data.readUInt32LE(24), levels[0].height);
    assert.equal(data.readUInt32LE(40), levels.length);
    assert.equal(data.readUInt32LE(44), 2);
    let end = data.length;
    for (const [i, mip] of levels.entries()) {
        const pos = 80 + 24*i;
        const start = Number(data.readBigUInt64LE(pos));
        const length = Number(data.readBigUInt64LE(pos+8));
        const bytes = Number(data.readBigUInt64LE(pos+16));
        assert.equal(start + length, end);
        assert.equal(bytes, mip.width * mip.height * 4);
        assert.equal(zstdDecompressSync(data.subarray(start, end), {maxOutputLength: bytes}).length, bytes);
        end = start;
    }
}

function checkGraph(root, report, totals) {
    const graph = JSON.parse(fs.readFileSync(path.join(root, report.materialGraph)));
    assert.equal(graph.schema, 'l2-material-ir');
    assert.equal(graph.schemaVersion, 1);
    const nodes = new Map(graph.nodes.map(n => [n.id, n]));
    assert.equal(nodes.size, graph.nodes.length);
    const assets = new Map(report.assets.map(a => [a.path, a]));
    totals.links = totals.ktx2 = totals.mipLevels = 0;
    for (const n of graph.nodes) {
        assert.equal(assets.get(n.path).name, n.name);
        assert.equal(n.id, n.name.toLowerCase());
        for (const {input, status} of n.inputs) {
            if (status === 'resolved') {
                assert.ok(nodes.has(input.target), input.target);
                totals.links++;
            } else assert.ok(['null', 'excluded', 'ambiguous', 'missing', 'failed'].includes(status));
        }
        if (n.kind !== 'TEXTURE') continue;
        for (const [space, relative] of Object.entries(n.texture.variants)) {
            const file = path.resolve(root, relative);
            assert.ok(file.startsWith(path.resolve(root) + path.sep));
            const data = fs.readFileSync(file);
            if (space === 'png') {
                assert.equal(data.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
                assert.equal(data.readUInt32BE(16), n.texture.levels[0].width);
                assert.equal(data.readUInt32BE(20), n.texture.levels[0].height);
            } else {
                assert.ok(space === 'srgb' || space === 'linear');
                checkKtx(data, n.texture.levels, space === 'srgb');
                totals.ktx2++;
                totals.mipLevels += n.texture.levels.length;
            }
        }
    }
}

async function verify(root) {
    const report = JSON.parse(fs.readFileSync(path.join(root, 'manifest.json'), 'utf8'));
    assert.ok([1, 2].includes(report.version));
    assert.equal(report.meshAxes, 'X,Z,Y');
    assert.ok(report.assets.length);
    const totals = {packages: report.packages.length, clips: 0, skippedKeys: 0, invalidUv: 0};
    if (report.materialGraph) checkGraph(root, report, totals);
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
            if (item.kind === 'TEXTURE' && report.materialGraph) continue;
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
