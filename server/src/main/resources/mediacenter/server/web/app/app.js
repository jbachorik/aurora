/*
 * The web app: the library for tablets, phones and computers, by touch and
 * mouse. The television has its own page, at /tv/; both use the same
 * endpoints, and watched marks and resume points are shared, so a film
 * stopped on one goes on from there on the other.
 *
 * No framework and no build step: this file is served as it is. Pages are
 * hash routes, so the browser's back button works:
 *   #/browse/<path>    a folder (the media roots at the top)
 *   #/video/<path>     a video's page
 *   #/settings/<part>  every setting
 *   #/status           what the server is doing
 */
import { renderSettings, renderStatus, leaveSettings } from './settings.js';

const $ = (id) => document.getElementById(id);
const view = $('view');

// -- small helpers -------------------------------------------------------------------------

export function element(tag, className, text) {
    const node = document.createElement(tag);
    if (className) { node.className = className; }
    if (text !== undefined && text !== null) { node.textContent = text; }
    return node;
}

export function button(text, className, run) {
    const node = element('button', className, text);
    node.type = 'button';
    node.addEventListener('click', run);
    return node;
}

let toastTimer = null;

export function toast(text, isError) {
    const node = $('toast');
    node.textContent = text;
    node.className = isError ? 'error' : '';
    node.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { node.hidden = true; }, 4000);
}

async function getJson(url) {
    const response = await fetch(url);
    const body = await response.json();
    if (!response.ok) { throw new Error(body.error || response.statusText); }
    return body;
}

async function postJson(url, body) {
    const response = await fetch(url, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
    });
    const answer = await response.json().catch(() => ({}));
    if (!response.ok) { throw new Error(answer.error || response.statusText); }
    return answer;
}

/** A library path in an address: each folder's name encoded, the slashes kept. */
function encodePath(path) {
    return path.split('/').map(encodeURIComponent).join('/');
}

function decodePath(text) {
    return text.split('/').map((part) => { try { return decodeURIComponent(part); } catch (e) { return part; } })
        .join('/');
}

function browseHref(path) { return '#/browse/' + encodePath(path); }
function videoHref(path) { return '#/video/' + encodePath(path); }

/** The name a row shows: the title scraping found or the tidied name, and the year. */
function shownName(entry) {
    return (entry.title || entry.name) + (entry.year ? ' (' + entry.year + ')' : '');
}

function clock(seconds) {
    seconds = Math.max(0, Math.round(seconds || 0));
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    const s = seconds % 60;
    return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(s).padStart(2, '0');
}

function runtime(seconds) {
    if (!seconds) { return ''; }
    if (seconds < 60) { return Math.round(seconds) + ' s'; }
    const minutes = Math.round(seconds / 60);
    return minutes >= 60 ? Math.floor(minutes / 60) + ' h ' + (minutes % 60) + ' min' : minutes + ' min';
}

function size(bytes) {
    if (!bytes) { return ''; }
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let index = 0;
    while (bytes >= 1024 && index < units.length - 1) { bytes /= 1024; index++; }
    return bytes.toFixed(index > 1 ? 1 : 0) + ' ' + units[index];
}

function episodeLine(entry) {
    if (!entry.episode) { return ''; }
    return (entry.season ? 'Season ' + entry.season + ', ' : '') + 'episode ' + entry.episode;
}

/** A picture that gives way to a symbol when there is none. */
function picture(src, symbol) {
    const box = element('div', 'picture');
    const fallback = element('span', 'placeholder', symbol);
    box.appendChild(fallback);
    if (src) {
        const image = element('img');
        image.loading = 'lazy';
        image.alt = '';
        image.addEventListener('load', () => { fallback.remove(); });
        image.addEventListener('error', () => { image.remove(); });
        image.src = src;
        box.appendChild(image);
    }
    return box;
}

// -- routes --------------------------------------------------------------------------------

let route = { token: 0 };

