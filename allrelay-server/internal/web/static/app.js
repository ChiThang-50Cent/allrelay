/**
 * AllRelay Dashboard - Frontend Application
 * Handles UI interactions, API communication, and WebSocket real-time updates
 */

const pageMode = document.body.dataset.page || 'dashboard';

// API endpoints
const API = {
    phones: '/api/phones',
    scan: '/api/phones/scan',
    connect: '/api/connect',
    disconnect: '/api/disconnect',
    status: '/api/status',
    toggleStream: '/api/streams/toggle',
    metrics: '/api/streams/metrics',
    adbConnect: '/api/adb/connect',
    adbDisconnect: '/api/adb/disconnect',
    adbStatus: '/api/adb/status',
};

// State management
const state = {
    phones: [],
    connected: false,
    currentPhone: null,
    adb: {
        ip: '',
        port: 5555,
        phoneReachable: false,
        phoneEnabled: false,
        phoneListening: false,
        hostConnected: false,
        hostState: '',
        autoDisableAtMs: 0,
        message: 'ADB: connect to a phone first',
    },
    streams: [
        { name: 'screen', port: 5000, active: false, icon: '📺', fps: 0, bitrate: 0, latency: 0, bytes: 0, frames: 0 },
        { name: 'camera', port: 5001, active: false, icon: '📷', fps: 0, bitrate: 0, latency: 0, bytes: 0, frames: 0 },
        { name: 'mic', port: 5002, active: false, icon: '🎤', fps: 0, bitrate: 0, latency: 0, bytes: 0, frames: 0 },
        { name: 'speaker', port: 5003, active: false, icon: '🔊', fps: 0, bitrate: 0, latency: 0, bytes: 0, frames: 0 }
    ],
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

// DOM Elements
const elements = {};

// Initialize the application
function init() {
    // Cache shared DOM elements
    elements.connectionStatus = document.getElementById('connectionStatus');
    elements.statusDot = elements.connectionStatus?.querySelector('.status-dot') || null;
    elements.statusText = elements.connectionStatus?.querySelector('.status-text') || null;

    // Dashboard-only elements
    elements.phoneIP = document.getElementById('phoneIP');
    elements.connectBtn = document.getElementById('connectBtn');
    elements.scanBtn = document.getElementById('scanBtn');
    elements.phoneList = document.getElementById('phoneList');
    elements.streamsGrid = document.getElementById('streamsGrid');
    elements.enableAllBtn = document.getElementById('enableAllBtn');
    elements.disableAllBtn = document.getElementById('disableAllBtn');
    elements.adbConnectBtn = document.getElementById('adbConnectBtn');
    elements.adbDisconnectBtn = document.getElementById('adbDisconnectBtn');
    elements.adbStatusText = document.getElementById('adbStatusText');
    elements.adbIndicator = document.getElementById('adbIndicator');

    // Remote-only elements
    elements.remoteScreenToggleBtn = document.getElementById('remoteScreenToggleBtn');
    elements.remoteWakeBtn = document.getElementById('remoteWakeBtn');
    elements.remotePhoneStatus = document.getElementById('remotePhoneStatus');
    elements.remotePowerStatus = document.getElementById('remotePowerStatus');

    // Dashboard event listeners
    if (elements.connectBtn) {
        elements.connectBtn.addEventListener('click', handleConnectionToggle);
    }
    if (elements.scanBtn) {
        elements.scanBtn.addEventListener('click', handleScan);
    }
    if (elements.phoneList) {
        elements.phoneList.addEventListener('click', handlePhoneListClick);
    }
    if (elements.enableAllBtn) {
        elements.enableAllBtn.addEventListener('click', () => toggleAllStreams(true));
    }
    if (elements.disableAllBtn) {
        elements.disableAllBtn.addEventListener('click', () => toggleAllStreams(false));
    }
    if (elements.adbConnectBtn) {
        elements.adbConnectBtn.addEventListener('click', handleADBConnect);
    }
    if (elements.adbDisconnectBtn) {
        elements.adbDisconnectBtn.addEventListener('click', handleADBDisconnect);
    }
    if (elements.streamsGrid) {
        elements.streamsGrid.addEventListener('change', (e) => {
            const toggle = e.target.closest('.stream-toggle-input');
            if (toggle) {
                const streamName = toggle.dataset.stream;
                handleToggleStream(streamName, toggle.checked);
            }
        });
    }
    if (elements.phoneIP) {
        elements.phoneIP.addEventListener('keypress', (e) => {
            if (e.key === 'Enter') handleConnectionToggle();
        });
    }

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

    // Initial render
    renderStreams();
    renderPhoneList();

    updateConnectionUI();

    // Load initial discovered phones and status
    loadDiscoveredPhones();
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
        renderStreams();
        updateStatusDisplay();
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
        updateConnectionStatus(status);
    } catch (error) {
        console.error('Failed to load status:', error);
    }
}

