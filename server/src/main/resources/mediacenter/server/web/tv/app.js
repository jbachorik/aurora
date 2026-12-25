/*
 * The television page.
 *
 * One folder at a time, exactly as it is on disk; everything is driven by the
 * four arrows, OK and Back, because that is all a television remote has.
 * No framework and no build step: this file is served as it is.
 */
(function () {
    'use strict';

    // Key codes rather than names: a television's remote reports numbers, and
    // the ones below are Tizen's.
    var KEY = {
        LEFT: 37, UP: 38, RIGHT: 39, DOWN: 40, ENTER: 13, SPACE: 32,
        BACKSPACE: 8, ESCAPE: 27, PAGE_UP: 33, PAGE_DOWN: 34,
        TIZEN_BACK: 10009, PLAY: 415, PAUSE: 19, PLAY_PAUSE: 10252, STOP: 413,
        REWIND: 412, FAST_FORWARD: 417, CHANNEL_UP: 427, CHANNEL_DOWN: 428
    };

    var RESUME_WORTH_ASKING_SECONDS = 30;
    var PROGRESS_INTERVAL_SECONDS = 10;
    // Where an episode was left decides how it goes on: left in its first third it
    // starts over, in its last third the next one plays, in between it goes on there.
    var RESTART_BEFORE_FRACTION = 1 / 3;
    var NEXT_AFTER_FRACTION = 2 / 3;
    var SEEK_BACK_SECONDS = 10;
    var SEEK_FORWARD_SECONDS = 30;

    var el = {};
    ['title', 'crumbs', 'gear', 'list', 'poster-image', 'detail-name', 'detail-meta', 'detail-overview', 'poster-text', 'status', 'dialog',
        'dialog-title', 'dialog-options', 'player', 'video', 'overlay', 'overlay-title', 'up-next',
        'bar-fill', 'overlay-time', 'controls', 'toast', 'search', 'search-title', 'search-hint', 'search-input', 'photos', 'photo-a', 'photo-b', 'photo-caption', 'photo-music-wait',
        'photo-keys', 'photo-about', 'photo-what', 'photo-where', 'photo-when',
        'now-playing', 'now-art', 'now-title', 'now-where', 'now-time',
        'music-view', 'mv-art', 'mv-title', 'mv-where', 'mv-time', 'mv-bar-fill', 'mv-lyrics',
        'mv-drift-title', 'mv-drift-where', 'mv-keys-step', 'mv-fx', 'now-keys-step'].forEach(function (id) {
        el[id] = document.getElementById(id);
    });

    var state = {
        path: '',
        readingDetails: false, // the keys scroll a photograph's details beside the list
        folder: null,          // the last listing received
        focus: 0,
        remembered: {},        // folder path -> the name that had the focus there
        sectionsOpen: {},      // section -> opened or folded, as last chosen
        retry: null,           // timer for a listing that is still loading
        playing: null,         // the entry in the player
        queue: [],             // what plays after it: the rest of a series' folder, or "Play all"
        played: [],            // what played before it, for Previous: the earlier episodes, nearest last
        lastEntry: null,       // the video the player last let go of, until the next one starts
        controlFocus: 2,       // which of the paused player's controls has the focus
        audioLanguage: null,   // the audio track chosen last, by language, for the episodes after
        subtitleChoice: null,  // the subtitles chosen last, by name, or 'off'
        carryFrom: null,       // the season's folder whose next season follows once the queue is done
        lastReported: 0,
        dialog: null,          // { options: [...], focus: n }
        waiting: null,         // { path, timer }: a conversion being waited for
        viewing: null          // photographs full screen: see openPhotos
    };

    var CONVERTING = { queued: true, converting: true, verifying: true, filing: true };

    // Whether this browser plays an HLS stream by itself, as a television's
    // does; one that cannot waits for the finished file instead.
    var playsHls = !!document.createElement('video').canPlayType('application/vnd.apple.mpegurl');



    // -- helpers -----------------------------------------------------------------

    function clock(seconds) {
        if (seconds == null || !isFinite(seconds)) { return ''; }
        var total = Math.floor(seconds);
        var h = Math.floor(total / 3600), m = Math.floor(total % 3600 / 60), s = total % 60;
        var mm = (h > 0 && m < 10 ? '0' : '') + m, ss = (s < 10 ? '0' : '') + s;
        return (h > 0 ? h + ':' : '') + mm + ':' + ss;
    }

    function megabytes(bytes) {
        if (bytes >= 1073741824) { return (bytes / 1073741824).toFixed(1) + ' GB'; }
        return Math.round(bytes / 1048576) + ' MB';
    }

    var toastTimer = null;
    function toast(text) {
        el.toast.textContent = text;
        el.toast.hidden = false;
        clearTimeout(toastTimer);
        toastTimer = setTimeout(function () { el.toast.hidden = true; }, 3500);
    }

    function status(text, isError) {
        el.status.hidden = !text;
        el.status.textContent = text || '';
        el.status.className = isError ? 'error' : '';
    }

    // -- full screen ---------------------------------------------------------------

    // A television's browser hands the remote's keys, Back above all, to the
    // page only while the page is full screen; and a page may ask for full
    // screen only in answer to a key or a click. So the first key does it.
    // A computer's browser is left as it is.
    var ON_TELEVISION = /SMART-TV|Tizen|Web0S|webOS|HbbTV|BRAVIA|NetCast/i.test(navigator.userAgent);

    // Shown inside the Aurora television app: it is full screen already and
    // has the keys, and only the app itself can close (see leaveApp).
    var IN_APP = window.parent !== window;

    /** A line for the server's log, from the television only, where nothing else shows what happens. */
    function tvLog(text) {
        if (!IN_APP) { return; }
        try { fetch('/api/tv-log', { method: 'POST', body: String(text).slice(0, 400) }).catch(function () { }); } catch (ignored) { }
    }

    // What the app around the page reports: Samsung's answers, and being sent to the background.
    window.addEventListener('message', function (event) {
        var data = event.data;
        if (!IN_APP || event.source !== window.parent || !data) { return; }
        if (data.aurora === 'screensaver-result') {
            tvLog('screen saver ' + (data.on ? 'on' : 'off') + ': ' + (data.ok ? 'done' : 'refused, ' + data.error));
        } else if (data.aurora === 'visibility') {
            tvLog('the app was ' + (data.hidden ? 'sent to the background' : 'brought back'));
            if (!data.hidden) { checkVersion(true); }
        }
    });
    document.addEventListener('visibilitychange', function () {
        tvLog('the page is ' + (document.hidden ? 'hidden' : 'shown'));
        // Switched off, or sent away: where the video got to is kept now.
        if (document.hidden && state.playing) { report(whereItIs(), true); }
        if (!document.hidden) { checkVersion(true); }
    });

    // -- a new version of the page -----------------------------------------------------
    //
    // A television keeps the app, and this page in it, from one evening to the
    // next, so a deploy would never reach it. The server says which version
    // of the pages it serves; when that changes, the page loads itself again
    // at the first moment nobody would notice: never during a film, a
    // slideshow or music, nor with a question open, and while someone is
    // browsing only once the remote has rested a minute — or at once, when
    // the app has just come back and nobody has pressed anything yet.

    var VERSION_CHECK_MILLIS = 5 * 60 * 1000;
    var RELOAD_TRY_MILLIS = 15 * 1000;
    var KEYS_REST_MILLIS = 60 * 1000;
    var pagesVersion = null;
    var reloadPending = false;
    var lastKeyAt = 0;

    function checkVersion(justBack) {
        fetch('/api/pages-version', { cache: 'no-store' })
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                if (!answer || !answer.version || answer.version === 'unknown') { return; }
                if (pagesVersion === null) { pagesVersion = answer.version; return; }
                if (answer.version !== pagesVersion) {
                    reloadPending = true;
                    reloadWhenUnnoticed(justBack);
                }
            })
            .catch(function () { /* the server is away, perhaps being replaced: asked again later */ });
    }

    function busy() {
        return !!(state.playing || state.dialog || state.viewing || state.musicView || state.searching
            || state.waiting || musicPlaying());
    }

    function reloadWhenUnnoticed(justBack) {
        if (!reloadPending || busy()) { return; }
        if (!justBack && Date.now() - lastKeyAt < KEYS_REST_MILLIS) { return; }
        tvLog('a new version of the page: loading it');
        location.reload();
    }

    document.addEventListener('keydown', function () { lastKeyAt = Date.now(); }, true);
    setInterval(function () { checkVersion(false); }, VERSION_CHECK_MILLIS);
    setInterval(function () { reloadWhenUnnoticed(false); }, RELOAD_TRY_MILLIS);
    checkVersion(false);

    function fullScreen() {
        if (!ON_TELEVISION || IN_APP || isFullScreen()) { return; }
        var root = document.documentElement;
        var request = root.requestFullscreen || root.webkitRequestFullscreen || root.webkitRequestFullScreen;
        if (!request) { return; }
        try {
            var asked = request.call(root);
            if (asked && asked.catch) { asked.catch(function () { /* refused: the keys still move */ }); }
        } catch (ignored) { /* refused */ }
    }

    function isFullScreen() {
        return !!(document.fullscreenElement || document.webkitFullscreenElement);
    }

    // The television's browser spends the first Back on leaving full screen,
    // and the page never sees that key. Leaving full screen is what Back does
    // there, so it is taken for Back; the next key goes full screen again.
    // Where the browser lets a full-screen page keep its keys (the Keyboard
    // Lock API), it is asked to, and Back then never leaves full screen.
    function fullScreenChanged() {
        if (!ON_TELEVISION || IN_APP) { return; }
        if (isFullScreen()) {
            try {
                if (navigator.keyboard && navigator.keyboard.lock) {
                    navigator.keyboard.lock().catch(function () { /* not allowed: the change below covers it */ });
                }
            } catch (ignored) { /* no Keyboard Lock */ }
            return;
        }
        if (state.dialog) {
            if (state.waiting) { stopWaiting(); } else { cancelDialog(); }
        } else if (state.playing) {
            stop(false);
        } else if (state.folder && state.folder.parent !== null && state.folder.parent !== undefined) {
            up();
        } else {
            // At the top there is nothing left for Back to close: it leaves
            // full screen and stays out, so the browser itself can be reached.
            return;
        }
        // The Back that left full screen still counts as a key press the page
        // answers, which is all that asking again needs: the television goes
        // straight back to full screen. Elsewhere the next key does it.
        fullScreen();
    }
    document.addEventListener('fullscreenchange', fullScreenChanged);
    document.addEventListener('webkitfullscreenchange', fullScreenChanged);

    // -- Back through the browser's history ----------------------------------------

    // Where the browser keeps Back for itself, it goes back in its history. A
    // folder is a history entry of its own; the player and a dialog get one
    // too while they are open, so that Back closes them rather than leaving.
    var layer = { open: false, skipPop: false };

    function openLayer() {
        if (layer.open) { return; }
        layer.open = true;
        try { history.pushState({ auroraLayer: true }, '', location.href); } catch (ignored) { layer.open = false; }
    }

    /** Gives the entry back once neither the player nor a dialog is open; later, as one may follow another. */
    function releaseLayer() {
        setTimeout(function () {
            if (!layer.open || state.playing || state.dialog || state.viewing || state.musicView) { return; }
            layer.open = false;
            if (history.state && history.state.auroraLayer) {
                layer.skipPop = true;
                history.back();
            }
        }, 0);
    }

    window.addEventListener('popstate', function () {
        if (layer.skipPop) { layer.skipPop = false; return; }
        if (!layer.open) { return; }
        // The browser's Back took the entry away: close what was open.
        layer.open = false;
        if (state.dialog) {
            if (state.waiting) { stopWaiting(); } else { cancelDialog(); }
        } else if (state.playing) {
            stop(false);
        } else if (state.viewing) {
            closePhotos();
        } else if (state.musicView) {
            closeMusicView();
        }
        if (state.playing || state.dialog || state.viewing || state.musicView) { openLayer(); }
    });

    // -- loading a folder ----------------------------------------------------------

    function pathFromHash() {
        return decodeURIComponent(location.hash.replace(/^#/, ''));
    }

    function go(path) {
        if (pathFromHash() === path) { load(path, false); } else { location.hash = encodeURIComponent(path); }
    }

    function load(path, quiet) {
        clearTimeout(state.retry);
        if (!quiet) {
            state.path = path;
            if (!state.folder || state.folder.path !== path) {
                el.list.innerHTML = '';
                status('Loading…');
            }
        }
        fetch('/api/ls?path=' + encodeURIComponent(path))
            .then(function (response) { return response.json(); })
            .then(function (folder) { return path === '' && !folder.loading ? withContinuing(folder) : folder; })
            .then(function (folder) {
                if (state.path !== path) { return; }
                if (folder.loading) {
                    // The share is slow. The server keeps reading; ask again.
                    // Meanwhile the top level still offers the settings.
                    if (path === '' && !state.folder) {
                        show({ path: '', name: '', parent: null, entries: [] }, false);
                    }
                    status('Loading… the library is slow to answer');
                    state.retry = setTimeout(function () { load(path, true); }, 1500);
                    return;
                }
                show(folder, quiet);
                var checking = folder.entries.some(function (entry) {
                    return entry.type === 'video'
                        && (entry.tvReady === null || (entry.conversion && CONVERTING[entry.conversion.state]));
                });
                // The series to continue wait for their folders to be read too.
                // So does today's pick while it is being chosen.
                if (checking || folder.continuesPending || (folder.picks && folder.pending)) { state.retry = setTimeout(function () { load(path, true); }, 2000); }
            })
            .catch(function () {
                if (state.path !== path) { return; }
                status('The server is not answering', true);
                state.retry = setTimeout(function () { load(path, true); }, 3000);
            });
    }

    /**
     * The top of the library, starting with Continue watching: the series to go
     * on with and the films stopped part-way, shown as a root of series shows
     * its own, and asked for again the same way while folders are being read.
     */
    function withContinuing(folder) {
        return fetch('/api/continue')
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                folder.continues = answer.entries || [];
                folder.continuesPending = !!answer.pending;
                return folder;
            })
            .catch(function () { return folder; });
    }

    function show(folder, keepFocus) {
        var focusedName = keepFocus && state.folder && state.folder.entries[state.focus]
            ? state.folder.entries[state.focus].name
            : state.remembered[folder.path];
        // Every row, collapsed sections' too, as it was before they were folded away.
        if (folder.allEntries) { folder.entries = folder.allEntries; }
        // The rows the page adds itself, put back afresh each time.
        folder.entries = folder.entries.filter(function (entry) {
            return entry.type !== 'slideshow' && entry.type !== 'nowplaying' && entry.type !== 'ffmpeg'
                && entry.type !== 'topic' && entry.type !== 'photosearch' && entry.type !== 'playlist'
                && entry.type !== 'continue' && entry.type !== 'findstations' && entry.type !== 'section';
        });
        // A series goes on where it stopped: in its folder, and at the top of the root for each seen lately.
        var continuing = (folder.continues || []).map(function (series, i) {
            var row = continueRow(series, '\u0000continue' + i, 'Continue ' + series.title);
            row.removable = true;
            return row;
        });
        if (folder['continue']) {
            var own = continueRow(folder['continue'], '\u0000continue', 'Continue: ' + episodeName(folder['continue'].next));
            own.removable = true;
            continuing.push(own);
        }
        folder.entries = continuing.concat(folder.entries);
        // The radio's folder, and the stations found, start with finding more.
        if (folder.radio) {
            folder.entries = [{ type: 'findstations', name: '\u0000findstations',
                title: folder.finding ? 'Find other stations…' : 'Find stations…' }].concat(folder.entries);
        }
        // A folder of photographs, or of folders of them, starts with its slideshow.
        if (folder.rootType === 'photos' && folder.entries.some(function (entry) {
            return entry.type === 'photo' || entry.type === 'dir';
        })) {
            folder.entries = [{ type: 'slideshow', name: '\u0000slideshow', title: 'Slideshow' }].concat(folder.entries);
        }
        // Ready-made playlists and slideshows to pick by mood: what their folder holds.
        if (folder.topics && folder.topics.length) {
            folder.entries = folder.topics.map(function (topic, i) {
                return { type: 'topic', name: '\u0000topic' + i, title: topic.title, request: topic.request,
                    kind: folder.rootType };
            }).concat(folder.entries);
        }
        // A photo root's top starts with finding photographs by what they show, once some are labelled.
        if (folder.rootType === 'photos' && folder.path.indexOf('/') < 0 && folder.labelled > 0
            && !folder.entries.some(function (entry) { return entry.type === 'photosearch'; })) {
            folder.entries = [{ type: 'photosearch', name: '\u0000photosearch', title: 'Find photographs…' }]
                .concat(folder.entries);
        }
        // A music root's top starts with making a playlist of what is asked for.
        if (folder.rootType === 'music' && folder.path.indexOf('/') < 0
            && !folder.entries.some(function (entry) { return entry.type === 'playlist'; })) {
            folder.entries = [{ type: 'playlist', name: '\u0000playlist', title: 'Make a playlist…' }]
                .concat(folder.entries);
        }
        // Without ffmpeg some of this cannot be done: said first, with the way to Settings.
        if (folder.ffmpegMissing) {
            folder.entries = [{ type: 'ffmpeg', name: '\u0000ffmpeg', title: '⚠ ' + folder.ffmpegMissing }]
                .concat(folder.entries);
        }
        // While music plays, every folder starts with the way to it.
        if (music) {
            folder.entries = [{ type: 'nowplaying', name: '\u0000nowplaying', title: 'Now playing' }].concat(folder.entries);
        }
        // The top of the library and Today's pick come in sections, folded until opened.
        folder.allEntries = null;
        var hiddenUnder = {};
        if (folder.path === '' || folder.picks) {
            folder.allEntries = folder.entries;
            folder.entries = sectioned(folder, hiddenUnder);
        }
        if (hiddenUnder[focusedName]) { focusedName = hiddenUnder[focusedName]; }
        state.folder = folder;
        setTimeout(updateScrollers, 0);
        el.title.textContent = folder.title ? shownName(folder) : folder.name || 'Aurora';
        el.crumbs.textContent = folder.trail
            ? folder.trail.map(function (step) { return step.title; }).join('  ›  ')
            : folder.path.split('/').slice(0, -1).map(function (name) {
                return name === ':radio' ? 'Radio' : name;
            }).join('  ›  ');
        el.list.innerHTML = '';
        folder.entries.forEach(function (entry, index) { el.list.appendChild(row(entry, index)); });
        if (folder.error) {
            status(folder.error, true);
        } else {
            status(folder.entries.length ? '' : 'This folder is empty');
        }
        var index = 0;
        folder.entries.forEach(function (entry, i) { if (entry.name === focusedName) { index = i; } });
        focus(index, true);
        prefetchArt(folder, index);
    }

    var SECTIONS = {
        'continue': { title: 'Continue watching', open: false, what: 'to go on with' },
        library: { title: 'Library', open: true, what: 'places' },
        film: { title: 'Films', open: false, what: 'films' },
        series: { title: 'Series', open: false, what: 'series' }
    };

    /** Which section a row belongs in; none for the rows that stand on their own. */
    function sectionOf(folder, entry) {
        if (folder.picks) { return entry.type === 'pick' ? (entry.kind === 'film' ? 'film' : 'series') : null; }
        if (entry.type === 'continue') { return 'continue'; }
        // Today's pick is one row already, its titles a folder away.
        if (entry.type === 'nowplaying' || entry.type === 'ffmpeg' || entry.type === 'picks') { return null; }
        return 'library';
    }

    function sectionOpen(key) {
        return key in state.sectionsOpen ? state.sectionsOpen[key] : SECTIONS[key].open;
    }

    /**
     * The rows with a heading before each section's, its rows left out while
     * it is folded; hiddenUnder learns which heading stands for a row left out.
     * The library alone needs no heading.
     */
    function sectioned(folder, hiddenUnder) {
        var counts = {};
        folder.entries.forEach(function (entry) {
            var key = sectionOf(folder, entry);
            if (key) { counts[key] = (counts[key] || 0) + 1; }
        });
        var keys = Object.keys(counts);
        if (!keys.length || (keys.length === 1 && keys[0] === 'library')) { return folder.entries; }
        var rows = [];
        var current = null;
        folder.entries.forEach(function (entry) {
            var key = sectionOf(folder, entry);
            if (key && key !== current) {
                rows.push({ type: 'section', name: '\u0000section-' + key, section: key, title: SECTIONS[key].title,
                    count: counts[key], open: sectionOpen(key) });
            }
            current = key;
            if (!key) { rows.push(entry); return; }
            if (sectionOpen(key)) {
                entry.inSection = true;
                rows.push(entry);
            } else {
                hiddenUnder[entry.name] = '\u0000section-' + key;
            }
        });
        return rows;
    }

    /** Opens a folded section, or folds an open one, the focus staying on its heading. */
    function toggleSection(entry) {
        state.sectionsOpen[entry.section] = !entry.open;
        show(state.folder, true);
    }

    function continueRow(series, name, title) {
        return { type: 'continue', name: name, title: title, series: series.series, seriesTitle: series.title,
            next: series.next, art: series.next.art, overview: series.next.overview };
    }

    /** An episode as a line names it: where it stands, and its name. */
    function episodeName(video) {
        return (video.episode ? 'S' + video.season + ' E' + video.episode + ' · ' : '') + (video.title || video.name);
    }

    // A folder's pictures are fetched as soon as it is shown, nearest the
    // focus first and a few at a time, so that moving onto a line shows its
    // picture at once: the browser keeps them, as the server allows, for an
    // hour. A picture fetched once is not asked for again.
    var ART_AT_ONCE = 4;
    var ART_RETRY_MS = 2000;
    var fetchedArt = {};
    var fetchingArt = {};
    var artQueue = { path: null, waiting: [], running: 0 };
    function prefetchArt(folder, from) {
        var wanted = [];
        folder.entries.forEach(function (entry, i) {
            // A file whose story is shown has no picture on show.
            if (entry.art && !description(entry) && !fetchedArt[entry.art] && !fetchingArt[entry.art]) {
                wanted.push({ url: entry.art, distance: Math.abs(i - from), tries: 0 });
            }
        });
        wanted.sort(function (a, b) { return a.distance - b.distance; });
        artQueue.path = folder.path;
        artQueue.waiting = wanted;
        nextArt();
    }

    function nextArt() {
        while (artQueue.running < ART_AT_ONCE && artQueue.waiting.length) {
            fetchArt(artQueue.waiting.shift(), artQueue.path);
        }
    }

    function fetchArt(item, path) {
        if (fetchedArt[item.url] || fetchingArt[item.url]) { return; }
        artQueue.running++;
        fetchingArt[item.url] = true;
        function done(retry) {
            artQueue.running--;
            delete fetchingArt[item.url];
            if (!retry) {
                fetchedArt[item.url] = true;
            } else if (item.tries < 1 && artQueue.path === path) {
                // A folder still being read answers "later"; one more try.
                item.tries++;
                setTimeout(function () {
                    if (artQueue.path === path) { artQueue.waiting.push(item); nextArt(); }
                }, ART_RETRY_MS);
            }
            nextArt();
        }
        // Fetched rather than loaded as a picture, to tell "none" from
        // "later"; the browser keeps it the same way for the picture to use.
        fetch(item.url)
            .then(function (response) { return response.blob().then(function () { done(response.status === 503); }); })
            .catch(function () { done(true); });
    }

    // Rows moving under a still pointer (the list scrolling to the focus) is
    // not pointing: only a pointer that really moved chooses a row.
    var pointer = { x: -1, y: -1 };

    function pointerMoved(event) {
        if (event.clientX === pointer.x && event.clientY === pointer.y) { return false; }
        pointer.x = event.clientX;
        pointer.y = event.clientY;
        return true;
    }

    function row(entry, index) {
        var node = document.createElement('div');
        node.className = 'row';
        node.setAttribute('role', 'option');
        if (entry.type === 'video') {
            if (entry.watched) { node.classList.add('watched'); }
            if (entry.tvReady === false) { node.classList.add('unready'); }
        }
        if (entry.type === 'section') { node.classList.add('section'); }
        if (entry.inSection) { node.classList.add('in-section'); }

        var dot = document.createElement('div');
        dot.className = 'dot';
        node.appendChild(dot);

        var thumb = document.createElement('div');
        thumb.className = 'thumb';
        thumb.textContent = entry.type === 'section' ? (entry.open ? '▾' : '▸') : entry.type === 'dir' ? '▤' : entry.type === 'ffmpeg' ? '⚙' : entry.type === 'topic' ? '✦'
            : entry.type === 'continue' ? '»' : entry.type === 'moods' ? '✦'
            : entry.type === 'picks' || entry.type === 'pick' ? '✧'
            : entry.type === 'radio' || entry.type === 'station' || entry.type === 'stations' ? '◉'
            : entry.type === 'findstations' ? '⌕'
            : entry.type === 'photo' ? '▣' : entry.type === 'track' || entry.type === 'nowplaying' ? '♪' : '▶';
        if (entry.art) {
            // In the page from the start, laid out and unseen: a lazy picture
            // outside the page, or not laid out, is never fetched at all.
            var image = document.createElement('img');
            image.loading = 'lazy';
            image.alt = '';
            image.onload = function () {
                if (thumb.firstChild && thumb.firstChild.nodeType === Node.TEXT_NODE) { thumb.removeChild(thumb.firstChild); }
                image.classList.add('arrived');
            };
            thumb.appendChild(image);
            image.src = entry.art;
        }
        node.appendChild(thumb);

        var name = document.createElement('div');
        name.className = 'name';
        // A folder scraping identified shows the title it is known by, and its year.
        name.textContent = shownName(entry);
        node.appendChild(name);

        var meta = document.createElement('div');
        meta.className = 'meta';
        if (entry.type === 'photo') { meta.textContent = day(entry.modified); }
        if (entry.type === 'video') {
            if (entry.tvReady === false) {
                var tag = document.createElement('span');
                tag.className = 'tag';
                tag.textContent = conversionLabel(entry);
                if (entry.convertible) { tag.classList.add('convertible'); }
                meta.appendChild(tag);
            } else if (entry.tvReady === null) {
                meta.textContent = 'checking…';
            } else {
                meta.textContent = clock(entry.duration);
            }
            if (entry.resume && entry.resume.duration > 0) {
                var bar = document.createElement('div');
                bar.className = 'progress';
                var fill = document.createElement('div');
                fill.style.width = Math.round(100 * entry.resume.position / entry.resume.duration) + '%';
                bar.appendChild(fill);
                meta.appendChild(bar);
            }
        }
        node.appendChild(meta);

        // The television's browser may drive a pointer with the arrows, OK
        // clicking what is under it: the menu then needs something to click.
        if (hasMenu(entry)) {
            var more = document.createElement('div');
            more.className = 'more';
            more.setAttribute('role', 'button');
            more.setAttribute('aria-label', 'Menu');
            more.textContent = '⋯';
            more.addEventListener('click', function (event) {
                event.stopPropagation();
                if (state.onGear) { onGear(false); }
                focus(index, false);
                openMenu();
            });
            node.appendChild(more);
        }

        // Pointing at a row is choosing it, and one click opens or plays it.
        node.addEventListener('mousemove', function (event) {
            if (!pointerMoved(event)) { return; }
            if (state.onGear) { onGear(false); }
            if (state.focus !== index) { focus(index, false); }
            // A list inside the page does not scroll for a pointer pushed
            // against the screen's edge: the rows either side come into view.
            revealNeighbours(index);
        });
        node.addEventListener('click', function () {
            if (state.onGear) { onGear(false); }
            focus(index, false);
            activate();
        });
        // A right click, or a held finger, opens the same menu the right arrow does.
        node.addEventListener('contextmenu', function (event) {
            event.preventDefault();
            if (state.onGear) { onGear(false); }
            focus(index, false);
            openMenu();
        });
        return node;
    }

    var posterTimer = null;
    function focus(index, instant) {
        var rows = el.list.children;
        if (!rows.length) {
            el['detail-name'].textContent = '';
            el['detail-meta'].textContent = '';
            el['detail-overview'].textContent = '';
            el['poster-image'].style.display = 'none';
            el['poster-text'].style.display = 'none';
            drift('poster-text', null);
            drift('detail-overview', null);
            return;
        }
        index = Math.max(0, Math.min(rows.length - 1, index));
        if (rows[state.focus]) { rows[state.focus].classList.remove('focused'); }
        state.focus = index;
        // While the settings button above has the focus, the line waits unmarked.
        rows[index].classList.toggle('focused', !state.onGear);
        rows[index].scrollIntoView({ block: 'nearest' });

        var entry = state.folder.entries[index];
        state.remembered[state.folder.path] = entry.name;
        readingDetails(false);
        el['detail-name'].textContent = shownName(entry);
        el['detail-meta'].textContent = describe(entry);
        var detailed = detailsOf(entry);
        document.querySelector('aside').classList.toggle('for-details', !!detailed);
        hints(state.onGear ? 'gear' : detailed ? 'row' : 'list', detailed && detailed.ok);
        if (detailed) {
            showDetails(entry, detailed, instant);
        } else {
            // A file's story fills the poster's place; a folder's goes below its poster.
            el['detail-overview'].textContent = description(entry) ? '' : entry.overview || '';
            drift('detail-overview', el['detail-overview'].textContent ? el['detail-overview'] : null);
        }
        // The poster follows the focus a moment later, so holding an arrow
        // down does not ask for every poster on the way.
        clearTimeout(posterTimer);
        posterTimer = setTimeout(function () { poster(entry); }, instant ? 0 : 180);
    }

    // -- a photograph's, an album's or a track's details, beside the list ---------------------

    /**
     * Where the row has details to read beside the list: where they are asked
     * for, how they are laid out, and what OK does to the row; none where not.
     */
    function detailsOf(entry) {
        if (!entry) { return null; }
        if (entry.type === 'photo') { return { url: '/api/photo-details', lay: factsOf, ok: 'Show' }; }
        if (entry.type === 'track') { return { url: '/api/music-details', lay: musicFactsOf, ok: 'Play' }; }
        if (entry.type === 'dir' && state.folder && state.folder.rootType === 'music') {
            return { url: '/api/music-details', lay: musicFactsOf, ok: 'Open' };
        }
        return null;
    }

    var HINTS = {
        gear: [['OK', 'Settings and status'], ['▼ or Back', 'To the list']],
        list: [['▲▼', 'Move'], ['OK', 'Open / Play'], ['⋯ or ▶', 'Menu'], ['Back', 'Up']],
        row: [['▲▼', 'Move'], ['OK', '*'], ['▶', 'Menu'], ['CH ▲▼', 'Details'], ['Back', 'Up']],
        details: [['▲▼', 'Scroll'], ['OK', '*'], ['▶', 'Menu'], ['◀ or Back', 'To the list']]
    };
    var shownHints = 'list';

    /** The keys the footer names, for where the focus is; {@code ok} what OK does there. */
    function hints(kind, ok) {
        var shown = kind + '|' + (ok || '');
        if (shownHints === shown || !HINTS[kind]) { return; }
        shownHints = shown;
        var footer = document.getElementById('hints');
        footer.textContent = '';
        HINTS[kind].forEach(function (hint) {
            hint = [hint[0], hint[1] === '*' ? ok || 'Open' : hint[1]];
            var span = document.createElement('span');
            var key = document.createElement('b');
            key.textContent = hint[0];
            span.appendChild(key);
            span.appendChild(document.createTextNode(' ' + hint[1]));
            footer.appendChild(span);
        });
    }

    var detailsTimer = null;
    var detailsToken = 0;

    /** Asks for all that is known about the focused row, a moment after the focus settles. */
    function showDetails(entry, detailed, instant) {
        var box = el['detail-overview'];
        var token = ++detailsToken;
        drift('detail-overview', null);
        box.textContent = '';
        box.scrollTop = 0;
        clearTimeout(detailsTimer);
        var asked = 0;
        function ask() {
            fetch(detailed.url + '?path=' + encodeURIComponent(entry.path))
                .then(function (response) { return response.ok ? response.json() : null; })
                .then(function (details) {
                    if (token !== detailsToken || !details) { return; }
                    var top = box.scrollTop;
                    box.textContent = '';
                    box.appendChild(detailed.lay(details));
                    box.scrollTop = top;
                    // An artist still being looked up is asked about again, while it stays in view.
                    if (details.about && details.about.looking && ++asked < DETAILS_ASKED_AT_MOST) {
                        detailsTimer = setTimeout(ask, DETAILS_ASKED_EVERY_MILLIS);
                    }
                    if (!state.readingDetails) { drift('detail-overview', box); }
                })
                .catch(function () { });
        }
        detailsTimer = setTimeout(ask, instant ? 0 : 250);
    }

    var DETAILS_ASKED_EVERY_MILLIS = 3000;
    var DETAILS_ASKED_AT_MOST = 30;

    /** A box of details, and the ways of filling it: headings, lines, pairs and tags. */
    function factsBox() {
        var facts = document.createElement('div');
        facts.className = 'facts';
        function heading(text) {
            var h = document.createElement('h3');
            h.textContent = text;
            facts.appendChild(h);
        }
        function line(text, className) {
            var p = document.createElement('p');
            p.textContent = text;
            if (className) { p.className = className; }
            facts.appendChild(p);
        }
        function pairs(list) {
            list = list.filter(function (pair) { return pair[1]; });
            if (!list.length) { return; }
            var dl = document.createElement('dl');
            list.forEach(function (pair) {
                var dt = document.createElement('dt');
                dt.textContent = pair[0];
                var dd = document.createElement('dd');
                dd.textContent = pair[1];
                dl.appendChild(dt);
                dl.appendChild(dd);
            });
            facts.appendChild(dl);
        }
        function tags(words) {
            var box = document.createElement('div');
            box.className = 'tags';
            words.forEach(function (word) {
                var tag = document.createElement('span');
                tag.className = 'tag';
                tag.textContent = word;
                box.appendChild(tag);
            });
            facts.appendChild(box);
        }
        return { root: facts, heading: heading, line: line, pairs: pairs, tags: tags };
    }

    /** A photograph's details laid out: what it shows, where and when, the labels, the camera, the file. */
    function factsOf(details) {
        var box = factsBox();
        var facts = box.root, heading = box.heading, line = box.line, pairs = box.pairs, tags = box.tags;

        var label = details.label;
        var seen = details.description || (label && label.description);
        heading('What it shows');
        if (seen) { line(seen); }
        if (label && label.tags && label.tags.length) { tags(label.tags); }
        if (label) {
            pairs([['People', label.people ? String(label.people) : 'none seen'],
                ['Turned upright', details.turned ? details.turned + '°, by the model' : '']]);
        } else if (!seen) {
            line(details.place ? 'Its place says it; nothing more written' : 'Not looked at by the model yet', 'waiting');
        }

        var camera = details.camera || [];
        var position = camera.filter(function (fact) { return fact.name === 'Position' || fact.name === 'Altitude'; });
        heading('Where and when');
        pairs([['Taken', details.taken ? takenText(details.taken) : ''], ['Place', details.place || '']]
            .concat(position.map(function (fact) { return [fact.name, fact.value]; })));

        if (details.labels && details.labels.length) {
            heading('Your labels');
            tags(details.labels);
        }

        var rest = camera.filter(function (fact) { return position.indexOf(fact) < 0; });
        if (rest.length) {
            heading('Camera');
            pairs(rest.map(function (fact) { return [fact.name, fact.value]; }));
        }

        heading('File');
        pairs([['Size', details.size >= 1048576 ? (details.size / 1048576).toFixed(1) + ' MB'
            : Math.max(1, Math.round(details.size / 1024)) + ' kB'],
            ['Changed', details.modified ? takenText(details.modified) : '']]);
        return facts;
    }

    var ENERGY_WORDS = ['', 'very quiet', 'quiet', 'moderate', 'lively', 'loud and fast'];

    /** "4 of 5, lively". */
    function energyText(energy) {
        return energy ? energy + ' of 5' + (ENERGY_WORDS[energy] ? ', ' + ENERGY_WORDS[energy] : '') : '';
    }

    function sizeText(bytes) {
        if (bytes >= 1073741824) { return (bytes / 1073741824).toFixed(1) + ' GB'; }
        return bytes >= 1048576 ? (bytes / 1048576).toFixed(1) + ' MB' : Math.max(1, Math.round(bytes / 1024)) + ' kB';
    }

    /** "calm, dreamy  ·  energy 2  ·  96 BPM", what is known of a track, in a line. */
    function trackLine(track) {
        var parts = [];
        if (track.own) {
            if (track.own.moods.length) { parts.push(track.own.moods.join(', ')); }
            parts.push('energy ' + track.own.energy);
        } else if (track.measuredEnergy) {
            parts.push('energy ' + track.measuredEnergy + ' (measured)');
        }
        if (track.tempo) { parts.push(track.tempo + ' BPM'); }
        return parts.join('  ·  ') || 'not looked at yet';
    }

    /** An album's or a track's details laid out: what its files say, what the model and the measuring made of it. */
    function musicFactsOf(details) {
        var box = factsBox();
        // What the model has not labelled yet is the Status page's to say, not the pane's.
        function mood(label, title) {
            if (!label) { return; }
            box.heading(title);
            if (label.moods && label.moods.length) { box.tags(label.moods); }
            box.pairs([['Energy', energyText(label.energy)],
                ['Genres', (label.genres || []).join(', ')],
                ['Decade', label.decade || ''],
                ['Sung in', label.language || '']]);
            if (label.occasions && label.occasions.length) {
                box.pairs([['Suits', label.occasions.join(', ')]]);
            }
        }
        if (details.kind === 'artist') {
            var about = details.about || {};
            box.heading(details.artist);
            if (about.description) { box.line(about.description, 'subtitle'); }
            if (about.opening) {
                about.opening.split(/\n+/).forEach(function (paragraph) {
                    if (paragraph.trim()) { box.line(paragraph.trim()); }
                });
            } else {
                box.line(about.looking ? 'Looking the artist up on Wikipedia…' : 'Nothing found on Wikipedia', 'waiting');
            }
            if (about.facts && about.facts.length) {
                box.heading('Did you know');
                about.facts.forEach(function (fact) { box.line('•  ' + fact, 'fact'); });
            }
            if (about.title) { box.line('From Wikipedia: ' + about.title, 'waiting'); }
        }
        if (details.kind === 'album' || details.kind === 'artist') {
            var artistOnly = details.kind === 'artist';
            box.heading(artistOnly ? 'In the library' : 'Album');
            box.pairs([['Artist', artistOnly ? '' : details.artist || ''], ['Album', details.title || ''],
                ['Year', details.year || ''],
                ['Genre', (details.genres || []).join(', ')],
                ['Tracks', details.tracks ? String(details.tracks) : ''],
                ['Size', details.size ? sizeText(details.size) : '']]);
            var albums = details.albums || [];
            mood(details.mood, 'What the model made of it');
            var labelledAlbums = albums.filter(function (album) { return album.mood; });
            if (labelledAlbums.length) {
                box.heading('Albums');
                box.pairs(labelledAlbums.map(function (album) {
                    var label = album.mood;
                    return [album.name, [label.moods.join(', '), 'energy ' + label.energy]
                        .concat(label.genres || []).filter(Boolean).join('  ·  ')];
                }));
            }
            if (details.labels && details.labels.length) {
                box.heading('Your labels');
                box.tags(details.labels);
            }
            var each = artistOnly ? [] : details.each || [];
            if (each.length) {
                box.heading('Tracks');
                box.pairs(each.map(function (track) { return [track.title, trackLine(track)]; }));
                if (details.tracks > each.length) {
                    box.line('and ' + (details.tracks - each.length) + ' more', 'waiting');
                }
            }
        } else {
            mood(details.own, 'What the model made of it');
            box.heading('Measured');
            var measured = [['Tempo', details.tempo ? details.tempo + ' BPM' : ''],
                ['Loudness', details.loudness ? details.loudness + ' dB' : ''],
                ['Liveliness', energyText(details.measuredEnergy)]];
            if (measured.some(function (pair) { return pair[1]; })) {
                box.pairs(measured);
            } else {
                box.line('Not measured yet', 'waiting');
            }
            if (details.album) { mood(details.album, 'Its album'); }
            if (details.labels && details.labels.length) {
                box.heading('Your labels');
                box.tags(details.labels);
            }
            if (details.mixedAs) {
                box.heading('Mixed as');
                if (details.mixedAs.moods && details.mixedAs.moods.length) { box.tags(details.mixedAs.moods); }
                box.pairs([['Energy', energyText(details.mixedAs.energy)]]);
            }
        }
        return box.root;
    }

    /** Whether the keys scroll the photograph's details rather than move through the list. */
    function readingDetails(on) {
        var aside = document.querySelector('aside');
        on = !!on && aside.classList.contains('for-details');
        if (state.readingDetails === on) { return; }
        state.readingDetails = on;
        aside.classList.toggle('reading', on);
        if (on) {
            // Held still while being read; it drifts again from the top once left.
            drift('detail-overview', null);
            var detailed = detailsOf(state.folder && state.folder.entries[state.focus]);
            hints('details', detailed && detailed.ok);
        } else {
            var row = detailsOf(state.folder && state.folder.entries[state.focus]);
            hints(row ? 'row' : 'list', row && row.ok);
            var box = el['detail-overview'];
            if (box.firstChild) { drift('detail-overview', box); }
        }
    }

    /**
     * Scrolls the details beside the list by most of what shows, from the list itself:
     * the channel keys, since the right arrow is the row's menu. Held still while read;
     * they drift again once the focus moves on.
     */
    function scrollDetails(direction) {
        if (!document.querySelector('aside').classList.contains('for-details')) { return; }
        var box = el['detail-overview'];
        drift('detail-overview', null);
        box.scrollBy({ top: direction * 0.6 * box.clientHeight, behavior: 'smooth' });
    }

    /** The keys while the details are read. */
    function detailsKey(code) {
        var box = el['detail-overview'];
        var line = parseFloat(getComputedStyle(box).lineHeight) || 20;
        switch (code) {
            case KEY.CHANNEL_UP: scrollDetails(-1); break;
            case KEY.CHANNEL_DOWN: scrollDetails(1); break;
            case KEY.UP: box.scrollBy({ top: -3 * line, behavior: 'smooth' }); break;
            case KEY.DOWN: box.scrollBy({ top: 3 * line, behavior: 'smooth' }); break;
            case KEY.PAGE_UP: case KEY.REWIND: box.scrollBy({ top: -0.9 * box.clientHeight, behavior: 'smooth' }); break;
            case KEY.PAGE_DOWN: case KEY.FAST_FORWARD: box.scrollBy({ top: 0.9 * box.clientHeight, behavior: 'smooth' }); break;
            case KEY.ENTER: case KEY.PLAY: case KEY.PLAY_PAUSE: readingDetails(false); activate(); break;
            case KEY.RIGHT: readingDetails(false); openMenu(); break;
            case KEY.LEFT: readingDetails(false); break;
            default: if (isBack(code)) { readingDetails(false); }
        }
    }

    // The pointer reads them as it likes: the wheel scrolls, a click holds them still to be read.
    el['detail-overview'].addEventListener('wheel', function () {
        if (document.querySelector('aside').classList.contains('for-details')) { drift('detail-overview', null); }
    }, { passive: true });
    el['detail-overview'].addEventListener('click', function () { readingDetails(true); });

    function conversionLabel(entry) {
        var conversion = entry.conversion;
        if (conversion) {
            switch (conversion.state) {
                case 'queued': return 'waiting to convert';
                case 'converting': return 'converting ' + Math.round(100 * conversion.progress) + '%';
                case 'verifying': return 'checking the result';
                case 'filing': return 'putting it in place';
                case 'failed': return entry.convertible ? 'conversion failed — OK to retry' : 'conversion failed';
            }
        }
        if (!entry.convertible) { return "can't play here"; }
        return entry.replaces === false ? 'stream & play' : 'convert & play';
    }

    /** The name a line shows: the title scraping found or the tidied name, and the year. */
    function shownName(entry) {
        return (entry.title || entry.name) + (entry.year ? ' (' + entry.year + ')' : '');
    }

    function describe(entry) {
        // The name on disk stays in sight wherever the line shows another.
        var onDisk = entry.title && entry.title !== entry.name ? entry.name : '';
        if (entry.type === 'dir') { return onDisk ? 'Folder  ·  ' + onDisk : 'Folder'; }
        if (entry.type === 'ffmpeg') {
            return 'ffmpeg makes photographs ready to show and mixes music. OK opens Settings: turn on Converting '
                + 'and save, and ffmpeg is fetched; or install ffmpeg yourself and give its path there.';
        }
        if (entry.type === 'slideshow') { return 'Every photograph here and in the folders inside, one after another'; }
        if (entry.type === 'playlist') { return 'Music chosen for what you ask, in any language: a mood, a time, artists alike'; }
        if (entry.type === 'topic') {
            return (entry.kind === 'music' ? 'A ready-made playlist' : 'A ready-made slideshow') + ' · ' + entry.request;
        }
        if (entry.type === 'moods') {
            return entry.count + (entry.kind === 'music' ? ' playlists' : ' slideshows') + ' made ready to pick by mood';
        }
        if (entry.type === 'continue' && !entry.series) {
            return ['Film stopped at ' + clock(entry.next.resume ? entry.next.resume.position : 0),
                clock(entry.next.duration)].filter(Boolean).join('  ·  ');
        }
        if (entry.type === 'continue') {
            return ['Next: ' + episodeName(entry.next),
                stoppedIn(entry.next) === 'middle' ? 'from ' + clock(entry.next.resume.position) : ''
            ].filter(Boolean).join('  ·  ');
        }
        if (entry.type === 'photosearch') {
            return 'A slideshow of what you ask for, in any language · ' + state.folder.labelled + ' photographs labelled so far';
        }
        if (entry.type === 'photo') { return ['Photograph', day(entry.modified), onDisk].filter(Boolean).join('  ·  '); }
        if (entry.type === 'track') { return ['Track', megabytes(entry.size), onDisk].filter(Boolean).join('  ·  '); }
        if (entry.type === 'radio') {
            return 'Internet radio · ' + (entry.count ? entry.count + (entry.count === 1 ? ' station kept' : ' stations kept')
                : 'stations like your music, popular ones, and any you find');
        }
        if (entry.type === 'stations' || entry.type === 'picks') { return entry.line || ''; }
        if (entry.type === 'pick') { return pickLine(entry); }
        if (entry.type === 'findstations') {
            return 'By name, or by what they play: jazz, BBC, Czech · or like an artist: like Pink Martini, Koop';
        }
        if (entry.type === 'station') { return stationLine(entry); }
        if (entry.type === 'nowplaying') { return 'The music playing, its cover and its words'; }
        if (entry.type === 'section') {
            return entry.count + ' ' + SECTIONS[entry.section].what + '  ·  OK to ' + (entry.open ? 'fold away' : 'show');
        }
        var parts = [megabytes(entry.size)];
        if (entry.episode) { parts.unshift('Season ' + entry.season + ', episode ' + entry.episode); }
        if (entry.duration) { parts.push(clock(entry.duration)); }
        if (entry.tvReady === false) { parts.push(conversionLabel(entry) + ' (' + entry.reason + ')'); }
        if (entry.conversion && entry.conversion.reason) { parts.push(entry.conversion.reason); }
        if (entry.resume) { parts.push('stopped at ' + clock(entry.resume.position)); }
        if (entry.watched) { parts.push('watched'); }
        if (onDisk) { parts.push(onDisk); }
        return parts.join('  ·  ');
    }

    // A story longer than its box drifts slowly down, rests, and back up,
    // so that the whole of it can be read without a key being pressed.
    var DRIFT_PAUSE_MS = 3000;
    var DRIFT_SECONDS_PER_LINE = 1.5;
    var drifting = {};
    function drift(key, box) {
        if (drifting[key]) { cancelAnimationFrame(drifting[key].frame); delete drifting[key]; }
        if (!box) { return; }
        box.scrollTop = 0;
        // Kept here, not read back: a browser may round scrollTop to whole
        // pixels, and a slow drift moves less than one a frame.
        var mine = { frame: 0, direction: 1, restUntil: 0, last: 0, position: 0 };
        drifting[key] = mine;
        function step(now) {
            if (drifting[key] !== mine) { return; }
            var room = box.scrollHeight - box.clientHeight;
            if (room > 1) {
                if (!mine.restUntil) { mine.restUntil = now + DRIFT_PAUSE_MS; }
                if (now >= mine.restUntil) {
                    var elapsed = mine.last ? Math.min(now - mine.last, 100) : 0;
                    var line = parseFloat(getComputedStyle(box).lineHeight) || 20;
                    var position = mine.position + mine.direction * line / DRIFT_SECONDS_PER_LINE * elapsed / 1000;
                    if (position >= room || position <= 0) {
                        position = Math.max(0, Math.min(room, position));
                        mine.direction = -mine.direction;
                        mine.restUntil = now + DRIFT_PAUSE_MS;
                    }
                    mine.position = position;
                    box.scrollTop = position;
                }
            }
            mine.last = now;
            mine.frame = requestAnimationFrame(step);
        }
        mine.frame = requestAnimationFrame(step);
    }

    /** What a file is about: its own story, the episode's or the film's; never the whole series'. */
    function description(entry) {
        return entry.type === 'video' || entry.type === 'continue' ? entry.overview || '' : '';
    }

    function poster(entry) {
        var image = el['poster-image'];
        var text = description(entry);
        el['poster-text'].textContent = text;
        el['poster-text'].style.display = text ? 'block' : 'none';
        drift('poster-text', text ? el['poster-text'] : null);
        image.style.display = 'none';
        if (text) {
            image.removeAttribute('src');
            return;
        }
        image.onload = function () { image.style.display = 'block'; };
        image.onerror = function () { image.style.display = 'none'; };
        if (entry.art) { image.src = entry.art; } else { image.removeAttribute('src'); }
    }

    // -- acting on the focused line -------------------------------------------------

    /**
     * What plays after the video at this place in the folder, and before it:
     * in a TV root, or a folder of episodes anywhere, the next one follows.
     * Every way of starting a video from the list goes through here.
     */
    function lineUp(index) {
        var series = state.folder.rootType === 'tv' || state.folder.episodes;
        state.queue = series ? videosAfter(state.folder, index) : [];
        state.played = series ? videosBefore(state.folder, index) : [];
        state.lastEntry = null;
        state.carryFrom = series && isSeason(state.folder.name) ? state.folder.path : null;
    }

    function activate() {
        var entry = state.folder && state.folder.entries[state.focus];
        if (!entry) { return; }
        if (entry.type === 'section') { toggleSection(entry); return; }
        if (entry.type === 'moods') { go(entry.path); return; }
        if (entry.type === 'dir') { openFolder(entry); return; }
        if (entry.type === 'ffmpeg') { location.href = '/tv/settings#converting'; return; }
        if (entry.type === 'photo') { viewFolderPhotos(entry); return; }
        if (entry.type === 'slideshow') { slideshow(state.folder.path); return; }
        if (entry.type === 'photosearch') { openSearch('photos'); return; }
        if (entry.type === 'playlist') { openSearch('music'); return; }
        if (entry.type === 'radio' || entry.type === 'stations' || entry.type === 'picks') { go(entry.path); return; }
        // Nothing of a pick is here to play: OK offers turning it down.
        if (entry.type === 'pick') { openMenu(); return; }
        if (entry.type === 'findstations') { openSearch('radio'); return; }
        if (entry.type === 'station') { playStation(state.folder, entry); return; }
        if (entry.type === 'topic') {
            if (entry.kind === 'music') { playlist(entry.title, false, null, true); } else { topicSlideshow(entry.title); }
            return;
        }
        if (entry.type === 'track') { playFolderTracks(state.folder, entry); return; }
        if (entry.type === 'nowplaying') { openMusicView(); return; }
        if (entry.type === 'continue') { continueSeries(entry); return; }
        lineUp(state.focus);
        playVideo(entry);
    }

    /**
     * A film's folder holding the film alone plays it, or asks where from, without
     * a list of one between; any other folder opens. The film's folder is still
     * reached by its menu's "Open the folder".
     */
    function openFolder(entry) {
        if (state.folder.rootType !== 'movies') { go(entry.path); return; }
        var from = state.path;
        fetch('/api/ls?path=' + encodeURIComponent(entry.path))
            .then(function (response) { return response.json(); })
            .then(function (folder) {
                if (state.path !== from) { return; }
                var film = loneFilm(folder);
                if (!film) { go(entry.path); return; }
                state.queue = [];
                state.played = [];
                state.lastEntry = null;
                state.carryFrom = null;
                playVideo(film);
            })
            .catch(function () { if (state.path === from) { go(entry.path); } });
    }

    /** The one video of a film's folder, where that is all it holds. */
    function loneFilm(folder) {
        if (folder.loading || !folder.entries || folder.entries.length !== 1) { return null; }
        var only = folder.entries[0];
        return only.type === 'video' ? only : null;
    }

    /**
     * Where the last viewing of a video was left, by thirds: 'start' (or not
     * worth going on from, or watched), 'middle', or 'end'.
     */
    function stoppedIn(entry) {
        var resume = entry && entry.resume;
        if (!resume || entry.watched || !(resume.position >= RESUME_WORTH_ASKING_SECONDS)) { return 'start'; }
        var length = resume.duration || entry.duration;
        if (!(length > 0)) { return 'middle'; }
        var part = resume.position / length;
        return part < RESTART_BEFORE_FRACTION ? 'start' : part > NEXT_AFTER_FRACTION ? 'end' : 'middle';
    }

    /**
     * Plays a video chosen in the list, asking first when it was left part of
     * the way. For an episode the first answer follows the thirds: the start
     * again, on from there, or the next episode.
     */
    function playVideo(entry, asFilm) {
        if (entry.tvReady === null) { toast('Still checking this file — try again in a moment'); return; }
        if (entry.tvReady === false) {
            if (entry.convertible) { convert(entry); } else { toast('The television cannot play this file (' + entry.reason + ')'); }
            return;
        }
        if (!(entry.resume && entry.resume.position >= RESUME_WORTH_ASKING_SECONDS)) {
            play(entry, 0);
            return;
        }
        var resume = { label: 'Resume from ' + clock(entry.resume.position), run: function () { play(entry, entry.resume.position); } };
        var start = { label: 'Start from the beginning', run: function () { play(entry, 0); } };
        var episode = !asFilm && !!(state.folder && (state.folder.rootType === 'tv' || state.folder.episodes));
        var where = episode ? stoppedIn(entry) : 'middle';
        if (where === 'end' && state.queue.length) {
            ask(entry.title, [
                { label: 'Play the next episode', run: function () { state.lastEntry = entry; playNext(); } },
                resume, start
            ]);
        } else if (where === 'start') {
            ask(entry.title, [start, resume]);
        } else {
            ask(entry.title, [resume, start]);
        }
    }

    // -- the menu on the right arrow --------------------------------------------------

    // A television's browser reports OK only when it is let go, so a held OK
    // cannot be told from a short one: the menu is on the right arrow, which
    // pairs with the left arrow going up.

    /** The menu where a row has one; a row without one just opens. */
    function menuOrOpen() {
        var entry = state.folder && state.folder.entries[state.focus];
        if (hasMenu(entry)) { openMenu(); } else { activate(); }
    }

    /** Whether a row has a menu: videos, folders, and photographs and tracks, which can be labelled. */
    function hasMenu(entry) {
        return !!entry && (entry.type === 'video' || entry.type === 'dir' || entry.type === 'photo'
            || entry.type === 'track' || entry.type === 'station' || entry.type === 'pick'
            || (entry.type === 'continue' && !!entry.removable));
    }

    /** A pick's line: a film or a series, how well it is liked, and why it fits. */
    function pickLine(entry) {
        return [entry.kind === 'film' ? 'Film' : 'Series', entry.rating ? '★ ' + entry.rating.toFixed(1) : '',
            entry.originalTitle || '', entry.why || ''].filter(Boolean).join('  ·  ');
    }

    /**
     * Opens a page in the television's own browser, Aurora staying where it
     * was behind it; in an ordinary browser, in a new tab. The Aurora app
     * needs the application.launch privilege for the first.
     */
    function openOutside(url) {
        if (window.tizen && tizen.application && window.tizen.ApplicationControl) {
            var control = new tizen.ApplicationControl('http://tizen.org/appcontrol/operation/view', url);
            var failed = function () { toast('The television\'s browser would not open'); };
            try {
                tizen.application.launchAppControl(control, 'org.tizen.browser', null, function () {
                    try { tizen.application.launchAppControl(control, null, null, failed); } catch (e) { failed(); }
                });
            } catch (error) {
                toast('Aurora may not open the browser: install the newest Aurora app on the television');
            }
            return;
        }
        if (!window.open(url, '_blank')) { toast('The browser would not open a new window'); }
    }

    /**
     * Turns a pick down for good: another takes its place, and what led to
     * it counts for less in the days' picks to come.
     */
    function turnDown(entry) {
        fetch('/api/picks', { method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ kind: entry.kind, id: entry.id }) })
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                if (answer.error) { toast(answer.error); return; }
                toast('Turned down: ' + entry.title + ' will not come back');
                load(state.folder.path, true);
            })
            .catch(function () { toast('The server is not answering'); });
    }

    /**
     * Takes a series or a film out of Continue watching, until something of
     * it is played again; what was watched, and where it stopped, stay.
     */
    function setAside(entry) {
        fetch('/api/continue', { method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: entry.series || entry.next.path }) })
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                if (answer.error) { toast(answer.error); return; }
                toast('Removed from Continue watching');
                load(state.folder.path, true);
            })
            .catch(function () { toast('The server is not answering'); });
    }

    /** Asks for labels for a photograph, a track or a folder of either, showing those it has. */
    function editLabels(entry) {
        fetch('/api/labels?path=' + encodeURIComponent(entry.path))
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                if (answer.error) { toast(answer.error); return; }
                state.labelling = entry;
                openSearch('labels');
                el['search-title'].textContent = 'Labels for ' + shownName(entry);
                el['search-input'].value = (answer.own || []).join(', ');
                el['search-hint'].textContent = (answer.inherited && answer.inherited.length
                    ? 'From the folders above: ' + answer.inherited.join(', ') + ' · ' : '')
                    + 'Commas between labels · OK to keep · Back to close';
            })
            .catch(function () { toast('The server is not answering'); });
    }

    function saveLabels(entry, words) {
        fetch('/api/labels', { method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: entry.path, labels: words }) })
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                if (answer.error) { toast(answer.error); return; }
                toast(answer.own.length ? 'Labelled ' + answer.own.join(', ') : 'Labels taken away');
                // A photograph's details beside the list name its labels: they are asked for again.
                var focused = state.folder && state.folder.entries[state.focus];
                if (focused && focused.path === entry.path && detailsOf(entry)) { showDetails(entry, detailsOf(entry), true); }
            })
            .catch(function () { toast('The server is not answering'); });
    }

    function openMenu() {
        var entry = state.folder && state.folder.entries[state.focus];
        if (!hasMenu(entry)) { return; }
        var options = [];
        var labelled = state.folder.rootType === 'photos' || state.folder.rootType === 'music';
        if (entry.type === 'station') {
            options.push({ label: 'Play', run: activate });
            options.push(entry.kept
                ? { label: 'Remove from your stations', run: function () { keepStation(entry, false); } }
                : { label: 'Keep among your stations', run: function () { keepStation(entry, true); } });
            ask(entry.title, options);
            return;
        }
        if (entry.type === 'pick') {
            if (entry.search) {
                options.push({ label: 'Look it up', run: function () { openOutside(entry.search); } });
            }
            options.push({ label: 'Not for me', run: function () { turnDown(entry); } });
            ask(shownName(entry), options);
            return;
        }
        if (entry.type === 'continue') {
            options.push({ label: entry.series ? 'Continue' : 'Play', run: activate });
            options.push({ label: 'Remove from Continue watching', run: function () { setAside(entry); } });
            ask(entry.seriesTitle || entry.title, options);
            return;
        }
        if (entry.type === 'photo' || entry.type === 'track') {
            options.push({ label: entry.type === 'photo' ? 'Show' : 'Play', run: activate });
            options.push({ label: 'Labels…', run: function () { editLabels(entry); } });
            ask(shownName(entry), options);
            return;
        }
        if (entry.type === 'dir') {
            if (state.folder.rootType === 'photos') {
                options.push({ label: 'Slideshow', run: function () { slideshow(entry.path); } });
                if (labelled) {
                    options.push({ label: 'Labels…', run: function () { editLabels(entry); } });
                }
                ask(shownName(entry), options);
                return;
            }
            if (state.folder.rootType === 'music') {
                options.push({ label: 'Play', run: function () { playTracksBelow(entry, false); } });
                options.push({ label: 'Shuffle', run: function () { playTracksBelow(entry, true); } });
                if (mixesPlay()) {
                    options.push({ label: 'Mix like a DJ', run: function () { mixFolder(entry); } });
                }
                if (state.folder.radioHome) {
                    options.push({ label: 'Radio like this', run: function () {
                        go(state.folder.radioHome + '/:like:' + entry.name.replace(/\//g, ' '));
                    } });
                }
                if (labelled) {
                    options.push({ label: 'Labels…', run: function () { editLabels(entry); } });
                }
                ask(shownName(entry), options);
                return;
            }
            // OK plays a film alone in its folder; the folder itself is still here.
            if (state.folder.rootType === 'movies') {
                options.push({ label: 'Open the folder', run: function () { go(entry.path); } });
            }
            options.push({ label: 'Play all, in order', run: function () { playAll(entry, false); } });
            options.push({ label: 'Play all, from the first not watched', run: function () { playAll(entry, true); } });
            options.push({ label: 'Mark everything inside as watched', run: function () {
                mark(entry, { watched: true }, function (changed) {
                    return changed ? 'Marked ' + changed + (changed === 1 ? ' video' : ' videos') + ' watched'
                        : 'Everything inside was watched already';
                });
            } });
            options.push({ label: 'Mark everything inside as not watched', run: function () {
                mark(entry, { watched: false }, function (changed) {
                    return changed ? 'Marked as not watched' : 'Nothing inside was marked watched';
                });
            } });
        } else {
            if (entry.watched) {
                options.push({ label: 'Mark as not watched', run: function () {
                    mark(entry, { watched: false }, function () { return 'Marked as not watched'; });
                } });
            } else {
                options.push({ label: 'Mark as watched', run: function () {
                    mark(entry, { watched: true }, function () { return 'Marked as watched'; });
                } });
            }
            if (entry.resume && entry.resume.position >= RESUME_WORTH_ASKING_SECONDS) {
                if (entry.tvReady) {
                    options.push({ label: 'Play from the beginning', run: function () {
                        lineUp(state.folder.entries.indexOf(entry));
                        play(entry, 0);
                    } });
                }
                options.push({ label: 'Forget where it stopped (' + clock(entry.resume.position) + ')', run: function () {
                    mark(entry, { forgetResume: true }, function () { return 'It will start from the beginning'; });
                } });
            }
        }
        ask(shownName(entry), options);
    }

    function mark(entry, change, describe) {
        var body = { path: entry.path };
        Object.keys(change).forEach(function (key) { body[key] = change[key]; });
        fetch('/api/watched', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                if (answer.error) { toast(answer.error); return; }
                toast(describe(answer.changed));
                load(state.path, true);
            })
            .catch(function () { toast('The server is not answering'); });
    }

    function up() {
        if (!state.folder || state.folder.parent === null || state.folder.parent === undefined) { return; }
        go(state.folder.parent);
    }

    /** Back: up a folder, or at the top, out of the television app if this page is shown in it. */
    function back() {
        if (state.folder && state.folder.parent !== null && state.folder.parent !== undefined) {
            up();
        } else if (IN_APP) {
            // The app's own page has the television's functions; this one,
            // from the server, does not, so it asks that page to close.
            window.parent.postMessage({ aurora: 'exit' }, '*');
        }
    }

    // -- photographs ---------------------------------------------------------------------

    var PHOTO_CAPTION_MS = 2500;
    var PHOTOS_AHEAD = 2;
    var PHOTO_RETRY_MS = 1500;

    /** The date a photograph's file carries, as every screen of the page writes a day. */
    function day(millis) {
        return millis ? new Date(millis).toLocaleDateString('en-GB', { day: 'numeric', month: 'short', year: 'numeric' }) : '';
    }

    /** A photograph made for this screen: its pixels, not its CSS size. */
    function photoUrl(path) {
        var ratio = window.devicePixelRatio || 1;
        return '/photo?path=' + encodeURIComponent(path)
            + '&w=' + Math.round(screen.width * ratio) + '&h=' + Math.round(screen.height * ratio);
    }

    /** The folder's photographs, from the one chosen; moving by hand, round and round. */
    function viewFolderPhotos(entry) {
        var photos = state.folder.entries.filter(function (item) { return item.type === 'photo'; })
            .map(function (item) { return item.path; });
        openPhotos(photos, Math.max(0, photos.indexOf(entry.path)), false, null);
        state.viewing.folder = state.folder.path;
    }

    // -- finding photographs by what they show -------------------------------------------

    var SEARCHES = {
        photos: { title: 'Find photographs', hint: 'OK to start the slideshow · Back to close',
            example: 'What to see, in any language: sea, Dominicana, no people' },
        music: { title: 'Make a playlist', hint: 'OK to play · Back to close',
            example: 'What to hear, in any language: calm music for a rainy evening' },
        radio: { title: 'Find radio stations', hint: 'OK to find · Back to close',
            example: 'A station\'s name, or what it plays: jazz, BBC, rock, Czech' },
        labels: { title: 'Labels', hint: 'OK to keep · Back to close',
            example: 'Words to find it by, with commas between: Grandma, sea, wedding' }
    };

    function openSearch(kind) {
        state.searching = kind;
        el.search.hidden = false;
        el['search-title'].textContent = SEARCHES[kind].title;
        el['search-hint'].textContent = SEARCHES[kind].hint;
        el['search-input'].placeholder = SEARCHES[kind].example;
        el['search-input'].value = (state.lastSearch && state.lastSearch[kind]) || '';
        // Focused, the television's own keyboard opens, with its microphone where it has one.
        el['search-input'].focus();
        el['search-input'].select();
    }

    function closeSearch() {
        state.searching = false;
        el.search.hidden = true;
        el['search-input'].blur();
    }

    function searched(words) {
        var kind = state.searching;
        words = words.trim();
        closeSearch();
        if (kind === 'labels') {
            // No words take the labels away.
            saveLabels(state.labelling, words);
            return;
        }
        if (!words) { return; }
        state.lastSearch = state.lastSearch || {};
        state.lastSearch[kind] = words;
        if (kind === 'radio') {
            // Found stations are a folder inside the radio's; slashes would make more folders of it.
            var radio = state.folder.radioHome || (state.folder.finding ? state.folder.parent : state.folder.path);
            go(radio + '/:find:' + words.replace(/\//g, ' '));
            return;
        }
        if (kind === 'music') { playlist(words); } else { searchSlideshow(words); }
    }

    /** Music chosen by the text model for what the words ask, shuffled. */
    function playlist(words, again, job, topic) {
        // In the folder of ready-made topics, the music is the folder's it belongs to.
        var root = state.folder.path.replace(/\/:moods$/, '');
        if (!again) { job = working((topic ? 'Getting ready: ' : 'Making a playlist: ') + words); }
        if (!stillWorking(job)) { return; }
        fetch('/api/playlist?' + (topic ? 'topic=' : 'q=') + encodeURIComponent(words)
            + '&path=' + encodeURIComponent(root) + (mixesPlay() ? '&mix=1' : '') + '&job=' + job)
            .then(function (response) {
                if (response.status === 503) {
                    // The music is still being looked through.
                    setTimeout(function () { playlist(words, true, job, topic); }, 3000);
                    return null;
                }
                if (response.status === 404 && topic) {
                    // The topics were made again meanwhile: the folder is read afresh.
                    return { tracks: [], gone: true };
                }
                return response.json();
            })
            .then(function (made) {
                if (!made || !stillWorking(job)) { return; }
                doneWorking();
                if (made.gone) {
                    toast('That playlist is no longer offered; the list has changed');
                    load(state.folder.path, true);
                    return;
                }
                if (!made.tracks || !made.tracks.length) {
                    toast(made.modelUnavailable
                        ? 'The model could not be asked, and no album is named "' + words + '": check the model in Settings'
                        : 'No music suits "' + words + '"');
                    return;
                }
                if (made.mix) { playMix(made); } else { playTracks(made.tracks, 0); }
                toast((made.title || words) + ' · ' + made.tracks.length + ' tracks' + (made.mix ? ', mixed' : ''));
                // A playlist picked by mood is put on to be listened to: it is shown playing.
                if (topic) { openMusicView(); }
            })
            .catch(function () {
                if (!stillWorking(job)) { return; }
                doneWorking();
                toast('The playlist could not be made');
            });
    }

    /** A slideshow of a ready-made topic's photographs. */
    function topicSlideshow(title) {
        // Shuffled, a new way each time: the order is named with every page, so the pages follow on.
        var order = Math.floor(Math.random() * 2147483647);
        openPhotos([], 0, true, { search: title, topic: true, order: order, next: 0, complete: false, fetching: false });
        caption(title, true);
        morePhotos();
        if (state.folder && state.folder.soundtrack && !musicPlaying()) { startMusic(state.viewing); }
    }

    /** A slideshow of the photographs the words ask for. */
    function searchSlideshow(words) {
        openPhotos([], 0, true, { search: words, next: 0, complete: false, fetching: false });
        caption('Looking for: ' + words, true);
        morePhotos();
        if (state.folder && state.folder.soundtrack && !musicPlaying()) { startMusic(state.viewing); }
    }

    /** Keys while the words are typed: OK or the keyboard's Done starts, Back closes, the rest is typing. */
    function searchKey(event) {
        var code = event.keyCode;
        if (code === 13 || code === 65376) {
            event.preventDefault();
            searched(el['search-input'].value);
        } else if (isBack(code) || code === 65385 || code === 27) {
            event.preventDefault();
            closeSearch();
        }
    }

    /** Every photograph below a folder, one after another, gathered while they are shown. */
    function slideshow(path) {
        openPhotos([], 0, true, { path: path, next: 0, complete: false, fetching: false });
        morePhotos();
        // Music already playing from the library plays on; otherwise the soundtrack.
        if (state.folder && state.folder.soundtrack && !musicPlaying()) {
            musicWaiting(state.viewing);
            startMusic(state.viewing);
        }
    }

    /** What is said while a slideshow's music is got ready, one line after another. */
    var MUSIC_WAITING = [
        'Warming up the turntables…', 'Asking the records how they feel today…',
        'Counting beats per minute, on fingers…', 'Looking for a song that suits these faces…',
        'Dusting off the vinyl…', 'Finding a tempo everyone can agree on…',
        'Untangling the headphone cable…', 'The DJ is choosing an opening song…',
        'Tuning the strings…', 'Checking which songs go together…'
    ];
    var MUSIC_WAITING_MS = 3500;

    /** Says, until the music starts, that it is coming. */
    function musicWaiting(viewing) {
        var box = el['photo-music-wait'];
        var lines = MUSIC_WAITING.slice().sort(function () { return Math.random() - 0.5; });
        var at = 0;
        function say() {
            box.textContent = '♪  ' + lines[at++ % lines.length];
            box.classList.add('visible');
        }
        clearInterval(viewing.musicWait);
        say();
        viewing.musicWait = setInterval(function () {
            if (state.viewing !== viewing) { musicArrived(viewing); return; }
            box.classList.remove('visible');
            setTimeout(function () { if (viewing.musicWait) { say(); } }, 500);
        }, MUSIC_WAITING_MS);
    }

    /** The music is playing, or will not: the waiting line goes. */
    function musicArrived(viewing) {
        if (!viewing || !viewing.musicWait) { return; }
        clearInterval(viewing.musicWait);
        viewing.musicWait = null;
        el['photo-music-wait'].classList.remove('visible');
    }

    // -- music from a music root, playing on while the library is browsed ------------

    var music = null;

    function musicPlaying() {
        return !!(music && !music.audio.paused);
    }

    /** The folder's tracks, from the one chosen on. */
    function playFolderTracks(folder, entry) {
        var tracks = folder.entries.filter(function (row) { return row.type === 'track'; }).map(function (row) {
            return { path: row.path, title: row.title, folder: folder.path, art: row.art };
        });
        var index = tracks.findIndex(function (track) { return track.path === entry.path; });
        playTracks(tracks, Math.max(0, index));
    }

    /**
     * A station, through the server, as it plays now; the folder's other
     * stations are the next and the one before.
     */
    function playStation(folder, entry) {
        var stations = folder.entries.filter(function (row) { return row.type === 'station'; }).map(function (row) {
            return { live: true, id: row.id, title: row.title, folder: 'Radio', art: row.art || '/tv/radio.svg',
                line: stationLine(row), kept: !!row.kept };
        });
        var index = stations.findIndex(function (station) { return station.id === entry.id; });
        playTracks(stations, Math.max(0, index));
        openMusicView();
    }

    /** What a station plays, from where, and how well. */
    function stationLine(entry) {
        var tags = (entry.tags || '').split(',').map(function (tag) { return tag.trim(); }).filter(Boolean).slice(0, 3);
        return [entry.country, tags.join(', '),
            entry.codec ? entry.codec + (entry.bitrate ? ' ' + entry.bitrate + ' kb/s' : '') : '',
            entry.kept === false ? '' : 'kept'].filter(Boolean).join('  ·  ');
    }

    /** Keeps a station found, or lets one kept go; the folder shown again. */
    /**
     * What the hints offer besides pausing: a track's arrows to the next or
     * the one before, a station's Down to keep it among your stations or let it go.
     */
    function stepKeys(track) {
        el['mv-keys-step'].innerHTML = track.live
            ? '<b>&#9660;</b> ' + (track.kept ? 'Remove' : 'Keep')
            : '<b>&#9664;&#9654;</b> Track';
        el['now-keys-step'].innerHTML = track.live ? '' : '<b>&#9194;&#9193;</b> Track';
    }

    function keepStation(entry, keep) {
        fetch('/api/radio', { method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(keep ? { keep: entry.id } : { drop: entry.id }) })
            .then(function (response) { return response.json(); })
            .then(function (answer) {
                if (answer.error) { toast(answer.error); return; }
                toast(keep ? 'Kept "' + entry.title + '" among your stations' : 'Let "' + entry.title + '" go');
                entry.kept = keep;
                if (music) { stepKeys(music.tracks[music.index]); }
                load(state.folder.path, true);
            })
            .catch(function () { toast('The server is not answering'); });
    }

    var STATION_TITLE_MS = 10000;

    /** What the station says it is playing, asked for while it plays. */
    function followStation(playing) {
        var station = playing.tracks[playing.index];
        fetch('/api/radio?playing=' + encodeURIComponent(station.id))
            .then(function (response) { return response.ok ? response.json() : {}; })
            .then(function (answer) {
                if (music !== playing || playing.tracks[playing.index] !== station) { return; }
                if ((answer.title || '') !== (station.now || '')) {
                    station.now = answer.title || '';
                    nowPlaying();
                    if (state.musicView) { showMusicView(); }
                }
            })
            .catch(function () { });
    }

    /** Every track in a folder and the folders inside, in order or shuffled. */
    function playTracksBelow(entry, shuffled) {
        toast('Gathering the music in "' + shownName(entry) + '"…');
        fetch('/api/tracks?path=' + encodeURIComponent(entry.path))
            .then(function (response) { return response.json(); })
            .then(function (list) {
                var tracks = list.tracks || [];
                if (!tracks.length) { toast('There is no music here'); return; }
                if (shuffled) {
                    for (var i = tracks.length - 1; i > 0; i--) {
                        var j = Math.floor(Math.random() * (i + 1));
                        var swap = tracks[i]; tracks[i] = tracks[j]; tracks[j] = swap;
                    }
                }
                playTracks(tracks, 0);
            })
            .catch(function () { toast('The music could not be gathered'); });
    }

    // -- the players' time, where the television's player does not tell it ---------

    /**
     * The music's player: a video element in the page, all but invisible. The
     * television has one player, which a second, the keep-awake video, would
     * take from the music; and music playing as video keeps its screen saver
     * off by itself.
     */
    function pageAudio() {
        var audio = document.createElement('video');
        audio.preload = 'auto';
        audio.setAttribute('playsinline', '');
        // As large as a film, behind everything: the television may not count a small one.
        audio.style.cssText = 'position:fixed;left:0;top:0;width:100%;height:100%;opacity:0.01;pointer-events:none;z-index:-1';
        document.body.appendChild(audio);
        return audio;
    }

    /**
     * Where a track is played from: on the television, as video with sound and
     * a black picture, which alone keeps its screen saver off; elsewhere, as it is.
     */
    function trackSource(query, plain) {
        return IN_APP ? '/music-video?' + query : plain;
    }

    /** The track after this one made into video already, so that it starts at once. */
    function prepareTrack(query) {
        if (IN_APP) { fetch('/music-video?prepare=1&' + query).catch(function () { }); }
    }

    /** Whether any music is playing, the library's or a slideshow's. */
    function anyMusic() {
        var viewing = state.viewing;
        // A station's sound is not made into video, as tracks are: it keeps no screen on.
        return musicPlaying() && !music.live || !!(viewing && viewing.music && !viewing.music.audio.paused);
    }

    /**
     * The keep-awake video plays while the screen should stay on and no music
     * does that already. Never over a station: the television plays one
     * thing at a time, and the video would silence it.
     */
    function refreshAwake() {
        awakeVideoPlays(!screenSaverOn && !anyMusic() && !(music && music.live));
    }

    function dropAudio(audio) {
        if (audio.parentNode) { audio.parentNode.removeChild(audio); }
    }

    /** A track's own clock, run while it plays, for when the player's time stays at nought. */
    function trackClock(query) {
        var timing = { elapsed: 0, since: null, length: 0, reported: false, done: false };
        fetch('/api/track-length?' + query)
            .then(function (response) { return response.ok ? response.json() : {}; })
            .then(function (found) { if (found.seconds) { timing.length = found.seconds; } })
            .catch(function () { });
        return timing;
    }

    function clockRuns(timing, running) {
        if (!timing) { return; }
        if (running && timing.since === null) {
            timing.since = Date.now();
        } else if (!running && timing.since !== null) {
            timing.elapsed += (Date.now() - timing.since) / 1000;
            timing.since = null;
        }
    }

    function trackTime(audio, timing) {
        if (timing && timing.mix) {
            var part = mixPart(timing, audio);
            return part ? Math.max(0, mixTime(audio, timing) - part.start + part.offset) : 0;
        }
        if (audio.currentTime > 0 || !timing) {
            if (timing) { timing.reported = true; }
            return audio.currentTime || 0;
        }
        return timing.elapsed + (timing.since !== null ? (Date.now() - timing.since) / 1000 : 0);
    }

    function trackLength(audio, timing) {
        if (timing && timing.mix) { var part = mixPart(timing, audio); return part ? part.length : 0; }
        return isFinite(audio.duration) && audio.duration > 0 ? audio.duration : (timing ? timing.length : 0);
    }

    /** Whether the track is over, said by the player or, where it says nothing, by its own clock; once. */
    function trackOver(audio, timing) {
        if (!timing || timing.done || timing.mix) { return false; }
        if (audio.ended || !timing.reported && timing.length && trackTime(audio, timing) > timing.length + 1) {
            timing.done = true;
            return true;
        }
        return false;
    }

    // -- a mix: the tracks as one stream from the server, each running into the next ---------

    /** Whether this player can play the server's mixes: the television's can, as Safari's. */
    function mixesPlay() {
        return IN_APP || !!document.createElement('video').canPlayType('application/vnd.apple.mpegurl');
    }

    /** Where in the stream it is: the player's time, or where it tells none, the stream's own clock. */
    function mixTime(audio, timing) {
        if (audio.currentTime > 0) { timing.reported = true; return audio.currentTime; }
        return timing.elapsed + (timing.since !== null ? (Date.now() - timing.since) / 1000 : 0);
    }

    /** The track playing in the mix: the last to have started. */
    function mixPart(timing, audio) {
        var now = mixTime(audio, timing);
        var found = null;
        timing.parts.forEach(function (part) { if (part.start <= now + 0.05) { found = part; } });
        return found || timing.parts[0] || null;
    }

    function mixParts() {
        var current = music;
        if (!current || !current.timing || !current.timing.mix) { return Promise.resolve(); }
        return fetch('/mix/' + current.timing.mix + '/parts')
            .then(function (response) { return response.json(); })
            .then(function (found) {
                if (music !== current) { return; }
                current.timing.parts = found.parts || [];
                current.timing.complete = !!found.complete;
                current.tracks = current.timing.parts.map(function (part) { return part.track; });
            })
            .catch(function () { });
    }

    /** Plays a mix the server made of a playlist. */
    function playMix(made) {
        if (music) { stopLibraryMusic(); }
        var audio = pageAudio();
        music = { audio: audio, tracks: [made.tracks[0]], index: 0, failures: 0, total: made.tracks.length,
            timing: { mix: made.mix, parts: [], complete: false, elapsed: 0, since: null, reported: false, done: false } };
        var current = music;
        audio.addEventListener('ended', function () { if (music === current) { stopLibraryMusic(); } });
        audio.addEventListener('error', function () {
            if (music === current) { stopLibraryMusic(); toast('The mix cannot be played'); }
        });
        audio.addEventListener('playing', function () { if (music === current) { nowPlaying(); } });
        audio.addEventListener('pause', nowPlaying);
        audio.addEventListener('timeupdate', nowTime);
        music.clock = setInterval(nowTime, 500);
        mixParts().then(function () {
            if (music !== current) { return; }
            audio.src = '/mix/' + made.mix + '/index.m3u8';
            var playing = audio.play();
            if (playing && playing.catch) { playing.catch(function () { }); }
            clockRuns(current.timing, true);
            refreshAwake();
            current.lyrics = null;
            nowPlaying();
            if (state.folder) { show(state.folder, true); }
        });
    }

    /** Every track in a folder and the folders inside, mixed by the server as a DJ would. */
    function mixFolder(entry) {
        var job = working('Mixing ' + shownName(entry));
        fetch('/api/mix?path=' + encodeURIComponent(entry.path) + '&job=' + job)
            .then(function (response) { return response.ok ? response.json() : null; })
            .then(function (made) {
                if (!stillWorking(job)) { return; }
                doneWorking();
                if (!made || !made.mix) { toast('This music could not be mixed'); return; }
                playMix(made);
                toast(made.title + ' · ' + made.tracks.length + ' tracks, mixed');
            })
            .catch(function () {
                if (!stillWorking(job)) { return; }
                doneWorking();
                toast('This music could not be mixed');
            });
    }

    /** What the server says it is doing for a long request, in words. */
    var WORKING_STAGES = {
        scanning: function (step) { return 'Looking through the music library' + (step.done ? ' (' + step.done + ' tracks so far)' : '') + '…'; },
        choosing: function () { return 'Choosing the music…'; },
        listing: function () { return 'Gathering the tracks…'; },
        tempos: function (step) { return 'Finding the tempos: ' + step.done + ' of ' + step.total; },
        done: function () { return 'Starting…'; }
    };

    /**
     * Says, until the answer comes, that a long request is being worked on
     * and how far it has got; Back stops waiting, and its answer is let go.
     * The id the request is to carry.
     */
    function working(title) {
        stopWaiting();
        var job = 'j' + Date.now().toString(36) + Math.floor(Math.random() * 1e6).toString(36);
        var began = Date.now();
        state.waiting = { path: 'job:' + job, timer: null };
        ask(title, [{ label: 'Stop waiting', run: stopWaiting }]);
        el['dialog-title'].textContent = title + ' — starting…';
        function poll() {
            if (!stillWorking(job)) { return; }
            fetch('/api/progress-of?id=' + job)
                .then(function (response) { return response.ok ? response.json() : null; })
                .then(function (step) {
                    if (!stillWorking(job)) { return; }
                    var seconds = Math.round((Date.now() - began) / 1000);
                    var words = step && WORKING_STAGES[step.stage] ? WORKING_STAGES[step.stage](step) : 'Working…';
                    el['dialog-title'].textContent = title + ' — ' + words + ' (' + seconds + ' s)';
                })
                .catch(function () {})
                .then(function () {
                    if (stillWorking(job)) { state.waiting.timer = setTimeout(poll, 1000); }
                });
        }
        state.waiting.timer = setTimeout(poll, 500);
        return job;
    }

    function stillWorking(job) {
        return !!state.waiting && state.waiting.path === 'job:' + job;
    }

    function doneWorking() {
        stopWaiting();
    }

    /** In a mix, the next or previous track is a place in the stream. */
    function mixStep(delta) {
        var timing = music.timing;
        var part = mixPart(timing, music.audio);
        var index = timing.parts.indexOf(part);
        var target = delta < 0 && trackTime(music.audio, timing) - part.offset > 3 ? part : timing.parts[index + delta];
        if (!target) { if (delta > 0 && timing.complete) { stopLibraryMusic(); } return; }
        music.audio.currentTime = target.start + 0.1;
        timing.elapsed = target.start + 0.1;
        if (timing.since !== null) { timing.since = Date.now(); }
        nowTime();
    }

    function playTracks(tracks, index) {
        if (!music) {
            var audio = pageAudio();
            music = { audio: audio, tracks: [], index: 0, failures: 0 };
            audio.addEventListener('ended', function () {
                if (music && music.audio === audio && music.live) {
                    stopLibraryMusic();
                    toast('The station stopped sending');
                    return;
                }
                if (music && music.audio === audio && music.timing && !music.timing.done) {
                    music.timing.done = true;
                    musicStep(1, true);
                }
            });
            audio.addEventListener('error', function () {
                // A station that stops is not skipped for the next: what to hear instead is the listener's to say.
                if (music && music.audio === audio && music.live) {
                    stopLibraryMusic();
                    toast('The station stopped sending');
                    return;
                }
                // One that will not play is skipped; a run of them stops.
                if (music && music.audio === audio && ++music.failures < 5) { musicStep(1, true); }
                else { stopLibraryMusic(); toast('This music cannot be played'); }
            });
            audio.addEventListener('playing', function () { if (music) { music.failures = 0; } nowPlaying(); });
            audio.addEventListener('pause', nowPlaying);
            audio.addEventListener('timeupdate', nowTime);
            // The television's player may not tell the time as it plays: it is looked at itself.
            music.clock = setInterval(nowTime, 500);
        }
        var started = !music.tracks.length;
        music.live = !!(tracks[index] && tracks[index].live);
        music.tracks = tracks;
        music.index = index;
        playTrack();
        if (started && state.folder) { show(state.folder, true); }
    }

    function playTrack() {
        var track = music.tracks[music.index];
        clearInterval(music.titles);
        if (track.live) {
            // As it plays now: no length, no clock of its own, nothing to prepare.
            music.audio.src = '/radio/stream?id=' + encodeURIComponent(track.id);
            music.timing = null;
            var listening = music.audio.play();
            if (listening && listening.catch) { listening.catch(function () { }); }
            refreshAwake();
            track.now = '';
            var playing = music;
            followStation(playing);
            music.titles = setInterval(function () { followStation(playing); }, STATION_TITLE_MS);
            nowPlaying();
            if (state.musicView) { showMusicView(); }
            return;
        }
        music.audio.src = trackSource('path=' + encodeURIComponent(track.path), '/media?path=' + encodeURIComponent(track.path));
        var following = music.tracks[music.index + 1];
        if (following) { prepareTrack('path=' + encodeURIComponent(following.path)); }
        music.timing = trackClock('path=' + encodeURIComponent(track.path));
        var playing = music.audio.play();
        if (playing && playing.catch) { playing.catch(function () { }); }
        clockRuns(music.timing, true);
        refreshAwake();
        music.lyrics = null;
        nowPlaying();
        if (state.musicView) { showMusicView(); }
    }

    /** The next or previous track; at the end of the list, the music stops. */
    function musicStep(delta, byItself) {
        if (!music) { return; }
        if (music.timing && music.timing.mix) { mixStep(delta); return; }
        // A station goes round its folder's others.
        // A station has no next one: the arrows do nothing on it.
        if (music.live) { return; }
        // Back to the start of this one first, as players do, unless it has only just begun.
        if (delta < 0 && trackTime(music.audio, music.timing) > 3) { playTrack(); return; }
        var next = music.index + delta;
        if (next >= music.tracks.length) {
            if (byItself) { stopLibraryMusic(); return; }
            next = 0;
        }
        music.index = Math.max(0, next);
        playTrack();
    }

    function musicToggle() {
        if (!music) { return; }
        // A station paused goes on from what it plays now, not from where it was.
        if (music.live && music.audio.paused) { playTrack(); return; }
        if (music.audio.paused) {
            var playing = music.audio.play();
            if (playing && playing.catch) { playing.catch(function () { }); }
            clockRuns(music.timing, true);
        } else {
            music.audio.pause();
            clockRuns(music.timing, false);
        }
        refreshAwake();
    }

    function stopLibraryMusic() {
        if (!music) { return; }
        var audio = music.audio;
        clearInterval(music.clock);
        clearInterval(music.partsPoll);
        clearInterval(music.titles);
        music = null;
        setTimeout(function () { dropAudio(audio); }, 0);
        refreshAwake();
        audio.pause();
        audio.removeAttribute('src');
        audio.load();
        el['now-playing'].hidden = true;
        if (state.musicView) { closeMusicView(); }
        if (state.folder) { show(state.folder, true); }
        setTimeout(updateScrollers, 0);
    }

    var ART_RETRY_MS = 4000;
    var ART_TRIES = 6;

    /**
     * An album's picture, hidden until it is there. A cover not there yet may
     * be being looked up, so it is asked for again a few times while it is
     * still the one to show.
     */
    function showArt(image, art) {
        image.dataset.art = art;
        image.style.visibility = 'hidden';
        image.onload = function () { image.style.visibility = ''; };
        var tries = 0;
        image.onerror = function () {
            if (++tries >= ART_TRIES) { return; }
            setTimeout(function () {
                if (image.dataset.art === art) { image.src = art + (art.indexOf('?') < 0 ? '?' : '&') + 'again=' + tries; }
            }, ART_RETRY_MS);
        };
        image.src = art;
    }

    function nowPlaying() {
        if (!music) { return; }
        var track = music.tracks[music.index];
        var wasHidden = el['now-playing'].hidden;
        el['now-playing'].hidden = false;
        el['now-playing'].classList.toggle('paused', music.audio.paused);
        el['now-title'].textContent = track.title;
        stepKeys(track);
        if (track.live) {
            el['now-where'].textContent = track.now ? '♪  ' + track.now : 'Radio';
            driftText(track);
            if (el['now-art'].dataset.art !== track.art) { showArt(el['now-art'], track.art); }
            nowTime();
            if (wasHidden) { setTimeout(updateScrollers, 0); }
            return;
        }
        el['now-where'].textContent = track.folder.split('/').slice(1).join('  ›  ')
            + ((music.total || music.tracks.length) > 1
                ? '   ·   ' + (music.index + 1) + ' of ' + (music.total || music.tracks.length) : '');
        if (el['now-art'].dataset.art !== track.art) { showArt(el['now-art'], track.art); }
        nowTime();
        if (wasHidden) { setTimeout(updateScrollers, 0); }
    }

    function nowTime() {
        if (!music) { return; }
        var audio = music.audio;
        if (music.timing && music.timing.mix && music.timing.parts.length) {
            // The track the mix has reached: shown, with its words, as it comes.
            var index = music.timing.parts.indexOf(mixPart(music.timing, audio));
            if (index >= 0 && index !== music.index) {
                music.index = index;
                music.lyrics = null;
                nowPlaying();
                if (state.musicView) { showMusicView(); }
            }
        }
        if (music.live) {
            el['now-time'].textContent = audio.paused ? 'Paused' : 'Live';
            if (state.musicView) { el['mv-time'].textContent = el['now-time'].textContent; el['mv-bar-fill'].style.width = '0'; }
            return;
        }
        if (trackOver(audio, music.timing)) { musicStep(1, true); return; }
        var now = trackTime(audio, music.timing);
        var length = trackLength(audio, music.timing);
        var text = clock(now) + (length ? ' / ' + clock(length) : '');
        el['now-time'].textContent = text;
        if (state.musicView) {
            el['mv-time'].textContent = text;
            el['mv-bar-fill'].style.width = length ? Math.min(100, 100 * now / length) + '%' : '0';
            followLyrics();
        }
    }

    // -- now playing, full screen, with the words -----------------------------------

    var LYRICS_RETRY_MS = 3000;

    function openMusicView() {
        if (!music) { return; }
        state.musicView = true;
        el['music-view'].hidden = false;
        openLayer();
        showMusicView();
        wakeMusicView();
    }

    function closeMusicView() {
        state.musicView = false;
        clearTimeout(dimTimer);
        stopEffect();
        el['music-view'].classList.remove('dimmed');
        el['music-view'].hidden = true;
        keepAwake(false);
        releaseLayer();
    }

    function showMusicView() {
        var track = music.tracks[music.index];
        showArt(el['mv-art'], track.art);
        el['mv-title'].textContent = track.title;
        driftText(track);
        if (track.live) {
            el['mv-where'].textContent = track.line || 'Radio';
            // No words to follow: what the station says it plays, large, in their place.
            lyricsNote(track.now ? '♪  ' + track.now : 'Live radio');
            keepAwake(!music.audio.paused);
            nowTime();
            return;
        }
        el['mv-where'].textContent = track.folder.split('/').slice(1).join('  ›  ');
        // Words follow the music: the screen stays on while they do.
        keepAwake(!music.audio.paused);
        lyricsFor(music, music.index, 0);
        nowTime();
    }

    function lyricsFor(playing, index, tries) {
        var track = playing.tracks[index];
        if (tries === 0) { lyricsNote('Looking for the words…'); }
        // The track's own length: in a mix the player's is the whole stream's.
        var duration = Math.round(trackLength(playing.audio, playing.timing) || 0);
        fetch('/api/lyrics?path=' + encodeURIComponent(track.path) + '&duration=' + duration)
            .then(function (response) { return response.ok ? response.json() : { looking: false }; })
            .then(function (found) {
                if (music !== playing || playing.index !== index || !state.musicView) { return; }
                if (found.looking) {
                    if (tries < 10) { setTimeout(function () { lyricsFor(playing, index, tries + 1); }, LYRICS_RETRY_MS); }
                    return;
                }
                playing.lyrics = found;
                drawLyrics(found);
                tvLog('lyrics: ' + (found.synced ? found.synced.length : 0) + ' timed lines, plain ' + !!found.plain
                    + ', at ' + Math.round(trackTime(playing.audio, playing.timing)) + ' s of ' + duration);
                setTimeout(function () {
                    if (music !== playing || playing.lyrics !== found) { return; }
                    tvLog('lyrics 15 s on: player at ' + Math.round(playing.audio.currentTime || 0) + ' s, own clock at '
                        + Math.round(trackTime(playing.audio, playing.timing)) + ' s of '
                        + Math.round(trackLength(playing.audio, playing.timing)) + ', line '
                        + found.shown + ' lit, box ' + el['mv-lyrics'].clientHeight + ' px high, scrolled '
                        + el['mv-lyrics'].scrollTop + ' of ' + el['mv-lyrics'].scrollHeight);
                }, 15000);
            })
            .catch(function () { lyricsNote('The words could not be fetched'); });
    }

    function lyricsNote(text) {
        el['mv-lyrics'].innerHTML = '';
        var note = document.createElement('div');
        note.className = 'note';
        note.textContent = text;
        el['mv-lyrics'].appendChild(note);
    }

    function drawLyrics(found) {
        var box = el['mv-lyrics'];
        if (found.instrumental) { lyricsNote('Instrumental'); return; }
        if (!(found.synced && found.synced.length) && !found.plain) { lyricsNote('No words found for this one'); return; }
        box.innerHTML = '';
        var pad = document.createElement('div');
        pad.className = 'pad';
        box.appendChild(pad);
        if (found.synced && found.synced.length) {
            found.synced.forEach(function (line) {
                var node = document.createElement('div');
                node.className = 'line';
                node.textContent = line.text || '♪';
                box.appendChild(node);
            });
        } else {
            var text = document.createElement('div');
            text.textContent = found.plain;
            box.appendChild(text);
        }
        box.appendChild(pad.cloneNode());
        box.scrollTop = 0;
        followLyrics();
    }

    /** The line being sung lit, and kept in the middle; words without times moved along with the music. */
    function followLyrics() {
        var found = music && music.lyrics;
        if (!found) { return; }
        var box = el['mv-lyrics'];
        var now = trackTime(music.audio, music.timing);
        if (!found.synced || !found.synced.length) {
            var length = trackLength(music.audio, music.timing);
            if (found.plain && length) {
                box.scrollTop = (box.scrollHeight - box.clientHeight) * Math.min(1, now / length);
            }
            return;
        }
        var current = -1;
        for (var i = 0; i < found.synced.length && found.synced[i].t <= now + 0.2; i++) { current = i; }
        if (current === found.shown) { return; }
        found.shown = current;
        var lines = el['mv-lyrics'].querySelectorAll('.line');
        for (var j = 0; j < lines.length; j++) { lines[j].classList.toggle('now', j === current); }
        var line = lines[Math.max(0, current)];
        if (line) {
            // Measured from the box itself, whatever it sits in.
            box.scrollTop = line.offsetTop - box.offsetTop - box.clientHeight / 2 + line.offsetHeight / 2;
        }
    }

    // -- now playing, dimmed ------------------------------------------------------------

    var DIM_AFTER_MS = 10000;
    var DIMMER_STORE = 'aurora.tv.musicDimmer';
    /** What Up steps through: lit, dark, and dark with ripples or flames behind the title. */
    var DIMMER_MODES = ['off', 'dark', 'ripples', 'flames'];
    var DIMMER_SAYS = {
        off: 'The screen stays lit while music plays',
        dark: 'The screen dims while music plays',
        ripples: 'The screen dims to water while music plays',
        flames: 'The screen dims to a fire while music plays'
    };
    var dimTimer = null;

    /** How the screen dims while music plays: dark unless changed with Up, remembered on this television. */
    function dimmerMode() {
        var mode = null;
        try { mode = localStorage.getItem(DIMMER_STORE); } catch (ignored) { /* the default, then */ }
        return DIMMER_MODES.indexOf(mode) >= 0 ? mode : 'dark';
    }

    function dimmerOn() {
        return dimmerMode() !== 'off';
    }

    function musicViewDimmed() {
        return el['music-view'].classList.contains('dimmed');
    }

    /** Full light now, and dimmed again after a while without a key, when the dimmer is on. */
    function wakeMusicView() {
        el['music-view'].classList.remove('dimmed');
        clearTimeout(dimTimer);
        stopEffect();
        if (!state.musicView || !dimmerOn()) { return; }
        dimTimer = setTimeout(function () {
            if (!state.musicView) { return; }
            el['music-view'].classList.add('dimmed');
            startEffect(dimmerMode());
        }, DIM_AFTER_MS);
    }

    function stepDimmer() {
        var mode = DIMMER_MODES[(DIMMER_MODES.indexOf(dimmerMode()) + 1) % DIMMER_MODES.length];
        try { localStorage.setItem(DIMMER_STORE, mode); } catch (ignored) { /* kept for this visit only */ }
        toast(DIMMER_SAYS[mode]);
        wakeMusicView();
    }

    // -- the dimmed screen's water and fire -----------------------------------------------
    //
    // Both are worked out on a picture of 160 by 90 and stretched to the screen,
    // a few thousand sums a frame, which even a television does twenty times a
    // second; the stretching softens them as water and fire are soft.

    var FX_W = 160, FX_H = 90, FX_FRAME_MS = 50, FLAME_COOLING = 11;
    var fx = null;

    function startEffect(mode) {
        stopEffect();
        if (mode !== 'ripples' && mode !== 'flames') { return; }
        var canvas = el['mv-fx'];
        var context = canvas.getContext && canvas.getContext('2d');
        if (!context) { return; }
        var picture = context.createImageData(FX_W, FX_H);
        var run = { mode: mode, context: context, picture: picture, last: 0, frame: 0, timer: null };
        if (mode === 'ripples') {
            run.now = new Int16Array(FX_W * FX_H);
            run.before = new Int16Array(FX_W * FX_H);
            run.nextDrop = 0;
        } else {
            // Rows below the picture, where the fire is fed, kept out of sight.
            run.heat = new Uint8Array(FX_W * (FX_H + 4));
            run.feed = new Float32Array(FX_W);
            run.palette = flamePalette();
        }
        fx = run;
        el['music-view'].classList.add('fx');
        effectFrame(run);
    }

    function stopEffect() {
        if (fx) { clearTimeout(fx.timer); fx = null; }
        el['music-view'].classList.remove('fx');
    }

    function effectFrame(run) {
        if (fx !== run) { return; }
        if (run.mode === 'ripples') { ripplesStep(run); } else { flamesStep(run); }
        run.context.putImageData(run.picture, 0, 0);
        run.frame++;
        run.timer = setTimeout(function () { effectFrame(run); }, FX_FRAME_MS);
    }

    /** Drops on water: each point the mean of its neighbours a moment ago, less where it was, slowly calming. */
    function ripplesStep(run) {
        var w = FX_W, h = FX_H, now = run.now, before = run.before, pixels = run.picture.data;
        if (run.frame >= run.nextDrop) {
            var x = 3 + Math.floor(Math.random() * (w - 6)), y = 3 + Math.floor(Math.random() * (h - 6));
            var depth = 600 + Math.floor(Math.random() * 900);
            for (var dy = -1; dy <= 1; dy++) {
                for (var dx = -1; dx <= 1; dx++) { now[(y + dy) * w + x + dx] = dx || dy ? depth >> 1 : depth; }
            }
            // Now and then a few drops close together, as a shower.
            run.nextDrop = run.frame + (Math.random() < 0.3 ? 3 : 10 + Math.floor(Math.random() * 40));
        }
        var next = before;
        for (var row = 1; row < h - 1; row++) {
            var i = row * w + 1;
            for (var col = 1; col < w - 1; col++, i++) {
                var value = ((now[i - 1] + now[i + 1] + now[i - w] + now[i + w]) >> 1) - next[i];
                next[i] = value - (value >> 5);
            }
        }
        run.before = now;
        run.now = next;
        for (var y2 = 0, p = 0, j = 0; y2 < h; y2++) {
            // Deep water, a little lighter below; the light caught where the surface slopes.
            var depthShade = 4 + (y2 * 8 / h);
            for (var x2 = 0; x2 < w; x2++, j++, p += 4) {
                var slope = x2 > 0 && x2 < w - 1 ? next[j - 1] - next[j + 1] : 0;
                if (y2 > 0 && y2 < h - 1) { slope += next[j - w] - next[j + w]; }
                var light = slope > 0 ? slope >> 3 : slope >> 4;
                pixels[p] = 2 + light * 0.45;
                pixels[p + 1] = depthShade + 4 + light * 0.8;
                pixels[p + 2] = depthShade * 2 + 8 + light;
                pixels[p + 3] = 255;
            }
        }
    }

    /** Fire: each point the mean of the heat just below it, cooling a little at random as it rises. */
    function flamesStep(run) {
        var w = FX_W, rows = FX_H + 4, heat = run.heat, feed = run.feed;
        // The embers along the bottom wander slowly, so the flames rise and fall in tongues.
        for (var x = 0; x < w; x++) {
            feed[x] += (Math.random() - 0.5) * 0.3;
            feed[x] = feed[x] < 0.2 ? 0.2 : feed[x] > 1 ? 1 : feed[x];
        }
        var base = (rows - 1) * w, under = base - w;
        for (var x1 = 0; x1 < w; x1++) {
            var near = (feed[x1 > 0 ? x1 - 1 : x1] + feed[x1] * 2 + feed[x1 < w - 1 ? x1 + 1 : x1]) / 4;
            heat[base + x1] = heat[under + x1] = 255 * near;
        }
        for (var row = 0; row < rows - 2; row++) {
            var i = row * w;
            for (var col = 0; col < w; col++, i++) {
                var below = i + w;
                var sum = heat[below] * 2 + heat[col > 0 ? below - 1 : below] + heat[col < w - 1 ? below + 1 : below]
                    + heat[below + w] * 2;
                var value = sum / 6 - Math.random() * FLAME_COOLING;
                heat[i] = value > 0 ? value : 0;
            }
        }
        var pixels = run.picture.data, palette = run.palette;
        for (var j = 0, p = 0; j < FX_W * FX_H; j++, p += 4) {
            var c = heat[j] * 3;
            pixels[p] = palette[c];
            pixels[p + 1] = palette[c + 1];
            pixels[p + 2] = palette[c + 2];
            pixels[p + 3] = 255;
        }
    }

    /** From nothing through deep red and orange to a pale yellow, for heat 0 to 255. */
    function flamePalette() {
        var colours = new Uint8Array(256 * 3);
        for (var i = 0; i < 256; i++) {
            var t = i / 255;
            colours[i * 3] = Math.min(255, Math.round(t * 2.2 * 255));
            colours[i * 3 + 1] = Math.max(0, Math.min(255, Math.round((t * 2.2 - 0.8) * 255)));
            colours[i * 3 + 2] = Math.max(0, Math.min(255, Math.round((t * 2.2 - 1.7) * 200)));
        }
        return colours;
    }

    /** What drifts about the dimmed screen: the title, and what a station says it plays or where the track is. */
    function driftText(track) {
        el['mv-drift-title'].textContent = track.title;
        el['mv-drift-where'].textContent = track.live
            ? (track.now ? '♪  ' + track.now : track.line || 'Radio')
            : track.folder.split('/').slice(1).join('  ›  ');
    }

    function musicViewKey(code) {
        // A key on the dimmed screen only brings the light back: OK does not pause, Back does not close.
        if (musicViewDimmed()) { wakeMusicView(); return; }
        wakeMusicView();
        switch (code) {
            case KEY.ENTER: case KEY.SPACE: case KEY.PLAY: case KEY.PAUSE: case KEY.PLAY_PAUSE:
                musicToggle();
                keepAwake(music && !music.audio.paused);
                break;
            case KEY.RIGHT: case KEY.FAST_FORWARD: musicStep(1, false); break;
            case KEY.LEFT: case KEY.REWIND: musicStep(-1, false); break;
            case KEY.UP: stepDimmer(); break;
            case KEY.CHANNEL_UP: el['mv-lyrics'].scrollTop -= el['mv-lyrics'].clientHeight / 3; break;
            case KEY.DOWN:
                // A station has no words to scroll: Down keeps it among your stations, or lets it go.
                if (music && music.live) { keepStation(music.tracks[music.index], !music.tracks[music.index].kept); break; }
                el['mv-lyrics'].scrollTop += el['mv-lyrics'].clientHeight / 3;
                break;
            case KEY.CHANNEL_DOWN: el['mv-lyrics'].scrollTop += el['mv-lyrics'].clientHeight / 3; break;
            case KEY.STOP: stopLibraryMusic(); break;
            default: if (isBack(code)) { closeMusicView(); }
        }
    }

    /** The media keys work on the music while the library is shown. */
    function musicKey(code, entry) {
        if (!music) { return false; }
        switch (code) {
            case KEY.PAUSE: case KEY.PLAY_PAUSE: musicToggle(); return true;
            case KEY.PLAY:
                if (entry && (entry.type === 'track' || entry.type === 'station')) { return false; }
                if (music.audio.paused) { musicToggle(); }
                return true;
            case KEY.FAST_FORWARD: musicStep(1, false); return true;
            case KEY.REWIND: musicStep(-1, false); return true;
            case KEY.STOP: stopLibraryMusic(); return true;
            default: return false;
        }
    }

    // -- the slideshow's music -------------------------------------------------------

    var MUSIC_VOLUME = 0.8;
    var MUSIC_FADE_MS = 1500;

    /**
     * The soundtrack's tracks, shuffled, played one after another while the
     * slideshow runs: those chosen to suit its photographs, where the server
     * chooses, which may take it a little while.
     */
    function startMusic(viewing) {
        var forSlideshow = viewing.source && viewing.source.path
            ? '?for=' + encodeURIComponent(viewing.source.path) : '';
        // Where the player plays the server's mixes, the music is one, as a DJ would play it.
        var asMix = mixesPlay() ? (forSlideshow ? '&' : '?') + 'mix=1' : '';
        fetch('/api/soundtrack' + forSlideshow + asMix)
            .then(function (response) { return response.json(); })
            .then(function (list) {
                if (state.viewing !== viewing) { return; }
                if (list.mix && list.parts && list.parts.length) { slideshowMix(viewing, list); return; }
                var tracks = (list.tracks || []).slice();
                if (!tracks.length) {
                    // Still being looked through the first time: ask again shortly.
                    if (!list.complete) { setTimeout(function () { startMusic(viewing); }, 2000); } else { musicArrived(viewing); }
                    return;
                }
                for (var i = tracks.length - 1; i > 0; i--) {
                    var j = Math.floor(Math.random() * (i + 1));
                    var swap = tracks[i]; tracks[i] = tracks[j]; tracks[j] = swap;
                }
                var audio = pageAudio();
                viewing.music = { audio: audio, tracks: tracks, index: -1, failures: 0, mood: list.mood };
                photoKeys(viewing);
                audio.addEventListener('ended', function () {
                    tvLog('slideshow track ended');
                    var music = viewing.music;
                    if (music && music.timing && !music.timing.done) { music.timing.done = true; nextTrack(viewing); }
                });
                // Where the player says nothing, the track's own clock tells when it is over.
                viewing.music.poll = setInterval(function () {
                    var music = viewing.music;
                    if (music && music.audio === audio && trackOver(audio, music.timing)) {
                        tvLog('slideshow track over by its own clock');
                        nextTrack(viewing);
                    }
                }, 1000);
                audio.addEventListener('pause', function () { tvLog('slideshow music paused'); });
                audio.addEventListener('stalled', function () { tvLog('slideshow music stalled'); });
                audio.addEventListener('error', function () {
                    tvLog('slideshow track failed: ' + (audio.error ? 'code ' + audio.error.code : 'no error'));
                    // One that will not play is skipped; a run of them stops the music.
                    if (viewing.music && ++viewing.music.failures < 5) { nextTrack(viewing); }
                });
                audio.addEventListener('playing', function () {
                    musicArrived(viewing);
                    if (viewing.music) { viewing.music.failures = 0; }
                });
                if (!viewing.playing) { musicArrived(viewing); }
                nextTrack(viewing);
            })
            .catch(function () { musicArrived(viewing); });
    }

    /**
     * A slideshow's music as a mix: one stream, each track running into the
     * next; the track playing named as it comes, a new mix when it ends.
     */
    function slideshowMix(viewing, list) {
        var audio = pageAudio();
        var timing = { mix: list.mix, parts: list.parts, complete: true, elapsed: 0, since: null, reported: false, done: false };
        viewing.music = { audio: audio, tracks: list.parts.map(function (part) { return part.track; }), index: -1,
            failures: 0, mood: list.mood, timing: timing, mix: list.mix };
        photoKeys(viewing);
        var music = viewing.music;
        audio.addEventListener('ended', function () {
            if (viewing.music !== music) { return; }
            tvLog('slideshow mix ended');
            stopMusic(viewing);
            if (state.viewing === viewing) { startMusic(viewing); }
        });
        audio.addEventListener('error', function () {
            if (viewing.music !== music) { return; }
            tvLog('slideshow mix failed: ' + (audio.error ? 'code ' + audio.error.code : 'no error'));
            stopMusic(viewing);
        });
        audio.addEventListener('playing', function () {
            tvLog('slideshow mix playing at ' + audio.currentTime.toFixed(1) + ' s');
            musicArrived(viewing);
        });
        if (!viewing.playing) { musicArrived(viewing); }
        // The track the mix has reached, named as it comes.
        music.poll = setInterval(function () {
            if (viewing.music !== music) { return; }
            var index = music.timing.parts.indexOf(mixPart(music.timing, audio));
            if (index >= 0 && index !== music.index) {
                music.index = index;
                caption('♪  ' + trackName(music.tracks[index]) + (index === 0 && music.mood ? '   ·   ' + music.mood : ''), false);
            }
        }, 1000);
        audio.src = '/mix/' + list.mix + '/index.m3u8';
        audio.volume = 0;
        tvLog('slideshow mix of ' + list.parts.length + ' tracks' + (viewing.playing ? '' : ' (slideshow paused)'));
        if (viewing.playing && !viewing.musicHeld) {
            var playing = audio.play();
            if (playing && playing.catch) { playing.catch(function (e) { tvLog('slideshow mix would not play: ' + (e && e.name)); }); }
            clockRuns(timing, true);
        }
        refreshAwake();
        fadeMusic(viewing, MUSIC_VOLUME);
    }

    /** Back to the track before; in a mix, the part before the one playing. */
    function previousTrack(viewing) {
        var music = viewing.music;
        if (!music || music.index < 1) { return; }
        if (music.mix) {
            music.audio.currentTime = music.timing.parts[music.index - 1].start;
            return;
        }
        music.index -= 2;
        nextTrack(viewing);
    }

    function nextTrack(viewing) {
        var music = viewing.music;
        if (!music || state.viewing !== viewing) { return; }
        if (music.mix) {
            // In a mix, the next track is a place further on in the stream.
            var next = music.timing.parts[music.index + 1];
            if (next) { music.audio.currentTime = next.start; }
            return;
        }
        music.index = (music.index + 1) % music.tracks.length;
        var track = music.tracks[music.index];
        music.audio.src = trackSource('track=' + encodeURIComponent(track), '/soundtrack?track=' + encodeURIComponent(track));
        prepareTrack('track=' + encodeURIComponent(music.tracks[(music.index + 1) % music.tracks.length]));
        music.timing = trackClock('track=' + encodeURIComponent(track));
        music.audio.volume = 0;
        tvLog('slideshow track ' + (music.index + 1) + ' of ' + music.tracks.length + (viewing.playing ? '' : ' (slideshow paused)'));
        if (viewing.playing && !viewing.musicHeld) {
            var playing = music.audio.play();
            if (playing && playing.catch) { playing.catch(function (e) { tvLog('slideshow track would not play: ' + (e && e.name) + ' ' + (e && e.message)); }); }
            clockRuns(music.timing, true);
        }
        refreshAwake();
        fadeMusic(viewing, MUSIC_VOLUME);
        // The first says what the music was chosen for.
        caption('♪  ' + trackName(track) + (music.index === 0 && music.mood ? '   ·   ' + music.mood : ''), false);
    }

    /** "Song — Artist" from "Artist/Album/03 - Song.mp3". */
    function trackName(track) {
        var parts = track.split('/');
        var song = parts[parts.length - 1].replace(/\.[^.]+$/, '').replace(/^\d{1,3}[\s.\-_]+/, '');
        return parts.length > 1 ? song + '  —  ' + parts[0] : song;
    }

    function fadeMusic(viewing, to, then) {
        var music = viewing.music;
        if (!music) { return; }
        clearInterval(music.fade);
        var from = music.audio.volume;
        var started = Date.now();
        music.fade = setInterval(function () {
            var done = Math.min(1, (Date.now() - started) / MUSIC_FADE_MS);
            try { music.audio.volume = from + (to - from) * done; } catch (ignored) { /* a volume not set */ }
            if (done >= 1) {
                clearInterval(music.fade);
                if (then) { then(); }
            }
        }, 50);
    }

    /** The music follows the slideshow: paused with it, playing on with it, unless it was held with Down. */
    function musicFollows(viewing) {
        var music = viewing.music;
        if (!music) { return; }
        if (viewing.playing && !viewing.musicHeld && music.audio.paused && music.audio.src) {
            tvLog('slideshow music on again at ' + music.audio.currentTime.toFixed(1) + ' s');
            var playing = music.audio.play();
            if (playing && playing.catch) { playing.catch(function () { }); }
            clockRuns(music.timing, true);
            refreshAwake();
            fadeMusic(viewing, MUSIC_VOLUME);
        } else if ((!viewing.playing || viewing.musicHeld) && !music.audio.paused) {
            tvLog('slideshow music held at ' + music.audio.currentTime.toFixed(1) + ' s');
            clockRuns(music.timing, false);
            fadeMusic(viewing, 0, function () { music.audio.pause(); refreshAwake(); });
        }
    }

    /** Down: the music stops for a while, to talk over the photographs, and plays on again; they go on moving. */
    function holdMusic(viewing) {
        if (!viewing.music) { return; }
        viewing.musicHeld = !viewing.musicHeld;
        musicFollows(viewing);
        photoKeys(viewing);
        caption(viewing.musicHeld ? '♪  Music paused · Down to play it again'
            : viewing.playing ? '♪  Music playing' : '♪  The music plays when the slideshow does', false);
    }

    /** @param fadeMs how long the music takes to fade out; the usual when not given */
    function stopMusic(viewing, fadeMs) {
        musicArrived(viewing);
        var music = viewing.music;
        if (!music) { return; }
        var fading = fadeMs || MUSIC_FADE_MS;
        viewing.music = null;
        clearInterval(music.fade);
        clearInterval(music.poll);
        var audio = music.audio;
        var from = audio.volume;
        var started = Date.now();
        var fade = setInterval(function () {
            var done = Math.min(1, (Date.now() - started) / fading);
            try { audio.volume = from * (1 - done); } catch (ignored) { /* a volume not set */ }
            if (done >= 1) {
                clearInterval(fade);
                audio.pause();
                audio.removeAttribute('src');
                audio.load();
                dropAudio(audio);
                refreshAwake();
            }
        }, 50);
    }

    /**
     * @param photos  paths of the photographs so far
     * @param playing whether they move on by themselves
     * @param source  where more come from, for a slideshow still being gathered
     */
    function openPhotos(photos, index, playing, source) {
        state.viewing = {
            photos: photos, index: index, playing: playing, source: source, front: 'a',
            token: 0, timer: null, captionTimer: null, ahead: [],
            seconds: (state.folder && state.folder.slideshowSeconds) || 8
        };
        el.photos.hidden = false;
        openLayer();
        keepAwake(playing);
        photoKeys(state.viewing);
        if (photos.length) { showPhoto(); } else { caption('Gathering the photographs…', true); }
    }

    function closePhotos() {
        var viewing = state.viewing;
        if (!viewing) { return; }
        clearTimeout(viewing.timer);
        clearTimeout(viewing.captionTimer);
        clearTimeout(viewing.aboutTimer);
        stopMusic(viewing);
        keepAwake(false);
        state.viewing = null;
        el.photos.hidden = true;
        el.photos.classList.remove('ending', 'paused');
        ['photo-a', 'photo-b'].forEach(function (id) {
            el[id].onload = el[id].onerror = null;
            el[id].classList.remove('shown');
            el[id].removeAttribute('src');
        });
        el['photo-caption'].classList.remove('visible');
        el['photo-about'].classList.remove('visible');
        releaseLayer();
        // Back in the folder, on the photograph last looked at.
        if (viewing.folder === (state.folder && state.folder.path) && viewing.photos.length) {
            var shown = viewing.photos[viewing.index];
            state.folder.entries.forEach(function (item, i) { if (item.path === shown) { focus(i, true); } });
        }
    }

    function morePhotos() {
        var viewing = state.viewing;
        var source = viewing && viewing.source;
        if (!source || source.complete || source.fetching) { return; }
        source.fetching = true;
        fetch((source.search ? '/api/photo-search?' + (source.topic ? 'topic=' : 'q=') + encodeURIComponent(source.search)
            : '/api/photos?path=' + encodeURIComponent(source.path))
            + (source.order !== undefined ? '&order=' + source.order : '') + '&from=' + source.next)
            .then(function (response) {
                // A topic made again meanwhile is no longer offered: nothing found, said so below.
                return response.status === 404 ? { photos: [], next: 0, complete: true, gone: true } : response.json();
            })
            .then(function (page) {
                if (state.viewing !== viewing) { return; }
                source.fetching = false;
                if (page.gone) {
                    closePhotos();
                    toast('That slideshow is no longer offered; the list has changed');
                    if (state.folder) { load(state.folder.path, true); }
                    return;
                }
                var first = !viewing.photos.length;
                viewing.photos = viewing.photos.concat(page.photos || []);
                source.next = page.next;
                source.complete = !!page.complete;
                if (first && viewing.photos.length) { showPhoto(); }
                if (!viewing.photos.length && !source.complete) {
                    // Put in the order they were taken only once all are found.
                    caption('Gathering the photographs… ' + (page.found || 0) + ' found', true);
                }
                if (!source.complete) {
                    // More are being found: ask again soon, at once while they keep coming.
                    setTimeout(morePhotos, page.photos && page.photos.length ? 0 : PHOTO_RETRY_MS);
                } else if (!viewing.photos.length) {
                    closePhotos();
                    toast(source.search ? 'No photographs match "' + source.search + '" · '
                        + (page.labelled || 0) + ' are labelled so far' : 'There are no photographs here');
                }
            })
            .catch(function () {
                if (state.viewing !== viewing) { return; }
                source.fetching = false;
                setTimeout(morePhotos, PHOTO_RETRY_MS);
            });
    }

    function showPhoto() {
        var viewing = state.viewing;
        if (!viewing || !viewing.photos.length) { return; }
        var path = viewing.photos[viewing.index];
        var current = el['photo-' + viewing.front];
        var next = el[viewing.front === 'a' ? 'photo-b' : 'photo-a'];
        var token = ++viewing.token;
        clearTimeout(viewing.timer);
        var url = photoUrl(path);
        var shown = false;
        next.onload = function () {
            if (shown || state.viewing !== viewing || token !== viewing.token) { return; }
            shown = true;
            next.classList.add('shown');
            current.classList.remove('shown');
            viewing.front = next === el['photo-a'] ? 'a' : 'b';
            // A slideshow names a folder as it comes to it; stepping through, each says where it is.
            var folder = photoFolder(viewing, viewing.index);
            if (!viewing.playing || folder !== viewing.shownFolder) {
                var text = viewing.playing ? folder : photoCaption(viewing);
                if (text) { caption(text, false); }
            }
            viewing.shownFolder = folder;
            about(viewing, path, token, 0);
            fetchAhead(viewing);
            schedule(viewing);
        };
        next.onerror = function () {
            if (state.viewing !== viewing || token !== viewing.token) { return; }
            caption(photoCaption(viewing) + ' — cannot be shown', false);
            schedule(viewing);
        };
        el['photo-about'].classList.remove('visible');
        if (next.getAttribute('src') === url && next.complete && next.naturalWidth > 0) {
            // Already there, as the one before is when stepping back: it does not load again.
            setTimeout(next.onload, 0);
            return;
        }
        // The same address again, after it failed, would not be asked for afresh.
        next.src = next.getAttribute('src') === url ? url + '&again=' + token : url;
    }

    /** How often, and how many times, a line still being written is asked for again. */
    var ABOUT_RETRY_MS = 3000;
    var ABOUT_TRIES = 20;

    /** When and where the photograph on show was taken, and a line about it, in the corner. */
    function about(viewing, path, token, tries) {
        fetch('/api/photo-info?path=' + encodeURIComponent(path))
            .then(function (response) { return response.ok ? response.json() : null; })
            .then(function (info) {
                if (!info || state.viewing !== viewing || token !== viewing.token) { return; }
                el['photo-what'].textContent = info.description || '';
                el['photo-where'].textContent = info.place || '';
                el['photo-when'].textContent = info.taken ? takenText(info.taken) : '';
                el['photo-about'].classList.toggle('visible',
                    !!(info.description || info.place || info.taken));
                if (info.describing && tries < ABOUT_TRIES) {
                    viewing.aboutTimer = setTimeout(function () {
                        about(viewing, path, token, tries + 1);
                    }, ABOUT_RETRY_MS);
                }
            })
            .catch(function () { /* the corner stays empty */ });
    }

    function takenText(millis) {
        var date = new Date(millis);
        var day = date.toLocaleDateString('en-GB', { day: 'numeric', month: 'long', year: 'numeric' });
        var time = date.toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit' });
        return day + ', ' + time;
    }

    /** The folder a photograph is in, by name: never its file's name. */
    function photoFolder(viewing, index) {
        var parts = viewing.photos[index].split('/');
        return parts.length > 1 ? parts[parts.length - 2] : '';
    }

    function photoCaption(viewing) {
        var where = photoFolder(viewing, viewing.index);
        var count = viewing.source && !viewing.source.complete ? '' : (viewing.index + 1) + ' of ' + viewing.photos.length;
        return [where, count].filter(Boolean).join('  ·  ');
    }

    /** The next ones, fetched while this one is on show so that each follows at once. */
    function fetchAhead(viewing) {
        viewing.ahead = [];
        for (var k = 1; k <= PHOTOS_AHEAD && k < viewing.photos.length; k++) {
            var image = new Image();
            var ahead = viewing.photos[(viewing.index + k) % viewing.photos.length];
            image.src = photoUrl(ahead);
            viewing.ahead.push(image);
            // Its line starts being written now, to be ready when it is shown.
            fetch('/api/photo-info?path=' + encodeURIComponent(ahead)).catch(function () { });
        }
        if (viewing.source && viewing.index > viewing.photos.length - 50) { morePhotos(); }
    }

    /**
     * Asks the television app to keep the screen saver off while a slideshow
     * moves on by itself; a paused or closed one lets it come back.
     */
    var screenSaverOn = true;
    // Samsung's televisions start their screen saver even when told not to, unless
    // video with sound plays, as a film does: a black one whose sound is silence,
    // behind everything, plays while the screen should stay on and no music does.
    var awakeVideo = null;
    function awakeVideoPlays(playing) {
        if (!IN_APP) { return; }
        if (awakeVideo && playing === !awakeVideo.paused) { return; }
        if (!awakeVideo) {
            if (!playing) { return; }
            awakeVideo = document.createElement('video');
            // Its sound is silence: a muted video does not count either.
            awakeVideo.loop = true;
            awakeVideo.setAttribute('playsinline', '');
            awakeVideo.style.cssText = 'position:fixed;left:0;top:0;width:100%;height:100%;opacity:0.01;pointer-events:none;z-index:-1';
            awakeVideo.src = '/tv/keepawake.mp4';
            document.body.appendChild(awakeVideo);
        }
        if (playing) {
            var started = awakeVideo.play();
            if (started && started.then) {
                started.then(function () { tvLog('the keep-awake video plays'); },
                    function (e) { tvLog('the keep-awake video would not play: ' + (e && e.name) + ' ' + (e && e.message)); });
            }
        } else {
            awakeVideo.pause();
        }
    }

    function keepAwake(awake) {
        if (!IN_APP || screenSaverOn === !awake) { return; }
        screenSaverOn = !awake;
        refreshAwake();
        tvLog('asking for the screen saver ' + (screenSaverOn ? 'on' : 'off'));
        window.parent.postMessage({ aurora: 'screensaver', on: screenSaverOn }, '*');
    }

    function schedule(viewing) {
        keepAwake(viewing.playing);
        clearTimeout(viewing.timer);
        if (viewing.playing) {
            viewing.timer = setTimeout(function () { stepPhoto(1); }, viewing.seconds * 1000);
        }
    }

    function stepPhoto(delta) {
        var viewing = state.viewing;
        if (!viewing || !viewing.photos.length) { return; }
        var count = viewing.photos.length;
        var gathering = viewing.source && !viewing.source.complete;
        if (gathering && delta > 0 && viewing.index === count - 1) {
            // At the end of what is found so far: wait for more rather than start over.
            morePhotos();
            schedule(viewing);
            return;
        }
        if (viewing.playing && delta > 0 && viewing.index === count - 1) {
            endSlideshow(viewing);
            return;
        }
        var index = viewing.index + delta;
        if (index < 0 || index >= count) {
            // No going round: back from the first would be at the last, where the slideshow ends.
            caption((index < 0 ? 'The first photograph' : 'The last photograph') + '   ·   ' + photoCaption(viewing), false);
            schedule(viewing);
            return;
        }
        viewing.index = index;
        showPhoto();
    }

    /** How long the end of a slideshow takes: the last photograph and the music fading away. */
    var SLIDESHOW_END_MS = 3000;

    /**
     * Every photograph shown: the last fades to black and the music with it,
     * then the folder is back. Back or Stop meanwhile closes it at once.
     */
    function endSlideshow(viewing) {
        if (viewing.ending) { return; }
        viewing.ending = true;
        viewing.playing = false;
        clearTimeout(viewing.timer);
        clearTimeout(viewing.captionTimer);
        el.photos.classList.add('ending');
        photoKeys(viewing);
        ['photo-a', 'photo-b'].forEach(function (id) { el[id].classList.remove('shown'); });
        el['photo-caption'].classList.remove('visible');
        el['photo-about'].classList.remove('visible');
        stopMusic(viewing, SLIDESHOW_END_MS);
        viewing.timer = setTimeout(function () {
            if (state.viewing === viewing) { closePhotos(); }
        }, SLIDESHOW_END_MS + 300);
    }

    function caption(text, lasting) {
        var viewing = state.viewing;
        var box = el['photo-caption'];
        box.textContent = text;
        box.classList.add('visible');
        if (!viewing) { return; }
        clearTimeout(viewing.captionTimer);
        if (!lasting) {
            viewing.captionTimer = setTimeout(function () { box.classList.remove('visible'); }, PHOTO_CAPTION_MS);
        }
    }

    /** Paused, the keys in a thin line along the bottom; moving on by itself, nothing in the way. */
    function photoKeys(viewing) {
        var paused = !!viewing && !viewing.playing && !viewing.ending;
        el.photos.classList.toggle('paused', paused);
        if (!paused) { return; }
        var keys = [['OK', 'Play'], ['◀ ▶', 'Previous / next']];
        if (viewing.music) {
            keys.push(['▼', viewing.musicHeld ? 'Music on' : 'Music off']);
            keys.push(['CH ▲▼', 'Track']);
        }
        keys.push(['Back', 'Close']);
        var line = el['photo-keys'];
        line.textContent = '';
        keys.forEach(function (key) {
            var span = document.createElement('span');
            var name = document.createElement('b');
            name.textContent = key[0];
            span.appendChild(name);
            span.appendChild(document.createTextNode(key[1]));
            line.appendChild(span);
        });
    }

    /** The arrows' names, for the television's report of what was pressed. */
    var ARROWS = { 37: 'Left', 38: 'Up', 39: 'Right', 40: 'Down' };

    /**
     * The photographs' keys: Left and Right step through them, OK pauses and plays
     * the slideshow, Down the music alone, the channel keys skip a track.
     * @param repeated a key held down, sent again: the pauses are not toggled back by it
     */
    function photoKey(code, repeated) {
        var viewing = state.viewing;
        if (ARROWS[code]) {
            tvLog('photos: ' + ARROWS[code] + (repeated ? ' (held)' : '') + (viewing.ending ? ' while ending' : ''));
        }
        if (viewing.ending) {
            // Ending: only leaving, at once, is left to do.
            if (code === KEY.STOP || isBack(code)) { closePhotos(); }
            return;
        }
        var toggles = code === KEY.ENTER || code === KEY.SPACE || code === KEY.DOWN
            || code === KEY.PLAY_PAUSE;
        if (repeated && toggles) { return; }
        switch (code) {
            case KEY.RIGHT: case KEY.FAST_FORWARD: case KEY.PAGE_DOWN: stepPhoto(1); break;
            case KEY.LEFT: case KEY.REWIND: case KEY.PAGE_UP: stepPhoto(-1); break;
            case KEY.ENTER: case KEY.SPACE: case KEY.PLAY: case KEY.PAUSE: case KEY.PLAY_PAUSE:
                viewing.playing = code === KEY.PLAY ? true : code === KEY.PAUSE ? false : !viewing.playing;
                // Paused, it says what is being looked at, and what is playing.
                caption(viewing.playing ? 'Slideshow, every ' + viewing.seconds + ' s'
                    : 'Paused' + (viewing.photos.length ? '   ·   ' + photoCaption(viewing) : '')
                        + (viewing.music && viewing.music.index >= 0
                            ? '   ♪  ' + trackName(viewing.music.tracks[viewing.music.index]) : ''), false);
                schedule(viewing);
                musicFollows(viewing);
                photoKeys(viewing);
                break;
            case KEY.DOWN:
                if (viewing.music) { holdMusic(viewing); break; }
                if (viewing.photos.length) { caption(photoCaption(viewing), false); }
                break;
            case KEY.CHANNEL_UP:
                if (viewing.music) { nextTrack(viewing); }
                break;
            case KEY.CHANNEL_DOWN:
                if (viewing.music) { previousTrack(viewing); }
                break;
            case KEY.STOP: closePhotos(); break;
            default: if (isBack(code)) { closePhotos(); }
        }
    }

    el.photos.addEventListener('click', function (event) {
        event.stopPropagation();
        if (state.viewing && state.viewing.ending) { return; }
        stepPhoto(1);
    });

    // -- one video after another ------------------------------------------------------

    /** How long before a video ends the next is named, in a corner: Back then stops instead. */
    var UP_NEXT_SECONDS = 5;

    /** The videos below a row of a listing, in the listing's order. */
    function videosAfter(folder, index) {
        return folder.entries.slice(index + 1).filter(function (entry) { return entry.type === 'video'; });
    }

    function videosBefore(folder, index) {
        return folder.entries.slice(0, index).filter(function (entry) { return entry.type === 'video'; });
    }

    /**
     * Every video in a folder and the folders in it, in the order the library
     * shows them (a season's folder after the one before it), then plays them.
     */
    function playAll(folder, fromUnwatched) {
        toast('Gathering the videos in "' + folder.name + '"…');
        collectVideos(folder.path, 0).then(function (videos) {
            if (fromUnwatched) {
                var first = videos.findIndex(function (video) { return !video.watched; });
                videos = first < 0 ? [] : videos.slice(first);
            }
            if (!videos.length) {
                toast(fromUnwatched ? 'Everything in "' + folder.name + '" was watched' : 'No videos in "' + folder.name + '"');
                return;
            }
            state.queue = videos;
            state.played = [];
            state.lastEntry = null;
            state.carryFrom = null;   // all of it is in the queue already
            playNext();
        }).catch(function () { toast('The server is not answering'); });
    }

    /**
     * Goes on with a series at the episode the server says comes next, from
     * where it stopped, and on through the rest of the series.
     */
    function continueSeries(entry) {
        // A film from Continue watching: itself alone, from where it stopped.
        if (!entry.series) {
            state.queue = [];
            state.played = [];
            state.lastEntry = null;
            state.carryFrom = null;
            playVideo(entry.next, true);
            return;
        }
        toast('Continuing "' + entry.seriesTitle + '"…');
        collectVideos(entry.series, 0).then(function (videos) {
            var at = videos.findIndex(function (video) { return video.path === entry.next.path; });
            if (at < 0) {
                toast('That episode is no longer there');
                load(state.folder.path, true);
                return;
            }
            // Going on with a series: those after it already watched are not seen again.
            state.queue = videos.slice(at).filter(function (video, i) { return i === 0 || !video.watched; });
            state.played = videos.slice(0, at);
            state.lastEntry = null;
            state.carryFrom = null;   // all of it is in the queue already
            playNext();
        }).catch(function () { toast('The server is not answering'); });
    }

    var MAX_FOLDER_DEPTH = 6;
    var LISTING_RETRY_MILLIS = 700;

    function collectVideos(path, depth) {
        return listing(path, 20).then(function (folder) {
            var parts = folder.entries.map(function (entry) {
                if (entry.type === 'video') { return Promise.resolve([entry]); }
                if (entry.type === 'dir' && depth < MAX_FOLDER_DEPTH) { return collectVideos(entry.path, depth + 1); }
                return Promise.resolve([]);
            });
            return Promise.all(parts).then(function (lists) { return [].concat.apply([], lists); });
        });
    }

    /** A folder's listing, asked for again while a slow share is still being read. */
    function listing(path, attempts) {
        return fetch('/api/ls?path=' + encodeURIComponent(path))
            .then(function (response) { return response.json(); })
            .then(function (folder) {
                if (folder.loading && attempts > 1) {
                    return new Promise(function (resolve) { setTimeout(resolve, LISTING_RETRY_MILLIS); })
                        .then(function () { return listing(path, attempts - 1); });
                }
                return { entries: folder.entries || [] };
            });
    }

    /** Starts the first video of the queue that the television can play, or convert. */
    function playNext() {
        // The one that just let go is now the one before.
        if (state.lastEntry) { state.played.push(state.lastEntry); state.lastEntry = null; }
        while (state.queue.length) {
            var entry = state.queue.shift();
            if (entry.tvReady === false && !entry.convertible) { continue; }
            if (entry.tvReady === false) { convert(entry); return; }
            var where = stoppedIn(entry);
            // Left near its end: the next one, unless it is the last.
            if (where === 'end' && state.queue.length) {
                state.played.push(entry);
                toast('"' + entry.title + '" was nearly over: on to the next');
                continue;
            }
            play(entry, where === 'start' ? 0 : entry.resume.position);
            return;
        }
    }

    /** "Season 2", "S02", "2. řada", "Staffel 3", "2": a folder that is one season of a series. */
    var SEASON_NAME = /(?:^|[^\p{L}])(?:(?:season|series|serie|série|saison|staffel|temporada|stagione|sezona|sezóna|řada)[\s._-]*|s)\d{1,2}(?!\d)|(?:^|\s)\d{1,2}\.?\s*(?:řada|serie|série|season|staffel)|^\s*\d{1,2}\s*$/iu;

    function isSeason(name) {
        return SEASON_NAME.test(name || '');
    }

    /**
     * The videos of the season after the one just finished: the next folder
     * beside it that is a season too; none at the last, or outside a series.
     */
    function nextSeason(path) {
        return fetch('/api/ls?path=' + encodeURIComponent(path))
            .then(function (response) { return response.json(); })
            .then(function (season) {
                if (season.parent === null || season.parent === undefined) { return null; }
                return listing(season.parent, 20).then(function (series) {
                    var at = series.entries.findIndex(function (entry) { return entry.path === path; });
                    var next = at < 0 ? null : series.entries.slice(at + 1).find(function (entry) {
                        return entry.type === 'dir';
                    });
                    if (!next || !isSeason(next.name)) { return null; }
                    return collectVideos(next.path, 0).then(function (videos) {
                        return videos.length ? { path: next.path, name: next.title || next.name, videos: videos } : null;
                    });
                });
            })
            .catch(function () { return null; });
    }

    /** At the end of a video the next one starts at once; it was named in a corner in the last seconds. */
    function offerNext() {
        if (!state.queue.length && state.carryFrom) {
            // The season is done: the next one carries on, from its first episode.
            var finished = state.carryFrom;
            state.carryFrom = null;
            nextSeason(finished).then(function (season) {
                if (!season || state.playing || state.queue.length) { return; }
                tvLog('series: on into ' + season.path);
                state.queue = season.videos;
                state.carryFrom = season.path;
                toast(season.name);
                playNext();
            });
            return;
        }
        playNext();
    }

    /** Near the end, what follows, quietly over the picture; nothing when nothing does. */
    function showUpNext(left) {
        var next = state.queue[0];
        var shown = left > 0 && left <= UP_NEXT_SECONDS && (next || state.carryFrom);
        el['up-next'].hidden = !shown;
        if (shown) {
            el['up-next'].textContent = 'Up next: ' + (next ? shownName(next) : 'the next season') + '  ·  Back stops';
        }
    }

    // -- converting ------------------------------------------------------------------

    /**
     * Starts or joins the conversion of a video, then plays it: from the live
     * stream as soon as there is one, or — in a browser that cannot play a
     * stream — from the finished file.
     */
    function convert(entry) {
        fetch('/api/convert', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: entry.path })
        })
            .then(function (response) { return response.json(); })
            .then(function (status) {
                if (status.error) { toast(status.error); return; }
                wait(entry, status);
            })
            .catch(function () { toast('The server is not answering'); });
    }

    function wait(entry, status) {
        if (status.state === 'failed') {
            stopWaiting();
            toast('Could not convert "' + entry.title + '": ' + status.reason);
            load(state.path, true);
            return;
        }
        if (status.state === 'done' && status.media) {
            stopWaiting();
            var converted = {
                // A stream-only result is the original, watched; progress
                // belongs to the original's path.
                type: 'video', title: entry.title, path: status.result || entry.path, media: status.media,
                duration: status.duration, resume: entry.resume, subtitles: null
            };
            load(state.path, true);
            if (converted.resume && converted.resume.position >= RESUME_WORTH_ASKING_SECONDS) {
                ask(converted.title, [
                    { label: 'Resume from ' + clock(converted.resume.position), run: function () { play(converted, converted.resume.position); } },
                    { label: 'Start from the beginning', run: function () { play(converted, 0); } }
                ]);
            } else {
                play(converted, 0);
            }
            return;
        }
        if (playsHls && status.stream && !state.playing) {
            stopWaiting();
            var live = {
                type: 'video', title: entry.title, path: entry.path, media: status.stream,
                duration: status.duration, subtitles: status.subtitles, subtitleTracks: status.subtitleTracks,
                live: true, source: entry
            };
            var encoded = (status.duration || 0) * status.progress;
            var from = entry.resume && entry.resume.position < encoded - 30 ? entry.resume.position : 0;
            play(live, from);
            return;
        }
        if (!state.waiting || state.waiting.path !== entry.path) {
            stopWaiting();
            state.waiting = { path: entry.path, timer: null };
            ask(entry.title, [{ label: 'Stop waiting (the conversion carries on)', run: stopWaiting }]);
        }
        el['dialog-title'].textContent = entry.title + ' — ' + conversionLabel({ conversion: status, convertible: true });
        state.waiting.timer = setTimeout(function () {
            fetch('/api/convert?path=' + encodeURIComponent(entry.path))
                .then(function (response) { return response.json(); })
                .then(function (next) {
                    if (!state.waiting || state.waiting.path !== entry.path) { return; }
                    if (next.error) { stopWaiting(); toast(next.error); return; }
                    wait(entry, next);
                })
                .catch(function () {
                    if (state.waiting && state.waiting.path === entry.path) { wait(entry, status); }
                });
        }, 2000);
    }

    function stopWaiting() {
        if (!state.waiting) { return; }
        clearTimeout(state.waiting.timer);
        state.waiting = null;
        if (state.dialog) { closeDialog(); }
    }

    // -- the resume question ----------------------------------------------------------

    function ask(title, options, onCancel) {
        openLayer();
        state.dialog = { options: options, focus: 0, onCancel: onCancel };
        el['dialog-title'].textContent = title;
        el['dialog-options'].innerHTML = '';
        options.forEach(function (option, index) {
            var node = document.createElement('div');
            node.className = 'option' + (index === 0 ? ' focused' : '');
            node.textContent = option.label;
            node.addEventListener('click', function () { closeDialog(); option.run(); });
            node.addEventListener('mousemove', function (event) {
                if (!pointerMoved(event) || !state.dialog) { return; }
                state.dialog.focus = index;
                Array.prototype.forEach.call(el['dialog-options'].children, function (other, i) {
                    other.classList.toggle('focused', i === index);
                });
            });
            el['dialog-options'].appendChild(node);
        });
        el.dialog.hidden = false;
    }

    function closeDialog() {
        state.dialog = null;
        el.dialog.hidden = true;
        releaseLayer();
    }

    /** Back on a dialog: closed, and told so when it wants to be. */
    function cancelDialog() {
        var onCancel = state.dialog && state.dialog.onCancel;
        closeDialog();
        if (onCancel) { onCancel(); }
    }

    function dialogKey(code) {
        var dialog = state.dialog;
        if (code === KEY.UP || code === KEY.DOWN) {
            dialog.focus = (dialog.focus + (code === KEY.DOWN ? 1 : dialog.options.length - 1)) % dialog.options.length;
            Array.prototype.forEach.call(el['dialog-options'].children, function (node, index) {
                node.classList.toggle('focused', index === dialog.focus);
            });
        } else if (code === KEY.ENTER) {
            var option = dialog.options[dialog.focus];
            closeDialog();
            option.run();
        } else if (isBack(code) || code === KEY.LEFT) {
            cancelDialog();
        }
    }

    // -- the player -----------------------------------------------------------------

    var video = el.video;
    var overlayTimer = null;

    // Which opening of a video is the current one. A listener of an earlier one,
    // that never got as far as its video, must not act on the next.
    var opening = 0;

    // Where in the video the file being played begins: the television is sent
    // files that start where it should, and its player's clock starts at 0 in each.
    var base = 0;
    var START_ANSWERS_MILLIS = 8000;

    /** Where in the video the picture is, or is about to be. */
    function whereItIs() {
        return recovery.loading ? recovery.lastTime : base + video.currentTime;
    }

    /**
     * Points the player at a video, each time as if for the first: what it was
     * at is shut down, and the address is a new one. A television's player left
     * at an address it is stuck on stays stuck there, however often it is
     * given the same one again.
     *
     * The television's player reads every file from its beginning, whatever it is
     * told: its clock jumps and the picture does not. So the server is asked for
     * a file that begins at the position, at the keyframe by it; past "after",
     * when that is given. Elsewhere the player is moved.
     */
    function openSource(entry, position, shown, after) {
        var mine = ++opening;
        base = 0;
        recovery.loading = position > 0;
        recovery.lastTime = position;
        recovery.lastMoved = Date.now();
        recovery.steadyFrom = position;
        if (video.getAttribute('src')) {
            video.pause();
            video.removeAttribute('src');
            video.load();
        }
        function current() { return opening === mine && state.playing === entry; }
        if (!(position > 0) || entry.live || !ON_TELEVISION) {
            openFile(entry, position, null, shown, current);
            return;
        }
        var answered = false;
        function answer(run) {
            if (answered || !current()) { return; }
            answered = true;
            run();
        }
        function failed(why) {
            answer(function () { reopenAfterDrop(why) || giveUp(entry); });
        }
        setTimeout(function () { failed('did not hear where to start'); }, START_ANSWERS_MILLIS);
        fetch(entry.media.replace('/media?', '/api/start?') + '&at=' + position.toFixed(3)
                + (after !== undefined ? '&after=' + after.toFixed(3) : '')).then(function (response) {
            if (!response.ok) { throw new Error('HTTP ' + response.status); }
            return response.json();
        }).then(function (found) {
            answer(function () { openFile(entry, position, found.start, shown, current); });
        }, function (error) {
            failed('could not ask where to start (' + (error && error.message || error) + ')');
        });
    }

    /** Opens the file: one that begins at "start", or else the whole, moved to the position. */
    function openFile(entry, position, start, shown, current) {
        var cut = typeof start === 'number';
        base = cut ? start : 0;
        if (cut) { recovery.lastTime = recovery.steadyFrom = start; }
        // Off before they go: a track removed while showing leaves its line on screen.
        showSubtitles(-1);
        while (video.firstChild) { video.removeChild(video.firstChild); }
        subtitleSources(entry).forEach(function (source, index) {
            var track = document.createElement('track');
            track.kind = 'subtitles';
            track.src = source.src + (cut ? '&from=' + start : '');
            track.label = source.label;
            if (index === shown) { track.default = true; }
            video.appendChild(track);
        });
        // A converting stream's address is left alone: its playlist names its segments beside it.
        var media = entry.live ? entry.media
            : entry.media + (entry.media.indexOf('?') < 0 ? '?' : '&') + 'opening=' + Date.now() + '-' + opening;
        var moves = !cut && position > 0;
        // Where the player is moved, the place is named twice: in the address, and once it can play.
        video.src = media + (cut ? '&from=' + start : '')
            + (moves && !entry.live ? '#t=' + position.toFixed(1) : '');
        video.addEventListener('loadedmetadata', function back() {
            video.removeEventListener('loadedmetadata', back);
            if (!current()) { return; }
            if (moves && Math.abs(video.currentTime - position) > 2) { video.currentTime = position; }
            showSubtitles(shown);
            chooseAudioLanguage();
            var tracks = video.audioTracks;
            tvLog(tracks ? 'audio tracks: ' + tracks.length : 'audio tracks: the television offers no choice');
        });
        if (position > 0) {
            video.addEventListener('playing', function arrived() {
                video.removeEventListener('playing', arrived);
                if (!current()) { return; }
                tvLog('opened at ' + clock(position) + (cut ? ', a file beginning at ' + clock(start) : '')
                    + ': playing from ' + clock(base + video.currentTime));
                if (moves && Math.abs(video.currentTime - position) > 3) { video.currentTime = position; }
            });
        }
        var started = video.play();
        if (started && started.catch) { started.catch(function () { /* the error event reports it */ }); }
    }

    function play(entry, from) {
        // A film is not watched to music.
        if (musicPlaying()) { music.audio.pause(); }
        openLayer();
        state.playing = entry;
        state.lastReported = from;
        el['overlay-title'].textContent = entry.title;
        el.player.hidden = false;
        el.player.classList.remove('pointing');
        freshRecovery(from);
        openSource(entry, from, subtitleToShow(subtitleSources(entry)));
        flash();
    }

    /** How long the film runs: a live stream's own length grows while it converts. */
    function lengthOf(entry) {
        if (entry && entry.live && entry.duration) { return entry.duration; }
        return isFinite(video.duration) && video.duration > 0 ? base + video.duration : (entry && entry.duration) || 0;
    }

    var reportsFailing = false;

    /**
     * Tells the server where the video is. Only on the way out (leaving) is
     * the request asked to outlive the page: this television never gives back
     * its small allowance for those, and once it ran out every report, the
     * end of an episode too, was refused unseen until the app started again.
     */
    function report(position, leaving) {
        var entry = state.playing;
        var length = lengthOf(entry);
        if (!entry || length <= 0) { return; }
        state.lastReported = position;
        var body = JSON.stringify({ path: entry.path, position: position, duration: length });
        function send(keepalive) {
            var request = { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: body };
            if (keepalive) { request.keepalive = true; }
            return fetch('/api/progress', request).then(function (response) {
                if (!response.ok) { throw new Error('HTTP ' + response.status); }
            });
        }
        (leaving ? send(true).catch(function () { return send(false); }) : send(false)).then(function () {
            if (reportsFailing) { reportsFailing = false; tvLog('the position reaches the server again'); }
        }, function (error) {
            // Said once a run, in the log: the next report carries the position anyway.
            if (!reportsFailing) { reportsFailing = true; tvLog('the position did not reach the server: ' + (error && error.message || error)); }
        });
    }

    /** Lets the video go: finished, stopped (the queue with it), or skipped (keepQueue). */
    function stop(finished, keepQueue) {
        if (!state.playing) { return; }
        if (!finished && !keepQueue) { state.queue = []; state.carryFrom = null; }
        clearTimeout(seeking.timer);
        clearTimeout(seeking.check);
        var at = seeking.target !== null ? seeking.target : whereItIs();
        seeking.target = null;
        report(finished ? lengthOf(state.playing) : at, true);
        state.lastEntry = state.playing;
        state.playing = null;
        opening++;
        el['up-next'].hidden = true;
        freshRecovery(0);
        el.overlay.classList.remove('paused');
        video.pause();
        video.removeAttribute('src');
        video.load();
        el.player.hidden = true;
        releaseLayer();
        // The listing now has a new resume point or a watched mark to show.
        setTimeout(function () { load(state.path, true); }, 300);
    }

    // -- picking up after a dropped connection ------------------------------------------
    //
    // A moment without the network (the server's Wi-Fi changing access point,
    // the NAS away for a second) leaves the television's player stuck, or
    // failed. The page notices and opens the video again where it had got to,
    // a few times with growing pauses, before it gives up. A stream still
    // converting is left out: it may wait for the next segment for a while.

    var STALL_SECONDS = 12;
    // Each try waits this much longer: opening again starts the file from its
    // beginning, which a slow connection may not get through in the first time.
    var STALL_LONGER_SECONDS = 6;
    var REOPEN_DELAYS_SECONDS = [1, 3, 5, 10, 20, 30];
    var STEADY_AGAIN_SECONDS = 30;
    var STUCK_STEP_SECONDS = 3;
    var recovery = freshRecoveryState(0);

    function freshRecoveryState(from) {
        return {
            lastTime: from || 0,   // where the picture last was
            lastMoved: Date.now(), // when it last moved on, or was paused
            attempts: 0,           // reopenings since it last ran steadily
            steadyFrom: -1,        // where the last reopening started
            played: false,         // whether the video ran at all
            waiting: false,        // a reopening is due
            loading: false,        // reopened, not running yet: its time reads 0
            timer: null
        };
    }

    function freshRecovery(from) {
        clearTimeout(recovery.timer);
        recovery = freshRecoveryState(from);
    }

    function shownSubtitle() {
        var tracks = video.textTracks;
        for (var i = 0; tracks && i < tracks.length; i++) {
            if (tracks[i].mode === 'showing') { return i; }
        }
        return -1;
    }

    /** Opens the playing video again where it had got to; false once the tries are used up. */
    function reopenAfterDrop(why) {
        var entry = state.playing;
        if (!entry || recovery.waiting) { return true; }
        if (recovery.attempts >= REOPEN_DELAYS_SECONDS.length) { return false; }
        var position = video.currentTime > 0 ? whereItIs() : recovery.lastTime;
        // Stuck again where the last opening started: it may not go on from that very
        // point, so the next try starts a little further each time.
        if (recovery.attempts > 0 && Math.abs(position - recovery.steadyFrom) < 1) {
            position += STUCK_STEP_SECONDS * recovery.attempts;
        }
        var delay = REOPEN_DELAYS_SECONDS[recovery.attempts++];
        var subtitle = shownSubtitle();
        recovery.waiting = true;
        tvLog('playback ' + why + '; opening it again at ' + clock(position) + ' in ' + delay + ' s (try ' + recovery.attempts + ')');
        if (recovery.attempts === 1) { toast('The connection dropped: picking up again…'); }
        recovery.timer = setTimeout(function () {
            recovery.waiting = false;
            if (state.playing !== entry) { return; }
            // It may have come back by itself meanwhile.
            if (!recovery.loading && !video.paused && Math.abs(whereItIs() - position) > 0.5) {
                tvLog('playback came back by itself at ' + clock(whereItIs()));
                recovery.lastTime = whereItIs();
                recovery.lastMoved = Date.now();
                return;
            }
            openSource(entry, position, subtitle);
        }, delay * 1000);
        return true;
    }

    /** A jump the player did not make: the video is opened again where it was asked to be. */
    function openAt(entry, position, why) {
        tvLog('seek ' + why + '; opening it again there');
        openSource(entry, position, shownSubtitle());
    }

    /** The tries are used up: stopped where it was, not opened over and over. */
    function giveUp(entry) {
        var at = recovery.lastTime;
        tvLog('playback stuck at ' + clock(at) + '; giving up');
        stop(false);
        toast('"' + entry.title + '" would not play on from ' + clock(at));
    }

    // Playing, not paused, and the picture has not moved on for a while.
    setInterval(function () {
        var entry = state.playing;
        if (!entry || entry.live || recovery.waiting) { return; }
        var now = Date.now();
        var length = lengthOf(entry);
        var nearTheEnd = length > 0 && whereItIs() >= length - 2;
        // One without a file yet reads as paused: it is waited for all the same.
        var paused = video.paused && !!video.getAttribute('src');
        if (paused || !recovery.loading && (video.ended || nearTheEnd
                || Math.abs(whereItIs() - recovery.lastTime) > 0.1)) {
            recovery.lastTime = whereItIs();
            recovery.lastMoved = now;
            if (recovery.attempts > 0 && !paused
                    && whereItIs() - recovery.steadyFrom >= STEADY_AGAIN_SECONDS) {
                recovery.attempts = 0;
            }
            return;
        }
        var patience = STALL_SECONDS + STALL_LONGER_SECONDS * recovery.attempts;
        if (now - recovery.lastMoved >= patience * 1000 && !reopenAfterDrop('stuck at ' + clock(recovery.lastTime))) {
            giveUp(entry);
        }
    }, 2000);

    // The television's player may stop telling the time as it plays: where the
    // video is gets looked at by the clock as well.
    setInterval(function () {
        if (!state.playing || recovery.loading || recovery.waiting || video.paused) { return; }
        if (Math.abs(whereItIs() - state.lastReported) >= PROGRESS_INTERVAL_SECONDS) { report(whereItIs()); }
    }, 2000);

    video.addEventListener('playing', function () {
        recovery.played = true;
        if (recovery.loading) {
            recovery.loading = false;
            recovery.lastMoved = Date.now();
        }
    });

    // The pointer stays out of the picture: it shows while it moves, with
    // the title and the bar, and goes again once it has been still a while.
    var pointerTimer = null;
    var POINTER_HIDES_AFTER_MILLIS = 3000;

    function showPointer() {
        el.player.classList.add('pointing');
        clearTimeout(pointerTimer);
        pointerTimer = setTimeout(function () { el.player.classList.remove('pointing'); }, POINTER_HIDES_AFTER_MILLIS);
    }

    el.player.addEventListener('mousemove', function (event) {
        if (state.playing && pointerMoved(event)) {
            showPointer();
            flash();
        }
    });
    // Where the arrows drive the pointer they never reach the page: a click
    // on the picture, which is OK there, pauses and resumes.
    el.player.addEventListener('click', function () {
        if (state.playing) { togglePause(); }
    });

    // -- scrolling the list with a pointer ------------------------------------------

    function revealNeighbours(index) {
        var rows = el.list.children;
        [index - 1, index + 1].forEach(function (i) {
            if (rows[i]) { rows[i].scrollIntoView({ block: 'nearest' }); }
        });
    }

    var scrolling = null;
    var SCROLL_STEP_PIXELS = 12;

    function updateScrollers() {
        var list = el.list;
        document.getElementById('scroll-up').hidden = list.scrollTop <= 0;
        document.getElementById('scroll-down').hidden = list.scrollTop + list.clientHeight >= list.scrollHeight - 1;
    }

    function stopScrolling() {
        clearInterval(scrolling);
        scrolling = null;
    }

    [['scroll-up', -1], ['scroll-down', 1]].forEach(function (pair) {
        var node = document.getElementById(pair[0]);
        // Pointing keeps it moving; a click turns a page.
        node.addEventListener('mouseenter', function () {
            stopScrolling();
            scrolling = setInterval(function () {
                el.list.scrollTop += pair[1] * SCROLL_STEP_PIXELS;
                updateScrollers();
                if (node.hidden) { stopScrolling(); }
            }, 30);
        });
        node.addEventListener('mouseleave', stopScrolling);
        node.addEventListener('click', function () {
            el.list.scrollTop += pair[1] * el.list.clientHeight * 0.8;
            updateScrollers();
        });
    });
    el.list.addEventListener('scroll', updateScrollers);
    window.addEventListener('resize', updateScrollers);

    function flash() {
        el.overlay.classList.add('visible');
        clearTimeout(overlayTimer);
        overlayTimer = setTimeout(function () {
            if (!video.paused) { el.overlay.classList.remove('visible'); }
        }, 4000);
    }

    // A jump is gathered while the keys are pressed and made once, when they
    // stop: the television's player takes one seek at a time, and a press
    // while it is still seeking can leave it where it was.
    var SEEK_SETTLES_MILLIS = 600;
    // How long the player has to get there before the video is opened again at that point.
    var SEEK_ARRIVES_MILLIS = 5000;
    var seeking = { target: null, timer: null, check: null };

    function seek(delta) {
        // A live stream can be sought only as far as it is converted, which
        // is what the video element's seekable range says.
        var end = video.seekable && video.seekable.length ? video.seekable.end(video.seekable.length - 1) : video.duration;
        // Where files are sent from the place asked for, all of the video can be.
        end = ON_TELEVISION && !(state.playing && state.playing.live) ? lengthOf(state.playing) : base + end;
        if (!isFinite(end) || !(end > 0)) { return; }
        var from = seeking.target !== null ? seeking.target : whereItIs();
        seeking.target = Math.max(0, Math.min(end - 1, from + delta));
        showTime(seeking.target);
        clearTimeout(seeking.timer);
        seeking.timer = setTimeout(jump, SEEK_SETTLES_MILLIS);
        flash();
    }

    function jump() {
        var entry = state.playing;
        var target = seeking.target;
        seeking.target = null;
        if (!entry || target === null) { return; }
        var from = whereItIs();
        if (ON_TELEVISION && !entry.live) {
            // The television's player says it moved and plays on where it was: it is
            // sent a file that begins there instead, the way it starts at a resume point.
            tvLog('seek: ' + clock(from) + ' to ' + clock(target) + ' by opening it again there');
            if (target > from) { openSource(entry, target, shownSubtitle(), from); } else { openSource(entry, target, shownSubtitle()); }
            return;
        }
        video.currentTime = target;
        clearTimeout(seeking.check);
        seeking.check = setTimeout(function () {
            if (state.playing !== entry || seeking.target !== null) { return; }
            var at = video.currentTime;
            tvLog('seek: ' + clock(from) + ' to ' + clock(target) + '; at ' + clock(at) + ' after '
                + SEEK_ARRIVES_MILLIS / 1000 + ' s (seeking: ' + video.seeking + ', ready: ' + video.readyState + ')');
            // Still seeking, or somewhere else: opened again where it was asked to be.
            if (video.seeking || Math.abs(at - target) > SEEK_ARRIVES_MILLIS / 1000 + 3) {
                openAt(entry, target, 'did not get to ' + clock(target));
            }
        }, SEEK_ARRIVES_MILLIS);
    }

    /** The bar and the time, at a position the video may not be at yet. */
    function showTime(position) {
        var length = lengthOf(state.playing);
        if (!(length > 0)) { return; }
        el['bar-fill'].style.width = (100 * position / length) + '%';
        el['overlay-time'].textContent = clock(position) + ' / ' + clock(length)
            + (state.playing.live ? '  ·  converting' : '')
            + (video.paused ? '  ·  paused' : '');
    }

    function togglePause() {
        if (video.paused) { video.play(); } else { video.pause(); }
        flash();
    }

    video.addEventListener('timeupdate', function () {
        if (!state.playing || recovery.loading || recovery.waiting) { return; }
        var length = lengthOf(state.playing);
        if (length > 0) { showUpNext(length - whereItIs()); }
        // While a jump is being gathered the bar shows where it goes.
        if (seeking.target === null) { showTime(whereItIs()); }
        if (Math.abs(whereItIs() - state.lastReported) >= PROGRESS_INTERVAL_SECONDS) {
            report(whereItIs());
        }
    });
    video.addEventListener('pause', function () {
        if (!state.playing || recovery.loading || recovery.waiting) { return; }
        report(whereItIs());
        state.controlFocus = CONTROL_RESUME;
        showControls(true);
        flash();
    });
    video.addEventListener('play', function () { showControls(false); });
    /**
     * The next part of a film in parts that plays as its parts, not converted
     * into one file: the same film, the next file. Null after the last part.
     */
    function nextPart(entry) {
        if (!entry || entry.live || !entry.partMedia || !entry.partPaths) { return null; }
        var index = (entry.partIndex || 0) + 1;
        if (index >= entry.partMedia.length) { return null; }
        var next = {};
        for (var key in entry) {
            if (Object.prototype.hasOwnProperty.call(entry, key)) { next[key] = entry[key]; }
        }
        next.partIndex = index;
        next.media = entry.partMedia[index];
        next.path = entry.partPaths[index];
        // The first part's length, resume point and subtitles are not this one's.
        next.duration = null;
        next.resume = null;
        next.subtitles = null;
        next.subtitleTracks = [];
        return next;
    }

    video.addEventListener('ended', function () {
        // Where the television says it ended, against how long it said the video is: a cut ending shows here.
        tvLog('video ended at ' + clock(whereItIs()) + ' of ' + clock(isFinite(video.duration) ? base + video.duration : 0)
            + (state.playing && state.playing.duration ? ' (the file: ' + clock(state.playing.duration) + ')' : ''));
        var part = nextPart(state.playing);
        if (part) {
            // Straight on, as one film: this part is reported finished, the next opens from its start.
            report(lengthOf(state.playing), true);
            tvLog('part ' + part.partIndex + ' of "' + part.title + '" ended; on to the next');
            play(part, 0);
            return;
        }
        stop(true);
        offerNext();
    });
    video.addEventListener('error', function () {
        if (!state.playing) { return; }
        // Once it has played, or when the network is what failed, a failure
        // is most likely the connection: open it again a few times first.
        var code = video.error ? video.error.code : 0;
        var networkFailed = code === 2; // MEDIA_ERR_NETWORK
        if (!state.playing.live && (recovery.played || networkFailed || recovery.attempts > 0)
                && reopenAfterDrop('failed (error ' + code + ')')) {
            return;
        }
        if (state.playing.live) {
            // The television would not take the stream: wait for the
            // finished file instead, which it does play.
            var source = state.playing.source;
            state.playing = null;
            el.player.hidden = true;
            playsHls = false;
            convert(source);
            return;
        }
        var title = state.playing.title;
        state.playing = null;
        el.player.hidden = true;
        toast('The television could not play "' + title + '"');
    });

    // -- the paused player's controls ------------------------------------------------

    var CONTROL_RESUME = 2;
    var RESTART_RATHER_THAN_PREVIOUS_SECONDS = 15;

    /** What the row offers: the fixed six, then audio and subtitles where there is a choice. */
    function currentControls() {
        var controls = [
            { label: '◀◀ Previous', run: previousVideo },
            { label: '−' + SEEK_BACK_SECONDS + ' s', run: function () { seek(-SEEK_BACK_SECONDS); } },
            { label: '▶ Resume', run: function () { video.play(); flash(); } },
            { label: '+' + SEEK_FORWARD_SECONDS + ' s', run: function () { seek(SEEK_FORWARD_SECONDS); } },
            { label: 'Next ▶▶', run: nextVideo, off: !state.queue.length && !state.carryFrom },
            { label: '■ Stop', run: function () { stop(false); } }
        ];
        var audio = audioChoices();
        if (audio) {
            controls.push({ label: 'Audio: ' + audio.current, run: function () { askAudio(audio); } });
        }
        var subtitles = subtitleChoices();
        if (subtitles.length) {
            var current = subtitles.filter(function (choice) { return choice.showing; })[0];
            controls.push({ label: 'Subtitles: ' + (current ? current.label : 'Off'), run: askSubtitles });
        }
        return controls;
    }

    function showControls(paused) {
        el.overlay.classList.toggle('paused', paused);
        if (paused) { renderControls(); }
        liftSubtitles(paused);
    }

    /** Paused, the subtitles stand above the controls rather than under them. */
    var LIFTED_SUBTITLE_LINE = -6;
    function liftSubtitles(lifted) {
        var tracks = video.textTracks;
        for (var i = 0; tracks && i < tracks.length; i++) {
            var cues = tracks[i].cues;
            for (var j = 0; cues && j < cues.length; j++) {
                cues[j].line = lifted ? LIFTED_SUBTITLE_LINE : 'auto';
            }
        }
    }

    function renderControls() {
        var controls = currentControls();
        state.controlFocus = Math.min(state.controlFocus, controls.length - 1);
        el.controls.innerHTML = '';
        controls.forEach(function (control, index) {
            var node = document.createElement('div');
            node.className = 'control' + (index === state.controlFocus ? ' focused' : '') + (control.off ? ' off' : '');
            node.textContent = control.label;
            node.addEventListener('click', function (event) {
                event.stopPropagation();
                state.controlFocus = index;
                control.run();
            });
            el.controls.appendChild(node);
        });
    }

    /** Back to the start of this video, or, near its start, the video before. */
    function previousVideo() {
        if (whereItIs() > RESTART_RATHER_THAN_PREVIOUS_SECONDS || !state.played.length) {
            if (!state.played.length && whereItIs() <= RESTART_RATHER_THAN_PREVIOUS_SECONDS) {
                toast('Nothing before this');
            }
            if (ON_TELEVISION && !state.playing.live) {
                openSource(state.playing, 0, shownSubtitle());
            } else {
                video.currentTime = 0;
                video.play();
            }
            return;
        }
        var current = state.playing;
        var before = state.played.pop();
        stop(false, true);
        state.lastEntry = null;
        state.queue.unshift(current);
        state.queue.unshift(before);
        playNext();
    }

    /** On to the next video, this one keeping where it stopped. */
    function nextVideo() {
        if (!state.queue.length && !state.carryFrom) { toast('Nothing after this'); return; }
        stop(false, true);
        if (state.queue.length) { playNext(); } else { offerNext(); }
    }

    /** The video's audio tracks, where the television lets them be chosen and there are two or more. */
    function audioChoices() {
        var tracks = video.audioTracks;
        if (!tracks || tracks.length < 2) { return null; }
        var choices = [];
        var current = '';
        for (var i = 0; i < tracks.length; i++) {
            var name = tracks[i].label || languageName(tracks[i].language) || 'Track ' + (i + 1);
            choices.push({ label: name, index: i, language: tracks[i].language });
            if (tracks[i].enabled) { current = name; }
        }
        return { choices: choices, current: current || choices[0].label };
    }

    function askAudio(audio) {
        ask('Audio', audio.choices.map(function (choice) {
            return { label: choice.label, run: function () {
                enableAudio(choice.index);
                state.audioLanguage = choice.language || null;
                renderControls();
            } };
        }), renderControls);
    }

    function enableAudio(index) {
        var tracks = video.audioTracks;
        for (var i = 0; i < tracks.length; i++) { tracks[i].enabled = i === index; }
    }

    /** The language chosen for an earlier episode, kept for this one where it has it. */
    function chooseAudioLanguage() {
        var tracks = video.audioTracks;
        if (!state.audioLanguage || !tracks || tracks.length < 2) { return; }
        for (var i = 0; i < tracks.length; i++) {
            if (tracks[i].language === state.audioLanguage) { enableAudio(i); return; }
        }
    }

    function languageName(code) {
        if (!code || code === 'und') { return ''; }
        try {
            if (window.Intl && Intl.DisplayNames) {
                return new Intl.DisplayNames(['en'], { type: 'language' }).of(code) || code;
            }
        } catch (ignored) { }
        return code;
    }

    /** The subtitle files an entry has: all of them, or the one older servers name. */
    function subtitleSources(entry) {
        if (entry.subtitleTracks && entry.subtitleTracks.length) { return entry.subtitleTracks; }
        return entry.subtitles ? [{ src: entry.subtitles, label: 'Subtitles' }] : [];
    }

    /** Which to show: the one chosen for an earlier video, by name, or else the first. */
    function subtitleToShow(sources) {
        if (state.subtitleChoice === 'off') { return -1; }
        if (state.subtitleChoice) {
            for (var i = 0; i < sources.length; i++) {
                if (sources[i].label === state.subtitleChoice) { return i; }
            }
        }
        return sources.length ? 0 : -1;
    }

    function showSubtitles(index) {
        var tracks = video.textTracks;
        for (var i = 0; i < tracks.length; i++) { tracks[i].mode = i === index ? 'showing' : 'disabled'; }
    }

    function subtitleChoices() {
        var tracks = video.textTracks;
        var choices = [];
        for (var i = 0; tracks && i < tracks.length; i++) {
            choices.push({ label: tracks[i].label || 'Subtitles ' + (i + 1), index: i, showing: tracks[i].mode === 'showing' });
        }
        return choices;
    }

    function askSubtitles() {
        var options = [{ label: 'Off', run: function () {
            showSubtitles(-1);
            state.subtitleChoice = 'off';
            renderControls();
        } }];
        subtitleChoices().forEach(function (choice) {
            options.push({ label: choice.label, run: function () {
                showSubtitles(choice.index);
                state.subtitleChoice = choice.label;
                renderControls();
                // A track just switched on loads its cues a moment later.
                setTimeout(function () { liftSubtitles(video.paused); }, 300);
            } });
        });
        ask('Subtitles', options, renderControls);
    }

    function playerKey(code) {
        // Paused, the arrows walk the controls and OK uses the one in focus.
        if (video.paused && el.overlay.classList.contains('paused')) {
            var controls = currentControls();
            if (code === KEY.LEFT || code === KEY.RIGHT) {
                state.controlFocus = Math.max(0, Math.min(controls.length - 1,
                    state.controlFocus + (code === KEY.RIGHT ? 1 : -1)));
                renderControls();
                return;
            }
            if (code === KEY.ENTER) {
                var control = controls[Math.min(state.controlFocus, controls.length - 1)];
                if (control) { control.run(); }
                return;
            }
            if (code === KEY.UP || code === KEY.DOWN) { return; }
        }
        switch (code) {
            case KEY.ENTER: case KEY.SPACE: case KEY.PLAY_PAUSE: togglePause(); break;
            case KEY.PLAY: video.play(); flash(); break;
            case KEY.PAUSE: video.pause(); flash(); break;
            case KEY.LEFT: case KEY.REWIND: seek(-SEEK_BACK_SECONDS); break;
            case KEY.RIGHT: case KEY.FAST_FORWARD: seek(SEEK_FORWARD_SECONDS); break;
            case KEY.UP: case KEY.DOWN: flash(); break;
            case KEY.STOP: stop(false); break;
            default: if (isBack(code)) { stop(false); }
        }
    }

    // -- keys -----------------------------------------------------------------------

    function isBack(code) {
        return code === KEY.TIZEN_BACK || code === KEY.BACKSPACE || code === KEY.ESCAPE;
    }

    // -- the way to the settings, above the list ------------------------------------------

    /** Puts the focus on the settings button above the list, or back on the list. */
    function onGear(on) {
        state.onGear = on;
        el.gear.classList.toggle('focused', on);
        var row = el.list.children[state.focus];
        if (row) { row.classList.toggle('focused', !on); }
        hints(on ? 'gear' : 'list');
        if (!on) { focus(state.focus, true); }
    }

    function gearKey(code) {
        if (code === KEY.ENTER) { location.href = '/tv/settings'; return; }
        if (code === KEY.DOWN || isBack(code)) { onGear(false); return; }
        // Up goes round, past the settings, to the last line.
        if (code === KEY.UP && el.list.children.length) {
            state.onGear = false;
            el.gear.classList.remove('focused');
            focus(el.list.children.length - 1, false);
        }
    }

    el.gear.addEventListener('click', function () { location.href = '/tv/settings'; });

    function listKey(code) {
        if (state.onGear) { gearKey(code); return; }
        // Up from the first line, or from an empty folder, reaches the settings above the list.
        if (code === KEY.UP && !state.readingDetails && (state.focus <= 0 || !el.list.children.length)) {
            onGear(true);
            return;
        }
        if (musicKey(code, state.folder && state.folder.entries[state.focus])) { return; }
        if (state.readingDetails) { detailsKey(code); return; }
        var page = Math.max(1, Math.floor(el.list.clientHeight / (el.list.firstChild ? el.list.firstChild.offsetHeight : 1)) - 1);
        switch (code) {
            case KEY.UP: focus(state.focus - 1, false); break;
            // Down from the last line goes round to the first.
            case KEY.DOWN: focus(state.focus + 1 < el.list.children.length ? state.focus + 1 : 0, false); break;
            case KEY.PAGE_UP: case KEY.REWIND: focus(state.focus - page, false); break;
            case KEY.PAGE_DOWN: case KEY.FAST_FORWARD: focus(state.focus + page, false); break;
            case KEY.ENTER: case KEY.PLAY: case KEY.PLAY_PAUSE: activate(); break;
            case KEY.RIGHT: menuOrOpen(); break;
            case KEY.LEFT: up(); break;
            case KEY.CHANNEL_UP: scrollDetails(-1); break;
            case KEY.CHANNEL_DOWN: scrollDetails(1); break;
            default: if (isBack(code)) { back(); }
        }
    }

    document.addEventListener('keydown', function (event) {
        if (state.searching) { searchKey(event); return; }
        var code = event.keyCode;
        var handled = Object.keys(KEY).some(function (name) { return KEY[name] === code; });
        if (state.musicView && !state.dialog && !state.playing && !state.viewing && musicViewDimmed()) {
            // Any key at all, the page's own or not, brings the dimmed screen back, and does nothing else.
            event.preventDefault();
            wakeMusicView();
            return;
        }
        if (!handled) { return; }
        if (!isBack(code)) { fullScreen(); }
        // Back must never leave the page: at the top of the library it does nothing.
        event.preventDefault();
        if (state.dialog) {
            if (state.waiting && (isBack(code) || code === KEY.LEFT)) { stopWaiting(); } else { dialogKey(code); }
        }
        else if (state.playing) { playerKey(code); }
        else if (state.viewing) { photoKey(code, event.repeat); }
        else if (state.musicView) { musicViewKey(code); }
        else { listKey(code); }
    });

    // A packaged Tizen application has to ask for the media keys; a browser
    // has no such object and simply never sees them.
    try {
        if (window.tizen && tizen.tvinputdevice) {
            ['MediaPlay', 'MediaPause', 'MediaPlayPause', 'MediaStop', 'MediaRewind', 'MediaFastForward',
                'ChannelUp', 'ChannelDown'].forEach(function (name) { tizen.tvinputdevice.registerKey(name); });
        }
    } catch (ignored) { /* not a Tizen application */ }

    document.addEventListener('click', fullScreen);

    window.addEventListener('hashchange', function () { load(pathFromHash(), false); });
    window.addEventListener('pagehide', function () { if (state.playing) { report(whereItIs(), true); } });

    load(pathFromHash(), false);
})();
