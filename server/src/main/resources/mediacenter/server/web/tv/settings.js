/*
 * The settings page: the settings worth changing from the sofa, edited in a
 * form, and a status tab with what the server is doing in the background.
 * Every other setting is in the settings file, edited as text.
 *
 * It works the same with a television's remote as with a mouse or keyboard:
 * up and down move from line to line, left and right along a line, OK edits
 * a field, ticks a box or presses a button, and Back leaves. A text field
 * opens for typing only on OK (or a click, or a key typed into it), so that
 * moving past one does not bring up the television's keyboard.
 *
 * The server sends the settings with every default written out; this page
 * shows the ones it offers, in tabs, and sends the whole document back.
 * Settings it does not show are sent back as they came. No framework and no
 * build step: this file is served as it is.
 */
(function () {
    'use strict';

    // Key codes rather than names: a television's remote reports numbers.
    var KEY = { LEFT: 37, UP: 38, RIGHT: 39, DOWN: 40, ENTER: 13, BACKSPACE: 8, ESCAPE: 27, TIZEN_BACK: 10009,
        IME_DONE: 65376, IME_CANCEL: 65385 };

    // One tab at a time, with the settings worth changing from the sofa. The
    // rest are in the settings file, read when the server starts, and are
    // sent back as they came. A group says which part of the file its fields
    // live in (key; null for the top level).
    // type: text, number, bool, list (one entry per line), roots, secret
    var TABS = [
        { id: 'library', title: 'Library', groups: [
            { key: null, fields: [
                { key: 'mediaRoots', type: 'roots', label: 'Media roots',
                  help: 'The folders the television shows, exactly as they are on disk.' },
                { key: 'hiddenFolderNames', type: 'list', label: 'Hidden folders', item: 'folder name',
                  help: 'Folder names never shown. Names starting with _ are always hidden.' }
            ] }
        ] },
        { id: 'photos', title: 'Photographs', groups: [
            { key: 'photos', fields: [
                { key: 'slideshowSeconds', type: 'number', label: 'Slideshow: seconds per photograph' },
                { key: 'soundtrack', type: 'text', label: 'Slideshow music folder', browse: true,
                  help: 'Played shuffled during slideshows, from this folder and the folders in it. Leave empty for none.' },
                { key: 'describe', type: 'bool', label: 'Describe each photograph',
                  help: 'Ollama\'s vision model writes a line about each photograph when it is first shown; the photograph is sent to it, small.' },
                { key: 'labelAll', type: 'bool', label: 'Label every photograph, for finding them',
                  help: 'In the background, the vision model tags every photograph with what it shows, so a slideshow can be made of what you ask for. Takes days for a large collection; the Status tab shows how far it is.' },
                { key: 'turnByModel', type: 'bool', label: 'Turn photographs the right way up',
                  help: 'While labelling, the vision model also finds photographs stored on their side or upside down; they are shown the right way up. The files are not changed.' },
                { key: 'places', type: 'bool', label: 'Name where photographs were taken',
                  help: 'From their GPS position and a list of towns downloaded once to this computer; the positions stay here.' }
            ] }
        ] },
        { id: 'music', title: 'Music', groups: [
            { key: 'music', fields: [
                { key: 'coverArt', type: 'bool', label: 'Look up covers for music folders without a picture',
                  help: 'From Deezer\'s catalogue, by artist and album; kept on this computer.' },
                { key: 'lyrics', type: 'bool', label: 'Look up lyrics',
                  help: 'From LRCLIB, timed to the music where it has them; kept on this computer.' },
                { key: 'smartSoundtrack', type: 'bool', label: 'Choose slideshow music to suit the photographs',
                  help: 'Ollama\'s model labels the music once, then picks what fits each slideshow.' },
                { key: 'slideshowEnergy', type: 'number', label: 'Slideshow music: liveliest track (1–5)',
                  help: '1 is very quiet, 5 loud and fast, as the model labelled each track. 2 keeps it soft.' },
                { key: 'slideshowSkip', type: 'list', label: 'Slideshow music: never play', item: 'artist or genre',
                  help: 'An artist\'s folder name, or part of a genre (metal also skips heavy metal).' },
                { key: 'artistInfo', type: 'bool', label: 'Look up artists on Wikipedia',
                  help: 'Shown beside an artist\'s folder, with facts Ollama\'s model picks out of the article.' },
                { key: 'radio', type: 'bool', label: 'Internet radio',
                  help: 'A music root starts with Radio: stations found in radio-browser\'s free directory, played through this computer.' }
            ] }
        ] },
        { id: 'converting', title: 'Converting', groups: [
            { key: 'conversion', fields: [
                { key: 'enabled', type: 'bool', label: 'Convert videos the television cannot play',
                  help: 'The converted MP4 replaces the original, which is deleted once the result has passed every check. Also lets the server download ffmpeg when this computer has none.' },
                { key: 'streamOnlyFolders', type: 'list', label: 'Stream-only folders', item: 'folder',
                  help: 'Converted only to watch; the originals are never touched. Relative to a media root, e.g. camera.' },
                { key: 'excludedFolders', type: 'list', label: 'Never-convert folders', item: 'folder',
                  help: 'Relative to a media root.' }
            ] }
        ] },
        { id: 'keys', title: 'Titles and keys', groups: [
            { key: 'scraper', title: 'Titles and posters', fields: [
                { key: 'enabled', type: 'bool', label: 'Find titles and posters for TV and movie roots',
                  help: 'Kept in the state folder: the media is only read.' },
                { key: 'tmdbApiKey', type: 'secret', label: 'TMDB API key' },
                { key: 'tvdbApiKey', type: 'secret', label: 'TheTVDB API key',
                  help: 'One of the two is needed; TheTVDB is used when both are set.' }
            ] },
            { key: 'scraper', title: 'Language models', fields: [
                { key: 'ollamaApiKey', type: 'secret', label: 'Ollama API key',
                  help: 'For reading messy names, and for everything above that mentions Ollama.' },
                { key: 'jevApiKey', type: 'secret', label: 'Jev API key',
                  help: 'A second opinion, asked only when a title cannot be settled otherwise.' }
            ] }
        ] },
        { id: 'status', title: 'Status', status: true }
    ];

    var ROOT_TYPES = ['general', 'movies', 'tv', 'photos', 'music'];

    var loaded = null;   // the document as the server sent it
    var inputs = [];     // { section, field, read: function () -> value }
    var editing = null;  // { input, before } while a text field is open for typing
    var dirty = false;
    var leaveWarned = false;

    // A television's browser gets the television's type size.
    var ON_TELEVISION = /SMART-TV|Tizen|Web0S|webOS|HbbTV|BRAVIA|NetCast/i.test(navigator.userAgent);
    if (ON_TELEVISION) {
        document.body.classList.add('tv');
    }
    // Shown inside the Aurora television app, which is full screen already.
    var IN_APP = window.parent !== window;

    // Settings are a visit, not a place to come back to: once the app goes to
    // the background (another input, the Home screen, the television asleep),
    // the page turns back to the library, so that the app comes back there.
    // What was not saved is let go, as Back twice would.
    function backToTheLibrary() { location.replace('/tv/'); }
    window.addEventListener('message', function (event) {
        var data = event.data;
        if (!IN_APP || event.source !== window.parent || !data) { return; }
        if (data.aurora === 'visibility' && data.hidden) { backToTheLibrary(); }
    });
    document.addEventListener('visibilitychange', function () {
        if (IN_APP && document.hidden) { backToTheLibrary(); }
    });


    // A television's browser hands the remote's keys to the page only while
    // it is full screen, which a page may ask for only in answer to a key or
    // a click: the first one does it, as on the library page.
    function fullScreen() {
        if (!ON_TELEVISION || IN_APP || document.fullscreenElement || document.webkitFullscreenElement) { return; }
        var root = document.documentElement;
        var request = root.requestFullscreen || root.webkitRequestFullscreen || root.webkitRequestFullScreen;
        if (!request) { return; }
        try {
            var asked = request.call(root);
            if (asked && asked.catch) { asked.catch(function () { /* refused */ }); }
        } catch (ignored) { /* refused */ }
    }
    document.addEventListener('click', fullScreen);

    // The television's browser spends the first Back on leaving full screen,
    // unseen by the page: leaving full screen is taken for Back. Where the
    // browser lets a full-screen page keep its keys, it is asked to.
    function fullScreenChanged() {
        if (!ON_TELEVISION || IN_APP) { return; }
        if (document.fullscreenElement || document.webkitFullscreenElement) {
            try {
                if (navigator.keyboard && navigator.keyboard.lock) {
                    navigator.keyboard.lock().catch(function () { /* not allowed */ });
                }
            } catch (ignored) { /* no Keyboard Lock */ }
            return;
        }
        if (editing) { closeTyping(false); } else { leave(); }
        fullScreen();
    }
    document.addEventListener('fullscreenchange', fullScreenChanged);
    document.addEventListener('webkitfullscreenchange', fullScreenChanged);

    function element(tag, className, text) {
        var node = document.createElement(tag);
        if (className) { node.className = className; }
        if (text) { node.textContent = text; }
        return node;
    }

    function message(text, isError) {
        var node = document.getElementById('message');
        node.textContent = text || '';
        node.className = isError ? 'error' : '';
    }

    // -- fields ----------------------------------------------------------------------

    /** A text or number field: closed (read-only) until it is opened for typing. */
    function textInput(type, value) {
        var input = element('input', 'settings-text');
        input.type = type;
        input.value = value === undefined || value === null ? '' : value;
        input.readOnly = true;
        input.spellcheck = false;
        input.setAttribute('autocapitalize', 'off');
        input.addEventListener('mousedown', function () { if (input.readOnly) { openForTyping(input); } });
        input.addEventListener('input', function () { dirty = true; });
        input.addEventListener('blur', function () { if (editing && editing.input === input) { closeTyping(true); } });
        return input;
    }

    function openForTyping(input) {
        if (editing && editing.input !== input) { closeTyping(true); }
        editing = { input: input, before: input.value };
        input.readOnly = false;
        input.classList.add('editing');
        input.focus();
        try { input.setSelectionRange(input.value.length, input.value.length); } catch (ignored) { /* number */ }
    }

    /** Ends typing in the open field, keeping what was typed or putting back what was there. */
    function closeTyping(keep) {
        if (!editing) { return; }
        var input = editing.input;
        if (!keep) { input.value = editing.before; }
        input.readOnly = true;
        input.classList.remove('editing');
        editing = null;
    }

    // -- the folder picker ---------------------------------------------------------

    /** A "Browse…" button that fills a field with a folder picked on the server's machine. */
    function browseButton(input) {
        return button('Browse…', 'settings-small', function () {
            pickFolder(input.value.trim(), function (chosen) {
                input.value = chosen;
                // As if typed: the tab shows a change, and leaving warns.
                input.dispatchEvent(new Event('input', { bubbles: true }));
            });
        }, true);
    }

    var picker = null;  // { node, list, chosen, current, returnTo } while it is open

    function pickFolder(start, chosen) {
        var node = element('div', 'picker');
        node.setAttribute('role', 'dialog');
        var box = element('div', 'picker-box');
        var title = element('div', 'picker-title', 'Choose a folder');
        var where = element('div', 'picker-where');
        var list = element('div', 'picker-list');
        var message = element('div', 'picker-message');
        var actions = element('div', 'picker-actions');
        var take = button('Choose this folder', 'settings-small', function () {
            var path = picker.current;
            closePicker();
            chosen(path);
        }, true);
        var cancel = button('Cancel', 'settings-small', closePicker, true);
        actions.appendChild(take);
        actions.appendChild(cancel);
        [title, where, list, message, actions].forEach(function (part) { box.appendChild(part); });
        node.appendChild(box);
        document.body.appendChild(node);
        picker = { node: node, list: list, where: where, message: message, take: take,
                   current: '', returnTo: document.activeElement };
        // Start where the field points, or at the drives if that cannot be listed.
        browseTo(start, true);
    }

    function closePicker() {
        if (!picker) { return; }
        var returnTo = picker.returnTo;
        document.body.removeChild(picker.node);
        picker = null;
        if (returnTo && returnTo.focus) { show(returnTo); }
    }

    function browseTo(path, fallBackToStart) {
        var shown = picker;
        shown.message.textContent = 'Reading…';
        fetch('/api/browse?path=' + encodeURIComponent(path || ''), { headers: { 'X-Aurora-Settings': '1' } })
            .then(function (response) {
                return response.json().then(function (body) { return { ok: response.ok, body: body }; });
            })
            .then(function (answer) {
                if (picker !== shown) { return; }
                if (!answer.ok) {
                    if (fallBackToStart && path) { browseTo('', false); return; }
                    shown.message.textContent = answer.body.error || 'That folder cannot be read';
                    return;
                }
                drawPicker(answer.body);
            })
            .catch(function () {
                if (picker === shown) { shown.message.textContent = 'The server is not answering'; }
            });
    }

    function drawPicker(listing) {
        picker.current = listing.path;
        picker.where.textContent = listing.path || 'Drives and shares';
        picker.take.disabled = !listing.path;
        picker.list.innerHTML = '';
        if (listing.parent !== null && listing.parent !== undefined) {
            picker.list.appendChild(pickerEntry('⬆  Up', listing.parent));
        }
        listing.entries.forEach(function (entry) {
            picker.list.appendChild(pickerEntry('▤  ' + entry.name, entry.path));
        });
        picker.message.textContent = listing.entries.length ? ''
            : listing.path ? 'No folders in here' : 'Type a share such as \\\\nas\\video into the field first';
        var first = picker.list.firstElementChild || picker.take;
        first.focus();
        picker.list.scrollTop = 0;
    }

    function pickerEntry(label, path) {
        var entry = button(label, 'picker-entry', function () { browseTo(path, false); }, true);
        entry.addEventListener('mousemove', function () { if (document.activeElement !== entry) { entry.focus(); } });
        return entry;
    }

    /** While the picker is open it has the keys: up and down, OK, Back. */
    function pickerKey(event) {
        var code = event.keyCode;
        var stops = Array.prototype.slice.call(picker.node.querySelectorAll('button')).filter(function (b) {
            return !b.disabled;
        });
        var at = stops.indexOf(document.activeElement);
        if (code === KEY.UP || code === KEY.DOWN || code === KEY.LEFT || code === KEY.RIGHT) {
            event.preventDefault();
            var step = code === KEY.UP || code === KEY.LEFT ? -1 : 1;
            var next = stops[Math.max(0, Math.min(stops.length - 1, at + step))];
            if (next) { next.focus(); next.scrollIntoView({ block: 'nearest' }); }
        } else if (code === KEY.TIZEN_BACK || code === KEY.ESCAPE || code === KEY.BACKSPACE) {
            event.preventDefault();
            closePicker();
        }
        // OK presses the focused button itself.
    }

    /** A button; unless told otherwise, pressing it changes a setting. */
    function button(text, className, run, changesNothing) {
        var node = element('button', className, text);
        node.type = 'button';
        if (!changesNothing) { node.setAttribute('data-changes', ''); }
        node.addEventListener('click', run);
        return node;
    }

    var activeTab = null;

    function render(document_, editable) {
        var container = document.getElementById('sections');
        container.innerHTML = '';
        inputs = [];
        var bar = element('div', 'settings-tabs nav-line');
        bar.setAttribute('role', 'tablist');
        container.appendChild(bar);
        TABS.forEach(function (tab) {
            var tabButton = button(tab.title, 'settings-tab', function () { showTab(tab.id); }, true);
            tabButton.id = 'tab-' + tab.id;
            tabButton.setAttribute('role', 'tab');
            bar.appendChild(tabButton);

            var panel = element('fieldset', 'settings-panel');
            panel.id = 'panel-' + tab.id;
            panel.disabled = !editable;
            // Whatever is changed on a tab marks it, so a change is not lost on
            // a tab out of sight.
            function changed() { tabButton.classList.add('changed'); }
            panel.addEventListener('input', changed);
            panel.addEventListener('change', changed);
            panel.addEventListener('click', function (event) {
                if (event.target.closest && event.target.closest('[data-changes]')) { changed(); }
            });

            if (tab.status) {
                panel.appendChild(statusBlock());
                panel.appendChild(usageBlock());
            } else {
                tab.groups.forEach(function (group) {
                    var values = group.key ? (document_[group.key] || {}) : document_;
                    if (group.title) { panel.appendChild(element('h2', 'settings-group', group.title)); }
                    group.fields.forEach(function (field) { panel.appendChild(row(group, field, values[field.key])); });
                });
            }
            container.appendChild(panel);
        });
    }

    // -- what the server is doing in the background --------------------------------------

    var statusTimer = null;

    function statusBlock() {
        var block = element('div', 'settings-status');
        block.id = 'status-block';
        block.appendChild(element('div', 'settings-help', 'Loading…'));
        return block;
    }

    /** Asks for the status now, and again every few seconds while its tab is shown. */
    function refreshStatus() {
        clearTimeout(statusTimer);
        if (activeTab !== 'status') { return; }
        fetch('/api/status')
            .then(function (response) { return response.json(); })
            .then(drawStatus)
            .catch(function () {
                var block = document.getElementById('status-block');
                if (block) { block.textContent = 'The server is not answering.'; }
            })
            .then(function () {
                if (activeTab === 'status') { statusTimer = setTimeout(refreshStatus, 3000); }
            });
    }

    var STATES = { starting: 'Starting', working: 'Working', resting: 'Resting', waiting: 'Done for now',
        off: 'Off' };
    var CONVERSION_STATES = { queued: 'Waiting', converting: 'Converting', verifying: 'Checking the result',
        filing: 'Putting it in place', done: 'Done', failed: 'Failed' };

    function drawStatus(report) {
        var block = document.getElementById('status-block');
        if (!block) { return; }
        block.innerHTML = '';
        block.appendChild(element('h2', 'settings-group', 'Background work'));
        if (report.ffmpeg && !report.ffmpeg.ready) {
            block.appendChild(statusLine('ffmpeg', 'off', report.ffmpeg.problem));
        }
        report.jobs.forEach(function (job) {
            var state = STATES[job.state] || job.state;
            if (job.until) {
                state = job.state === 'resting' ? 'Resting until ' + clockTime(job.until)
                    : 'Done for now; again at ' + clockTime(job.until);
            }
            block.appendChild(statusLine(job.title, job.state, job.note || '', state, job.done, job.total));
        });
        block.appendChild(element('h2', 'settings-group', 'Conversions'));
        if (!report.conversions.length) {
            block.appendChild(element('div', 'settings-help', 'None asked for since the server started.'));
        }
        report.conversions.forEach(function (conversion) {
            var running = conversion.state === 'converting';
            var state = CONVERSION_STATES[conversion.state] || conversion.state;
            if (running) { state += ' ' + Math.round(100 * conversion.progress) + '%'; }
            block.appendChild(statusLine(conversion.name, conversion.state,
                conversion.reason || conversion.folder, state, running ? conversion.progress : 0, running ? 1 : 0));
        });
    }

    /** A job's line: its name and state, what it is doing, and a bar where it counts. */
    function statusLine(title, kind, note, state, done, total) {
        var line = element('div', 'status-line status-' + kind);
        var head = element('div', 'status-head');
        head.appendChild(element('span', 'status-title', title));
        head.appendChild(element('span', 'status-state', state || STATES[kind] || kind));
        line.appendChild(head);
        if (total > 0) {
            var bar = element('div', 'status-bar');
            var fill = element('div', 'status-fill');
            fill.style.width = Math.min(100, 100 * done / total).toFixed(1) + '%';
            bar.appendChild(fill);
            line.appendChild(bar);
        }
        if (note) { line.appendChild(element('div', 'settings-help', note)); }
        return line;
    }

    function clockTime(millis) {
        var at = new Date(millis);
        var sameDay = at.toDateString() === new Date().toDateString();
        var time = at.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
        return sameDay ? time : at.toLocaleDateString([], { weekday: 'short' }) + ' ' + time;
    }

    // -- what the language models were used for, and what it cost ------------------------

    function usageBlock() {
        var block = element('div', 'settings-usage');
        block.appendChild(element('h2', 'settings-group', 'Model use'));
        var table = element('div', 'usage-table');
        table.id = 'usage-table';
        table.appendChild(element('div', 'settings-help', 'Loading…'));
        block.appendChild(table);
        var line = element('div', 'nav-line settings-toggle');
        line.appendChild(button('Start counting afresh', 'settings-small', function () {
            fetch('/api/usage', { method: 'POST', headers: { 'X-Aurora-Settings': '1' } })
                .then(function (response) { return response.json(); })
                .then(drawUsage)
                .catch(function () { message('The server is not answering', true); });
        }, true));
        block.appendChild(line);
        fetch('/api/usage')
            .then(function (response) { return response.json(); })
            .then(drawUsage)
            .catch(function () { table.textContent = 'The counts could not be read.'; });
        return block;
    }

    function drawUsage(report) {
        var table = document.getElementById('usage-table');
        if (!table) { return; }
        table.innerHTML = '';
        var since = new Date(report.since);
        table.appendChild(element('div', 'settings-help', 'Since ' + since.toLocaleString() + '.'));
        if (!report.entries.length) {
            table.appendChild(element('div', 'settings-help', 'No model has been asked yet.'));
            return;
        }
        var grid = element('table', 'usage-grid');
        var comparing = report.costOnDefapi !== undefined;
        var head = element('tr');
        var titles = ['Service', 'Model', 'Requests', 'Tokens in', 'Tokens out', 'Cost'];
        if (comparing) { titles.push('If on DefAPI'); }
        titles.forEach(function (title) {
            head.appendChild(element('th', null, title));
        });
        grid.appendChild(head);
        var guessed = false;
        report.entries.forEach(function (entry) {
            var tr = element('tr');
            guessed = guessed || entry.estimated;
            var cells = [entry.service, entry.model, count(entry.requests),
                count(entry.inputTokens) + (entry.estimated ? '*' : ''),
                count(entry.outputTokens) + (entry.estimated ? '*' : ''), dollars(entry.cost)];
            if (comparing) { cells.push(dollars(entry.costOnDefapi)); }
            cells.forEach(function (text, index) {
                    tr.appendChild(element('td', index >= 2 ? 'number' : null, text));
                });
            grid.appendChild(tr);
        });
        var total = element('tr', 'usage-total');
        var sums = ['Total', '', '', '', '', dollars(report.cost)];
        if (comparing) { sums.push(dollars(report.costOnDefapi)); }
        sums.forEach(function (text, index) {
            total.appendChild(element('td', index >= 2 ? 'number' : null, text));
        });
        grid.appendChild(total);
        table.appendChild(grid);
        if (guessed) {
            table.appendChild(element('div', 'settings-help',
                '* Guessed from the length of the text: the service reports no counts.'));
        }
    }

    function count(number) {
        return Math.round(number).toLocaleString();
    }

    function dollars(amount) {
        return '$' + (amount < 0.01 && amount > 0 ? amount.toFixed(5) : amount.toFixed(2));
    }

    function showTab(id) {
        if (!TABS.some(function (tab) { return tab.id === id; })) { id = TABS[0].id; }
        activeTab = id;
        TABS.forEach(function (tab) {
            var shown = tab.id === id;
            document.getElementById('panel-' + tab.id).hidden = !shown;
            var tabButton = document.getElementById('tab-' + tab.id);
            tabButton.classList.toggle('active', shown);
            tabButton.setAttribute('aria-selected', shown ? 'true' : 'false');
        });
        try { history.replaceState(null, '', '#' + id); } catch (ignored) { /* a file: page */ }
        // The status changes nothing, so there is nothing to save on its tab.
        document.getElementById('save').hidden = id === 'status';
        refreshStatus();
    }

    function row(section, field, value) {
        if (field.type === 'roots') { return rootsRow(section, field, value || []); }
        if (field.type === 'list') { return listRow(section, field, value || []); }
        var id = (section.key || 'top') + '-' + field.key;
        var wrapper = element('div', 'settings-row');
        var label = element('label', null, field.label);
        label.htmlFor = id;
        var control;
        var read;
        if (field.type === 'bool') {
            wrapper.classList.add('settings-bool', 'nav-line');
            control = element('input');
            control.type = 'checkbox';
            control.checked = value === true;
            control.addEventListener('change', function () { dirty = true; });
            read = function () { return control.checked; };
            control.id = id;
            wrapper.appendChild(control);
            wrapper.appendChild(label);
        } else {
            control = textInput(field.type === 'number' ? 'number' : field.type === 'secret' ? 'password' : 'text',
                value);
            if (field.type === 'number') {
                control.step = field.step || 'any';
                control.min = 0;
                read = function () { return control.value === '' ? undefined : Number(control.value); };
            } else {
                read = function () { return control.value.trim(); };
            }
            control.id = id;
            wrapper.appendChild(label);
            var line = element('div', 'nav-line');
            line.appendChild(control);
            if (field.browse) { line.appendChild(browseButton(control)); }
            wrapper.appendChild(line);
        }
        if (field.help) { wrapper.appendChild(element('div', 'settings-help', field.help)); }
        inputs.push({ section: section, field: field, read: read });
        return wrapper;
    }

    /** A list, one entry per line, each with its own Remove; Add puts a new one at the end. */
    function listRow(section, field, values) {
        var wrapper = element('div', 'settings-row');
        wrapper.appendChild(element('label', null, field.label));
        var list = element('div', 'settings-list');
        wrapper.appendChild(list);
        var addLine = element('div', 'nav-line');
        function addItem(value, open) {
            var line = element('div', 'settings-item nav-line');
            var input = textInput('text', value);
            input.placeholder = field.item || '';
            line.appendChild(input);
            if (field.browse) { line.appendChild(browseButton(input)); }
            line.appendChild(button('Remove', 'settings-small', function () {
                var next = line.nextElementSibling || addLine;
                list.removeChild(line);
                dirty = true;
                focusFirst(next);
            }));
            line.read = function () { return input.value.trim(); };
            list.appendChild(line);
            if (open) { openForTyping(input); }
        }
        values.forEach(function (value) { addItem(value, false); });
        addLine.appendChild(button('Add ' + (field.item || 'an entry'), 'settings-small',
            function () { addItem('', true); dirty = true; }));
        wrapper.appendChild(addLine);
        if (field.help) { wrapper.appendChild(element('div', 'settings-help', field.help)); }
        inputs.push({ section: section, field: field, read: function () {
            return Array.prototype.map.call(list.children, function (line) { return line.read(); })
                .filter(function (value) { return value.length > 0; });
        } });
        return wrapper;
    }

    function rootsRow(section, field, roots) {
        var wrapper = element('div', 'settings-row');
        wrapper.appendChild(element('label', null, field.label));
        var list = element('div', 'settings-roots');
        wrapper.appendChild(list);
        var addLine = element('div', 'nav-line');
        function addRoot(root, open) {
            var line = element('div', 'settings-root nav-line');
            var name = textInput('text', root.name || '');
            name.placeholder = 'Name';
            var path = textInput('text', root.path || '');
            path.placeholder = 'Path, e.g. \\\\nas\\video';
            // A button that steps through the kinds: a remote has no way into
            // a drop-down list's own menu.
            var type = button(root.type || 'general', 'settings-small settings-choice', function () {
                type.textContent = ROOT_TYPES[(ROOT_TYPES.indexOf(type.textContent) + 1) % ROOT_TYPES.length];
                dirty = true;
            });
            type.title = 'Kind of library: OK to change';
            var remove = button('Remove', 'settings-small', function () {
                var next = line.nextElementSibling || addLine;
                list.removeChild(line);
                dirty = true;
                focusFirst(next);
            });
            [name, path, browseButton(path), type, remove].forEach(function (node) { line.appendChild(node); });
            line.read = function () {
                return { name: name.value.trim(), path: path.value.trim(), type: type.textContent };
            };
            list.appendChild(line);
            if (open) { openForTyping(name); }
        }
        roots.forEach(function (root) { addRoot(root, false); });
        addLine.appendChild(button('Add a media root', 'settings-small', function () { addRoot({}, true); dirty = true; }));
        wrapper.appendChild(addLine);
        if (field.help) { wrapper.appendChild(element('div', 'settings-help', field.help)); }
        inputs.push({ section: section, field: field, read: function () {
            return Array.prototype.map.call(list.children, function (line) { return line.read(); })
                .filter(function (root) { return root.path.length > 0; });
        } });
        return wrapper;
    }

    /** The loaded document with every field this page shows replaced by what is in the form. */
    function collect() {
        var result = JSON.parse(JSON.stringify(loaded));
        inputs.forEach(function (input) {
            var target = input.section.key ? (result[input.section.key] = result[input.section.key] || {}) : result;
            var value = input.read();
            if (value === undefined) { delete target[input.field.key]; } else { target[input.field.key] = value; }
        });
        return result;
    }

    // -- moving with the remote --------------------------------------------------------

    function stops(line) {
        return Array.prototype.filter.call(line.querySelectorAll('input, button, a'), function (node) {
            return !node.disabled && node.offsetParent !== null;
        });
    }

    function lines() {
        return Array.prototype.filter.call(document.querySelectorAll('.nav-line'), function (line) {
            return stops(line).length > 0;
        });
    }

    function focusFirst(line) {
        var targets = line ? stops(line) : [];
        if (targets.length) { show(targets[0]); }
    }

    function show(node) {
        node.focus({ preventScroll: true });
        node.scrollIntoView({ block: 'center' });
        mark(node);
    }

    /**
     * The focus is drawn from a class of the page's own rather than from
     * :focus, which a browser stops showing while its window is not the
     * active one: on a television that can be most of the time.
     */
    function mark(node) {
        var previous = document.querySelector('.nav-focus');
        if (previous) { previous.classList.remove('nav-focus'); }
        if (node && node.classList) { node.classList.add('nav-focus'); }
    }

    document.addEventListener('focusin', function (event) { mark(event.target); });

    function lineOf(node) {
        return node && node.closest ? node.closest('.nav-line') : null;
    }

    function moveLine(step) {
        var all = lines();
        var current = lineOf(document.activeElement);
        var index = all.indexOf(current);
        if (index < 0) { focusFirst(all[0]); return; }
        var column = stops(current).indexOf(document.activeElement);
        var next = all[Math.max(0, Math.min(all.length - 1, index + step))];
        var targets = stops(next);
        show(targets[Math.min(Math.max(column, 0), targets.length - 1)]);
    }

    function moveAlong(step) {
        var current = lineOf(document.activeElement);
        if (!current) { return; }
        var targets = stops(current);
        var index = targets.indexOf(document.activeElement) + step;
        if (index >= 0 && index < targets.length) { show(targets[index]); }
    }

    function leave() {
        if (dirty && !leaveWarned) {
            leaveWarned = true;
            message('Not saved yet. Back again leaves without saving.', true);
            return;
        }
        location.href = '/tv/';
    }

    document.addEventListener('keydown', function (event) {
        if (picker) { pickerKey(event); return; }
        var code = event.keyCode;
        var active = document.activeElement;
        var back = code === KEY.TIZEN_BACK || code === KEY.ESCAPE || code === KEY.BACKSPACE;
        if (!back) { leaveWarned = false; fullScreen(); }

        if (editing) {
            // Typing: the field keeps its keys, except those that end typing.
            // The television's on-screen keyboard is put away with its Done key
            // or with Back, and both keep what was typed; only Escape on a
            // keyboard, or the on-screen Cancel, puts back what was there.
            if (code === KEY.ENTER || code === KEY.IME_DONE || code === KEY.TIZEN_BACK) {
                event.preventDefault();
                closeTyping(true);
                return;
            }
            if (code === KEY.ESCAPE || code === KEY.IME_CANCEL) { event.preventDefault(); closeTyping(false); return; }
            if (code === KEY.UP || code === KEY.DOWN) {
                event.preventDefault();
                closeTyping(true);
                moveLine(code === KEY.UP ? -1 : 1);
            }
            return;
        }

        switch (code) {
            case KEY.UP: event.preventDefault(); moveLine(-1); return;
            case KEY.DOWN: event.preventDefault(); moveLine(1); return;
            case KEY.LEFT: event.preventDefault(); moveAlong(-1); return;
            case KEY.RIGHT: event.preventDefault(); moveAlong(1); return;
            case KEY.ENTER:
                if (active && active.classList && active.classList.contains('settings-text')) {
                    event.preventDefault();
                    openForTyping(active);
                } else if (active && active.type === 'checkbox') {
                    event.preventDefault();
                    active.checked = !active.checked;
                    active.dispatchEvent(new Event('change', { bubbles: true }));
                }
                // Buttons answer OK themselves.
                return;
            default:
                if (back) { event.preventDefault(); leave(); return; }
                // A key typed into a closed field opens it, on a computer's keyboard.
                if (active && active.classList && active.classList.contains('settings-text')
                        && event.key && event.key.length === 1 && !event.ctrlKey && !event.metaKey && !event.altKey) {
                    openForTyping(active);
                }
        }
    });

    // -- loading and saving ------------------------------------------------------------

    function load(note) {
        message('Loading…');
        fetch('/api/settings')
            .then(function (response) { return response.json(); })
            .then(function (body) {
                loaded = body.settings;
                document.getElementById('file').textContent = body.file
                    ? 'Saved to ' + body.file + '. The settings not shown here are set in that file, as text;'
                        + ' the server reads it when it starts.'
                    : 'This server was not started from a file it can change; the settings can only be looked at.';
                render(loaded, body.editable);
                showTab(activeTab || location.hash.replace(/^#/, ''));
                document.getElementById('save').disabled = !body.editable;
                dirty = false;
                message(note || '');
                show(document.getElementById('tab-' + activeTab));
            })
            .catch(function () { message('The server is not answering', true); });
    }

    function waitForRestart(port) {
        var samePort = String(port) === (location.port || (location.protocol === 'https:' ? '443' : '80'));
        var base = location.protocol + '//' + location.hostname + ':' + port;
        var tries = 0;
        (function poll() {
            tries += 1;
            fetch(base + '/api/settings', { mode: samePort ? 'same-origin' : 'no-cors' })
                .then(function () {
                    if (samePort) {
                        load('Saved. The server restarted with the new settings.');
                    } else {
                        location.href = base + '/tv/settings';
                    }
                })
                .catch(function () {
                    if (tries > 40) {
                        message('Saved, but the server has not come back on port ' + port + ' yet.', true);
                    } else {
                        setTimeout(poll, 500);
                    }
                });
        })();
    }

    document.getElementById('form').addEventListener('submit', function (event) {
        event.preventDefault();
        closeTyping(true);
        message('Saving…');
        fetch('/api/settings', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'X-Aurora-Settings': '1' },
            body: JSON.stringify(collect())
        })
            .then(function (response) { return response.json(); })
            .then(function (body) {
                if (body.error) { message(body.error, true); return; }
                dirty = false;
                message('Saved. Restarting…');
                // Give the old server a moment to go before asking the new one.
                setTimeout(function () { waitForRestart(body.port); }, 1200);
            })
            .catch(function () { message('The server is not answering', true); });
    });

    document.getElementById('back').addEventListener('click', leave);

    load();
})();
