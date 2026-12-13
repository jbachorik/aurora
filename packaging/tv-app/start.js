// The app's start page: asks for the media keys, checks the Aurora server is
// there and opens its page. Kept out of index.html because the television
// refuses inline scripts in an app.
(function () {
    'use strict';

    var CHECK_TIMEOUT_MILLIS = 8000;
    var TIZEN_BACK = 10009;

    var server = String(window.AURORA_SERVER || '').replace(/\/+$/, '');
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
                location.replace(server + '/');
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

    retry.addEventListener('click', connect);
    document.addEventListener('keydown', function (event) {
        if (event.keyCode === TIZEN_BACK) { exit(); }
    });
    connect();
})();
