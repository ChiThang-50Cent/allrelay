/**
 * AllRelay Dashboard - Frontend Application
 * Handles UI interactions, API communication, and WebSocket real-time updates
 */

const pageMode = document.body.dataset.page || 'dashboard';

// API endpoints
const API = {
    scan: '/api/phones/scan',
    connect: '/api/connect',
    disconnect: '/api/disconnect',
    status: '/api/status',
    toggleStream: '/api/streams/toggle',
    adbConnect: '/api/adb/connect',
    adbDisconnect: '/api/adb/disconnect',
    adbStatus: '/api/adb/status',
};

// State management
const state = {
    connected: false,
    currentPhone: null,
    adb: {},
    streams: ['screen', 'camera', 'mic', 'speaker'].map(name => ({ name, active: false, fps: 0, bitrate: 0 })),
    ws: null,
    wsReconnectTimer: null,
    screenInitRequested: false,
    remoteModeLogEmitted: false,
    remotePopup: null,
    remotePopupCloseHandled: false,
    clipboardSyncPermissionRequested: false,
    clipboardReadEnabled: false,
    lastLocalClipboardText: '',
    lastSentClipboardText: '',
    pendingPhoneClipboardText: null,
};
let screenPendingSessionSize = null;
let screenLastPopupFitKey = '';

const STREAM_LABELS = {
    screen: 'screen',
    camera: 'camera',
    mic: 'microphone',
    speaker: 'speaker',
};
const SCAN_INTERVAL_MS = 10000;
// Discovery may miss a phone, so keep it in the list for a few scans.
const SCAN_MAX_MISSES = 3;

// Dashboard state
const ui = {
    loaded: false,
    serverDown: false,
    view: null,
    settingsOpen: false,
    // Choosing a phone while another one may be connected
    choosing: false,
    // Last phone that stopped responding, until the user connects or chooses another one
    lostPhone: null,
    connectingIp: null,
    phones: [],
    scanning: false,
    scanTimer: null,
    scanError: '',
    adbPending: null,
    adbError: '',
};

// DOM Elements
const elements = {};

// Initialize the application
function init() {
    // Remote-only elements
    elements.remoteScreenToggleBtn = document.getElementById('remoteScreenToggleBtn');
    elements.remoteWakeBtn = document.getElementById('remoteWakeBtn');
    elements.remotePhoneStatus = document.getElementById('remotePhoneStatus');
    elements.remotePowerStatus = document.getElementById('remotePowerStatus');

    // Remote event listeners
    if (elements.remoteScreenToggleBtn) {
        elements.remoteScreenToggleBtn.addEventListener('click', toggleRemoteScreen);
    }
    if (elements.remoteWakeBtn) {
        elements.remoteWakeBtn.addEventListener('click', wakeRemotePhoneScreen);
    }
    if (pageMode === 'remote') {
        window.addEventListener('blur', () => {
            releaseHeldKeys();
            releaseHeldPointers();
        });
        window.addEventListener('focus', flushPhoneClipboard);
        document.addEventListener('paste', handleRemotePaste);
        setInterval(syncLocalClipboardLoop, 1000);
        window.addEventListener('error', (e) => {
            emitClientLog('error', 'window_error', {
                message: e.message,
                source: e.filename,
                line: e.lineno,
                column: e.colno,
            });
        });
        window.addEventListener('unhandledrejection', (e) => {
            emitClientLog('error', 'unhandled_rejection', {
                reason: summarizeLogValue(e.reason),
            });
        });
    }

    if (pageMode === 'dashboard') {
        initDashboard();
    }

    loadStatus().then(loadADBStatus);
    // Connect WebSocket
    connectWebSocket();

    // Initialize screen viewer
    initScreenViewer();

    // Poll for status updates (fallback if WebSocket fails)
    setInterval(loadStatus, 10000);

    if (pageMode === 'dashboard') {
        setInterval(checkRemotePopupLifecycle, 1000);
    }
}

// ============================================
// WebSocket Functions
// ============================================

function connectWebSocket() {
    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = `${protocol}//${window.location.host}/ws`;
    
    try {
        state.screenInitRequested = false;
        state.ws = new WebSocket(wsUrl);
        
        state.ws.onopen = () => {
            emitClientLog('info', 'ws_open', { page: pageMode });
            // Clear reconnect timer
            if (state.wsReconnectTimer) {
                clearTimeout(state.wsReconnectTimer);
                state.wsReconnectTimer = null;
            }
            maybeApplyRemoteMode();
        };
        
        state.ws.onmessage = (event) => {
            if (event.data instanceof ArrayBuffer || event.data instanceof Blob) {
                handleBinaryMessage(event.data);
                return;
            }
            try {
                const msg = JSON.parse(event.data);
                handleWebSocketMessage(msg);
            } catch (error) {
                console.error('Failed to parse WebSocket message:', error);
            }
        };

        state.ws.binaryType = 'arraybuffer';
        
        state.ws.onclose = () => {
            loadStatus();
            // Attempt to reconnect after 3 seconds
            state.wsReconnectTimer = setTimeout(connectWebSocket, 3000);
        };
        
        state.ws.onerror = (error) => {
            console.error('WebSocket error:', error);
            emitClientLog('error', 'ws_error', { error: summarizeLogValue(error) });
        };
    } catch (error) {
        console.error('Failed to create WebSocket:', error);
        emitClientLog('error', 'ws_create_failed', { error: summarizeLogValue(error) });
        // Fallback to polling
    }
}

function handleWebSocketMessage(msg) {
    switch (msg.type) {
        case 'status':
            updateConnectionStatus(msg.data);
            // Request cached decoder state once, after the initial status has
            // made the remote canvas active. Periodic metrics also use status
            // messages and must never reset the decoder.
            if (pageMode === 'remote' && screenActive && !state.screenInitRequested) {
                state.screenInitRequested = true;
                sendWebSocketMessage('screen_init');
            }
            break;
            
        case 'stream_update':
            updateStreamFromWS(msg.data);
            break;
            
        case 'pong':
            // Heartbeat response
            break;

        case 'control_ack':
            // Control message acknowledged
            break;

        case 'screen_session':
            handleScreenSession(msg.data);
            break;

        case 'screen_init':
            handleScreenInit(msg.data);
            break;

        case 'clipboard':
            handlePhoneClipboard(msg.data);
            break;
            
        default:
            // Unknown message type, ignore
    }
}

function handleBinaryMessage(data) {
    // Binary frames are H.264 NAL units for screen streaming
    if (data instanceof Blob) {
        data.arrayBuffer().then(buf => handleBinaryFrame(new Uint8Array(buf)));
    } else {
        handleBinaryFrame(new Uint8Array(data));
    }
}

function updateStreamFromWS(streamData) {
    const stream = state.streams.find(s => s.name === streamData.name);
    if (stream) {
        Object.assign(stream, streamData);
        renderDashboard();
        updateRemoteUI();

        // Show/hide screen viewer
        if (stream.name === 'screen') {
            showScreenViewer(stream.active && state.connected);
            if (!stream.active) {
                screenPendingSessionSize = null;
            }
            maybeApplyRemoteMode();
        }
    }
}

function sendWebSocketMessage(type, data = {}) {
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
        state.ws.send(JSON.stringify({ type, data }));
    }
}

function emitClientLog(level, event, fields = {}) {
    if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
        return;
    }
    sendWebSocketMessage('client_log', {
        level,
        event,
        page: pageMode,
        fields: sanitizeLogFields(fields),
    });
}

function sanitizeLogFields(fields = {}) {
    const result = {};
    Object.entries(fields || {}).forEach(([key, value]) => {
        result[key] = summarizeLogValue(value);
    });
    return result;
}

function summarizeLogValue(value) {
    if (value == null) return value;
    if (typeof value === 'string') {
        return value.length > 300 ? value.slice(0, 300) + '…' : value;
    }
    if (typeof value === 'number' || typeof value === 'boolean') {
        return value;
    }
    if (value instanceof Error) {
        return {
            name: value.name,
            message: value.message,
            stack: value.stack ? value.stack.slice(0, 600) : undefined,
        };
    }
    try {
        const json = JSON.stringify(value);
        return json.length > 600 ? json.slice(0, 600) + '…' : JSON.parse(json);
    } catch (error) {
        return String(value);
    }
}

