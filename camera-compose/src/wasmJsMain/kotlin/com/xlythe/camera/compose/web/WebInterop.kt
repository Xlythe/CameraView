@file:OptIn(UnsafeWasmMemoryApi::class)

package com.xlythe.camera.compose.web

import kotlin.js.Promise
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator
import org.w3c.dom.HTMLElement

// The browser's media APIs, as the web provider uses them. Each call that can fail resolves with
// what went wrong rather than rejecting, so a failure arrives as a DOMException's name, which
// each caller maps to the library's own failures.

/** A MediaStream. */
internal external interface MediaStreamJs : JsAny

/** A MediaStreamTrack. */
internal external interface TrackJs : JsAny

/** An HTMLVideoElement. */
internal external interface VideoJs : JsAny

/** A Uint8Array. */
internal external interface BytesJs : JsAny

/** A camera or microphone as enumerateDevices lists it, with what its capabilities say. */
internal external interface DeviceJs : JsAny {
    /** Its deviceId, empty until the page may use it. */
    val id: String

    /** Its groupId: a camera and microphone of one device share it. */
    val group: String

    /** Its label, empty until the page may use it. */
    val label: String

    /** Its facingMode, "user" or "environment", or empty where the browser doesn't say. */
    val facing: String

    /** Its largest width, or 0 where the browser doesn't say. */
    val maxWidth: Int

    /** Its largest height, or 0 where the browser doesn't say. */
    val maxHeight: Int

    /** Its lowest frame rate, or 0 where the browser doesn't say. */
    val minRate: Double

    /** Its highest frame rate, or 0 where the browser doesn't say. */
    val maxRate: Double
}

/** What getUserMedia gave: a stream, or the name of the error it failed with. */
internal external interface UserMediaJs : JsAny {
    /** The stream, or null where it failed. */
    val stream: MediaStreamJs?

    /** The DOMException's name where it failed, such as NotAllowedError; empty otherwise. */
    val error: String
}

/** A track's settings, as it runs. */
internal external interface SettingsJs : JsAny {
    /** Its width in pixels. */
    val width: Int

    /** Its height in pixels. */
    val height: Int

    /** Its frame rate, or 0 where the browser doesn't say. */
    val rate: Double

    /** Its facingMode, or empty where the browser doesn't say. */
    val facing: String
}

/** Whether the page may ask for a camera at all: only a secure page in a browser can. */
internal fun hasMediaDevices(): Boolean =
    js("!!(globalThis.navigator && navigator.mediaDevices && navigator.mediaDevices.getUserMedia)")

/** The devices of [kind], videoinput or audioinput, with each camera's capabilities. */
internal fun listDevices(kind: String): Promise<JsArray<DeviceJs>> = js("""
    navigator.mediaDevices.enumerateDevices().then(function (all) {
        return all.filter(function (d) { return d.kind === kind; }).map(function (d) {
            var caps = {};
            try { caps = (d.getCapabilities && d.getCapabilities()) || {}; } catch (e) {}
            var facing = (caps.facingMode && caps.facingMode[0]) || '';
            return {
                id: d.deviceId || '', group: d.groupId || '', label: d.label || '', facing: facing,
                maxWidth: (caps.width && caps.width.max) | 0, maxHeight: (caps.height && caps.height.max) | 0,
                minRate: (caps.frameRate && caps.frameRate.min) || 0, maxRate: (caps.frameRate && caps.frameRate.max) || 0
            };
        });
    }, function () { return []; })
""")

/** Calls [changed] whenever a device comes or goes. */
internal fun onDeviceChange(changed: () -> Unit): Unit =
    js("navigator.mediaDevices.addEventListener('devicechange', function () { changed(); })")

/**
 * What the Permissions API says of [name], camera or microphone: granted, prompt or denied, or
 * unknown where the browser doesn't say. [changed] hears each change after.
 */
internal fun queryPermission(name: String, changed: (String) -> Unit): Promise<JsString> = js("""
    (navigator.permissions && navigator.permissions.query)
        ? navigator.permissions.query({ name: name }).then(function (status) {
            status.onchange = function () { changed(status.state); };
            return status.state;
        }, function () { return 'unknown'; })
        : Promise.resolve('unknown')
""")

