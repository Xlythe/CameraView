// The portrait detectors' runtime and models, put on the tests' page as an app puts them on its
// own: onnxruntime-web by a script tag, and the models named on the page. The folder is
// the one the run names with -Pcameraview.models, as for the desktop's tests; without it, the
// page has neither, and the portrait tests hold the detectors to reporting their models missing.
(function () {
    var fs = require('fs');
    var os = require('os');
    var path = require('path');
    var models = process.env.CAMERAVIEW_MODELS;
    if (!models) return;
    // The package's own folder, from its entry point: it exports nothing else to resolve.
    var entry = require.resolve('onnxruntime-web');
    var name = path.sep + 'onnxruntime-web' + path.sep;
    var runtime = path.join(entry.slice(0, entry.lastIndexOf(name) + name.length), 'dist');
    // What Karma serves a file outside its base folder at.
    function served(file) {
        return '/absolute' + path.resolve(file).split(path.sep).join('/');
    }
    // The page's own setting, before the tests run: where the models are, and where the
    // runtime's WebAssembly is, which it would find beside its script on an app's server.
    var setup = path.join(os.tmpdir(), 'cameraview-portrait-page-' + process.pid + '.js');
    // Each model by its own URL, so the text recognizer's data can be named beside them.
    var named = {};
    fs.readdirSync(models).filter(function (file) { return /\.onnx$/.test(file); }).forEach(function (file) {
        named[file] = served(path.join(models, file));
    });
    fs.writeFileSync(setup,
        "globalThis['com.xlythe.camera.models'] = Object.assign(globalThis['com.xlythe.camera.models'] || {}, " +
            JSON.stringify(named) + ');\n' +
        'globalThis.ort.env.wasm.wasmPaths = ' + JSON.stringify(served(runtime) + '/') + ';\n');
    config.files.unshift(
        { pattern: path.join(runtime, 'ort.min.js'), included: true, served: true, watched: false },
        { pattern: setup, included: true, served: true, watched: false });
    config.files.push(
        { pattern: path.join(runtime, '*.wasm'), included: false, served: true, watched: false },
        { pattern: path.join(runtime, '*.mjs'), included: false, served: true, watched: false },
        { pattern: path.join(models, '*.onnx'), included: false, served: true, watched: false });
    config.mime = Object.assign({}, config.mime, { 'text/javascript': ['mjs'], 'application/wasm': ['wasm'] });
})();