// ============================================
// API Functions
// ============================================

async function apiCall(endpoint, method = 'GET', data = null) {
    const options = {
        method,
        headers: {
            'Content-Type': 'application/json'
        }
    };

    if (data) {
        options.body = JSON.stringify(data);
    }

    try {
        const response = await fetch(endpoint, options);
        const text = await response.text();
        let payload = null;
        try {
            payload = text ? JSON.parse(text) : null;
        } catch (error) {
            payload = text;
        }
        if (!response.ok) {
            const message = typeof payload === 'object' && payload?.message
                ? payload.message
                : (typeof payload === 'string' && payload.trim() ? payload.trim() : `HTTP error! status: ${response.status}`);
            const err = new Error(message);
            err.responsePayload = payload;
            throw err;
        }
        return payload;
    } catch (error) {
        console.error('API call failed:', error);
        throw error;
    }
}

async function loadStatus() {
    try {
        const status = await apiCall(API.status);
        ui.serverDown = false;
        updateConnectionStatus(status);
    } catch (error) {
        console.error('Failed to load status:', error);
        ui.serverDown = true;
        renderDashboard();
    }
}

async function loadADBStatus() {
    if (pageMode !== 'dashboard' || !state.connected) return;
    try {
        state.adb = await apiCall(API.adbStatus);
        renderDashboard();
    } catch (error) {
        console.error('Failed to load ADB status:', error);
    }
}

let connectionAction = null;

async function handleConnect(ip) {
    if (connectionAction) return;
    connectionAction = 'connect';
    ui.connectingIp = ip;
    showConnectionError('');
    renderDashboard();

    try {
        await apiCall(API.connect, 'POST', { ip, port: 5000 });
        ui.choosing = false;
        ui.lostPhone = null;
        await loadStatus();
        void loadADBStatus();
    } catch (error) {
        // The previous phone, if any, is disconnected.
        await loadStatus();
        showConnectionError(error.message?.includes('too old on the phone')
            ? `AllRelay is too old on ${ip}. Update the app on the phone, then restart AllRelay in its settings.`
            : `Couldn't connect to ${ip}. Check that AllRelay is turned on, then try again.`);
    } finally {
        connectionAction = null;
        ui.connectingIp = null;
        renderDashboard();
    }
}

function showConnectionError(message) {
    elements.findError.textContent = message;
    elements.lostError.textContent = message;
}

async function handleDisconnect() {
    if (connectionAction) return;
    connectionAction = 'disconnect';
    renderDashboard();

    try {
        await apiCall(API.disconnect, 'POST');
        ui.lostPhone = null;
        await loadStatus();
    } catch (error) {
        showError(`Couldn't disconnect: ${error.message}`);
    } finally {
        connectionAction = null;
        renderDashboard();
    }
}

// Search again and again while the list is visible, so there is no button for it.
async function scanPhones() {
    if (ui.scanning) return;
    clearTimeout(ui.scanTimer);
    ui.scanTimer = null;
    ui.scanning = true;
    try {
        const found = await apiCall(API.scan, 'POST');
        const foundIps = new Set(found.map(phone => phone.ip));
        const missed = ui.phones
            .filter(phone => !foundIps.has(phone.ip))
            .map(phone => ({ ...phone, misses: (phone.misses || 0) + 1 }))
            .filter(phone => phone.misses < SCAN_MAX_MISSES);
        ui.phones = [...found, ...missed].sort((a, b) => a.ip.localeCompare(b.ip, undefined, { numeric: true }));
        ui.scanError = '';
    } catch (error) {
        ui.scanError = "Couldn't search this network. Check that the PC is connected to Wi-Fi or Ethernet.";
    } finally {
        ui.scanning = false;
        if (isScanningNeeded()) {
            ui.scanTimer = setTimeout(scanPhones, SCAN_INTERVAL_MS);
        }
        renderDashboard();
    }
}

function isScanningNeeded() {
    return ui.view === 'find' && !document.hidden;
}

function updateScanning() {
    if (!isScanningNeeded()) {
        clearTimeout(ui.scanTimer);
        ui.scanTimer = null;
    } else if (!ui.scanning && !ui.scanTimer) {
        scanPhones();
    }
}

async function handleToggleADB() {
    if (ui.adbPending !== null) return;
    const enable = state.adb.hostState !== 'device';
    ui.adbPending = enable;
    ui.adbError = '';
    renderDashboard();
    try {
        state.adb = await apiCall(enable ? API.adbConnect : API.adbDisconnect, 'POST');
    } catch (error) {
        if (error.responsePayload && typeof error.responsePayload === 'object') {
            state.adb = error.responsePayload;
        }
        ui.adbError = error.message;
    } finally {
        ui.adbPending = null;
        renderDashboard();
    }
}

// Requested state of the streams being toggled, by name
const pendingStreamActions = new Map();

async function handleToggleStream(streamName, active) {
    if (!state.connected) {
        showError('Connect to a phone first');
        return;
    }

    if (pendingStreamActions.has(streamName)) {
        return;
    }

    const currentStream = getStream(streamName);
    if (currentStream && Boolean(currentStream.active) === Boolean(active)) {
        return;
    }

    let popupOpened = false;
    if (pageMode === 'dashboard' && streamName === 'screen' && active) {
        popupOpened = openRemotePopup();
        if (!popupOpened) {
            showError('The browser blocked the window. Allow pop-ups for this page, then try again.');
            return;
        }
    }

    pendingStreamActions.set(streamName, active);
    renderDashboard();

    try {
        await apiCall(API.toggleStream, 'POST', { stream: streamName, active });

        // Read canonical status after result; no unconditional requested Active
        await loadStatus();

        const canonical = getStream(streamName);
        if (streamName === 'screen') {
            if (!canonical?.active) {
                closeRemotePopup();
            } else if (pageMode === 'dashboard') {
                focusRemotePopup();
            }
        }

        if (canonical && Boolean(canonical.active) !== Boolean(active)) {
            showError(`The ${STREAM_LABELS[streamName]} ${active ? 'stopped right after it started' : 'is still on'}. Try again.`);
        }
    } catch (error) {
        if (popupOpened) {
            closeRemotePopup();
        }
        const label = STREAM_LABELS[streamName];
        if (active && error.message?.includes('not allowed in the settings')) {
            showError(`The phone doesn't allow it. Check that the ${label} is turned on in the settings of AllRelay on the phone.`);
        } else {
            showError(`Couldn't turn ${active ? 'on' : 'off'} the ${label}: ${error.message || 'unknown error'}`);
        }

        // Read back the actual state
        await loadStatus();
    } finally {
        pendingStreamActions.delete(streamName);
        renderDashboard();
        updateRemoteUI();
    }
}

// ============================================
// Dashboard
// ============================================

