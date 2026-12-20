// Each browser Karma starts runs with a fake camera and microphone, which it grants without
// asking, so the web provider's tests open a camera, take pictures and record with no device and
// no one to answer the prompt. The browsers' own names stay Karma's, swapped for these.
config.set({
    customLaunchers: {
        ChromeFakeMedia: {
            base: 'ChromeHeadless',
            flags: [
                // Two cameras, so that switching between them is tested too.
                '--use-fake-device-for-media-stream=device-count=2',
                '--use-fake-ui-for-media-stream',
                '--autoplay-policy=no-user-gesture-required',
                // WebGL on the CPU where the machine has no GPU Chrome will use, as a headless
                // runner hasn't, for the session's effects.
                '--enable-unsafe-swiftshader',
                // A Linux runner's AppArmor refuses the sandbox's user namespaces.
                '--no-sandbox',
            ],
        },
        FirefoxFakeMedia: {
            // Headless Firefox on Linux finds no GL driver for WebGL, which the session's effects
            // draw with; given a display, as CI's Xvfb is, it draws through Mesa's on the CPU.
            base: process.platform === 'linux' && process.env.DISPLAY ? 'Firefox' : 'FirefoxHeadless',
            prefs: {
                'media.navigator.streams.fake': true,
                'media.navigator.permission.disabled': true,
                'media.autoplay.default': 0,
                // Web Audio too, which newer Firefox holds until the page is touched.
                'media.autoplay.block-webaudio': false,
            },
        },
    },
});
config.browsers = config.browsers.map(function (name) {
    return { ChromeHeadless: 'ChromeFakeMedia', FirefoxHeadless: 'FirefoxFakeMedia' }[name] || name;
});
// A camera takes a moment to start in a browser on a loaded machine, and a recording test runs
// for seconds, past Mocha's usual 2.
config.set({ browserNoActivityTimeout: 120000, browserDisconnectTimeout: 60000, captureTimeout: 120000 });
config.client = config.client || {};
config.client.mocha = Object.assign({}, config.client.mocha, { timeout: 120000 });