/**
 * Asks for a camera stream: [deviceId]'s, or any where it's empty, near [width] x [height] at
 * [rate] where those are above 0; or for a microphone's alone where [video] is false.
 */
internal fun userMedia(video: Boolean, deviceId: String, width: Int, height: Int, rate: Double): Promise<UserMediaJs> = js("""
    (function () {
        var constraints;
        if (video) {
            var v = {};
            if (deviceId) v.deviceId = { exact: deviceId };
            // Chrome lists a camera's zoom only for a stream that asked for it.
            v.zoom = true;
            if (width > 0) v.width = { ideal: width };
            if (height > 0) v.height = { ideal: height };
            if (rate > 0) v.frameRate = { ideal: rate };
            constraints = { video: v, audio: false };
        } else {
            constraints = { video: false, audio: true };
        }
        return navigator.mediaDevices.getUserMedia(constraints).then(
            function (s) { return { stream: s, error: '' }; },
            function (e) { return { stream: null, error: (e && e.name) || 'Error' }; });
    })()
""")

/** The stream's first video track, or its first audio track where it has none. */
internal fun firstTrack(stream: MediaStreamJs): TrackJs =
    js("stream.getVideoTracks()[0] || stream.getAudioTracks()[0]")

/** Stops every track of [stream], which lets its device go. */
internal fun stopStream(stream: MediaStreamJs): Unit =
    js("stream.getTracks().forEach(function (t) { t.stop(); })")

/** [track]'s settings now. */
internal fun settingsOf(track: TrackJs): SettingsJs = js("""
    (function () {
        var s = track.getSettings ? track.getSettings() : {};
        return { width: s.width | 0, height: s.height | 0, rate: s.frameRate || 0, facing: s.facingMode || '' };
    })()
""")

/** Calls [ended] when [track] ends for good, and [muted] each time it's muted or unmuted. */
internal fun onTrackEvents(track: TrackJs, ended: () -> Unit, muted: (Boolean) -> Unit): Unit = js("""
    (function () {
        track.addEventListener('ended', function () { ended(); });
        track.addEventListener('mute', function () { muted(true); });
        track.addEventListener('unmute', function () { muted(false); });
    })()
""")

/** Whether the page is hidden, as a page in a background tab is. */
internal fun pageHidden(): Boolean = js("document.visibilityState === 'hidden'")

/**
 * A video element playing [stream], muted, laid out from its top left corner at the stream's
 * own size, for a transform to place.
 */
internal fun videoOf(stream: MediaStreamJs): VideoJs = js("""
    (function () {
        var v = document.createElement('video');
        v.muted = true;
        v.playsInline = true;
        v.autoplay = true;
        v.setAttribute('playsinline', '');
        v.srcObject = stream;
        v.style.position = 'absolute';
        v.style.left = '0';
        v.style.top = '0';
        v.style.transformOrigin = '0 0';
        v.style.objectFit = 'fill';
        v.style.pointerEvents = 'none';
        return v;
    })()
""")

/**
 * Starts [video] and resolves with true once it knows its size, or false where it doesn't
 * within [timeoutMillis].
 */
internal fun started(video: VideoJs, timeoutMillis: Int): Promise<JsBoolean> = js("""
    new Promise(function (resolve) {
        var done = false;
        function finish(ok) { if (!done) { done = true; resolve(ok); } }
        if (video.videoWidth > 0) finish(true);
        video.addEventListener('loadedmetadata', function () { finish(video.videoWidth > 0); }, { once: true });
        video.addEventListener('resize', function () { if (video.videoWidth > 0) finish(true); });
        var p = video.play();
        if (p && p.catch) p.catch(function () {});
        setTimeout(function () { finish(video.videoWidth > 0); }, timeoutMillis);
    })
""")

/** [video]'s width in pixels. */
internal fun videoWidth(video: VideoJs): Int = js("video.videoWidth | 0")

/** [video]'s height in pixels. */
internal fun videoHeight(video: VideoJs): Int = js("video.videoHeight | 0")

