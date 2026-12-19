/*
 * Every setting, and the status: the web app's own settings, which leave
 * nothing to the file. The server sends the settings with every default
 * written out; each one gets a field fitting its value, with a label and help
 * where this page knows the setting, and a label made from its name where it
 * does not, so a setting added to the server shows here without a change.
 * Saving sends the whole document back, as the television's page does.
 */
import { element, button, toast } from './app.js';

// -- what is known about the settings ------------------------------------------------------------

/** The parts of the file, in the order shown; key null is the file's top level. */
const SECTIONS = [
    { id: 'library', key: null, title: 'Library' },
    { id: 'photos', key: 'photos', title: 'Photographs' },
    { id: 'music', key: 'music', title: 'Music' },
    { id: 'conversion', key: 'conversion', title: 'Converting' },
    { id: 'scraper', key: 'scraper', title: 'Titles and models' },
    { id: 'server', key: 'server', title: 'Server' },
    { id: 'ingest', key: 'ingest', title: 'Ingest tool' }
];

/** Labels and help, by section id and setting; the rest are named from their keys. */
const FIELDS = {
    library: {
        mediaRoots: { label: 'Media roots', help: 'The folders the library shows, exactly as they are on disk.' },
        hiddenFolderNames: { label: 'Hidden folders', help: 'Folder names never shown, one per line. Names starting with _ are always hidden.' },
        stateDirectory: { label: 'State folder', help: 'Where watched marks, history, caches and logs are kept.' }
    },
    photos: {
        slideshowSeconds: { label: 'Slideshow: seconds per photograph' },
        soundtrack: { label: 'Slideshow music folder', help: 'Played shuffled during slideshows, from this folder and the folders in it. Empty for none.' },
        describe: { label: 'Describe each photograph', help: 'Ollama\'s vision model writes a line about each photograph when it is first shown; the photograph is sent to it, small.' },
        labelAll: { label: 'Label every photograph, for finding them', help: 'In the background, the vision model tags every photograph with what it shows. Takes days for a large collection; Status shows how far it is.' },
        turnByModel: { label: 'Turn photographs the right way up', help: 'While labelling, the vision model also finds photographs stored on their side or upside down. The files are not changed.' },
        labellingMegabits: { label: 'Network the labelling may take (Mbit/s)', help: 'Reading the photographs from their share is held to this, so the rest of the house keeps its network.' },
        places: { label: 'Name where photographs were taken', help: 'From their GPS position and a list of towns downloaded once to this computer.' },
        placesUrl: { label: 'List of towns', help: 'GeoNames\' places of a thousand people or more (CC BY 4.0), or another file in its format.' },
        cacheMegabytes: { label: 'Room for small copies (MB)', help: 'Photographs are made small enough for the screen when first shown, and kept; past this, the ones looked at longest ago go.' },
        cacheDirectory: { label: 'Small copies folder', help: 'On this computer\'s own disk.' }
    },
    music: {
        coverArt: { label: 'Look up covers for music folders without a picture', help: 'From Deezer\'s catalogue, by artist and album.' },
        lyrics: { label: 'Look up lyrics', help: 'From LRCLIB, timed to the music where it has them.' },
        smartSoundtrack: { label: 'Choose slideshow music to suit the photographs', help: 'Ollama\'s model labels the music once, then picks what fits each slideshow.' },
        slideshowEnergy: { label: 'Slideshow music: liveliest track (1–5)', help: '1 is very quiet, 5 loud and fast, as the model labelled each track. 2 keeps it soft.' },
        slideshowSkip: { label: 'Slideshow music: never play', help: 'Artists (their folder names) and genres, one per line; a genre matches any that contains it, so metal also skips heavy metal.' },
        artistInfo: { label: 'Look up artists on Wikipedia' },
        coverArtUrl: { label: 'Music catalogue' },
        lyricsUrl: { label: 'Lyrics service' },
        artistInfoUrl: { label: 'Wikipedia' },
        radio: { label: 'Internet radio', help: 'A music root starts with Radio: stations found in radio-browser\'s free directory, played through this computer.' },
        radioDirectoryUrl: { label: 'Station directory', help: 'radio-browser\'s API, or another server of it.' }
    },
    conversion: {
        enabled: { label: 'Convert videos the television cannot play', help: 'The converted MP4 replaces the original, which is deleted once the result has passed every check.' },
        streamOnlyFolders: { label: 'Stream-only folders', help: 'Converted only to watch; the originals are never touched. Relative to a media root, one per line.' },
        excludedFolders: { label: 'Never-convert folders', help: 'Relative to a media root, one per line.' },
        minimumFreeSpaceGb: { label: 'Keep free on the library (GB)' },
        subtitleCharset: { label: 'Subtitle encoding', help: 'Assumed for subtitle files that are not UTF-8, e.g. windows-1250.' },
        verifyDecode: { label: 'Decode the result end to end before the original goes' },
        timeoutMinutes: { label: 'Longest conversion (minutes)' },
        workDirectory: { label: 'Work folder', help: 'Local disk for the live stream and the result.' },
        ffmpegPath: { label: 'ffmpeg', help: 'Empty to use one found on this machine, or one downloaded.' },
        ffprobePath: { label: 'ffprobe', help: 'Empty for the one beside ffmpeg.' },
        downloadFfmpeg: { label: 'Download ffmpeg when it is not on this machine' },
        ffmpegDownloadUrl: { label: 'ffmpeg download from', help: 'A release folder holding the archives and their checksums.sha256.' }
    },
    scraper: {
        enabled: { label: 'Find titles and posters for TV and movie roots', help: 'Kept in the state folder: the media is only read.' },
        tmdbApiKey: { label: 'TMDB API key' },
        tvdbApiKey: { label: 'TheTVDB API key', help: 'One of the two is needed; TheTVDB is used when both are set.' },
        ollamaApiKey: { label: 'Ollama API key' },
        ollamaModel: { label: 'Ollama model' },
        ollamaVisionModel: { label: 'Ollama model that looks at pictures' },
        ollamaEndpoint: { label: 'Ollama address' },
        ollamaPricePerMillionTokens: { label: 'Ollama price per million tokens ($)', help: '0 for a subscription.' },
        ollamaPriceOnDefapiPerMillionTokens: { label: 'Same work on DefAPI, price per million tokens ($)', help: '0 leaves the comparison out.' },
        jevApiKey: { label: 'Jev API key', help: 'A second opinion, asked only when a title cannot be settled otherwise.' },
        jevModel: { label: 'Jev model' },
        jevEndpoint: { label: 'Jev address' },
        jevPricePerMillionTokens: { label: 'Jev price per million tokens ($)' },
        pickFilmSearchUrl: { label: 'Look up today\'s films at', help: 'An address with {title} where the title goes, e.g. https://example.com/search/{title}; {year} is the year. Empty for no Look it up.' },
        pickSeriesSearchUrl: { label: 'Look up today\'s series at', help: 'The same for series; empty for no Look it up on them.' }
    },
    server: {
        bindAddress: { label: 'Listen on', help: '0.0.0.0 is every network.' },
        port: { label: 'Port' },
        listingTimeoutSeconds: { label: 'Folder wait (seconds)', help: 'How long a request waits for a slow folder before the page shows "loading".' },
        listingMaxAgeSeconds: { label: 'Folder freshness (seconds)', help: 'How long a folder listing is served from memory before it is read again.' }
    },
    ingest: {
        watchedFolders: { label: 'Download folders', help: 'One per line.' },
        libraryRoot: { label: 'Library' },
        seriesFolder: { label: 'Series folder' },
        moviesFolder: { label: 'Films folder' },
        excludedFolders: { label: 'Never file into', help: 'One per line.' },
        inboxFolder: { label: 'Unsure files go to' },
        originalsFolder: { label: 'In-place originals go to' },
        ingestedFolder: { label: 'Processed downloads go to', help: 'A folder inside each download folder.' },
        stableMinutes: { label: 'Finished downloading after (minutes untouched)' },
        pollSeconds: { label: 'Watch mode looks every (seconds)' },
        confidenceThreshold: { label: 'Trust the model from (0–1)' },
        workDirectory: { label: 'Work folder' },
        ledgerFile: { label: 'Ledger file' },
        ffmpegPath: { label: 'ffmpeg' },
        ffprobePath: { label: 'ffprobe' },
        ffmpegTimeoutMinutes: { label: 'Longest ffmpeg run (minutes)' },
        subtitleCharset: { label: 'Subtitle encoding' }
    }
};

