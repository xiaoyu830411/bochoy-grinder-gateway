'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const SCRIPT = fs.readFileSync(path.join(__dirname, '..', 'src', 'web', 'app.js'), 'utf8');
const TOKEN = 'browser-secret-token-0123456789abcdef';

class FakeStorage {
  constructor() {
    this.values = new Map();
  }

  getItem(key) {
    return this.values.has(key) ? this.values.get(key) : null;
  }

  setItem(key, value) {
    this.values.set(key, String(value));
  }

  removeItem(key) {
    this.values.delete(key);
  }
}

class FakeElement {
  constructor(id = '', tagName = 'div') {
    this.id = id;
    this.tagName = tagName.toUpperCase();
    this.value = '';
    this.disabled = false;
    this.hidden = false;
    this.children = [];
    this.listeners = new Map();
    this.attributes = new Map();
    this._textContent = '';
  }

  get textContent() {
    return this._textContent;
  }

  set textContent(value) {
    this._textContent = String(value);
  }

  set innerHTML(_value) {
    throw new Error('innerHTML is forbidden in the operator UI');
  }

  addEventListener(type, listener) {
    const listeners = this.listeners.get(type) || [];
    listeners.push(listener);
    this.listeners.set(type, listeners);
  }

  async dispatch(type) {
    const event = { preventDefault() {}, target: this };
    for (const listener of this.listeners.get(type) || []) {
      await listener(event);
    }
  }

  async click() {
    assert.equal(this.disabled, false, `${this.id || this.tagName} must not be disabled`);
    await this.dispatch('click');
  }

  appendChild(child) {
    this.children.push(child);
    return child;
  }

  replaceChildren(...children) {
    this.children = children;
  }

  setAttribute(name, value) {
    this.attributes.set(name, String(value));
  }
}

function jsonResponse(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  };
}

function binaryResponse(status, bytes) {
  return {
    ok: status >= 200 && status < 300,
    status,
    arrayBuffer: async () => Uint8Array.from(bytes).buffer,
  };
}

function diagnosticsStatus(enabled = false) {
  return {
    contractVersion: 1,
    enabled,
    enabledAt: enabled ? '2026-12-25T00:00:00Z' : null,
    recordingUntil: enabled ? '2026-12-26T00:00:00Z' : null,
    storageState: 'ok',
    eventCount: enabled ? 3 : 0,
    retainedBytes: enabled ? 512 : 0,
    oldestEventAt: null,
    newestEventAt: null,
    storageError: null,
  };
}

function unboundStatus() {
  return {
    contractVersion: 1,
    service: { state: 'running', version: '0.1.0' },
    binding: { state: 'unbound', displayName: null, platformDeviceId: null },
    physicalConnection: { state: 'disconnected', generation: 0 },
    activeOperations: [],
    ready: null,
    observation: {
      basis: 'none',
      observedAt: null,
      connectionGeneration: null,
      deviceState: 'unknown',
      activityOrigin: 'none',
      currentGrindSetting: null,
      motorSetting: null,
      feedSetting: null,
    },
    lastError: null,
  };
}