/** Calls [resized] with [video]'s new size each time it changes, as a phone turning does. */
internal fun onResize(video: VideoJs, resized: (Int, Int) -> Unit): Unit = js(
    "video.addEventListener('resize', function () { resized(video.videoWidth | 0, video.videoHeight | 0); })")

/** Stops [video] and lets its stream go. */
internal fun releaseVideo(video: VideoJs): Unit = js("""
    (function () {
        try { video.pause(); } catch (e) {}
        video.srcObject = null;
        video.removeAttribute('src');
        if (video.parentNode) video.parentNode.removeChild(video);
    })()
""")

/**
 * Places [video], whose pixels are buffer pixels, by the CSS matrix (a, b, c, d, tx, ty) in CSS
 * pixels, or hides it where [shown] is false.
 */
internal fun placeVideo(
    video: VideoJs, width: Int, height: Int,
    a: Double, b: Double, c: Double, d: Double, tx: Double, ty: Double, shown: Boolean,
): Unit = js("""
    (function () {
        video.style.width = width + 'px';
        video.style.height = height + 'px';
        video.style.transform = 'matrix(' + a + ',' + b + ',' + c + ',' + d + ',' + tx + ',' + ty + ')';
        video.style.visibility = shown ? 'visible' : 'hidden';
    })()
""")

/** The page's CSS pixels to a device pixel, which Compose's pixels are. */
internal fun devicePixelRatio(): Double = js("globalThis.devicePixelRatio || 1")

/**
 * The part of [source]'s frame, a video or the effects' canvas, from ([sx], [sy]), [sw] x [sh] in
 * buffer pixels, drawn at [width] x [height], mirrored where [mirrored] is true, and encoded as
 * [type] at [quality] from 0 to 1. Resolves with the encoded bytes, or null where the browser
 * couldn't encode them.
 */
internal fun grabFrame(
    source: JsAny, sx: Int, sy: Int, sw: Int, sh: Int, width: Int, height: Int,
    mirrored: Boolean, type: String, quality: Double,
): Promise<BytesJs?> = js("""
    new Promise(function (resolve) {
        var canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        var context = canvas.getContext('2d');
        if (mirrored) { context.translate(width, 0); context.scale(-1, 1); }
        context.drawImage(source, sx, sy, sw, sh, 0, 0, width, height);
        canvas.toBlob(function (blob) {
            if (!blob) { resolve(null); return; }
            blob.arrayBuffer().then(function (b) { resolve(new Uint8Array(b)); }, function () { resolve(null); });
        }, type, quality);
    })
""")

/** The first of [types] MediaRecorder can write here, or empty where it writes none of them. */
internal fun recordableType(types: String): String = js("""
    (function () {
        if (typeof MediaRecorder === 'undefined') return '';
        var all = types.split('|');
        for (var i = 0; i < all.length; i++) if (MediaRecorder.isTypeSupported(all[i])) return all[i];
        return '';
    })()
""")

/** A recording under way: MediaRecorder, and the canvas it records drawn from the camera. */
internal external interface RecorderJs : JsAny

/**
 * Starts recording [video]'s frames, from ([sx], [sy]), [sw] x [sh] in buffer pixels, drawn at
 * [width] x [height] and mirrored where [mirrored] is true, with [audio]'s tracks where it isn't
 * null, as [type] at [bitsPerSecond]. Each frame is the canvas [effects] draws the frame on and
 * returns, where it does, and the video where it returns null, as it does with no effect set.
 * Hands each part of the file to [data] in order, then calls [stopped] once the last is handed
 * over, or [failed] with the error's name.
 */
