// The barcode scanner's polyfill, put on the tests' page as an app that wants barcodes in every
// browser puts it on its own: by a script tag, which adds a BarcodeDetector only where the
// browser has none of its own, with its WebAssembly served beside the page instead of from a CDN.
(function () {
    var fs = require('fs');
    var os = require('os');
    var path = require('path');
    // Each package's own folder, from its entry point: neither exports its package.json.
    function folderOf(name) {
        var entry = require.resolve(name);
        var marker = path.sep + name + path.sep;
        return entry.slice(0, entry.lastIndexOf(marker) + marker.length);
    }
    var polyfill = path.join(folderOf('barcode-detector'), 'dist', 'iife', 'polyfill.js');
    var reader = path.join(folderOf('zxing-wasm'), 'dist', 'reader', 'zxing_reader.wasm');
    // What Karma serves a file outside its base folder at.
    function served(file) {
        return '/absolute' + path.resolve(file).split(path.sep).join('/');
    }
    var setup = path.join(os.tmpdir(), 'cameraview-barcode-page-' + process.pid + '.js');
    fs.writeFileSync(setup,
        'globalThis.BarcodeDetectionAPI.prepareZXingModule({ overrides: { locateFile: function (file, prefix) {\n' +
        '    return file.endsWith(".wasm") ? ' + JSON.stringify(served(reader)) + ' : prefix + file;\n' +
        '} } });\n');
    config.files.unshift(
        { pattern: polyfill, included: true, served: true, watched: false },
        { pattern: setup, included: true, served: true, watched: false });
    config.files.push({ pattern: reader, included: false, served: true, watched: false });
    config.mime = Object.assign({}, config.mime, { 'application/wasm': ['wasm'] });
})();