function createUi({ storage = new FakeStorage(), fetchImpl, confirmResults = [] } = {}) {
  const ids = [
    'unlock-form', 'token', 'message', 'logout', 'refresh', 'status-output',
    'scan', 'candidates', 'bind', 'unbind', 'operation-output',
    'recheck', 'target', 'motor', 'feed', 'load', 'start', 'stop', 'stop-output',
    'diagnostics-status', 'diagnostics-refresh', 'diagnostics-enable',
    'diagnostics-disable', 'diagnostics-export', 'diagnostics-clear',
  ];
  const elements = new Map(ids.map((id) => [id, new FakeElement(id)]));
  const document = {
    hidden: false,
    listeners: new Map(),
    getElementById(id) {
      return elements.get(id) || null;
    },
    createElement(tagName) {
      const element = new FakeElement('', tagName);
      createdElements.push(element);
      return element;
    },
    addEventListener(type, listener) {
      this.listeners ||= new Map();
      const values = this.listeners.get(type) || [];
      values.push(listener);
      this.listeners.set(type, values);
    },
  };
  const windowListeners = new Map();
  const timers = new Map();
  const calls = [];
  const logs = [];
  const createdElements = [];
  const objectUrls = [];
  const revokedUrls = [];
  const confirmMessages = [];
  let nextTimer = 1;
  let nextUuid = 1;
  const defaultFetch = async (url, options = {}) => {
    calls.push({ url, options });
    if (url === '/v1/status' && (!options.method || options.method === 'GET')) {
      return jsonResponse(200, unboundStatus());
    }
    throw new Error(`unexpected fetch ${url}`);
  };
  const fetch = fetchImpl || defaultFetch;
  const instrumentedFetch = async (url, options = {}) => {
    if (fetchImpl) {
      calls.push({ url, options });
    }
    return fetch(url, options);
  };
  const setTimeoutFake = (callback, milliseconds) => {
    const id = nextTimer++;
    timers.set(id, { callback, milliseconds });
    return id;
  };
  const clearTimeoutFake = (id) => timers.delete(id);
  const consoleFake = {
    log: (...values) => logs.push(values.join(' ')),
    error: (...values) => logs.push(values.join(' ')),
  };
  const window = {
    sessionStorage: storage,
    setTimeout: setTimeoutFake,
    clearTimeout: clearTimeoutFake,
    confirm(message) {
      confirmMessages.push(message);
      return confirmResults.length > 0 ? confirmResults.shift() : true;
    },
    addEventListener(type, listener) {
      const values = windowListeners.get(type) || [];
      values.push(listener);
      windowListeners.set(type, values);
    },
  };
  const context = {
    window,
    document,
    fetch: instrumentedFetch,
    console: consoleFake,
    setTimeout: setTimeoutFake,
    clearTimeout: clearTimeoutFake,
    crypto: { randomUUID: () => `request-${nextUuid++}` },
    Blob: class FakeBlob {
      constructor(parts, options = {}) {
        this.parts = parts;
        this.type = options.type || '';
      }
    },
    URL: {
      createObjectURL(blob) {
        const url = `blob:diagnostics-${objectUrls.length + 1}`;
        objectUrls.push({ url, blob });
        return url;
      },
      revokeObjectURL(url) {
        revokedUrls.push(url);
      },
    },
  };
  vm.runInNewContext(SCRIPT, context, { filename: 'app.js' });

  return {
    calls,
    confirmMessages,
    createdElements,
    document,
    elements,
    logs,
    objectUrls,
    revokedUrls,
    storage,
    timers,
    windowListeners,
    async flush() {
      for (let index = 0; index < 8; index += 1) {
        await new Promise((resolve) => setImmediate(resolve));
      }
    },
    async runTimer(milliseconds) {
      const entry = [...timers.entries()].find(([, timer]) => timer.milliseconds === milliseconds);
      assert.ok(entry, `missing ${milliseconds}ms timer`);
      timers.delete(entry[0]);
      await entry[1].callback();
      await this.flush();
    },
    beginTimer(milliseconds) {
      const entry = [...timers.entries()].find(([, timer]) => timer.milliseconds === milliseconds);
      assert.ok(entry, `missing ${milliseconds}ms timer`);
      timers.delete(entry[0]);
      return entry[1].callback();
    },
    get(id) {
      const element = elements.get(id);
      assert.ok(element, `missing fake element ${id}`);
      return element;
    },
    addElement(id, tagName) {
      const element = new FakeElement(id, tagName);
      elements.set(id, element);
      return element;
    },
    allText() {
      return [...elements.values()].map((element) => element.textContent).join('\n');
    },
  };
}

test('status failures are visible without exposing the token in text, URLs, or logs', async () => {
  const unauthorized = createUi({
    fetchImpl: async () => jsonResponse(401, {
      code: 'unauthorized',
      message: 'a valid Bearer token is required',
      retryable: false,
    }),
  });
  unauthorized.get('token').value = TOKEN;
  await unauthorized.get('unlock-form').dispatch('submit');
  await unauthorized.flush();
  assert.match(unauthorized.get('message').textContent, /401/);
  assert.match(unauthorized.get('message').textContent, /unauthorized/);
  assert.equal(unauthorized.timers.size, 0, 'authentication failure stops passive polling');
  assert.ok(!unauthorized.allText().includes(TOKEN));
  assert.ok(!unauthorized.logs.join('\n').includes(TOKEN));
  assert.ok(unauthorized.calls.every((call) => !call.url.includes(TOKEN)));

  const offline = createUi({
    fetchImpl: async () => {
      throw new Error(`connection failed near ${TOKEN}`);
    },
  });
  offline.get('token').value = TOKEN;
  await offline.get('unlock-form').dispatch('submit');
  await offline.flush();
  assert.match(offline.get('message').textContent, /Network error/);
  assert.ok(offline.get('message').textContent.includes('[redacted]'));
  assert.ok(!offline.allText().includes(TOKEN));
  assert.ok(!offline.logs.join('\n').includes(TOKEN));
  assert.ok(offline.calls.every((call) => !call.url.includes(TOKEN)));
});

function readyStatus(revision = 'rev-ready') {
  const status = unboundStatus();
  status.binding = { state: 'bound', displayName: 'Workshop grinder', platformDeviceId: 'local-id' };
  status.ready = {
    parametersRevision: revision,
    parameters: { targetGrindSetting: 830, motorSetting: 1200, feedSetting: 100 },
    verifiedAt: '2026-12-24T00:00:00Z',
  };
  status.observation = {
    ...status.observation,
    basis: 'lastKnown',
    observedAt: '2026-12-24T00:00:00Z',
    deviceState: 'knownIdle',
    currentGrindSetting: 830,
    motorSetting: 1200,
    feedSetting: 100,
  };
  return status;
}

