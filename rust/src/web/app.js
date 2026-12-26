'use strict';

(() => {
  const TOKEN_KEY = 'bochoy.gateway.token';
  const TERMINAL_STATES = ['succeeded', 'failed', 'superseded', 'cancelled'];
  let token = window.sessionStorage.getItem(TOKEN_KEY) || '';
  let generation = 0;
  let exited = false;
  let currentStatus = null;
  let latestDiscoveryId = '';
  let discoveredCandidates = [];
  let statusTimer = null;
  let statusRequest = null;
  let activeQuery = null;
  const operationPolls = {
    operation: { timer: null, request: null, operationId: null, outputId: 'operation-output' },
    stop: { timer: null, request: null, operationId: null, outputId: 'stop-output' },
  };
  const clientId = crypto.randomUUID();

  const element = (id) => document.getElementById(id);
  const render = (id, value) => {
    element(id).textContent = value;
  };
  const redact = (value) => {
    const text = String(value);
    return token ? text.split(token).join('[redacted]') : text;
  };

  function showError(error) {
    const message = error && error.message ? error.message : 'request failed';
    render('message', redact(`${error && error.http ? '' : 'Network error: '}${message}`));
  }

  async function responseError(response) {
    let detail = '';
    try {
      const body = await response.json();
      detail = [body.code, body.message].filter(Boolean).join(': ');
    } catch (_error) {
      detail = 'No JSON error detail';
    }
    const error = new Error(`HTTP ${response.status}${detail ? ` ${detail}` : ''}`);
    error.http = true;
    return error;
  }

  function authorizationHeaders() {
    return { Authorization: `Bearer ${token}` };
  }

  function clearTimer(owner, key) {
    if (owner[key] !== null) {
      window.clearTimeout(owner[key]);
      owner[key] = null;
    }
  }

  function clearStatusTimer() {
    if (statusTimer !== null) {
      window.clearTimeout(statusTimer);
      statusTimer = null;
    }
  }

  function clearOperationTimers() {
    for (const poll of Object.values(operationPolls)) {
      clearTimer(poll, 'timer');
    }
  }

  function clearAllTimers() {
    clearStatusTimer();
    clearOperationTimers();
  }

  function scheduleStatus() {
    if (!token || exited || document.hidden || statusTimer !== null) {
      return;
    }
    statusTimer = window.setTimeout(() => {
      statusTimer = null;
      void refreshStatus();
    }, 2000);
  }

  async function refreshStatus() {
    if (!token || exited || document.hidden || statusRequest !== null) {
      return;
    }
    clearStatusTimer();
    if (activeQuery !== null) {
      scheduleStatus();
      return;
    }
    const requestMarker = {};
    const requestGeneration = generation;
    statusRequest = requestMarker;
    activeQuery = requestMarker;
    let authenticationFailed = false;
    try {
      const response = await fetch('/v1/status', { headers: authorizationHeaders() });
      if (!response.ok) {
        authenticationFailed = response.status === 401;
        throw await responseError(response);
      }
      const status = await response.json();
      if (requestGeneration !== generation || !token) {
        return;
      }
      currentStatus = status;
      render('status-output', redact(JSON.stringify(status, null, 2)));
      render('message', 'Passive status updated; no device action was requested.');
    } catch (error) {
      if (requestGeneration === generation) {
        showError(error);
      }
    } finally {
      if (statusRequest === requestMarker) {
        statusRequest = null;
        if (activeQuery === requestMarker) {
          activeQuery = null;
        }
        if (!authenticationFailed && requestGeneration === generation) {
          scheduleStatus();
        }
      }
    }
  }

  function renderCandidates() {
    const options = discoveredCandidates.map((candidate) => {
      const option = document.createElement('option');
      option.value = candidate.candidateId;
      option.textContent = `${candidate.displayName || 'Unnamed grinder'} (${candidate.candidateId})`;
      return option;
    });
    element('candidates').replaceChildren(...options);
  }

  function renderOperation(operation, outputId = 'operation-output') {
    let output = JSON.stringify(operation, null, 2);
    if (outputId === 'operation-output' && operation.kind === 'discover' && operation.state === 'succeeded') {
      const candidates = operation.result && Array.isArray(operation.result.candidates)
        ? operation.result.candidates
        : [];
      discoveredCandidates = candidates;
      latestDiscoveryId = operation.operationId;
      renderCandidates();
      if (candidates.length === 0) {
        output += '\nNo candidates found.';
      }
    }
    const revision = operation.result && operation.result.parametersRevision
      ? operation.result.parametersRevision
      : operation.parametersRevision;
    if (operation.state === 'succeeded' && revision) {
      output += `\nReady revision: ${revision}`;
    }
    render(outputId, redact(output));
  }

  function scheduleOperation(channel, operationId) {
    const poll = operationPolls[channel];
    poll.operationId = operationId;
    clearTimer(poll, 'timer');
    if (!token || exited || document.hidden) {
      return;
    }
    poll.timer = window.setTimeout(async () => {
      poll.timer = null;
      if (!token || exited || document.hidden || poll.request !== null) {
        return;
      }
      if (activeQuery !== null) {
        scheduleOperation(channel, operationId);
        return;
      }
      const requestMarker = {};
      const requestGeneration = generation;
      poll.request = requestMarker;
      activeQuery = requestMarker;
      try {
        const response = await fetch(`/v1/operations/${encodeURIComponent(operationId)}`, {
          headers: authorizationHeaders(),
        });
        if (!response.ok) {
          throw await responseError(response);
        }
        const operation = await response.json();
        if (requestGeneration !== generation || !token) {
          return;
        }
        renderOperation(operation, poll.outputId);
        if (TERMINAL_STATES.includes(operation.state)) {
          poll.operationId = null;
        } else {
          scheduleOperation(channel, operationId);
        }
      } catch (error) {
        if (requestGeneration === generation) {
          if (channel === 'stop') {
            render(poll.outputId, redact(error.message || 'Stop polling failed'));
          }
          showError(error);
        }
      } finally {
        if (poll.request === requestMarker) {
          poll.request = null;
          if (activeQuery === requestMarker) {
            activeQuery = null;
          }
        }
      }
    }, 500);
  }

  async function postOperation(request) {
    const response = await fetch('/v1/operations', {
      method: 'POST',
      headers: { ...authorizationHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify(request),
    });
    if (!response.ok) {
      throw await responseError(response);
    }
    return response.json();
  }

  async function submitOperation(kind, details = {}, channel = 'operation') {
    if (!token || exited) {
      render('message', 'Unlock before requesting an operation.');
      return;
    }
    const request = {
      clientId,
      clientRequestId: crypto.randomUUID(),
      kind,
      ...details,
    };
    const requestGeneration = generation;
    let lastError = null;
    for (let attempt = 0; attempt < 2; attempt += 1) {
      try {
        const operation = await postOperation(request);
        if (requestGeneration !== generation || !token) {
          return;
        }
        const poll = operationPolls[channel];
        renderOperation(operation, poll.outputId);
        if (TERMINAL_STATES.includes(operation.state)) {
          poll.operationId = null;
        } else {
          scheduleOperation(channel, operation.operationId);
        }
        return;
      } catch (error) {
        lastError = error;
        if (error.http || requestGeneration !== generation || !token) {
          break;
        }
      }
    }
    showError(lastError);
  }

  element('scan').addEventListener('click', async () => {
    await submitOperation('discover');
  });

  element('recheck').addEventListener('click', async () => {
    await submitOperation('recheck');
  });

  element('start').addEventListener('click', async () => {
    const ready = currentStatus && currentStatus.ready;
    if (!ready || !ready.parametersRevision) {
      render('message', 'Smart Start requires a Ready revision in the current passive status.');
      return;
    }
    const revision = ready.parametersRevision;
    const name = currentStatus.binding && currentStatus.binding.displayName
      ? currentStatus.binding.displayName
      : 'the bound grinder';
    if (!window.confirm(`Start ${name} using Ready revision ${revision}?`)) {
      render('message', 'Smart Start not requested.');
      return;
    }
    await submitOperation('smartStart', { parametersRevision: revision });
  });

  element('load').addEventListener('click', async () => {
    const values = [
      ['target', 1500],
      ['motor', 1500],
      ['feed', 150],
    ].map(([id, maximum]) => {
      const input = element(id).value;
      if (!/^\d+$/.test(input)) {
        return null;
      }
      const value = Number(input);
      return Number.isSafeInteger(value) && value <= maximum ? value : null;
    });
    if (values.some((value) => value === null)) {
      render('message', 'Complete integer parameters are required: target 0–1500, motor 0–1500, feed 0–150.');
      return;
    }
    await submitOperation('loadParameters', {
      parameters: {
        targetGrindSetting: values[0],
        motorSetting: values[1],
        feedSetting: values[2],
      },
    });
  });

  element('bind').addEventListener('click', async () => {
    const candidateId = element('candidates').value;
    if (!latestDiscoveryId || !discoveredCandidates.some((item) => item.candidateId === candidateId)) {
      render('message', 'Select a candidate from the completed discovery operation.');
      return;
    }
    await submitOperation('bind', { discoveryOperationId: latestDiscoveryId, candidateId });
  });

  element('unbind').addEventListener('click', async () => {
    if (!token || exited) {
      render('message', 'Unlock before unbinding.');
      return;
    }
    const requestGeneration = generation;
    try {
      const response = await fetch('/v1/binding', {
        method: 'DELETE',
        headers: authorizationHeaders(),
      });
      if (!response.ok) {
        throw await responseError(response);
      }
      const status = await response.json();
      if (requestGeneration !== generation || !token) {
        return;
      }
      currentStatus = status;
      render('status-output', redact(JSON.stringify(status, null, 2)));
      render('message', 'Binding cleared; no device write was requested.');
    } catch (error) {
      if (requestGeneration === generation) {
        showError(error);
      }
    }
  });

  async function diagnosticsJson(path, options = {}) {
    if (!token || exited) {
      render('message', 'Unlock before managing diagnostics.');
      return null;
    }
    const requestGeneration = generation;
    try {
      const response = await fetch(path, {
        ...options,
        headers: { ...authorizationHeaders(), ...(options.headers || {}) },
      });
      if (!response.ok) {
        throw await responseError(response);
      }
      const status = await response.json();
      if (requestGeneration !== generation || !token) {
        return null;
      }
      render('diagnostics-status', redact(JSON.stringify(status, null, 2)));
      render('message', 'Diagnostics management completed; no device operation was requested.');
      return status;
    } catch (error) {
      if (requestGeneration === generation) {
        showError(error);
      }
      return null;
    }
  }

  element('diagnostics-refresh').addEventListener('click', async () => {
    await diagnosticsJson('/v1/diagnostics');
  });

  element('diagnostics-enable').addEventListener('click', async () => {
    await diagnosticsJson('/v1/diagnostics', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: true }),
    });
  });

  element('diagnostics-disable').addEventListener('click', async () => {
    await diagnosticsJson('/v1/diagnostics', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: false }),
    });
  });

  element('diagnostics-clear').addEventListener('click', async () => {
    if (!token || exited) {
      render('message', 'Unlock before clearing diagnostics.');
      return;
    }
    if (!window.confirm('Clear all retained diagnostic events? The diagnostics switch will not change.')) {
      render('message', 'Diagnostics clear not requested.');
      return;
    }
    await diagnosticsJson('/v1/diagnostics/events', { method: 'DELETE' });
  });

  element('diagnostics-export').addEventListener('click', async () => {
    if (!token || exited) {
      render('message', 'Unlock before exporting diagnostics.');
      return;
    }
    const requestGeneration = generation;
    try {
      const response = await fetch('/v1/diagnostics/export', {
        headers: authorizationHeaders(),
      });
      if (!response.ok) {
        throw await responseError(response);
      }
      const bytes = await response.arrayBuffer();
      if (requestGeneration !== generation || !token) {
        return;
      }
      const blob = new Blob([bytes], { type: 'application/zip' });
      const objectUrl = URL.createObjectURL(blob);
      try {
        const anchor = document.createElement('a');
        anchor.href = objectUrl;
        anchor.download = 'bochoy-diagnostics.zip';
        anchor.click();
      } finally {
        URL.revokeObjectURL(objectUrl);
      }
      render('message', 'Diagnostics ZIP downloaded. Nearby-device identifiers and advertisement data may be privacy-sensitive.');
    } catch (error) {
      if (requestGeneration === generation) {
        showError(error);
      }
    }
  });

  element('stop').addEventListener('click', async () => {
    await submitOperation('stop', {}, 'stop');
  });

  element('unlock-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const enteredToken = element('token').value;
    if (!enteredToken) {
      render('message', 'Enter the gateway token.');
      return;
    }
    token = enteredToken;
    window.sessionStorage.setItem(TOKEN_KEY, token);
    await refreshStatus();
  });

  element('refresh').addEventListener('click', async () => {
    await refreshStatus();
  });

  element('logout').addEventListener('click', () => {
    generation += 1;
    token = '';
    window.sessionStorage.removeItem(TOKEN_KEY);
    element('token').value = '';
    statusRequest = null;
    activeQuery = null;
    clearAllTimers();
    for (const poll of Object.values(operationPolls)) {
      poll.request = null;
      poll.operationId = null;
    }
    currentStatus = null;
    latestDiscoveryId = '';
    discoveredCandidates = [];
    renderCandidates();
    render('status-output', '');
    render('diagnostics-status', '');
    render('operation-output', '');
    render('stop-output', '');
    render('message', 'Logged out; token and device data cleared.');
  });

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      clearAllTimers();
    } else {
      void refreshStatus();
      for (const [channel, poll] of Object.entries(operationPolls)) {
        if (poll.operationId !== null) {
          scheduleOperation(channel, poll.operationId);
        }
      }
    }
  });

  window.addEventListener('pagehide', () => {
    exited = true;
    generation += 1;
    statusRequest = null;
    activeQuery = null;
    clearAllTimers();
    for (const poll of Object.values(operationPolls)) {
      poll.request = null;
      poll.operationId = null;
    }
  });

  if (token) {
    void refreshStatus();
  }
})();
