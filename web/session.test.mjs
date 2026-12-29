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
test('a visible client catches external messages without a stream event or an idle history reload', async () => {
  let rows = [{id:'a',lastId:'first'}], reads = 0;
  const ctx = createSession({get:async path => {
    if (path === '/sessions') return {sessions:rows};
    assert.equal(path, '/history');
    reads++;
    return page('a', rows.find(row => row.id === 'a').lastId);
  }}, 'one', assert.fail);
  await ctx.list();
  await ctx.open('a');
  await ctx.checkChanges();
  assert.equal(reads, 1);
  rows = [{id:'b',lastId:'new'}, {id:'a',lastId:'external'}];
  await ctx.checkChanges();
  assert.deepEqual(ctx.state.sessions, rows);
  assert.equal(ctx.state.messages.at(-1).id, 'external');
});
test('a read on another device releases the local mark-unread hold for future replies', async () => {
  let row = {id:'a', lastId:'1', readId:'1', unread:0};
  const ctx = createSession({
    get:async path => path === '/sessions' ? {sessions:[row]} : page('a', row.lastId),
    post:async (path, body) => {
      assert.equal(path, '/meta');
      assert.deepEqual(body, {session:'a', patch:{unread:true}});
      row = {...row, readId:null, unread:1};
    },
  }, 'one', assert.fail);
  await ctx.list();
  await ctx.open('a');
  await ctx.meta('a', {unread:true});
  assert.equal(ctx.state.keepUnread, true);
  row = {...row, readId:'1', unread:0};
  await ctx.checkChanges();
  assert.equal(ctx.state.current.unread, 0);
  row = {...row, lastId:'2', firstUnreadId:'2', unread:1};
  await ctx.checkChanges();
  assert.equal(ctx.state.messages.at(-1).id, '2');
  assert.equal(ctx.state.keepUnread, false);
});
test('a background check does not cancel a slow opening deep link', async () => {
  const slow = Promise.withResolvers();
  let reads = 0;
  const ctx = createSession({get:async (path, query) => {
    if (path === '/sessions') return {sessions:[{id:'a',lastId:'last'}]};
    if (query.before) return page('a','early');
    if (++reads === 1) await slow.promise;
    return page('a','last','cursor');
  }}, 'one', assert.fail);
  await ctx.list();
  const opening = ctx.open('a','early');
  await ctx.checkChanges();
  slow.resolve();
  await opening;
  assert.deepEqual(ctx.state.messages.map(m => m.id), ['early','last']);
});
test('background checks leave an in-flight foreground list request intact', async () => {
  const slow = Promise.withResolvers();
  let reads = 0;
  const ctx = createSession({get:async () => ++reads === 1 ? slow.promise : {sessions:[]}}, 'one', assert.fail);
  const foreground = ctx.list();
  await ctx.checkChanges();
  slow.resolve({sessions});
  await foreground;
  assert.deepEqual(ctx.state.sessions, sessions);
  assert.equal(reads, 1);
});
