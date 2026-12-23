import test from 'node:test';
import assert from 'node:assert/strict';
import { createSession } from './session.js';
const sessions = ['a', 'b'].map(id => ({id, title:id, writable:true}));
const page = (session, id = 'last', before = null) => ({session, messages:[{id, text:session}], before});
function fixture(history, post) {
  const api = {get:async (path, query) => path === '/history' ? history(query) : path === '/sessions' ? {sessions} : {sessions:{},commands:[]}, post};
  return createSession(api, 'one', () => {});
}
test('a slow previous thread cannot replace the new thread', async () => {
  const slow = Promise.withResolvers();
  const ctx = fixture(({session}) => session === 'a' ? slow.promise : page('b'));
  await ctx.refresh();
  const first = ctx.open('a');
  await ctx.open('b');
  slow.resolve(page('a'));
  await first;
  assert.equal(ctx.state.current.id, 'b');
  assert.equal(ctx.state.messages[0].text, 'b');
});
test('older pages survive refresh, deep links find an older message', async () => {
  const ctx = fixture(({session, before}) => before ? page(session, 'early') : page(session, 'last', 'cursor'));
  await ctx.refresh();
  await ctx.open('a','early');
  await ctx.refresh();
  assert.deepEqual(ctx.state.messages.map(row => row.id), ['early','last']);
});
test('a delayed new-chat receipt cannot navigate away from another conversation', async () => {
  const slow = Promise.withResolvers();
  const ctx = fixture(({session}) => page(session), () => slow.promise);
  await ctx.refresh();
  const receipt = ctx.send({session:null,text:'hello'});
  await ctx.open('b');
  slow.resolve({session:'a',status:'accepted'});
  await receipt;
  assert.equal(ctx.state.current.id,'b');
});
test('no post while known offline and no false failure if history refresh fails after send', async () => {
  let count = 0, fail = false;
  const ctx = fixture(({session}) => { if (fail) throw Error(); return page(session); }, async () => { count++; fail=true; return {session:'a',status:'accepted'}; });
  await ctx.refresh();
  await ctx.open('a');
  ctx.state.online = false;
  await assert.rejects(ctx.send({session:'a',text:'x'}), e => e.offline);
  assert.equal(count,0);
  ctx.state.online = true;
  assert.equal((await ctx.send({session:'a',text:'x'})).status, 'accepted');
  assert.equal(count,1);
});