function initDashboard() {
    document.querySelectorAll('#dashboard [id]').forEach(element => {
        elements[element.id] = element;
    });
    elements.dashboard = document.getElementById('dashboard');
    elements.views = [...document.querySelectorAll('[data-view]')];
    elements.phoneNames = [...document.querySelectorAll('[data-phone-name]')];

    elements.tiles.addEventListener('click', (e) => {
        const tile = e.target.closest('.tile');
        if (tile) handleToggleStream(tile.dataset.stream, !getStream(tile.dataset.stream).active);
    });
    elements.openScreenBtn.addEventListener('click', () => handleToggleStream('screen', !getStream('screen').active));

    elements.deviceBtn.addEventListener('click', () => setDeviceMenuOpen(elements.deviceMenu.hidden));
    elements.deviceMenu.addEventListener('click', () => setDeviceMenuOpen(false));
    elements.findPhoneBtn.addEventListener('click', openFindView);
    elements.disconnectBtn.addEventListener('click', handleDisconnect);
    document.addEventListener('pointerdown', (e) => {
        if (!e.target.closest('.device')) setDeviceMenuOpen(false);
    });
    elements.deviceMenu.parentElement.addEventListener('focusout', (e) => {
        if (e.relatedTarget && !e.relatedTarget.closest('.device')) setDeviceMenuOpen(false);
    });
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape' && !elements.deviceMenu.hidden) {
            setDeviceMenuOpen(false);
            elements.deviceBtn.focus();
        }
    });

    elements.settingsBtn.addEventListener('click', () => {
        ui.settingsOpen = true;
        renderDashboard();
        void loadADBStatus();
    });
    document.querySelectorAll('[data-back]').forEach(button => button.addEventListener('click', () => {
        ui.settingsOpen = false;
        ui.choosing = false;
        renderDashboard();
    }));
    elements.adbSwitch.addEventListener('click', handleToggleADB);

    elements.phoneList.addEventListener('click', (e) => {
        const button = e.target.closest('button[data-ip]');
        if (button) handleConnect(button.dataset.ip);
    });
    elements.ipForm.addEventListener('submit', (e) => {
        e.preventDefault();
        const ip = elements.phoneIP.value.trim();
        const valid = isIPv4Address(ip);
        elements.phoneIP.setAttribute('aria-invalid', String(!valid));
        if (valid) {
            handleConnect(ip);
        } else {
            elements.findError.textContent = 'Enter an address like 192.168.1.100. It is shown in AllRelay on the phone.';
            elements.phoneIP.focus();
        }
    });
    elements.phoneIP.addEventListener('input', () => {
        elements.phoneIP.removeAttribute('aria-invalid');
        elements.findError.textContent = '';
    });
    elements.reconnectBtn.addEventListener('click', () => handleConnect(ui.lostPhone.ip));
    elements.chooseAnotherBtn.addEventListener('click', openFindView);

    document.addEventListener('visibilitychange', updateScanning);
    updateClock();
    setInterval(updateClock, 5000);
}

function openFindView() {
    ui.choosing = true;
    showConnectionError('');
    renderDashboard();
}

function setDeviceMenuOpen(open) {
    elements.deviceMenu.hidden = !open;
    elements.deviceBtn.setAttribute('aria-expanded', String(open));
}

function isIPv4Address(text) {
    const parts = text.split('.');
    return parts.length === 4 && parts.every(part => /^\d{1,3}$/.test(part) && Number(part) <= 255);
}

function updateClock() {
    const now = new Date();
    elements.clockTime.textContent = now.toLocaleTimeString('en-GB', { hour: 'numeric', minute: '2-digit' });
    elements.clockDate.textContent = now.toLocaleDateString('en-GB', { weekday: 'long', day: 'numeric', month: 'long' });
}

function phoneName(phone) {
    // Until the phone answers, the server only knows its address.
    if (!phone?.name || phone.name.startsWith('Phone (')) return 'Android phone';
    return phone.name;
}

function selectView() {
    if (ui.serverDown) return 'down';
    if (!ui.loaded) return null;
    if (ui.choosing) return 'find';
    if (ui.lostPhone) return 'lost';
    if (!state.connected) return 'find';
    return ui.settingsOpen ? 'settings' : 'phone';
}

function renderDashboard() {
    if (pageMode !== 'dashboard') return;
    const view = selectView();
    if (!view) return;
    elements.dashboard.hidden = false;

    const name = phoneName(state.currentPhone || ui.lostPhone);
    elements.phoneNames.forEach(element => { element.textContent = name; });

    if (ui.view !== view) {
        const focusInside = elements.dashboard.contains(document.activeElement);
        elements.views.forEach(element => { element.hidden = element.dataset.view !== view; });
        setDeviceMenuOpen(false);
        ui.view = view;
        if (focusInside) {
            // The focused control is hidden now.
            const heading = elements.views.find(element => element.dataset.view === view).querySelector('h1');
            heading.tabIndex = -1;
            heading.focus();
        }
    }

    renderPhone(view);
    renderTiles();
    renderSettings();
    renderFind();
    const connecting = connectionAction === 'connect';
    elements.reconnectBtn.disabled = connectionAction !== null;
    elements.reconnectBtn.textContent = connecting ? 'Connecting…' : 'Connect again';
    elements.chooseAnotherBtn.disabled = connectionAction !== null;
    elements.disconnectBtn.disabled = connectionAction !== null;
    updateScanning();
}

function renderPhone(view) {
    const screen = getStream('screen');
    const pending = pendingStreamActions.get('screen');
    const available = state.connected && !ui.lostPhone && view !== 'down';

    elements.dashboard.dataset.phone = !available ? 'off' : screen.active ? 'open' : 'on';
    elements.phoneMessage.textContent = available
        ? (screen.active ? 'Showing in another window' : '')
        : (view === 'find' && !ui.lostPhone ? 'Not connected' : 'No signal');
    elements.openScreenBtn.setAttribute('aria-busy', String(pending !== undefined));
    elements.openScreenText.textContent = pending !== undefined
        ? (pending ? 'Opening…' : 'Closing…')
        : (screen.active ? 'Close screen' : 'Open screen');

    const usage = [...elements.phoneUsage.children];
    usage.forEach(icon => icon.toggleAttribute('hidden', !getStream(icon.dataset.usage).active));
    elements.phoneUsage.hidden = !available || usage.every(icon => icon.hasAttribute('hidden'));
}

function renderTiles() {
    elements.tiles.querySelectorAll('.tile').forEach(tile => {
        const { name, active } = getStream(tile.dataset.stream);
        const pending = pendingStreamActions.get(name);
        tile.setAttribute('aria-checked', String(Boolean(active)));
        tile.setAttribute('aria-busy', String(pending !== undefined));
        elements[`${name}State`].textContent = pending !== undefined
            ? (pending ? 'Starting' : 'Stopping')
            : (active ? 'On' : 'Off');
    });
    elements.speakerDescription.textContent = getStream('mic').active && getStream('speaker').active
        ? 'Quieter while the microphone is on, to prevent echo'
        : "Plays this PC's sound on the phone";
}

function renderSettings() {
    const enabled = state.adb.hostState === 'device';
    let description = 'Install and debug apps from this PC';
    if (ui.adbPending !== null) {
        description = ui.adbPending ? 'Connecting…' : 'Turning off…';
    } else if (ui.adbError) {
        description = ui.adbError;
    } else if (state.adb.hostState === 'unauthorized') {
        description = 'Allow this PC in the message on the phone';
    }
    elements.adbSwitch.setAttribute('aria-checked', String(ui.adbPending ?? enabled));
    elements.adbSwitch.setAttribute('aria-busy', String(ui.adbPending !== null));
    if (elements.adbDescription.textContent !== description) {
        elements.adbDescription.textContent = description;
    }
    elements.phoneAddress.textContent = state.currentPhone?.ip || '';

    setHTML(elements.streamStats, state.streams.filter(stream => stream.active).map(stream => {
        const label = STREAM_LABELS[stream.name];
        return `<div><b>${label[0].toUpperCase()}${label.slice(1)}</b><span class="muted">${formatStreamStats(stream)}</span></div>`;
    }).join(''));
}

function formatStreamStats(stream) {
    const stats = [];
    if (stream.name === 'screen' && stream.fps > 0) {
        stats.push(`${stream.fps} fps`);
    }
    if (stream.bitrate >= 1_000_000) {
        stats.push(`${(stream.bitrate / 1_000_000).toFixed(1)} Mbps`);
    } else if (stream.bitrate > 0) {
        stats.push(`${Math.round(stream.bitrate / 1_000)} kbps`);
    }
    return stats.join(', ') || 'On';
}

function renderFind() {
    elements.findBackBtn.hidden = !state.connected || Boolean(ui.lostPhone);
    const disabled = connectionAction !== null ? 'disabled' : '';
    setHTML(elements.phoneList, ui.phones.map(phone => {
        const name = escapeHtml(phoneName(phone));
        const connected = state.connected && !ui.lostPhone && state.currentPhone?.ip === phone.ip;
        const action = connected
            ? '<span class="muted">Connected</span>'
            : `<button class="btn btn-primary" data-ip="${escapeHtml(phone.ip)}" aria-label="Connect to ${name}" ${disabled}>${ui.connectingIp === phone.ip ? 'Connecting…' : 'Connect'}</button>`;
        return `<div>
            <span class="chip"><svg class="icon" aria-hidden="true"><use href="#icon-phone"/></svg></span>
            <span><b>${name}</b><span class="muted">${escapeHtml(phone.ip)}</span></span>
            ${action}
        </div>`;
    }).join(''));
    elements.scanStatus.textContent = ui.scanError ? '' : (ui.phones.length ? 'Looking for more phones' : 'Looking for phones');
    if (ui.scanError && !elements.findError.textContent) {
        elements.findError.textContent = ui.scanError;
    } else if (!ui.scanError && elements.findError.textContent.startsWith("Couldn't search")) {
        elements.findError.textContent = '';
    }
    elements.connectBtn.disabled = connectionAction !== null;
}