internal fun startRecorder(
    video: VideoJs, sx: Int, sy: Int, sw: Int, sh: Int, width: Int, height: Int, mirrored: Boolean,
    rate: Double, audio: MediaStreamJs?, type: String, bitsPerSecond: Int,
    effects: () -> JsAny?,
    data: (BytesJs) -> Unit, stopped: () -> Unit, failed: (String) -> Unit,
): RecorderJs = js("""
    (function () {
        var canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        var context = canvas.getContext('2d');
        if (mirrored) { context.translate(width, 0); context.scale(-1, 1); }
        var running = true;
        var last = 0;
        var period = 1000 / (rate > 0 ? rate : 30);
        function draw() {
            if (!running) return;
            if (video.readyState >= 2) {
                var source = effects() || video;
                context.drawImage(source, sx, sy, sw, sh, 0, 0, width, height);
            }
            last = performance.now();
        }
        // Drawn with each camera frame where the browser says when one shows, and on a timer
        // too, which keeps the recording going where the video isn't on screen.
        function onFrame() { if (!running) return; draw(); video.requestVideoFrameCallback(onFrame); }
        if (video.requestVideoFrameCallback) video.requestVideoFrameCallback(onFrame);
        var timer = setInterval(function () { if (performance.now() - last > period * 1.5) draw(); }, period);
        draw();
        var tracks = canvas.captureStream().getVideoTracks();
        if (audio) tracks = tracks.concat(audio.getAudioTracks());
        var recorder = new MediaRecorder(new MediaStream(tracks), { mimeType: type, videoBitsPerSecond: bitsPerSecond });
        var chain = Promise.resolve();
        recorder.ondataavailable = function (e) {
            if (!e.data || !e.data.size) return;
            var blob = e.data;
            chain = chain.then(function () { return blob.arrayBuffer(); }).then(function (b) { data(new Uint8Array(b)); });
        };
        recorder.onstop = function () {
            running = false;
            clearInterval(timer);
            tracks.forEach(function (t) { if (t.kind === 'video') t.stop(); });
            chain.then(function () { stopped(); });
        };
        recorder.onerror = function (e) { failed((e && e.error && e.error.name) || 'Error'); };
        recorder.start(250);
        return { recorder: recorder };
    })()
""")

/** Pauses [recorder], or resumes it where [paused] is false. */
internal fun pauseRecorder(recorder: RecorderJs, paused: Boolean): Unit = js("""
    (function () {
        var r = recorder.recorder;
        if (paused && r.state === 'recording') r.pause();
        if (!paused && r.state === 'paused') r.resume();
    })()
""")

/** Stops [recorder], which hands over what's left and then calls its stopped callback. */
internal fun stopRecorder(recorder: RecorderJs): Unit =
    js("(function () { if (recorder.recorder.state !== 'inactive') recorder.recorder.stop(); })()")

/** Whether [recorder] has stopped. */
internal fun recorderStopped(recorder: RecorderJs): Boolean = js("recorder.recorder.state === 'inactive'")

/** The length of [bytes]. */
internal fun lengthOf(bytes: BytesJs): Int = js("bytes.length")

/** Copies [bytes] into the module's memory at [address]. */
private fun copyIn(bytes: BytesJs, address: Int): Unit =
    js("new Uint8Array(wasmExports.memory.buffer, address, bytes.length).set(bytes)")

/** A copy of [length] bytes of the module's memory at [address]. */
private fun copyOut(address: Int, length: Int): BytesJs =
    js("new Uint8Array(wasmExports.memory.buffer, address, length).slice()")

/**
 * [bytes] as a Kotlin array, copied through the module's memory in one call rather than a
 * call a byte.
 */
internal fun BytesJs.toByteArray(): ByteArray {
    val length = lengthOf(this)
    val out = ByteArray(length)
    if (length == 0) return out
    withScopedMemoryAllocator { allocator ->
        val pointer = allocator.allocate(length)
        copyIn(this, pointer.address.toInt())
        for (i in 0 until length) out[i] = (pointer + i).loadByte()
    }
    return out
}

/** [length] of these bytes from [offset], as a Uint8Array of their own. */
internal fun ByteArray.toBytesJs(offset: Int = 0, length: Int = size - offset): BytesJs =
    withScopedMemoryAllocator { allocator ->
        val pointer = allocator.allocate(maxOf(length, 1))
        for (i in 0 until length) (pointer + i).storeByte(this[offset + i])
        copyOut(pointer.address.toInt(), length)
    }

/** An array of Uint8Arrays, for a Blob of several parts. */
internal external interface PartsJs : JsAny

/** A new, empty array of parts. */
internal fun newParts(): PartsJs = js("[]")