function acceptedOperation(operationId, kind) {
  return {
    contractVersion: 1,
    operationId,
    kind,
    state: 'queued',
    phase: 'queued',
    clientId: 'ui-client',
    clientRequestId: 'client-request',
    createdAt: '2026-12-24T00:00:00Z',
    updatedAt: '2026-12-24T00:00:00Z',
    startedAt: null,
    completedAt: null,
    parameters: null,
    parametersRevision: null,
    result: null,
    error: null,
  };
}

function terminalOperation(operationId, kind, result = null, error = null) {
  return {
    ...acceptedOperation(operationId, kind),
    state: error ? 'failed' : 'succeeded',
    phase: 'completed',
    completedAt: '2026-12-24T00:00:01Z',
    result,
    error,
  };
}

async function unlock(ui) {
  ui.get('token').value = TOKEN;
  await ui.get('unlock-form').dispatch('submit');
  await ui.flush();
}

test('discovery polls by operation ID and binding preserves opaque candidate identity', async () => {
  const discovery = acceptedOperation('op-discover', 'discover');
  const binding = acceptedOperation('op-bind', 'bind');
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        const body = JSON.parse(options.body);
        if (body.kind === 'discover') return jsonResponse(202, discovery);
        if (body.kind === 'bind') return jsonResponse(200, binding);
      }
      if (url === '/v1/operations/op-discover') {
        return jsonResponse(200, terminalOperation('op-discover', 'discover', {
          candidates: [
            { candidateId: 'candidate-1', displayName: '<img src=x onerror=alert(1)>' },
            { candidateId: 'candidate-2', displayName: 'Other grinder' },
          ],
        }));
      }
      if (url === '/v1/operations/op-bind') {
        return jsonResponse(200, terminalOperation('op-bind', 'bind', { bound: true }));
      }
      if (url === '/v1/binding' && options.method === 'DELETE') {
        return jsonResponse(409, {
          code: 'operation_conflict', message: 'an operation is active', retryable: false,
        });
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  ui.calls.length = 0;

  await ui.get('scan').click();
  await ui.flush();
  assert.equal(ui.calls[0].url, '/v1/operations');
  assert.equal(ui.calls[0].options.method, 'POST');
  assert.equal(ui.calls[0].options.headers['Content-Type'], 'application/json');
  const discoverBody = JSON.parse(ui.calls[0].options.body);
  assert.equal(discoverBody.kind, 'discover');
  assert.ok(discoverBody.clientId);
  assert.ok(discoverBody.clientRequestId);
  assert.match(ui.get('operation-output').textContent, /queued/);
  assert.doesNotMatch(ui.get('operation-output').textContent, /succeeded/);

  await ui.runTimer(500);
  assert.equal(ui.calls[1].url, '/v1/operations/op-discover');
  assert.equal(ui.get('candidates').children.length, 2);
  assert.equal(ui.get('candidates').children[0].value, 'candidate-1');
  assert.equal(
    ui.get('candidates').children[0].textContent,
    '<img src=x onerror=alert(1)> (candidate-1)',
  );

  ui.get('candidates').value = 'candidate-1';
  await ui.get('bind').click();
  await ui.flush();
  const bindBody = JSON.parse(ui.calls[2].options.body);
  assert.equal(bindBody.kind, 'bind');
  assert.equal(bindBody.discoveryOperationId, 'op-discover');
  assert.equal(bindBody.candidateId, 'candidate-1');
  assert.notEqual(bindBody.clientRequestId, discoverBody.clientRequestId);
  await ui.runTimer(500);
  assert.match(ui.get('operation-output').textContent, /succeeded/);
  assert.match(ui.get('operation-output').textContent, /"bound": true/);

  await ui.get('unbind').click();
  await ui.flush();
  assert.equal(ui.calls.at(-1).url, '/v1/binding');
  assert.equal(ui.calls.at(-1).options.method, 'DELETE');
  assert.match(ui.get('message').textContent, /409/);
  assert.match(ui.get('message').textContent, /operation_conflict/);
  assert.ok(!ui.allText().includes(TOKEN));
});

test('empty and failed discoveries have explicit terminal outcomes', async () => {
  for (const scenario of ['empty', 'failed']) {
    const ui = createUi({
      fetchImpl: async (url, options = {}) => {
        if (url === '/v1/status') return jsonResponse(200, unboundStatus());
        if (url === '/v1/operations' && options.method === 'POST') {
          return jsonResponse(scenario === 'empty' ? 200 : 202, acceptedOperation(`op-${scenario}`, 'discover'));
        }
        if (url === `/v1/operations/op-${scenario}`) {
          return jsonResponse(200, scenario === 'empty'
            ? terminalOperation(`op-${scenario}`, 'discover', { candidates: [] })
            : terminalOperation(`op-${scenario}`, 'discover', null, {
              code: 'bluetooth_unavailable', message: 'Bluetooth is off', retryable: true,
            }));
        }
        throw new Error(`unexpected fetch ${url}`);
      },
    });
    await unlock(ui);
    await ui.get('scan').click();
    await ui.flush();
    await ui.runTimer(500);
    if (scenario === 'empty') {
      assert.match(ui.get('operation-output').textContent, /No candidates found/);
      assert.equal(ui.get('candidates').children.length, 0);
    } else {
      assert.match(ui.get('operation-output').textContent, /failed/);
      assert.match(ui.get('operation-output').textContent, /bluetooth_unavailable/);
      assert.match(ui.get('operation-output').textContent, /Bluetooth is off/);
    }
  }
});

