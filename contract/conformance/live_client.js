'use strict';

// Generic black-box HTTP client for an explicitly fake Gateway service.
// It uses only the public contract and never loads another client's runtime.

const assert = require('node:assert/strict');
const crypto = require('node:crypto');

const baseUrl = process.env.BOCHOY_GATEWAY_URL;
const token = process.env.BOCHOY_GATEWAY_TOKEN;
if (process.env.BOCHOY_FAKE_DEVICE !== '1') {
  throw new Error('Refusing to run without BOCHOY_FAKE_DEVICE=1');
}
if (!token) throw new Error('BOCHOY_GATEWAY_TOKEN is required');
const parsedBase = new URL(baseUrl);
if (parsedBase.protocol !== 'http:' || !['127.0.0.1', 'localhost', '::1', '[::1]'].includes(parsedBase.hostname)) {
  throw new Error('The conformance client accepts only a loopback HTTP Gateway');
}
const normalizedBase = baseUrl.replace(/\/+$/, '');
const initialParameters = { targetGrindSetting: 830, motorSetting: 1200, feedSetting: 100 };
const loadedParameters = { targetGrindSetting: 831, motorSetting: 1200, feedSetting: 100 };
const acceptedOperations = [];

async function request(route, { method = 'GET', body, authenticated = true } = {}) {
  const response = await fetch(`${normalizedBase}${route}`, {
    method,
    headers: {
      ...(authenticated ? { Authorization: `Bearer ${token}` } : {}),
      ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  const responseBody = await response.json();
  return { status: response.status, body: responseBody };
}

async function waitFor(description, predicate, timeoutMs = 12000) {
  const deadline = Date.now() + timeoutMs;
  let lastError;
  while (Date.now() < deadline) {
    try {
      const value = await predicate();
      if (value) return value;
    } catch (error) {
      lastError = error;
    }
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error(`Timed out waiting for ${description}`, { cause: lastError });
}

async function submit(kind, extra = {}) {
  const result = await request('/v1/operations', {
    method: 'POST',
    body: {
      clientId: 'gateway-generic-http-conformance',
      clientRequestId: crypto.randomUUID(),
      kind,
      ...extra,
    },
  });
  assert.ok([200, 202].includes(result.status), JSON.stringify(result.body));
  assert.equal(result.body.contractVersion, 1);
  assert.equal(result.body.kind, kind);
  acceptedOperations.push(result.body);
  return result.body;
}

async function terminal(operationId) {
  return waitFor(`terminal ${operationId}`, async () => {
    const result = await request(`/v1/operations/${encodeURIComponent(operationId)}`);
    assert.equal(result.status, 200, JSON.stringify(result.body));
    return ['succeeded', 'failed', 'cancelled', 'superseded'].includes(result.body.state)
      ? result.body
      : null;
  });
}

async function succeeded(operation) {
  const completed = await terminal(operation.operationId);
  assert.equal(completed.state, 'succeeded', JSON.stringify(completed.error));
  assert.equal(completed.phase, 'completed');
  return completed;
}

async function status() {
  const result = await request('/v1/status');
  assert.equal(result.status, 200, JSON.stringify(result.body));
  assert.equal(result.body.contractVersion, 1);
  return result.body;
}

async function main() {
  const health = await request('/health', { authenticated: false });
  assert.equal(health.status, 200);
  assert.deepEqual(health.body, { contractVersion: 1, state: 'running' });

  const discover = await submit('discover');
  const discovered = await succeeded(discover);
  const candidates = discovered.result && discovered.result.candidates;
  assert.ok(Array.isArray(candidates) && candidates.length > 0, 'fake discovery returned no candidate');

  const bind = await submit('bind', {
    discoveryOperationId: discover.operationId,
    candidateId: candidates[0].candidateId,
  });
  await succeeded(bind);

  const recheck = await submit('recheck', { expectedParameters: initialParameters });
  await succeeded(recheck);
  const initialReady = await waitFor('initial complete Ready revision', async () => {
    const current = await status();
    return current.ready
      && current.ready.parameters.targetGrindSetting === initialParameters.targetGrindSetting
      && current.ready.parameters.motorSetting === initialParameters.motorSetting
      && current.ready.parameters.feedSetting === initialParameters.feedSetting
      ? current.ready
      : null;
  });
  assert.equal(typeof initialReady.parametersRevision, 'string');

  const load = await submit('loadParameters', { parameters: loadedParameters });
  await succeeded(load);
  const loadedReady = await waitFor('loaded Ready revision for 831/1200/100', async () => {
    const current = await status();
    return current.ready
      && current.ready.parameters.targetGrindSetting === loadedParameters.targetGrindSetting
      && current.ready.parameters.motorSetting === loadedParameters.motorSetting
      && current.ready.parameters.feedSetting === loadedParameters.feedSetting
      ? current.ready
      : null;
  });
  assert.equal(typeof loadedReady.parametersRevision, 'string');

  const start = await submit('smartStart', { parametersRevision: loadedReady.parametersRevision });
  const grinding = await waitFor('confirmed Smart Start device observation', async () => {
    const current = await status();
    return current.observation.deviceState === 'active'
      && current.observation.activityOrigin === 'smartStart'
      ? current.observation
      : null;
  });
  assert.equal(grinding.deviceState, 'active');

  const stop = await submit('stop');
  await succeeded(stop);
  const completedStart = await terminal(start.operationId);
  assert.equal(completedStart.state, 'cancelled', JSON.stringify(completedStart));
  assert.equal(completedStart.error && completedStart.error.code, 'cancelled_by_stop');

  const stoppedStatus = await waitFor('stopped runtime with no active operation or physical lease', async () => {
    const current = await status();
    return current.activeOperations.length === 0
      && current.physicalConnection.state === 'disconnected'
      ? current
      : null;
  });
  assert.equal(stoppedStatus.service.state, 'running');
  assert.equal(stoppedStatus.lastError, null);

  // A cancelled Smart Start can release last and clear the shared observation.
  // Establish a fresh final idle observation through an explicit read-only recheck.
  const finalRecheck = await submit('recheck', { expectedParameters: loadedParameters });
  await succeeded(finalRecheck);
  const finalStatus = await waitFor('final read-only idle observation', async () => {
    const current = await status();
    return current.activeOperations.length === 0
      && current.observation.deviceState === 'idle'
      && current.physicalConnection.state === 'disconnected'
      ? current
      : null;
  });
  assert.equal(finalStatus.service.state, 'running');
  assert.equal(finalStatus.lastError, null);
  assert.equal(finalStatus.observation.deviceState, 'idle');
  assert.equal(finalStatus.physicalConnection.state, 'disconnected');
  assert.equal(acceptedOperations.filter((operation) => operation.kind === 'stop').length, 1);

  process.stdout.write(`${JSON.stringify({
    result: 'ok',
    client: 'generic-http-contract',
    operations: {
      discover: discovered.state,
      bind: 'succeeded',
      recheck: 'succeeded',
      loadParameters: 'succeeded',
      smartStart: completedStart.state,
      stop: 'succeeded',
      finalRecheck: 'succeeded',
    },
    stops: 1,
  })}\n`);
}

main().catch((error) => {
  process.stderr.write(`${error.stack || error}\n`);
  process.exitCode = 1;
});
