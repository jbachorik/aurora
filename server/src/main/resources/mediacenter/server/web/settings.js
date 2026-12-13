/*
 * The settings page: every setting in tv.json, edited in a form.
 *
 * The server sends the settings with every default written out; this page
 * shows the ones it knows, in sections, and sends the whole document back.
 * Settings it does not know are sent back as they came. No framework and no
 * build step: this file is served as it is.
 */
(function () {
    'use strict';

    // type: text, number, bool, list (one entry per line), roots, secret
    var SECTIONS = [
        { title: 'Library', key: null, fields: [
            { key: 'mediaRoots', type: 'roots', label: 'Media roots',
              help: 'The folders the television shows, exactly as they are on disk.' },
            { key: 'hiddenFolderNames', type: 'list', label: 'Hidden folders',
              help: 'Folder names never shown. Names starting with _ are always hidden.' },
            { key: 'stateDirectory', type: 'text', label: 'State folder',
              help: 'Where watched marks, history, caches and logs are kept.' }
        ] },
        { title: 'Server', key: 'server', fields: [
            { key: 'bindAddress', type: 'text', label: 'Listen on', help: '0.0.0.0 is every network.' },
            { key: 'port', type: 'number', label: 'Port', step: 1 },
            { key: 'listingTimeoutSeconds', type: 'number', label: 'Folder wait (seconds)',
              help: 'How long a request waits for a slow folder before the page shows "loading".' },
            { key: 'listingMaxAgeSeconds', type: 'number', label: 'Folder freshness (seconds)',
              help: 'How long a folder listing is served from memory before it is read again.' }
        ] },
        { title: 'Converting on demand', key: 'conversion', fields: [
            { key: 'enabled', type: 'bool', label: 'Convert videos the television cannot play',
              help: 'The converted MP4 replaces the original, which is deleted once the result has passed every check.' },
            { key: 'streamOnlyFolders', type: 'list', label: 'Stream-only folders',
              help: 'Converted only to watch; the originals are never touched. Relative to a media root, e.g. camera.' },
            { key: 'excludedFolders', type: 'list', label: 'Never-convert folders', help: 'Relative to a media root.' },
            { key: 'workDirectory', type: 'text', label: 'Work folder', help: 'Local disk for the live stream and the result.' },
            { key: 'ffmpegPath', type: 'text', label: 'ffmpeg',
              help: 'Leave empty to use the ingest tool\'s, one found on this machine, or one downloaded.' },
            { key: 'ffprobePath', type: 'text', label: 'ffprobe', help: 'Leave empty for the one beside ffmpeg.' },
            { key: 'downloadFfmpeg', type: 'bool', label: 'Download ffmpeg when it is not on this machine' },
            { key: 'ffmpegDownloadUrl', type: 'text', label: 'ffmpeg download from',
              help: 'A release folder holding the archives and their checksums.sha256.' },
            { key: 'minimumFreeSpaceGb', type: 'number', label: 'Keep free on the library (GB)' },
            { key: 'timeoutMinutes', type: 'number', label: 'Longest conversion (minutes)' },
            { key: 'verifyDecode', type: 'bool', label: 'Decode the result end to end before the original goes' },
            { key: 'subtitleCharset', type: 'text', label: 'Subtitle encoding',
              help: 'Assumed for subtitle files that are not UTF-8, e.g. windows-1250.' }
        ] },
        { title: 'Ingest tool', key: 'ingest', fields: [
            { key: 'watchedFolders', type: 'list', label: 'Download folders' },
            { key: 'ingestedFolder', type: 'text', label: 'Processed downloads go to',
              help: 'A folder inside each download folder.' },
            { key: 'libraryRoot', type: 'text', label: 'Library' },
            { key: 'seriesFolder', type: 'text', label: 'Series folder' },
            { key: 'moviesFolder', type: 'text', label: 'Films folder' },
            { key: 'excludedFolders', type: 'list', label: 'Never file into' },
            { key: 'inboxFolder', type: 'text', label: 'Unsure files go to' },
            { key: 'originalsFolder', type: 'text', label: 'In-place originals go to' },
            { key: 'workDirectory', type: 'text', label: 'Work folder' },
            { key: 'ffmpegPath', type: 'text', label: 'ffmpeg' },
            { key: 'ffprobePath', type: 'text', label: 'ffprobe' },
            { key: 'ledgerFile', type: 'text', label: 'Ledger file' },
            { key: 'stableMinutes', type: 'number', label: 'Finished downloading after (minutes untouched)' },
            { key: 'pollSeconds', type: 'number', label: 'Watch mode looks every (seconds)' },
            { key: 'ffmpegTimeoutMinutes', type: 'number', label: 'Longest ffmpeg run (minutes)' },
            { key: 'confidenceThreshold', type: 'number', label: 'Trust the model from (0–1)', step: 0.05 },
            { key: 'subtitleCharset', type: 'text', label: 'Subtitle encoding' },
            { key: 'ollamaEndpoint', type: 'text', label: 'Ollama address' },
            { key: 'ollamaModel', type: 'text', label: 'Ollama model' },
            { key: 'ollamaApiKey', type: 'secret', label: 'Ollama API key' },
            { key: 'tvdbApiKey', type: 'secret', label: 'TheTVDB API key' },
            { key: 'tmdbApiKey', type: 'secret', label: 'TMDB API key' }
        ] }
    ];

    var ROOT_TYPES = ['general', 'movies', 'tv'];

    var loaded = null;   // the document as the server sent it
    var inputs = [];     // { section, field, read: function () -> value }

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

    function render(document_, editable) {
        var container = document.getElementById('sections');
        container.innerHTML = '';
        inputs = [];
        SECTIONS.forEach(function (section) {
            var values = section.key ? (document_[section.key] || {}) : document_;
            var fieldset = element('fieldset', 'settings-section');
            fieldset.appendChild(element('legend', null, section.title));
            section.fields.forEach(function (field) {
                fieldset.appendChild(row(section, field, values[field.key]));
            });
            fieldset.disabled = !editable;
            container.appendChild(fieldset);
        });
    }

    function row(section, field, value) {
        var id = (section.key || 'top') + '-' + field.key;
        var wrapper = element('div', 'settings-row' + (field.type === 'bool' ? ' settings-bool' : ''));
        var label = element('label', null, field.label);
        label.htmlFor = id;
        var control;
        var read;
        switch (field.type) {
            case 'bool':
                control = element('input');
                control.type = 'checkbox';
                control.checked = value === true;
                read = function () { return control.checked; };
                break;
            case 'number':
                control = element('input');
                control.type = 'number';
                control.step = field.step || 'any';
                control.min = 0;
                control.value = value === undefined || value === null ? '' : value;
                read = function () { return control.value === '' ? undefined : Number(control.value); };
                break;
            case 'list':
                control = element('textarea');
                control.rows = Math.max(2, (value || []).length + 1);
                control.value = (value || []).join('\n');
                read = function () {
                    return control.value.split('\n').map(function (line) { return line.trim(); })
                        .filter(function (line) { return line.length > 0; });
                };
                break;
            case 'roots':
                return rootsRow(section, field, value || []);
            default:
                control = element('input');
                control.type = field.type === 'secret' ? 'password' : 'text';
                control.value = value === undefined || value === null ? '' : value;
                read = function () { return control.value.trim(); };
        }
        control.id = id;
        if (field.type === 'bool') {
            wrapper.appendChild(control);
            wrapper.appendChild(label);
        } else {
            wrapper.appendChild(label);
            wrapper.appendChild(control);
        }
        if (field.help) { wrapper.appendChild(element('div', 'settings-help', field.help)); }
        inputs.push({ section: section, field: field, read: read });
        return wrapper;
    }

    function rootsRow(section, field, roots) {
        var wrapper = element('div', 'settings-row');
        wrapper.appendChild(element('label', null, field.label));
        var list = element('div', 'settings-roots');
        wrapper.appendChild(list);
        function addRoot(root) {
            var line = element('div', 'settings-root');
            var name = element('input');
            name.placeholder = 'Name';
            name.value = root.name || '';
            var path = element('input');
            path.placeholder = 'Path, e.g. \\\\nas\\video';
            path.value = root.path || '';
            var type = element('select');
            ROOT_TYPES.forEach(function (option) {
                var choice = element('option', null, option);
                choice.value = option;
                choice.selected = (root.type || 'general') === option;
                type.appendChild(choice);
            });
            var remove = element('button', 'settings-small', 'Remove');
            remove.type = 'button';
            remove.addEventListener('click', function () { list.removeChild(line); });
            [name, path, type, remove].forEach(function (node) { line.appendChild(node); });
            line.read = function () {
                return { name: name.value.trim(), path: path.value.trim(), type: type.value };
            };
            list.appendChild(line);
        }
        roots.forEach(addRoot);
        var add = element('button', 'settings-small', 'Add a media root');
        add.type = 'button';
        add.addEventListener('click', function () { addRoot({}); });
        wrapper.appendChild(add);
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

    function load() {
        message('Loading…');
        fetch('/api/settings')
            .then(function (response) { return response.json(); })
            .then(function (body) {
                loaded = body.settings;
                document.getElementById('file').textContent = body.file
                    ? 'Saved to ' + body.file
                    : 'This server was not started from a file it can change; the settings can only be looked at.';
                render(loaded, body.editable);
                document.getElementById('save').disabled = !body.editable;
                message('');
            })
            .catch(function () { message('The server is not answering', true); });
    }

    function waitForRestart(port) {
        var target = location.protocol + '//' + location.hostname + ':' + port + '/settings';
        var tries = 0;
        (function poll() {
            tries += 1;
            fetch(location.protocol + '//' + location.hostname + ':' + port + '/api/settings', { mode: 'no-cors' })
                .then(function () {
                    if (String(port) === (location.port || (location.protocol === 'https:' ? '443' : '80'))) {
                        message('Saved. The server restarted with the new settings.');
                        load();
                    } else {
                        location.href = target;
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
        message('Saving…');
        fetch('/api/settings', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'X-Aurora-Settings': '1' },
            body: JSON.stringify(collect())
        })
            .then(function (response) { return response.json(); })
            .then(function (body) {
                if (body.error) { message(body.error, true); return; }
                message('Saved. Restarting…');
                // Give the old server a moment to go before asking the new one.
                setTimeout(function () { waitForRestart(body.port); }, 1200);
            })
            .catch(function () { message('The server is not answering', true); });
    });

    load();
})();