async function loadADBStatus() {
    if (!state.connected) return;
    try {
        const status = await apiCall(API.adbStatus);
        state.adb = { ...state.adb, ...status };
        updateADBUI();
    } catch (error) {
        console.error('Failed to load ADB status:', error);
    }
}

let connectionAction = null;

async function loadDiscoveredPhones() {
    try {
        const phones = await apiCall(API.phones);
        if (Array.isArray(phones)) {
            state.phones = phones;
            renderPhoneList();
            if (state.connected) {
                updateConnectionUI();
            }
        }
    } catch (error) {
        // Non-critical background load
    }
}

async function handleConnectionToggle() {
    if (connectionAction) return;
    if (state.connected) {
        await handleDisconnect();
    } else {
        await handleConnect();
    }
}

async function handleConnect(targetIp = null) {
    if (connectionAction) return;
    const ip = (typeof targetIp === 'string' && targetIp.trim()) ? targetIp.trim() : (elements.phoneIP?.value?.trim() || '');
    
    if (!ip) {
        showError('Please enter a phone IP address');
        return;
    }

    // Validate IP format
    const ipRegex = /^(\d{1,3}\.){3}\d{1,3}$/;
    if (!ipRegex.test(ip)) {
        showError('Invalid IP address format');
        return;
    }

    connectionAction = 'connect';
    updateConnectionUI();

    try {
        await apiCall(API.connect, 'POST', { ip, port: 5000 });
        state.connected = true;
        const matched = state.phones.find(p => p.ip === ip);
        state.currentPhone = matched ? { ...matched, ip } : { ip, name: `Phone (${ip})` };
        void loadADBStatus();
        showSuccess(`Connected to ${ip}`);
    } catch (error) {
        showError(error.message || 'Failed to connect. Is the phone running AllRelay server?');
    } finally {
        connectionAction = null;
        updateConnectionUI();
    }
}

async function handleDisconnect() {
    if (connectionAction) return;
    connectionAction = 'disconnect';
    updateConnectionUI();

    try {
        await apiCall(API.disconnect, 'POST');
        state.connected = false;
        state.currentPhone = null;
        if (elements.phoneIP) {
            elements.phoneIP.value = '';
        }
        resetADBState();
        showSuccess('Disconnected');
    } catch (error) {
        showError(error.message || 'Failed to disconnect');
    } finally {
        connectionAction = null;
        updateConnectionUI();
    }
}

// scanLock prevents overlapping scans when the user spams the button.
// UDP discovery is fragile on Wi-Fi, so subsequent clicks during an in-flight
// scan would just collide on the socket and worsen the "must retry" symptom.
let scanInProgress = false;

