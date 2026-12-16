// The app's start page: asks for the media keys, finds the Aurora server and
// shows its page in a frame that fills the screen. The server is looked for
// where it was found last, then at the address built into the app, then at
// every address of the television's own network on the same port, so a server
// whose computer got a new address is found again without a new app. The page stays
// here, under the frame, because only it has the television's functions: the
// server's page asks it to close the app when Back is pressed at the top.
// Kept out of index.html because the television refuses inline scripts in an
// app.
(function () {
    'use strict';

    var CHECK_TIMEOUT_MILLIS = 8000;
    var SEARCH_TIMEOUT_MILLIS = 1500;
    var SEARCH_AT_ONCE = 24;
    var DEFAULT_PORT = '8642';
    var FOUND_KEY = 'aurora.server';
    var TIZEN_BACK = 10009;

    var builtIn = String(window.AURORA_SERVER || '').replace(/\/+$/, '');
    var server = '';
    var serverOrigin = '';
    var frame = null;
    var message = document.getElementById('message');
    var retry = document.getElementById('retry');
    var addressLine = document.getElementById('address');

    // The media keys come to an app only once it asks for them; the arrows,
    // OK and Back always do. Asked here, they stay asked for the server's page.
    try {
        ['MediaPlay', 'MediaPause', 'MediaPlayPause', 'MediaStop', 'MediaRewind', 'MediaFastForward']
            .forEach(function (name) { tizen.tvinputdevice.registerKey(name); });
    } catch (ignored) { /* not on a television: nothing to ask for */ }

    function exit() {
        try { tizen.application.getCurrentApplication().exit(); } catch (ignored) { window.close(); }
    }

    function failed() {
        message.textContent = 'The Aurora server cannot be found on this network. '
            + 'Is the computer running it switched on?';
        addressLine.textContent = builtIn ? 'Also tried ' + builtIn : '';
        retry.hidden = false;
        retry.focus();
    }

    function remembered() {
        try { return localStorage.getItem(FOUND_KEY) || ''; } catch (ignored) { return ''; }
    }

    /**
     * Asks an address whether Aurora answers there: its status, which only an
     * Aurora server gives in this shape, and which counts as nobody using it.
     */
    function probe(address, timeout, answer) {
        var done = false;
        function finish(found) {
            if (done) { return; }
            done = true;
            clearTimeout(timer);
            answer(found);
        }
        var timer = setTimeout(function () { finish(false); try { request.abort(); } catch (ignored) { } }, timeout);
        var request = new XMLHttpRequest();
        try {
            request.open('GET', address + '/api/status');
        } catch (e) {
            finish(false);
            return;
        }
        request.onload = function () {
            var status = null;
            try { status = request.status === 200 ? JSON.parse(request.responseText) : null; } catch (ignored) { }
            finish(!!status && Object.prototype.toString.call(status.jobs) === '[object Array]'
                && typeof status.ffmpeg === 'object');
        };
        request.onerror = function () { finish(false); };
        request.send();
    }

    /** Tries each address in turn and answers with the first where Aurora is, or ''. */
    function tryEach(addresses, answer) {
        if (!addresses.length) { answer(''); return; }
        probe(addresses[0], CHECK_TIMEOUT_MILLIS, function (found) {
            if (found) { answer(addresses[0]); } else { tryEach(addresses.slice(1), answer); }
        });
    }

    function portOf(address) {
        var match = /^https?:\/\/[^\/:]+:(\d+)/.exec(address);
        return match ? match[1] : DEFAULT_PORT;
    }

    /** The first three parts of an IPv4 address, as in "192.168.0", or ''. */
    function networkOf(ip) {
        var match = /^(\d{1,3}\.\d{1,3}\.\d{1,3})\.\d{1,3}$/.exec(String(ip || '').trim());
        return match ? match[1] : '';
    }

    /** The television's own address, as far as it will tell. */
    function ownAddresses() {
        var found = [];
        try { found.push(webapis.network.getIp()); } catch (ignored) { }
        return found;
    }

    /** The networks to search: the television's own, then the built-in address's. */
    function networksToSearch() {
        var networks = [];
        var hosts = ownAddresses();
        [builtIn, remembered()].forEach(function (address) {
            var match = /^https?:\/\/([^\/:]+)/.exec(address);
            if (match) { hosts.push(match[1]); }
        });
        hosts.forEach(function (host) {
            var network = networkOf(host);
            if (network && networks.indexOf(network) < 0) { networks.push(network); }
        });
        return networks;
    }

    /** Asks every address of the networks at once, a few at a time; answers with the first found, or ''. */
    function search(networks, port, answer) {
        var addresses = [];
        networks.forEach(function (network) {
            for (var last = 1; last <= 254; last++) { addresses.push('http://' + network + '.' + last + ':' + port); }
        });
        var next = 0;
        var running = 0;
        var done = false;
        function more() {
            if (done) { return; }
            if (next >= addresses.length && running === 0) { done = true; answer(''); return; }
            while (running < SEARCH_AT_ONCE && next < addresses.length) {
                var address = addresses[next++];
                running++;
                probe(address, SEARCH_TIMEOUT_MILLIS, finished(address));
            }
        }
        function finished(address) {
            return function (found) {
                running--;
                if (done) { return; }
                if (found) { done = true; answer(address); return; }
                more();
            };
        }
        more();
    }

    function connect() {
        retry.hidden = true;
        message.textContent = 'Connecting to Aurora…';
        var known = [];
        [remembered(), builtIn].forEach(function (address) {
            if (address && known.indexOf(address) < 0) { known.push(address); }
        });
        addressLine.textContent = known.join(', ');
        tryEach(known, function (found) {
            if (found) { show(found); return; }
            var networks = networksToSearch();
            if (!networks.length) { failed(); return; }
            message.textContent = 'Looking for Aurora on the network…';
            addressLine.textContent = networks.map(function (network) { return network + '.*'; }).join(', ');
            search(networks, portOf(builtIn || known[0] || ''), function (address) {
                if (address) { show(address); } else { failed(); }
            });
        });
    }

    function show(address) {
        server = address;
        serverOrigin = new URL(server).origin;
        try { localStorage.setItem(FOUND_KEY, server); } catch (ignored) { }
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