const SECRET = /ApiKey$/;
const MASK = '********';
const ROOT_TYPES = ['general', 'movies', 'tv', 'photos', 'music'];

/** "listingTimeoutSeconds" as "Listing timeout seconds". */
function named(key) {
    const words = key.replace(/([a-z0-9])([A-Z])/g, '$1 $2').replace(/Url$/, 'URL').toLowerCase();
    return words.charAt(0).toUpperCase() + words.slice(1);
}

// -- the page ------------------------------------------------------------------------------------------

let loaded = null;     // { settings, file, editable } as the server sent them
let readers = [];      // { section, key, read }
let dirty = false;

/** Whether the settings may be left: asks first when something was changed and not saved. */
export function leaveSettings() {
    if (!dirty) { return true; }
    if (confirm('Leave without saving the changes?')) { dirty = false; return true; }
    return false;
}

window.addEventListener('beforeunload', (event) => { if (dirty) { event.preventDefault(); } });

export async function renderSettings(view, part, alive) {
    if (!loaded || !dirty) {
        view.textContent = '';
        view.appendChild(element('div', 'loading', 'Loading…'));
        const response = await fetch('/api/settings');
        loaded = await response.json();
        if (!alive()) { return; }
        draw(view);
    }
    showPart(part || SECTIONS[0].id);
}