async function handleScan() {
    if (scanInProgress) return;
    scanInProgress = true;
    elements.scanBtn.disabled = true;
    elements.scanBtn.innerHTML = '<span class="loading">Scanning...</span>';

    // UDP discovery is lossy (Wi-Fi power-save, doze, ARP misses). One server-side
    // scan already retransmits, but a single empty/in-error result can still be a
    // transient miss. Retry up to SCAN_MAX_RETRIES times server-side; stop early
    // as soon as we get at least one phone.
    const SCAN_MAX_RETRIES = 3;
    let lastError = null;
    let phones = null;

    try {
        for (let attempt = 1; attempt <= SCAN_MAX_RETRIES; attempt++) {
            try {
                phones = await apiCall(API.scan);
                lastError = null;
                if (Array.isArray(phones) && phones.length > 0) {
                    break; // found something — no need to retry
                }
            } catch (err) {
                lastError = err;
                // Hard infra failure (e.g. server can't detect subnet / can't
                // bind UDP) — no point retrying the exact same thing 2 more
                // times. Surface immediately.
                break;
            }
            if (attempt < SCAN_MAX_RETRIES) {
                await new Promise(r => setTimeout(r, 400));
            }
        }

        if (lastError || phones === null) {
            showError('Failed to scan network' + (lastError ? ': ' + (lastError.message || lastError) : ''));
        } else {
            state.phones = phones;
            renderPhoneList();
            if (phones.length === 0) {
                showInfo('No phones found. Make sure AllRelay server is running on your phone.');
            } else {
                showSuccess(`Found ${phones.length} phone(s)`);
            }
        }
    } finally {
        scanInProgress = false;
        elements.scanBtn.disabled = false;
        elements.scanBtn.innerHTML = `
            <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <circle cx="11" cy="11" r="8"/>
                <path d="M21 21l-4.35-4.35"/>
            </svg>
            Scan Network
        `;
    }
}

function resetADBState() {
    state.adb = {
        ip: '',
        port: 5555,
        phoneReachable: false,
        phoneEnabled: false,
        phoneListening: false,
        hostConnected: false,
        hostState: '',
        autoDisableAtMs: 0,
        message: 'ADB: connect to a phone first',
    };
}

function updateADBUI() {
    if (elements.adbConnectBtn) {
        elements.adbConnectBtn.disabled = !state.connected;
    }
    if (elements.adbDisconnectBtn) {
        elements.adbDisconnectBtn.disabled = !state.connected;
    }
    if (elements.adbStatusText) {
        elements.adbStatusText.textContent = formatADBStatusText();
    }
    if (elements.adbIndicator) {
        elements.adbIndicator.className = 'adb-indicator ' + getADBIndicatorClass();
    }
}

function getADBIndicatorClass() {
    if (!state.connected) return 'adb-idle';
    if (state.adb.hostState === 'device') return 'adb-connected';
    if (state.adb.hostState === 'unauthorized') return 'adb-unauthorized';
    if (state.adb.phoneEnabled && state.adb.phoneListening) return 'adb-disconnected';
    return 'adb-idle';
}

function formatADBStatusText() {
    if (!state.connected) {
        return 'ADB: connect to a phone first';
    }
    const parts = [];
    if (state.adb.hostState === 'device') {
        parts.push(`Host connected to ${state.adb.ip || state.currentPhone?.ip}:${state.adb.port || 5555}`);
    } else if (state.adb.hostState === 'unauthorized') {
        parts.push('Host authorization required on phone');
    } else if (state.adb.phoneEnabled && state.adb.phoneListening) {
        parts.push(`Phone ADB listening on port ${state.adb.port || 5555} · host not connected`);
    } else if (state.adb.phoneEnabled) {
        parts.push('Phone ADB enabling...');
    } else {
        parts.push(state.adb.message || 'ADB disabled');
    }

    if (state.adb.autoDisableAtMs) {
        const seconds = Math.max(0, Math.round((state.adb.autoDisableAtMs - Date.now()) / 1000));
        if (seconds > 0) {
            const minutes = Math.ceil(seconds / 60);
            parts.push(`auto-off in ~${minutes} min`);
        }
    }

    return parts.join(' · ');
}

async function handleADBConnect() {
    if (!state.connected) {
        showError('Connect to a phone first');
        return;
    }
    if (elements.adbConnectBtn) elements.adbConnectBtn.disabled = true;
    try {
        const status = await apiCall(API.adbConnect, 'POST');
        state.adb = { ...state.adb, ...status };
        updateADBUI();
        showSuccess(state.adb.hostState === 'device' ? 'ADB connected' : (state.adb.message || 'ADB state updated'));
    } catch (error) {
        if (error.responsePayload && typeof error.responsePayload === 'object') {
            state.adb = { ...state.adb, ...error.responsePayload };
            updateADBUI();
        }
        showError(error.message || 'ADB connect failed');
    } finally {
        updateADBUI();
    }
}

