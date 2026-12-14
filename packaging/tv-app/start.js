// The app's start page: asks for the media keys, checks the Aurora server is
// there and shows its page in a frame that fills the screen. The page stays
// here, under the frame, because only it has the television's functions: the
// server's page asks it to close the app when Back is pressed at the top.
// Kept out of index.html because the television refuses inline scripts in an
// app.
(function () {
    'use strict';

    var CHECK_TIMEOUT_MILLIS = 8000;
    var TIZEN_BACK = 10009;

    var server = String(window.AURORA_SERVER || '').replace(/\/+$/, '');
    var serverOrigin = '';
    try { serverOrigin = new URL(server).origin; } catch (ignored) { /* no address: connect says so */ }
    var frame = null;
    var message = document.getElementById('message');
    var retry = document.getElementById('retry');
    document.getElementById('address').textContent = server;

    // The media keys come to an app only once it asks for them; the arrows,
    // OK and Back always do. Asked here, they stay asked for the server's page.
    try {
        ['MediaPlay', 'MediaPause', 'MediaPlayPause', 'MediaStop', 'MediaRewind', 'MediaFastForward']
            .forEach(function (name) { tizen.tvinputdevice.registerKey(name); });
    } catch (ignored) { /* not on a television: nothing to ask for */ }

    function exit() {
        try { tizen.application.getCurrentApplication().exit(); } catch (ignored) { window.close(); }
    }

    function failed(why) {
        message.textContent = 'The Aurora server cannot be reached (' + why + '). '
            + 'Is the computer running it switched on?';
        retry.hidden = false;
        retry.focus();
    }

    function connect() {
        retry.hidden = true;
        message.textContent = 'Connecting to Aurora…';
        if (!server) { failed('no address was built into this app'); return; }
        var done = false;
        var timer = setTimeout(function () { done = true; failed('no answer'); }, CHECK_TIMEOUT_MILLIS);
        var request = new XMLHttpRequest();
        request.open('GET', server + '/api/ls?path=');
        request.onload = function () {
            if (done) { return; }
            clearTimeout(timer);
            if (request.status === 200) {
                show();
            } else {
                failed('it answered ' + request.status);
            }
        };
        request.onerror = function () {
            if (done) { return; }
            done = true;
            clearTimeout(timer);
            failed('no connection');
        };
        request.send();
    }

    function show() {
        frame = document.createElement('iframe');
        frame.id = 'aurora';
        frame.setAttribute('allow', 'autoplay; fullscreen');
        frame.src = server + '/tv/';
        frame.addEventListener('load', function () { frame.focus(); });
        document.body.appendChild(frame);
        document.body.classList.add('showing');
        frame.focus();
    }

    // The television's screen saver, off while the page shows a slideshow:
    // nobody presses a key, and the pictures are what is being watched.
    // Told again every minute while it should stay off, in case the television
    // forgets; what it answers goes back to the page, which reports it.
    var awakeTimer = null;
    function screenSaver(on) {
        clearInterval(awakeTimer);
        awakeTimer = null;
        setScreenSaver(on);
        if (!on) { awakeTimer = setInterval(function () { setScreenSaver(false); }, 60000); }
    }

    function setScreenSaver(on) {
        try {
            var common = window.webapis && webapis.appcommon;
            if (!common) { tell({ aurora: 'screensaver-result', on: on, error: 'no webapis.appcommon' }); return; }
            var states = common.AppCommonScreenSaverState;
            common.setScreenSaver(on ? states.SCREEN_SAVER_ON : states.SCREEN_SAVER_OFF,
                function () { tell({ aurora: 'screensaver-result', on: on, ok: true }); },
                function (error) { tell({ aurora: 'screensaver-result', on: on, error: String(error && (error.name + ' ' + error.message)) }); });
        } catch (e) {
            tell({ aurora: 'screensaver-result', on: on, error: String(e) });
        }
    }

    function tell(message) {
        try { if (frame && frame.contentWindow) { frame.contentWindow.postMessage(message, serverOrigin); } } catch (ignored) { }
    }

    document.addEventListener('visibilitychange', function () {
        tell({ aurora: 'visibility', hidden: document.hidden });
    });

    // Only the server's own page may close the app or keep the screen awake.
    window.addEventListener('message', function (event) {
        if (event.origin !== serverOrigin || !event.data) { return; }
        if (event.data.aurora === 'exit') { screenSaver(true); exit(); }
        if (event.data.aurora === 'screensaver') { screenSaver(event.data.on !== false); }
    });

    retry.addEventListener('click', connect);
    document.addEventListener('keydown', function (event) {
        if (frame) {
            // A key that reached this page while the server's is shown: give
            // the server's page the keys back.
            frame.focus();
            return;
        }
        if (event.keyCode === TIZEN_BACK) { exit(); }
    });
    connect();
})();
