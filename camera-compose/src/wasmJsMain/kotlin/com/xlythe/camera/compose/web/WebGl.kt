package com.xlythe.camera.compose.web

// The session's effects drawn through WebGL 2: one pass draws the camera's frame with the
// background behind the people and the look over both, then each overlay is blended on top, as
// every platform's renderer draws them. Every read between samples is worked out in the shaders
// rather than left to the GPU's filtering, whose weights are coarser on some GPUs, so a pixel is
// what the shared reference ([com.xlythe.camera.compose.LookTable], FrameMatte.at, the overlays'
// placement) says to within the last level.

/** A WebGL 2 canvas and what it draws the session's effects with. */
internal external interface EffectsJs : JsAny

/** A canvas element. */
internal external interface CanvasJs : JsAny

/**
 * A new renderer on a canvas of its own, or null where the browser has no WebGL 2 or can't build
 * its shaders.
 */
internal fun newEffects(): EffectsJs? = js("""
    (function () {
        var canvas = document.createElement('canvas');
        canvas.width = 2;
        canvas.height = 2;
        var gl = canvas.getContext('webgl2', {
            alpha: false, antialias: false, depth: false, stencil: false,
            premultipliedAlpha: false, preserveDrawingBuffer: true,
        });
        if (!gl) return null;
        var head = '#version 300 es\n' +
            'precision highp float;\n' +
            'precision highp int;\n' +
            'precision highp sampler2D;\n' +
            'precision highp sampler3D;\n' +
            // A texture read between its four texels around a point given in texels from the
            // first texel's middle, edges held, as FrameMatte.at and the overlays read one.
            'vec4 between(sampler2D t, vec2 at) {\n' +
            '    ivec2 s = textureSize(t, 0);\n' +
            '    vec2 low = floor(at);\n' +
            '    vec2 f = at - low;\n' +
            '    ivec2 i = ivec2(low);\n' +
            '    ivec2 a = clamp(i, ivec2(0), s - 1);\n' +
            '    ivec2 b = clamp(i + 1, ivec2(0), s - 1);\n' +
            '    vec4 upper = mix(texelFetch(t, ivec2(a.x, a.y), 0), texelFetch(t, ivec2(b.x, a.y), 0), f.x);\n' +
            '    vec4 lower = mix(texelFetch(t, ivec2(a.x, b.y), 0), texelFetch(t, ivec2(b.x, b.y), 0), f.x);\n' +
            '    return upper + (lower - upper) * f.y;\n' +
            '}\n' +
            // A colour through a 33-sample table, red fastest, between its samples as
            // LookTable reads it: along red, then green, then blue.
            'vec3 table(sampler3D t, vec3 colour) {\n' +
            '    vec3 p = clamp(colour, 0.0, 1.0) * 32.0;\n' +
            '    ivec3 i = min(ivec3(p), ivec3(31));\n' +
            '    vec3 f = p - vec3(i);\n' +
            '    vec3 c00 = mix(texelFetch(t, i, 0).rgb, texelFetch(t, i + ivec3(1, 0, 0), 0).rgb, f.r);\n' +
            '    vec3 c10 = mix(texelFetch(t, i + ivec3(0, 1, 0), 0).rgb, texelFetch(t, i + ivec3(1, 1, 0), 0).rgb, f.r);\n' +
            '    vec3 c01 = mix(texelFetch(t, i + ivec3(0, 0, 1), 0).rgb, texelFetch(t, i + ivec3(1, 0, 1), 0).rgb, f.r);\n' +
            '    vec3 c11 = mix(texelFetch(t, i + ivec3(0, 1, 1), 0).rgb, texelFetch(t, i + ivec3(1, 1, 1), 0).rgb, f.r);\n' +
            '    vec3 c0 = c00 + (c10 - c00) * f.g;\n' +
            '    vec3 c1 = c01 + (c11 - c01) * f.g;\n' +
            '    return c0 + (c1 - c0) * f.b;\n' +
            '}\n' +
            'uniform vec2 size;\n' +
            'out vec4 result;\n';
        var vertex = '#version 300 es\n' +
            'void main() {\n' +
            '    vec2 p = vec2(float((gl_VertexID & 1) << 2) - 1.0, float((gl_VertexID & 2) << 1) - 1.0);\n' +
            '    gl_Position = vec4(p, 0.0, 1.0);\n' +
            '}\n';
        // The frame: the camera's, the background behind the people, the look over both, and
        // the inset over that. Rows count down from the top, as the frame's do.
        var frame = head +
            'uniform sampler2D camera;\n' +
            'uniform sampler3D lut;\n' +
            'uniform sampler3D own;\n' +
            'uniform sampler2D picture;\n' +
            'uniform sampler2D matte;\n' +
            'uniform sampler2D inset;\n' +
            'uniform int graded;\n' +
            'uniform int behind;\n' +
            'uniform int matted;\n' +
            'uniform int insetShown;\n' +
            'uniform vec3 colour;\n' +
            'uniform vec3 pictureX;\n' +
            'uniform vec3 pictureY;\n' +
            'uniform vec3 insetX;\n' +
            'uniform vec3 insetY;\n' +
            'uniform vec3 insetTexX;\n' +
            'uniform vec3 insetTexY;\n' +
            'void main() {\n' +
            '    ivec2 pixel = ivec2(int(gl_FragCoord.x), int(size.y - gl_FragCoord.y));\n' +
            '    vec3 centre = vec3(vec2(pixel) + 0.5, 1.0);\n' +
            '    vec3 c = texelFetch(camera, pixel, 0).rgb;\n' +
            '    if (behind != 0 && matted == 1) {\n' +
            '        vec3 under = c;\n' +
            '        if (behind == 1) {\n' +
            '            under = colour;\n' +
            '        } else if (behind == 2) {\n' +
            '            vec2 uv = vec2(dot(pictureX, centre), dot(pictureY, centre));\n' +
            '            under = (uv.x < 0.0 || uv.x >= 1.0 || uv.y < 0.0 || uv.y >= 1.0) ? vec3(0.0)\n' +
            '                : between(picture, uv * vec2(textureSize(picture, 0)) - 0.5).bgr;\n' +
            '        } else if (behind == 3) {\n' +
            '            under = table(own, c);\n' +
            '        }\n' +
            '        float person = clamp(between(matte, centre.xy / size * vec2(textureSize(matte, 0)) - 0.5).r, 0.0, 1.0);\n' +
            '        c = under + (c - under) * person;\n' +
            '    }\n' +
            '    if (graded == 1) c = table(lut, c);\n' +
            '    if (insetShown == 1) {\n' +
            '        vec2 uv = vec2(dot(insetX, centre), dot(insetY, centre));\n' +
            '        if (uv.x >= 0.0 && uv.x < 1.0 && uv.y >= 0.0 && uv.y < 1.0) {\n' +
            '            vec3 st = vec3(uv, 1.0);\n' +
            '            c = between(inset, vec2(dot(insetTexX, st), dot(insetTexY, st)) - 0.5).rgb;\n' +
            '        }\n' +
            '    }\n' +
            '    result = vec4(c, 1.0);\n' +
            '}\n';
        // An overlay, premultiplied BGRA, at its alpha, where its picture covers a pixel's middle.
        var overlay = head +
            'uniform sampler2D image;\n' +
            'uniform vec3 placeX;\n' +
            'uniform vec3 placeY;\n' +
            'uniform float alpha;\n' +
            'void main() {\n' +
            '    vec3 centre = vec3(gl_FragCoord.x, size.y - gl_FragCoord.y, 1.0);\n' +
            '    vec2 uv = vec2(dot(placeX, centre), dot(placeY, centre));\n' +
            '    if (uv.x < 0.0 || uv.x >= 1.0 || uv.y < 0.0 || uv.y >= 1.0) discard;\n' +
            '    result = between(image, uv * vec2(textureSize(image, 0)) - 0.5).bgra * alpha;\n' +
            '}\n';
        function compile(type, source) {
            var s = gl.createShader(type);
            gl.shaderSource(s, source);
            gl.compileShader(s);
            if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s));
            return s;
        }
        function link(fragment, names) {
            var p = gl.createProgram();
            gl.attachShader(p, compile(gl.VERTEX_SHADER, vertex));
            gl.attachShader(p, compile(gl.FRAGMENT_SHADER, fragment));
            gl.linkProgram(p);
            if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(p));
            var at = { program: p };
            names.forEach(function (n) { at[n] = gl.getUniformLocation(p, n); });
            return at;
        }
        function texture(target) {
            var t = gl.createTexture();
            gl.bindTexture(target, t);
            gl.texParameteri(target, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
            gl.texParameteri(target, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
            gl.texParameteri(target, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
            gl.texParameteri(target, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
            if (target === gl.TEXTURE_3D) gl.texParameteri(target, gl.TEXTURE_WRAP_R, gl.CLAMP_TO_EDGE);
            return t;
        }
        try {
            var e = {
                canvas: canvas, gl: gl,
                frame: link(frame, ['size', 'camera', 'lut', 'own', 'picture', 'matte', 'inset', 'graded',
                    'behind', 'matted', 'insetShown', 'colour', 'pictureX', 'pictureY', 'insetX', 'insetY',
                    'insetTexX', 'insetTexY']),
                overlay: link(overlay, ['size', 'image', 'placeX', 'placeY', 'alpha']),
                camera: texture(gl.TEXTURE_2D), lut: texture(gl.TEXTURE_3D), own: texture(gl.TEXTURE_3D),
                picture: texture(gl.TEXTURE_2D), matte: texture(gl.TEXTURE_2D), inset: texture(gl.TEXTURE_2D),
                graded: 0, behind: 0, matted: 0, insetShown: 0, colour: [0, 0, 0],
                pictureX: [0, 0, 0], pictureY: [0, 0, 0], insetX: [0, 0, 0], insetY: [0, 0, 0],
                insetTexX: [0, 0, 0], insetTexY: [0, 0, 0],
                overlays: [],
            };
            // Each sampler unit holds one table or picture, the shaders' own.
            var units = [e.camera, e.lut, e.own, e.picture, e.matte, e.inset];
            var targets = [gl.TEXTURE_2D, gl.TEXTURE_3D, gl.TEXTURE_3D, gl.TEXTURE_2D, gl.TEXTURE_2D, gl.TEXTURE_2D];
            var empty = new Uint8Array(4);
            var emptyTable = new Float32Array(3);
            gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
            for (var u = 0; u < units.length; u++) {
                gl.activeTexture(gl.TEXTURE0 + u);
                gl.bindTexture(targets[u], units[u]);
                if (targets[u] === gl.TEXTURE_3D) {
                    gl.texImage3D(gl.TEXTURE_3D, 0, gl.RGB32F, 1, 1, 1, 0, gl.RGB, gl.FLOAT, emptyTable);
                } else if (u === 4) {
                    gl.texImage2D(gl.TEXTURE_2D, 0, gl.R32F, 1, 1, 0, gl.RED, gl.FLOAT, new Float32Array(1));
                } else {
                    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, empty);
                }
            }
            gl.useProgram(e.frame.program);
            ['camera', 'lut', 'own', 'picture', 'matte', 'inset'].forEach(function (n, i) { gl.uniform1i(e.frame[n], i); });
            gl.useProgram(e.overlay.program);
            gl.uniform1i(e.overlay.image, 6);
            gl.bindVertexArray(gl.createVertexArray());
            return e;
        } catch (error) {
            var lose = gl.getExtension('WEBGL_lose_context');
            if (lose) lose.loseContext();
            return null;
        }
    })()
""")