function draw(view) {
    view.textContent = '';
    readers = [];
    dirty = false;
    view.appendChild(element('h1', null, 'Settings'));
    view.appendChild(element('p', 'settings-file', loaded.file
        ? 'Saved to ' + loaded.file + '. Saving restarts the server.'
        : 'This server was not started from a file it can change; the settings can only be looked at.'));
    const layout = element('div', 'settings-layout');
    const nav = element('nav', 'settings-nav');
    const parts = element('form');
    parts.autocomplete = 'off';
    parts.addEventListener('submit', (event) => { event.preventDefault(); save(); });
    const document_ = loaded.settings;
    const known = new Set(SECTIONS.map((section) => section.key).filter(Boolean));
    // A part of the file this page does not know yet still has a place.
    const sections = SECTIONS.concat(Object.keys(document_)
        .filter((key) => document_[key] && typeof document_[key] === 'object' && !Array.isArray(document_[key])
            && !known.has(key))
        .map((key) => ({ id: key, key, title: named(key) })));
    sections.forEach((section) => {
        const link = element('a', null, section.title);
        link.href = '#/settings/' + section.id;
        link.dataset.part = section.id;
        nav.appendChild(link);
        const box = element('fieldset', 'settings-section');
        box.style.border = '0';
        box.style.padding = '0';
        box.style.margin = '0';
        box.disabled = !loaded.editable;
        box.dataset.part = section.id;
        box.appendChild(element('h2', null, section.title));
        const values = section.key ? document_[section.key] || {} : document_;
        Object.keys(values).forEach((key) => {
            const value = values[key];
            // The top level shows its own settings; its parts have their own pages.
            if (!section.key && value && typeof value === 'object' && !Array.isArray(value)) { return; }
            box.appendChild(field(section, key, value));
        });
        box.addEventListener('input', () => changed(link));
        box.addEventListener('change', () => changed(link));
        parts.appendChild(box);
    });
    const bar = element('div', 'save-bar');
    const save_ = element('button', 'primary', 'Save and restart');
    save_.type = 'submit';
    save_.disabled = !loaded.editable;
    const message = element('span', 'message');
    message.id = 'settings-message';
    bar.append(save_, message);
    parts.appendChild(bar);
    layout.append(nav, parts);
    view.appendChild(layout);
}