// Status updates are frequent: replacing identical content would lose the focus.
function setHTML(element, html) {
    if (element.renderedHTML !== html) {
        element.renderedHTML = html;
        element.innerHTML = html;
    }
}

function updateConnectionStatus(status) {
    if (status.connected && !state.connected) {
        ui.choosing = false;
    }
    state.connected = status.connected;
    state.currentPhone = status.phone || null;
    state.adb = status.adb || {};
    ui.loaded = true;
    if (state.connected) {
        ui.lostPhone = state.currentPhone?.unresponsive ? state.currentPhone : null;
    }

    if (!state.connected) {
        state.remoteModeLogEmitted = false;
        resetClipboardState();
        closeRemotePopup();
        ui.settingsOpen = false;
        ui.adbError = '';
    }

    if (status.streams) {
        status.streams.forEach(s => {
            const stream = state.streams.find(st => st.name === s.name);
            if (stream) {
                Object.assign(stream, { fps: 0, bitrate: 0 }, s);
            }
        });
    }

    const screen = getStream('screen');
    showScreenViewer(Boolean(screen?.active && state.connected));
    if (pageMode === 'remote' && !screenActive) {
        state.screenInitRequested = false;
    }
    if (pageMode === 'dashboard' && !screen?.active && !pendingStreamActions.has('screen')) {
        closeRemotePopup();
    }
    renderDashboard();
    updateRemoteUI();
    maybeApplyRemoteMode();
}

function getStream(name) {
    return state.streams.find(stream => stream.name === name) || null;
}

function openRemotePopup() {
    if (pageMode !== 'dashboard') return false;
    if (state.remotePopup && !state.remotePopup.closed) {
        focusRemotePopup();
        return true;
    }

    const width = 430;
    const height = 920;
    const left = Math.max(0, Math.round((window.screen.width - width) / 2));
    const top = Math.max(0, Math.round((window.screen.height - height) / 2));
    const features = [
        'popup=yes',
        'noopener=no',
        'resizable=yes',
        'scrollbars=no',
        'toolbar=no',
        'menubar=no',
        'location=no',
        'status=no',
        `width=${width}`,
        `height=${height}`,
        `left=${left}`,
        `top=${top}`,
    ].join(',');

    state.remotePopup = window.open('/remote', 'allrelay-remote', features);
    state.remotePopupCloseHandled = false;
    if (!state.remotePopup) {
        return false;
    }
    focusRemotePopup();
    return true;
}

function focusRemotePopup() {
    if (state.remotePopup && !state.remotePopup.closed) {
        state.remotePopup.focus();
    }
}

function closeRemotePopup() {
    if (state.remotePopup && !state.remotePopup.closed) {
        state.remotePopup.close();
    }
    state.remotePopup = null;
    state.remotePopupCloseHandled = false;
}

function checkRemotePopupLifecycle() {
    if (pageMode !== 'dashboard' || pendingStreamActions.has('screen')) return;
    const screen = getStream('screen');
    if (!state.remotePopup || !state.remotePopup.closed) {
        if (!screen?.active) {
            state.remotePopupCloseHandled = false;
        }
        return;
    }
    state.remotePopup = null;
    emitClientLog('warn', 'remote_popup_closed', { screen_active: !!screen?.active });
    if (screen?.active && !state.remotePopupCloseHandled) {
        state.remotePopupCloseHandled = true;
        handleToggleStream('screen', false);
    }
}

function updateRemoteUI() {
    if (pageMode !== 'remote') return;
    const screen = getStream('screen');

    if (elements.remotePhoneStatus) {
        elements.remotePhoneStatus.textContent = state.connected
            ? (state.currentPhone?.ip || state.currentPhone?.name || 'Connected')
            : 'Disconnected';
        elements.remotePhoneStatus.className = `status-value remote-status-value ${state.connected ? 'active' : 'inactive'}`;
    }

    if (elements.remotePowerStatus) {
        if (!state.connected) {
            elements.remotePowerStatus.textContent = 'Connect from dashboard first';
        } else if (screen?.active) {
            elements.remotePowerStatus.textContent = 'Remote mode active · phone display managed by host';
        } else {
            elements.remotePowerStatus.textContent = 'Start the screen stream to control';
        }
    }

    if (elements.remoteScreenToggleBtn) {
        elements.remoteScreenToggleBtn.textContent = screen?.active ? 'Stop Screen' : 'Start Screen';
        elements.remoteScreenToggleBtn.disabled = !state.connected;
    }

    if (elements.remoteWakeBtn) {
        elements.remoteWakeBtn.disabled = !state.connected;
    }
}

async function toggleRemoteScreen() {
    const screen = getStream('screen');
    if (!screen || !state.connected) {
        showError('Connect from the dashboard first');
        return;
    }
    const nextActive = !screen.active;
    await handleToggleStream('screen', nextActive);
    if (!nextActive) {
        window.close();
    }
}

function maybeApplyRemoteMode() {
    if (pageMode !== 'remote') return;
    const screen = getStream('screen');
    if (!state.connected || !screen?.active) {
        state.remoteModeLogEmitted = false;
        return;
    }
    if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
        return;
    }
    maybeEnableLocalClipboardSync();
    if (!state.remoteModeLogEmitted) {
        state.remoteModeLogEmitted = true;
        emitClientLog('info', 'remote_mode_active', {
            screen_active: !!screen?.active,
            connected: state.connected,
        });
    }
}

function wakeRemotePhoneScreen() {
    if (pageMode !== 'remote') return;
    if (sendControlPacket(buildSetDisplayPowerControlMessage(true), { force: true }) && elements.remotePowerStatus) {
        elements.remotePowerStatus.textContent = 'Requested phone display on';
    }
}


// ============================================
// Utility Functions
// ============================================

function escapeHtml(text) {
    const div = document.createElement('div');
    div.textContent = text;
    return div.innerHTML;
}

function showError(message) {
    document.querySelector('.toast')?.remove();
    const toast = document.createElement('div');
    toast.className = 'toast';
    toast.setAttribute('role', 'alert');
    toast.textContent = message;
    document.body.appendChild(toast);
    setTimeout(() => toast.remove(), 8000);
}

function handlePhoneClipboard(data) {
    if (pageMode !== 'remote' || typeof data?.text !== 'string') return;
    state.pendingPhoneClipboardText = data.text;
    flushPhoneClipboard();
}

// Browsers reject clipboard writes from an unfocused page, so the text stays
// pending until the window gets the focus back.
async function flushPhoneClipboard() {
    const text = state.pendingPhoneClipboardText;
    if (text === null) return;
    try {
        await navigator.clipboard.writeText(text);
    } catch (error) {
        return;
    }
    // Do not send it back to the phone.
    state.lastLocalClipboardText = text;
    state.lastSentClipboardText = text;
    if (state.pendingPhoneClipboardText === text) {
        state.pendingPhoneClipboardText = null;
    }
}

async function maybeEnableLocalClipboardSync() {
    if (pageMode !== 'remote' || state.clipboardSyncPermissionRequested) {
        return;
    }
    state.clipboardSyncPermissionRequested = true;
    if (!navigator.clipboard?.readText) {
        return;
    }
    try {
        const text = await navigator.clipboard.readText();
        state.clipboardReadEnabled = true;
        state.lastLocalClipboardText = text;
        state.lastSentClipboardText = text;
        emitClientLog('info', 'clipboard_read_enabled');
    } catch (error) {
        emitClientLog('warn', 'clipboard_read_unavailable', { error: summarizeLogValue(error) });
        // Paste still works even if clipboard read permission is denied.
    }
}

