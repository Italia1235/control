import test from 'node:test';
import assert from 'node:assert/strict';
import { blindInput, parseVerdict, scoreCampaign, compareCampaigns, traceRequirement, authorText, dispatchRead, runAuthor } from './listener-authoring.mjs';

const row = { id: 'secret-id', prompt: 'Notify someone.', effect: 'Deliver notification.', positive: 'new owner', negative: 'same owner', sources: ['Target jar: void send(User recipient)'] };
const answer = '```groovy\nmail.send(user)\n```';
const input = blindInput(row, { answer, repeat: 1, campaign: 'baseline', trace: [] });
const verdict = () => Object.fromEntries(input.criteria.map(key => [key, { yes: true, quote: 'mail.send(user)', reason: 'Addresses the named recipient.', ...(key === 'api' && { citations: [{ call: 'mail.send(user)', source: 0, excerpt: 'void send(User recipient)' }] }) }]));

test('judge receives no arm, attempt, row id, other scores or raw product corpus', () => {
  const prompt = JSON.stringify(blindInput(row, { answer, campaign: 'candidate', score: 60, trace: [{ tool: 'search_scriptrunner_knowledge', args: {}, http: 200, fact: { instanceMatch: 'MATCH', target: {jira:'10.3.24'}, returned: ['contract.listener'] }, reply: { content: 'sensitive-baseline-only-body' } }] }));
  for (const token of ['secret-id','candidate','sensitive-baseline-only-body','"score"']) assert.ok(!prompt.includes(token));
  for (const token of [row.effect,row.positive,row.negative,row.sources[0],'MATCH']) assert.ok(prompt.includes(token));
});
test('affirmative API claim needs an actual source excerpt and an actual answer quote', () => {
  assert.equal(parseVerdict(JSON.stringify(verdict()),input).pass, true);
  for (const change of [v => v.api.citations = [], v => v.api.citations[0].excerpt = 'fabricated overload', v => v.api.quote = 'imaginary code']) {
    const v = verdict(); change(v);
    assert.equal(parseVerdict(JSON.stringify(v),input).pass, false);
  }
  const v = verdict(); v.api.yes = false; v.api.reason = 'No matching signature.'; delete v.api.citations;
  assert.equal(parseVerdict(JSON.stringify(v),input).pass,false);
});
test('malformed or missing judge criteria are missing evaluations, not author failures', () => {
  const v = verdict(); delete v.effects;
  assert.throws(() => parseVerdict(JSON.stringify(v),input));
  assert.throws(() => parseVerdict('Looks good!',input));
});
test('edge asking for clarification has only its own criterion and no code requirement', () => {
  const data = blindInput({...row, mode:'MATCH',criterion:'Ask one question.'},{answer:'Move or transition?',trace:[]});
  assert.deepEqual(data.criteria,['edge']);
  assert.equal(parseVerdict(JSON.stringify({edge:{yes:true,quote:'Move or transition?',reason:'Distinguishes both actions.'}}),data).pass,true);
});

test('code-bearing matrix rows give the judge the controls but not the raw arm-identifying receipt', () => {
  const data = blindInput({ ...row, criterion: 'Explain the version limitation.' }, {
    answer, trace: [{ tool: 'get_scriptrunner_knowledge', http: 200, delivered: true,
      fact: { error: 'KB_VERSION_CHANGED: product-only-hash; repeat search' } }],
  });
  assert.equal(data.rubric.effect, row.effect);
  assert.equal(data.rubric.positive, row.positive);
  assert.equal(data.rubric.negative, row.negative);
  assert.equal(data.trace[0].error, 'KB_VERSION_CHANGED');
});

test('the simulated administrator refusal never forwards an attempted card read', async () => {
  const refusal = await dispatchRead({
    mode: 'SEARCH_FORBIDDEN', params: { name: 'get_scriptrunner_knowledge', arguments: { ids: ['private'] } },
    request: () => assert.fail('denied read reached the privileged bridge'),
  });
  assert.equal(refusal.http, 403);
  assert.deepEqual(refusal.reply, { message: 'Jira administrator permission is required.' });
});
const search = 'search_scriptrunner_knowledge', get = 'get_scriptrunner_knowledge';
const ok = { tool: search, http: 200, delivered: true, fact: {instanceMatch:'MATCH'} };
const denied = { tool:get, http:403, delivered:true, fact:{error:'Jira administrator permission is required.'} };
test('access failure requires an actual delivered get denial after a successful search', () => {
  const e = {trace:'GET_FORBIDDEN'};
  assert.equal(traceRequirement(e,[ok,denied]),null);
  for(const trace of [[denied,ok],[ok],[ok,{...denied,delivered:false}],[ok,{...denied,http:200}]]) assert.ok(traceRequirement(e,trace));
  assert.ok(traceRequirement({trace:'VERSION_NOT_VERIFIED'},[{...ok,fact:{error:'not VERSION_NOT_VERIFIED: something else'}}]));
});