test('deferred unbind cannot repopulate device or Ready data after logout', async () => {
  let releaseUnbind;
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, readyStatus('rev-before-unbind'));
      if (url === '/v1/binding' && options.method === 'DELETE') {
        await new Promise((resolve) => { releaseUnbind = resolve; });
        return jsonResponse(200, {
          ...readyStatus('rev-late-unbind'),
          binding: { state: 'unbound', displayName: null, platformDeviceId: null },
        });
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  const unbinding = ui.get('unbind').click();
  await ui.flush();
  assert.equal(ui.calls.at(-1).url, '/v1/binding');
  await ui.get('logout').click();
  releaseUnbind();
  await unbinding;
  await ui.flush();
  assert.equal(ui.get('status-output').textContent, '');
  assert.equal(ui.storage.getItem('bochoy.gateway.token'), null);
  assert.equal(ui.timers.size, 0);
  const confirmations = ui.confirmMessages.length;
  ui.calls.length = 0;
  await ui.get('start').click();
  assert.equal(ui.calls.length, 0);
  assert.equal(ui.confirmMessages.length, confirmations, 'late unbind must not restore an in-memory Ready revision');
  assert.ok(!ui.allText().includes('rev-late-unbind'));
});

test('unlock restores only tab credentials, reads passive status, and logout clears all state', async () => {
  const storage = new FakeStorage();
  const ui = createUi({ storage });
  assert.equal(ui.calls.length, 0, 'page load must not scan, connect, or fetch without a token');

  ui.get('token').value = TOKEN;
  await ui.get('unlock-form').dispatch('submit');
  await ui.flush();

  assert.equal(storage.getItem('bochoy.gateway.token'), TOKEN);
  assert.deepEqual(ui.calls.map((call) => call.url), ['/v1/status']);
  assert.equal(ui.calls[0].options.method, undefined);
  assert.equal(ui.calls[0].options.headers.Authorization, `Bearer ${TOKEN}`);
  assert.match(ui.get('status-output').textContent, /"binding"/);
  assert.match(ui.get('status-output').textContent, /"basis": "none"/);
  assert.equal(ui.timers.size, 1, 'passive status uses one scheduled timer');
  assert.equal([...ui.timers.values()][0].milliseconds, 2000);

  const restored = createUi({ storage });
  await restored.flush();
  assert.deepEqual(restored.calls.map((call) => call.url), ['/v1/status']);
  assert.equal(restored.calls[0].options.headers.Authorization, `Bearer ${TOKEN}`);

  ui.get('status-output').textContent = 'sensitive device state';
  await ui.get('logout').click();
  await ui.flush();
  assert.equal(storage.getItem('bochoy.gateway.token'), null);
  assert.equal(ui.get('token').value, '');
  assert.equal(ui.get('status-output').textContent, '');
  assert.equal(ui.timers.size, 0);
  assert.ok(!ui.allText().includes(TOKEN));
  assert.ok(!ui.logs.join('\n').includes(TOKEN));
  assert.ok(ui.calls.every((call) => !call.url.includes(TOKEN)));
});

test('recheck is read-only and only its terminal observation proves success', async () => {
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        const body = JSON.parse(options.body);
        assert.equal(body.kind, 'recheck');
        assert.equal(Object.hasOwn(body, 'parameters'), false);
        assert.equal(Object.hasOwn(body, 'expectedParameters'), false);
        return jsonResponse(202, acceptedOperation('op-recheck', 'recheck'));
      }
      if (url === '/v1/operations/op-recheck') {
        return jsonResponse(200, terminalOperation('op-recheck', 'recheck', {
          ready: false,
          parametersRevision: null,
          observation: {
            basis: 'activeRead', observedAt: '2026-12-24T00:00:01Z', connectionGeneration: 4,
            deviceState: 'knownIdle', activityOrigin: 'none', currentGrindSetting: 830,
            motorSetting: 1200, feedSetting: 100,
          },
        }));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  ui.calls.length = 0;
  await ui.get('recheck').click();
  await ui.flush();
  assert.match(ui.get('operation-output').textContent, /queued/);
  assert.doesNotMatch(ui.get('operation-output').textContent, /succeeded/);
  await ui.runTimer(500);
  assert.match(ui.get('operation-output').textContent, /succeeded/);
  assert.match(ui.get('operation-output').textContent, /activeRead/);
  assert.match(ui.get('operation-output').textContent, /currentGrindSetting/);
  assert.match(ui.get('operation-output').textContent, /motorSetting/);
  assert.match(ui.get('operation-output').textContent, /feedSetting/);
  assert.equal(ui.calls.filter((call) => call.options.method === 'POST').length, 1);
});