/** Adds [bytes] to [parts]. */
internal fun addPart(parts: PartsJs, bytes: BytesJs): Unit = js("parts.push(bytes)")

/** Saves [parts] as a file named [name], of type [type], through the browser's downloads. */
internal fun download(parts: PartsJs, type: String, name: String): Unit = js("""
    (function () {
        var url = URL.createObjectURL(new Blob(parts, { type: type }));
        var a = document.createElement('a');
        a.href = url;
        a.download = name;
        a.style.display = 'none';
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(function () { URL.revokeObjectURL(url); }, 60000);
    })()
""")

/** An object URL for a Blob of [parts], of type [type], which [revokeUrl] lets go. */
internal fun blobUrl(parts: PartsJs, type: String): String =
    js("URL.createObjectURL(new Blob(parts, { type: type }))")

/** Lets an object URL go. */
internal fun revokeUrl(url: String): Unit = js("URL.revokeObjectURL(url)")

/**
 * A video element playing the file at [url], laid out to be placed, which says it's [ready]
 * with its length in milliseconds and its size, that it [ended], [failed], or started or stopped
 * [playing] by itself.
 */
internal fun playerOf(
    url: String,
    ready: (Double, Int, Int) -> Unit,
    ended: () -> Unit,
    failed: () -> Unit,
    playing: (Boolean) -> Unit,
): VideoJs = js("""
    (function () {
        var v = document.createElement('video');
        v.playsInline = true;
        v.setAttribute('playsinline', '');
        v.preload = 'auto';
        v.style.position = 'absolute';
        v.style.objectFit = 'fill';
        v.style.pointerEvents = 'none';
        var told = false;
        function tell() {
            if (told || !(v.videoWidth > 0)) return;
            // A recording a browser writes may not say how long it is until it's read through.
            if (!isFinite(v.duration)) {
                v.currentTime = 1e9;
                v.addEventListener('timeupdate', function onTime() {
                    v.removeEventListener('timeupdate', onTime);
                    v.currentTime = 0;
                    told = true;
                    ready(isFinite(v.duration) ? v.duration * 1000 : 0, v.videoWidth, v.videoHeight);
                });
                return;
            }
            told = true;
            ready(v.duration * 1000, v.videoWidth, v.videoHeight);
        }
        v.addEventListener('loadeddata', tell);
        v.addEventListener('ended', function () { if (!v.loop) ended(); });
        v.addEventListener('error', function () { failed(); });
        v.addEventListener('play', function () { playing(true); });
        v.addEventListener('pause', function () { if (!v.ended) playing(false); });
        v.src = url;
        v.load();
        return v;
    })()
""")

/** Plays [video], or pauses it where [play] is false. */
internal fun playVideo(video: VideoJs, play: Boolean): Unit = js("""
    (function () {
        if (play) { var p = video.play(); if (p && p.catch) p.catch(function () {}); } else video.pause();
    })()
""")

/** Moves [video] to [millis] from its start. */
internal fun seekVideo(video: VideoJs, millis: Double): Unit = js("video.currentTime = millis / 1000")

/** How far [video] has played, in milliseconds. */
internal fun videoPosition(video: VideoJs): Double = js("(video.currentTime || 0) * 1000")

/** Sets whether [video] starts again at its end. */
internal fun loopVideo(video: VideoJs, loop: Boolean): Unit = js("video.loop = loop")

/** Sets how loud [video] plays, from 0 to 1. */
internal fun videoVolume(video: VideoJs, volume: Double): Unit = js("video.volume = volume")

/** Places [video] at ([x], [y]), [width] x [height] in CSS pixels, or hides it where [shown] is false. */
internal fun placePlayer(video: VideoJs, x: Double, y: Double, width: Double, height: Double, shown: Boolean): Unit = js("""
    (function () {
        video.style.left = x + 'px';
        video.style.top = y + 'px';
        video.style.width = width + 'px';
        video.style.height = height + 'px';
        video.style.visibility = shown ? 'visible' : 'hidden';
    })()
""")

/**
 * The frame of the video at [url] that shows at [millis], scaled down where it's larger to no
 * less than covers [width] x [height], encoded as PNG, or null where the browser can't show it.
 */