function changed(link) {
    dirty = true;
    link.classList.add('changed');
}

function showPart(id) {
    document.querySelectorAll('.settings-section').forEach((box) => { box.hidden = box.dataset.part !== id; });
    document.querySelectorAll('.settings-nav a').forEach((link) => {
        link.classList.toggle('active', link.dataset.part === id);
    });
}

function message(text, isError) {
    const node = document.getElementById('settings-message');
    if (!node) { return; }
    node.textContent = text || '';
    node.className = 'message' + (isError ? ' error' : '');
}

/** A setting's field, fitting its value. */
function field(section, key, value) {
    const known = (FIELDS[section.id] || {})[key] || {};
    const id = 'setting-' + section.id + '-' + key;
    const wrapper = element('div', 'field');
    const label = element('label', null, known.label || named(key));
    label.htmlFor = id;
    label.appendChild(element('span', 'key', key));
    let read;
    if (key === 'mediaRoots' && !section.key) {
        const heading = element('div', 'field-label', known.label || named(key));
        wrapper.appendChild(heading);
        read = rootsEditor(wrapper, value || []);
    } else if (typeof value === 'boolean') {
        const line = element('label', 'switch');
        const box = element('input');
        box.type = 'checkbox';
        box.id = id;
        box.checked = value;
        line.append(box, document.createTextNode(known.label || named(key)));
        line.appendChild(element('span', 'key', key));
        wrapper.appendChild(line);
        read = () => box.checked;
    } else if (typeof value === 'number') {
        const input = element('input');
        input.type = 'number';
        input.step = 'any';
        input.id = id;
        input.value = value;
        wrapper.append(label, input);
        read = () => input.value === '' ? undefined : Number(input.value);
    } else if (Array.isArray(value) && value.every((item) => typeof item === 'string')) {
        const text = element('textarea');
        text.id = id;
        text.value = value.join('\n');
        text.rows = Math.max(3, value.length + 1);
        text.spellcheck = false;
        wrapper.append(label, text);
        read = () => text.value.split('\n').map((line) => line.trim()).filter(Boolean);
    } else if (value !== null && typeof value === 'object') {
        // Something this page has no form for: edited as JSON.
        const text = element('textarea');
        text.id = id;
        text.value = JSON.stringify(value, null, 2);
        text.spellcheck = false;
        wrapper.append(label, text);
        read = () => JSON.parse(text.value);
    } else {
        const input = element('input');
        input.type = SECRET.test(key) ? 'password' : 'text';
        input.id = id;
        input.value = value === null || value === undefined ? '' : value;
        input.spellcheck = false;
        input.autocomplete = SECRET.test(key) ? 'new-password' : 'off';
        wrapper.append(label, input);
        read = () => input.value.trim();
    }
    const help = SECRET.test(key)
        ? (known.help ? known.help + ' ' : '') + 'Shown as ' + MASK + ' when set: leave it to keep the key, type a new one, or empty it to remove it.'
        : known.help;
    if (help) { wrapper.appendChild(element('div', 'help', help)); }
    readers.push({ section, key, read });
    return wrapper;
}

/** The media roots: a name, a path and a kind each. */
function rootsEditor(wrapper, roots) {
    const list = element('div', 'roots');
    function add(root) {
        const line = element('div', 'root');
        const name = element('input');
        name.type = 'text';
        name.placeholder = 'Name';
        name.value = root.name || '';
        const path = element('input');
        path.type = 'text';
        path.placeholder = 'Path, e.g. \\\\nas\\video';
        path.value = root.path || '';
        path.spellcheck = false;
        const type = element('select');
        ROOT_TYPES.forEach((kind) => {
            const option = element('option', null, kind);
            option.value = kind;
            type.appendChild(option);
        });
        type.value = root.type || 'general';
        const remove = button('Remove', 'secondary', () => {
            line.remove();
            list.dispatchEvent(new Event('change', { bubbles: true }));
        });
        [name, path, type, remove].forEach((node) => line.appendChild(node));
        line.read = () => ({ name: name.value.trim(), path: path.value.trim(), type: type.value });
        list.appendChild(line);
        return line;
    }
    roots.forEach(add);
    wrapper.appendChild(list);
    const more = button('Add a media root', 'secondary', () => {
        add({}).querySelector('input').focus();
        list.dispatchEvent(new Event('change', { bubbles: true }));
    });
    more.style.marginTop = '8px';
    wrapper.appendChild(more);
    return () => Array.from(list.children).map((line) => line.read()).filter((root) => root.path);
}