/** The canvas [effects] draws on, which is the frame's size once it has drawn one. */
internal fun effectsCanvas(effects: EffectsJs): CanvasJs = js("effects.canvas")

/**
 * Sets the look's table ([own] false) or the background's own look's ([own] true), 33 samples a
 * side of red, green and blue as little-endian floats, red fastest; or none for null.
 */
internal fun effectsTable(effects: EffectsJs, own: Boolean, floats: BytesJs?): Unit = js("""
    (function () {
        var gl = effects.gl;
        gl.activeTexture(gl.TEXTURE0 + (own ? 2 : 1));
        if (floats) {
            gl.texImage3D(gl.TEXTURE_3D, 0, gl.RGB32F, 33, 33, 33, 0, gl.RGB, gl.FLOAT,
                new Float32Array(floats.buffer, floats.byteOffset, floats.length / 4));
        }
        if (!own) effects.graded = floats ? 1 : 0;
    })()
""")

/**
 * Sets what goes behind the people: [kind] 0 for nothing, 1 for the colour ([red], [green],
 * [blue] from 0 to 1), 2 for the picture [effectsPicture] sets, 3 for the camera's own through
 * the own table, 4 for the camera's own as it is.
 */
internal fun effectsBehind(effects: EffectsJs, kind: Int, red: Double, green: Double, blue: Double): Unit = js("""
    (function () { effects.behind = kind; effects.colour = [red, green, blue]; })()
""")

