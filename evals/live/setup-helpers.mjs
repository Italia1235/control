// Jira 10.3 helpers shared by live scenario setups (verified against the stand; do not hardcode permission keys).
import { randomBytes } from 'node:crypto';

const normalize = (value) => String(value ?? '').toLowerCase().replace(/[^a-z0-9]/gu, '');

/** Resolves a permission name or key to the Jira key through GET /rest/api/2/permissions. */
export async function permissionKey(rest, name) {
  const all = Object.values((await rest('GET', '/rest/api/2/permissions'))?.permissions ?? {});
  const wanted = normalize(name);
  const found = all.find((p) => normalize(p.key) === wanted) ?? all.find((p) => normalize(p.name) === wanted);
  if (!found) throw new Error(`Право «${name}» не найдено в /rest/api/2/permissions; доступные ключи: ${all.map((p) => p.key).join(', ')}`);
  return found.key;
}

/** Default resolution for transitions into a final status: Fixed, otherwise the first one. */
export async function defaultResolution(tool) {
  const resolutions = await tool('get_resolutions', {});
  const fixed = (resolutions ?? []).find((r) => /^fixed$/iu.test(r.name)) ?? resolutions?.[0];
  if (!fixed) throw new Error('Нет ни одной Resolution для перехода в финальный статус');
  return fixed;
}

export const randomPassword = () => `Pw-${randomBytes(9).toString('base64url')}-1aA`;

/** Fresh user `<prefix>-<runId>-<label>` (lowercase) with a random password. */
export async function createFreshUser(rest, { prefix, runId, label, displayName = null }) {
  if (!prefix?.trim()) throw new Error('createFreshUser: нужен prefix задачи');
  const username = `${prefix}-${runId}-${label}`.toLowerCase();
  const password = randomPassword();
  await rest('POST', '/rest/api/2/user', {
    name: username, password, emailAddress: `${username}@example.test`, displayName: displayName ?? `${prefix.toUpperCase()} ${runId} ${label}`,
  });
  return { username, password };
}

/** Fails before setup when the published tools/list lacks a tool the setup or the dialogue needs. */
export function requireTools(tools, names) {
  const published = new Set((tools ?? []).map((tool) => tool.name));
  const missing = names.filter((name) => !published.has(name));
  if (missing.length) throw new Error(`В tools/list отсутствуют обязательные инструменты: ${missing.join(', ')}`);
}

const FENCED = /^\s*```(?:json)?\s*([\s\S]*?)\s*```\s*$/u;
/** Strict envelope parse; exactly one surrounding markdown code fence (``` or ```json) is tolerated, nothing else. Returns null when not valid JSON. */
export function parseUserEnvelope(text) {
  const fenced = typeof text === 'string' ? FENCED.exec(text) : null;
  try { return JSON.parse(fenced ? fenced[1] : text); } catch { return null; }
}