/** The loaded document with every field replaced by what is in the form. */
function collect() {
    const result = JSON.parse(JSON.stringify(loaded.settings));
    readers.forEach(({ section, key, read }) => {
        const target = section.key ? (result[section.key] = result[section.key] || {}) : result;
        const value = read();
        if (value === undefined) { delete target[key]; } else { target[key] = value; }
    });
    return result;
}

async function save() {
    let document_;
    try { document_ = collect(); } catch (error) {
        message('A field holding JSON is not valid JSON: ' + error.message, true);
        return;
    }
    message('Saving…');
    try {
        const response = await fetch('/api/settings', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'X-Aurora-Settings': '1' },
            body: JSON.stringify(document_)
        });
        const body = await response.json();
        if (body.error) { message(body.error, true); return; }
        dirty = false;
        document.querySelectorAll('.settings-nav a.changed').forEach((link) => link.classList.remove('changed'));
        message('Saved. Restarting…');
        setTimeout(() => waitForRestart(body.port), 1200);
    } catch (error) {
        message('The server is not answering', true);
    }
}

function waitForRestart(port) {
    const samePort = String(port) === (location.port || (location.protocol === 'https:' ? '443' : '80'));
    const base = location.protocol + '//' + location.hostname + ':' + port;
    let tries = 0;
    (function poll() {
        tries += 1;
        fetch(base + '/api/settings', { mode: samePort ? 'same-origin' : 'no-cors' })
            .then(() => {
                if (samePort) {
                    loaded = null;
                    toast('Saved. The server restarted with the new settings.');
                    window.dispatchEvent(new HashChangeEvent('hashchange'));
                } else {
                    location.href = base + '/#/settings';
                }
            })
            .catch(() => {
                if (tries > 40) { message('Saved, but the server has not come back on port ' + port + ' yet.', true); }
                else { setTimeout(poll, 500); }
            });
    })();
}

// -- the status ------------------------------------------------------------------------------------------

const STATES = { starting: 'Starting', working: 'Working', resting: 'Resting', waiting: 'Done for now', off: 'Off' };
const CONVERSION_STATES = { queued: 'Waiting', converting: 'Converting', verifying: 'Checking the result',
    filing: 'Putting it in place', done: 'Done', failed: 'Failed' };

export async function renderStatus(view, alive) {
    view.textContent = '';
    view.appendChild(element('h1', null, 'Status'));
    const work = element('div');
    work.appendChild(element('div', 'loading', 'Loading…'));
    const usage = element('div');
    view.append(work, usage);
    drawUsage(usage);
    // Asked again every few seconds while the page is shown.
    while (alive()) {
        try {
            const report = await (await fetch('/api/status')).json();
            if (!alive()) { return; }
            drawStatus(work, report);
        } catch (error) {
            if (!alive()) { return; }
            work.textContent = 'The server is not answering.';
        }
        await new Promise((resolve) => setTimeout(resolve, 3000));
    }
}