async function handleADBDisconnect() {
    if (!state.connected) {
        showError('Connect to a phone first');
        return;
    }
    if (elements.adbDisconnectBtn) elements.adbDisconnectBtn.disabled = true;
    try {
        const status = await apiCall(API.adbDisconnect, 'POST');
        state.adb = { ...state.adb, ...status };
        updateADBUI();
        showSuccess('ADB disconnected');
    } catch (error) {
        if (error.responsePayload && typeof error.responsePayload === 'object') {
            state.adb = { ...state.adb, ...error.responsePayload };
            updateADBUI();
        }
        showError(error.message || 'ADB disconnect failed');
    } finally {
        updateADBUI();
    }
}

const pendingStreamActions = new Set();
let isBulkActionInProgress = false;

function areStreamControlsDisabled() {
    return !state.connected || isBulkActionInProgress || pendingStreamActions.size > 0;
}

function updateStreamControlsUI() {
    const disabled = areStreamControlsDisabled();
    if (elements.enableAllBtn) {
        elements.enableAllBtn.disabled = disabled;
    }
    if (elements.disableAllBtn) {
        elements.disableAllBtn.disabled = disabled;
    }
    if (elements.streamsGrid) {
        const toggles = elements.streamsGrid.querySelectorAll('.stream-toggle-input');
        toggles.forEach(toggle => {
            const streamName = toggle.dataset.stream;
            const isPending = pendingStreamActions.has(streamName);
            toggle.disabled = disabled || isPending;
        });
    }
}

async function handleToggleStream(streamName, active) {
    if (!state.connected) {
        showError('Connect to a phone first');
        renderStreams();
        updateStreamControlsUI();
        return;
    }

    if (pendingStreamActions.has(streamName)) {
        return;
    }

    const currentStream = getStream(streamName);
    if (currentStream && Boolean(currentStream.active) === Boolean(active)) {
        renderStreams();
        updateStreamControlsUI();
        return;
    }

    let popupOpened = false;
    if (pageMode === 'dashboard' && streamName === 'screen' && active) {
        popupOpened = openRemotePopup();
        if (!popupOpened) {
            showError('Popup blocked. Please allow popups for AllRelay.');
            renderStreams();
            updateStreamControlsUI();
            return;
        }
    }

    pendingStreamActions.add(streamName);
    updateStreamControlsUI();

    try {
        await apiCall(API.toggleStream, 'POST', { stream: streamName, active });

        // Read canonical status after result; no unconditional requested Active
        await loadStatus();

        const canonical = getStream(streamName);
        const succeeded = canonical ? Boolean(canonical.active) === Boolean(active) : true;

        if (streamName === 'screen') {
            if (!canonical?.active) {
                closeRemotePopup();
            } else if (pageMode === 'dashboard') {
                focusRemotePopup();
            }
        }

        if (succeeded) {
            showSuccess(`${streamName} ${active ? 'enabled' : 'disabled'}`);
        } else {
            showError(`Failed to update ${streamName}: server state does not match the request`);
        }
    } catch (error) {
        if (popupOpened) {
            closeRemotePopup();
        }
        // Preserve API error details
        const details = error.message ? error.message : 'Unknown error';
        showError(`Failed to toggle ${streamName}: ${details}`);

        // Rollback state truthfully by reading canonical status
        try {
            await loadStatus();
        } catch (_) {
            renderStreams();
        }
    } finally {
        pendingStreamActions.delete(streamName);
        updateStreamControlsUI();
        renderStreams();
        updateStatusDisplay();
        updateRemoteUI();
    }
}

function toggleAllStreams(active) {
    if (!state.connected || isBulkActionInProgress || pendingStreamActions.size > 0) {
        return;
    }

    // Bulk controls avoid duplicate same-stream actions
    const targets = state.streams.filter(s => Boolean(s.active) !== Boolean(active) && !pendingStreamActions.has(s.name));
    if (targets.length === 0) {
        return;
    }

    isBulkActionInProgress = true;
    updateStreamControlsUI();

    (async () => {
        try {
            for (const target of targets) {
                await handleToggleStream(target.name, active);
            }
        } finally {
            isBulkActionInProgress = false;
            updateStreamControlsUI();
        }
    })();
}

// ============================================
// UI Rendering
// ============================================

