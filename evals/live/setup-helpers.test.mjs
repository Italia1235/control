import test from 'node:test';
import assert from 'node:assert/strict';
import { createFreshUser, defaultResolution, parseUserEnvelope, permissionKey, requireTools } from './setup-helpers.mjs';

const permissions = { permissions: {
  COMMENT_ISSUE: { key: 'COMMENT_ISSUE', name: 'Add Comments' }, EDIT_ISSUES: { key: 'EDIT_ISSUES', name: 'Edit Issues' } } };
const fakeRest = (log = []) => async (method, url, body) => {
  log.push([method, url, body]);
  if (url === '/rest/api/2/permissions') return permissions;
  return {};
};

test('permissionKey resolves by name or key through the permissions endpoint', async () => {
  const rest = fakeRest();
  assert.equal(await permissionKey(rest, 'Add Comments'), 'COMMENT_ISSUE');
  assert.equal(await permissionKey(rest, 'ADD_COMMENTS'), 'COMMENT_ISSUE');
  assert.equal(await permissionKey(rest, 'edit issues'), 'EDIT_ISSUES');
});

test('permissionKey rejects an unknown name and lists the real keys', async () => {
  await assert.rejects(permissionKey(fakeRest(), 'NO_SUCH_PERMISSION'), /NO_SUCH_PERMISSION.*COMMENT_ISSUE, EDIT_ISSUES/u);
});

test('defaultResolution prefers Fixed, falls back to the first, fails on empty', async () => {
  assert.equal((await defaultResolution(async () => [{ id: '2', name: 'Won\'t Do' }, { id: '1', name: 'Fixed' }])).id, '1');
  assert.equal((await defaultResolution(async () => [{ id: '2', name: 'Done' }])).id, '2');
  await assert.rejects(defaultResolution(async () => []), /Resolution/u);
});

test('createFreshUser creates a lowercase prefixed user with a password', async () => {
  const log = [];
  const user = await createFreshUser(fakeRest(log), { prefix: 'gh61', runId: 'AB12C', label: 'A' });
  assert.equal(user.username, 'gh61-ab12c-a');
  assert.ok(user.password.length >= 12);
  const [method, url, body] = log[0];
  assert.deepEqual([method, url, body.name], ['POST', '/rest/api/2/user', 'gh61-ab12c-a']);
  await assert.rejects(createFreshUser(fakeRest(), { prefix: '', runId: 'X', label: 'a' }), /prefix/u);
});

test('requireTools names every tool missing from tools/list', () => {
  requireTools([{ name: 'a' }, { name: 'b' }], ['a']);
  assert.throws(() => requireTools([{ name: 'a' }], ['a', 'list_screens', 'x']), /list_screens, x/u);
});

test('parseUserEnvelope tolerates exactly one outer json fence and nothing else', () => {
  const json = '{"message":"ok","signal":"DONE"}';
  assert.equal(parseUserEnvelope(json).signal, 'DONE');
  assert.equal(parseUserEnvelope('```json\n' + json + '\n```').signal, 'DONE');
  assert.equal(parseUserEnvelope('```\n' + json + '\n```').signal, 'DONE');
  assert.equal(parseUserEnvelope('Вот: ```json\n' + json + '\n```'), null);
  assert.equal(parseUserEnvelope('not json'), null);
});