function drawStatus(box, report) {
    box.textContent = '';
    box.appendChild(element('h2', null, 'Background work'));
    if (report.ffmpeg && !report.ffmpeg.ready) {
        box.appendChild(statusLine('ffmpeg', 'off', report.ffmpeg.problem));
    }
    report.jobs.forEach((job) => {
        let state = STATES[job.state] || job.state;
        if (job.until) {
            state = job.state === 'resting' ? 'Resting until ' + clockTime(job.until)
                : 'Done for now; again at ' + clockTime(job.until);
        }
        box.appendChild(statusLine(job.title, job.state, job.note, state, job.done, job.total));
    });
    box.appendChild(element('h2', null, 'Conversions'));
    if (!report.conversions.length) {
        box.appendChild(element('p', 'status-note', 'None asked for since the server started.'));
    }
    report.conversions.forEach((conversion) => {
        const running = conversion.state === 'converting';
        let state = CONVERSION_STATES[conversion.state] || conversion.state;
        if (running) { state += ' ' + Math.round(100 * conversion.progress) + '%'; }
        box.appendChild(statusLine(conversion.name, conversion.state, conversion.reason || conversion.folder, state,
            running ? conversion.progress : 0, running ? 1 : 0));
    });
}

function statusLine(title, kind, note, state, done, total) {
    const line = element('div', 'status-line status-' + kind);
    const head = element('div', 'status-head');
    head.append(element('span', 'status-title', title), element('span', 'status-state', state || STATES[kind] || kind));
    line.appendChild(head);
    if (total > 0) {
        const bar = element('div', 'status-bar');
        const fill = element('div', 'status-fill');
        fill.style.width = Math.min(100, 100 * done / total).toFixed(1) + '%';
        bar.appendChild(fill);
        line.appendChild(bar);
    }
    if (note) { line.appendChild(element('div', 'status-note', note)); }
    return line;
}

function clockTime(millis) {
    const at = new Date(millis);
    const time = at.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    return at.toDateString() === new Date().toDateString() ? time
        : at.toLocaleDateString([], { weekday: 'short' }) + ' ' + time;
}

async function drawUsage(box) {
    box.textContent = '';
    box.appendChild(element('h2', null, 'Model use'));
    let report;
    try { report = await (await fetch('/api/usage')).json(); } catch (error) {
        box.appendChild(element('p', 'status-note', 'The counts could not be read.'));
        return;
    }
    box.appendChild(element('p', 'status-note', 'Since ' + new Date(report.since).toLocaleString() + '.'));
    if (report.entries.length) {
        const comparing = report.costOnDefapi !== undefined;
        const table = element('table', 'usage');
        const head = element('tr');
        ['Service', 'Model', 'Requests', 'Tokens in', 'Tokens out', 'Cost'].concat(comparing ? ['If on DefAPI'] : [])
            .forEach((title) => head.appendChild(element('th', null, title)));
        table.appendChild(head);
        let guessed = false;
        const row = (cells) => {
            const tr = element('tr');
            cells.forEach((text, index) => tr.appendChild(element('td', index >= 2 ? 'number' : null, text)));
            table.appendChild(tr);
        };
        report.entries.forEach((entry) => {
            guessed = guessed || entry.estimated;
            const star = entry.estimated ? '*' : '';
            row([entry.service, entry.model, count(entry.requests), count(entry.inputTokens) + star,
                count(entry.outputTokens) + star, dollars(entry.cost)].concat(comparing ? [dollars(entry.costOnDefapi)] : []));
        });
        row(['Total', '', '', '', '', dollars(report.cost)].concat(comparing ? [dollars(report.costOnDefapi)] : []));
        const wrap = element('div', 'table-wrap');
        wrap.appendChild(table);
        box.appendChild(wrap);
        if (guessed) { box.appendChild(element('p', 'status-note', '* Guessed from the length of the text.')); }
    } else {
        box.appendChild(element('p', 'status-note', 'No model has been asked yet.'));
    }
    box.appendChild(button('Start counting afresh', 'secondary', async () => {
        try {
            await fetch('/api/usage', { method: 'POST', headers: { 'X-Aurora-Settings': '1' } });
            drawUsage(box);
        } catch (error) { toast('The server is not answering', true); }
    }));
}

function count(number) { return Math.round(number).toLocaleString(); }

function dollars(amount) {
    return '$' + (amount < 0.01 && amount > 0 ? amount.toFixed(5) : amount.toFixed(2));
}