/** Sets the background's picture: [width] x [height] opaque BGRA pixels, rows from the top. */
internal fun effectsPicture(effects: EffectsJs, bgra: BytesJs, width: Int, height: Int): Unit = js("""
    (function () {
        var gl = effects.gl;
        gl.activeTexture(gl.TEXTURE3);
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, width, height, 0, gl.RGBA, gl.UNSIGNED_BYTE, bgra);
    })()
""")

/**
 * Sets where the background's picture lands: the map from a frame pixel's middle to a point of
 * the picture, (0, 0) at its top left to (1, 1) at its bottom right.
 */
internal fun effectsPicturePlace(
    effects: EffectsJs, a: Double, b: Double, c: Double, d: Double, tx: Double, ty: Double,
): Unit = js("(function () { effects.pictureX = [a, c, tx]; effects.pictureY = [b, d, ty]; })()")

/**
 * Sets the matte, [width] x [height] little-endian floats over the frame, row by row from the
 * top; or none for null, which leaves the camera's own picture where a background would go.
 */
internal fun effectsMatte(effects: EffectsJs, floats: BytesJs?, width: Int, height: Int): Unit = js("""
    (function () {
        var gl = effects.gl;
        effects.matted = floats ? 1 : 0;
        if (!floats) return;
        gl.activeTexture(gl.TEXTURE4);
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.R32F, width, height, 0, gl.RED, gl.FLOAT,
            new Float32Array(floats.buffer, floats.byteOffset, floats.length / 4));
    })()
""")