function resetClipboardState() {
    state.clipboardSyncPermissionRequested = false;
    state.clipboardReadEnabled = false;
    state.lastLocalClipboardText = '';
    state.lastSentClipboardText = '';
    state.pendingPhoneClipboardText = null;
}

async function syncLocalClipboardLoop() {
    const screen = getStream('screen');
    if (pageMode !== 'remote' || !screenActive || !state.connected || !screen?.active) {
        return;
    }
    if (state.pendingPhoneClipboardText !== null) {
        // The phone clipboard is more recent than the local one.
        await flushPhoneClipboard();
        return;
    }
    if (!state.clipboardReadEnabled || !navigator.clipboard?.readText) {
        return;
    }

    try {
        const text = await navigator.clipboard.readText();
        if (!text || text === state.lastLocalClipboardText) {
            return;
        }
        state.lastLocalClipboardText = text;
        if (text === state.lastSentClipboardText) {
            return;
        }
        const sent = sendControlPacket(buildSetClipboardControlMessage(text, false), { force: true });
        if (sent) {
            state.lastSentClipboardText = text;
        }
    } catch (error) {
        // Best-effort only.
    }
}

function handleRemotePaste(e) {
    if (pageMode !== 'remote' || !screenActive) return;
    const text = e.clipboardData?.getData('text/plain') || '';
    if (!text) return;
    e.preventDefault();
    state.pendingPhoneClipboardText = null;
    state.lastLocalClipboardText = text;
    state.lastSentClipboardText = text;
    sendControlPacket(buildSetClipboardControlMessage(text, true), { force: true });
}

// ============================================
// Initialize on DOM ready
// ============================================
document.addEventListener('DOMContentLoaded', init);

// ============================================
// Screen Viewer (WebCodecs)
// ============================================

let screenDecoder = null;
let screenCanvasEl = null;
let screenCtx = null;
let screenFrameCount = 0;
let screenLastFpsTime = Date.now();
let screenFpsCounter = 0;
let screenDecodeMsTotal = 0;
let screenActive = false;
let screenConfigured = false;
// SPS and PPS in Annex B format
let screenConfig = null;
let screenKeyFrameRequestedAt = 0;
let screenVideoSize = { width: 0, height: 0 };
let screenDrawRect = { left: 0, top: 0, width: 0, height: 0 };
// Last position of each pressed pointer, by pointer id
const screenPointersDown = new Map();
let screenInputEl = null;
// Text of screenInputEl already sent to the phone
let screenInputText = '';
let screenInputComposing = false;
// Android keycode of each key pressed on the phone, by browser key code
const phoneKeysDown = new Map();
const modifierKeysDown = new Set();

function initScreenViewer() {
    screenCanvasEl = document.getElementById('screenCanvas');
    if (!screenCanvasEl) return;
    screenCtx = screenCanvasEl.getContext('2d', { alpha: false });

    if (pageMode !== 'remote') {
        return;
    }

    screenInputEl = document.getElementById('screenInput');

    screenCanvasEl.addEventListener('pointerdown', (e) => {
        if (!screenActive) return;
        e.preventDefault();
        focusScreenInput();
        // The phone cursor may move, so the text typed next is unrelated.
        resetScreenInput();
        if (e.pointerType === 'mouse' && e.button !== 0) {
            // Middle click: Home, right click: Back
            if (e.button === 1) sendKeyPress(ANDROID_KEYCODE_HOME);
            if (e.button === 2) sendKeyPress(ANDROID_KEYCODE_BACK);
            return;
        }
        const position = getScreenPointerPosition(e);
        if (!position) return;
        // Keep receiving the events if the pointer leaves the window.
        screenCanvasEl.setPointerCapture(e.pointerId);
        sendTouch(ANDROID_MOTION_ACTION_DOWN, e.pointerId, position);
    });
    screenCanvasEl.addEventListener('pointermove', (e) => {
        if (!screenPointersDown.has(e.pointerId)) return;
        sendTouch(ANDROID_MOTION_ACTION_MOVE, e.pointerId, getScreenPointerPosition(e, { clampToFrame: true }));
    });
    const onPointerEnd = (e) => {
        if (!screenPointersDown.has(e.pointerId)) return;
        if (e.type === 'pointerup' && e.pointerType === 'mouse' && e.button !== 0) return;
        sendTouch(ANDROID_MOTION_ACTION_UP, e.pointerId, getScreenPointerPosition(e, { clampToFrame: true }));
    };
    screenCanvasEl.addEventListener('pointerup', onPointerEnd);
    screenCanvasEl.addEventListener('pointercancel', onPointerEnd);
    screenCanvasEl.addEventListener('contextmenu', (e) => e.preventDefault());
    // The default action of mousedown would remove the focus from the text input.
    screenCanvasEl.addEventListener('mousedown', (e) => e.preventDefault());

    screenCanvasEl.addEventListener('wheel', (e) => {
        if (!screenActive) return;
        e.preventDefault();
        const position = getScreenPointerPosition(e);
        if (!position) return;
        const unit = e.deltaMode === WheelEvent.DOM_DELTA_PIXEL ? 100 : 3;
        sendControlPacket(buildScrollControlMessage(position, e.deltaX / unit, -e.deltaY / unit));
    }, { passive: false });

    document.addEventListener('keydown', handleScreenKeyDown);
    document.addEventListener('keyup', handleScreenKeyUp);
    // Also during a composition, to display the word being typed on the phone.
    screenInputEl.addEventListener('input', sendScreenInputChanges);
    screenInputEl.addEventListener('compositionstart', () => { screenInputComposing = true; });
    screenInputEl.addEventListener('compositionend', () => {
        screenInputComposing = false;
        sendScreenInputChanges();
    });
}

function sendTouch(action, pointerId, position) {
    if (!position) {
        position = screenPointersDown.get(pointerId);
    }
    if (!position) return;
    const up = action === ANDROID_MOTION_ACTION_UP;
    if (up) {
        screenPointersDown.delete(pointerId);
    } else {
        screenPointersDown.set(pointerId, position);
    }
    sendControlPacket(buildTouchControlMessage({
        action,
        pointerId,
        x: position.x,
        y: position.y,
        screenWidth: position.screenWidth,
        screenHeight: position.screenHeight,
        pressure: up ? 0 : 1,
        actionButton: ANDROID_BUTTON_PRIMARY,
        buttons: up ? 0 : ANDROID_BUTTON_PRIMARY,
    }));
}

function releaseHeldPointers() {
    for (const pointerId of [...screenPointersDown.keys()]) {
        sendTouch(ANDROID_MOTION_ACTION_UP, pointerId, null);
    }
}

function sendKeyPress(keycode, metaState = 0) {
    for (const action of [ANDROID_KEY_ACTION_DOWN, ANDROID_KEY_ACTION_UP]) {
        sendControlPacket(buildKeyControlMessage({ action, keycode, metaState }));
    }
}

function focusScreenInput() {
    if (screenInputEl && document.activeElement !== screenInputEl) {
        screenInputEl.focus({ preventScroll: true });
    }
}

// Forget the typed text: it is only kept so that input methods can edit it.
function resetScreenInput() {
    if (screenInputComposing) {
        // Otherwise, the input method would insert the word being typed again.
        screenInputEl.blur();
        screenInputEl.focus({ preventScroll: true });
    }
    if (screenInputEl) screenInputEl.value = '';
    screenInputText = '';
}

// Send the difference between the text input and what the phone already received.
// Input methods may replace the previous characters instead of only adding new ones.
function sendScreenInputChanges() {
    const text = screenInputEl.value.normalize('NFC');
    if (!screenActive) {
        resetScreenInput();
        return;
    }
    const before = Array.from(screenInputText);
    const after = Array.from(text);
    let common = 0;
    while (common < before.length && common < after.length && before[common] === after[common]) {
        common++;
    }
    const removed = before.slice(common).join('');
    const added = after.slice(common).join('');
    if (removed || added) {
        sendControlPacket(buildEditTextControlMessage(removed.length, added));
    }
    screenInputText = text;
    if (!screenInputComposing && after.length > SCREEN_INPUT_MAX_LENGTH && /\s$/.test(text)) {
        resetScreenInput();
    }
}