function renderStreams() {
    if (!elements.streamsGrid) return;
    const controlsDisabled = areStreamControlsDisabled();
    elements.streamsGrid.innerHTML = state.streams.map(stream => {
        const displayName = stream.name.charAt(0).toUpperCase() + stream.name.slice(1);
        const inputId = `stream-toggle-${stream.name}`;
        const isPending = pendingStreamActions.has(stream.name);
        const isDisabled = controlsDisabled || isPending;
        return `
        <div class="stream-card ${stream.active ? 'active' : 'inactive'}" data-stream="${stream.name}">
            <div class="stream-header">
                <div class="stream-icon">
                    <span aria-hidden="true">${stream.icon}</span>
                </div>
                <label class="stream-toggle" for="${inputId}">
                    <input type="checkbox" 
                           id="${inputId}"
                           name="${inputId}"
                           class="stream-toggle-input" 
                           data-stream="${stream.name}"
                           aria-label="Toggle ${displayName} stream"
                           ${stream.active ? 'checked' : ''}
                           ${isDisabled ? 'disabled' : ''}>
                    <span class="toggle-slider" aria-hidden="true"></span>
                </label>
            </div>
            <div class="stream-name">${displayName}</div>
            <div class="stream-port">${stream.name === 'screen' ? 'Opens popup remote window' : `Port ${stream.port}`}</div>
            ${stream.active ? renderStreamMetrics(stream) : ''}
        </div>
    `;
    }).join('');
}

function renderStreamMetrics(stream) {
    const metrics = [];
    
    if (stream.fps > 0) {
        metrics.push(`<div class="metric"><span class="metric-value">${stream.fps}</span><span class="metric-label">FPS</span></div>`);
    }
    
    if (stream.bitrate > 0) {
        let bitrateStr;
        if (stream.bitrate >= 1_000_000) {
            bitrateStr = `${(stream.bitrate / 1_000_000).toFixed(1)} Mbps`;
        } else if (stream.bitrate >= 1_000) {
            bitrateStr = `${(stream.bitrate / 1_000).toFixed(1)} kbps`;
        } else {
            bitrateStr = `${stream.bitrate} bps`;
        }
        metrics.push(`<div class="metric"><span class="metric-value">${bitrateStr}</span><span class="metric-label">Bitrate</span></div>`);
    }
    
    if (stream.latency > 0) {
        metrics.push(`<div class="metric" title="Estimated latency"><span class="metric-value">${stream.latency}ms</span><span class="metric-label">Est. Latency</span></div>`);
    }
    
    if (metrics.length === 0) {
        return '<div class="stream-metrics"><div class="metric"><span class="metric-value">Active</span></div></div>';
    }
    
    return `<div class="stream-metrics">${metrics.join('')}</div>`;
}

function isPhoneConnected(phone) {
    if (!state.connected || !state.currentPhone) return false;
    const currentIp = state.currentPhone.ip?.trim();
    if (currentIp && phone.ip && currentIp === phone.ip.trim()) {
        return true;
    }
    const currentId = state.currentPhone.id?.trim();
    if (currentId && phone.id && currentId === phone.id.trim()) {
        return true;
    }
    return false;
}

function getBestPhoneIdentity(phone) {
    if (!phone) return null;
    const ip = phone.ip?.trim() || '';
    let name = phone.name?.trim() || '';
    if ((!name || name === `Phone (${ip})` || name === ip) && ip) {
        const matched = state.phones.find(p => p.ip === ip && p.name && p.name !== `Phone (${ip})` && p.name !== ip);
        if (matched) {
            name = matched.name.trim();
        }
    }
    return {
        id: phone.id || ip,
        ip,
        name: name || (ip ? `Phone (${ip})` : 'Connected Phone'),
    };
}

function formatConnectedIdentity(phone) {
    if (!phone) return 'Connected';
    const resolved = getBestPhoneIdentity(phone);
    const name = resolved?.name?.trim() || '';
    const ip = resolved?.ip?.trim() || '';
    if (name && ip) {
        if (name === ip || name === `Phone (${ip})`) {
            return `Connected: ${ip}`;
        }
        return `Connected: ${name} (${ip})`;
    }
    if (name) return `Connected: ${name}`;
    if (ip) return `Connected: ${ip}`;
    return 'Connected';
}

