// tesseract.js and Tesseract's language data, put on the tests' page as an app puts them on its
// own: tesseract.js by a script tag, its worker and core served beside it rather than fetched
// from jsDelivr, and the data named on the page. The data's folder is the one the run names with
// -Pcameraview.tessdata, as for the desktop's tests; without it, the page has neither, and the
// text tests hold the recognizer to reporting its data missing.
(function () {
    var fs = require('fs');
    var os = require('os');
    var path = require('path');
    var tessdata = process.env.CAMERAVIEW_TESSDATA;
    if (!tessdata) return;
    // Each package's own folder, from its entry point.
    function folderOf(name) {
        var entry = require.resolve(name);
        var marker = path.sep + name + path.sep;
        return entry.slice(0, entry.lastIndexOf(marker) + marker.length);
    }
    var dist = path.join(folderOf('tesseract.js'), 'dist');
    var core = folderOf('tesseract.js-core');
    // What Karma serves a file outside its base folder at.
    function served(file) {
        return '/absolute' + path.resolve(file).split(path.sep).join('/');
    }
    var named = {};
    fs.readdirSync(tessdata).filter(function (file) { return /\.traineddata$/.test(file); }).forEach(function (file) {
        named[file] = served(path.join(tessdata, file));
    });
    // The page's own setting, before the tests run: where the data is, and where tesseract.js's
    // worker and core are, which its worker, started from a blob, fetches by their full URLs.
    var setup = path.join(os.tmpdir(), 'cameraview-tesseract-page-' + process.pid + '.js');
    fs.writeFileSync(setup,
        "globalThis['com.xlythe.camera.models'] = Object.assign(globalThis['com.xlythe.camera.models'] || {}, " +
            JSON.stringify(named) + ');\n' +
        '(function () {\n' +
        '    var createWorker = globalThis.Tesseract.createWorker;\n' +
        '    globalThis.Tesseract.createWorker = function (langs, oem, options, config) {\n' +
        '        return createWorker(langs, oem, Object.assign({\n' +
        '            workerPath: location.origin + ' + JSON.stringify(served(path.join(dist, 'worker.min.js'))) + ',\n' +
        '            corePath: location.origin + ' + JSON.stringify(served(core)) + ',\n' +
        '        }, options), config);\n' +
        '    };\n' +
        '})();\n');
    config.files.unshift(
        { pattern: path.join(dist, 'tesseract.min.js'), included: true, served: true, watched: false },
        { pattern: setup, included: true, served: true, watched: false });
    config.files.push(
        { pattern: path.join(dist, 'worker.min.js'), included: false, served: true, watched: false },
        { pattern: path.join(core, '*.js'), included: false, served: true, watched: false },
        { pattern: path.join(core, '*.wasm'), included: false, served: true, watched: false },
        { pattern: path.join(tessdata, '*.traineddata'), included: false, served: true, watched: false });
    config.mime = Object.assign({}, config.mime, { 'application/wasm': ['wasm'] });
})();
