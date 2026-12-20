package com.xlythe.camera.compose

/** What [canvasCamera] replaced, for [endCanvasCamera] to put back. */
internal external interface CanvasCameraJs : JsAny

/** What a [canvasCamera] shows. */
internal enum class CanvasPattern {
    /** An orange ball moving over blue, the same colours every frame. */
    BALL,

    /**
     * Blocks of many colours scrolling four pixels a frame to the left, as the view does while a
     * camera turns right.
     */
    SCROLL,
}

/**
 * Has the page's getUserMedia give a camera stream of [pattern], drawn on a [width] x [height]
 * canvas [rate] times a second, in place of the browser's camera, with the microphone as it was,
 * until [endCanvasCamera]. A browser's fake camera drifts in colour from frame to frame; this
 * one doesn't, and it moves as a test needs.
 */
internal fun canvasCamera(pattern: CanvasPattern, width: Int, height: Int, rate: Int = 30): CanvasCameraJs =
    canvasCameraOf(pattern.ordinal, width, height, rate)

private fun canvasCameraOf(pattern: Int, width: Int, height: Int, rate: Int): CanvasCameraJs = js("""
    (function () {
        var devices = navigator.mediaDevices;
        var original = devices.getUserMedia;
        var canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        var context = canvas.getContext('2d');
        var strip = null;
        if (pattern === 1) {
            // A strip of blocks from a fixed seed, so every run scrolls the same picture.
            strip = document.createElement('canvas');
            strip.width = width * 8;
            strip.height = height;
            var s = strip.getContext('2d');
            var seed = 12345;
            function next() { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648; }
            s.fillStyle = '#808080';
            s.fillRect(0, 0, strip.width, strip.height);
            for (var i = 0; i < strip.width / 6; i++) {
                s.fillStyle = 'rgb(' + Math.floor(next() * 256) + ',' + Math.floor(next() * 256) + ',' + Math.floor(next() * 256) + ')';
                s.fillRect(next() * strip.width, next() * height, 10 + next() * 70, 10 + next() * 70);
            }
        }
        var start = performance.now();
        var frame = 0;
        var timer = setInterval(function () {
            if (strip) {
                var x = (frame * 4) % (strip.width - width);
                context.drawImage(strip, x, 0, width, height, 0, 0, width, height);
            } else {
                var t = (performance.now() - start) / 1000;
                context.fillStyle = '#2060c0';
                context.fillRect(0, 0, width, height);
                context.fillStyle = '#e0a040';
                context.beginPath();
                context.arc(width / 2 + width * 400 / 1280 * Math.cos(t), height / 2 + height * 200 / 720 * Math.sin(2 * t),
                    height / 8, 0, 2 * Math.PI);
                context.fill();
            }
            frame++;
        }, 1000 / rate);
        var streams = [];
        // The browser's own camera is still asked for, and let go at once, so the browser grants
        // it and names its cameras as it does for a page that streams one.
        devices.getUserMedia = function (constraints) {
            if (!constraints || !constraints.video) return original.call(devices, constraints);
            return original.call(devices, constraints).then(function (real) {
                real.getTracks().forEach(function (t) { t.stop(); });
                var stream = canvas.captureStream(rate);
                // Says its rate and size, as a camera's track does.
                var track = stream.getVideoTracks()[0];
                var settings = track.getSettings.bind(track);
                track.getSettings = function () {
                    var s = settings();
                    s.frameRate = rate;
                    s.width = width;
                    s.height = height;
                    return s;
                };
                streams.push(stream);
                return stream;
            });
        };
        return { original: original, timer: timer, streams: streams };
    })()
""")

/** Puts back the getUserMedia [canvasCamera] replaced, and stops its canvas. */
internal fun endCanvasCamera(camera: CanvasCameraJs): Unit = js("""
    (function () {
        navigator.mediaDevices.getUserMedia = camera.original;
        clearInterval(camera.timer);
        camera.streams.forEach(function (s) { s.getTracks().forEach(function (t) { t.stop(); }); });
    })()
""")