/** Sets the inset's camera: [source], the video showing it, or none for null. */
internal fun effectsInset(effects: EffectsJs, source: VideoJs?): Unit = js("effects.insetSource = source")

/**
 * Sets where the inset lands: the map (a, b, c, d, tx, ty) from a frame pixel's middle to a point
 * of the inset's bounds, (0, 0) at their top left to (1, 1) at their bottom right, and the map
 * (ta, tb, tc, td, ttx, tty) from that point to the second camera's frame, in its pixels.
 */
internal fun effectsPlaceInset(
    effects: EffectsJs, a: Double, b: Double, c: Double, d: Double, tx: Double, ty: Double,
    ta: Double, tb: Double, tc: Double, td: Double, ttx: Double, tty: Double,
): Unit = js("""
    (function () {
        effects.insetX = [a, c, tx];
        effects.insetY = [b, d, ty];
        effects.insetTexX = [ta, tc, ttx];
        effects.insetTexY = [tb, td, tty];
    })()
""")

/** Drops the overlays, and the textures they held. */
internal fun effectsClearOverlays(effects: EffectsJs): Unit = js("""
    (function () {
        effects.overlays.forEach(function (o) { effects.gl.deleteTexture(o.texture); });
        effects.overlays = [];
    })()
""")

/**
 * Adds an overlay on top of the others: [width] x [height] premultiplied BGRA pixels, rows from
 * the top, drawn at [alpha].
 */
internal fun effectsAddOverlay(effects: EffectsJs, bgra: BytesJs, width: Int, height: Int, alpha: Double): Unit = js("""
    (function () {
        var gl = effects.gl;
        var t = gl.createTexture();
        gl.activeTexture(gl.TEXTURE6);
        gl.bindTexture(gl.TEXTURE_2D, t);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, width, height, 0, gl.RGBA, gl.UNSIGNED_BYTE, bgra);
        effects.overlays.push({ texture: t, alpha: alpha, placeX: [0, 0, 0], placeY: [0, 0, 0] });
    })()
""")

/** Sets where the [index]th overlay lands: the map from a frame pixel's middle to its picture. */
internal fun effectsPlaceOverlay(
    effects: EffectsJs, index: Int, a: Double, b: Double, c: Double, d: Double, tx: Double, ty: Double,
): Unit = js("""
    (function () {
        var o = effects.overlays[index];
        o.placeX = [a, c, tx];
        o.placeY = [b, d, ty];
    })()
""")

/**
 * Draws [source]'s frame, a video or a canvas [width] x [height], with the effects as they're
 * set, onto the canvas, which takes the frame's size.
 */