function renderPhoneList() {
    if (!elements.phoneList) return;
    if (state.phones.length === 0) {
        elements.phoneList.innerHTML = `
            <div class="empty-state">
                <svg width="48" height="48" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5">
                    <rect x="5" y="2" width="14" height="20" rx="2" ry="2"/>
                    <line x1="12" y1="18" x2="12.01" y2="18"/>
                </svg>
                <p>No phones discovered yet</p>
                <p class="text-muted">Click "Scan Network" to find phones on your network</p>
            </div>
        `;
        return;
    }

    elements.phoneList.innerHTML = state.phones.map(phone => {
        const connected = isPhoneConnected(phone);
        const displayName = phone.name || (phone.ip ? `Phone (${phone.ip})` : 'Phone');
        return `
            <div class="phone-item ${connected ? 'connected' : ''}" data-phone-id="${escapeHtml(phone.id || phone.ip)}">
                <div class="phone-info">
                    <div class="phone-name">${escapeHtml(displayName)}</div>
                    <div class="phone-ip">${escapeHtml(phone.ip)}</div>
                </div>
                <div class="phone-actions">
                    <button class="btn btn-sm ${connected ? 'btn-danger' : 'btn-primary'}" 
                            data-phone-action="${connected ? 'disconnect' : 'connect'}"
                            data-phone-ip="${escapeHtml(phone.ip)}"
                            aria-label="${connected ? 'Disconnect' : 'Connect'} ${escapeHtml(displayName)}"
                            ${connectionAction ? 'disabled' : ''}>
                        ${connected ? 'Disconnect' : 'Connect'}
                    </button>
                </div>
            </div>
        `;
    }).join('');
}

function handlePhoneListClick(e) {
    const btn = e.target.closest('button[data-phone-action]');
    if (!btn || btn.disabled) return;
    const action = btn.dataset.phoneAction;
    const ip = btn.dataset.phoneIp;
    if (action === 'disconnect') {
        handleDisconnect();
    } else if (action === 'connect') {
        connectToPhone(ip);
    }
}

function updateConnectionUI() {
    // Update status indicator
    if (elements.statusDot) {
        elements.statusDot.className = `status-dot ${state.connected ? 'connected' : 'disconnected'}`;
    }
    if (elements.statusText) {
        elements.statusText.textContent = state.connected 
            ? formatConnectedIdentity(state.currentPhone) 
            : 'Disconnected';
    }

    // Update connect button and phone IP input (dashboard only)
    if (elements.connectBtn) {
        elements.connectBtn.disabled = connectionAction !== null;
        elements.connectBtn.textContent = connectionAction === 'connect'
            ? 'Connecting...'
            : connectionAction === 'disconnect' ? 'Disconnecting...' : state.connected ? 'Disconnect' : 'Connect';
        elements.connectBtn.className = state.connected ? 'btn btn-danger' : 'btn btn-primary';
    }

    if (elements.phoneIP) {
        if (state.connected) {
            elements.phoneIP.disabled = true;
            if (state.currentPhone?.ip) {
                elements.phoneIP.value = state.currentPhone.ip;
            }
        } else {
            elements.phoneIP.disabled = connectionAction !== null;
        }
    }

    updateStreamControlsUI();
    updateADBUI();
    renderPhoneList();
}

function updateConnectionStatus(status) {
    const connectionChanged = status.connected !== state.connected;
    state.connected = status.connected;
    state.currentPhone = status.phone || null;
    if (status.adb) {
        state.adb = {
            ...state.adb,
            ...status.adb,
            message: status.adb.message || state.adb.message,
        };
    } else if (!state.connected) {
        resetADBState();
    }

    if (!state.connected) {
        state.remoteModeLogEmitted = false;
        resetClipboardState();
        closeRemotePopup();
        resetADBState();
    }

    updateConnectionUI();

    if (status.streams) {
        status.streams.forEach(s => {
            const stream = state.streams.find(st => st.name === s.name);
            if (stream) {
                Object.assign(stream, s);
            }
        });
        renderStreams();
    }

    const screen = getStream('screen');
    showScreenViewer(Boolean(screen?.active && state.connected));
    if (pageMode === 'remote' && !screenActive) {
        state.screenInitRequested = false;
    }
    if (pageMode === 'dashboard' && !screen?.active && !pendingStreamActions.has('screen')) {
        closeRemotePopup();
    }
    updateStatusDisplay();
    updateRemoteUI();
    maybeApplyRemoteMode();
}

