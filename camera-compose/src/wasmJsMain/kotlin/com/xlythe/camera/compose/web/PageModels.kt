package com.xlythe.camera.compose.web

import kotlin.js.Promise

/**
 * Where the page says the model file [name] is: a URL, or its bytes as a Uint8Array; or null
 * where it names none. The page names its models with `globalThis['com.xlythe.camera.models']`,
 * the browser's stand-in for the desktop's system property of that name: a folder's URL, or an
 * object that maps each file's name to its URL or its bytes.
 */
internal fun modelSource(name: String): JsAny? = js("""
    (function () {
        var models = globalThis['com.xlythe.camera.models'];
        if (typeof models === 'string') return models + (models.charAt(models.length - 1) === '/' ? '' : '/') + name;
        if (!models || typeof models !== 'object') return null;
        var model = models[name];
        if (typeof model === 'string') return model;
        if (model instanceof ArrayBuffer) return new Uint8Array(model);
        if (ArrayBuffer.isView(model)) return new Uint8Array(model.buffer, model.byteOffset, model.byteLength);
        return null;
    })()
""")

/**
 * The folder the page's model file [name] is in, where the page names it by a URL that ends in
 * its name, as a runtime that fetches its files by name from a folder needs; or null.
 */
internal fun modelFolder(name: String): String? {
    val url = urlOf(modelSource(name)) ?: return null
    return if (url.endsWith("/$name")) url.dropLast(name.length + 1) else null
}

/** [source] where it's a URL, or null where it's bytes or nothing. */
private fun urlOf(source: JsAny?): String? = js("typeof source === 'string' ? source : null")

/** The bytes [source] names: fetched from its URL, or the bytes themselves. */
internal fun bytesOf(source: JsAny): Promise<JsAny> = js("""
    typeof source !== 'string' ? Promise.resolve(source) : fetch(source).then(function (response) {
        if (!response.ok) throw new Error('No model at ' + source + ': ' + response.status);
        return response.arrayBuffer();
    }).then(function (buffer) { return new Uint8Array(buffer); })
""")