function isPasteShortcut(e) {
    if (e.altKey) return false;
    return ((e.ctrlKey || e.metaKey) && e.code === 'KeyV') || (e.shiftKey && !e.ctrlKey && e.code === 'Insert');
}

function handleScreenKeyDown(e) {
    if (!screenActive) return;
    updateModifierKeyState(e, true);
    // The key is handled by the input method.
    if (e.isComposing || e.keyCode === 229) return;
    focusScreenInput();

    // Let the browser fire the paste event, which provides the local clipboard.
    if (isPasteShortcut(e)) {
        resetScreenInput();
        return;
    }
    // Let the text input receive the character, or remove one it still contains.
    if (isTextKey(e) || (e.code === 'Backspace' && !e.ctrlKey && !e.altKey && screenInputText)) return;

    const keycode = mapBrowserKeyToAndroid(e);
    if (keycode == null) return;
    if (!isModifierKey(e)) {
        // If it was called for Shift, the browser would drop the next character when an input method is enabled.
        e.preventDefault();
        resetScreenInput();
        pressMissingModifiers(e);
    }
    phoneKeysDown.set(e.code, keycode);
    sendControlPacket(buildKeyControlMessage({
        action: ANDROID_KEY_ACTION_DOWN,
        keycode,
        repeat: e.repeat ? 1 : 0,
        metaState: getAndroidMetaState(e),
    }));
}

// A modifier pressed during a composition was only sent to the input method, but the
// phone needs it to select text for example.
function pressMissingModifiers(e) {
    for (const code of modifierKeysDown) {
        if (phoneKeysDown.has(code)) continue;
        const keycode = mapBrowserKeyToAndroid({ code });
        if (keycode == null) continue;
        phoneKeysDown.set(code, keycode);
        sendControlPacket(buildKeyControlMessage({
            action: ANDROID_KEY_ACTION_DOWN,
            keycode,
            metaState: getAndroidMetaState(e),
        }));
    }
}

function handleScreenKeyUp(e) {
    updateModifierKeyState(e, false);
    const keycode = phoneKeysDown.get(e.code);
    if (keycode === undefined) return;
    e.preventDefault();
    phoneKeysDown.delete(e.code);
    sendControlPacket(buildKeyControlMessage({
        action: ANDROID_KEY_ACTION_UP,
        keycode,
        metaState: getAndroidMetaState(e),
    }));
}

// The page does not receive the keyup events once it has lost the focus.
function releaseHeldKeys() {
    for (const keycode of phoneKeysDown.values()) {
        sendControlPacket(buildKeyControlMessage({ action: ANDROID_KEY_ACTION_UP, keycode }));
    }
    phoneKeysDown.clear();
    modifierKeysDown.clear();
}

function requestScreenKeyFrame() {
    const now = performance.now();
    if (now - screenKeyFrameRequestedAt < 1000) return;
    screenKeyFrameRequestedAt = now;
    sendControlPacket(new Uint8Array([CONTROL_TYPE_RESET_VIDEO]));
}

function sendControlPacket(data, options = {}) {
    if (!(data instanceof Uint8Array)) return false;
    if (pageMode === 'remote' && options.force !== true && !screenActive) return false;
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
        state.ws.send(data);
        return true;
    }
    return false;
}

function ensureScreenDecoder() {
    if (screenDecoder) return screenDecoder;

    screenDecoder = new VideoDecoder({
        output(frame) {
            screenFrameCount++;
            screenFpsCounter++;
            screenDecodeMsTotal += performance.now() - frame.timestamp / 1000;

            if (!screenCanvasEl.classList.contains('active')) {
                screenCanvasEl.classList.add('active');
                document.getElementById('screenPlaceholder').classList.add('hidden');
            }

            screenVideoSize.width = frame.displayWidth;
            screenVideoSize.height = frame.displayHeight;
            const drawRect = resizeScreenCanvasForFrame(frame.displayWidth, frame.displayHeight);

            screenCtx.save();
            screenCtx.setTransform(1, 0, 0, 1, 0, 0);
            screenCtx.imageSmoothingEnabled = true;
            screenCtx.imageSmoothingQuality = 'high';
            screenCtx.fillStyle = '#000';
            screenCtx.fillRect(0, 0, screenCanvasEl.width, screenCanvasEl.height);
            screenCtx.drawImage(
                frame,
                0,
                0,
                frame.displayWidth,
                frame.displayHeight,
                drawRect.backingLeft,
                drawRect.backingTop,
                drawRect.backingWidth,
                drawRect.backingHeight,
            );
            screenCtx.restore();
            frame.close();

            const now = Date.now();
            if (now - screenLastFpsTime >= 1000) {
                const decodeMs = Math.round(screenDecodeMsTotal / screenFpsCounter);
                document.getElementById('screenFPS').textContent = `${screenFpsCounter} FPS · decode ${decodeMs} ms`;
                screenFpsCounter = 0;
                screenDecodeMsTotal = 0;
                screenLastFpsTime = now;
            }
        },
        error(err) {
            console.error('Screen decoder error:', err);
            emitClientLog('error', 'screen_decoder_error', { error: summarizeLogValue(err) });
            // The decoder is closed on error.
            resetScreenDecoder();
            requestScreenKeyFrame();
        }
    });

    return screenDecoder;
}

function configureScreenDecoder() {
    const sps = findSPS(screenConfig);
    if (!sps) return false;

    const codec = `avc1.${toHex2(sps[1])}${toHex2(sps[2])}${toHex2(sps[3])}`;
    // Without description, the decoder expects the Annex B format sent by the phone.
    ensureScreenDecoder().configure({ codec, optimizeForLatency: true });
    screenConfigured = true;
    emitClientLog('info', 'screen_decoder_configured', { codec });
    return true;
}

function destroyScreenDecoder() {
    resetScreenDecoder();
    screenConfig = null;
    screenPendingSessionSize = null;
    screenLastPopupFitKey = '';
    screenVideoSize = { width: 0, height: 0 };
    screenDrawRect = { left: 0, top: 0, width: 0, height: 0 };
    screenPointersDown.clear();
    screenFrameCount = 0;
    screenFpsCounter = 0;
    screenDecodeMsTotal = 0;
    if (screenCanvasEl) {
        screenCanvasEl.classList.remove('active');
    }
    const placeholder = document.getElementById('screenPlaceholder');
    if (placeholder) placeholder.classList.remove('hidden');
    const fpsEl = document.getElementById('screenFPS');
    if (fpsEl) fpsEl.textContent = '';
}

// Handle binary WebSocket frames for screen.
// Format: [1 byte flags][Annex B H.264 access unit bytes]
// flags bit0=config, bit1=keyframe
function handleBinaryFrame(data) {
    if (!screenActive || !data || data.length < 2) return;

    try {
        const flags = data[0];
        const payload = data.subarray(1);
        const isConfig = (flags & 0x01) !== 0;
        const isKey = (flags & 0x02) !== 0;

        if (isConfig) {
            // A new SPS replaces the configuration, a separate PPS completes it.
            screenConfig = screenConfig && !findSPS(payload) ? concatBytes(screenConfig, payload) : payload;
            screenConfigured = false;
            return;
        }
        if (!screenConfigured && (!isKey || !screenConfig || !configureScreenDecoder())) {
            // Decoding can only start from a key frame.
            requestScreenKeyFrame();
            return;
        }

        ensureScreenDecoder().decode(new EncodedVideoChunk({
            type: isKey ? 'key' : 'delta',
            timestamp: Math.round(performance.now() * 1000),
            // In Annex B format, the key frames must contain the configuration.
            data: isKey ? concatBytes(screenConfig, payload) : payload,
        }));
    } catch (err) {
        console.error('Screen decode error:', err);
        emitClientLog('error', 'screen_decode_error', { error: summarizeLogValue(err) });
        resetScreenDecoder();
        requestScreenKeyFrame();
    }
}

function concatBytes(a, b) {
    const out = new Uint8Array(a.length + b.length);
    out.set(a);
    out.set(b, a.length);
    return out;
}