internal fun effectsDraw(effects: EffectsJs, source: JsAny, width: Int, height: Int): Unit = js("""
    (function () {
        var gl = effects.gl;
        var canvas = effects.canvas;
        if (canvas.width !== width || canvas.height !== height) { canvas.width = width; canvas.height = height; }
        gl.viewport(0, 0, width, height);
        gl.activeTexture(gl.TEXTURE0);
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, gl.RGBA, gl.UNSIGNED_BYTE, source);
        var shown = 0;
        var inset = effects.insetSource;
        if (inset && inset.videoWidth > 0 && inset.readyState >= 2) {
            gl.activeTexture(gl.TEXTURE5);
            gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, gl.RGBA, gl.UNSIGNED_BYTE, inset);
            shown = 1;
        }
        var f = effects.frame;
        gl.disable(gl.BLEND);
        gl.useProgram(f.program);
        gl.uniform2f(f.size, width, height);
        gl.uniform1i(f.graded, effects.graded);
        gl.uniform1i(f.behind, effects.behind);
        gl.uniform1i(f.matted, effects.matted);
        gl.uniform1i(f.insetShown, shown);
        gl.uniform3fv(f.colour, effects.colour);
        gl.uniform3fv(f.pictureX, effects.pictureX);
        gl.uniform3fv(f.pictureY, effects.pictureY);
        gl.uniform3fv(f.insetX, effects.insetX);
        gl.uniform3fv(f.insetY, effects.insetY);
        gl.uniform3fv(f.insetTexX, effects.insetTexX);
        gl.uniform3fv(f.insetTexY, effects.insetTexY);
        gl.drawArrays(gl.TRIANGLES, 0, 3);
        if (effects.overlays.length) {
            var o = effects.overlay;
            gl.enable(gl.BLEND);
            gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
            gl.useProgram(o.program);
            gl.uniform2f(o.size, width, height);
            gl.activeTexture(gl.TEXTURE6);
            effects.overlays.forEach(function (each) {
                gl.bindTexture(gl.TEXTURE_2D, each.texture);
                gl.uniform3fv(o.placeX, each.placeX);
                gl.uniform3fv(o.placeY, each.placeY);
                gl.uniform1f(o.alpha, each.alpha);
                gl.drawArrays(gl.TRIANGLES, 0, 3);
            });
            gl.disable(gl.BLEND);
        }
    })()
""")

/** [width] x [height] pixels of the canvas as last drawn, as RGBA rows from the top. */
internal fun effectsPixels(effects: EffectsJs, width: Int, height: Int): BytesJs = js("""
    (function () {
        var gl = effects.gl;
        var out = new Uint8Array(width * height * 4);
        gl.readPixels(0, 0, width, height, gl.RGBA, gl.UNSIGNED_BYTE, out);
        var row = width * 4;
        var flipped = new Uint8Array(out.length);
        for (var y = 0; y < height; y++) flipped.set(out.subarray((height - 1 - y) * row, (height - y) * row), y * row);
        return flipped;
    })()
""")

/** Lets [effects]' GPU memory go, for good. */
internal fun releaseEffects(effects: EffectsJs): Unit = js("""
    (function () {
        var lose = effects.gl.getExtension('WEBGL_lose_context');
        if (lose) lose.loseContext();
        if (effects.canvas.parentNode) effects.canvas.parentNode.removeChild(effects.canvas);
    })()
""")

/** Whether this browser draws with WebGL 2, worked out once a page on a throwaway canvas. */
internal fun browserHasWebGl2(): Boolean = js("""
    (function () {
        if (globalThis.cameraWebGl2 === undefined) {
            var gl = document.createElement('canvas').getContext('webgl2');
            globalThis.cameraWebGl2 = !!gl;
            if (gl) {
                var lose = gl.getExtension('WEBGL_lose_context');
                if (lose) lose.loseContext();
            }
        }
        return globalThis.cameraWebGl2;
    })()
""")

/**
 * Whether this browser can stream two cameras at once: a computer's can, each camera its own
 * device, while a phone's or tablet's browser gives a page one camera at a time, and opening a
 * second ends the first.
 */
internal fun runsTwoCameras(): Boolean = js("""
    (function () {
        var data = navigator.userAgentData;
        if (data && typeof data.mobile === 'boolean') return !data.mobile;
        var agent = navigator.userAgent || '';
        if (/Android|iPhone|iPad|iPod|Mobile/.test(agent)) return false;
        // An iPad's Safari names itself a Mac, but a Mac has no touch screen.
        return !(/Macintosh/.test(agent) && navigator.maxTouchPoints > 1);
    })()
""")

/**
 * Places [element], whose pixels are buffer pixels, by the CSS matrix (a, b, c, d, tx, ty) in CSS
 * pixels, or hides it where [shown] is false, as [placeVideo] places the video.
 */
internal fun placeElement(
    element: JsAny, width: Int, height: Int,
    a: Double, b: Double, c: Double, d: Double, tx: Double, ty: Double, shown: Boolean,
): Unit = js("""
    (function () {
        var s = element.style;
        s.position = 'absolute';
        s.left = '0';
        s.top = '0';
        s.transformOrigin = '0 0';
        s.pointerEvents = 'none';
        s.width = width + 'px';
        s.height = height + 'px';
        s.transform = 'matrix(' + a + ',' + b + ',' + c + ',' + d + ',' + tx + ',' + ty + ')';
        s.visibility = shown ? 'visible' : 'hidden';
    })()
""")

/** Puts [child] last in [parent], over what's there. */
internal fun appendElement(parent: JsAny, child: JsAny): Unit = js("parent.appendChild(child)")