test('parameter loading requires complete integers and never starts automatically', async () => {
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        return jsonResponse(202, acceptedOperation('op-load', 'loadParameters'));
      }
      if (url === '/v1/operations/op-load') {
        return jsonResponse(200, {
          ...terminalOperation('op-load', 'loadParameters', {
            parametersRevision: 'rev-current', alreadyInPlace: false, verificationAttempts: 1,
            observation: {
              basis: 'activeRead', observedAt: '2026-12-24T00:00:01Z', connectionGeneration: 5,
              deviceState: 'knownIdle', activityOrigin: 'none', currentGrindSetting: 830,
              motorSetting: 1200, feedSetting: 100,
            },
          }),
          parametersRevision: 'rev-current',
        });
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  ui.calls.length = 0;
  ui.get('target').value = '830';
  ui.get('motor').value = '1200';
  ui.get('feed').value = '';
  await ui.get('load').click();
  assert.equal(ui.calls.length, 0, 'missing feed must not issue a request');
  assert.match(ui.get('message').textContent, /complete/i);

  ui.get('target').value = '1.5';
  ui.get('feed').value = '100';
  await ui.get('load').click();
  assert.equal(ui.calls.length, 0, 'non-integer target must not issue a request');

  ui.get('target').value = '830';
  ui.get('feed').value = '151';
  await ui.get('load').click();
  assert.equal(ui.calls.length, 0, 'out-of-range feed must not issue a request');

  ui.get('feed').value = '100';
  await ui.get('load').click();
  await ui.flush();
  const request = JSON.parse(ui.calls[0].options.body);
  assert.equal(request.kind, 'loadParameters');
  assert.deepEqual(request.parameters, {
    targetGrindSetting: 830,
    motorSetting: 1200,
    feedSetting: 100,
  });
  assert.match(ui.get('operation-output').textContent, /queued/);
  assert.doesNotMatch(ui.get('operation-output').textContent, /succeeded/);
  await ui.runTimer(500);
  assert.match(ui.get('operation-output').textContent, /succeeded/);
  assert.match(ui.get('operation-output').textContent, /Ready revision: rev-current/);
  assert.equal(ui.calls.some((call) => {
    return call.options.method === 'POST' && JSON.parse(call.options.body).kind === 'smartStart';
  }), false);
});