// Return the SPS NAL unit (and what follows) of an Annex B configuration.
function findSPS(data) {
    for (let i = 0; i + 6 < data.length; i++) {
        if (data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 1 && (data[i + 3] & 0x1F) === 7) {
            return data.subarray(i + 3);
        }
    }
    return null;
}

function toHex2(value) {
    return value.toString(16).padStart(2, '0');
}

function resetScreenDecoder() {
    if (screenDecoder) {
        try { screenDecoder.close(); } catch (e) {}
        screenDecoder = null;
    }
    screenConfigured = false;
}

function handleScreenInit(data) {
    if (!screenActive || !data) return;

    // Session metadata must be processed before the cached SPS/PPS and IDR frame.
    if (data.session) {
        handleScreenSession(data.session);
    }
    const cachedFrames = [
        ...(Array.isArray(data.configs) ? data.configs : []),
        data.keyFrame,
    ];
    for (const encoded of cachedFrames) {
        if (typeof encoded !== 'string' || !encoded) continue;
        try {
            const raw = atob(encoded);
            const frame = new Uint8Array(raw.length);
            for (let i = 0; i < raw.length; i++) {
                frame[i] = raw.charCodeAt(i);
            }
            handleBinaryFrame(frame);
        } catch (err) {
            console.warn('Invalid cached screen initialization frame:', err);
        }
    }
}

function handleScreenSession(data) {
    if (!data) return;
    const width = Number(data.width || 0);
    const height = Number(data.height || 0);
    if (!width || !height) return;

    screenPendingSessionSize = { width, height };
    screenVideoSize.width = width;
    screenVideoSize.height = height;
    fitPopupToVideo(width, height);

    // Rotation/resolution change creates a brand-new encoder session on Android.
    // Drop both decoder state and codec config so we wait for fresh SPS/PPS.
    screenConfig = null;
    resetScreenDecoder();
}

function fitPopupToVideo(width, height) {
    if (pageMode !== 'remote' || !width || !height) return;
    const fitKey = `${width}x${height}`;
    if (screenLastPopupFitKey === fitKey) {
        return;
    }
    screenLastPopupFitKey = fitKey;

    if (!screenCanvasEl || typeof window.resizeTo !== 'function') return;

    const availWidth = Math.max(360, window.screen.availWidth - 48);
    const availHeight = Math.max(480, window.screen.availHeight - 48);
    const scale = Math.min(availWidth / width, availHeight / height, 1.75);
    const targetInnerWidth = Math.max(240, Math.round(width * scale));
    const targetInnerHeight = Math.max(320, Math.round(height * scale));

    const chromeWidth = Math.max(0, window.outerWidth - window.innerWidth);
    const chromeHeight = Math.max(0, window.outerHeight - window.innerHeight);
    try {
        window.resizeTo(targetInnerWidth + chromeWidth, targetInnerHeight + chromeHeight);
    } catch (e) {
        // ignore popup resize failures
    }
}

const CONTROL_TYPE_KEYCODE = 0;
const CONTROL_TYPE_TOUCH = 2;
const CONTROL_TYPE_SCROLL = 3;
const CONTROL_TYPE_SET_CLIPBOARD = 9;
const CONTROL_TYPE_SET_DISPLAY_POWER = 10;
// The AllRelay daemon only restarts the encoder if it cannot produce a key frame.
const CONTROL_TYPE_RESET_VIDEO = 17;
const CONTROL_TYPE_EDIT_TEXT = 100;
const CLIPBOARD_TEXT_MAX_LENGTH = (1 << 18) - 14;
const SCREEN_INPUT_MAX_LENGTH = 200;
const ANDROID_KEYCODE_HOME = 3;
const ANDROID_KEYCODE_BACK = 4;
const ANDROID_KEYCODE_DEL = 67;
const ANDROID_KEY_ACTION_DOWN = 0;
const ANDROID_KEY_ACTION_UP = 1;
const ANDROID_MOTION_ACTION_DOWN = 0;
const ANDROID_MOTION_ACTION_UP = 1;
const ANDROID_MOTION_ACTION_MOVE = 2;
const ANDROID_BUTTON_PRIMARY = 1;
const AMETA_SHIFT_ON = 0x01;
const AMETA_ALT_ON = 0x02;
const AMETA_ALT_LEFT_ON = 0x10;
const AMETA_ALT_RIGHT_ON = 0x20;
const AMETA_SHIFT_LEFT_ON = 0x40;
const AMETA_SHIFT_RIGHT_ON = 0x80;
const AMETA_CTRL_ON = 0x1000;
const AMETA_CTRL_LEFT_ON = 0x2000;
const AMETA_CTRL_RIGHT_ON = 0x4000;
const AMETA_META_ON = 0x10000;
const AMETA_META_LEFT_ON = 0x20000;
const AMETA_META_RIGHT_ON = 0x40000;
const AMETA_CAPS_LOCK_ON = 0x100000;
const AMETA_NUM_LOCK_ON = 0x200000;

function resizeScreenCanvasForFrame(frameWidth, frameHeight) {
    const cssWidth = Math.max(1, Math.round(screenCanvasEl?.clientWidth || screenCanvasEl?.getBoundingClientRect().width || frameWidth || 1));
    const cssHeight = Math.max(1, Math.round(screenCanvasEl?.clientHeight || screenCanvasEl?.getBoundingClientRect().height || frameHeight || 1));
    const dpr = Math.max(window.devicePixelRatio || 1, 1);
    const backingWidth = Math.max(1, Math.round(cssWidth * dpr));
    const backingHeight = Math.max(1, Math.round(cssHeight * dpr));

    if (screenCanvasEl.width !== backingWidth || screenCanvasEl.height !== backingHeight) {
        screenCanvasEl.width = backingWidth;
        screenCanvasEl.height = backingHeight;
    }

    const scale = Math.min(cssWidth / frameWidth, cssHeight / frameHeight);
    const drawWidth = Math.max(1, frameWidth * scale);
    const drawHeight = Math.max(1, frameHeight * scale);
    const left = (cssWidth - drawWidth) / 2;
    const top = (cssHeight - drawHeight) / 2;

    screenDrawRect = {
        left,
        top,
        width: drawWidth,
        height: drawHeight,
    };

    return {
        backingLeft: Math.round(left * dpr),
        backingTop: Math.round(top * dpr),
        backingWidth: Math.max(1, Math.round(drawWidth * dpr)),
        backingHeight: Math.max(1, Math.round(drawHeight * dpr)),
    };
}

function getScreenPointerPosition(e, options = {}) {
    if (!screenCanvasEl || !screenVideoSize.width || !screenVideoSize.height) {
        return null;
    }
    const rect = screenCanvasEl.getBoundingClientRect();
    const drawWidth = screenDrawRect.width || rect.width;
    const drawHeight = screenDrawRect.height || rect.height;
    if (!rect.width || !rect.height || !drawWidth || !drawHeight) {
        return null;
    }

    const clampToFrame = options.clampToFrame === true;
    const relLeft = screenDrawRect.left || 0;
    const relTop = screenDrawRect.top || 0;
    const frameX = e.clientX - rect.left - relLeft;
    const frameY = e.clientY - rect.top - relTop;

    if (!clampToFrame && (frameX < 0 || frameY < 0 || frameX > drawWidth || frameY > drawHeight)) {
        return null;
    }

    const boundedX = clamp(frameX, 0, Math.max(drawWidth - 1, 0));
    const boundedY = clamp(frameY, 0, Math.max(drawHeight - 1, 0));
    const relX = drawWidth <= 1 ? 0 : boundedX / (drawWidth - 1);
    const relY = drawHeight <= 1 ? 0 : boundedY / (drawHeight - 1);
    return {
        x: Math.round(relX * (screenVideoSize.width - 1)),
        y: Math.round(relY * (screenVideoSize.height - 1)),
        screenWidth: screenVideoSize.width,
        screenHeight: screenVideoSize.height,
    };
}