internal fun videoFrameOf(url: String, millis: Double, width: Int, height: Int): Promise<BytesJs?> = js("""
    new Promise(function (resolve) {
        var v = document.createElement('video');
        v.muted = true;
        v.preload = 'auto';
        var done = false;
        function finish(value) { if (!done) { done = true; v.removeAttribute('src'); v.load(); resolve(value); } }
        function draw() {
            var scale = (width > 0 && height > 0) ? Math.min(1, Math.max(width / v.videoWidth, height / v.videoHeight)) : 1;
            var w = Math.max(1, Math.round(v.videoWidth * scale)), h = Math.max(1, Math.round(v.videoHeight * scale));
            if (!(w > 0 && h > 0)) { finish(null); return; }
            var c = document.createElement('canvas');
            c.width = w; c.height = h;
            c.getContext('2d').drawImage(v, 0, 0, w, h);
            c.toBlob(function (b) {
                if (!b) { finish(null); return; }
                b.arrayBuffer().then(function (a) { finish(new Uint8Array(a)); }, function () { finish(null); });
            }, 'image/png');
        }
        v.addEventListener('error', function () { finish(null); });
        v.addEventListener('loadeddata', function () {
            var at = millis / 1000;
            if (isFinite(v.duration)) at = Math.min(at, Math.max(0, v.duration - 0.001));
            if (Math.abs(v.currentTime - at) < 0.0005) { draw(); return; }
            v.addEventListener('seeked', draw, { once: true });
            v.currentTime = at;
        });
        setTimeout(function () { finish(null); }, 15000);
        v.src = url;
        v.load();
    })
""")

/**
 * Moves the box Compose holds [element] in under its canvas: behind it in the stacking context
 * of the canvas's own container, which this makes one so the box stays above the page.
 */
internal fun placeUnderCanvas(element: HTMLElement): Unit = js("""
    (function () {
        var box = element.parentElement;
        if (!box || box.style.zIndex === '-1') return;
        box.style.zIndex = '-1';
        for (var node = box.parentElement; node; node = node.parentElement) {
            if (node.querySelector(':scope > canvas')) {
                node.style.isolation = 'isolate';
                return;
            }
        }
    })()
""")

/**
 * What a track lets a page set, from its capabilities: each range's lowest, highest and step,
 * NaN where it hasn't the control, and each mode list joined by commas.
 */
internal external interface ControlsJs : JsAny {
    /** The zoom's lowest. */
    val zoomMin: Double

    /** The zoom's highest. */
    val zoomMax: Double

    /** The zoom's step. */
    val zoomStep: Double

    /** The exposure compensation's lowest, in EV. */
    val evMin: Double

    /** The exposure compensation's highest. */
    val evMax: Double

    /** The exposure compensation's step. */
    val evStep: Double

    /** The ISO's lowest. */
    val isoMin: Double

    /** The ISO's highest. */
    val isoMax: Double

    /** The ISO's step. */
    val isoStep: Double

    /** The exposure time's lowest, in 100 µs. */
    val timeMin: Double

    /** The exposure time's highest. */
    val timeMax: Double

    /** The exposure time's step. */
    val timeStep: Double

    /** The focus distance's lowest, in metres. */
    val focusMin: Double

    /** The focus distance's highest. */
    val focusMax: Double

    /** The focus distance's step. */
    val focusStep: Double

    /** The colour temperature's lowest, in kelvin. */
    val kelvinMin: Double

    /** The colour temperature's highest. */
    val kelvinMax: Double

    /** The colour temperature's step. */
    val kelvinStep: Double

    /** Whether the camera lights a torch. */
    val torch: Boolean

    /** The focus modes. */
    val focusModes: String

    /** The exposure modes. */
    val exposureModes: String

    /** The white balance modes. */
    val whiteBalanceModes: String

    /** Whether the browser takes points of interest. */
    val points: Boolean
}