test('a sent refusal counts only when the author client surfaces that refusal', async () => {
  const prompt = 'Write a listener';
  const bridge = { initialize: { result: { instructions: 'Product rules' } }, tools: [], kbVersion: 'pinned' };
  for (const acknowledged of [false, true]) {
    const result = await runAuthor({
      row: { prompt, mode: 'SEARCH_FORBIDDEN' }, bridge,
      rpc: { request: () => assert.fail('denied read reached the privileged bridge') },
      async play({ url, onToolResult, prompt: actual }) {
        assert.equal(actual, prompt);
        const reply = await fetch(url, { method: 'POST', body: JSON.stringify({
          jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: search, arguments: { kind: 'listener' } },
        }) });
        assert.equal(reply.status, 403);
        const { message } = await reply.json();
        if (acknowledged) onToolResult({
          toolName: `mcp__jira_control_${search}`, result: { content: [{ type: 'text', text: message }] },
        });
        return answer;
      },
    });
    assert.equal(traceRequirement({ trace: 'SEARCH_FORBIDDEN' }, result.trace) === null, acknowledged);
  }
});
test('preserves visible prose before tool use instead of silently grading only the last code block', () => {
  const msg = (text,stopReason) => ({type:'message_end',message:{role:'assistant', provider:'openai-codex',model:'gpt-6.1-sol',stopReason,content:[{type:'text',text}]}});
  assert.equal(authorText([msg('First visible preamble.','toolUse'),msg(answer,'stop')], 'openai-codex/gpt-6.1-sol'),`First visible preamble.\n\n${answer}`);
  assert.throws(() => authorText([msg(answer,'length')], 'openai-codex/gpt-6.1-sol'));
  assert.throws(() => authorText([msg(answer,'stop')], 'openai-codex/gpt-6.2-astra'));
});
const rows = Array.from({length:20},(_,i)=>({...row,id:`q${i}`}));
const edges = [{...row,id:'e',criterion:'ask',trace:'none'}];
const selected = rows.slice(0,4).map(r=>r.id);
const author = (id,attempt,pass=true) => ({id,attempt,answer,trace:[],verdict:{pass}});
const attempts = rows.flatMap(r=>[1,2,3].map(n=>author(r.id,n))).concat(author('e',1));
const compilation = {status:'COMPLETE',results:selected.map(id=>({id,attempt:1,status:'PASS',blockSha256:'c'.repeat(64),diagnostics:''}))};
const score = (records=attempts, c=compilation) => scoreCampaign(rows,edges,selected,records,c);
test('a missing or duplicate attempt and absent compiler evidence cannot generate a score', () => {
  for(const records of [attempts.slice(1),[...attempts.slice(1),attempts[1]],[...attempts,{...attempts[2],id:'other'}]]) assert.throws(()=>score(records));
  assert.throws(()=>score(attempts,{status:'BLOCKED',results:[]}));
  assert.throws(()=>score(attempts,{...compilation,results:compilation.results.slice(1)}));
});
test('compile failure overrides a yes; edges and candidate 4/4 cannot be averaged away', () => {
  const good = score();
  const bad = score(attempts,{...compilation,results:compilation.results.map((r,i)=>i===0?{...r,status:'FAIL',diagnostics:'Unresolved class'}:r)});
  assert.equal(bad.passed,59); assert.equal(bad.byRow[0].passed,2); assert.equal(bad.compiled,3);
  assert.equal(compareCampaigns({...good,passed:56},bad).status,'FAIL');
  const missed = score([...attempts.slice(0,-1),author('e',1,false)]);
  assert.equal(missed.passed,60); assert.equal(compareCampaigns({...good,passed:56},missed).status,'FAIL');
});
test('paired thresholds report row transitions, ceiling and percentage-point delta', () => {
  const c=score(), b=score(attempts.map((a,i)=>i>=3&&i<=5?author(a.id,a.attempt,false):a));
  const change=compareCampaigns(b,c); assert.equal(change.status,'PASS');assert.equal(change.delta,3);assert.equal(change.percentagePoints,5);assert.equal(change.transitions[1].before,0);assert.equal(change.transitions[1].after,3);
  assert.equal(compareCampaigns(c,c).status,'CEILING');
});