function currentRoute() {
    const hash = location.hash.replace(/^#\/?/, '');
    const slash = hash.indexOf('/');
    const name = slash < 0 ? hash : hash.slice(0, slash);
    const rest = slash < 0 ? '' : hash.slice(slash + 1);
    return { name: name || 'browse', rest };
}

async function show() {
    const { name, rest } = currentRoute();
    if (route.name === 'settings' && name !== 'settings' && !leaveSettings()) {
        // Unsaved changes: the settings asked to stay.
        history.replaceState(null, '', '#/settings/' + (route.rest || ''));
        return;
    }
    // Another page closes what was open over this one.
    if (!player.hidden) { closePlayer(true); }
    if (!viewer.hidden) { closeViewer(); }
    const token = ++route.token;
    route = { token, name, rest };
    document.querySelectorAll('.top nav a').forEach((link) => {
        link.classList.toggle('active', link.dataset.section === (name === 'video' ? 'browse' : name));
    });
    const alive = () => route.token === token;
    try {
        if (name === 'video') { await showVideo(decodePath(rest), alive); }
        else if (name === 'settings') { await renderSettings(view, rest, alive); }
        else if (name === 'status') { await renderStatus(view, alive); }
        else { await showFolder(decodePath(rest), alive); }
    } catch (error) {
        if (!alive()) { return; }
        view.textContent = '';
        view.appendChild(element('p', 'error-text', 'This could not be shown: ' + error.message));
    }
}

window.addEventListener('hashchange', show);

// -- folders -------------------------------------------------------------------------------------

let listMode = localStorage.getItem('aurora.list') === '1';
const folders = new Map();   // path -> the last listing, for the next episode and the viewer

async function showFolder(path, alive, quiet) {
    if (!quiet) {
        view.textContent = '';
        view.appendChild(element('div', 'loading', 'Loading…'));
    }
    const folder = await getJson('/api/ls?path=' + encodeURIComponent(path));
    if (!alive()) { return; }
    if (!path && !folder.loading) {
        // The library's top starts with what was being watched.
        const answer = await getJson('/api/continue').catch(() => ({ entries: [] }));
        if (!alive()) { return; }
        folder.continues = answer.entries || [];
        folder.continuesPending = !!answer.pending;
        // Then today's pick, where the server makes one.
        if (folder.entries.some((entry) => entry.type === 'picks')) {
            const picks = await getJson('/api/picks').catch(() => ({ entries: [] }));
            if (!alive()) { return; }
            folder.picks = picks.entries || [];
            folder.picksPending = !!picks.pending;
        }
    }
    if (folder.loading) {
        // A slow share: the server keeps reading; ask again.
        view.querySelector('.loading')?.replaceChildren('Loading… the library is slow to answer');
        setTimeout(() => { if (alive()) { showFolder(path, alive, quiet); } }, 1500);
        return;
    }
    const before = folders.get(path);
    folders.set(path, folder);
    // A film's folder holding the film alone is the film: its page stands in for a list of one.
    if (!quiet && folder.rootType === 'movies' && folder.entries.length === 1 && folder.entries[0].type === 'video') {
        location.replace(videoHref(folder.entries[0].path));
        return;
    }
    if (quiet && before && JSON.stringify(before) === JSON.stringify(folder)) {
        recheck(folder, path, alive);
        return;
    }
    const scroll = quiet ? window.scrollY : 0;
    drawFolder(folder, path);
    window.scrollTo(0, scroll);
    recheck(folder, path, alive);
}

/** Files are looked at behind the first listing: ask again while any is still being checked. */
function recheck(folder, path, alive) {
    const checking = folder.entries.some((entry) => entry.type === 'video'
        && (entry.tvReady === null || (entry.conversion && ['queued', 'converting', 'verifying', 'filing']
            .includes(entry.conversion.state))));
    // Continue watching may still be waiting on a slow share too.
    if (checking || folder.continuesPending || folder.picksPending) { setTimeout(() => { if (alive()) { showFolder(path, alive, true); } }, 2500); }
}

function drawFolder(folder, path) {
    view.textContent = '';
    view.appendChild(crumbs(path, folder));
    const head = element('div', 'folder-head');
    head.appendChild(element('h1', null, path ? (folder.title ? shownName(folder) : folder.name || path.split('/').pop()) : 'Library'));
    const switcher = element('div', 'view-switch');
    const grid = button('▦ Posters', 'ghost' + (listMode ? '' : ' on'), () => { setMode(false); drawFolder(folder, path); });
    const list = button('☰ List', 'ghost' + (listMode ? ' on' : ''), () => { setMode(true); drawFolder(folder, path); });
    switcher.append(grid, list);
    // A music folder offers radio like it.
    if (folder.radioHome && !folder.radio && path.includes('/')) {
        head.appendChild(button('◉ Radio like this', 'ghost', () => {
            location.hash = browseHref(folder.radioHome + '/:like:' + path.split('/').pop());
        }));
    }
    // Stations are a list, however the rest is shown.
    if (!folder.radio) { head.appendChild(switcher); }
    view.appendChild(head);
    if (folder.overview) { view.appendChild(element('p', 'folder-about', folder.overview)); }
    if (folder.radio) { drawRadio(folder); return; }
    if (!path && folder.continues && folder.continues.length) {
        const heading = element('h2', null, 'Continue watching');
        const cards = element('div', 'grid');
        const library = element('h2', null, 'Library');
        folder.continues.forEach((item) => cards.appendChild(continueCard(item, folder, () => {
            // The last one gone, the library needs no heading of its own either.
            if (!cards.children.length) { heading.remove(); cards.remove(); library.remove(); }
        })));
        // Today's pick, where there is one, comes between them and heads the library itself.
        view.append(heading, cards);
        if (!(folder.picks || []).length) { view.appendChild(library); }
    }
    if (!path && (folder.picks || []).length) { drawPicks(folder); }
    if (folder.error) { view.appendChild(element('p', 'error-text', folder.error)); }

    // The television's ready-made topics are not offered here yet; today's pick is drawn above.
    const entries = folder.entries.filter((entry) => entry.type !== 'moods' && entry.type !== 'picks');
    if (!entries.length) {
        view.appendChild(element('p', 'empty', path ? 'Nothing here.' : 'No media roots yet: add them in Settings.'));
        return;
    }
    const photos = entries.filter((entry) => entry.type === 'photo');
    const tracks = entries.filter((entry) => entry.type === 'track');
    const others = entries.filter((entry) => entry.type !== 'photo' && entry.type !== 'track');
    const music = folder.rootType === 'music';

    if (others.length) {
        if (listMode || music) {
            const rows = element('div', 'rows');
            others.forEach((entry) => rows.appendChild(entryRow(entry, folder)));
            view.appendChild(rows);
        } else {
            const cards = element('div', 'grid');
            others.forEach((entry) => cards.appendChild(entryCard(entry, folder)));
            view.appendChild(cards);
        }
    }
    if (tracks.length) {
        if (others.length) { view.appendChild(element('h2', null, 'Tracks')); }
        const actions = element('div', 'folder-actions');
        actions.appendChild(button('▶ Play all', 'primary', () => playTracks(folder, tracks, 0)));
        view.appendChild(actions);
        const rows = element('div', 'rows');
        tracks.forEach((track, index) => rows.appendChild(trackRow(track, folder, tracks, index)));
        view.appendChild(rows);
    }
    if (photos.length) {
        if (others.length || tracks.length) { view.appendChild(element('h2', null, 'Photographs')); }
        const cards = element('div', listMode ? 'rows' : 'grid photos');
        photos.forEach((photo, index) => {
            const open = () => openViewer(photos, index);
            if (listMode) {
                const row = element('button', 'row');
                row.type = 'button';
                const thumb = element('div', 'thumb');
                const image = element('img');
                image.loading = 'lazy';
                image.src = photo.art;
                thumb.appendChild(image);
                const main = element('div', 'main');
                main.appendChild(element('div', 'name', photo.title || photo.name));
                row.append(thumb, main);
                row.addEventListener('click', open);
                cards.appendChild(row);
            } else {
                const card = element('button', 'card square');
                card.type = 'button';
                card.appendChild(picture(photo.art, '▣'));
                card.addEventListener('click', open);
                card.title = photo.name;
                cards.appendChild(card);
            }
        });
        view.appendChild(cards);
    }
}

function setMode(list) {
    listMode = list;
    localStorage.setItem('aurora.list', list ? '1' : '0');
}

/** Where a folder is, each step by the name it is known by where the listing gives one. */
function crumbs(path, folder) {
    const known = folder && folder.path === path && folder.trail
        ? folder.trail.map((step) => step.title).concat([folder.title ? shownName(folder) : null])
        : [];
    const trail = element('nav', 'crumbs');
    trail.setAttribute('aria-label', 'Where');
    const library = element('a', null, 'Library');
    library.href = browseHref('');
    trail.appendChild(library);
    const parts = path ? path.split('/') : [];
    parts.forEach((part, index) => {
        trail.appendChild(element('span', 'sep', '›'));
        const link = element('a', null, known[index] || radioCrumb(part));
        link.href = browseHref(parts.slice(0, index + 1).join('/'));
        trail.appendChild(link);
    });
    return trail;
}

function entryHref(entry) {
    return entry.type === 'dir' || entry.type === 'radio' ? browseHref(entry.path) : videoHref(entry.path);
}

function videoSub(entry) {
    if (entry.conversion && entry.conversion.state === 'converting') {
        return 'converting ' + Math.round(100 * entry.conversion.progress) + '%';
    }
    return [episodeLine(entry), runtime(entry.duration)].filter(Boolean).join(' · ');
}

function entryCard(entry, folder) {
    const card = element('a', 'card' + (entry.episode || folder.episodes ? ' wide' : ''));
    card.href = entryHref(entry);
    const box = picture(entry.art, entry.type === 'dir' ? '▤' : '▶');
    if (entry.type === 'video') {
        if (entry.watched) { box.appendChild(element('span', 'badge watched', '✓')); }
        else if (entry.tvReady === false && !entry.conversion) { box.appendChild(element('span', 'badge', 'not for the TV')); }
        if (entry.resume && entry.resume.duration) {
            const bar = element('div', 'resume-bar');
            const fill = element('div');
            fill.style.width = Math.min(100, 100 * entry.resume.position / entry.resume.duration) + '%';
            bar.appendChild(fill);
            box.appendChild(bar);
        }
    }
    card.appendChild(box);
    card.appendChild(element('div', 'label', shownName(entry)));
    const sub = entry.type === 'video' ? videoSub(entry) : '';
    if (sub) { card.appendChild(element('div', 'sub', sub)); }
    return card;
}

/**
 * Today's pick, below Continue watching: films and then series the library
 * does not have, each with why it fits, its story a click away, and a way to
 * turn it down for good.
 */
function drawPicks(folder) {
    const section = element('section', 'picks');
    section.appendChild(element('h2', null, "Today's pick"));
    const groups = [['film', 'Films'], ['series', 'Series']];
    const draw = () => {
        section.querySelectorAll('.picks-group').forEach((group) => group.remove());
        groups.forEach(([kind, heading]) => {
            const mine = folder.picks.filter((pick) => pick.kind === kind);
            if (!mine.length) { return; }
            const group = element('div', 'picks-group');
            group.appendChild(element('h3', null, heading));
            const cards = element('div', 'grid');
            mine.forEach((pick) => cards.appendChild(pickCard(pick, async () => {
                const answer = await postJson('/api/picks', { kind: pick.kind, id: pick.id });
                folder.picks = (answer.entries || []);
                draw();
            })));
            group.appendChild(cards);
            section.appendChild(group);
        });
        if (!folder.picks.length) { section.remove(); }
    };
    draw();
    view.appendChild(section);
    view.appendChild(element('h2', null, 'Library'));
}

/** One title picked: its poster, name and why; a click shows its story. */
function pickCard(pick, turnDown) {
    const holder = element('div', 'pick');
    const card = element('button', 'card');
    card.type = 'button';
    card.appendChild(picture(pick.art || pick.poster, '✧'));
    card.appendChild(element('div', 'label', shownName(pick)));
    card.appendChild(element('div', 'sub', [pick.rating ? '★ ' + pick.rating.toFixed(1) : '', pick.originalTitle || '']
        .filter(Boolean).join(' · ')));
    card.appendChild(element('div', 'why', pick.why || ''));
    const about = element('p', 'pick-about', pick.overview || '');
    about.hidden = true;
    card.setAttribute('aria-expanded', 'false');
    card.addEventListener('click', () => {
        about.hidden = !about.hidden;
        card.setAttribute('aria-expanded', String(!about.hidden));
    });
    const refuse = button('Not for me', 'ghost not-for-me', async () => {
        refuse.disabled = true;
        try {
            await turnDown();
        } catch (error) {
            refuse.disabled = false;
            refuse.title = 'Could not turn it down: ' + error.message;
        }
    });
    refuse.title = 'It will not come back, and what led to it counts for less';
    const actions = element('div', 'pick-actions');
    if (pick.search) {
        const look = element('a', 'button ghost', 'Look it up');
        look.href = pick.search;
        look.target = '_blank';
        look.rel = 'noopener noreferrer';
        actions.appendChild(look);
    }
    actions.appendChild(refuse);
    holder.append(card, about, actions);
    return holder;
}

/** A series to go on with, at its next episode, or a film stopped part-way: the video's own card. */
function continueCard(item, folder, gone) {
    const video = item.next;
    const card = entryCard(video, folder);
    card.querySelector('.label').textContent = item.title;
    const resumed = video.resume && !video.watched && video.resume.position > 30;
    const sub = card.querySelector('.sub') || card.appendChild(element('div', 'sub'));
    sub.textContent = item.series
        ? ['Next: ' + [episodeLine(video), video.title || video.name].filter(Boolean).join(' · '),
            resumed ? 'from ' + clock(video.resume.position) : ''].filter(Boolean).join(', ')
        : 'Resume from ' + clock(resumed ? video.resume.position : 0);
    // Taking it out lasts until something of it is played again; its marks and resume point stay.
    const holder = element('div', 'continue-item');
    const remove = element('button', 'set-aside', '✕');
    remove.type = 'button';
    remove.title = 'Remove from Continue watching';
    remove.setAttribute('aria-label', 'Remove ' + item.title + ' from Continue watching');
    remove.addEventListener('click', async () => {
        remove.disabled = true;
        try {
            await postJson('/api/continue', { path: item.series || video.path });
            const cached = folders.get('');
            if (cached && cached.continues) { cached.continues = cached.continues.filter((each) => each !== item); }
            holder.remove();
            gone();
        } catch (error) {
            remove.disabled = false;
            remove.title = 'Could not remove it: ' + error.message;
        }
    });
    holder.append(card, remove);
    return holder;
}

function entryRow(entry, folder) {
    const row = element('a', 'row');
    row.href = entryHref(entry);
    const thumb = element('div', 'thumb', entry.type === 'dir' ? '▤' : entry.type === 'radio' ? '◉' : '▶');
    if (entry.art) {
        const image = element('img');
        image.loading = 'lazy';
        image.alt = '';
        image.addEventListener('load', () => { thumb.firstChild.nodeType === 3 && thumb.firstChild.remove(); });
        image.addEventListener('error', () => image.remove());
        image.src = entry.art;
        thumb.appendChild(image);
    }
    const main = element('div', 'main');
    main.appendChild(element('div', 'name', shownName(entry)));
    const meta = entry.type === 'video' ? videoSub(entry)
        : entry.type === 'radio' ? 'Internet radio · ' + (entry.count ? entry.count + ' kept' : 'stations like your music')
        : 'Folder';
    if (meta) { main.appendChild(element('div', 'meta', meta)); }
    row.append(thumb, main);
    if (entry.type === 'video') {
        row.appendChild(element('div', 'end', entry.watched ? '✓ watched'
            : entry.resume ? 'at ' + clock(entry.resume.position) : ''));
    }
    return row;
}

// -- radio ---------------------------------------------------------------------------------------------

/** A step of a path inside the radio's folder, as it is called; any other step as it is. */
function radioCrumb(part) {
    const named = (words) => words.charAt(0).toUpperCase() + words.slice(1);
    return part === ':radio' ? 'Radio' : part === ':favorites' ? 'Favorites' : part === ':popular' ? 'Popular'
        : part.startsWith(':find:') ? 'Found: ' + part.slice(':find:'.length)
        : part.startsWith(':like:') ? 'Like ' + part.slice(':like:'.length)
        : part.startsWith(':genre:') ? named(part.slice(':genre:'.length))
        : part.startsWith(':language:') ? 'In ' + named(part.slice(':language:'.length)) : part;
}

/** The stations kept, or found: finding more first, then a row for each, played by a tap. */
function drawRadio(folder) {
    const radio = folder.radioHome || (folder.finding ? folder.parent : folder.path);
    const form = element('form', 'radio-find');
    const words = element('input');
    words.type = 'search';
    words.value = folder.finding || '';
    words.placeholder = 'Find stations by name, by what they play (jazz, BBC), or like an artist: like Koop';
    words.setAttribute('aria-label', 'Find stations');
    const find = element('button', 'primary', 'Find');
    find.type = 'submit';
    form.append(words, find);
    form.addEventListener('submit', (event) => {
        event.preventDefault();
        const asked = words.value.trim().replace(/\//g, ' ');
        if (asked) { location.hash = browseHref(radio + '/:find:' + asked); }
    });
    view.appendChild(form);
    if (folder.error) { view.appendChild(element('p', 'error-text', folder.error)); }
    const stations = folder.entries.filter((entry) => entry.type === 'station');
    const lists = folder.entries.filter((entry) => entry.type === 'stations');
    if (!stations.length && !lists.length) {
        view.appendChild(element('p', 'empty', 'No station the television can play was found.'));
        return;
    }
    if (stations.length) {
        if (lists.length) { view.appendChild(element('h2', null, 'Your stations')); }
        const rows = element('div', 'rows');
        stations.forEach((station, index) => rows.appendChild(stationRow(station, folder, stations, index)));
        view.appendChild(rows);
    }
    if (lists.length) {
        if (stations.length) { view.appendChild(element('h2', null, 'Lists')); }
        const rows = element('div', 'rows');
        lists.forEach((list) => {
            const row = element('a', 'row');
            row.href = browseHref(list.path);
            const main = element('div', 'main');
            main.append(element('div', 'name', list.title), element('div', 'meta', list.line || ''));
            row.append(element('div', 'thumb', '◉'), main);
            rows.appendChild(row);
        });
        view.appendChild(rows);
    }
}

function stationRow(station, folder, stations, index) {
    const row = element('div', 'row station');
    row.dataset.station = station.id;
    if (music && music.live && music.tracks[music.index].id === station.id) { row.classList.add('playing'); }
    const play = element('button', 'station-play');
    play.type = 'button';
    const thumb = element('div', 'thumb', '◉');
    if (station.art) {
        const image = element('img');
        image.alt = '';
        image.addEventListener('load', () => { thumb.firstChild.nodeType === 3 && thumb.firstChild.remove(); });
        image.addEventListener('error', () => image.remove());
        image.src = station.art;
        thumb.appendChild(image);
    }
    const main = element('div', 'main');
    main.appendChild(element('div', 'name', station.title));
    const tags = (station.tags || '').split(',').map((tag) => tag.trim()).filter(Boolean).slice(0, 3).join(', ');
    main.appendChild(element('div', 'meta', [station.country, tags,
        station.codec ? station.codec + (station.bitrate ? ' ' + station.bitrate + ' kb/s' : '') : '']
        .filter(Boolean).join(' · ')));
    play.append(thumb, main);
    play.addEventListener('click', () => playStations(folder, stations, index));
    const keep = button(station.kept ? 'Remove' : '★ Keep', 'ghost', async () => {
        keep.disabled = true;
        try {
            await postJson('/api/radio', station.kept ? { drop: station.id } : { keep: station.id });
            toast(station.kept ? 'Let "' + station.title + '" go' : 'Kept "' + station.title + '"');
            station.kept = !station.kept;
            if (!folder.finding && !station.kept) { row.remove(); return; }
            keep.textContent = station.kept ? 'Remove' : '★ Keep';
        } catch (error) {
            toast(error.message, true);
        } finally {
            keep.disabled = false;
        }
    });
    keep.setAttribute('aria-label', (station.kept ? 'Remove ' : 'Keep ') + station.title);
    row.append(play, keep);
    return row;
}

function playStations(folder, stations, index) {
    music = { folder, live: true, index, tracks: stations.map((station) => ({
        live: true, id: station.id, title: station.title, path: '', art: station.art || '/tv/radio.svg'
    })) };
    document.body.classList.add('music-on');
    $('music').hidden = false;
    playTrack();
}

/** What the station says it plays, asked for while it plays. */
async function followStation(playing) {
    const station = playing.tracks[playing.index];
    const answer = await getJson('/api/radio?playing=' + encodeURIComponent(station.id)).catch(() => ({}));
    if (music !== playing || playing.tracks[playing.index] !== station) { return; }
    $('music-where').textContent = answer.title ? '♪ ' + answer.title : 'Radio';
    if ('mediaSession' in navigator) {
        navigator.mediaSession.metadata = new MediaMetadata({
            title: answer.title || station.title, artist: answer.title ? station.title : 'Radio',
            artwork: [{ src: station.art }]
        });
    }
}

// -- a video's page ---------------------------------------------------------------------------------

function parentOf(path) {
    const slash = path.lastIndexOf('/');
    return slash < 0 ? '' : path.slice(0, slash);
}

async function folderOf(path) {
    const parent = parentOf(path);
    const known = folders.get(parent);
    if (known) { return known; }
    const folder = await getJson('/api/ls?path=' + encodeURIComponent(parent));
    folders.set(parent, folder);
    return folder;
}

async function showVideo(path, alive) {
    view.textContent = '';
    view.appendChild(element('div', 'loading', 'Loading…'));
    // Asked afresh: watched marks and resume points may have changed on the television.
    folders.delete(parentOf(path));
    const folder = await folderOf(path);
    if (!alive()) { return; }
    const entry = folder.entries.find((candidate) => candidate.path === path);
    view.textContent = '';
    view.appendChild(crumbs(parentOf(path), folder));
    if (!entry) {
        view.appendChild(element('p', 'error-text', 'This video is no longer there.'));
        return;
    }
    const detail = element('div', 'detail');
    const poster = element('div', 'poster', '▶');
    if (entry.art) {
        const image = element('img');
        image.alt = '';
        image.addEventListener('load', () => { poster.firstChild.nodeType === 3 && poster.firstChild.remove(); });
        image.addEventListener('error', () => image.remove());
        image.src = entry.art;
        poster.appendChild(image);
    }
    const about = element('div');
    about.appendChild(element('h1', null, shownName(entry)));
    const facts = [episodeLine(entry), runtime(entry.duration), size(entry.size), entry.name !== entry.title ? entry.name : '']
        .filter(Boolean);
    about.appendChild(element('p', 'facts', facts.join('  ·  ')));
    if (entry.overview) { about.appendChild(element('p', 'overview', entry.overview)); }

    if (entry.resume && entry.resume.duration) {
        const bar = element('div', 'progress');
        const fill = element('div');
        fill.style.width = Math.min(100, 100 * entry.resume.position / entry.resume.duration) + '%';
        bar.appendChild(fill);
        about.appendChild(bar);
    }
    const actions = element('div', 'actions');
    if (entry.resume && entry.resume.position > 30) {
        actions.appendChild(button('▶ Resume from ' + clock(entry.resume.position), 'primary',
            () => play(entry, folder, entry.resume.position)));
        actions.appendChild(button('Start from the beginning', 'secondary', () => play(entry, folder, 0)));
    } else {
        actions.appendChild(button('▶ Play', 'primary', () => play(entry, folder, 0)));
    }
    const watched = button(entry.watched ? 'Mark as not watched' : 'Mark as watched', 'secondary', async () => {
        try {
            await postJson('/api/watched', { path: entry.path, watched: !entry.watched });
            folders.delete(parentOf(path));
            show();
        } catch (error) { toast(error.message, true); }
    });
    actions.appendChild(watched);
    about.appendChild(actions);
    if (entry.tvReady === false) {
        about.appendChild(element('p', 'note', 'The television cannot play this file as it is ('
            + (entry.reason || 'its format') + '). This browser may: Play tries it'
            + (entry.convertible ? ', and offers converting if it cannot.' : '.')));
    }
    detail.append(poster, about);
    view.appendChild(detail);
}

// -- playing a video ------------------------------------------------------------------------------------

const player = $('player');
const video = $('video');
let playing = null;   // { entry, folder, lastReport }
let idleTimer = null;

function videosAfter(folder, entry) {
    const videos = folder.entries.filter((candidate) => candidate.type === 'video');
    return videos.slice(videos.indexOf(entry) + 1);
}

function isSeries(folder) {
    return folder.rootType === 'tv' || folder.episodes;
}

async function play(entry, folder, from, source) {
    playing = { entry, folder, lastReport: 0 };
    $('player-title').textContent = shownName(entry);
    $('player-next').hidden = true;
    $('player-message').hidden = true;
    video.hidden = false;
    video.querySelectorAll('track').forEach((track) => track.remove());
    if (entry.subtitles) {
        const track = element('track');
        track.kind = 'subtitles';
        track.label = 'Subtitles';
        track.src = entry.subtitles;
        video.appendChild(track);
    }
    player.hidden = false;
    document.body.style.overflow = 'hidden';
    video.src = source || entry.media;
    // Where to start, once the browser knows the video's length.
    video.addEventListener('loadedmetadata', () => { if (from) { video.currentTime = from; } }, { once: true });
    nudge();
    try { await video.play(); } catch (ignored) { /* waits for a tap where the browser wants one */ }
}

function report(final) {
    if (!playing || !video.duration || !isFinite(video.duration)) { return; }
    const now = Date.now();
    if (!final && now - playing.lastReport < 10000) { return; }
    playing.lastReport = now;
    postJson('/api/progress', { path: playing.entry.path, position: video.currentTime, duration: video.duration })
        .catch(() => { /* the next report tries again */ });
}

video.addEventListener('timeupdate', () => report(false));
video.addEventListener('pause', () => report(true));
/** The next part of a film in parts, played as its parts: the same film, the next file. */
function nextPart(entry) {
    if (!entry.partMedia || !entry.partPaths) { return null; }
    const index = (entry.partIndex || 0) + 1;
    if (index >= entry.partMedia.length) { return null; }
    return { ...entry, partIndex: index, media: entry.partMedia[index], path: entry.partPaths[index],
        duration: null, resume: null, subtitles: null };
}

video.addEventListener('ended', () => {
    report(true);
    const part = playing && nextPart(playing.entry);
    if (part) { play(part, playing.folder, 0); return; }
    if (!playing || !isSeries(playing.folder)) { return; }
    const next = videosAfter(playing.folder, playing.entry).find((candidate) => candidate.tvReady !== null);
    if (!next) { return; }
    const offer = $('player-next');
    let seconds = 10;
    const tick = () => {
        offer.textContent = 'Next: ' + shownName(next) + ' in ' + seconds;
        if (seconds-- <= 0) { clearInterval(timer); play(next, playing.folder, 0); }
    };
    const timer = setInterval(tick, 1000);
    tick();
    offer.hidden = false;
    offer.onclick = () => { clearInterval(timer); play(next, playing.folder, 0); };
    playing.nextTimer = timer;
    nudge();
});

video.addEventListener('error', () => {
    if (!playing) { return; }
    const entry = playing.entry;
    const message = $('player-message');
    message.textContent = '';
    message.appendChild(element('p', null, 'This browser cannot play this file as it is'
        + (entry.reason ? ' (' + entry.reason + ')' : '') + '.'));
    const actions = element('div', 'actions');
    if (entry.convertible) {
        message.appendChild(element('p', 'note', entry.replaces === false
            ? 'Converting makes a copy to watch; the original stays.'
            : 'Converting replaces the original with an MP4 once the result has passed every check.'));
        actions.appendChild(button('Convert', 'primary', () => convert(entry)));
    }
    actions.appendChild(button('Close', 'secondary', () => closePlayer()));
    message.appendChild(actions);
    message.hidden = false;
    video.hidden = true;
});

async function convert(entry) {
    const message = $('player-message');
    message.textContent = 'Starting the conversion…';
    let status;
    try { status = await postJson('/api/convert', { path: entry.path }); } catch (error) {
        message.textContent = 'It cannot be converted: ' + error.message;
        return;
    }
    const hls = video.canPlayType('application/vnd.apple.mpegurl') !== '';
    const current = playing;
    while (playing === current) {
        if (status.state === 'failed') {
            message.textContent = 'The conversion failed' + (status.reason ? ': ' + status.reason : '') + '.';
            return;
        }
        if (status.media && status.state === 'done') { break; }
        if (status.stream && hls) { break; }
        message.textContent = status.state === 'queued' ? 'Waiting for another conversion to finish…'
            : 'Converting… ' + Math.round(100 * (status.progress || 0)) + '%'
                + (hls ? '' : ' This browser plays the result once it is finished.');
        await new Promise((resolve) => setTimeout(resolve, 2000));
        try { status = await getJson('/api/convert?path=' + encodeURIComponent(entry.path)); } catch (ignored) { }
    }
    if (playing !== current) { return; }
    const source = status.state === 'done' && status.media ? status.media : status.stream;
    play(entry, current.folder, 0, source);
}

function closePlayer(leaving) {
    report(true);
    if (playing && playing.nextTimer) { clearInterval(playing.nextTimer); }
    playing = null;
    video.pause();
    video.removeAttribute('src');
    video.load();
    player.hidden = true;
    document.body.style.overflow = '';
    if (document.fullscreenElement) { document.exitFullscreen().catch(() => { }); }
    // The video's page again, with where it stopped.
    if (leaving !== true && currentRoute().name === 'video') { show(); }
}

/** The bar over the picture goes after a moment without a touch or a move. */
function nudge() {
    player.classList.remove('idle');
    clearTimeout(idleTimer);
    idleTimer = setTimeout(() => { if (!video.paused) { player.classList.add('idle'); } }, 3000);
}

player.addEventListener('pointermove', nudge);
player.addEventListener('pointerdown', nudge);
$('player-close').addEventListener('click', () => closePlayer());

// -- photographs ---------------------------------------------------------------------------------------------

const viewer = $('viewer');
let viewing = null;   // { photos, index }

function photoSize() {
    const ratio = window.devicePixelRatio || 1;
    return { w: Math.min(3840, Math.round(window.innerWidth * ratio)), h: Math.min(2160, Math.round(window.innerHeight * ratio)) };
}

function openViewer(photos, index) {
    viewing = { photos, index };
    viewer.hidden = false;
    document.body.style.overflow = 'hidden';
    showPhoto();
}

function showPhoto() {
    const photo = viewing.photos[viewing.index];
    const { w, h } = photoSize();
    $('viewer-image').src = '/photo?path=' + encodeURIComponent(photo.path) + '&w=' + w + '&h=' + h;
    $('viewer-caption').textContent = (photo.title || photo.name) + '  ·  ' + (viewing.index + 1) + ' of '
        + viewing.photos.length;
    // The next one is asked for now, so that stepping on is quick.
    const next = viewing.photos[viewing.index + 1];
    if (next) { new Image().src = '/photo?path=' + encodeURIComponent(next.path) + '&w=' + w + '&h=' + h; }
}

function stepPhoto(step) {
    if (!viewing) { return; }
    const index = viewing.index + step;
    if (index < 0 || index >= viewing.photos.length) { return; }
    viewing.index = index;
    showPhoto();
}

function closeViewer() {
    viewing = null;
    viewer.hidden = true;
    $('viewer-image').removeAttribute('src');
    document.body.style.overflow = '';
}

$('viewer-prev').addEventListener('click', () => stepPhoto(-1));
$('viewer-next').addEventListener('click', () => stepPhoto(1));
$('viewer-close').addEventListener('click', closeViewer);

// A swipe sideways steps through the photographs.
let swipe = null;
viewer.addEventListener('pointerdown', (event) => { swipe = { x: event.clientX, y: event.clientY }; });
viewer.addEventListener('pointerup', (event) => {
    if (!swipe) { return; }
    const dx = event.clientX - swipe.x;
    const dy = event.clientY - swipe.y;
    swipe = null;
    if (Math.abs(dx) > 50 && Math.abs(dx) > Math.abs(dy)) { stepPhoto(dx < 0 ? 1 : -1); }
});

// -- music ---------------------------------------------------------------------------------------------------

const audio = $('audio');
let music = null;   // { folder, tracks, index }

function trackRow(track, folder, tracks, index) {
    const row = element('button', 'row');
    row.type = 'button';
    row.dataset.path = track.path;
    if (music && music.tracks[music.index] && music.tracks[music.index].path === track.path) {
        row.classList.add('playing');
    }
    const number = element('div', 'thumb', String(index + 1));
    const main = element('div', 'main');
    main.appendChild(element('div', 'name', track.title || track.name));
    main.appendChild(element('div', 'meta', size(track.size)));
    row.append(number, main);
    row.addEventListener('click', () => playTracks(folder, tracks, index));
    return row;
}

function playTracks(folder, tracks, index) {
    music = { folder, tracks, index };
    document.body.classList.add('music-on');
    $('music').hidden = false;
    playTrack();
}

function playTrack() {
    const track = music.tracks[music.index];
    clearInterval(music.titles);
    if (track.live) {
        audio.src = '/radio/stream?id=' + encodeURIComponent(track.id);
        audio.play().catch(() => { /* waits for a tap */ });
        $('music-title').textContent = track.title;
        $('music-where').textContent = 'Radio';
        $('music-art').style.visibility = 'hidden';
        $('music-art').src = track.art;
        document.querySelectorAll('.row.playing').forEach((row) => row.classList.remove('playing'));
        document.querySelector('.row[data-station="' + CSS.escape(track.id) + '"]')?.classList.add('playing');
        const playing = music;
        followStation(playing);
        music.titles = setInterval(() => followStation(playing), 10000);
        return;
    }
    audio.src = '/media?path=' + encodeURIComponent(track.path);
    audio.play().catch(() => { /* waits for a tap */ });
    $('music-title').textContent = track.title || track.name;
    $('music-where').textContent = music.folder.path.split('/').slice(1).join('  ›  ');
    $('music-art').style.visibility = 'hidden';
    $('music-art').src = track.art;
    document.querySelectorAll('.row.playing').forEach((row) => row.classList.remove('playing'));
    document.querySelector('.row[data-path="' + CSS.escape(track.path) + '"]')?.classList.add('playing');
    if ('mediaSession' in navigator) {
        navigator.mediaSession.metadata = new MediaMetadata({
            title: track.title || track.name, album: music.folder.name || '',
            artwork: [{ src: track.art }]
        });
    }
}

function stepTrack(step) {
    if (!music) { return; }
    // A station goes round the others of its list.
    if (music.live) {
        music.index = (music.index + step + music.tracks.length) % music.tracks.length;
        playTrack();
        return;
    }
    const index = music.index + step;
    if (index < 0 || index >= music.tracks.length) { return; }
    music.index = index;
    playTrack();
}

function stopMusic() {
    if (music) { clearInterval(music.titles); }
    music = null;
    audio.pause();
    audio.removeAttribute('src');
    $('music').hidden = true;
    document.body.classList.remove('music-on');
    document.querySelectorAll('.row.playing').forEach((row) => row.classList.remove('playing'));
}

audio.addEventListener('ended', () => {
    if (music && music.live) { stopMusic(); toast('The station stopped sending', true); return; }
    stepTrack(1);
});
audio.addEventListener('error', () => {
    if (music && music.live) { stopMusic(); toast('The station is not answering', true); }
});
// An album without a cover leaves the place empty rather than showing a broken picture.
$('music-art').addEventListener('load', () => { $('music-art').style.visibility = ''; });
audio.addEventListener('play', () => { $('music-play').textContent = '⏸'; });
audio.addEventListener('pause', () => { $('music-play').textContent = '▶'; });
$('music-play').addEventListener('click', () => {
    // A station paused goes on from what it plays now.
    if (audio.paused && music && music.live) { playTrack(); return; }
    if (audio.paused) { audio.play(); } else { audio.pause(); }
});
$('music-prev').addEventListener('click', () => stepTrack(-1));
$('music-next').addEventListener('click', () => stepTrack(1));
$('music-stop').addEventListener('click', stopMusic);
if ('mediaSession' in navigator) {
    navigator.mediaSession.setActionHandler('previoustrack', () => stepTrack(-1));
    navigator.mediaSession.setActionHandler('nexttrack', () => stepTrack(1));
}

// -- keys, for a computer -------------------------------------------------------------------------------------

document.addEventListener('keydown', (event) => {
    if (!viewer.hidden) {
        if (event.key === 'ArrowRight') { stepPhoto(1); event.preventDefault(); }
        else if (event.key === 'ArrowLeft') { stepPhoto(-1); event.preventDefault(); }
        else if (event.key === 'Escape') { closeViewer(); }
        return;
    }
    if (!player.hidden && event.key === 'Escape' && !document.fullscreenElement) { closePlayer(); }
});

show();