test('Smart Start requires current Ready, explicit confirmation, and the latest revision', async () => {
  const withoutReady = createUi();
  await unlock(withoutReady);
  withoutReady.calls.length = 0;
  await withoutReady.get('start').click();
  assert.equal(withoutReady.calls.length, 0);
  assert.match(withoutReady.get('message').textContent, /Ready/i);

  let revision = 'rev-old';
  const ui = createUi({
    confirmResults: [false, true],
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, readyStatus(revision));
      if (url === '/v1/operations' && options.method === 'POST') {
        const body = JSON.parse(options.body);
        assert.equal(body.kind, 'smartStart');
        return jsonResponse(202, acceptedOperation('op-start', 'smartStart'));
      }
      if (url === '/v1/operations/op-start') {
        return jsonResponse(200, {
          ...terminalOperation('op-start', 'smartStart', {
            parametersRevision: revision,
            grindingObserved: true,
            observation: { basis: 'activeRead', deviceState: 'knownIdle' },
          }),
          parametersRevision: revision,
        });
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  assert.match(ui.get('status-output').textContent, /Workshop grinder/);
  assert.match(ui.get('status-output').textContent, /physicalConnection/);
  assert.match(ui.get('status-output').textContent, /activeOperations/);
  assert.match(ui.get('status-output').textContent, /rev-old/);
  assert.match(ui.get('status-output').textContent, /lastKnown/);
  assert.match(ui.get('status-output').textContent, /observedAt/);
  assert.match(ui.get('status-output').textContent, /lastError/);
  ui.calls.length = 0;
  await ui.get('start').click();
  assert.equal(ui.calls.length, 0, 'declining confirmation must not submit');
  assert.equal(ui.confirmMessages.length, 1);
  assert.match(ui.confirmMessages[0], /Workshop grinder/);
  assert.match(ui.confirmMessages[0], /rev-old/);

  revision = 'rev-new';
  await ui.get('refresh').click();
  await ui.flush();
  ui.calls.length = 0;
  await ui.get('start').click();
  await ui.flush();
  assert.equal(ui.calls.length, 1);
  const start = JSON.parse(ui.calls[0].options.body);
  assert.equal(start.kind, 'smartStart');
  assert.equal(start.parametersRevision, 'rev-new');
  assert.equal(Object.hasOwn(start, 'parameters'), false);
  assert.match(ui.get('operation-output').textContent, /queued/);
  assert.doesNotMatch(ui.get('operation-output').textContent, /succeeded/);
  await ui.runTimer(500);
  assert.match(ui.get('operation-output').textContent, /succeeded/);
  assert.match(ui.get('operation-output').textContent, /grindingObserved/);
  assert.equal(ui.calls.filter((call) => call.options.method === 'POST').length, 1);
});

test('Stop stays independent and available while another operation or polling is failing', async () => {
  let failOrdinaryPoll = false;
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, readyStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        const body = JSON.parse(options.body);
        if (body.kind === 'recheck') {
          return jsonResponse(202, {
            ...acceptedOperation('op-active', 'recheck'), state: 'running', phase: 'preflight',
          });
        }
        if (body.kind === 'stop') return jsonResponse(202, acceptedOperation('op-stop', 'stop'));
      }
      if (url === '/v1/operations/op-active' && failOrdinaryPoll) {
        throw new Error('ordinary operation poll failed');
      }
      if (url === '/v1/operations/op-stop') {
        return jsonResponse(200, terminalOperation('op-stop', 'stop', {
          alreadyIdle: false,
          observation: { basis: 'activeRead', deviceState: 'knownIdle' },
        }));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  assert.equal(ui.get('stop').disabled, false);
  await ui.get('recheck').click();
  await ui.flush();
  failOrdinaryPoll = true;
  await ui.runTimer(500);
  assert.match(ui.get('message').textContent, /ordinary operation poll failed/);
  assert.equal(ui.get('stop').disabled, false);

  const confirmationsBeforeStop = ui.confirmMessages.length;
  await ui.get('stop').click();
  await ui.flush();
  assert.equal(ui.confirmMessages.length, confirmationsBeforeStop, 'Stop must not ask for confirmation');
  const stopCall = ui.calls.find((call) => {
    return call.options.method === 'POST' && JSON.parse(call.options.body).kind === 'stop';
  });
  assert.ok(stopCall);
  assert.match(ui.get('stop-output').textContent, /queued/);
  assert.match(ui.get('operation-output').textContent, /op-active/);
  assert.doesNotMatch(ui.get('stop-output').textContent, /succeeded/);
  await ui.runTimer(500);
  assert.match(ui.get('stop-output').textContent, /succeeded/);
  assert.match(ui.get('stop-output').textContent, /alreadyIdle/);
});

test('active operation polling is serial and continues until a terminal state', async () => {
  let releaseRead;
  let reads = 0;
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, readyStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        return jsonResponse(202, acceptedOperation('op-serial', 'recheck'));
      }
      if (url === '/v1/operations/op-serial') {
        reads += 1;
        if (reads === 1) {
          await new Promise((resolve) => { releaseRead = resolve; });
          return jsonResponse(200, {
            ...acceptedOperation('op-serial', 'recheck'), state: 'running', phase: 'verifying',
          });
        }
        return jsonResponse(200, terminalOperation('op-serial', 'recheck', { ready: false }));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  await ui.get('recheck').click();
  await ui.flush();
  const firstRead = ui.beginTimer(500);
  await ui.flush();
  assert.equal(reads, 1);
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 0);
  releaseRead();
  await firstRead;
  await ui.flush();
  assert.match(ui.get('operation-output').textContent, /verifying/);
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 1);
  await ui.runTimer(500);
  assert.equal(reads, 2);
  assert.match(ui.get('operation-output').textContent, /succeeded/);
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 0);
});

test('hidden pages and page exit clean up timers without issuing device requests', async () => {
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        return jsonResponse(202, acceptedOperation('op-hidden', 'discover'));
      }
      if (url === '/v1/operations/op-hidden') {
        return jsonResponse(200, {
          ...acceptedOperation('op-hidden', 'discover'), state: 'running', phase: 'scanning',
        });
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  await ui.get('scan').click();
  await ui.flush();
  assert.ok(ui.timers.size >= 2);
  ui.document.hidden = true;
  for (const listener of ui.document.listeners.get('visibilitychange') || []) {
    await listener();
  }
  assert.equal(ui.timers.size, 0);
  const callsWhileHidden = ui.calls.length;
  ui.document.hidden = false;
  for (const listener of ui.document.listeners.get('visibilitychange') || []) {
    await listener();
  }
  await ui.flush();
  assert.ok(ui.calls.length > callsWhileHidden, 'visible page resumes passive status');
  assert.equal(ui.calls.at(-1).url, '/v1/status');
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 1);
  await ui.runTimer(500);
  assert.ok(ui.calls.some((call) => call.url === '/v1/operations/op-hidden'));
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 1);

  for (const listener of ui.windowListeners.get('pagehide') || []) {
    await listener();
  }
  assert.equal(ui.timers.size, 0);
  const callsAfterExit = ui.calls.length;
  await ui.flush();
  assert.equal(ui.calls.length, callsAfterExit);
});