function buildKeyControlMessage({ action, keycode, repeat = 0, metaState = 0 }) {
    const data = new Uint8Array(14);
    const view = new DataView(data.buffer);
    view.setUint8(0, CONTROL_TYPE_KEYCODE);
    view.setUint8(1, action);
    view.setInt32(2, keycode, false);
    view.setInt32(6, repeat, false);
    view.setInt32(10, metaState, false);
    return data;
}

// Replaces the last characters (in UTF-16 code units) by the text
function buildEditTextControlMessage(deleteCount, text) {
    const bytes = new TextEncoder().encode(text);
    const packet = new Uint8Array(9 + bytes.length);
    const view = new DataView(packet.buffer);
    packet[0] = CONTROL_TYPE_EDIT_TEXT;
    view.setUint32(1, deleteCount);
    view.setUint32(5, bytes.length);
    packet.set(bytes, 9);
    return packet;
}

function buildSetClipboardControlMessage(text, paste = false) {
    const encoder = new TextEncoder();
    const encoded = encoder.encode(truncateUTF8(text, CLIPBOARD_TEXT_MAX_LENGTH));
    const data = new Uint8Array(1 + 8 + 1 + 4 + encoded.length);
    const view = new DataView(data.buffer);
    view.setUint8(0, CONTROL_TYPE_SET_CLIPBOARD);
    setUint64BE(view, 1, 0);
    view.setUint8(9, paste ? 1 : 0);
    view.setUint32(10, encoded.length, false);
    data.set(encoded, 14);
    return data;
}

function buildTouchControlMessage({ action, pointerId, x, y, screenWidth, screenHeight, pressure, actionButton, buttons }) {
    const data = new Uint8Array(32);
    const view = new DataView(data.buffer);
    view.setUint8(0, CONTROL_TYPE_TOUCH);
    view.setUint8(1, action);
    setUint64BE(view, 2, pointerId);
    view.setInt32(10, x, false);
    view.setInt32(14, y, false);
    view.setUint16(18, screenWidth, false);
    view.setUint16(20, screenHeight, false);
    view.setUint16(22, floatToU16FixedPoint(pressure), false);
    view.setInt32(24, actionButton, false);
    view.setInt32(28, buttons, false);
    return data;
}

function buildScrollControlMessage(position, hScroll, vScroll) {
    const data = new Uint8Array(21);
    const view = new DataView(data.buffer);
    view.setUint8(0, CONTROL_TYPE_SCROLL);
    view.setInt32(1, position.x, false);
    view.setInt32(5, position.y, false);
    view.setUint16(9, position.screenWidth, false);
    view.setUint16(11, position.screenHeight, false);
    view.setInt16(13, scrollToI16FixedPoint(hScroll), false);
    view.setInt16(15, scrollToI16FixedPoint(vScroll), false);
    view.setInt32(17, 0, false);
    return data;
}

// The protocol range is [-16, 16]
function scrollToI16FixedPoint(value) {
    return clamp(Math.round(value / 16 * 0x8000), -0x8000, 0x7fff);
}

function buildSetDisplayPowerControlMessage(on) {
    const data = new Uint8Array(2);
    const view = new DataView(data.buffer);
    view.setUint8(0, CONTROL_TYPE_SET_DISPLAY_POWER);
    view.setUint8(1, on ? 1 : 0);
    return data;
}

function setUint64BE(view, offset, value) {
    const big = BigInt(value);
    view.setUint32(offset, Number((big >> 32n) & 0xffffffffn), false);
    view.setUint32(offset + 4, Number(big & 0xffffffffn), false);
}

function floatToU16FixedPoint(value) {
    const clamped = clamp(value, 0, 1);
    return Math.round(clamped * 0xffff);
}

function clamp(value, min, max) {
    return Math.min(max, Math.max(min, value));
}

function truncateUTF8(text, maxBytes) {
    // encodeInto() never splits a character
    const { read } = new TextEncoder().encodeInto(text, new Uint8Array(maxBytes));
    return text.slice(0, read);
}

function isTextKey(e) {
    // Dead keys are handled by the text input
    if (e.key === 'Dead') return true;
    if (!e.key || e.key.length !== 1) return false;
    if (e.ctrlKey || e.metaKey) return false;
    if (e.altKey && !e.getModifierState('AltGraph')) return false;
    return true;
}

function isModifierKey(e) {
    return ['ShiftLeft', 'ShiftRight', 'ControlLeft', 'ControlRight', 'AltLeft', 'AltRight', 'MetaLeft', 'MetaRight'].includes(e.code);
}

function updateModifierKeyState(e, isDown) {
    if (!isModifierKey(e)) return;
    if (isDown) {
        modifierKeysDown.add(e.code);
    } else {
        modifierKeysDown.delete(e.code);
    }
}

function getAndroidMetaState(e) {
    let metaState = 0;

    const shiftLeft = modifierKeysDown.has('ShiftLeft');
    const shiftRight = modifierKeysDown.has('ShiftRight');
    const ctrlLeft = modifierKeysDown.has('ControlLeft');
    const ctrlRight = modifierKeysDown.has('ControlRight');
    const altLeft = modifierKeysDown.has('AltLeft');
    const altRight = modifierKeysDown.has('AltRight') || e.getModifierState('AltGraph');
    const metaLeft = modifierKeysDown.has('MetaLeft');
    const metaRight = modifierKeysDown.has('MetaRight');

    if (shiftLeft) metaState |= AMETA_SHIFT_LEFT_ON;
    if (shiftRight) metaState |= AMETA_SHIFT_RIGHT_ON;
    if (shiftLeft || shiftRight) metaState |= AMETA_SHIFT_ON;
    if (altLeft) metaState |= AMETA_ALT_LEFT_ON;
    if (altRight) metaState |= AMETA_ALT_RIGHT_ON;
    if (altLeft || altRight) metaState |= AMETA_ALT_ON;
    if (ctrlLeft) metaState |= AMETA_CTRL_LEFT_ON;
    if (ctrlRight) metaState |= AMETA_CTRL_RIGHT_ON;
    if (ctrlLeft || ctrlRight) metaState |= AMETA_CTRL_ON;
    if (metaLeft) metaState |= AMETA_META_LEFT_ON;
    if (metaRight) metaState |= AMETA_META_RIGHT_ON;
    if (metaLeft || metaRight) metaState |= AMETA_META_ON;
    if (e.getModifierState('CapsLock')) metaState |= AMETA_CAPS_LOCK_ON;
    if (e.getModifierState('NumLock')) metaState |= AMETA_NUM_LOCK_ON;

    return metaState;
}

function mapBrowserKeyToAndroid(e) {
    const codeMap = {
        Enter: 66,
        NumpadEnter: 160,
        Backspace: 67,
        Delete: 112,
        Escape: 111,
        Tab: 61,
        Space: 62,
        ArrowUp: 19,
        ArrowDown: 20,
        ArrowLeft: 21,
        ArrowRight: 22,
        Home: 122,
        End: 123,
        PageUp: 92,
        PageDown: 93,
        ShiftLeft: 59,
        ShiftRight: 60,
        ControlLeft: 113,
        ControlRight: 114,
        AltLeft: 57,
        AltRight: 58,
        MetaLeft: 117,
        MetaRight: 118,
        Minus: 69,
        Equal: 70,
        BracketLeft: 71,
        BracketRight: 72,
        Backslash: 73,
        Semicolon: 74,
        Quote: 75,
        Slash: 76,
        Backquote: 68,
        Comma: 55,
        Period: 56,
    };

    if (codeMap[e.code] != null) {
        return codeMap[e.code];
    }
    if (/^Key[A-Z]$/.test(e.code)) {
        return 29 + (e.code.charCodeAt(3) - 65);
    }
    if (/^Digit[0-9]$/.test(e.code)) {
        return 7 + Number(e.code.slice(5));
    }
    if (/^Numpad[0-9]$/.test(e.code)) {
        return 144 + Number(e.code.slice(6));
    }
    return null;
}

function showScreenViewer(show) {
    screenActive = pageMode === 'remote' && !!screenCanvasEl && !!screenCtx ? show : false;
    if (screenActive) {
        focusScreenInput();
    } else {
        phoneKeysDown.clear();
        modifierKeysDown.clear();
        resetScreenInput();
        destroyScreenDecoder();
    }
}