/** What [track]'s capabilities let a page set. */
internal fun controlsOf(track: TrackJs): ControlsJs = js("""
    (function () {
        var c = {};
        try { c = (track.getCapabilities && track.getCapabilities()) || {}; } catch (e) {}
        var s = (navigator.mediaDevices.getSupportedConstraints && navigator.mediaDevices.getSupportedConstraints()) || {};
        function r(name, key) { var v = c[name]; return v && typeof v[key] === 'number' ? v[key] : NaN; }
        function m(name) { return Array.isArray(c[name]) ? c[name].join(',') : ''; }
        var torch = c.torch === true || (Array.isArray(c.torch) && c.torch.indexOf(true) >= 0);
        return {
            zoomMin: r('zoom', 'min'), zoomMax: r('zoom', 'max'), zoomStep: r('zoom', 'step'),
            evMin: r('exposureCompensation', 'min'), evMax: r('exposureCompensation', 'max'), evStep: r('exposureCompensation', 'step'),
            isoMin: r('iso', 'min'), isoMax: r('iso', 'max'), isoStep: r('iso', 'step'),
            timeMin: r('exposureTime', 'min'), timeMax: r('exposureTime', 'max'), timeStep: r('exposureTime', 'step'),
            focusMin: r('focusDistance', 'min'), focusMax: r('focusDistance', 'max'), focusStep: r('focusDistance', 'step'),
            kelvinMin: r('colorTemperature', 'min'), kelvinMax: r('colorTemperature', 'max'), kelvinStep: r('colorTemperature', 'step'),
            torch: torch, focusModes: m('focusMode'), exposureModes: m('exposureMode'),
            whiteBalanceModes: m('whiteBalanceMode'), points: !!s.pointsOfInterest
        };
    })()
""")

/** [name]'s number in [track]'s settings now, or NaN where it has none. */
internal fun settingOf(track: TrackJs, name: String): Double = js("""
    (function () { var v = track.getSettings()[name]; return typeof v === 'number' ? v : NaN; })()
""")

/**
 * Asks [track] for the constraint set [json] holds, and resolves with the error's name where the
 * browser refuses it, else empty.
 */
internal fun applyConstraints(track: TrackJs, json: String): Promise<JsString> = js("""
    track.applyConstraints({ advanced: [JSON.parse(json)] }).then(
        function () { return ''; }, function (e) { return (e && e.name) || 'Error'; })
""")

/** A position as the Geolocation API gives it, each field NaN where it doesn't say. */
internal external interface PositionJs : JsAny {
    /** Degrees north. */
    val latitude: Double

    /** Degrees east. */
    val longitude: Double

    /** Metres above sea level. */
    val altitude: Double

    /** How far off it may be, in metres. */
    val accuracy: Double

    /** Metres a second. */
    val speed: Double

    /** Degrees clockwise from true north. */
    val heading: Double

    /** When it was taken, in milliseconds since 1970. */
    val time: Double
}

/**
 * Where the device is, where the page may already ask without a prompt, or null: the library
 * never prompts for a location. A position up to a minute old does.
 */
internal fun grantedPosition(): Promise<PositionJs?> = js("""
    (globalThis.navigator && navigator.geolocation && navigator.permissions && navigator.permissions.query)
        ? navigator.permissions.query({ name: 'geolocation' }).then(function (p) {
            if (p.state !== 'granted') return null;
            return new Promise(function (resolve) {
                navigator.geolocation.getCurrentPosition(function (pos) {
                    var c = pos.coords;
                    function n(v) { return typeof v === 'number' ? v : NaN; }
                    resolve({ latitude: c.latitude, longitude: c.longitude, altitude: n(c.altitude),
                        accuracy: n(c.accuracy), speed: n(c.speed), heading: n(c.heading), time: n(pos.timestamp) });
                }, function () { resolve(null); }, { maximumAge: 60000, timeout: 5000 });
            });
        }, function () { return null; })
        : Promise.resolve(null)
""")

/**
 * Resolves with the time, on the page's clock in milliseconds, at which [video] shows its next
 * frame: from requestVideoFrameCallback where the browser has it, else the next animation frame.
 */
internal fun nextVideoFrame(video: VideoJs): Promise<JsNumber> = js("""
    new Promise(function (resolve) {
        if (video.requestVideoFrameCallback) {
            video.requestVideoFrameCallback(function (now) { resolve(now); });
        } else {
            requestAnimationFrame(function (now) { resolve(now); });
        }
    })
""")