test('logout invalidates in-flight responses and clears operation, candidate, and Ready state', async () => {
  let releaseStatus;
  const ui = createUi({
    fetchImpl: async (url) => {
      if (url === '/v1/status') {
        await new Promise((resolve) => { releaseStatus = resolve; });
        return jsonResponse(200, readyStatus());
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  ui.get('token').value = TOKEN;
  const unlocking = ui.get('unlock-form').dispatch('submit');
  await ui.flush();
  ui.get('operation-output').textContent = 'accepted operation';
  ui.get('stop-output').textContent = 'stop operation';
  await ui.get('logout').click();
  releaseStatus();
  await unlocking;
  await ui.flush();
  assert.equal(ui.get('status-output').textContent, '');
  assert.equal(ui.get('operation-output').textContent, '');
  assert.equal(ui.get('stop-output').textContent, '');
  assert.equal(ui.get('candidates').children.length, 0);
  assert.equal(ui.timers.size, 0);
  ui.get('target').value = '830';
  ui.get('motor').value = '1200';
  ui.get('feed').value = '100';
  ui.calls.length = 0;
  const confirmationsBeforeStart = ui.confirmMessages.length;
  await ui.get('start').click();
  assert.equal(ui.calls.length, 0, 'logout must clear the in-memory Ready revision');
  assert.equal(ui.confirmMessages.length, confirmationsBeforeStart);
});

test('an uncertain HTTP submission retry reuses identity but a new intent does not', async () => {
  let attempts = 0;
  const identities = [];
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        const body = JSON.parse(options.body);
        identities.push(body.clientRequestId);
        attempts += 1;
        if (attempts === 1) throw new Error('response lost');
        return jsonResponse(200, terminalOperation('op-retried', 'recheck', { ready: false }));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  await ui.get('recheck').click();
  await ui.flush();
  assert.equal(attempts, 2, 'one same-identity retry recovers an uncertain HTTP result');
  assert.equal(identities[0], identities[1]);
  assert.match(ui.get('operation-output').textContent, /op-retried/);
  await ui.get('recheck').click();
  await ui.flush();
  assert.notEqual(identities[2], identities[0], 'a later click is a new user intent');
});

test('status and operation queries never overlap across polling channels', async () => {
  let releaseStatus;
  let holdStatus = false;
  let operationReads = 0;
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') {
        if (holdStatus) {
          await new Promise((resolve) => { releaseStatus = resolve; });
        }
        return jsonResponse(200, readyStatus());
      }
      if (url === '/v1/operations' && options.method === 'POST') {
        return jsonResponse(202, acceptedOperation('op-cross-channel', 'recheck'));
      }
      if (url === '/v1/operations/op-cross-channel') {
        operationReads += 1;
        return jsonResponse(200, terminalOperation('op-cross-channel', 'recheck', { ready: false }));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  await ui.get('recheck').click();
  await ui.flush();
  holdStatus = true;
  const statusRefresh = ui.get('refresh').click();
  await ui.flush();
  await ui.beginTimer(500);
  await ui.flush();
  assert.equal(operationReads, 0, 'operation GET must wait for the in-flight status GET');
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 1);
  releaseStatus();
  await statusRefresh;
  await ui.flush();
  await ui.runTimer(500);
  assert.equal(operationReads, 1);
  assert.match(ui.get('operation-output').textContent, /succeeded/);
});

test('visibility restoration resumes the known operation ID without duplicate timers', async () => {
  let operationReads = 0;
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/operations' && options.method === 'POST') {
        return jsonResponse(202, acceptedOperation('op-visibility-resume', 'recheck'));
      }
      if (url === '/v1/operations/op-visibility-resume') {
        operationReads += 1;
        return jsonResponse(200, terminalOperation('op-visibility-resume', 'recheck', { ready: false }));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  await ui.get('recheck').click();
  await ui.flush();
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 1);

  ui.document.hidden = true;
  for (const listener of ui.document.listeners.get('visibilitychange') || []) {
    await listener();
  }
  assert.equal(ui.timers.size, 0);
  const callsWhileHidden = ui.calls.length;
  await ui.flush();
  assert.equal(ui.calls.length, callsWhileHidden, 'hidden page must not issue requests');

  ui.document.hidden = false;
  for (const listener of ui.document.listeners.get('visibilitychange') || []) {
    await listener();
  }
  await ui.flush();
  assert.equal(ui.calls.at(-1).url, '/v1/status');
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 1);
  await ui.runTimer(500);
  assert.equal(operationReads, 1);
  assert.match(ui.get('operation-output').textContent, /op-visibility-resume/);
  assert.match(ui.get('operation-output').textContent, /succeeded/);
  assert.equal([...ui.timers.values()].filter((timer) => timer.milliseconds === 500).length, 0);
});

test('diagnostics status and switches use only authenticated management routes', async () => {
  const ui = createUi({
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/diagnostics' && (!options.method || options.method === 'GET')) {
        return jsonResponse(200, diagnosticsStatus(false));
      }
      if (url === '/v1/diagnostics' && options.method === 'PUT') {
        const update = JSON.parse(options.body);
        assert.deepEqual(Object.keys(update), ['enabled']);
        return jsonResponse(200, diagnosticsStatus(update.enabled));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  ui.calls.length = 0;
  await ui.get('diagnostics-refresh').click();
  await ui.flush();
  assert.equal(ui.calls[0].url, '/v1/diagnostics');
  assert.equal(ui.calls[0].options.headers.Authorization, `Bearer ${TOKEN}`);
  assert.match(ui.get('diagnostics-status').textContent, /"enabled": false/);
  assert.match(ui.get('diagnostics-status').textContent, /"storageState": "ok"/);

  await ui.get('diagnostics-enable').click();
  await ui.flush();
  assert.equal(ui.calls[1].options.method, 'PUT');
  assert.deepEqual(JSON.parse(ui.calls[1].options.body), { enabled: true });
  assert.match(ui.get('diagnostics-status').textContent, /"enabled": true/);
  assert.match(ui.get('diagnostics-status').textContent, /2026-12-26T00:00:00Z/);

  await ui.get('diagnostics-disable').click();
  await ui.flush();
  assert.deepEqual(JSON.parse(ui.calls[2].options.body), { enabled: false });
  assert.match(ui.get('diagnostics-status').textContent, /"enabled": false/);
  assert.equal(ui.calls.some((call) => call.url.startsWith('/v1/operations')), false);
  assert.equal(ui.calls.some((call) => call.url === '/v1/devices/discover'), false);
});

test('diagnostics clear needs confirmation and ZIP download uses Bearer fetch not token URLs', async () => {
  const ui = createUi({
    confirmResults: [false, true],
    fetchImpl: async (url, options = {}) => {
      if (url === '/v1/status') return jsonResponse(200, unboundStatus());
      if (url === '/v1/diagnostics/events' && options.method === 'DELETE') {
        const status = diagnosticsStatus(true);
        status.eventCount = 0;
        status.retainedBytes = 0;
        return jsonResponse(200, status);
      }
      if (url === '/v1/diagnostics/export') {
        return binaryResponse(200, [0x50, 0x4b, 0x05, 0x06, 1, 2, 3]);
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  ui.calls.length = 0;
  await ui.get('diagnostics-clear').click();
  assert.equal(ui.calls.length, 0, 'declining clear must not issue HTTP');
  await ui.get('diagnostics-clear').click();
  await ui.flush();
  assert.equal(ui.confirmMessages.length, 2);
  assert.equal(ui.calls[0].url, '/v1/diagnostics/events');
  assert.equal(ui.calls[0].options.method, 'DELETE');
  assert.equal(ui.calls[0].options.headers.Authorization, `Bearer ${TOKEN}`);
  assert.match(ui.get('diagnostics-status').textContent, /"eventCount": 0/);
  assert.match(ui.get('diagnostics-status').textContent, /"enabled": true/);

  await ui.get('diagnostics-export').click();
  await ui.flush();
  const exportCall = ui.calls.find((call) => call.url === '/v1/diagnostics/export');
  assert.equal(exportCall.options.headers.Authorization, `Bearer ${TOKEN}`);
  assert.equal(ui.objectUrls.length, 1);
  assert.deepEqual(ui.revokedUrls, [ui.objectUrls[0].url]);
  assert.equal(ui.objectUrls[0].blob.type, 'application/zip');
  const anchor = ui.createdElements.find((element) => element.tagName === 'A');
  assert.equal(anchor.download, 'bochoy-diagnostics.zip');
  assert.equal(anchor.href, ui.objectUrls[0].url);
  assert.ok(ui.calls.every((call) => !call.url.includes(TOKEN)));
  assert.ok(!ui.objectUrls[0].url.includes(TOKEN));
  assert.ok(!ui.allText().includes(TOKEN));
});

test('logout clears diagnostics and invalidates a late management response', async () => {
  let releaseDiagnostics;
  const ui = createUi({
    fetchImpl: async (url) => {
      if (url === '/v1/status') return jsonResponse(200, readyStatus());
      if (url === '/v1/diagnostics') {
        await new Promise((resolve) => { releaseDiagnostics = resolve; });
        return jsonResponse(200, diagnosticsStatus(true));
      }
      throw new Error(`unexpected fetch ${url}`);
    },
  });
  await unlock(ui);
  const refreshing = ui.get('diagnostics-refresh').click();
  await ui.flush();
  await ui.get('logout').click();
  releaseDiagnostics();
  await refreshing;
  await ui.flush();
  assert.equal(ui.get('diagnostics-status').textContent, '');
  assert.ok(!ui.allText().includes('2026-12-26T00:00:00Z'));
  assert.ok(!ui.allText().includes(TOKEN));
});