function updateStatusDisplay() {
    const statusCards = {
        screen: { value: 'screenStatus', meta: 'screenMeta' },
        camera: { value: 'cameraStatus', meta: 'cameraMeta' },
        mic: { value: 'micStatus', meta: 'micMeta' },
        speaker: { value: 'speakerStatus', meta: 'speakerMeta' }
    };

    state.streams.forEach(stream => {
        const card = statusCards[stream.name];
        if (card) {
            const valueEl = document.getElementById(card.value);
            const metaEl = document.getElementById(card.meta);
            
            if (valueEl) {
                valueEl.textContent = stream.active ? 'Active' : 'Inactive';
                valueEl.className = `status-value ${stream.active ? 'active' : 'inactive'}`;
            }
            
            if (metaEl && stream.active) {
                if (stream.fps > 0) {
                    metaEl.textContent = `${stream.fps} FPS`;
                } else if (stream.bitrate > 0) {
                    metaEl.textContent = `${stream.bitrate} kbps`;
                } else {
                    metaEl.textContent = 'Streaming';
                }
            } else if (metaEl) {
                metaEl.textContent = '--';
            }
        }
    });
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

function showSuccess(message) {
    showToast(message, 'success');
}

function showError(message) {
    showToast(message, 'error');
}

function showInfo(message) {
    showToast(message, 'info');
}

function showToast(message, type = 'info') {
    // Create toast element
    const toast = document.createElement('div');
    toast.className = `toast toast-${type}`;
    toast.textContent = message;
    
    // Style the toast
    Object.assign(toast.style, {
        position: 'fixed',
        bottom: '20px',
        right: '20px',
        padding: '12px 24px',
        background: type === 'success' ? 'var(--color-success)' : 
                   type === 'error' ? 'var(--color-danger)' : 'var(--color-primary)',
        color: 'white',
        borderRadius: 'var(--radius-md)',
        boxShadow: 'var(--shadow-lg)',
        zIndex: '1000',
        fontSize: 'var(--font-size-sm)',
        fontFamily: 'var(--font-family)',
        transition: 'opacity 0.3s, transform 0.3s',
        opacity: '0',
        transform: 'translateY(20px)'
    });
    
    document.body.appendChild(toast);
    
    // Animate in
    requestAnimationFrame(() => {
        toast.style.opacity = '1';
        toast.style.transform = 'translateY(0)';
    });
    
    // Remove after 3 seconds
    setTimeout(() => {
        toast.style.opacity = '0';
        toast.style.transform = 'translateY(20px)';
        setTimeout(() => toast.remove(), 300);
    }, 3000);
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

async function connectToPhone(ip) {
    if (connectionAction || !ip) return;
    if (elements.phoneIP) {
        elements.phoneIP.value = ip;
    }
    await handleConnect(ip);
}

window.connectToPhone = connectToPhone;
window.handleDisconnect = handleDisconnect;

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
            // Same shortcuts as scrcpy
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
    screenInputEl.addEventListener('input', (e) => {
        // Wait for the end of the composition to send its result.
        if (!e.isComposing) sendScreenInputChanges();
    });
    screenInputEl.addEventListener('compositionend', sendScreenInputChanges);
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
    for (let i = common; i < before.length; i++) {
        sendKeyPress(ANDROID_KEYCODE_DEL);
    }
    const added = after.slice(common).join('');
    if (added) {
        sendText(added);
    }
    screenInputText = text;
    if (after.length > SCREEN_INPUT_MAX_LENGTH && /\s$/.test(text)) {
        resetScreenInput();
    }
}

function sendText(text) {
    if (new TextEncoder().encode(text).length <= SCRCPY_INJECT_TEXT_MAX_LENGTH) {
        sendControlPacket(buildTextControlMessage(text));
    } else {
        sendControlPacket(buildSetClipboardControlMessage(text, true));
    }
}

function isPasteShortcut(e) {
    if (e.altKey) return false;
    return ((e.ctrlKey || e.metaKey) && e.code === 'KeyV') || (e.shiftKey && !e.ctrlKey && e.code === 'Insert');
}

function handleScreenKeyDown(e) {
    if (!screenActive) return;
    // The key is handled by the input method.
    if (e.isComposing || e.keyCode === 229) return;
    focusScreenInput();
    updateModifierKeyState(e, true);

    // Let the browser fire the paste event, which provides the local clipboard.
    if (isPasteShortcut(e)) {
        resetScreenInput();
        return;
    }
    // Let the text input receive the character, or remove one it still contains.
    if (isTextKey(e) || (e.code === 'Backspace' && !e.ctrlKey && !e.altKey && screenInputText)) return;

    const keycode = mapBrowserKeyToAndroid(e);
    if (keycode == null) return;
    e.preventDefault();
    if (!isModifierKey(e)) {
        resetScreenInput();
    }
    phoneKeysDown.set(e.code, keycode);
    sendControlPacket(buildKeyControlMessage({
        action: ANDROID_KEY_ACTION_DOWN,
        keycode,
        repeat: e.repeat ? 1 : 0,
        metaState: getAndroidMetaState(e),
    }));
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
    sendControlPacket(new Uint8Array([SCRCPY_CONTROL_TYPE_RESET_VIDEO]));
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

const SCRCPY_CONTROL_TYPE_KEYCODE = 0;
const SCRCPY_CONTROL_TYPE_TEXT = 1;
const SCRCPY_CONTROL_TYPE_TOUCH = 2;
const SCRCPY_CONTROL_TYPE_SCROLL = 3;
const SCRCPY_CONTROL_TYPE_SET_CLIPBOARD = 9;
const SCRCPY_CONTROL_TYPE_SET_DISPLAY_POWER = 10;
// The AllRelay daemon only restarts the encoder if it cannot produce a key frame.
const SCRCPY_CONTROL_TYPE_RESET_VIDEO = 17;
const SCRCPY_INJECT_TEXT_MAX_LENGTH = 300;
const SCRCPY_CLIPBOARD_TEXT_MAX_LENGTH = (1 << 18) - 14;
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
    view.setUint8(0, SCRCPY_CONTROL_TYPE_KEYCODE);
    view.setUint8(1, action);
    view.setInt32(2, keycode, false);
    view.setInt32(6, repeat, false);
    view.setInt32(10, metaState, false);
    return data;
}

function buildTextControlMessage(text) {
    const encoder = new TextEncoder();
    const encoded = encoder.encode(truncateUTF8(text, SCRCPY_INJECT_TEXT_MAX_LENGTH));
    const data = new Uint8Array(1 + 4 + encoded.length);
    const view = new DataView(data.buffer);
    view.setUint8(0, SCRCPY_CONTROL_TYPE_TEXT);
    view.setUint32(1, encoded.length, false);
    data.set(encoded, 5);
    return data;
}

function buildSetClipboardControlMessage(text, paste = false) {
    const encoder = new TextEncoder();
    const encoded = encoder.encode(truncateUTF8(text, SCRCPY_CLIPBOARD_TEXT_MAX_LENGTH));
    const data = new Uint8Array(1 + 8 + 1 + 4 + encoded.length);
    const view = new DataView(data.buffer);
    view.setUint8(0, SCRCPY_CONTROL_TYPE_SET_CLIPBOARD);
    setUint64BE(view, 1, 0);
    view.setUint8(9, paste ? 1 : 0);
    view.setUint32(10, encoded.length, false);
    data.set(encoded, 14);
    return data;
}

function buildTouchControlMessage({ action, pointerId, x, y, screenWidth, screenHeight, pressure, actionButton, buttons }) {
    const data = new Uint8Array(32);
    const view = new DataView(data.buffer);
    view.setUint8(0, SCRCPY_CONTROL_TYPE_TOUCH);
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
    view.setUint8(0, SCRCPY_CONTROL_TYPE_SCROLL);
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
    view.setUint8(0, SCRCPY_CONTROL_TYPE_SET_DISPLAY_POWER);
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
