/*
 * The settings page: every setting in tv.json, edited in a form.
 *
 * It works the same with a television's remote as with a mouse or keyboard:
 * up and down move from line to line, left and right along a line, OK edits
 * a field, ticks a box or presses a button, and Back leaves. A text field
 * opens for typing only on OK (or a click, or a key typed into it), so that
 * moving past one does not bring up the television's keyboard.
 *
 * The server sends the settings with every default written out; this page
 * shows the ones it knows, in sections, and sends the whole document back.
 * Settings it does not know are sent back as they came. No framework and no
 * build step: this file is served as it is.
 */
(function () {
    'use strict';

    // Key codes rather than names: a television's remote reports numbers.
    var KEY = { LEFT: 37, UP: 38, RIGHT: 39, DOWN: 40, ENTER: 13, BACKSPACE: 8, ESCAPE: 27, TIZEN_BACK: 10009,
        IME_DONE: 65376, IME_CANCEL: 65385 };

    // One tab at a time; on each, the settings most often changed come first
    // and the rest (more: true) wait behind "More settings". A group says
    // which part of tv.json its fields live in (key; null for the top level).
    // type: text, number, bool, list (one entry per line), roots, secret
    var TABS = [
        { id: 'library', title: 'Library', groups: [
            { key: null, fields: [
                { key: 'mediaRoots', type: 'roots', label: 'Media roots',
                  help: 'The folders the television shows, exactly as they are on disk.' },
                { key: 'hiddenFolderNames', type: 'list', label: 'Hidden folders', item: 'folder name',
                  help: 'Folder names never shown. Names starting with _ are always hidden.' }
            ] },
            { key: 'photos', title: 'Photographs', fields: [
                { key: 'slideshowSeconds', type: 'number', label: 'Slideshow: seconds per photograph' },
                { key: 'cacheMegabytes', type: 'number', label: 'Room for small copies (MB)',
                  help: 'Photographs are made small enough for the television when first shown, and kept on this computer; past this, the ones looked at longest ago go.' },
                { key: 'soundtrack', type: 'text', label: 'Slideshow music folder', browse: true,
                  help: 'Played shuffled during slideshows, from this folder and the folders in it. Leave empty for none. Down skips a track.' },
                { key: 'describe', type: 'bool', label: 'Describe each photograph',
                  help: 'Ollama\'s vision model writes a line about each photograph when it is first shown; the photograph is sent to it, small. Counted under model usage.' },
                { key: 'labelAll', type: 'bool', label: 'Label every photograph, for finding them',
                  help: 'In the background, Ollama\'s vision model tags every photograph in the photo roots with what it shows and how many people are in it, so a slideshow can be made of what you ask for. Takes days for a large collection; counted under model usage.' },
                { key: 'turnByModel', type: 'bool', label: 'Turn photographs the right way up',
                  help: 'While labelling, the vision model also finds photographs stored on their side or upside down without saying so; they are shown the right way up. The files are not changed.' },
                { key: 'labellingMegabits', type: 'number', label: 'Network the labelling may take (Mbit/s)',
                  help: 'Reading the photographs from their share is held to this, so the rest of the house keeps its network.' },
                { key: 'places', type: 'bool', label: 'Name where photographs were taken',
                  help: 'From their GPS position and a list of towns downloaded once to this computer; the positions stay here.' },
                { key: 'placesUrl', type: 'text', label: 'List of towns', more: true,
                  help: 'GeoNames\' places of a thousand people or more (CC BY 4.0), or another file in its format.' },
                { key: 'cacheDirectory', type: 'text', label: 'Small copies folder', more: true, browse: true,
                  help: 'On this computer\'s own disk.' }
            ] },
            { key: 'music', title: 'Music', fields: [
                { key: 'coverArt', type: 'bool', label: 'Look up covers for music folders without a picture',
                  help: 'From Deezer\'s catalogue, by artist and album; kept on this computer.' },
                { key: 'lyrics', type: 'bool', label: 'Look up lyrics',
                  help: 'From LRCLIB, timed to the music where it has them; kept on this computer.' },
                { key: 'smartSoundtrack', type: 'bool', label: 'Choose slideshow music to suit the photographs',
                  help: 'Ollama\'s model labels the music once, then picks what fits each slideshow.' },
                { key: 'artistInfo', type: 'bool', label: 'Look up artists on Wikipedia',
                  help: 'Shown beside an artist\'s folder, with facts Ollama\'s model picks out of the article; kept on this computer.' },
                { key: 'coverArtUrl', type: 'text', label: 'Music catalogue', more: true },
                { key: 'lyricsUrl', type: 'text', label: 'Lyrics service', more: true },
                { key: 'artistInfoUrl', type: 'text', label: 'Wikipedia', more: true }
            ] }
        ] },
        { id: 'converting', title: 'Converting', groups: [
            { key: 'conversion', fields: [
                { key: 'enabled', type: 'bool', label: 'Convert videos the television cannot play',
                  help: 'The converted MP4 replaces the original, which is deleted once the result has passed every check.' },
                { key: 'streamOnlyFolders', type: 'list', label: 'Stream-only folders', item: 'folder',
                  help: 'Converted only to watch; the originals are never touched. Relative to a media root, e.g. camera.' },
                { key: 'excludedFolders', type: 'list', label: 'Never-convert folders', item: 'folder',
                  help: 'Relative to a media root.' },
                { key: 'minimumFreeSpaceGb', type: 'number', label: 'Keep free on the library (GB)' },
                { key: 'subtitleCharset', type: 'text', label: 'Subtitle encoding',
                  help: 'Assumed for subtitle files that are not UTF-8, e.g. windows-1250.' },
                { key: 'verifyDecode', type: 'bool', label: 'Decode the result end to end before the original goes', more: true },
                { key: 'timeoutMinutes', type: 'number', label: 'Longest conversion (minutes)', more: true },
                { key: 'workDirectory', type: 'text', label: 'Work folder', more: true,
                  help: 'Local disk for the live stream and the result.', browse: true },
                { key: 'ffmpegPath', type: 'text', label: 'ffmpeg', more: true,
                  help: 'Leave empty to use the ingest tool\'s, one found on this machine, or one downloaded.' },
                { key: 'ffprobePath', type: 'text', label: 'ffprobe', more: true, help: 'Leave empty for the one beside ffmpeg.' },
                { key: 'downloadFfmpeg', type: 'bool', label: 'Download ffmpeg when it is not on this machine', more: true },
                { key: 'ffmpegDownloadUrl', type: 'text', label: 'ffmpeg download from', more: true,
                  help: 'A release folder holding the archives and their checksums.sha256.' }
            ] }
        ] },
        { id: 'ingest', title: 'Ingest tool', groups: [
            { key: 'ingest', title: 'Filing downloads', fields: [
                { key: 'watchedFolders', type: 'list', label: 'Download folders', item: 'folder', browse: true },
                { key: 'libraryRoot', type: 'text', label: 'Library', browse: true },
                { key: 'seriesFolder', type: 'text', label: 'Series folder' },
                { key: 'moviesFolder', type: 'text', label: 'Films folder' },
                { key: 'excludedFolders', type: 'list', label: 'Never file into', item: 'folder' },
                { key: 'inboxFolder', type: 'text', label: 'Unsure files go to' },
                { key: 'originalsFolder', type: 'text', label: 'In-place originals go to' },
                { key: 'ingestedFolder', type: 'text', label: 'Processed downloads go to', more: true,
                  help: 'A folder inside each download folder.' },
                { key: 'stableMinutes', type: 'number', label: 'Finished downloading after (minutes untouched)', more: true },
                { key: 'pollSeconds', type: 'number', label: 'Watch mode looks every (seconds)', more: true },
                { key: 'workDirectory', type: 'text', label: 'Work folder', more: true, browse: true },
                { key: 'ledgerFile', type: 'text', label: 'Ledger file', more: true },
                { key: 'ffmpegPath', type: 'text', label: 'ffmpeg', more: true },
                { key: 'ffprobePath', type: 'text', label: 'ffprobe', more: true },
                { key: 'ffmpegTimeoutMinutes', type: 'number', label: 'Longest ffmpeg run (minutes)', more: true },
                { key: 'subtitleCharset', type: 'text', label: 'Subtitle encoding', more: true }
            ] },
            { key: 'ingest', title: 'Recognising titles', fields: [
                { key: 'confidenceThreshold', type: 'number', label: 'Trust the model from (0–1)', step: 0.05,
                  help: 'The keys and the model are on the Scraping tab.' }
            ] }
        ] },
        { id: 'scraping', title: 'Scraping', groups: [
            { key: 'scraper', title: 'Titles and posters', fields: [
                { key: 'enabled', type: 'bool', label: 'Find titles and posters for TV and movie roots',
                  help: 'Kept in the state folder: the media is only read.' },
                { key: 'tmdbApiKey', type: 'secret', label: 'TMDB API key' },
                { key: 'tvdbApiKey', type: 'secret', label: 'TheTVDB API key',
                  help: 'One of the two is needed; TheTVDB is used when both are set.' }
            ] },
            { key: 'scraper', title: 'Reading messy names (Ollama)', fields: [
                { key: 'ollamaApiKey', type: 'secret', label: 'Ollama API key' },
                { key: 'ollamaModel', type: 'text', label: 'Ollama model', more: true },
                { key: 'ollamaVisionModel', type: 'text', label: 'Ollama model that looks at frames', more: true,
                  help: 'Tells a cartoon from a live-action film of the same name.' },
                { key: 'ollamaEndpoint', type: 'text', label: 'Ollama address', more: true },
                { key: 'ollamaPricePerMillionTokens', type: 'number', label: 'Ollama price per million tokens ($)',
                  step: 0.001, more: true, help: 'For the cost shown below; 0 for a subscription.' },
                { key: 'ollamaPriceOnDefapiPerMillionTokens', type: 'number',
                  label: 'Same work on DefAPI, price per million tokens ($)', step: 0.001, more: true,
                  help: 'Adds what Ollama\'s tokens would have cost on DefAPI to the table below; 0 leaves it out.' }
            ] },
            { key: 'scraper', title: 'Second opinion on unsure matches (Jev)', fields: [
                { key: 'jevApiKey', type: 'secret', label: 'Jev API key',
                  help: 'Asked only when a title cannot be settled otherwise.' },
                { key: 'jevModel', type: 'text', label: 'Jev model', more: true },
                { key: 'jevEndpoint', type: 'text', label: 'Jev address', more: true },
                { key: 'jevPricePerMillionTokens', type: 'number', label: 'Jev price per million tokens ($)',
                  step: 0.001, more: true }
            ] }
        ], usage: true },
        { id: 'server', title: 'Server', groups: [
            { key: 'server', fields: [
                { key: 'bindAddress', type: 'text', label: 'Listen on', help: '0.0.0.0 is every network.' },
                { key: 'port', type: 'number', label: 'Port', step: 1 },
                { key: 'listingTimeoutSeconds', type: 'number', label: 'Folder wait (seconds)', more: true,
                  help: 'How long a request waits for a slow folder before the page shows "loading".' },
                { key: 'listingMaxAgeSeconds', type: 'number', label: 'Folder freshness (seconds)', more: true,
                  help: 'How long a folder listing is served from memory before it is read again.' }
            ] },
            { key: null, fields: [
                { key: 'stateDirectory', type: 'text', label: 'State folder', browse: true,
                  help: 'Where watched marks, history, caches and logs are kept.' }
            ] }
        ] }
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

            var more = element('div', 'settings-more');
            more.hidden = true;
            tab.groups.forEach(function (group) {
                var values = group.key ? (document_[group.key] || {}) : document_;
                var basics = group.fields.filter(function (field) { return !field.more; });
                var extras = group.fields.filter(function (field) { return field.more; });
                var heading = group.title ? element('h2', 'settings-group', group.title) : null;
                if (heading) { panel.appendChild(heading); }
                basics.forEach(function (field) { panel.appendChild(row(group, field, values[field.key])); });
                if (extras.length) {
                    if (group.title) { more.appendChild(element('h2', 'settings-group', group.title)); }
                    extras.forEach(function (field) { more.appendChild(row(group, field, values[field.key])); });
                }
            });
            if (more.children.length) {
                var toggleLine = element('div', 'nav-line settings-toggle');
                var toggle = button('More settings', 'settings-small', function () {
                    more.hidden = !more.hidden;
                    toggle.textContent = more.hidden ? 'More settings' : 'Fewer settings';
                    if (!more.hidden) { focusFirst(lines()[lines().indexOf(toggleLine) + 1]); }
                }, true);
                toggleLine.appendChild(toggle);
                panel.appendChild(toggleLine);
                panel.appendChild(more);
            }
            if (tab.usage) { panel.appendChild(usageBlock()); }
            container.appendChild(panel);
        });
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
        location.href = '/';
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
                    ? 'Saved to ' + body.file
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
                        location.href = base + '/settings';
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