/** How many frames [video] has shown so far, or -1 where the browser doesn't say. */
internal fun presentedFrames(video: VideoJs): Double = js("""
    video.getVideoPlaybackQuality ? video.getVideoPlaybackQuality().totalVideoFrames : -1
""")

/**
 * [video]'s frame as it shows now, unmirrored, drawn at [width] x [height] on a canvas kept for
 * it, as BGRA rows with no padding; or null where it has no frame yet.
 */
internal fun videoPixels(video: VideoJs, width: Int, height: Int): BytesJs? = js("""
    (function () {
        if (!video.videoWidth) return null;
        var canvas = video.analysisCanvas;
        if (!canvas) { canvas = video.analysisCanvas = document.createElement('canvas'); }
        if (canvas.width !== width || canvas.height !== height) { canvas.width = width; canvas.height = height; }
        var context = canvas.getContext('2d', { willReadFrequently: true });
        context.drawImage(video, 0, 0, width, height);
        var data = context.getImageData(0, 0, width, height).data;
        for (var i = 0; i < data.length; i += 4) { var r = data[i]; data[i] = data[i + 2]; data[i + 2] = r; }
        return new Uint8Array(data.buffer, data.byteOffset, data.length);
    })()
""")

/** A microphone's stream being read through Web Audio. */
internal external interface ListeningJs : JsAny

/**
 * Reads [stream]'s sound through Web Audio and hands [heard] each buffer of it: 16-bit
 * interleaved samples as bytes, the rate, the channels, and when its first sample was heard on
 * the page's clock in milliseconds. Nothing is played, but the context still runs on the
 * browser's audio output: Firefox on Linux with no sound server never starts it, and then
 * nothing arrives.
 */
internal fun listen(stream: MediaStreamJs, heard: (BytesJs, Int, Int, Double) -> Unit): ListeningJs = js("""
    (function () {
        var context = new (globalThis.AudioContext || globalThis.webkitAudioContext)();
        var source = context.createMediaStreamSource(stream);
        var channels = Math.min(2, source.channelCount || 1);
        var processor = context.createScriptProcessor(4096, channels, channels);
        var silent = context.createGain();
        silent.gain.value = 0;
        var origin = null;
        var heardSamples = 0;
        processor.onaudioprocess = function (event) {
            var input = event.inputBuffer;
            var count = input.length;
            var samples = new Int16Array(count * channels);
            for (var c = 0; c < channels; c++) {
                var data = input.getChannelData(c);
                for (var i = 0; i < count; i++) {
                    var s = Math.max(-1, Math.min(1, data[i]));
                    samples[i * channels + c] = s < 0 ? s * 32768 : s * 32767;
                }
            }
            // The first buffer is stamped by the page's clock, and each after it by the samples
            // before it, so the sound runs on without gaps as an audio clock does.
            if (origin === null) origin = performance.now() - count / input.sampleRate * 1000;
            var start = origin + heardSamples / input.sampleRate * 1000;
            heardSamples += count;
            heard(new Uint8Array(samples.buffer), input.sampleRate | 0, channels, start);
        };
        source.connect(processor);
        processor.connect(silent);
        silent.connect(context.destination);
        // A browser may hold a page's audio until the page is touched, and then let it run.
        var wake = function () { if (context.state === 'suspended') context.resume(); };
        wake();
        document.addEventListener('pointerdown', wake, true);
        document.addEventListener('keydown', wake, true);
        return { context: context, source: source, processor: processor, stream: stream, wake: wake };
    })()
""")

/** Stops reading what [listen] started, and lets the microphone go. */
internal fun stopListening(listening: ListeningJs): Unit = js("""
    (function () {
        listening.processor.onaudioprocess = null;
        document.removeEventListener('pointerdown', listening.wake, true);
        document.removeEventListener('keydown', listening.wake, true);
        try { listening.source.disconnect(); listening.processor.disconnect(); } catch (e) {}
        listening.stream.getTracks().forEach(function (t) { t.stop(); });
        if (listening.context.close) listening.context.close();
    })()
""")
