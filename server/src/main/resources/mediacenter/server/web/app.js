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
        REWIND: 412, FAST_FORWARD: 417
    };

    var RESUME_WORTH_ASKING_SECONDS = 30;
    var PROGRESS_INTERVAL_SECONDS = 10;
    var SEEK_BACK_SECONDS = 10;
    var SEEK_FORWARD_SECONDS = 30;

    var el = {};
    ['title', 'crumbs', 'list', 'poster-image', 'detail-name', 'detail-meta', 'status', 'dialog',
        'dialog-title', 'dialog-options', 'player', 'video', 'overlay', 'overlay-title',
        'bar-fill', 'overlay-time', 'toast'].forEach(function (id) {
        el[id] = document.getElementById(id);
    });

    var state = {
        path: '',
        folder: null,          // the last listing received
        focus: 0,
        remembered: {},        // folder path -> the name that had the focus there
        retry: null,           // timer for a listing that is still loading
        playing: null,         // the entry in the player
        lastReported: 0,
        dialog: null           // { options: [...], focus: n }
    };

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
            .then(function (folder) {
                if (state.path !== path) { return; }
                if (folder.loading) {
                    // The share is slow. The server keeps reading; ask again.
                    status('Loading… the library is slow to answer');
                    state.retry = setTimeout(function () { load(path, true); }, 1500);
                    return;
                }
                show(folder, quiet);
                var checking = folder.entries.some(function (entry) {
                    return entry.type === 'video' && entry.tvReady === null;
                });
                if (checking) { state.retry = setTimeout(function () { load(path, true); }, 2000); }
            })
            .catch(function () {
                if (state.path !== path) { return; }
                status('The server is not answering', true);
                state.retry = setTimeout(function () { load(path, true); }, 3000);
            });
    }

    function show(folder, keepFocus) {
        var focusedName = keepFocus && state.folder && state.folder.entries[state.focus]
            ? state.folder.entries[state.focus].name
            : state.remembered[folder.path];
        state.folder = folder;
        el.title.textContent = folder.name || 'Aurora';
        el.crumbs.textContent = folder.path.split('/').slice(0, -1).join('  ›  ');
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
    }

    function row(entry, index) {
        var node = document.createElement('div');
        node.className = 'row';
        node.setAttribute('role', 'option');
        if (entry.type === 'video') {
            if (entry.watched) { node.classList.add('watched'); }
            if (entry.tvReady === false) { node.classList.add('unready'); }
        }

        var dot = document.createElement('div');
        dot.className = 'dot';
        node.appendChild(dot);

        var thumb = document.createElement('div');
        thumb.className = 'thumb';
        thumb.textContent = entry.type === 'dir' ? '▤' : '▶';
        var image = document.createElement('img');
        image.loading = 'lazy';
        image.alt = '';
        image.onload = function () { thumb.textContent = ''; thumb.appendChild(image); };
        image.src = entry.art;
        node.appendChild(thumb);

        var name = document.createElement('div');
        name.className = 'name';
        name.textContent = entry.type === 'dir' ? entry.name : entry.title;
        node.appendChild(name);

        var meta = document.createElement('div');
        meta.className = 'meta';
        if (entry.type === 'video') {
            if (entry.tvReady === false) {
                meta.innerHTML = '<span class="tag">not converted</span>';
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

        node.addEventListener('click', function () {
            if (state.focus === index) { activate(); } else { focus(index, false); }
        });
        return node;
    }

    var posterTimer = null;
    function focus(index, instant) {
        var rows = el.list.children;
        if (!rows.length) {
            el['detail-name'].textContent = '';
            el['detail-meta'].textContent = '';
            el['poster-image'].style.display = 'none';
            return;
        }
        index = Math.max(0, Math.min(rows.length - 1, index));
        if (rows[state.focus]) { rows[state.focus].classList.remove('focused'); }
        state.focus = index;
        rows[index].classList.add('focused');
        rows[index].scrollIntoView({ block: 'nearest' });

        var entry = state.folder.entries[index];
        state.remembered[state.folder.path] = entry.name;
        el['detail-name'].textContent = entry.name;
        el['detail-meta'].textContent = describe(entry);
        // The poster follows the focus a moment later, so holding an arrow
        // down does not ask for every poster on the way.
        clearTimeout(posterTimer);
        posterTimer = setTimeout(function () { poster(entry); }, instant ? 0 : 180);
    }

    function describe(entry) {
        if (entry.type === 'dir') { return 'Folder'; }
        var parts = [megabytes(entry.size)];
        if (entry.duration) { parts.push(clock(entry.duration)); }
        if (entry.tvReady === false) { parts.push('not converted (' + entry.reason + ')'); }
        if (entry.resume) { parts.push('stopped at ' + clock(entry.resume.position)); }
        if (entry.watched) { parts.push('watched'); }
        return parts.join('  ·  ');
    }

    function poster(entry) {
        var image = el['poster-image'];
        image.style.display = 'none';
        image.onload = function () { image.style.display = 'block'; };
        image.onerror = function () { image.style.display = 'none'; };
        image.src = entry.art;
    }

    // -- acting on the focused line -------------------------------------------------

    function activate() {
        var entry = state.folder && state.folder.entries[state.focus];
        if (!entry) { return; }
        if (entry.type === 'dir') { go(entry.path); return; }
        if (entry.tvReady === null) { toast('Still checking this file — try again in a moment'); return; }
        if (entry.tvReady === false) { toast('Not converted for the television yet (' + entry.reason + ')'); return; }
        if (entry.resume && entry.resume.position >= RESUME_WORTH_ASKING_SECONDS) {
            ask(entry.title, [
                { label: 'Resume from ' + clock(entry.resume.position), run: function () { play(entry, entry.resume.position); } },
                { label: 'Start from the beginning', run: function () { play(entry, 0); } }
            ]);
        } else {
            play(entry, 0);
        }
    }

    function up() {
        if (!state.folder || state.folder.parent === null || state.folder.parent === undefined) { return; }
        go(state.folder.parent);
    }

    // -- the resume question ----------------------------------------------------------

    function ask(title, options) {
        state.dialog = { options: options, focus: 0 };
        el['dialog-title'].textContent = title;
        el['dialog-options'].innerHTML = '';
        options.forEach(function (option, index) {
            var node = document.createElement('div');
            node.className = 'option' + (index === 0 ? ' focused' : '');
            node.textContent = option.label;
            node.addEventListener('click', function () { closeDialog(); option.run(); });
            el['dialog-options'].appendChild(node);
        });
        el.dialog.hidden = false;
    }

    function closeDialog() {
        state.dialog = null;
        el.dialog.hidden = true;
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
        } else if (isBack(code)) {
            closeDialog();
        }
    }

    // -- the player -----------------------------------------------------------------

    var video = el.video;
    var overlayTimer = null;

    function play(entry, from) {
        state.playing = entry;
        state.lastReported = from;
        el['overlay-title'].textContent = entry.title;
        el.player.hidden = false;
        while (video.firstChild) { video.removeChild(video.firstChild); }
        if (entry.subtitles) {
            var track = document.createElement('track');
            track.kind = 'subtitles';
            track.src = entry.subtitles;
            track.default = true;
            video.appendChild(track);
        }
        video.src = entry.media;
        video.addEventListener('loadedmetadata', function seek() {
            video.removeEventListener('loadedmetadata', seek);
            if (from > 0) { video.currentTime = from; }
        });
        var started = video.play();
        if (started && started.catch) { started.catch(function () { /* the error event reports it */ }); }
        flash();
    }

    function report(position) {
        var entry = state.playing;
        if (!entry || !isFinite(video.duration) || video.duration <= 0) { return; }
        state.lastReported = position;
        fetch('/api/progress', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: entry.path, position: position, duration: video.duration }),
            keepalive: true
        }).catch(function () { /* the next report carries the position anyway */ });
    }

    function stop(finished) {
        if (!state.playing) { return; }
        report(finished ? video.duration : video.currentTime);
        state.playing = null;
        video.pause();
        video.removeAttribute('src');
        video.load();
        el.player.hidden = true;
        // The listing now has a new resume point or a watched mark to show.
        setTimeout(function () { load(state.path, true); }, 300);
    }

    function flash() {
        el.overlay.classList.add('visible');
        clearTimeout(overlayTimer);
        overlayTimer = setTimeout(function () {
            if (!video.paused) { el.overlay.classList.remove('visible'); }
        }, 4000);
    }

    function seek(delta) {
        if (!isFinite(video.duration)) { return; }
        video.currentTime = Math.max(0, Math.min(video.duration - 1, video.currentTime + delta));
        flash();
    }

    function togglePause() {
        if (video.paused) { video.play(); } else { video.pause(); }
        flash();
    }

    video.addEventListener('timeupdate', function () {
        if (!state.playing) { return; }
        if (isFinite(video.duration) && video.duration > 0) {
            el['bar-fill'].style.width = (100 * video.currentTime / video.duration) + '%';
            el['overlay-time'].textContent = clock(video.currentTime) + ' / ' + clock(video.duration)
                + (video.paused ? '  ·  paused' : '');
        }
        if (Math.abs(video.currentTime - state.lastReported) >= PROGRESS_INTERVAL_SECONDS) {
            report(video.currentTime);
        }
    });
    video.addEventListener('pause', function () { if (state.playing) { report(video.currentTime); flash(); } });
    video.addEventListener('ended', function () { stop(true); });
    video.addEventListener('error', function () {
        if (!state.playing) { return; }
        var title = state.playing.title;
        state.playing = null;
        el.player.hidden = true;
        toast('The television could not play "' + title + '"');
    });

    function playerKey(code) {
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

    function listKey(code) {
        var page = Math.max(1, Math.floor(el.list.clientHeight / (el.list.firstChild ? el.list.firstChild.offsetHeight : 1)) - 1);
        switch (code) {
            case KEY.UP: focus(state.focus - 1, false); break;
            case KEY.DOWN: focus(state.focus + 1, false); break;
            case KEY.PAGE_UP: case KEY.REWIND: focus(state.focus - page, false); break;
            case KEY.PAGE_DOWN: case KEY.FAST_FORWARD: focus(state.focus + page, false); break;
            case KEY.ENTER: case KEY.RIGHT: case KEY.PLAY: case KEY.PLAY_PAUSE: activate(); break;
            case KEY.LEFT: up(); break;
            default: if (isBack(code)) { up(); }
        }
    }

    document.addEventListener('keydown', function (event) {
        var code = event.keyCode;
        var handled = Object.keys(KEY).some(function (name) { return KEY[name] === code; });
        if (!handled) { return; }
        // Back must never leave the page: at the top of the library it does nothing.
        event.preventDefault();
        if (state.dialog) { dialogKey(code); }
        else if (state.playing) { playerKey(code); }
        else { listKey(code); }
    });

    // A packaged Tizen application has to ask for the media keys; a browser
    // has no such object and simply never sees them.
    try {
        if (window.tizen && tizen.tvinputdevice) {
            ['MediaPlay', 'MediaPause', 'MediaPlayPause', 'MediaStop', 'MediaRewind', 'MediaFastForward']
                .forEach(function (name) { tizen.tvinputdevice.registerKey(name); });
        }
    } catch (ignored) { /* not a Tizen application */ }

    window.addEventListener('hashchange', function () { load(pathFromHash(), false); });
    window.addEventListener('pagehide', function () { if (state.playing) { report(video.currentTime); } });

    load(pathFromHash(), false);
})();
